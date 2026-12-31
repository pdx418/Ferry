import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:localsend_app/model/cross_file.dart';
import 'package:localsend_app/pages/remote/station_page.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/provider/remote/remote_store.dart';
import 'package:localsend_app/util/favorites.dart';
import 'package:localsend_app/util/markdown_helper.dart';
import 'package:localsend_app/widget/outbox_dialog.dart';
import 'package:localsend_app/widget/quick_send.dart';
import 'package:localsend_isolates/model/device.dart';
import 'package:localsend_isolates/model/file_type.dart';
import 'package:path/path.dart' as path;

class _RetryBox extends FerryOutbox {
  final attempts = <String>[];
  bool blocked = false;
  bool online = true;
  Receiver? redirect;
  Completer<void>? hold;
  String? failure;

  _RetryBox(OutboxStore data) {
    store = data;
    loaded = true;
    message = (_) {};
  }

  @override
  bool get channelBusy => blocked;

  @override
  List<Receiver> get peers => const [];

  @override
  Future<Receiver?> verify(Receiver peer) async => online ? redirect ?? peer : null;

  @override
  Future<String?> sendRealtime(Receiver target, String text, CrossFile? image, String ext, {bool clipboard = false}) async {
    attempts.add('${target.key}:$text');
    await hold?.future;
    return failure;
  }
}

void main() {
  late Directory root;
  late OutboxStore outbox;
  late OutboxStore station;
  final phone = RemotePeer({'id': 'phone', 'binding': 'first', 'name': '手机', 'fingerprint': 'ABC'});
  final peer = Receiver.remote(phone);
  final localPhone = Receiver.wifi(Device.empty.copyWith(alias: '手机', ip: '192.0.2.1', port: 53317, fingerprint: 'ABC', https: true));

  setUp(() {
    root = (Directory('build')..createSync(recursive: true)).createTempSync('remote_outbox_').absolute;
    outbox = OutboxStore(Directory(path.join(root.path, 'outbox')))..load();
    station = OutboxStore(Directory(path.join(root.path, 'station')))..load();
  });
  tearDown(() => root.deleteSync(recursive: true));

  test('批量只包含明确失败且身份匹配的任务，拒收、暂停、待确认、解绑和已在传输的任务全部跳过', () async {
    final failed = await outbox.createJob(peer, [], text: '仅原设备', error: '连接中断');
    RemoteState state(String phase, {String binding = 'first', String id = 'remote-job'}) => RemoteState({
      'peers': [
        {'id': 'phone', 'binding': binding},
      ],
      'tasks': [
        if (phase.isNotEmpty) {'phase': phase, 'peer': 'phone', 'clientId': failed.id, 'id': id, 'direction': 'send', 'error': '连接中断'},
      ],
    });
    final original = state('failed');
    for (final phase in ['rejected', 'paused', 'waiting', 'blocked', 'transferring', 'done', 'cancelled']) {
      expect(failed.canBatchRetry(state(phase)), isFalse, reason: phase);
    }
    for (final error in ['', '上次发送中断，请确认后重试', '对方已拒绝', '待确认', '传输已取消', '暂停']) {
      expect(failed.withStatus(error).canBatchRetry(state('')), isFalse, reason: error);
    }
    expect(failed.canBatchRetry(state('failed', binding: 'new')), isFalse);
    expect(failed.canBatchRetry(original), isTrue);
    outbox.update(failed.id, failed.queueRetry(original));
    final queued = (OutboxStore(outbox.dir)..load()).jobs.single;
    expect(queued.retryTransfer, 'remote-job');
    expect(queued.canBatchRetry(original), true);
    expect(queued.canBatchRetry(state('')), false);
    expect(queued.canBatchRetry(state('failed', id: 'replaced')), false);
    expect(queued.syncRemoteStatus(state(''))?.retryQueued, false);
    expect(queued.syncRemoteStatus(state('paused'))?.retryQueued, false);
    expect(queued.syncRemoteStatus(state('cancelled', binding: 'second'))?.locked, true);
  });

  test('批量重试先等在途任务结束，单次依次发送并消耗授权，重复触发不并发', () async {
    final box = _RetryBox(outbox)..ready = {localPhone.key};
    addTearDown(box.dispose);
    await outbox.enqueue(localPhone, [], text: '一', error: '网络中断');
    await outbox.enqueue(localPhone, [], text: '二', error: '连接失败');
    await outbox.enqueue(localPhone, [], text: '未确认');
    final confirmed = box.retryable;
    expect(box.queueRetries(confirmed), 2);
    expect(box.queueRetries(confirmed), 0);
    expect(box.notice?.text, '未确认');
    box.blocked = true;
    await box.drainRetries();
    expect(box.attempts, isEmpty);
    box.blocked = false;
    box.hold = Completer<void>();
    final result = box.drainRetries();
    await Future<void>.delayed(Duration.zero);
    expect(box.attempts, ['wifi:ABC:一']);
    expect(box.busy, true);
    final intermediate = (OutboxStore(outbox.dir)..load()).jobs;
    expect(intermediate.first.retryQueued, false);
    expect(intermediate[1].retryQueued, true);
    await box.drainRetries();
    expect(box.attempts, hasLength(1));
    box.hold!.complete();
    await result;
    expect(box.attempts, ['wifi:ABC:一', 'wifi:ABC:二']);
    expect(outbox.jobs.single.text, '未确认');
    expect(box.busy, false);
    await box.drainRetries();
    expect(box.attempts, hasLength(2));
  });

  test('原目标离线或被替换时保留批次，重启后只在原目标恢复时重试一次，失败不循环', () async {
    final box = _RetryBox(outbox);
    addTearDown(box.dispose);
    await outbox.enqueue(localPhone, [], text: '只发一次', error: '网络失败');
    expect(box.queueRetries(box.retryable), 1);
    final restored = _RetryBox(OutboxStore(outbox.dir)..load())..ready = {localPhone.key};
    addTearDown(restored.dispose);
    restored.online = false;
    await restored.drainRetries();
    restored.online = true;
    restored.redirect = const Receiver('bt:other', '手机');
    await restored.drainRetries();
    expect(restored.attempts, isEmpty);
    expect(restored.store.jobs.single.retryQueued, true);
    restored.redirect = null;
    restored.failure = '重新连接失败';
    await restored.drainRetries();
    await restored.drainRetries();
    expect(restored.attempts, ['wifi:ABC:只发一次']);
    expect(restored.store.jobs.single.retryQueued, false);
    expect(restored.retryable.single.error, contains('重新连接失败'));
  });

  test('批次确认期间改变的副本和新来的失败任务不获得旧授权，取消排队不删内容', () async {
    final box = _RetryBox(outbox);
    addTearDown(box.dispose);
    final first = await outbox.createJob(localPhone, [], text: '旧任务', error: '中断');
    final accepted = await outbox.createJob(localPhone, [
      snapshotFile(name: '原图.png', size: 2, bytes: [7, 8]),
    ], error: '失败');
    final snapshot = box.retryable;
    outbox.update(first.id, first.withStatus('已变化'));
    await outbox.enqueue(localPhone, [], text: '新任务', error: '失败');
    expect(box.queueRetries(snapshot), 1);
    final queued = outbox.jobs.singleWhere((job) => job.retryQueued);
    expect(queued.id, accepted.id);
    box.cancelRetry(queued);
    expect(outbox.jobs.any((job) => job.retryQueued), false);
    expect(outbox.jobs[1].files.single.path, accepted.files.single.path);
    expect(File(accepted.files.single.path!).readAsBytesSync(), [7, 8]);
  });

  testWidgets('待发送单卡和批量重试分开显示，确认前不排队，可单独取消排队', (tester) async {
    final box = _RetryBox(outbox);
    addTearDown(box.dispose);
    outbox.save(
      next: [
        Parcel('one', localPhone, const [], '第一项', '', '网络失败'),
        Parcel('two', localPhone, const [], '第二项', '', '超时'),
      ],
    );
    tester.view.physicalSize = const Size(650, 980);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (context) => Scaffold(
            body: TextButton(
              onPressed: () => openOutbox(context, controller: box),
              child: const Text('打开'),
            ),
          ),
        ),
      ),
    );
    Future<void> tap(String title) async {
      await tester.tap(find.text(title).first);
      await tester.pumpAndSettle();
    }

    await tap('打开');
    expect(find.text('重试'), findsNWidgets(2));
    await tap('批量重试失败项');
    expect(find.text('批量重试 2 项？'), findsOneWidget);
    await tap('取消');
    expect(box.retryable, hasLength(2));
    await tap('批量重试失败项');
    await tap('确认重试');
    expect(outbox.jobs.every((job) => job.retryQueued), isTrue);
    expect(find.text('取消排队'), findsNWidgets(2));
    await tap('取消排队');
    expect(box.retryable.single.text, '第一项');
    expect(outbox.jobs.last.retryQueued, isTrue);
    await tap('关闭');
    await tester.pumpWidget(const SizedBox());
  });

  test('禁止将引擎私有文件通过图片副本或临时链接发出', () async {
    final store = RemoteStore(Directory(path.join(root.path, 'private')));
    store.engine.createSync(recursive: true);
    final data = File(path.join(store.engine.path, 'private.bin'))..writeAsBytesSync([0, 1]);
    final file = snapshotFile(name: '图片.png', size: 2, path: data.path);
    for (final kind in ['files', 'share', 'realtimeImage']) {
      await expectLater(store.prepare(RemoteDraft(files: [file], kind: kind)), throwsA(isA<RemoteError>()));
    }
    final protectedQueue = OutboxStore(outbox.dir, remote: store)..load();
    await expectLater(protectedQueue.enqueue(peer, [file]), throwsA(isA<RemoteError>()));
    await expectLater(protectedQueue.enqueue(const Receiver('local:station', '本机'), [file]), throwsA(isA<RemoteError>()));
    expect(outbox.dir.listSync(), isEmpty);
    expect(store.sources.existsSync(), false);
    expect(data.readAsBytesSync(), [0, 1]);
  });

  test('局域网优先必须是 HTTPS、已绑定、独立且匹配的指纹', () {
    final lan = Device.empty.copyWith(alias: '手机', ip: '192.0.2.1', port: 53317, fingerprint: 'abc', https: true);
    expect(findBoundLan(phone, [lan]), same(lan));
    expect(findBoundLan(phone, [lan.copyWith(https: false)]), isNull);
    expect(findBoundLan(phone, [lan.copyWith(fingerprint: 'OTHER')]), isNull);
    expect(findBoundLan(RemotePeer({'id': 'phone', 'fingerprint': 'ABC'}), [lan]), isNull);
    final shared = RemotePeer({'id': 'phone', 'binding': 'a', 'fingerprint': legacySharedFingerprint});
    expect(findBoundLan(shared, [lan.copyWith(fingerprint: legacySharedFingerprint)]), isNull);
  });

  test('解绑造成的取消不会自动删除锁定项，重新绑定同一设备也不转移副本', () async {
    final job = await outbox.createJob(peer, [
      snapshotFile(name: '附件.png', size: 3, bytes: [1, 2, 3]),
    ]);
    RemoteState state(String binding, {String id = 'phone'}) => RemoteState({
      'peers': [
        if (binding.isNotEmpty) {'id': id, 'name': '手机', 'binding': binding},
      ],
      'tasks': [
        {'peer': 'phone', 'id': 'transfer', 'clientId': job.id, 'phase': 'cancelled', 'direction': 'send'},
      ],
    });
    expect(job.syncRemoteStatus(state('first')), isNull);
    for (final status in [state(''), state('second'), state('first', id: 'other')]) {
      final item = job.syncRemoteStatus(status);
      expect(item?.locked, true);
      outbox.update(job.id, item);
      final saved = (OutboxStore(outbox.dir)..load()).jobs.single;
      expect(saved.locked, true);
      expect(saved.id, job.id);
      expect(File(saved.files.single.path!).readAsBytesSync(), [1, 2, 3]);
      expect(saved.syncRemoteStatus(state('first')), same(saved));
    }
  });

  test('切回局域网时仅未开始的新任务可走 LAN，已有任务和批量失败重试保持内核 id', () async {
    final job = await outbox.createJob(peer, [], text: '只发一次');
    final lan = Device.empty.copyWith(alias: '手机', ip: '192.0.2.1', port: 53317, fingerprint: 'ABC', https: true);
    final verified = Receiver.remote(phone, lan);
    expect(job.useRemoteEngine(verified, RemoteState({})), false);
    expect(job.useRemoteEngine(peer, RemoteState({})), true);
    for (final phase in ['hashing', 'connecting', 'transferring', 'paused', 'failed', 'done']) {
      final state = RemoteState({
        'peers': [
          {'id': 'phone', 'binding': 'first'},
        ],
        'tasks': [
          {'id': 'transfer', 'clientId': job.id, 'phase': phase, 'peer': 'phone', 'direction': 'send'},
        ],
      });
      expect(job.useRemoteEngine(verified, state), true, reason: phase);
      final item = job.syncRemoteStatus(state);
      if (phase == 'done') {
        expect(item, isNull);
      } else {
        expect(item?.id, job.id);
        expect(item?.error, isNotEmpty);
      }
    }
  });

  test('旧授权不会转给重新绑定的同名设备，落盘不保存临时 LAN 地址', () async {
    final lan = Device.empty.copyWith(alias: '手机', ip: '192.0.2.1', port: 53317, fingerprint: 'ABC', https: true);
    final verified = Receiver.remote(phone, lan);
    await outbox.enqueue(verified, [], text: '仅发给旧绑定');
    outbox.save(auto: [verified]);
    final restored = OutboxStore(outbox.dir)..load();
    expect(restored.jobs.single.to.lan, isNull);
    expect(restored.next({peer.key})?.text, '仅发给旧绑定');
    expect(restored.next({'remote:phone:second'}), isNull);
    expect(restored.next({'wifi:ABC'}), isNull);
    expect(restored.auto(const Receiver('remote:phone:second', '手机')), false);
    expect(const Receiver('remote:phone:', '手机').supportsAuto, false);
  });

  test('本机中转站与待发送各保留独立副本和文件夹结构，合并的附文不丢失', () async {
    const local = Receiver('local:station', '本机');
    final bytes = utf8.encode('附文');
    final original = File(path.join(root.path, 'source'))..writeAsBytesSync([1, 2, 3]);
    await station.enqueue(local, [
      snapshotFile(name: '资料/图片.png', size: 3, path: original.path),
      snapshotFile(name: '文字消息.txt', bytes: bytes, size: bytes.length, type: FileType.text),
    ]);
    original.writeAsBytesSync([4, 5, 6]);
    final parcel = (OutboxStore(station.dir)..load()).jobs.single;
    expect(parcel.text, '附文');
    expect(parcel.files.single.name, '资料/图片.png');
    expect(parcel.files.single.bytes, isNull);
    final first = File(parcel.files.single.path!);
    expect(first.readAsBytesSync(), [1, 2, 3]);
    final job = await outbox.createJob(peer, parcel.files, text: parcel.text, kind: parcel.kind);
    expect(job.remoteKind, 'files');
    expect(job.text, '附文');
    final next = File(job.files.single.path!);
    expect(next.path, isNot(first.path));
    expect(next.readAsBytesSync(), [1, 2, 3]);
    final remote = RemoteStore(Directory(path.join(root.path, 'remote')));
    final data = await remote.prepare(RemoteDraft(files: parcel.files, text: parcel.text));
    final copy = File((data['files'] as List).single['path']);
    expect(path.isWithin(remote.sources.path, copy.path), true);
    station.update(parcel.id, null);
    expect(await first.exists(), false);
    expect(await copy.readAsBytes(), [1, 2, 3]);
    expect(next.readAsBytesSync(), [1, 2, 3]);
    expect(original.readAsBytesSync(), [4, 5, 6]);
  });

  test('普通文字、剪贴板、实时图文类型跨重启不混淆，拒绝永久无法发送的超长文字', () async {
    final store = RemoteStore(Directory(path.join(root.path, 'remote')));
    final bytes = utf8.encode('文字');
    for (final (name, kind) in [('文字消息.txt', 'text'), (ferryClipboardFileName, 'clipboardText')]) {
      final file = snapshotFile(name: name, size: bytes.length, bytes: bytes, type: FileType.text);
      final data = await store.prepare(RemoteDraft(files: [file]));
      expect(data['kind'], kind);
      expect(data['files'], isEmpty);
      expect(data['text'], '文字');
      await outbox.enqueue(peer, [file]);
    }
    await outbox.enqueue(peer, [], text: '实时');
    final image = snapshotFile(name: '截图.png', size: 1, bytes: [9]);
    await outbox.enqueue(peer, [image], text: '图注', ext: 'png');
    await outbox.enqueue(peer, [image], ext: 'png', kind: 'clipboardImage');
    await expectLater(outbox.enqueue(peer, [], text: '文' * 22000), throwsA(isA<RemoteError>()));
    final restored = OutboxStore(outbox.dir)..load();
    expect(restored.jobs.map((p) => p.remoteKind), ['text', 'clipboardText', 'realtimeText', 'realtimeImage', 'clipboardImage']);
  });

  testWidgets('快捷发送对离线绑定明确显示加入待发，选择后仍需再次确认', (tester) async {
    final target = Receiver(peer.key, peer.name, null, true);
    var submitted = 0;
    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (context) => Scaffold(
            body: TextButton(
              onPressed: () => showDialog<void>(
                context: context,
                builder: (_) => QuickSendPreview(
                  text: '预览',
                  image: null,
                  discover: () async => [target],
                  submit: (peer) async {
                    expect(peer.queueOnly, true);
                    submitted++;
                    return null;
                  },
                ),
              ),
              child: const Text('打开'),
            ),
          ),
        ),
      ),
    );
    await tester.tap(find.text('打开'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('手机'));
    await tester.pumpAndSettle();
    expect(submitted, 0);
    expect(find.text('加入待发送'), findsOneWidget);
    await tester.tap(find.text('加入待发送'));
    await tester.pumpAndSettle();
    expect(submitted, 1);
  });

  testWidgets('中转站空态、长名称、移除确认及取消', (tester) async {
    final box = FerryOutbox()
      ..station = station
      ..stationReady = true;
    await tester.pumpWidget(MaterialApp(home: StationPage(box, selection: const [])));
    expect(find.text('还没有暂存内容。'), findsOneWidget);
    await box.stage([snapshotFile(name: '文字消息.txt', size: 5, type: FileType.text, bytes: utf8.encode('内容' * 50))]);
    await tester.pumpAndSettle();
    await tester.tap(find.text('移除'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    expect(station.jobs, hasLength(1));
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect(station.jobs, hasLength(1));
    await tester.tap(find.text('移除'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    await tester.tap(find.text('移除').last);
    await tester.pumpAndSettle();
    expect(station.jobs, isEmpty);
    await tester.pumpWidget(const SizedBox());
    box.dispose();
  });
}
