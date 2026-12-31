import 'dart:async';
import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/gen/strings.g.dart';
import 'package:localsend_app/main.dart';
import 'package:localsend_app/model/persistence/color_mode.dart';
import 'package:localsend_app/model/state/network_state.dart';
import 'package:localsend_app/model/state/settings_state.dart';
import 'package:localsend_app/pages/home_page.dart';
import 'package:localsend_app/pages/remote/remote_page.dart';
import 'package:localsend_app/pages/remote/remote_traffic_page.dart';
import 'package:localsend_app/pages/tabs/receive_tab.dart';
import 'package:localsend_app/pages/tabs/send_tab.dart';
import 'package:localsend_app/pages/tabs/send_tab_vm.dart';
import 'package:localsend_app/pages/tabs/settings_tab.dart';
import 'package:localsend_app/pages/tabs/settings_tab_controller.dart';
import 'package:localsend_app/pages/tabs/settings_tab_vm.dart';
import 'package:localsend_app/pages/verify_page.dart';
import 'package:localsend_app/pages/web_share_page.dart';
import 'package:localsend_app/provider/favorites_provider.dart';
import 'package:localsend_app/provider/local_ip_provider.dart';
import 'package:localsend_app/provider/logging/discovery_logs_provider.dart';
import 'package:localsend_app/provider/network/nearby_devices_provider.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/provider/persistence_provider.dart';
import 'package:localsend_app/provider/remote/remote_controller.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/provider/remote/remote_store.dart';
import 'package:localsend_app/provider/settings_provider.dart';
import 'package:localsend_app/widget/dialogs/quick_actions_dialog.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/quick_send.dart';
import 'package:localsend_app/widget/remote_ui.dart';
import 'package:localsend_isolates/isolate.dart';
import 'package:package_info_plus/package_info_plus.dart';
import 'package:refena_flutter/refena_flutter.dart';

import '../mocks.mocks.dart';

class _Isolate extends Fake implements IsolateController {}

// No discovery, system tray, disk preferences, remote credentials or transport.
class _Ip extends ReduxNotifier<NetworkState> implements LocalIpService {
  @override
  NetworkState init() => const NetworkState(localIps: [], initialized: false);
  @override
  dynamic noSuchMethod(Invocation call) => super.noSuchMethod(call);
}

class _Settings extends Fake implements SettingsState {
  _Settings(this.mode);
  final ValueNotifier<ThemeMode> mode;
  @override
  String get alias => 'Ferry';
  @override
  ThemeMode get theme => mode.value;
  @override
  AppLocale? get locale => null;
  @override
  bool get minimizeToTray => false;
  @override
  bool get quickSaveFromFavorites => false;
  @override
  bool get quickSave => false;
  @override
  bool get quickSaveBluetooth => false;
  @override
  bool get enableAnimations => true;
  @override
  int get port => 53317;
}

class _Service extends SettingsService {
  _Service(super.persistence, this.mode);
  final ValueNotifier<ThemeMode> mode;
  @override
  SettingsState init() => _Settings(mode);
  @override
  Future<void> setTheme(ThemeMode theme) async {
    mode.value = theme;
  }
}

class _Model extends Fake implements SettingsTabVm {
  _Model(this.mode);
  final ValueNotifier<ThemeMode> mode;
  @override
  SettingsState get settings => _Settings(mode);
  @override
  bool get advanced => false;
  @override
  bool get autoStart => false;
  @override
  List<ThemeMode> get themeModes => ThemeMode.values;
  @override
  void Function(BuildContext, ThemeMode) get onChangeTheme =>
      (context, theme) => mode.value = theme;
}

class _Ctrl extends ReduxNotifier<SettingsTabVm> implements SettingsTabController {
  _Ctrl(this.mode);
  final ValueNotifier<ThemeMode> mode;
  @override
  SettingsTabVm init() => _Model(mode);
  @override
  dynamic noSuchMethod(Invocation call) => super.noSuchMethod(call);
}

class _Send extends Fake implements SendTabVm {
  @override
  final selectedFiles = const <Never>[];
  @override
  final nearbyDevices = const <Never>[];
  @override
  final localIps = const <String>[];
}

final _out = Platform.environment['FERRY_CAPTURE'];
void main() {
  setUpAll(() async {
    await LocaleSettings.setLocale(AppLocale.zhCn);
    for (final pair in [('SnapshotUI', 'FERRY_UI_FONT'), ('MaterialIcons', 'FERRY_UI_ICONS')]) {
      final path = Platform.environment[pair.$2];
      if (path == null) continue;
      final loader = FontLoader(pair.$1);
      loader.addFont(File(path).readAsBytes().then(ByteData.sublistView));
      await loader.load();
    }
    PackageInfo.setMockInitialValues(appName: 'Ferry', packageName: 'example.ferry', version: '0.6.0', buildNumber: '27', buildSignature: '');
  });
  for (final mode in [ThemeMode.light, ThemeMode.dark]) {
    for (final reduced in [false, true]) {
      testWidgets('Web picker contrast ${mode.name} reduced=$reduced', (t) async {
        final p = FerryPalette.of(mode == ThemeMode.dark ? Brightness.dark : Brightness.light);
        final root = GlobalKey();
        bool pc = false;
        final dir = _out == null ? null : (Directory('$_out/web-${mode.name}-$reduced')..createSync(recursive: true));
        await t.pumpWidget(
          MaterialApp(
            theme: ThemeData(brightness: mode == ThemeMode.dark ? Brightness.dark : Brightness.light, fontFamily: _out == null ? null : 'SnapshotUI'),
            home: Scaffold(
              body: MediaQuery(
                data: MediaQueryData(disableAnimations: reduced),
                child: Center(
                  child: RepaintBoundary(
                    key: root,
                    child: StatefulBuilder(
                      builder: (context, setState) => WebSharePeerPicker(pc: pc, onChanged: (value) => setState(() => pc = value)),
                    ),
                  ),
                ),
              ),
            ),
          ),
        );
        await t.pumpAndSettle();
        final area = t.getRect(find.byKey(root));
        final buttons = find.byType(FerryHover);
        final first = t.getRect(buttons.first).shift(-area.topLeft);
        final last = t.getRect(buttons.last).shift(-area.topLeft);
        final box = root.currentContext!.findRenderObject()! as RenderRepaintBoundary;
        final report = StringBuffer('frame,left,right,onAccentInk,trackInk\n');
        Future<void> frame(String name) async {
          final (width, data) = (await t.runAsync(() async {
            final image = await box.toImage();
            try {
              if (dir != null) {
                final bytes = await image.toByteData(format: ui.ImageByteFormat.png);
                File('${dir.path}/$name.png').writeAsBytesSync(bytes!.buffer.asUint8List());
              }
              return (image.width, (await image.toByteData(format: ui.ImageByteFormat.rawRgba))!);
            } finally {
              image.dispose();
            }
          }))!;
          int rgb(int x, int y) => data.getUint32((y * width + x) * 4) >> 8;
          bool near(int a, Color b) => [0, 8, 16].every((n) => (((a >> n) & 255) - ((b.toARGB32() >> n) & 255)).abs() <= 5);
          final fill = [
            for (int x = 0; x < width; x++)
              if (near(rgb(x, first.top.ceil() + 4), p.accent)) x,
          ];
          expect(fill, isNotEmpty);
          final left = fill.first;
          final right = fill.last;
          expect(right - left + 1, inInclusiveRange(first.width - 7, last.width + 2), reason: name);
          if (reduced) expect((left + right) / 2, closeTo((pc ? last : first).center.dx, 1.5));
          int active = 0, rest = 0;
          for (int y = first.top.ceil() + 8; y < first.bottom.floor() - 8; y++) {
            for (int x = first.left.ceil() + 4; x < last.right.floor() - 4; x++) {
              final pixel = rgb(x, y);
              if (x > left + 3 && x < right - 3 && near(pixel, p.onAccent)) active++;
              if ((x < left - 3 || x > right + 3) && (near(pixel, p.text2) || near(pixel, p.text))) rest++;
            }
          }
          expect(active, greaterThan(8), reason: '$name active label contrast');
          expect(rest, greaterThan(8), reason: '$name track label contrast');
          expect(_contrast(p.onAccent, p.accent), greaterThanOrEqualTo(4.5));
          expect(_contrast(p.text2, p.fill), greaterThanOrEqualTo(4.5));
          report.writeln('$name,$left,$right,$active,$rest');
          if (dir != null) File('${dir.path}/frames.csv').writeAsStringSync(report.toString());
        }

        await frame('initial');
        for (final (i, limit) in [64, 160, 240].indexed) {
          await t.tap(i == 1 ? buttons.first : buttons.last);
          await t.pump();
          await t.pump();
          for (int ms = 0; ms <= limit; ms += 16) {
            if (ms != 0) await t.pump(const Duration(milliseconds: 16));
            await frame('turn-$i-$ms');
          }
        }
        expect(pc, isTrue);
      }, variant: TargetPlatformVariant.only(TargetPlatform.windows));
    }
    testWidgets('Independent bindings layout ${mode.name}', (t) async {
      final controller = RemoteController(
        call: (op, [args = const {}]) async => throw StateError(op),
        defaultDirectory: () async => throw StateError('No file access'),
        publish: (_, paths) async => throw StateError('No transfers'),
        notify: (_) {},
        store: RemoteStore(Directory('build/unused-motion-fixture')),
      )..ready = true;
      addTearDown(controller.dispose);
      t.view.devicePixelRatio = 1;
      addTearDown(t.view.resetPhysicalSize);
      addTearDown(t.view.resetDevicePixelRatio);
      final root = GlobalKey();
      ThemeData theme(Brightness b) {
        final scheme = getTheme(ColorMode.localsend, Colors.green, b, null);
        return _out == null ? scheme : scheme.copyWith(textTheme: scheme.textTheme.apply(fontFamily: 'SnapshotUI'));
      }

      const peer = {'id': 'peer001', 'binding': 'generation', 'name': '测试手机'};
      for (final (width, dual) in [(1120, false), (1120, true), (420, true)]) {
        t.view.physicalSize = Size(width.toDouble(), width > 800 ? 680 : 1000);
        controller.state = RemoteState({
          'enabled': true,
          'deployed': true,
          'connected': true,
          'online': true,
          'emqxId': 'domestic',
          'emqxHost': 'local.invalid',
          'emqxOnly': !dual,
          'emqxConnected': true,
          'cloudId': dual ? 'overseas' : '',
          'domain': dual ? 'worker.invalid' : '',
          'cloudConnected': dual,
          'peers': [
            {...peer, 'line': 'emqx', 'emqxOnly': true, 'emqxOnline': true},
            if (dual) {...peer, 'line': 'cloud', 'cloudOnline': true},
          ],
        });
        await t.pumpWidget(
          TranslationProvider(
            child: RepaintBoundary(
              key: root,
              child: FerryApp(
                theme: theme(Brightness.light),
                darkTheme: theme(Brightness.dark),
                themeMode: mode,
                enableAnimations: true,
                home: RemoteDevicesPage(controller),
              ),
            ),
          ),
        );
        await t.pumpAndSettle();
        final a = t.getRect(find.text('国内线路设备'));
        final b = t.getRect(find.text('国外线路设备'));
        if (width > 800) {
          expect(a.right, lessThan(b.left));
          expect(a.top, closeTo(b.top, 1));
        } else {
          expect(a.bottom, lessThan(b.top));
        }
        expect(find.text('加入国外线路配对'), dual ? findsNothing : findsOneWidget);
        expect(find.text('测试手机'), findsNWidgets(dual ? 2 : 1));
        expect(find.text('移除'), findsNWidgets(dual ? 2 : 1));
        expect(t.takeException(), isNull);
        final directory = _out;
        if (directory != null) {
          final box = root.currentContext!.findRenderObject()! as RenderRepaintBoundary;
          await t.runAsync(() async {
            final image = await box.toImage();
            try {
              final bytes = await image.toByteData(format: ui.ImageByteFormat.png);
              final dir = Directory(directory)..createSync(recursive: true);
              File('${dir.path}/${mode.name}-$width-${dual ? "both" : "join"}.png').writeAsBytesSync(bytes!.buffer.asUint8List());
            } finally {
              image.dispose();
            }
          });
        }
        await t.pumpWidget(const SizedBox());
      }
    }, variant: TargetPlatformVariant.only(TargetPlatform.windows));
    testWidgets('Picker and verification feedback ${mode.name}', (t) async {
      final root = GlobalKey();
      final captures = _out == null ? null : (Directory('$_out/controls')..createSync(recursive: true));
      ThemeData theme(Brightness b) {
        final scheme = getTheme(ColorMode.localsend, Colors.green, b, null);
        if (_out == null) return scheme;
        return scheme.copyWith(textTheme: scheme.textTheme.apply(fontFamily: 'SnapshotUI'));
      }

      Future<void> show(Widget body) async {
        await t.pumpWidget(
          TranslationProvider(
            child: RepaintBoundary(
              key: root,
              child: FerryApp(
                theme: theme(Brightness.light),
                darkTheme: theme(Brightness.dark),
                themeMode: mode,
                enableAnimations: true,
                home: body,
              ),
            ),
          ),
        );
        await t.pumpAndSettle();
      }

      Future<int> capture(String name, Offset sample) async {
        final box = root.currentContext!.findRenderObject() as RenderRepaintBoundary;
        final color = await t.runAsync(() async {
          final image = await box.toImage();
          try {
            if (captures != null) {
              final bytes = await image.toByteData(format: ui.ImageByteFormat.png);
              File('${captures.path}/${mode.name}-$name.png').writeAsBytesSync(bytes!.buffer.asUint8List());
            }
            final raw = await image.toByteData(format: ui.ImageByteFormat.rawRgba);
            return raw!.getUint32(4 * (sample.dy.toInt() * image.width + sample.dx.toInt())) >> 8;
          } finally {
            image.dispose();
          }
        });
        return color!;
      }

      await show(
        Scaffold(
          body: QuickSendPreview(
            text: '演示',
            image: null,
            discover: () async => [const Receiver('bt:a', '便携电脑'), const Receiver('bt:b', '测试手机')],
            submit: (_) async => throw StateError('No sends'),
          ),
        ),
      );
      final a = find.text('便携电脑');
      final b = find.text('测试手机');
      await t.tap(a);
      await t.pumpAndSettle();
      final pos = t.getCenter(b);
      final point = Offset(pos.dx + 45, pos.dy + 8);
      final idle = await capture('choices', point);
      final pointer = await t.startGesture(pos);
      await t.pump();
      await t.pump(const Duration(milliseconds: 160));
      final held = await capture('choices-down', point);
      await pointer.up();
      await t.pump();
      await t.pump(const Duration(milliseconds: 48));
      await capture('choices-change', point);
      await t.tap(a);
      await t.pumpAndSettle();
      expect(held, idle, reason: 'no second pressed fill');
      expect(find.byIcon(Icons.check_circle), findsOneWidget);
      await show(
        VerifyPage(
          fingerprint: CombinedFingerprint(combined: 'example', icons: const [Icons.star, Icons.ac_unit]),
        ),
      );
      final second = find.text(LocaleSettings.currentLocale.translations.verifyPage.text);
      final verifyPos = t.getCenter(second);
      final blank = verifyPos + const Offset(0, 13);
      final old = await capture('verification', blank);
      final tap = await t.startGesture(verifyPos);
      await t.pump();
      await t.pump(const Duration(milliseconds: 160));
      final pressed = await capture('verification-down', blank);
      await tap.up();
      await t.pump();
      await t.pump(const Duration(milliseconds: 32));
      await capture('verification-slide', blank);
      await t.pumpAndSettle();
      expect(find.byType(SelectableText), findsOneWidget);
      expect(pressed, old, reason: 'the verification target must not have a second background');
      expect(find.byType(AnimatedPositioned), findsOneWidget);

      await show(RefenaScope(child: const QuickActionsDialog()));
      final labels = LocaleSettings.currentLocale.translations.dialogs.quickActions;
      final random = find.text(labels.random);
      final target = find.ancestor(of: random, matching: find.byType(FerryHover));
      final bounds = t.getRect(target);
      final right = bounds.centerRight - const Offset(6, 0);
      final base = await capture('rename', right);
      final hold = await t.startGesture(bounds.center);
      await t.pump();
      await t.pump(const Duration(milliseconds: 160));
      expect(await capture('rename-down', right), base, reason: 'no second fill on rename options');
      await hold.up();
      await t.pump();
      expect(t.widget<FerryHover>(target).selected, true);
      expect((t.getCenter(target) - bounds.center).distance, lessThan(1));
      await t.pump();
      await t.pump(const Duration(milliseconds: 64));
      await capture('rename-slide', t.getCenter(random));
      expect(find.byType(AnimatedPositioned), findsOneWidget);
      await t.tap(find.text(labels.counter));
      await t.pump();
      expect((t.getCenter(target) - bounds.center).distance, lessThan(1));
      await t.pump();
      await t.pump(const Duration(milliseconds: 32));
      await capture('rename-return', t.getCenter(random));
      expect(find.byType(AnimatedPositioned), findsOneWidget);
      await t.pumpAndSettle();
      expect(t.widget<FerryHover>(target).selected, false);
      expect(find.byType(TextField), findsOneWidget);
      await t.pumpWidget(const SizedBox());
    }, variant: TargetPlatformVariant.only(TargetPlatform.windows));
  }
  for (final (name, size, reduced) in [
    ('wide', const Size(1120, 736), false),
    ('short', const Size(856, 548), false),
    ('compact', const Size(548, 682), false),
    ('minimum', const Size(400, 500), false),
    ('reduced', const Size(1120, 736), true),
    ('compact-reduced', const Size(548, 682), true),
  ]) {
    testWidgets('Home route, keyboard and palette frames $name', (t) async {
      t.view.devicePixelRatio = 1;
      t.view.physicalSize = size;
      addTearDown(t.view.resetPhysicalSize);
      addTearDown(t.view.resetDevicePixelRatio);
      final prefs = MockPersistenceService();
      final key = GlobalKey();
      final captions = <bool>[];
      const channel = MethodChannel('ferry/windowAppearance');
      final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      messenger.setMockMethodCallHandler(channel, (call) async {
        expect(call.method, 'setDark');
        captions.add(call.arguments as bool);
        return null;
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      final mode = ValueNotifier(ThemeMode.light);
      final tab = ValueNotifier(HomeTab.send);
      ThemeData theme(Brightness b) {
        final raw = getTheme(ColorMode.localsend, Colors.green, b, null);
        if (_out == null) return raw;
        return raw.copyWith(
          textTheme: raw.textTheme.apply(fontFamily: 'SnapshotUI'),
          primaryTextTheme: raw.primaryTextTheme.apply(fontFamily: 'SnapshotUI'),
        );
      }

      final light = theme(Brightness.light);
      final dark = theme(Brightness.dark);
      await t.pumpWidget(
        RefenaScope(
          overrides: [
            persistenceProvider.overrideWithValue(prefs),
            localIpProvider.overrideWithNotifier((_) => _Ip()),
            nearbyDevicesProvider.overrideWithNotifier(
              (_) => NearbyDevicesService(isolateController: _Isolate(), favoriteService: FavoritesService(prefs), discoveryLogs: DiscoveryLogger()),
            ),
            settingsProvider.overrideWithNotifier((_) => _Service(prefs, mode)),
            settingsTabControllerProvider.overrideWithNotifier((_) => _Ctrl(mode)),
          ],
          child: TranslationProvider(
            child: RepaintBoundary(
              key: key,
              child: ListenableBuilder(
                listenable: Listenable.merge([mode, tab]),
                builder: (context, _) => FerryApp(
                  theme: light,
                  darkTheme: dark,
                  themeMode: mode.value,
                  enableAnimations: !reduced,
                  home: FerryHomeScaffold(
                    currentTab: tab.value,
                    realtimeUnread: 0,
                    onTabSelected: (dest) => tab.value = dest,
                    page: switch (tab.value) {
                      HomeTab.send => Builder(builder: (context) => SendTab.content(context, _Send())),
                      HomeTab.settings => const SettingsTab(),
                      HomeTab.receive => const ReceiveTab(),
                      _ => throw StateError('Unexpected navigation to ${tab.value}'),
                    },
                  ),
                ),
              ),
            ),
          ),
        ),
      );
      await t.pumpAndSettle();

      expect(captions, [false]);
      final compact = size.width < 700;
      final dir = _out == null ? null : (Directory('$_out/$name')..createSync(recursive: true));
      final report = StringBuffer('frame,active,theme,contentY,indicator,background,button,inkContrast\n');
      final frames = <String>{};
      final box = key.currentContext!.findRenderObject()! as RenderRepaintBoundary;
      Finder nav(HomeTab destination) => find.descendant(
        of: compact ? find.byType(SafeArea).last : find.byType(FerrySidebarTabs),
        matching: find.text(destination.label),
      );
      Future<double> snapshot(String frame, {bool save = false, bool remote = false}) async {
        expect(frames.add(frame), isTrue);
        final p = FerryPalette.of(mode.value == ThemeMode.dark ? Brightness.dark : Brightness.light);
        final page = find.byType(FerryPage);
        final send = tab.value == HomeTab.send;
        final y = remote ? 0.0 : t.getTopLeft(page).dy;
        if (!remote) {
          expect(page, findsOneWidget, reason: frame);
          expect(t.widget<FerryPage>(page).title, frame.startsWith('appearance-') ? '外观与偏好' : tab.value.label, reason: frame);
          expect(find.text('要发送的内容'), send ? findsOneWidget : findsNothing, reason: frame);
          expect(y, inInclusiveRange(-.1, size.height * .021));
          if (reduced) expect(y, closeTo(0, .1));
          if (!compact) {
            expect(find.descendant(of: find.byType(FerrySidebarTabs), matching: find.byType(AnimatedPositioned)), findsOneWidget);
          }
        }
        Rect? primary, secondary, heading;
        if (!remote && send) {
          Rect button(String name) => t.getRect(find.ancestor(of: find.text(name), matching: find.byType(FerryButton)));
          primary = button('选择文件');
          secondary = button('选择文件夹');
          heading = t.getRect(find.text('要发送的内容'));
        }
        final rail = remote || compact ? Rect.zero : t.getRect(find.byType(FerrySidebarTabs));
        final output = await t.runAsync(() async {
          final image = await box.toImage();
          try {
            if (dir != null && save) {
              final data = await image.toByteData(format: ui.ImageByteFormat.png);
              File('${dir.path}/$frame.png').writeAsBytesSync(data!.buffer.asUint8List());
            }
            return await image.toByteData(format: ui.ImageByteFormat.rawRgba);
          } finally {
            image.dispose();
          }
        });
        final bytes = output!;
        int pixel(int x, int y) => bytes.getUint32((y * size.width.toInt() + x) * 4) >> 8;
        int rgb(Color color) => color.toARGB32() & 0xffffff;
        bool near(int a, int b) => [0, 8, 16].every((n) => (((a >> n) & 255) - ((b >> n) & 255)).abs() <= 2);
        bool hasInk(Rect bounds, Color color) {
          final rect = bounds.intersect(Offset.zero & size);
          expect(rect.isEmpty, isFalse, reason: '$frame label outside viewport $bounds');
          for (int y = rect.top.ceil(); y < rect.bottom.floor(); y++) {
            for (int x = rect.left.ceil(); x < rect.right.floor(); x++) {
              if (near(pixel(x, y), rgb(color))) return true;
            }
          }
          return false;
        }

        final background = pixel(remote || compact ? 4 : 214, 40);
        expect(background, rgb(p.bg), reason: '$frame page backing');
        double indicator = -1;
        if (!remote) {
          // A solid cross section through the capsule, away from the text/icon.
          final fill = rgb(Color.alphaBlend(p.accentSoft, p.sidebar));
          final first = compact ? 0 : rail.top.round();
          final last = compact ? size.width.round() : rail.bottom.round();
          final matches = <int>[];
          final edges = <int>[];
          for (int i = first; i < last; i++) {
            final actual = compact ? pixel(i, size.height.toInt() - 62) : pixel(166, i);
            if (near(actual, fill)) matches.add(i);
            if (!compact && !near(actual, fill) && !near(actual, rgb(p.sidebar))) edges.add(i);
          }
          // At most two anti-aliased rows on each side of the keyboard outline
          // plus an antialiased edge on the moving indicator.
          expect(edges.length, lessThanOrEqualTo(8), reason: '$frame stray pixels $edges');
          expect(matches, isNotEmpty, reason: '$frame no selection');
          indicator = (matches.first + matches.last) / 2;
          final span = matches.last - matches.first + 1;
          expect(span, compact ? inInclusiveRange(24, 56) : inInclusiveRange(34, 41), reason: '$frame duplicate or clipped indicator');
          if (reduced) {
            final target = t.getCenter(nav(tab.value));
            expect(indicator, closeTo(compact ? target.dx : target.dy, 2), reason: frame);
          }
        }
        double contrast = 0;
        int fill = 0;
        if (primary != null && secondary != null && heading != null && secondary.bottom < size.height - (compact ? 72 : 0)) {
          int sample(Rect r) => pixel(r.left.round() + 10, r.center.dy.round());
          fill = sample(secondary);
          expect(fill, rgb(p.fill), reason: '$frame folder');
          expect(sample(primary), rgb(p.accent), reason: '$frame file');
          expect(hasInk(primary, p.onAccent), isTrue, reason: '$frame primary ink');
          expect(hasInk(secondary, p.text), isTrue, reason: '$frame secondary ink');
          expect(hasInk(heading, p.text), isTrue, reason: '$frame heading ink');
          contrast = _contrast(p.text, p.fill);
          expect(contrast, greaterThanOrEqualTo(4.5));
          expect(_contrast(p.onAccent, p.accent), greaterThanOrEqualTo(4.5));
        }
        if (remote || tab.value == HomeTab.settings) {
          final title = remote
              ? '线路用量与限制'
              : frame.startsWith('appearance-')
              ? '外观与偏好'
              : '免确认设置';
          final rect = t.getRect(find.text(title));
          expect(hasInk(rect, p.text), isTrue, reason: '$frame $title ink');
          final canvas = remote || frame.startsWith('appearance-') ? p.bg : p.card;
          expect(hasInk(rect, canvas), isTrue, reason: '$frame $title background');
          contrast = _contrast(p.text, canvas);
          expect(contrast, greaterThanOrEqualTo(4.5));
        }
        report.writeln(
          '$frame,${remote ? "remote" : tab.value.name},${mode.value.name},${y.toStringAsFixed(2)},$indicator,${background.toRadixString(16)},${fill.toRadixString(16)},${contrast.toStringAsFixed(2)}',
        );
        return indicator;
      }

      Future<void> sequence(String label, int end, {bool remote = false}) async {
        for (int time = 0; time <= end; time += 16) {
          await t.pump(Duration(milliseconds: time == 0 ? 0 : 16));
          await snapshot('$label-$time', remote: remote, save: [0, 16, 64, 112, 160, 224, 400].contains(time));
        }
      }

      Future<void> go(HomeTab next) async {
        await t.tap(nav(next));
        await t.pump();
        expect(tab.value, next);
      }

      Future<void> flip(ThemeMode next) async {
        if (compact) {
          // This window width exposes the palette controls in Settings.
          mode.value = next;
        } else {
          final icon = find.byIcon(next == ThemeMode.dark ? Icons.dark_mode_outlined : Icons.light_mode_outlined);
          await t.tap(find.ancestor(of: icon, matching: find.byType(FerryHover)).first);
        }
        await t.pump();
        expect(mode.value, next);
        expect(captions.last, next == ThemeMode.dark);
      }

      await snapshot('initial', save: true);
      await go(HomeTab.settings);
      await sequence('send-settings', 240);
      await go(HomeTab.send);
      await sequence('settings-send', 240);
      await flip(ThemeMode.dark);
      await sequence('light-dark', 400);
      await flip(ThemeMode.light);
      await sequence('dark-light', 400);

      for (final pause in [64, 160]) {
        await flip(pause == 64 ? ThemeMode.dark : ThemeMode.light);
        await go(HomeTab.settings);
        await sequence('turn-$pause', pause);
        final oldY = t.getTopLeft(find.byType(FerryPage)).dy;
        final oldPill = await snapshot('depart-$pause');
        await go(HomeTab.send);
        final newPill = await snapshot('return-$pause', save: true);
        expect(t.getTopLeft(find.byType(FerryPage)).dy, closeTo(oldY, .1));
        if (!reduced) expect(newPill, closeTo(oldPill, 1));
        await sequence('resume-$pause', 240);
      }
      var i = 0;
      for (final next in [HomeTab.receive, HomeTab.settings, HomeTab.send, HomeTab.receive, HomeTab.send]) {
        await go(next);
        await sequence('burst-${i++}', 32);
      }
      await sequence('finish', 224);
      if (!compact) {
        final mouse = await t.createGesture(kind: PointerDeviceKind.mouse);
        await mouse.addPointer();
        final dest = t.getCenter(nav(HomeTab.settings));
        await mouse.moveTo(dest);
        await t.pump(const Duration(milliseconds: 64));
        await snapshot('hover', save: true);
        await mouse.down(dest);
        await sequence('down', 96);
        await mouse.up();
        await mouse.removePointer();
        await t.pumpAndSettle();
        expect(tab.value, HomeTab.settings);
      }
      Future<void> focus(HomeTab target) async {
        for (int i = 0; i < 32; i++) {
          await t.sendKeyEvent(LogicalKeyboardKey.tab);
          await t.pump();
          if (Focus.of(t.element(nav(target))).hasPrimaryFocus) return;
        }
        fail('Navigation unreachable by Tab');
      }

      await focus(HomeTab.receive);
      await snapshot('keyboard-focus', save: true);
      await t.sendKeyEvent(LogicalKeyboardKey.enter);
      await sequence('keyboard-enter', 64);
      expect(tab.value, HomeTab.receive);
      await focus(HomeTab.send);
      await t.sendKeyEvent(LogicalKeyboardKey.space);
      await sequence('keyboard-space', 240);
      expect(tab.value, HomeTab.send);
      await t.sendKeyEvent(LogicalKeyboardKey.escape);
      await t.pump();
      expect(tab.value, HomeTab.send);

      // Use the actual usage page and route. Its controller never sends a command.
      final ctrl = RemoteController(
        call: (op, [args = const {}]) async => throw StateError(op),
        defaultDirectory: () async => throw StateError('No file access'),
        publish: (_, paths) async => throw StateError('No transfers'),
        notify: (_) {},
        store: RemoteStore(Directory('build/unused-motion-fixture')),
      )..ready = true;
      addTearDown(ctrl.dispose);
      unawaited(openRemoteView(t.element(find.byType(FerryPage)), RemoteTrafficPage(ctrl)));
      await t.pump();
      await sequence('usage-enter', 64, remote: true);
      mode.value = ThemeMode.dark;
      await sequence('usage-dark', 32, remote: true);
      await t.tap(find.byIcon(Icons.arrow_back_rounded).first);
      await t.pump();
      await snapshot('usage-return', save: true, remote: true);
      await t.pumpAndSettle();
      expect(find.byType(RemoteTrafficPage), findsNothing);
      await snapshot('usage-closed', save: true);

      await go(HomeTab.settings);
      await t.pumpAndSettle();
      await flip(ThemeMode.light);
      await sequence('settings-light', 224);
      await t.ensureVisible(find.text('外观与偏好'));
      await t.pumpAndSettle();
      await t.tap(find.text('外观与偏好'));
      await t.pumpAndSettle();
      final segment = find.byType(FerrySegmented<ThemeMode>);
      expect(segment, findsOneWidget);
      final choices = find.descendant(of: segment, matching: find.byType(FerryHover));
      expect(choices, findsNWidgets(3));
      for (int j = 0; j < 5; j++) {
        final next = j.isEven ? ThemeMode.dark : ThemeMode.light;
        await t.tap(choices.at(next.index));
        await t.pump();
        expect(mode.value, next);
        expect(captions.last, next == ThemeMode.dark);
        expect(t.widget<FerrySegmented<ThemeMode>>(segment).value, next);
        await sequence('appearance-$j', j == 4 ? 240 : 32);
      }
      for (int n = 0; n < 32; n++) {
        await t.sendKeyEvent(LogicalKeyboardKey.tab);
        await t.pump();
        if (Focus.of(t.element(find.text('返回设置'))).hasPrimaryFocus) break;
      }
      expect(Focus.of(t.element(find.text('返回设置'))).hasPrimaryFocus, isTrue);
      await t.pumpAndSettle(); // Tab traversal scrolls the focused item into view.
      await snapshot('appearance-return-focus', save: true);
      await t.sendKeyEvent(LogicalKeyboardKey.enter);
      await t.pumpAndSettle();
      await snapshot('settings-restored', save: true);
      if (dir != null) File('${dir.path}/frames.csv').writeAsStringSync(report.toString());
      await t.pumpWidget(const SizedBox());
      await t.pump(const Duration(milliseconds: 150));
      mode.dispose();
      tab.dispose();
    }, variant: TargetPlatformVariant.only(TargetPlatform.windows));
  }
}

double _contrast(Color a, Color b) {
  final x = a.computeLuminance() + .05;
  final y = b.computeLuminance() + .05;
  return x > y ? x / y : y / x;
}
