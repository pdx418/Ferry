import 'dart:convert';
import 'dart:io';
import 'dart:isolate';

import 'package:localsend_app/provider/remote/windows_key.dart';
import 'package:path/path.dart' as path;
import 'package:test/test.dart';

void main() {
  group('Windows 远程身份', () {
    late Directory root;
    late File file;
    setUp(() {
      root = (Directory('build')..createSync(recursive: true)).createTempSync('windows_key_');
      file = File(path.join(root.path, 'master.dpapi'));
    });
    tearDown(() => root.deleteSync(recursive: true));

    test('同一 Windows 用户跨 isolate 重读同一密钥，磁盘只有 DPAPI 密文', () async {
      final value = readWindowsMaster(root);
      expect(value, matches(RegExp(r'^[A-Za-z0-9_-]{43}$')));
      final decoded = base64Url.decode(base64Url.normalize(value));
      expect(decoded.length, 32);
      expect(file.readAsBytesSync(), isNot(orderedEquals(decoded)));
      expect(await Isolate.run(() => readWindowsMaster(root)), value);
      expect(root.listSync(), hasLength(1));
    });

    test('并发首次启动只生成一个身份', () async {
      final results = await Future.wait(List.generate(4, (_) => Isolate.run(() => readWindowsMaster(root))));
      expect(results.toSet(), hasLength(1));
      expect(root.listSync(), hasLength(1));
    });

    test('异常密钥不能覆盖，不允许原地重置身份', () {
      final bytes = List<int>.filled(256, 1);
      file.writeAsBytesSync(bytes);
      expect(() => readWindowsMaster(root), throwsFormatException);
      expect(file.readAsBytesSync(), orderedEquals(bytes));
    });

    test('身份数据存在时拒绝静默替换丢失的密钥', () {
      File(path.join(root.path, 'existing')).writeAsStringSync('data');
      expect(() => readWindowsMaster(root), throwsFormatException);
      expect(file.existsSync(), isFalse);
    });
  }, skip: !Platform.isWindows);
}
