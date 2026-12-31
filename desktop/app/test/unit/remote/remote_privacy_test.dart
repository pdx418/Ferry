import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/provider/realtime_hub_provider.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/selection/selected_sending_files_provider.dart';
import 'package:localsend_app/util/remote_privacy.dart';
import 'package:localsend_app/widget/dialogs/markdown_text_dialog.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_isolates/model/file_type.dart';
import 'package:path/path.dart' as path;
import 'package:refena_flutter/refena_flutter.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  final samples = [
    'cfut_private-test-only',
    '授权 CFAT_example_123',
    'ferry://join/example.invalid/id/invite/key/until',
    '取件 https://example.invalid/s/${'a' * 22}#${'Z' * 43}\n',
  ];
  late Directory root;
  late RefenaContainer ref;
  final copied = <String>[];
  setUp(() {
    copied.clear();
    root = (Directory('build')..createSync(recursive: true)).createTempSync('privacy_').absolute;
    ref = RefenaContainer(
      overrides: [
        realtimeHubProvider.overrideWithNotifier((_) => RealtimeHubController(null, root)),
      ],
    );
    messenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData') copied.add(call.arguments['text'] as String);
      return null;
    });
  });
  tearDown(() {
    messenger.setMockMethodCallHandler(SystemChannels.platform, null);
    ref.disposeContainer();
    root.deleteSync(recursive: true);
  });

  test('识别配对、令牌和带密钥的链接，普通网址与不带密钥的地址不受影响', () {
    for (final sample in samples) {
      expect(hasPrivateFerryText(sample), true);
    }
    expect(hasPrivateFerryText('https://example.invalid/s/${'a' * 22}'), false);
    expect(hasPrivateFerryText('文字 https://example.invalid/download?a=123#section'), false);
  });

  test('部署和配对作用域可嵌套，旧异步回调在离开向导后也不恢复', () {
    final epoch = ClipboardPrivacy.generation;
    final release = ClipboardPrivacy.pause();
    final another = ClipboardPrivacy.pause();
    release();
    release();
    expect(ClipboardPrivacy.paused, true);
    another();
    expect(ClipboardPrivacy.paused, false);
    expect(ClipboardPrivacy.canSync(epoch, '延迟到达'), false);
    expect(ClipboardPrivacy.canSync(ClipboardPrivacy.generation, '新消息'), true);
  });

  test('受保护内容不触发系统剪贴板写入、弹窗预览或明文历史，手动复制仍可用', () async {
    final hub = ref.notifier(realtimeHubProvider);
    await hub.loadFuture;
    await hub.setAutoCopy(true);
    for (final sample in samples) {
      await hub.addIncomingText(senderAlias: '设备', channel: '远程直连', text: sample);
      await hub.addOutgoingText(peerAlias: '设备', channel: '远程直连', text: sample);
    }
    expect(copied, isEmpty);
    expect(hub.state.toastIncoming, isNull);
    final disk = File(path.join(root.path, 'history.json')).readAsStringSync();
    expect(jsonDecode(disk), isEmpty);
    expect(await hub.copyMessage(hub.state.messages.first), true);
    expect(copied, [samples.first]);
    final resume = ClipboardPrivacy.pause();
    try {
      await hub.addIncomingText(senderAlias: '设备', channel: '蓝牙', text: '普通消息');
    } finally {
      resume();
    }
    expect(copied, [samples.first]);
    await hub.addIncomingText(senderAlias: '设备', channel: '蓝牙', text: '新消息');
    expect(copied, [samples.first, '新消息']);
  });

  testWidgets('Markdown 快捷粘贴跳过敏感内容，手动输入密钥也不生成含密钥的文件名', (tester) async {
    var clipboard = samples.first;
    var reads = 0;
    messenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.getData') {
        reads++;
        return {'text': clipboard};
      }
      return null;
    });
    await tester.pumpWidget(const MaterialApp(home: Scaffold(body: MarkdownTextDialog())));
    final input = find.byType(TextField);
    final paste = find.text('粘贴');
    String body() => tester.widget<TextField>(input).controller!.text;
    FerryButton button(String title) => tester.widget<FerryButton>(find.widgetWithText(FerryButton, title));
    final resume = ClipboardPrivacy.pause();
    try {
      await tester.tap(paste);
      await tester.pump();
      expect(reads, 0);
    } finally {
      resume();
    }
    for (final sample in samples) {
      clipboard = sample;
      await tester.tap(paste);
      await tester.pumpAndSettle();
      expect(body(), isEmpty);
    }
    expect(reads, samples.length);
    clipboard = '正常笔记';
    await tester.tap(paste);
    await tester.pumpAndSettle();
    expect(body(), clipboard);
    expect(button('存为 .md 并加入待发').onTap, isNotNull);
    await tester.enterText(input, samples.first);
    await tester.pump();
    expect(find.textContaining('检测到凭证或密钥'), findsOneWidget);
    expect(find.textContaining('将存为'), findsNothing);
    expect(button('存为 .md 并加入待发').onTap, isNull);
    expect(button('加入纯文字').onTap, isNull);
    await tester.pump(const Duration(seconds: 4));
    await tester.pumpAndSettle();
    await tester.pumpWidget(const SizedBox());
  });

  test('Markdown 待发缓存拒绝为授权、邀请和取件密钥创建文件', () async {
    for (final sample in samples) {
      await ref.redux(selectedSendingFilesProvider).dispatchAsync(AddMarkdownFileAction(sample));
      expect(ref.read(selectedSendingFilesProvider), isEmpty);
    }
  });

  test('待发送和中转站拒绝把敏感文字落盘，并在部署期间暂停自动发送', () async {
    final store = OutboxStore(root)..load();
    const peer = Receiver('remote:phone:binding', '设备');
    const station = Receiver('local:station', '本机');
    for (final text in samples) {
      final bytes = utf8.encode(text);
      await expectLater(store.enqueue(peer, [], text: text), throwsA(isA<RemoteError>()));
      await expectLater(
        store.enqueue(station, [
          snapshotFile(name: '消息', size: bytes.length, bytes: bytes, type: FileType.text),
        ]),
        throwsA(isA<RemoteError>()),
      );
    }
    expect(root.listSync(), isEmpty);
    await store.enqueue(peer, [], text: '正常消息');
    store.save(auto: [peer]);
    final resume = ClipboardPrivacy.pause();
    try {
      expect(store.next({peer.key}), isNull);
    } finally {
      resume();
    }
    expect(store.next({peer.key})?.text, '正常消息');
  });
}
