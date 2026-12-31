import 'dart:convert';
import 'dart:io';

import 'package:crypto/crypto.dart' as crypto;
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/provider/remote/remote_store.dart';
import 'package:localsend_isolates/model/file_type.dart';
import 'package:path/path.dart' as path;
import 'package:test/test.dart';

void main() {
  late Directory temp;
  late Directory dest;
  late RemoteStore store;
  setUp(() {
    temp = (Directory('build')..createSync(recursive: true)).createTempSync('remote_store_').absolute;
    store = RemoteStore(Directory(path.join(temp.path, 'private'))..createSync());
    dest = Directory(path.join(temp.path, '下载'))..createSync();
  });
  tearDown(() => temp.deleteSync(recursive: true));

  RemoteTask task(File source, {bool duplicate = false, String? digest}) => RemoteTask({
    'id': 'test-transfer',
    'phase': 'received',
    'direction': 'receive',
    'kind': 'files',
    'files': [
      {
        'name': '一级/二级/照片.png',
        'size': source.lengthSync(),
        'path': source.path,
        'sha256': digest ?? crypto.sha256.convert(source.readAsBytesSync()).toString(),
        'duplicate': duplicate,
      },
    ],
  });

  test('拒绝绝对路径、空段、路径穿越、设备名和 NTFS 数据流', () {
    for (final invalid in ['../a', 'a//b', './file', r'C:\other', r'\\host\a', 'a.', 'a ', 'com1.dat', 'nul .txt', 'a:stream']) {
      expect(() => remoteName(invalid), throwsA(isA<RemoteError>()), reason: invalid);
    }
    expect(remoteName(r'文件夹\照片.JPG'), '文件夹/照片.JPG');
  });

  test('混合批次保留文件夹名、内存文件与纯文字，清理仅触及临时副本', () async {
    final userFile = File(path.join(temp.path, 'uuid.blob'))..writeAsStringSync('ferry');
    final words = utf8.encode('随附文字');
    final draft = RemoteDraft(
      files: [
        snapshotFile(name: '文档/原稿.md', path: userFile.path, size: 5),
        snapshotFile(name: '消息', bytes: words, size: words.length, type: FileType.text),
        snapshotFile(name: '截图.png', bytes: [1, 2, 3], size: 3),
      ],
    );
    final prepared = await store.prepare(draft);
    expect(prepared['text'], '随附文字');
    expect(prepared['kind'], 'files');
    final files = (prepared['files'] as List).cast<RemoteJson>();
    expect(files.first['name'], '文档/原稿.md');
    expect(files.first['path'], userFile.path);
    final snapshot = File(files.last['path']);
    expect(snapshot.readAsBytesSync(), [1, 2, 3]);
    await store.release(draft.clientId);
    expect(snapshot.existsSync(), isFalse);
    expect(userFile.readAsStringSync(), 'ferry');
  });

  test('传输失败时不留内存副本，超出 UTF-8 上限禁止提交', () async {
    final draft = RemoteDraft(
      kind: 'realtimeImage',
      files: [
        snapshotFile(name: '照片.jpg', bytes: [1], size: 1),
      ],
      text: '中' * 22000,
    );
    await expectLater(store.prepare(draft), throwsA(isA<RemoteError>()));
    expect(store.sources.listSync(), isEmpty);
  });

  test('相同大小的候选交内核校验，不覆盖同名不同内容，重启后同一任务只落盘一次', () async {
    final prior = File(path.join(dest.path, '一级', '二级', '照片.png'))
      ..createSync(recursive: true)
      ..writeAsStringSync('old');
    final src = File(path.join(temp.path, 'received'))..writeAsStringSync('new');
    final incoming = task(src);
    final candidates = await store.plan(incoming, dest.path);
    expect(candidates.single['index'], 0);
    expect(path.equals(candidates.single['path'], prior.path), isTrue);
    final result = await store.saveFiles(incoming);
    expect(path.basename(result.single), '照片 (1).png');
    expect(File(result.single).readAsStringSync(), 'new');
    expect(prior.readAsStringSync(), 'old');
    final restarted = RemoteStore(store.root);
    expect(await restarted.saveFiles(incoming), result);
    expect(prior.parent.listSync(), hasLength(2));
    restarted.markPublished(incoming.id, result);
    expect(store.published(incoming.id), isTrue);
    expect(store.publishedPaths(incoming.id), result);
    store.forget(incoming.id);
    expect(store.published(incoming.id), isFalse);
  }, skip: !Platform.isWindows);

  test('跨目录免传从本地复制到期望层级，原副本被清除后本次文件仍可恢复', () async {
    final src = File(path.join(temp.path, 'saved.png'))..writeAsStringSync('existing');
    final incoming = task(src, duplicate: true);
    await store.plan(incoming, dest.path);
    final target = File(path.join(dest.path, '一级', '二级', '照片.png'));
    expect(await store.saveFiles(incoming), [target.path]);
    src.deleteSync();
    expect(target.readAsStringSync(), 'existing');
    expect(await store.saveFiles(incoming), [target.path]);
    expect(dest.listSync(recursive: true).whereType<File>(), hasLength(1));
  }, skip: !Platform.isWindows);

  test('同一目标命中摘要时沿用原件，未在该目录生成第二份副本', () async {
    final target = File(path.join(dest.path, '一级', '二级', '照片.png'))
      ..createSync(recursive: true)
      ..writeAsStringSync('existing');
    final incoming = task(target, duplicate: true);
    await store.plan(incoming, dest.path);
    expect(await store.saveFiles(incoming), [target.path]);
    expect(dest.listSync(recursive: true).whereType<File>(), hasLength(1));
  });

  test('免传缓存被同长度内容替换时拒绝交付，原文件与其他同名文件不受影响', () async {
    final src = File(path.join(temp.path, 'saved.png'))..writeAsStringSync('existing');
    final incoming = task(src, duplicate: true);
    final prior = File(path.join(dest.path, '一级', '二级', '照片.png'))
      ..createSync(recursive: true)
      ..writeAsStringSync('original');
    await store.plan(incoming, dest.path);
    src.writeAsStringSync('modified');
    await expectLater(store.saveFiles(incoming), throwsA(isA<RemoteError>()));
    expect(prior.readAsStringSync(), 'original');
    expect(src.readAsStringSync(), 'modified');
    expect(dest.listSync(recursive: true).whereType<File>(), hasLength(1));
  });

  test('大批次保留真实同名后缀，重放时不重复落位，正常路径只保留一份计划', () async {
    final src = File(path.join(temp.path, 'src'))..writeAsStringSync('abc');
    final hash = crypto.sha256.convert(src.readAsBytesSync()).toString();
    final names = ['a.png', 'a (1).png', for (var i = 0; i < 64; i++) '目录/f$i.txt'];
    final incoming = RemoteTask({
      'id': 'bulk',
      'phase': 'received',
      'direction': 'receive',
      'kind': 'files',
      'files': [
        for (final name in names) {'name': name, 'path': src.path, 'size': 3, 'sha256': hash, 'duplicate': true},
      ],
    });
    final original = File(path.join(dest.path, 'a.png'))..writeAsStringSync('old');
    await store.plan(incoming, dest.path);
    final paths = await store.saveFiles(incoming);
    expect(paths, hasLength(names.length));
    expect(path.basename(paths.first), 'a (2).png');
    expect(path.basename(paths[1]), 'a (1).png');
    expect(original.readAsStringSync(), 'old');
    expect(await store.saveFiles(incoming), paths);
    expect(Directory(path.join(store.root.path, 'receipts')).listSync(), hasLength(1));
  }, skip: !Platform.isWindows);

  test('并发占用改名后从追加记录恢复，忽略尾部未完成的记录', () async {
    final src = File(path.join(temp.path, 'source'))..writeAsStringSync('existing');
    final incoming = task(src);
    await store.plan(incoming, dest.path);
    final target = File(path.join(dest.path, '一级', '二级', '照片 (2).png'))
      ..createSync(recursive: true)
      ..writeAsStringSync('existing');
    final record = File(path.join(store.root.path, 'receipts', 'r-${incoming.id}.json'));
    final data = jsonDecode(record.readAsStringSync()) as RemoteJson;
    record.writeAsStringSync(jsonEncode({...data, 'batch': 'id'}));
    File('${record.path}l').writeAsStringSync('${jsonEncode(['id', 0, target.path])}\n["partial"');
    expect(await store.saveFiles(incoming), [target.path]);
    store.forget(incoming.id);
    expect(record.parent.listSync(), isEmpty);
  });

  test('转存校验失败只撤掉临时文件，保留内核的原副本', () async {
    final src = File(path.join(temp.path, 'received'))..writeAsStringSync('tampered');
    final incoming = task(src, digest: '0' * 64);
    await store.plan(incoming, dest.path);
    await expectLater(store.saveFiles(incoming), throwsA(isA<RemoteError>()));
    expect(dest.listSync(recursive: true).whereType<File>(), isEmpty);
    expect(src.existsSync(), isTrue);
  });

  test('解析错误不显示请求或含有凭据的异常文本', () {
    const secret = 'secret-never-print';
    expect(() => decodeRemoteResponse('{"data":"$secret'), throwsA(predicate((e) => !e.toString().contains(secret))));
    expect(decodeRemoteResponse('{"ok":true,"data":{"n":1}}'), {'n': 1});
    expect(() => decodeRemoteResponse('{"ok":false,"error":"已中断"}'), throwsA(predicate((e) => e.toString() == '已中断')));
  });

  test('链接只能揭示未过期的本站 https 地址，不能泄露给其他目标', () {
    const url = 'https://private.example/s/abc#key';
    RemoteLink link(String address) => RemoteLink({'state': 'ready', 'url': address, 'id': 'abc', 'left': 1, 'expires': 100});
    expect(link(url).publicUri('private.example', 50).toString(), url);
    expect(link(url).publicUri('private.example', 100), isNull);
    expect(link(url).publicUri('other.example', 1), isNull);
    expect(link('http://private.example/s/abc#key').publicUri('private.example', 1), isNull);
    expect(link('https://private.example/s/def#key').publicUri('private.example', 1), isNull);
  });

  test('同一设备重新绑定不能继承原授权，80% 和 100% 提醒按实际流量', () {
    final first = RemotePeer({'id': 'same', 'binding': 'before'});
    final state = RemoteState({
      'limit': 1000,
      'usage': 800,
      'peers': [
        {'id': 'same', 'binding': 'after'},
      ],
    });
    expect(state.byKey(first.key), isNull);
    expect(state.warningLevel, 1);
    expect(RemoteState({'limit': 1000, 'usage': 1100}).warningLevel, 2);
    expect(RemoteState({'limit': 0, 'usage': 0}).ratio, 0);
  });
}
