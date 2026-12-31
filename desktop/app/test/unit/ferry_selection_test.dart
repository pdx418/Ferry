import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:localsend_app/pages/home_page.dart';
import 'package:localsend_app/widget/ferry_setting_links.dart';
import 'package:localsend_app/widget/ferry_ui.dart';

void main() {
  var nativeFonts = false;
  setUpAll(() async {
    if (Platform.environment['FERRY_UI_SNAPSHOTS'] != '1') return;
    final path = Platform.environment['FERRY_UI_FONT'];
    final icons = Platform.environment['FERRY_UI_ICONS'];
    if (path == null || icons == null) return;
    Future<void> load(String file, String family) async {
      final loader = FontLoader(family);
      loader.addFont(File(file).readAsBytes().then(ByteData.sublistView));
      await loader.load();
    }

    await load(path, 'SnapshotUI');
    await load(icons, 'MaterialIcons');
    nativeFonts = true;
  });
  final capture = GlobalKey();
  Future<Uint8List> frame(WidgetTester tester, String name) async {
    final box = capture.currentContext!.findRenderObject()! as RenderRepaintBoundary;
    final result = await tester.runAsync(() async {
      final image = await box.toImage();
      try {
        if (Platform.environment['FERRY_UI_SNAPSHOTS'] == '1') {
          final dir = Directory('build/ferry-ui-check')..createSync(recursive: true);
          final data = (await image.toByteData(format: ui.ImageByteFormat.png))!;
          File('${dir.path}/$name.png').writeAsBytesSync(data.buffer.asUint8List());
        }
        return (await image.toByteData(format: ui.ImageByteFormat.rawRgba))!.buffer.asUint8List();
      } finally {
        image.dispose();
      }
    });
    return result!;
  }

  Widget surface({required Widget child, required Brightness brightness, bool reduced = false}) {
    return MaterialApp(
      theme: ThemeData(brightness: brightness, fontFamily: nativeFonts ? 'SnapshotUI' : null),
      home: MediaQuery(
        data: MediaQueryData(disableAnimations: reduced),
        child: Material(
          child: Center(
            child: RepaintBoundary(key: capture, child: child),
          ),
        ),
      ),
    );
  }

  for (final brightness in Brightness.values) {
    final mode = brightness.name;
    testWidgets('settings rows fill both edges and keep a rounded group in $mode', (tester) async {
      var count = 0;
      await tester.pumpWidget(
        surface(
          brightness: brightness,
          child: SizedBox(
            width: 380,
            child: FerryLinkGroup('', [
              FerrySettingLink(Icons.bolt_outlined, '免确认设置', '直接发送 0/4 · 自动接收 0/4', () => count++),
              FerrySettingLink(Icons.folder_outlined, '接收与保存', '保存位置、接收历史保留数量', () => count++),
              FerrySettingLink(Icons.schedule, '待发送', '管理待发任务和上线自动发送', () => count++, value: '0 项'),
            ]),
          ),
        ),
      );
      await tester.pumpAndSettle();
      final mouse = await tester.createGesture(kind: PointerDeviceKind.mouse);
      await mouse.addPointer();
      addTearDown(mouse.removePointer);
      final before = await frame(tester, 'settings-$mode-initial');
      final origin = tester.getTopLeft(find.byKey(capture));
      for (var i = 0; i < 3; i++) {
        final rect = tester.getRect(find.byType(FerrySettingLink).at(i));
        expect(rect.width, 380);
        await mouse.moveTo(rect.center);
        await tester.pumpAndSettle();
        final pixels = await frame(tester, 'settings-$mode-$i');
        int at(int x, int y) => (y * 380 + x) * 4;
        bool changed(int x, int y) {
          final start = at(x, y);
          return List.generate(3, (k) => pixels[start + k] != before[start + k]).any((v) => v);
        }

        for (final x in [2, 9, 370, 377]) {
          expect(changed(x, (rect.center.dy - origin.dy).floor()), isTrue, reason: 'row $i must fill x=$x');
        }
        if (i == 0) expect(changed(1, 1), isFalse);
        if (i == 2) {
          final y = (rect.bottom - origin.dy).floor() - 3;
          expect(changed(1, y), isFalse);
          expect(changed(180, y), isTrue);
        }
        await tester.tapAt(Offset(rect.left + 3, rect.center.dy));
        await tester.pumpAndSettle();
        expect(count, i + 1);
      }
    });

    for (final reduced in [false, true]) {
      testWidgets('desktop navigation keeps one highlight $mode reduced=$reduced', (tester) async {
        var tab = HomeTab.receive;
        await tester.pumpWidget(
          surface(
            brightness: brightness,
            reduced: reduced,
            child: SizedBox(
              width: 208,
              child: StatefulBuilder(
                builder: (ctx, setState) => FerrySidebarTabs(
                  currentTab: tab,
                  realtimeUnread: 2,
                  onTabSelected: (next) => setState(() => tab = next),
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
        final pill = find.descendant(of: find.byType(AnimatedPositioned), matching: find.byType(IgnorePointer));
        expect(pill, findsOneWidget);
        final start = tester.getRect(pill);
        await tester.tap(find.byIcon(HomeTab.send.icon));
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 45));
        final turn = tester.getRect(pill);
        expect(turn.top, greaterThan(start.top));
        expect(turn.size, start.size);
        final target = tester.getCenter(find.byIcon(HomeTab.send.icon)).dy;
        if (reduced) {
          expect(turn.center.dy, target);
        } else {
          expect(turn.center.dy, lessThan(target));
        }
        if (!reduced) await frame(tester, 'nav-$mode-turn');
        await tester.tap(find.byIcon(HomeTab.receive.icon));
        await tester.pump();
        if (!reduced) expect(tester.getRect(pill), turn);
        for (var i = 0; i < 8; i++) {
          await tester.pump(const Duration(milliseconds: 32));
          expect(pill, findsOneWidget);
          final now = tester.getRect(pill);
          expect(now.size, start.size);
          expect(now.top, inInclusiveRange(start.top, turn.top));
          if (!reduced) await frame(tester, 'nav-$mode-back$i');
        }
        expect(tester.getRect(pill), start);
        await tester.sendKeyEvent(LogicalKeyboardKey.tab);
        await tester.sendKeyEvent(LogicalKeyboardKey.tab);
        await tester.sendKeyEvent(LogicalKeyboardKey.space);
        await tester.pumpAndSettle();
        expect(tab, HomeTab.send);
        expect(tester.getRect(pill).center.dy, target);
        expect(tester.getSemantics(find.text(HomeTab.send.label)).getSemanticsData().flagsCollection.isSelected, ui.Tristate.isTrue);
        if (!reduced) await frame(tester, 'nav-$mode-keyboard');
      });
      testWidgets('one pill on fast return and keyboard activation $mode reduced=$reduced', (tester) async {
        var selected = 0;
        var taps = 0;
        await tester.pumpWidget(
          surface(
            brightness: brightness,
            reduced: reduced,
            child: StatefulBuilder(
              builder: (ctx, setState) => FerrySlidingSegmented<int>(
                values: const [0, 1, 2],
                value: selected,
                onChanged: (i) => setState(() {
                  selected = i;
                  taps++;
                }),
                itemBuilder: (context, item, active, hover) => SizedBox(
                  width: [80.0, 120.0, 94.0][item],
                  height: 40,
                  child: Center(child: Text(['A', 'B', 'C'][item])),
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
        final pill = find.descendant(of: find.byType(AnimatedPositioned), matching: find.byType(IgnorePointer));
        Rect location() {
          expect(pill, findsOneWidget);
          return tester.getRect(pill);
        }

        final first = location();
        const step = Duration(milliseconds: 32);
        var index = 0;
        Future<void> advance() async {
          await tester.pump(step);
          final pos = location();
          expect(pos.left, inInclusiveRange(first.left, first.left + 80.01));
          expect(pos.width, inInclusiveRange(79.99, 120.01));
          if (!reduced) await frame(tester, 'seg-$mode-${(index++).toString().padLeft(2, '0')}');
        }

        await tester.sendKeyEvent(LogicalKeyboardKey.tab);
        await tester.pumpAndSettle();
        await tester.sendKeyEvent(LogicalKeyboardKey.tab);
        await tester.pumpAndSettle();
        await tester.sendKeyEvent(LogicalKeyboardKey.enter);
        await tester.pump();
        await tester.pump();
        expect(selected, 1);
        expect(taps, 1);
        await advance();
        if (reduced) {
          expect(location().left, first.left + 80);
        } else {
          expect(location().left, greaterThan(first.left));
          expect(location().left, lessThan(first.left + 80));
        }
        final turning = location();
        await tester.tap(find.text('A'));
        await tester.pump();
        await tester.pump();
        if (!reduced) expect(location().left, closeTo(turning.left, .01));
        for (var i = 0; i < 8; i++) {
          await advance();
        }
        expect(location(), first);
        expect(selected, 0);
        await tester.sendKeyEvent(LogicalKeyboardKey.space);
        await tester.pump();
        await tester.pump();
        expect(selected, 1);
        for (var i = 0; i < 8; i++) {
          await advance();
        }
        expect(location().left, first.left + 80);
        expect(location().width, 120);
        expect(taps, 3);
        expect(tester.getSemantics(find.text('B')).getSemanticsData().flagsCollection.isSelected, ui.Tristate.isTrue);
        expect(tester.takeException(), isNull);
      });
    }
  }
}
