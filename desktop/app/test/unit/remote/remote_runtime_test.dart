import 'dart:convert';
import 'dart:ffi';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:ffi/ffi.dart';
import 'package:localsend_app/model/persistence/realtime_message.dart';
import 'package:localsend_app/provider/persistence_provider.dart';
import 'package:localsend_app/provider/realtime_hub_provider.dart';
import 'package:localsend_app/provider/receive_history_provider.dart';
import 'package:localsend_app/provider/remote/remote_controller.dart';
import 'package:localsend_app/provider/remote/remote_runtime.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/provider/remote/remote_store.dart';
import 'package:mockito/mockito.dart';
import 'package:path/path.dart' as path;
import 'package:refena_flutter/refena_flutter.dart';
import 'package:test/test.dart';
import 'package:win32/win32.dart' as windows;

import '../../mocks.mocks.dart';

void main() {
  late Directory temp;
  late RefenaContainer ref;
  setUp(() {
    temp = (Directory('build')..createSync(recursive: true)).createTempSync('remote_publish_').absolute;
    final prefs = MockPersistenceService();
    when(prefs.historyLimit).thenReturn(30);
    when(prefs.isSaveToHistory()).thenReturn(true);
    ref = RefenaContainer(
      overrides: [
        persistenceProvider.overrideWithValue(prefs),
        realtimeHubProvider.overrideWithNotifier((_) => RealtimeHubController(null, temp)),
      ],
    );
  });
  tearDown(() {
    ref.disposeContainer();
    temp.deleteSync(recursive: true);
  });

  RemoteController controller(List<String> calls) {
    final result = RemoteController(
      call: (op, [args = const {}]) async {
        calls.add(op);
        return null;
      },
      store: RemoteStore(Directory(path.join(temp.path, 'private'))),
      defaultDirectory: () async => temp.path,
      publish: (task, paths) => publishRemoteTask(ref, task, paths),
      notify: (_) {},
    );
    addTearDown(result.dispose);
    return result;
  }

  // 允许普通读写，独占删除权。模拟其他应用占用正式历史，迫使 Windows 原子替换失败。
  Future<void> whileLocked(File file, Future<void> Function() attempt) async {
    final handle = using(
      (arena) => windows.CreateFile(
        file.path.toNativeUtf16(allocator: arena),
        windows.GENERIC_READ,
        windows.FILE_SHARE_READ | windows.FILE_SHARE_WRITE,
        nullptr,
        windows.OPEN_EXISTING,
        windows.FILE_ATTRIBUTE_NORMAL,
        0,
      ),
    );
    expect(handle, isNot(windows.INVALID_HANDLE_VALUE));
    try {
      await attempt();
    } finally {
      windows.CloseHandle(handle);
    }
  }

  for (final image in [true, false]) {
    test('远程${image ? '图片' : '文字'}历史被锁时保留旧档和接收副本，同一 ID 重试持久化成功才回执', () async {
      final hub = ref.notifier(realtimeHubProvider);
      await hub.loadFuture;
      await hub.addIncomingText(senderAlias: '旧设备', channel: 'Wi-Fi', text: '原记录');
      final history = File(path.join(temp.path, 'history.json'));
      final original = history.readAsStringSync();
      final source = File(path.join(temp.path, 'source.blob'))..writeAsBytesSync([1, 2, 3]);
      final calls = <String>[];
      final remote = controller(calls);
      final task = RemoteTask({
        'id': 'locked',
        'direction': 'receive',
        'name': '新设备',
        'route': 'direct',
        'kind': image ? 'realtimeImage' : 'realtimeText',
        'phase': 'received',
        'text': '新消息',
        if (image)
          'files': [
            {'name': '照片.png', 'path': source.path, 'size': 3, 'sha256': sha256.convert(source.readAsBytesSync()).toString()},
          ],
      });
      await whileLocked(history, () async {
        for (var i = 0; i < 2; i++) {
          await remote.save(task);
          expect(calls, isEmpty);
          expect(remote.store.published(task.id), isFalse);
          expect(remote.errors, contains(task.id));
          expect(hub.state.messages, hasLength(2));
          expect(history.readAsStringSync(), original);
          expect(temp.listSync().where((file) => file.path.endsWith('.tmp')), isEmpty);
          if (image) expect(hub.imagesDir.listSync(), hasLength(1));
        }
      });
      await remote.save(task);
      expect(calls, ['saved']);
      expect(remote.errors, isEmpty);
      expect(remote.store.published(task.id), isTrue);
      final records = jsonDecode(history.readAsStringSync()) as List;
      expect(records.map((m) => m['text']), ['原记录', '新消息']);
      if (image) expect(hub.imagesDir.listSync(), hasLength(1));
    }, skip: !Platform.isWindows);
  }

  test('重发成功但历史被锁时保留原消息，成功写盘前不移除远程任务', () async {
    final hub = ref.notifier(realtimeHubProvider);
    await hub.loadFuture;
    final previous = await hub.addOutgoingText(peerAlias: '手机', channel: 'Wi-Fi', text: '重发', failed: true);
    final history = File(path.join(temp.path, 'history.json'));
    final calls = <String>[];
    final remote = controller(calls);
    final task = RemoteTask({
      'id': 'retry',
      'direction': 'send',
      'clientId': 'retry_${previous!.id}',
      'kind': 'realtimeText',
      'phase': 'done',
      'route': 'relay',
      'text': '重发',
    });
    await whileLocked(history, () async {
      await remote.retryPublish(task);
      await remote.retryPublish(task);
      expect(calls, isEmpty);
      expect(remote.errors, contains(task.id));
      expect(hub.state.messages.single.failed, isFalse);
      expect((jsonDecode(history.readAsStringSync()) as List).single['failed'], isTrue);
    });
    await remote.retryPublish(task);
    expect(calls, ['dismiss']);
    expect(hub.state.messages.single.id, previous.id);
    expect((jsonDecode(history.readAsStringSync()) as List).single['channel'], '加密中转');
  }, skip: !Platform.isWindows);

  test('含附文的普通文件进实际保存路径的历史，附文进实时，重放不重复', () async {
    final incoming = RemoteTask({
      'id': 'task-original',
      'direction': 'receive',
      'name': '对方',
      'route': 'direct',
      'kind': 'files',
      'text': '配套说明',
      'files': [
        {'name': 'a.pdf', 'size': 123},
      ],
    });
    final saved = [path.join(temp.path, 'a (1).pdf')];
    await publishRemoteTask(ref, incoming, saved);
    await publishRemoteTask(ref, incoming, saved);
    final item = ref.read(receiveHistoryProvider).single;
    expect(item.fileName, 'a (1).pdf');
    expect(item.path, saved.single);
    final note = ref.read(realtimeHubProvider).messages.single;
    expect(note.text, '配套说明');
    expect(note.direction, RealtimeDirection.incoming);
    expect(note.channel, '远程直连');
  });

  test('中转图片进实时受管目录，不进入普通下载历史，重放时复用已发布记录', () async {
    final source = File(path.join(temp.path, 'image.blob'))..writeAsBytesSync([1, 2, 3]);
    final task = RemoteTask({
      'id': 'task-picture',
      'direction': 'receive',
      'name': '对方',
      'route': 'relay',
      'kind': 'clipboardImage',
      'text': '配文',
      'files': [
        {'name': '照片.png', 'path': source.path, 'size': 3, 'sha256': sha256.convert(source.readAsBytesSync()).toString()},
      ],
    });
    final paths = await publishRemoteTask(ref, task, const []);
    expect(File(paths.single).readAsBytesSync(), [1, 2, 3]);
    expect(path.dirname(paths.single), path.join(temp.path, 'images'));
    expect(await publishRemoteTask(ref, task, const []), paths);
    expect(ref.read(receiveHistoryProvider), isEmpty);
    final entry = ref.read(realtimeHubProvider).messages.single;
    expect(entry.channel, '加密中转');
    expect(entry.imageName, '照片.png');
    expect(entry.text, '配文');
    expect(entry.imagePath, paths.single);
  });

  test('大量接收只持久化一次最近 30 条，重复回执不挤入旧条目', () async {
    final files = List.generate(500, (i) => {'name': 'f$i.txt', 'size': i});
    final task = RemoteTask({'id': 'bulk', 'direction': 'receive', 'kind': 'files', 'files': files});
    final paths = List.generate(500, (i) => path.join(temp.path, 'f$i.txt'));
    await publishRemoteTask(ref, task, paths);
    await publishRemoteTask(ref, task, paths);
    final history = ref.read(receiveHistoryProvider);
    expect(history, hasLength(30));
    expect(history.first.path, paths.last);
    expect(history.last.path, paths[470]);
    verify((ref.read(persistenceProvider) as MockPersistenceService).setReceiveHistory(any)).called(1);
  });
}
