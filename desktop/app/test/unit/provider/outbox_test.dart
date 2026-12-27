import 'dart:io';
import 'package:localsend_app/provider/network/send_provider.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_isolates/model/device.dart';
import 'package:localsend_isolates/model/file_status.dart';
import 'package:localsend_isolates/model/session_status.dart';
import 'package:test/test.dart';

void main() {
  test('retry follows a new endpoint only for the original device and transport', () {
    final old = Device.empty.copyWith(ip: '172.25.8.12', port: 53317, fingerprint: 'A', https: true);
    final moved = old.copyWith(ip: '172.25.9.20', port: 53318);
    expect(retryDestination(old, {'A': moved}), same(moved));
    expect(retryDestination(old, {'A': moved.copyWith(fingerprint: 'B')}), same(old));
    expect(retryDestination(old, {'A': moved.copyWith(https: false)}), same(old));
    expect(retryDestination(old, {}), same(old));
    expect(refused('已取消输入 PIN'), isFalse);
  });

  test('only interrupted or failed items are eligible for batch retry', () {
    expect(retryableSession(SessionStatus.declined), isFalse);
    expect(retryableSession(SessionStatus.canceledByReceiver), isFalse);
    expect(retryableSession(SessionStatus.finishedWithErrors), isTrue);
    expect(retryableFile(FileStatus.skipped), isFalse);
    expect(retryableFile(FileStatus.finished), isFalse);
    expect(retryableFile(FileStatus.queue), isTrue);
    expect(retryableFile(FileStatus.failed), isTrue);
    expect(refused('已拒绝'), isTrue);
    expect(refused('连接超时'), isFalse);
  });

  test('restores immutable file and message drafts, never auto sends to another device', () async {
    final temp = await Directory.systemTemp.createTemp('ferry_outbox_');
    addTearDown(() => temp.delete(recursive: true));
    final dir = Directory('${temp.path}/jobs');
    final store = OutboxStore(dir)..load();
    final lan = Receiver.wifi(Device.empty.copyWith(alias: 'Phone', ip: '192.168.1.1', port: 53317, https: true, fingerprint: 'ABC'));
    const bt = Receiver('bt:01', 'Phone');
    final file = await File('${temp.path}/original').writeAsString('abc');
    await store.enqueue(lan, [
      snapshotFile(name: 'folder/a', size: 3, path: file.path),
      snapshotFile(name: 'b', size: 1, bytes: [2]),
    ]);
    await file.writeAsString('edited');
    final initial = store.jobs.single;
    expect(store.next({lan.key}), isNull);
    store.save(auto: [lan], binding: '关闭');
    expect(store.next({bt.key}), isNull);
    expect(store.next({lan.key})?.id, initial.id);
    store.update(initial.id, initial.withStatus('中断', [initial.files.first]));
    await store.enqueue(bt, [], text: '备忘');
    final loaded = OutboxStore(dir)..load();
    expect(loaded.shortcut, '关闭');
    expect(loaded.jobs.last.text, '备忘');
    expect(loaded.jobs.first.to.lan?.fingerprint, 'ABC');
    expect(loaded.next({bt.key, lan.key}), isNull);
    final saved = loaded.jobs.first.files.single;
    expect(saved.name, 'folder/a');
    expect(await File(saved.path!).readAsString(), 'abc');
    loaded.update(initial.id, null);
    expect(loaded.jobs.single.text, '备忘');
    expect(await file.readAsString(), 'edited');
    expect(await File(saved.path!).exists(), isFalse);
  });
}
