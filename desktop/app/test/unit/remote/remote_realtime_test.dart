import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:localsend_app/model/persistence/realtime_message.dart';
import 'package:localsend_app/model/state/nearby_devices_state.dart';
import 'package:localsend_app/pages/tabs/realtime_tab.dart';
import 'package:localsend_app/provider/bt_provider.dart';
import 'package:localsend_app/provider/favorites_provider.dart';
import 'package:localsend_app/provider/logging/discovery_logs_provider.dart';
import 'package:localsend_app/provider/network/nearby_devices_provider.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/provider/realtime_hub_provider.dart';
import 'package:localsend_app/provider/remote/remote_runtime.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/util/favorites.dart';
import 'package:localsend_isolates/isolate.dart';
import 'package:localsend_isolates/model/device.dart';
import 'package:refena_flutter/refena_flutter.dart';

import '../../mocks.mocks.dart';

class _Isolate extends Fake implements IsolateController {}

class _Nearby extends NearbyDevicesService {
  _Nearby() : super(isolateController: _Isolate(), favoriteService: FavoritesService(MockPersistenceService()), discoveryLogs: DiscoveryLogger());

  @override
  NearbyDevicesState init() => super.init().copyWith(devices: const {'offline': Device.empty});
}

class _Hub extends RealtimeHubController {
  final RealtimeHubState initial;
  _Hub(this.initial);

  @override
  RealtimeHubState init() => initial;
}

void main() {
  const peer = {'id': 'phone', 'name': '已绑定手机', 'binding': 'first', 'online': true};
  const key = 'remote:phone:first';
  final connected = {
    'enabled': true,
    'deployed': true,
    'online': true,
    'connected': true,
    'peers': [peer],
  };
  late Directory root;
  late RemoteState saved;
  setUp(() {
    root = (Directory('build')..createSync(recursive: true)).createTempSync('remote_chat_').absolute;
    saved = ferryRemote.state;
    ferryRemote.state = RemoteState(connected);
    ferryBox.store = OutboxStore(root)..load();
    ferryBox.loaded = true;
  });
  tearDown(() {
    ferryRemote.state = saved;
    ferryBox.loaded = false;
    root.deleteSync(recursive: true);
  });

  RealtimeMessage message(String id, bool outgoing, {bool failed = false}) => RealtimeMessage(
    id: id,
    direction: outgoing ? RealtimeDirection.outgoing : RealtimeDirection.incoming,
    peerAlias: '手机${'设备' * 32}',
    channel: outgoing ? '远程直连' : '加密中转',
    text: outgoing ? '我发送的内容' : '对方发来的内容',
    type: RealtimeType.text,
    timestamp: DateTime.utc(2026),
    targetKey: key,
    failed: failed,
    errorMessage: failed ? '未送达' : null,
  );

  Future<void> open(WidgetTester tester, RealtimeHubState state, {bool dark = false}) async {
    tester.view.physicalSize = const Size(760, 780);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    await tester.pumpWidget(
      RefenaScope(
        overrides: [
          nearbyDevicesProvider.overrideWithNotifier((_) => _Nearby()),
          realtimeHubProvider.overrideWithNotifier((_) => _Hub(state)),
          btControllerProvider.overrideWithNotifier((_) => BtController()),
        ],
        child: MaterialApp(
          theme: dark ? ThemeData.dark() : ThemeData.light(),
          home: Scaffold(body: RealtimeTab(hasClipboardImage: () => false)),
        ),
      ),
    );
    await tester.pumpAndSettle();
  }

  testWidgets('远程直连的发出消息靠右，加密中转的收到消息靠左，保留真实通道', (tester) async {
    await open(tester, RealtimeHubState(messages: [message('incoming', false), message('outgoing', true)]), dark: true);
    expect(find.text('远程直连'), findsOneWidget);
    expect(find.text('加密中转'), findsOneWidget);
    expect(tester.getCenter(find.text('我发送的内容')).dx, greaterThan(tester.getCenter(find.text('对方发来的内容')).dx));
    expect(find.text('局域网'), findsNothing);
    expect(tester.takeException(), isNull);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('手动选中离线设备，取消暂存保留草稿，确认后只加入该绑定的待发送', (tester) async {
    ferryRemote.state = RemoteState({
      ...connected,
      'peers': [
        peer,
        {...peer, 'name': '离线设备', 'binding': 'second', 'id': 'other', 'online': false},
      ],
    });
    await open(tester, const RealtimeHubState());
    await tester.tap(find.text('远程'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('离线设备'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), '指定离线目标');
    await tester.tap(find.text('暂存'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect(ferryBox.store.jobs, isEmpty);
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, '指定离线目标');
    await tester.tap(find.text('暂存'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('加入待发送'));
    await tester.pumpAndSettle();
    expect(ferryBox.store.jobs.single.to.key, 'remote:other:second');
    expect(ferryBox.store.jobs.single.text, '指定离线目标');
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, isEmpty);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('手动选择的原绑定已撤销时，另一台同名在线设备不会接管输入框', (tester) async {
    ferryRemote.state = RemoteState({
      ...connected,
      'peers': [
        {...peer, 'binding': 'second'},
      ],
    });
    await open(tester, const RealtimeHubState(manualTargetKey: key, enterToSend: true));
    expect(find.text('原设备已解绑'), findsOneWidget);
    expect(find.text('已绑定手机'), findsNothing);
    await tester.enterText(find.byType(TextField), '未授权的目标');
    expect(find.text('请重选'), findsOneWidget);
    await tester.sendKeyEvent(LogicalKeyboardKey.enter);
    await tester.pumpAndSettle();
    expect(ferryBox.store.jobs, isEmpty);
    expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, '未授权的目标');
    await tester.pumpWidget(const SizedBox());
  });

  for (final selected in ['wifi:A', 'bt:AA:BB:CC:DD:EE:FF', 'wifi:$legacySharedFingerprint']) {
    testWidgets('手选 $selected 离线后，回车不会改发给剩下的远程设备，重选前保留草稿', (tester) async {
      ferryRemote.state = RemoteState({
        ...connected,
        'peers': [
          {...peer, 'fingerprint': selected.contains(legacySharedFingerprint) ? legacySharedFingerprint : 'B'},
        ],
      });
      await open(tester, RealtimeHubState(manualTargetKey: selected, enterToSend: true));
      expect(find.text('原设备已离线'), findsOneWidget);
      expect(find.text('已绑定手机'), findsNothing);
      expect(find.text('请重选'), findsOneWidget);
      await tester.enterText(find.byType(TextField), '只交给原设备');
      await tester.sendKeyEvent(LogicalKeyboardKey.enter);
      await tester.pumpAndSettle();
      expect(ferryBox.store.jobs, isEmpty);
      expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, '只交给原设备');
      await tester.tap(find.text('原设备已离线'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('已绑定手机'));
      await tester.pumpAndSettle();
      expect(find.text('远程'), findsOneWidget);
      expect(find.text('请重选'), findsNothing);
      expect(tester.widget<TextField>(find.byType(TextField)).controller!.text, '只交给原设备');
      await tester.pumpWidget(const SizedBox());
    });
  }

  testWidgets('手选 LAN 只有独立指纹唯一匹配时才能继续选中同一台已绑定设备', (tester) async {
    ferryRemote.state = RemoteState({
      ...connected,
      'peers': [
        {...peer, 'id': 'other', 'name': '另一台', 'fingerprint': 'B'},
        {...peer, 'fingerprint': 'abc'},
      ],
    });
    await open(tester, const RealtimeHubState(manualTargetKey: 'wifi:ABC'));
    expect(find.text('已绑定手机'), findsOneWidget);
    expect(find.text('另一台'), findsNothing);
    expect(find.text('远程'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('独立指纹出现重复绑定时不推断目标', (tester) async {
    ferryRemote.state = RemoteState({
      ...connected,
      'peers': [
        {...peer, 'id': 'other', 'name': '另一台', 'fingerprint': 'ABC'},
        {...peer, 'fingerprint': 'abc'},
      ],
    });
    await open(tester, const RealtimeHubState(manualTargetKey: 'wifi:ABC'));
    expect(find.text('请重选'), findsOneWidget);
    expect(find.text('远程'), findsNothing);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('已提交的重发再次被点击时只查看原远程任务，避免回到局域网后重复发送', (tester) async {
    ferryRemote.state = RemoteState({
      ...connected,
      'tasks': [
        {
          'clientId': 'retry_message',
          'id': 'transfer',
          'direction': 'send',
          'phase': 'transferring',
          'kind': 'realtimeText',
          'total': 12,
          'done': 6,
          'name': '手机',
          'peer': 'phone',
        },
      ],
    });
    await open(tester, RealtimeHubState(messages: [message('message', true, failed: true)]));
    await tester.tap(find.byIcon(Icons.priority_high_rounded));
    await tester.pumpAndSettle();
    await tester.tap(find.text('重发'));
    await tester.pumpAndSettle();
    expect(find.text('远程传输'), findsOneWidget);
    expect(find.text('传输中'), findsOneWidget);
    expect(ferryBox.store.jobs, isEmpty);
    await tester.pumpWidget(const SizedBox());
  });
}
