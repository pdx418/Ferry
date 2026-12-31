import 'dart:async';
import 'dart:io';

import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/pages/remote/remote_deploy_page.dart';
import 'package:localsend_app/pages/remote/remote_emqx_page.dart';
import 'package:localsend_app/pages/remote/remote_links_page.dart';
import 'package:localsend_app/pages/remote/remote_page.dart';
import 'package:localsend_app/pages/remote/remote_pair_page.dart';
import 'package:localsend_app/pages/remote/remote_routes.dart';
import 'package:localsend_app/pages/remote/remote_traffic_page.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_controller.dart';
import 'package:localsend_app/provider/remote/remote_runtime.dart' show ferryRemote;
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/provider/remote/remote_store.dart';
import 'package:localsend_app/util/remote_privacy.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/remote_transfers.dart';
import 'package:pretty_qr_code/pretty_qr_code.dart';

void main() {
  test('对方授权、流量限制与离线分别提示', () {
    expect(blockedReason('peerRelay'), contains('等待对方允许加密中转'));
    expect(blockedReason('peerMobile'), contains('等待对方允许使用移动数据'));
    expect(blockedReason('peerLimit'), contains('对方的中转用量'));
    expect(blockedReason('peer'), contains('上线'));
    expect(blockedReason('peerWaiting'), isNot(contains('上线')));
  });

  test('失败提示只附本机出口检测结论，兼容旧任务', () {
    String hint(String mapping, {String reason = 'directOnly'}) => RemoteTask({'phase': 'blocked', 'reason': reason, 'mapping': mapping}).blockedHint;
    expect(hint('same'), contains('本次没有使用中转'));
    expect(hint('same'), contains('地址和端口一致'));
    expect(hint('portChanged'), contains('地址相同，端口不同'));
    expect(hint('addressChanged'), contains('出口地址不同'));
    expect(hint('unstable'), contains('地址或端口发生变化'));
    expect(hint('portChanged', reason: 'mobile'), blockedReason('mobile'));
    expect(hint('different', reason: 'relay'), contains('地址或端口不同'));
    expect(hint('insufficient', reason: 'peerRelay'), contains('样本不足'));
    expect(hint('same', reason: 'mobile'), blockedReason('mobile'));
    expect(hint('192.0.2.1'), blockedReason('directOnly'));
    expect(RemoteTask({'phase': 'blocked', 'reason': 'directOnly'}).blockedHint, blockedReason('directOnly'));
  });

  late Directory root;
  late RemoteController controller;
  var closed = false;
  late RemoteJson snapshot;
  late List<String> ops;
  Future<Object?> Function(String op, RemoteJson args)? handle;
  const deployed = {
    'domain': 'ferry.example.invalid',
    'id': 'test',
    'deployed': true,
    'owner': true,
    'enabled': true,
    'online': true,
    'connected': true,
    'limit': 10000000000,
    'usage': 8000000000,
  };
  Future<Object?> api(String op, [RemoteJson args = const {}]) async {
    if (op == 'state') return snapshot;
    ops.add(op);
    return handle?.call(op, args);
  }

  setUp(() {
    closed = false;
    root = (Directory('build')..createSync(recursive: true)).createTempSync('remote_ui_').absolute;
    ops = [];
    snapshot = {};
    handle = null;
    controller = RemoteController(
      store: RemoteStore(root),
      call: api,
      notify: (_) {},
      defaultDirectory: () async => root.path,
      publish: (task, paths) async => paths,
    )..ready = true;
  });
  tearDown(() {
    if (!closed) controller.dispose();
    root.deleteSync(recursive: true);
  });

  Future<void> page(WidgetTester tester, Widget page, {bool dark = false, Size size = const Size(900, 950)}) async {
    controller.state = RemoteState(snapshot);
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = size;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    await tester.pumpWidget(MaterialApp(theme: dark ? ThemeData.dark() : ThemeData.light(), home: page));
    await tester.pump();
  }

  Future<void> tap(WidgetTester tester, String label) async {
    final match = find.text(label).first;
    await tester.ensureVisible(match);
    await tester.pumpAndSettle();
    await tester.tap(match);
    await tester.pumpAndSettle();
  }

  const singleAccount = {
    'accounts': [
      {'id': 'a', 'name': '测试账号'},
    ],
    'expiresOn': null,
  };
  const multipleAccounts = {
    'accounts': [
      {'id': 'a', 'name': '个人账号'},
      {'id': 'b', 'name': '工作账号'},
    ],
  };
  const freeAddress = 'ferry.personal.workers.dev';

  Future<void> enterToken(WidgetTester tester, [String token = 'test-credential']) async {
    await tester.enterText(find.byType(TextField), token);
    await tester.pump();
  }

  Future<void> closeDeployment(WidgetTester tester) async {
    await tester.pumpWidget(const SizedBox());
    controller.dispose();
    closed = true;
  }

  testWidgets('默认免费授权与自有域名使用不同模板，切换清空输入，不会自动发送 Token', (tester) async {
    final requests = <RemoteJson>[];
    handle = (op, args) async {
      requests.add(RemoteJson.of(args));
      return 'https://wrong.invalid/';
    };
    await page(tester, RemoteDeployPage(controller), size: const Size(360, 790));
    expect(find.textContaining('workers.dev'), findsOneWidget);
    expect(find.textContaining('账号前缀'), findsOneWidget);
    for (final label in ['免费地址', '自有域名']) {
      final item = find.text(label);
      expect(tester.widget<Text>(item).style!.fontFamily, Theme.of(tester.element(item)).textTheme.bodyMedium!.fontFamily);
    }
    await tap(tester, '创建部署 Token');
    expect(find.text('无法打开 Cloudflare 授权页。'), findsOneWidget);
    await enterToken(tester);
    await tap(tester, '自有域名');
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, isEmpty);
    await tap(tester, '创建部署 Token');
    expect(ops, ['tokenUrl', 'tokenUrl']);
    expect(requests, [
      {'mode': 'workers'},
      <String, dynamic>{},
    ]);
    expect(controller.store.preferences.existsSync(), false);
  });

  testWidgets('免费模式粘贴后须明确点击，单账号自动部署一次，生成地址与撤销提醒跨重启保留', (tester) async {
    final requests = <RemoteJson>[];
    final inputs = <RemoteJson>[];
    handle = (op, args) async {
      requests.add(RemoteJson.of(args));
      inputs.add(args);
      if (op == 'accounts') return singleAccount;
      snapshot = {...deployed, 'domain': freeAddress};
      return null;
    };
    await page(tester, RemotePage(controller));
    await tap(tester, '国外线路 · Cloudflare');
    await tap(tester, '开始部署');
    await enterToken(tester, '  test-credential  ');
    await tester.testTextInput.receiveAction(TextInputAction.done);
    await tester.pumpAndSettle();
    expect(ops, isEmpty);
    final button = find.text('一键部署');
    await tester.tap(button);
    await tester.tap(button);
    await tester.pumpAndSettle();
    expect(ops, ['accounts', 'deploy']);
    expect(requests, [
      {'token': 'test-credential'},
      {'mode': 'workers', 'token': 'test-credential', 'accountId': 'a', 'allowRelay': false},
    ]);
    expect(inputs.every((input) => !input.containsKey('token')), true);
    expect(find.text(freeAddress), findsOneWidget);
    expect(find.text('部署成功'), findsOneWidget);
    expect(find.text('前往 Cloudflare 撤销'), findsOneWidget);
    expect(ClipboardPrivacy.paused, false);
    expect(controller.store.preferences.readAsStringSync(), isNot(contains('test-credential')));
    expect((RemoteStore(root)..loadSettings()).remindRevocation, freeAddress);
    await closeDeployment(tester);
  });

  testWidgets('免费入口不可达时先警告，单账号也要确认，返回时清空上次的判断', (tester) async {
    handle = (op, args) async {
      if (op == 'accounts') return {...singleAccount, 'networkWarning': true};
      snapshot = {...deployed, 'domain': freeAddress};
      return null;
    };
    await page(tester, RemoteDeployPage(controller), dark: true, size: const Size(380, 710));
    await enterToken(tester);
    await tap(tester, '一键部署');
    expect(ops, ['accounts']);
    expect(find.textContaining('尚未创建服务'), findsOneWidget);
    expect(find.textContaining('多个账号'), findsNothing);
    await tap(tester, '返回');
    expect(find.textContaining('尚未创建服务'), findsNothing);
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, isEmpty);
    await enterToken(tester);
    await tap(tester, '一键部署');
    expect(ops, ['accounts', 'accounts']);
    await tap(tester, '继续部署');
    expect(ops, ['accounts', 'accounts', 'deploy']);
    await closeDeployment(tester);
  });

  testWidgets('多账号不暗选，用户选择后才在指定账号部署，并沿用中转授权', (tester) async {
    RemoteJson? sent;
    handle = (op, args) async {
      if (op == 'accounts') return multipleAccounts;
      sent = RemoteJson.of(args);
      snapshot = {...deployed, 'domain': freeAddress};
      return null;
    };
    await page(tester, RemotePage(controller), dark: true);
    await tap(tester, '国外线路 · Cloudflare');
    await tap(tester, '开始部署');
    await tester.tap(find.byType(Switch));
    await tester.pumpAndSettle();
    await tap(tester, '允许中转');
    await enterToken(tester);
    await tap(tester, '一键部署');
    expect(ops, ['accounts']);
    expect(find.text('选择部署账号'), findsOneWidget);
    expect(tester.widget<FerrySwitchRow>(find.byType(FerrySwitchRow)).value, true);
    await tap(tester, '一键部署');
    expect(ops, ['accounts']);
    await tap(tester, '工作账号');
    await tap(tester, '一键部署');
    expect(ops, ['accounts', 'deploy']);
    expect(sent, {'mode': 'workers', 'token': 'test-credential', 'accountId': 'b', 'allowRelay': true});
    await closeDeployment(tester);
  });

  testWidgets('空账号、名单缺项、重复账号、已过期与无效响应都清空输入并拒绝部署', (tester) async {
    await page(tester, RemoteDeployPage(controller));
    for (final value in [
      {'accounts': []},
      {
        'accounts': [
          {'id': 'a', 'name': '个人账号'},
          {'name': '缺少编号'},
        ],
      },
      {
        'accounts': [
          {'id': 'a', 'name': '个人账号'},
          {'id': 'a', 'name': '重复编号'},
        ],
      },
      {...singleAccount, 'expiresOn': '2020-01-01T00:00:00Z'},
      {...singleAccount, 'expiresOn': 'invalid'},
      null,
    ]) {
      handle = (op, args) async => value;
      await enterToken(tester);
      await tap(tester, '一键部署');
      expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, isEmpty);
    }
    handle = (op, args) async => throw const RemoteError('意外回显 test-credential');
    await enterToken(tester);
    await tap(tester, '一键部署');
    expect(find.textContaining('test-credential'), findsNothing);
    expect(find.textContaining('授权或部署失败'), findsOneWidget);
    expect(ops, List.filled(7, 'accounts'));
    expect(controller.store.preferences.existsSync(), false);
  });

  testWidgets('多账号选择期间到期会清除授权并回到空输入', (tester) async {
    handle = (op, args) async => {...multipleAccounts, 'expiresOn': DateTime.now().toUtc().add(const Duration(seconds: 20)).toIso8601String()};
    await page(tester, RemoteDeployPage(controller));
    await enterToken(tester);
    await tap(tester, '一键部署');
    await tap(tester, '工作账号');
    await tester.pump(const Duration(seconds: 21));
    expect(find.textContaining('Token 已过期'), findsOneWidget);
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, isEmpty);
    expect(ops, ['accounts']);
  });

  testWidgets('切换授权模式、取消验证或退页时废弃在途请求，迟到的单账号不能继续部署', (tester) async {
    late Completer<Object?> response;
    late RemoteJson pending;
    handle = (op, args) async {
      pending = args;
      return response.future;
    };
    await page(tester, RemotePage(controller));
    await tap(tester, '国外线路 · Cloudflare');
    await tap(tester, '开始部署');
    for (final action in ['自有域名', '取消验证', '退出']) {
      response = Completer();
      await enterToken(tester);
      await tester.tap(find.text('一键部署'));
      await tester.pump();
      expect(find.text('正在检查网络和账号'), findsOneWidget);
      if (action == '退出') {
        await tester.tap(find.byIcon(Icons.arrow_back_rounded));
      } else {
        await tester.tap(find.text(action));
      }
      await tester.pump();
      expect(pending.containsKey('token'), false);
      response.complete(singleAccount);
      await tester.pumpAndSettle();
      if (action == '自有域名') {
        expect(find.text('选择域名'), findsOneWidget);
        await tap(tester, '免费地址');
      }
    }
    expect(ops, List.filled(3, 'accounts'));
    expect(ClipboardPrivacy.paused, false);
    expect(controller.store.preferences.existsSync(), false);
  });

  testWidgets('部署中需再次确认才能取消，保留撤销提示，不保存凭证', (tester) async {
    final result = Completer<Object?>();
    snapshot = {'deployStep': ''};
    handle = (op, args) async {
      if (op == 'accounts') return singleAccount;
      if (op == 'deploy') return result.future;
      if (op == 'cancelDeploy') result.completeError(const RemoteError('已取消部署。'));
      return null;
    };
    await page(tester, RemotePage(controller));
    await tap(tester, '国外线路 · Cloudflare');
    await tap(tester, '开始部署');
    await enterToken(tester);
    await tester.tap(find.text('一键部署'));
    await tester.pump();
    expect(find.text('正在部署'), findsOneWidget);
    expect(find.text('自有域名'), findsNothing);
    await tester.tap(find.byIcon(Icons.arrow_back_rounded));
    await tester.pump();
    await tester.tap(find.text('继续部署'));
    await tester.pump();
    expect(ops, ['accounts', 'deploy']);
    await tester.tap(find.text('取消部署'));
    await tester.pump();
    await tester.tap(find.text('确认取消'));
    await tester.pump();
    expect(ops, ['accounts', 'deploy']);
    expect(find.text('正在取消部署…'), findsOneWidget);
    snapshot = {'deployStep': '核验部署凭证'};
    await controller.refresh();
    await tester.pumpAndSettle();
    expect(ops, ['accounts', 'deploy', 'cancelDeploy']);
    expect(find.text('已取消部署。'), findsOneWidget);
    expect(find.text('前往 Cloudflare 撤销'), findsOneWidget);
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, isEmpty);
    expect(controller.store.preferences.readAsStringSync(), isNot(contains('test-credential')));
    expect((RemoteStore(root)..loadSettings()).remindRevocation, 'workers.dev');
    await tap(tester, '我已处理');
    await tap(tester, '关闭提醒');
    expect(find.text('前往 Cloudflare 撤销'), findsNothing);
    expect((RemoteStore(root)..loadSettings()).remindRevocation, isNull);
    await closeDeployment(tester);
  });

  testWidgets('切换到另一域名时不把完整地址拼到错误域名，退回后清空原授权', (tester) async {
    final zones = {
      'zones': [
        {'id': 'first', 'name': 'first.invalid', 'accountId': 'a', 'accountName': '个人账号'},
        {'id': 'second', 'name': 'second.invalid', 'accountId': 'b', 'accountName': '工作账号'},
      ],
    };
    late RemoteJson original;
    handle = (op, args) async {
      original = args;
      return zones;
    };
    await page(tester, RemoteDeployPage(controller));
    await tap(tester, '自有域名');
    await enterToken(tester);
    await tap(tester, '选择域名');
    await tester.enterText(find.byType(TextField), 'files.first.invalid');
    await tester.pump();
    await tap(tester, 'first.invalid');
    await tap(tester, 'second.invalid');
    expect(find.textContaining('所选域名 second.invalid'), findsOneWidget);
    await tap(tester, '一键部署');
    expect(ops, ['zones']);
    await tester.enterText(find.byType(TextField), 'files');
    await tester.pump();
    expect(find.text('files.second.invalid'), findsOneWidget);
    await tap(tester, '返回');
    expect(original.containsKey('token'), false);
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, isEmpty);
    expect(controller.store.preferences.existsSync(), false);
  });

  testWidgets('核验过程中本机已加入其他服务，不能继续自动部署覆盖绑定', (tester) async {
    handle = (op, args) async {
      snapshot = {...deployed, 'owner': false};
      return singleAccount;
    };
    await page(tester, RemoteDeployPage(controller));
    await enterToken(tester);
    await tap(tester, '一键部署');
    expect(ops, ['accounts']);
    expect(find.textContaining('本机服务或配对状态已变化'), findsOneWidget);
    expect(controller.store.preferences.existsSync(), false);
  });

  testWidgets('较早的域名核验不能回填到后一次免费账号选择', (tester) async {
    final zones = Completer<Object?>();
    handle = (op, args) async => op == 'zones' ? await zones.future : multipleAccounts;
    await page(tester, RemoteDeployPage(controller));
    await tap(tester, '自有域名');
    await enterToken(tester);
    await tester.tap(find.text('选择域名'));
    await tester.pump();
    await tester.tap(find.text('免费地址'));
    await tester.pumpAndSettle();
    await enterToken(tester, 'new-token');
    await tap(tester, '一键部署');
    await tap(tester, '工作账号');
    zones.complete({
      'zones': [
        {'id': 'old', 'name': 'old.invalid', 'accountId': 'old'},
      ],
    });
    await tester.pumpAndSettle();
    expect(find.text('选择部署账号'), findsOneWidget);
    expect(find.text('old.invalid'), findsNothing);
    expect(ops, ['zones', 'accounts']);
    await tap(tester, '自有域名');
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, isEmpty);
  });

  testWidgets('部署异常清除凭证，重新部署可以恢复，失败期间只记通用撤销提醒', (tester) async {
    final requests = <RemoteJson>[];
    handle = (op, args) async {
      if (op == 'accounts') return singleAccount;
      requests.add(args);
      if (requests.length == 1) throw const RemoteError('部署失败 test-credential');
      snapshot = {...deployed, 'domain': freeAddress};
      return null;
    };
    await page(tester, RemotePage(controller));
    await tap(tester, '国外线路 · Cloudflare');
    await tap(tester, '开始部署');
    await enterToken(tester);
    await tap(tester, '一键部署');
    expect(requests.single.containsKey('token'), false);
    expect(find.textContaining('test-credential'), findsNothing);
    expect(find.textContaining('授权或部署失败'), findsOneWidget);
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, isEmpty);
    expect((RemoteStore(root)..loadSettings()).remindRevocation, 'workers.dev');
    await enterToken(tester, 'new-token');
    await tap(tester, '一键部署');
    expect(ops, ['accounts', 'deploy', 'accounts', 'deploy']);
    expect(find.text('部署成功'), findsOneWidget);
    expect((RemoteStore(root)..loadSettings()).remindRevocation, freeAddress);
    await closeDeployment(tester);
  });

  testWidgets('自动分配地址后中途退出，重启仅从管理员的服务状态恢复撤销提醒', (tester) async {
    RemoteStore(root).setSettings(remind: 'workers.dev');
    controller.store.loadSettings();
    snapshot = {...deployed, 'domain': freeAddress};
    await page(tester, RemotePage(controller));
    expect(find.text('部署成功'), findsOneWidget);
    expect(find.textContaining('撤销用于 $freeAddress 的授权'), findsOneWidget);
    snapshot = {...snapshot, 'owner': false};
    await controller.refresh();
    await tester.pumpAndSettle();
    expect(find.text('部署成功'), findsNothing);
    expect(find.textContaining('撤销用于 $freeAddress 的授权'), findsNothing);
  });

  testWidgets('普通主按钮和两种部署模式的文字与图标在悬停前后均清晰，禁用态不变', (tester) async {
    // Model a desktop pointer even though the form helpers also synthesize touch taps.
    final previousStrategy = FocusManager.instance.highlightStrategy;
    FocusManager.instance.highlightStrategy = FocusHighlightStrategy.alwaysTraditional;
    addTearDown(() => FocusManager.instance.highlightStrategy = previousStrategy);
    handle = (op, args) async => {
      'zones': [
        {'id': 'z', 'name': 'example.invalid', 'accountId': 'a'},
      ],
    };
    for (final p in [FerryPalette.light, FerryPalette.dark]) {
      void check(String label, {bool disabled = false}) {
        final button = find.ancestor(of: find.text(label), matching: find.byType(FerryButton));
        final color = tester.widget<Text>(find.text(label)).style!.color!;
        expect(tester.widget<Icon>(find.descendant(of: button, matching: find.byType(Icon))).color, color);
        expect(color, disabled ? p.text3 : (p.isDark ? p.bg : Colors.white));
        if (disabled) return;
        for (final background in [p.accent, p.accentHover]) {
          final fg = color.computeLuminance() + 0.05;
          final bg = background.computeLuminance() + 0.05;
          expect(fg > bg ? fg / bg : bg / fg, greaterThanOrEqualTo(4.5));
        }
      }

      Future<void> checkHover(String label) async {
        final button = find.ancestor(of: find.text(label), matching: find.byType(FerryButton));
        await tester.ensureVisible(button);
        await tester.pumpAndSettle();
        expect(button.hitTestable(), findsOneWidget);
        Color? actualFill() {
          final container = find.descendant(of: button, matching: find.byType(AnimatedContainer));
          return (tester.widget<AnimatedContainer>(container).decoration! as BoxDecoration).color;
        }

        check(label);
        expect(actualFill(), p.accent);
        final mouse = await tester.createGesture(kind: PointerDeviceKind.mouse);
        await mouse.addPointer(location: Offset.zero);
        try {
          await mouse.moveTo(tester.getCenter(button));
          await tester.pumpAndSettle();
          expect(actualFill(), p.accentHover);
          check(label);
        } finally {
          await mouse.removePointer();
          await tester.pumpAndSettle();
        }
        expect(actualFill(), p.accent);
      }

      await page(tester, RemoteDeployPage(controller), dark: p.isDark);
      check('一键部署', disabled: true);
      await enterToken(tester);
      await checkHover('一键部署');
      await tap(tester, '自有域名');
      check('选择域名', disabled: true);
      await enterToken(tester);
      await checkHover('选择域名');
      await tap(tester, '选择域名');
      await checkHover('一键部署');
      await tester.enterText(find.byType(TextField), '-');
      await tester.pump();
      check('一键部署', disabled: true);
      await page(
        tester,
        Scaffold(
          body: FerryButton(label: '普通操作', icon: Icons.done, onTap: () {}),
        ),
        dark: p.isDark,
      );
      await checkHover('普通操作');
      await tester.pumpWidget(const SizedBox());
    }
  }, variant: TargetPlatformVariant.only(TargetPlatform.windows));

  testWidgets('深浅主题下远程开关说明与卡片对比度不低于 4.5，原有设置保持默认颜色', (tester) async {
    handle = (op, args) async {
      expect(op, 'zones');
      return {
        'zones': [
          {'id': 'z', 'name': 'example.invalid', 'accountId': 'a'},
        ],
      };
    };
    for (final p in [FerryPalette.light, FerryPalette.dark]) {
      void checkDescriptions(int count) {
        final rows = tester.widgetList<FerrySwitchRow>(find.byType(FerrySwitchRow));
        expect(rows, hasLength(count));
        for (final row in rows) {
          final color = tester.widget<Text>(find.text(row.description!)).style!.color!;
          expect(color, p.text2, reason: row.label);
          final text = color.computeLuminance() + 0.05;
          final card = p.card.computeLuminance() + 0.05;
          expect(text > card ? text / card : card / text, greaterThanOrEqualTo(4.5), reason: row.label);
        }
      }

      snapshot = {};
      await page(tester, RemoteDeployPage(controller), dark: p.isDark);
      checkDescriptions(1);
      await tap(tester, '自有域名');
      await tester.enterText(find.byType(TextField), 'test-only');
      await tester.pump();
      await tap(tester, '选择域名');
      checkDescriptions(1);
      snapshot = deployed;
      await page(tester, RemotePage(controller), dark: p.isDark, size: const Size(900, 1600));
      checkDescriptions(1);
      expect(find.text('启用远程互传'), findsOneWidget);
      expect(find.text('每次询问接收目录'), findsNothing);
      await page(tester, RemoteTrafficPage(controller), dark: p.isDark, size: const Size(900, 1800));
      checkDescriptions(3);
      await page(tester, RemoteLinksPage(controller), dark: p.isDark);
      checkDescriptions(1);
      await page(
        tester,
        const Scaffold(
          body: FerrySwitchRow(label: '旧设置', description: '默认说明', value: false, onChanged: null),
        ),
        dark: p.isDark,
      );
      expect(tester.widget<Text>(find.text('默认说明')).style!.color, p.text3);
      await tester.pumpWidget(const SizedBox());
    }
  });

  testWidgets('自有域名读取区域，核对完整地址，清空 Token 并持久提醒', (tester) async {
    const credential = 'one-time-test-authorization';
    handle = (op, args) async {
      expect(args['token'], credential);
      if (op == 'zones') {
        return {
          'zones': [
            {'id': 'z', 'name': 'example.invalid', 'accountId': 'a', 'accountName': '授权账号'},
          ],
        };
      }
      if (op == 'deploy') {
        expect(args['domain'], 'ferry.example.invalid');
        expect(args['allowRelay'], false);
        expect(args['accountId'], 'a');
        expect(args['zoneId'], 'z');
        snapshot = deployed;
      }
      return null;
    };
    await page(tester, RemotePage(controller));
    await tap(tester, '国外线路 · Cloudflare');
    await tap(tester, '开始部署');
    await tap(tester, '自有域名');
    expect(ClipboardPrivacy.paused, true);
    expect(tester.widget<TextField>(find.byType(TextField)).obscureText, true);
    await tester.enterText(find.byType(TextField), credential);
    await tester.pump();
    await tap(tester, '选择域名');
    expect(find.text('ferry.example.invalid'), findsOneWidget);
    await tester.enterText(find.byType(TextField), '-x');
    await tester.pump();
    expect(find.textContaining('首尾不能'), findsOneWidget);
    await tester.enterText(find.byType(TextField), 'ferry.other.invalid');
    await tester.pump();
    expect(find.textContaining('所选域名'), findsOneWidget);
    await tap(tester, '一键部署');
    expect(ops, ['zones']);
    await tester.enterText(find.byType(TextField), 'Ferry.Example.Invalid');
    await tester.pump();
    await tap(tester, '一键部署');
    expect(ops, ['zones', 'deploy']);
    expect(ClipboardPrivacy.paused, false);
    expect(find.text('前往 Cloudflare 撤销'), findsOneWidget);
    expect(controller.store.preferences.readAsStringSync(), isNot(contains(credential)));
    expect((RemoteStore(root)..loadSettings()).remindRevocation, deployed['domain']);
    await tap(tester, '我已处理');
    await tap(tester, '关闭提醒');
    expect((RemoteStore(root)..loadSettings()).remindRevocation, isNull);
    // 部署会开启原生引擎的持续轮询，须在 Flutter 校验定时器前关停。
    await tester.pumpWidget(const SizedBox());
    controller.dispose();
    closed = true;
  });

  testWidgets('未找到可用域名时说明授权和接入检查，并引导切换免费地址', (tester) async {
    handle = (op, args) async => {'zones': []};
    await page(tester, RemoteDeployPage(controller));
    await tap(tester, '自有域名');
    await enterToken(tester);
    await tap(tester, '选择域名');
    expect(find.textContaining('没有域名可切换到「免费地址」'), findsOneWidget);
    expect(find.textContaining('核对接入状态和授权范围'), findsOneWidget);
    await tap(tester, '免费地址');
    expect(find.textContaining('未找到已授权的可用域名'), findsNothing);
    expect(find.text('一键部署'), findsOneWidget);
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, isEmpty);
    expect(ops, ['zones']);
  });

  testWidgets('错误授权不会保留输入，也不会进入部署', (tester) async {
    handle = (_, _) async => throw const RemoteError('授权被拒绝');
    await page(tester, RemotePage(controller), dark: true);
    await tap(tester, '国外线路 · Cloudflare');
    await tap(tester, '开始部署');
    await tap(tester, '自有域名');
    await tester.enterText(find.byType(TextField), 'temporary');
    await tester.pump(const Duration(seconds: 1));
    await tap(tester, '选择域名');
    expect(find.text('授权被拒绝'), findsOneWidget);
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, isEmpty);
    await tester.tap(find.byType(TextField));
    await tester.pump(const Duration(seconds: 1));
    await tester.sendKeyDownEvent(LogicalKeyboardKey.controlLeft);
    await tester.sendKeyEvent(LogicalKeyboardKey.keyZ);
    await tester.sendKeyUpEvent(LogicalKeyboardKey.controlLeft);
    await tester.pump();
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, isEmpty);
    expect(ops, ['zones']);
  });

  testWidgets('邀请码限时，刷新先作废旧码，绑定前必须主动确认', (tester) async {
    snapshot = deployed;
    final expiry = DateTime.now().millisecondsSinceEpoch + 120000;
    handle = (op, args) async {
      if (op == 'invite') {
        snapshot = {
          ...deployed,
          'pair': {'role': 'host', 'phase': 'waiting', 'code': 'pair-data-test', 'expires': expiry},
        };
      }
      if (op == 'deny') snapshot = deployed;
      if (op == 'confirm') {
        snapshot = {
          ...deployed,
          'pair': {'phase': 'activating', 'role': 'host', 'code': 'pair-data-test', 'expires': expiry},
        };
      }
      return null;
    };
    await page(tester, RemotePairPage(controller, host: true), dark: true, size: const Size(390, 860));
    await tester.pumpAndSettle();
    expect(find.byType(PrettyQrView), findsOneWidget);
    snapshot = {
      ...deployed,
      'pair': {'phase': 'expired', 'role': 'host'},
    };
    await controller.refresh();
    await tester.pump();
    expect(find.byType(PrettyQrView), findsNothing);
    await tap(tester, '刷新邀请码');
    expect(ops, ['invite', 'deny', 'invite']);
    snapshot = {
      ...deployed,
      'pair': {'phase': 'confirm', 'role': 'host', 'digits': '012345', 'name': '手机', 'expires': expiry},
    };
    await controller.refresh();
    await tester.pump();
    expect(find.text('012345'), findsOneWidget);
    expect(ops, isNot(contains('confirm')));
    await tester.ensureVisible(find.text('确认绑定'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('确认绑定'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 200));
    expect(find.text('正在完成绑定'), findsOneWidget);
    expect(find.byType(PrettyQrView), findsNothing);
    expect(find.text('确认绑定'), findsNothing);
    snapshot = {
      ...deployed,
      'peers': [
        {'id': 'peer', 'binding': 'a', 'name': '手机'},
      ],
    };
    await controller.refresh();
    await tester.pumpAndSettle();
    expect(find.text('绑定成功'), findsOneWidget);
    expect(find.byType(PrettyQrView), findsNothing);
    await tester.pumpWidget(const SizedBox());
  });

  test('旧收据缺少通道时只展示线路，已核实通道的收据保留直连和中转区别', () {
    expect(RemoteTask({'line': 'emqx'}).channel, 'EMQX');
    expect(RemoteTask({'line': 'emqx', 'route': 'relay'}).channel, 'EMQX 加密中转');
    expect(RemoteTask({'line': 'cloud', 'route': 'direct'}).channel, 'Cloudflare 直连');
    expect(RemoteTask({'line': 'cloud', 'personal': true}).channel, '个人自建');
  });

  testWidgets('窄屏切换个人服务器与 Tunnel 会清空上次地址和邀请码', (tester) async {
    await page(tester, RemotePairPage(controller, host: false, personal: true), size: const Size(345, 760));
    final fields = find.byType(TextField);
    expect(fields, findsNWidgets(2));
    await tester.enterText(fields.first, 'ferry.example.org');
    await tester.enterText(fields.last, 'fixture');
    await tap(tester, '域名 + Tunnel');
    expect(find.textContaining('公开主机名'), findsOneWidget);
    for (final field in tester.widgetList<TextField>(fields)) {
      expect(field.controller!.text, isEmpty);
    }
    expect(ops, isEmpty);
    expect(tester.takeException(), isNull);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('加入端只有连上服务后才显示等待另一台设备', (tester) async {
    const waiting = {'role': 'join', 'phase': 'waiting'};
    snapshot = {'online': false, 'pair': waiting};
    await page(tester, RemotePairPage(controller, host: false), size: const Size(350, 650));
    expect(find.text('等待网络恢复'), findsOneWidget);
    expect(find.text('等待另一台设备'), findsNothing);
    snapshot = {'online': true, 'pair': waiting, 'error': '未能解析私人服务域名，正在重试。'};
    await controller.refresh();
    await tester.pump();
    expect(find.text('正在连接私人服务'), findsOneWidget);
    expect(find.text('未能解析私人服务域名，正在重试。'), findsOneWidget);
    expect(find.text('等待另一台设备'), findsNothing);
    snapshot = {'online': true, 'connected': true, 'pair': waiting};
    await controller.refresh();
    await tester.pump();
    expect(find.text('等待另一台设备'), findsOneWidget);
    expect(find.text('正在连接私人服务'), findsNothing);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('使用邀请码的加入端只显示核对数字，拒绝时发出 deny', (tester) async {
    snapshot = {'enabled': true};
    const invitation = 'ferry://join/ferry.personal.workers.dev/host/id/test-value/1800000000000';
    handle = (op, args) async {
      if (op == 'join') {
        expect(args['code'], invitation);
        snapshot = {
          'pair': {'role': 'join', 'phase': 'confirm', 'digits': '674210', 'name': '电脑'},
        };
      } else if (op == 'deny') {
        snapshot = {};
      }
      return null;
    };
    await page(tester, RemoteDevicesPage(controller));
    await tap(tester, '加入国外线路配对');
    await tester.enterText(find.byType(TextField), invitation);
    await tester.pump();
    await tester.tap(find.text('加入配对').last);
    await tester.pumpAndSettle();
    expect(find.text('674210'), findsOneWidget);
    expect(find.text('确认绑定'), findsNothing);
    await tap(tester, '拒绝本次绑定');
    expect(ops, ['join', 'deny']);
    expect(find.text('加入国外线路配对'), findsOneWidget);
  });

  testWidgets('部署端能单独撤销非直连成员的服务资格，不能将此成员选作传输目标', (tester) async {
    snapshot = {
      ...deployed,
      'otherMembers': [
        {'id': 'not-bound', 'name': '服务成员', 'online': true},
      ],
    };
    handle = (op, args) async {
      expect(op, 'remove');
      expect(args, {'peer': 'not-bound', 'member': true, 'line': 'cloud'});
      snapshot = deployed;
      return null;
    };
    await page(tester, RemoteDevicesPage(controller), size: const Size(520, 1400));
    expect(controller.state.byId('not-bound'), isNull);
    expect(controller.state.peers, isEmpty);
    expect(find.text('服务内其他设备'), findsOneWidget);
    await tap(tester, '撤销资格');
    expect(ops, isEmpty);
    await tap(tester, '取消');
    expect(ops, isEmpty);
    await tap(tester, '撤销资格');
    await tester.tap(find.text('撤销资格').last);
    await tester.pumpAndSettle();
    expect(ops, ['remove']);
    expect(find.text('服务内其他设备'), findsNothing);
  });

  testWidgets('加入端可查看共享额度但不能修改，也不会显示非绑定成员', (tester) async {
    snapshot = {
      ...deployed,
      'owner': false,
      'otherMembers': [
        {'id': 'other', 'name': '成员'},
      ],
    };
    await page(tester, RemoteTrafficPage(controller));
    expect(controller.state.otherMembers, isEmpty);
    expect(find.textContaining('由部署设备调整'), findsOneWidget);
    final cloudLimit = find.text('月中转上限').last;
    await tester.ensureVisible(cloudLimit);
    await tester.pumpAndSettle();
    await tester.tap(cloudLimit);
    await tester.pumpAndSettle();
    expect(find.byType(TextField), findsNothing);
    expect(ops, isEmpty);
  });

  testWidgets('月流量在 80% 时提醒，限制输入并以十进制字节提交', (tester) async {
    snapshot = deployed;
    handle = (op, args) async {
      expect(op, 'settings');
      expect(args, {'limit': 1000000000});
      snapshot = {...deployed, ...args};
      return null;
    };
    await page(tester, RemoteTrafficPage(controller), dark: true);
    expect(find.textContaining('已达到 80% 提醒线'), findsOneWidget);
    final cloudLimit = find.text('月中转上限').last;
    await tester.ensureVisible(cloudLimit);
    await tester.pumpAndSettle();
    await tester.tap(cloudLimit);
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), '0');
    await tester.pump();
    expect(find.text('请输入范围内的整数'), findsOneWidget);
    await tester.enterText(find.byType(TextField), '1');
    await tester.pump();
    await tap(tester, '保存');
    expect(find.textContaining('本月中转已暂停'), findsOneWidget);
  });

  testWidgets('临时链接仅在就绪后提供复制，用户展开才显示取件码，支持撤销', (tester) async {
    final expires = DateTime.now().millisecondsSinceEpoch + 900000;
    void setLink(String state) {
      snapshot = {
        ...deployed,
        'links': [
          {
            'id': 'abc',
            'name': 'file.md',
            'url': 'https://ferry.example.invalid/s/abc#secret',
            'state': state,
            'left': 1,
            'times': 1,
            'expires': expires,
            'pin': '0123',
          },
        ],
      };
    }

    setLink('preparing');
    handle = (op, data) async {
      expect(op, 'revoke');
      expect(data['id'], 'abc');
      setLink('revoked');
      return null;
    };
    await page(tester, RemoteLinksPage(controller), size: const Size(375, 850));
    expect(find.text('复制链接'), findsNothing);
    setLink('ready');
    await controller.refresh();
    await tester.pumpAndSettle();
    expect(find.text('复制链接'), findsOneWidget);
    expect(find.textContaining('0123'), findsNothing);
    await tap(tester, '查看链接');
    expect(find.textContaining('0123'), findsOneWidget);
    await tap(tester, '撤销链接');
    expect(ops, isEmpty);
    await tester.tap(find.text('撤销链接').last);
    await tester.pumpAndSettle();
    expect(ops, ['revoke']);
    expect(find.text('已撤销'), findsOneWidget);
    expect(find.text('复制链接'), findsNothing);
    await tap(tester, '新建临时链接');
    await tap(tester, '24 小时');
    await tap(tester, '3 次');
    expect(tester.takeException(), isNull);
    await tester.pumpWidget(const SizedBox());
  });

  Widget card() => Scaffold(
    body: ListenableBuilder(
      listenable: controller,
      builder: (ctx, _) => SingleChildScrollView(child: RemoteTransferCard(controller, controller.state.tasks.single)),
    ),
  );

  const emqxHost = 'demo.ala.cn-hangzhou.emqxsl.cn';
  final domestic = <String, dynamic>{
    ...deployed,
    'domain': emqxHost,
    'emqxHost': emqxHost,
    'emqxConnected': true,
    'emqxOnly': true,
    'cloudConnected': false,
    'emqxPort': 8883,
    'owner': false,
    'usage': 0,
  };
  testWidgets('暂停并退出最后一条线路后仍可手动打开总开关', (tester) async {
    snapshot = {'deployed': false, 'enabled': false};
    await page(tester, RemoteDevicesPage(controller));
    expect(find.textContaining('远程互传已暂停'), findsOneWidget);
    final join = find.ancestor(of: find.text('加入国外线路配对'), matching: find.byType(FerryButton));
    expect(tester.widget<FerryButton>(join).onTap, isNull);
    await page(tester, RemotePage(controller));
    expect(find.text('启用远程互传'), findsOneWidget);
    expect(ops, isEmpty);
  });

  testWidgets('仅有国内绑定和配对时仍能加入国外，取消只影响国外邀请码', (tester) async {
    const invite = 'ferry://join/demo.invalid/host/id/sample/1800000000000';
    const pairing = {'role': 'host', 'phase': 'waiting', 'emqx': true, 'code': 'local-only'};
    final first = {
      ...domestic,
      'emqxId': 'local-a',
      'pair': pairing,
      'emqxPair': pairing,
      'peers': [
        {'id': 'another', 'line': 'emqx', 'name': '手机', 'binding': 'old', 'emqxOnly': true, 'emqxOnline': true},
      ],
    };
    snapshot = first;
    handle = (op, args) async {
      expect(args['line'], 'cloud');
      if (op == 'join') {
        expect(args['code'], invite);
        snapshot = {
          ...first,
          'cloudPair': {'role': 'join', 'phase': 'confirm', 'digits': '571235', 'name': '电脑'},
        };
      } else if (op == 'deny') {
        snapshot = first;
      }
      return null;
    };
    await page(tester, RemoteDevicesPage(controller), size: const Size(360, 950));
    expect(find.text('继续国内线路配对'), findsOneWidget);
    await tap(tester, '加入国外线路配对');
    expect(find.byType(PrettyQrView), findsNothing);
    await tester.enterText(find.byType(TextField), invite);
    await tester.pump();
    await tap(tester, '加入配对');
    expect(find.text('571235'), findsOneWidget);
    await tap(tester, '拒绝本次绑定');
    expect(ops, ['join', 'deny']);
    expect(controller.state.pairing(true)?.code, 'local-only');
    expect(controller.state.targets.single.line, 'emqx');
    expect(find.text('继续国内线路配对'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  testWidgets('旧双线设备同标识独立授权和移除，不能复活已移除线路', (tester) async {
    const common = {'id': 'same', 'binding': 'old', 'name': '手机', 'emqxOnline': true, 'cloudOnline': true};
    const cloud = {...common, 'line': 'cloud'};
    const mqtt = {...common, 'line': 'emqx', 'emqxOnly': true, 'inherited': true};
    snapshot = {
      ...deployed,
      'emqxHost': emqxHost,
      'emqxConnected': true,
      'cloudConnected': true,
      'peers': [cloud, mqtt],
    };
    controller.store.setSettings(auto: {'remote:same:old'});
    handle = (op, args) async {
      expect(op, 'remove');
      expect(args, {'peer': 'same', 'binding': 'old', 'line': 'emqx'});
      snapshot = {
        ...snapshot,
        'peers': [cloud],
      };
      return null;
    };
    await page(tester, RemoteDevicesPage(controller), dark: true, size: const Size(360, 1300));
    expect(controller.state.targets, hasLength(2));
    expect(controller.receivesOn('cloud'), isTrue);
    expect(controller.receivesOn('emqx'), isFalse);
    expect(find.text('移除'), findsNWidgets(2));
    await tap(tester, '移除');
    expect(ops, isEmpty);
    await tap(tester, '移除设备');
    expect(ops, ['remove']);
    expect(controller.state.targets.single.line, 'cloud');
    expect(controller.receivesOn('cloud'), isTrue);
    expect(controller.state.byId('same', 'emqx'), isNull);
    expect(find.text('移除'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  testWidgets('配置子页不再有配对、用量、退出入口', (tester) async {
    snapshot = {...domestic, 'emqxId': 'identity'};
    await page(tester, RemotePage(controller), size: const Size(390, 1400));
    for (final name in ['国内线路 · EMQX', '国外线路 · Cloudflare']) {
      await tap(tester, name);
      for (final label in ['加入配对', '出示配对码', '加入国外线路配对', '绑定设备', '管理已绑定设备', '线路用量与中转设置', '移除国内线路']) {
        expect(find.text(label), findsNothing);
      }
      await tester.tap(find.byIcon(Icons.arrow_back_rounded));
      await tester.pumpAndSettle();
    }
    expect(ops, isEmpty);
  });

  testWidgets('首次说明可随时取消，三秒前不放行，窄屏可读', (tester) async {
    await page(tester, const RemoteFirstUse(), size: const Size(360, 580));
    FilledButton confirm() => tester.widget<FilledButton>(find.byType(FilledButton));
    expect(find.text('我知道了（3 秒）'), findsOneWidget);
    expect(tester.widget<TextButton>(find.widgetWithText(TextButton, '取消')).onPressed, isNotNull);
    expect(confirm().onPressed, isNull);
    await tester.pump(const Duration(milliseconds: 2999));
    expect(confirm().onPressed, isNull);
    await tester.pump(const Duration(milliseconds: 1));
    expect(find.text('我知道了'), findsOneWidget);
    expect(confirm().onPressed, isNotNull);
    expect(tester.takeException(), isNull);
    expect(ops, isEmpty);
  });

  testWidgets('国内限额默认每月 250 MB，单独修改不触碰国外线路或中转授权', (tester) async {
    snapshot = {...deployed, 'emqxHost': emqxHost, 'emqxConnected': true};
    handle = (op, args) async {
      expect(op, 'settings');
      expect(args, {'emqxLimit': 123000000});
      snapshot = {...snapshot, ...args};
      return null;
    };
    await page(tester, RemoteTrafficPage(controller), size: const Size(390, 790));
    expect(controller.state.emqxRelay, isFalse);
    await tap(tester, '月中转上限');
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, '250');
    await tester.enterText(find.byType(TextField), '0');
    await tester.pump();
    expect(find.text('请输入范围内的整数'), findsOneWidget);
    await tester.enterText(find.byType(TextField), '123');
    await tester.pump();
    await tap(tester, '保存');
    expect(controller.state.emqxLimit, 123000000);
    expect(controller.state.limit, deployed['limit']);
    expect(controller.state.emqxRelay, isFalse);
    expect(ops, ['settings']);
    expect(tester.takeException(), isNull);
  });

  testWidgets('EMQX 中转弹框退出不授权，确认只放行这一笔', (tester) async {
    snapshot = {
      ...domestic,
      'emqxRelay': true,
      'tasks': [
        {'id': 'one', 'direction': 'send', 'name': '手机', 'kind': 'files', 'phase': 'blocked', 'reason': 'relay', 'line': 'emqx'},
      ],
    };
    handle = (op, args) async {
      expect(op, 'permitEmqx');
      expect(args, {'id': 'one', 'relay': true});
      return null;
    };
    await page(tester, card(), dark: true, size: const Size(360, 600));
    await tap(tester, '本次允许中转');
    expect(find.textContaining('仅限本次发送。EMQX 上下行都会计量'), findsOneWidget);
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(ops, isEmpty);
    await tap(tester, '本次允许中转');
    await tap(tester, '仅本次允许');
    expect(ops, ['permitEmqx']);
    expect(tester.takeException(), isNull);
  });

  testWidgets('国内线路须主动验证，客户端密码遮挡并在提交后清空，配置页暂停剪贴板同步', (tester) async {
    snapshot = {'online': true};
    handle = (op, args) async {
      expect(op, 'configureEmqx');
      expect(args, {'host': emqxHost, 'user': 'fixture-user', 'password': ' fixture password '});
      if (ops.length == 1) throw const RemoteError('EMQX 拒绝登录，请核对客户端认证中的用户名和密码。');
      snapshot = domestic;
      return null;
    };
    await page(tester, RemotePage(controller), dark: true, size: const Size(360, 1000));
    await tap(tester, '国内线路 · EMQX');
    expect(ClipboardPrivacy.paused, isTrue);
    final fields = find.byType(TextField);
    expect(fields, findsNWidgets(3));
    expect(tester.widget<TextField>(fields.last).obscureText, isTrue);
    await tester.enterText(fields.first, '  $emqxHost ');
    await tester.enterText(fields.at(1), 'fixture-user');
    await tester.enterText(fields.last, ' fixture password ');
    expect(ops, isEmpty);
    await tap(tester, '验证并保存');
    expect(find.textContaining('拒绝登录'), findsOneWidget);
    expect(tester.widget<TextField>(fields.last).controller!.text, isEmpty);
    await tester.enterText(fields.last, ' fixture password ');
    await tap(tester, '验证并保存');
    expect(ops, ['configureEmqx', 'configureEmqx']);
    expect(find.textContaining('TLS 8883'), findsOneWidget);
    expect(find.text('出示配对码'), findsNothing);
    expect(find.text('加入配对'), findsNothing);
    expect(find.text('线路用量与中转设置'), findsNothing);
    expect(fields, findsNothing);
    await closeDeployment(tester);
    expect(ClipboardPrivacy.paused, isFalse);
  });
  testWidgets('仅国内线路从设置出示配对码，隐藏 Cloudflare 中转、诊断和网页分享', (tester) async {
    snapshot = domestic;
    handle = (op, args) async {
      if (op == 'inviteEmqx') {
        snapshot = {
          ...domestic,
          'pair': {'role': 'host', 'emqx': true, 'phase': 'waiting', 'code': 'local-test'},
        };
      }
      return null;
    };
    await page(tester, RemotePage(controller), size: const Size(360, 1400));
    expect(find.text('远程临时链接'), findsNothing);
    expect(find.text('检测连接'), findsNothing);
    expect(find.text('线路用量与限制'), findsNothing);
    await page(tester, RemoteDevicesPage(controller), size: const Size(360, 1400));
    expect(find.text('加入国外线路配对'), findsOneWidget);
    expect(find.text('加入配对'), findsOneWidget);
    await tap(tester, '出示配对码');
    expect(ops, ['inviteEmqx']);
    expect(find.byType(PrettyQrView), findsOneWidget);
    expect(find.textContaining('仅限同一 EMQX'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
    snapshot = domestic;
    await page(tester, RemoteTrafficPage(controller), size: const Size(360, 1800));
    expect(find.text('允许加密中转'), findsNWidgets(2));
    expect(find.text('月中转上限'), findsNWidgets(2));
    final switches = tester.widgetList<FerrySwitchRow>(find.byType(FerrySwitchRow)).toList();
    expect(switches.first.value, isFalse);
    expect(switches.first.onChanged, isNotNull);
    expect(switches[1].onChanged, isNull);
    expect(switches.last.label, '允许按流量计费的网络');
  });
  testWidgets('网页分享先选择通道，取消或查看远程链接不弹出本地选文件', (tester) async {
    if (!Platform.isWindows) return;
    final old = ferryRemote.state;
    addTearDown(() => ferryRemote.state = old);
    ferryRemote.state = RemoteState(deployed);
    var picks = 0;
    await page(
      tester,
      Scaffold(
        body: Builder(
          builder: (ctx) => TextButton(
            onPressed: () => openShareChoice(
              ctx,
              const [],
              pickLocal: () async {
                picks++;
                return const [];
              },
            ),
            child: const Text('分享'),
          ),
        ),
      ),
    );
    await tap(tester, '分享');
    expect(find.text('远程临时链接'), findsOneWidget);
    await tap(tester, '取消');
    expect(picks, 0);
    await tap(tester, '分享');
    await tap(tester, '局域网网页分享');
    expect(picks, 1);
    expect(tester.takeException(), isNull);
  });

  testWidgets('同一绑定可使用国内线路，Cloudflare 离线不能新建临时链接', (tester) async {
    snapshot = {
      ...deployed,
      'emqxHost': emqxHost,
      'emqxConnected': true,
      'emqxPort': 8084,
      'cloudConnected': false,
      'peers': [
        {'id': 'demo', 'name': '手机', 'binding': 'original', 'emqx': true, 'online': true, 'cloudOnline': false, 'emqxOnline': true},
      ],
    };
    await page(tester, RemotePage(controller), size: const Size(400, 1450));
    expect(controller.state.available, isTrue);
    expect(controller.state.cloudAvailable, isFalse);
    expect(controller.state.byKey('remote:demo:original')?.online, isTrue);
    expect(controller.state.emqxStatus, contains('WSS 8084'));
    await page(tester, RemoteDevicesPage(controller), size: const Size(400, 1450));
    expect(find.textContaining('EMQX 直连 在线'), findsOneWidget);
    expect(find.textContaining('Cloudflare 直连 离线'), findsOneWidget);
    await page(tester, RemotePage(controller), size: const Size(400, 1450));
    expect(find.text('远程临时链接'), findsNothing);
    await page(tester, RemoteLinksPage(controller), size: const Size(400, 1450));
    expect(find.textContaining('远程链接需要连接 Cloudflare'), findsOneWidget);
    expect(ops, isEmpty);
  });
  testWidgets('验证期间可取消，迟到的验证失败不更改原有服务', (tester) async {
    snapshot = deployed;
    final reply = Completer<Object?>();
    handle = (op, args) async {
      if (op == 'configureEmqx') {
        snapshot = {...deployed, 'emqxChecking': true};
        return reply.future;
      }
      if (op == 'cancelEmqx') {
        snapshot = deployed;
        reply.completeError(const RemoteError('国内线路验证已取消，原设置未变'));
      }
      return null;
    };
    await page(tester, RemoteEmqxPage(controller));
    final fields = find.byType(TextField);
    await tester.enterText(fields.first, emqxHost);
    await tester.enterText(fields.at(1), 'fixture-user');
    await tester.enterText(fields.last, 'fixture-private');
    await tester.tap(find.text('验证并保存'));
    await tester.pump(const Duration(seconds: 1));
    await tester.pump();
    expect(controller.verifyingEmqx, isTrue);
    await tester.tap(find.text('取消验证'));
    await tester.pumpAndSettle();
    expect(ops, ['configureEmqx', 'cancelEmqx']);
    expect(controller.state.domain, deployed['domain']);
    expect(controller.state.cloudAvailable, isTrue);
    expect(controller.verifyingEmqx, isFalse);
    await closeDeployment(tester);
  });
  testWidgets('仅直连失败保留明确重试入口，不展示一次中转授权', (tester) async {
    snapshot = {
      ...domestic,
      'tasks': [
        {'id': 'example', 'direction': 'send', 'name': '手机', 'kind': 'text', 'phase': 'blocked', 'reason': 'directOnly', 'mapping': 'different'},
      ],
    };
    await page(tester, card(), size: const Size(340, 720));
    expect(needsAttention(controller, controller.state.tasks.single), isTrue);
    expect(find.text('本次允许中转'), findsNothing);
    expect(find.textContaining('本次没有使用中转'), findsOneWidget);
    expect(find.textContaining('地址或端口不同'), findsOneWidget);
    expect(tester.takeException(), isNull);
    await page(tester, card(), dark: true, size: const Size(320, 560));
    expect(find.textContaining('地址或端口不同'), findsOneWidget);
    expect(tester.takeException(), isNull);
    await tap(tester, '重试直连');
    expect(ops, ['resume']);
  });

  testWidgets('计费网络只放行本次任务，进度中可暂停和恢复，失败可重试', (tester) async {
    void phase(String name, [String reason = '']) {
      snapshot = {
        ...deployed,
        'tasks': [
          {
            'id': 'transfer',
            'direction': 'send',
            'name': '手机',
            'kind': 'files',
            'phase': name,
            'reason': reason,
            'total': 6000000,
            'done': 2500000,
            'skipped': 1000000,
            'files': [
              {'name': 'folder/a.pdf'},
            ],
          },
        ],
      };
    }

    phase('blocked', 'mobile');
    handle = (op, args) async {
      expect(args['id'], 'transfer');
      if (op == 'permit') expect(args, {'id': 'transfer', 'mobile': true});
      phase(op == 'pause' ? 'paused' : 'transferring');
      return null;
    };
    await page(tester, card(), size: const Size(340, 720));
    await tap(tester, '本次允许计费网络');
    expect(find.textContaining('已免传 1.0 MB'), findsOneWidget);
    await tap(tester, '暂停');
    await tap(tester, '继续');
    phase('failed');
    await controller.refresh();
    await tester.pump();
    await tap(tester, '重试');
    expect(ops, ['permit', 'pause', 'resume', 'resume']);
  });

  testWidgets('历史保存中隐藏关闭和取消，失败只显示重试记录', (tester) async {
    const raw = {'id': 'note', 'direction': 'send', 'kind': 'text', 'phase': 'done', 'text': '正文'};
    snapshot = {
      ...deployed,
      'tasks': [raw],
    };
    final task = RemoteTask(raw);
    controller.busy.add('note');
    await page(tester, Scaffold(body: RemoteTransferCard(controller, task)));
    expect(find.text('处理中'), findsOneWidget);
    expect(find.text('关闭'), findsNothing);
    expect(find.text('取消'), findsNothing);
    controller.busy.clear();
    controller.errors['note'] = '写盘失败';
    await page(tester, Scaffold(body: RemoteTransferCard(controller, task)));
    expect(find.text('关闭'), findsNothing);
    expect(find.text('重试记录'), findsOneWidget);
    expect(ops, isEmpty);
  });

  testWidgets('单独弹出接收请求，稍后处理保留最近收到，不在顶部重复展示', (tester) async {
    final old = ferryRemote.state;
    addTearDown(() => ferryRemote.state = old);
    ferryRemote.state = RemoteState({
      ...deployed,
      'peers': [
        {'id': 'sender', 'binding': 'pair', 'name': '书房电脑', 'online': true},
      ],
      'tasks': [
        {'id': 'first', 'peer': 'sender', 'name': '书房电脑', 'direction': 'receive', 'phase': 'incoming', 'kind': 'files', 'total': 4096},
      ],
    });
    await page(
      tester,
      const Scaffold(
        body: SingleChildScrollView(
          child: Column(
            children: [
              RemoteNotice(),
              Text('最近收到'),
              RemoteTransferList(receiving: true),
            ],
          ),
        ),
      ),
      size: const Size(430, 620),
    );
    await tester.pumpAndSettle();
    expect(find.text('确认接收'), findsOneWidget);
    expect(find.byType(AlertDialog), findsOneWidget);
    await tap(tester, '稍后处理');
    expect(find.byType(AlertDialog), findsNothing);
    expect(find.text('接收'), findsOneWidget);
    expect(tester.getTopLeft(find.text('接收')).dy, greaterThan(tester.getBottomLeft(find.text('最近收到')).dy));
    expect(ferryRemote.state.task('first')?.incoming, isTrue);
    expect(tester.takeException(), isNull);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('普通文字只显示请求大小，明确接收才接受', (tester) async {
    snapshot = {
      ...deployed,
      'peers': [
        {'id': 'p', 'binding': 'b'},
      ],
      'tasks': [
        {'id': 't', 'peer': 'p', 'name': '手机', 'kind': 'text', 'direction': 'receive', 'phase': 'incoming', 'textSize': 90, 'total': 90},
      ],
    };
    handle = (op, args) async {
      expect(args, {'id': 't'});
      snapshot = {
        ...deployed,
        'tasks': [
          {'id': 't', 'phase': 'verifying'},
        ],
      };
      return null;
    };
    await page(tester, card());
    expect(ops, isEmpty);
    expect(find.textContaining('90 B'), findsOneWidget);
    await tap(tester, '接收');
    expect(ops, ['accept']);
    expect(find.text('校验已有内容'), findsOneWidget);
  });

  testWidgets('窄屏下的长设备名、域名和开关可滚动查看，移除需确认', (tester) async {
    final name = '设备名' * 50;
    snapshot = {
      ...deployed,
      'domain': '${'abcdefg' * 8}.example.invalid',
      'peers': [
        {'id': 'phone', 'binding': 'one', 'name': name},
      ],
    };
    await page(tester, RemoteDevicesPage(controller), dark: true, size: const Size(340, 1300));
    expect(tester.takeException(), isNull);
    await tap(tester, '移除');
    expect(ops, isEmpty);
    await tap(tester, '取消');
    expect(ops, isEmpty);
    expect(tester.takeException(), isNull);
  });
}
