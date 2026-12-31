import 'dart:io';

import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:localsend_app/model/state/nearby_devices_state.dart';
import 'package:localsend_app/pages/tabs/realtime_tab.dart';
import 'package:localsend_app/provider/bt_provider.dart';
import 'package:localsend_app/provider/favorites_provider.dart';
import 'package:localsend_app/provider/logging/discovery_logs_provider.dart';
import 'package:localsend_app/provider/network/nearby_devices_provider.dart';
import 'package:localsend_app/provider/realtime_hub_provider.dart';
import 'package:localsend_isolates/isolate.dart';
import 'package:localsend_isolates/model/device.dart';
import 'package:refena_flutter/refena_flutter.dart';

import '../mocks.mocks.dart';

// 隔离真实历史和发现服务，输入框、右键菜单和草稿使用正式页面。
class _Isolate extends Fake implements IsolateController {}

class _Nearby extends NearbyDevicesService {
  _Nearby()
    : super(
        isolateController: _Isolate(),
        favoriteService: FavoritesService(MockPersistenceService()),
        discoveryLogs: DiscoveryLogger(),
      );

  @override
  NearbyDevicesState init() => super.init().copyWith(devices: const {'offline': Device.empty});
}

class _Hub extends RealtimeHubController {
  @override
  RealtimeHubState init() => const RealtimeHubState(enterToSend: true);
}

class _Clipboard {
  String text = '';
  File? image;
  int imageReads = 0;

  void install(WidgetTester tester) {
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      switch (call.method) {
        case 'Clipboard.hasStrings':
          return {'value': text.isNotEmpty};
        case 'Clipboard.getData':
          return {'text': text};
        case 'Clipboard.setData':
          text = call.arguments['text'] as String;
      }
      return null;
    });
    messenger.setMockMethodCallHandler(const MethodChannel('pasteboard'), (call) async {
      if (call.method != 'image' || image == null) return null;
      imageReads++;
      // Windows 插件返回临时 PNG 的路径，由 pasteboard 读取并删除。
      return Platform.isWindows ? image!.path : image!.readAsBytesSync();
    });
  }
}

const _windows = TargetPlatformVariant({TargetPlatform.windows});

Future<TextEditingController> _showTab(WidgetTester tester, _Clipboard clipboard, {bool dark = false}) async {
  clipboard.install(tester);
  await tester.pumpWidget(
    RefenaScope(
      overrides: [
        realtimeHubProvider.overrideWithNotifier((_) => _Hub()),
        nearbyDevicesProvider.overrideWithNotifier((_) => _Nearby()),
        btControllerProvider.overrideWithNotifier((_) => BtController()),
      ],
      child: MaterialApp(
        theme: dark ? ThemeData.dark() : ThemeData.light(),
        home: Scaffold(body: RealtimeTab(hasClipboardImage: () => clipboard.image != null)),
      ),
    ),
  );
  await tester.pumpAndSettle();
  return tester.widget<TextField>(find.byType(TextField)).controller!;
}

Future<void> _rightClick(WidgetTester tester, {bool atEdge = false}) async {
  final field = tester.getRect(find.byType(TextField));
  final pos = atEdge ? field.centerRight - const Offset(5, 0) : field.center;
  await tester.tapAt(pos, kind: PointerDeviceKind.mouse, buttons: kSecondaryMouseButton);
  await tester.pumpAndSettle();
  expect(find.text('粘贴'), findsOneWidget);
}

Finder _row(String label) => find.ancestor(of: find.text(label), matching: find.byType(InkWell)).first;
bool _enabled(WidgetTester tester, String label) => tester.widget<InkWell>(_row(label)).onTap != null;

Future<void> _choose(WidgetTester tester, String label) async {
  expect(_enabled(tester, label), isTrue);
  await tester.tap(find.text(label), kind: PointerDeviceKind.mouse);
  await tester.pumpAndSettle();
  expect(find.text('粘贴'), findsNothing);
}

Future<void> _pressPaste(WidgetTester tester) async {
  await tester.sendKeyDownEvent(LogicalKeyboardKey.controlLeft);
  await tester.sendKeyEvent(LogicalKeyboardKey.keyV);
  await tester.sendKeyUpEvent(LogicalKeyboardKey.controlLeft);
}

void main() {
  testWidgets('empty composer and empty clipboard still show a compact, dismissible menu', (tester) async {
    final controller = await _showTab(tester, _Clipboard(), dark: true);
    await _rightClick(tester, atEdge: true);
    for (final label in ['撤销', '剪切', '复制', '粘贴', '全选']) {
      expect(_enabled(tester, label), isFalse, reason: label);
    }
    final paste = tester.getRect(_row('粘贴'));
    expect(paste.width, lessThan(130));
    expect(paste.right, lessThanOrEqualTo(tester.getSize(find.byType(Scaffold)).width));
    await tester.sendKeyEvent(LogicalKeyboardKey.escape);
    await tester.pumpAndSettle();
    expect(find.text('粘贴'), findsNothing);
    await _rightClick(tester);
    await tester.tapAt(const Offset(12, 12), kind: PointerDeviceKind.mouse);
    await tester.pumpAndSettle();
    expect(find.text('粘贴'), findsNothing);
    expect(controller.text, isEmpty);
  }, variant: _windows);

  testWidgets('reopening at 150% scaling reflects the current clipboard and keeps the menu in the window', (tester) async {
    tester.view.physicalSize = const Size(1020, 930);
    tester.view.devicePixelRatio = 1.5;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    final clipboard = _Clipboard();
    final controller = await _showTab(tester, clipboard);
    await _rightClick(tester, atEdge: true);
    expect(_enabled(tester, '粘贴'), isFalse);
    await tester.sendKeyEvent(LogicalKeyboardKey.escape);
    await tester.pumpAndSettle();
    clipboard.text = '新的内容';
    await _rightClick(tester, atEdge: true);
    final bounds = tester.getRect(find.byType(Scaffold));
    for (final label in ['撤销', '剪切', '复制', '粘贴', '全选']) {
      final row = tester.getRect(_row(label));
      expect(bounds.contains(row.topLeft), isTrue);
      expect(bounds.contains(row.bottomRight), isTrue);
    }
    await _choose(tester, '粘贴');
    expect(controller.text, clipboard.text);
    expect(tester.widget<TextField>(find.byType(TextField)).focusNode!.hasFocus, isTrue);
  }, variant: _windows);

  for (final (caption, shortcut) in [('', false), ('保留配文', false), ('快捷键配文', true)]) {
    testWidgets('paste a PNG into the draft without sending (caption=$caption, shortcut=$shortcut)', (tester) async {
      final dir = Directory.current.createTempSync('ferry_menu_image_');
      addTearDown(() {
        if (dir.existsSync()) dir.deleteSync(recursive: true);
      });
      final png = File('assets/img/logo-32.png').readAsBytesSync();
      final clipboard = _Clipboard()..image = (File('${dir.path}/clipboard.png')..writeAsBytesSync(png));
      final controller = await _showTab(tester, clipboard);
      if (caption.isNotEmpty) await tester.enterText(find.byType(TextField), caption);
      if (!shortcut) {
        await _rightClick(tester);
        expect(_enabled(tester, '粘贴'), isTrue);
        expect(clipboard.imageReads, 0);
      }
      await IOOverrides.runZoned(() async {
        if (shortcut) {
          await _pressPaste(tester);
        } else {
          await tester.tap(find.text('粘贴'), kind: PointerDeviceKind.mouse);
        }
        for (var i = 0; i < 60 && find.text('剪贴板截图.png').evaluate().isEmpty; i++) {
          await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 12)));
          await tester.pump(const Duration(milliseconds: 30));
        }
      }, getSystemTempDirectory: () => dir);
      expect(find.text('粘贴'), findsNothing);
      expect(clipboard.imageReads, 1);
      expect(controller.text, caption);
      expect(find.text('剪贴板截图.png'), findsOneWidget);
      final preview = tester.widget<Image>(find.byType(Image)).image as ResizeImage;
      final draft = (preview.imageProvider as FileImage).file;
      expect(draft.readAsBytesSync(), orderedEquals(png));
      await tester.tap(find.byTooltip('移除图片'));
      await tester.pumpAndSettle();
      expect(find.text('剪贴板截图.png'), findsNothing);
      expect(controller.text, caption);
      for (var i = 0; i < 40; i++) {
        try {
          if (!draft.parent.existsSync()) break;
        } on FileSystemException catch (error) {
          // Windows 删除目录尚未完成时查询可能暂报拒绝访问。只在等待期重查，最终断言仍须确认目录消失。
          if (!Platform.isWindows || error.osError?.errorCode != 5) rethrow;
        }
        await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 12)));
        await tester.pump();
      }
      expect(draft.existsSync(), isFalse);
      expect(draft.parent.existsSync(), isFalse);
    }, variant: _windows);
  }

  testWidgets('right-click paste inserts multiline text, replaces selection, and supports undo, copy, cut and select all', (tester) async {
    final clipboard = _Clipboard()..text = '前后';
    final controller = await _showTab(tester, clipboard);
    await _rightClick(tester);
    await _choose(tester, '粘贴');
    expect(controller.text, '前后');
    expect(controller.selection, const TextSelection.collapsed(offset: 2));

    clipboard.text = '中\n文';
    controller.selection = const TextSelection.collapsed(offset: 1);
    await tester.pump(const Duration(milliseconds: 600));
    await _rightClick(tester);
    await _choose(tester, '粘贴');
    expect(controller.text, '前中\n文后');
    expect(controller.selection, const TextSelection.collapsed(offset: 4));
    await tester.pump(const Duration(milliseconds: 600));
    controller.selection = const TextSelection(baseOffset: 4, extentOffset: 1);
    clipboard.text = '替换';
    await _rightClick(tester);
    await _choose(tester, '粘贴');
    expect(controller.text, '前替换后');
    await tester.pump(const Duration(milliseconds: 600));
    await _rightClick(tester);
    await _choose(tester, '撤销');
    expect(controller.text, '前中\n文后');
    await _rightClick(tester);
    await _choose(tester, '全选');
    expect(controller.selection.textInside(controller.text), '前中\n文后');
    await _rightClick(tester);
    expect(_enabled(tester, '全选'), isFalse);
    await _choose(tester, '复制');
    expect(clipboard.text, controller.text);
    await _rightClick(tester);
    await _choose(tester, '剪切');
    expect(controller.text, isEmpty);
    expect(clipboard.text, '前中\n文后');
    await _pressPaste(tester);
    await tester.pumpAndSettle();
    expect(controller.text, '前中\n文后');
  }, variant: _windows);
}
