// 日志写入与轮转的回归测试。
//
// 跑法：
//   cd desktop
//   flutter test packages/localsend_isolates/test/log_sink_test.dart
//
// 这些测试只在有文件系统的平台上跑（web 上 LogSink 是空实现）。
//
// ★ 为什么用 maxBytesForTest 而不是真写 2 MB
//
// 生产实现每条日志都 flushSync（否则崩溃后日志全丢），写 11 MB 要六分钟。
// 轮转逻辑跟阈值大小无关，所以测试把阈值设成 4 KB，几百字节就能触发。
//
// ★ 文件名格式：ferry-<tag>-<序号>.log（不带时间戳）

@TestOn('vm')
library;

import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:localsend_isolates/util/log_sink_io.dart';

/// 测试用的小阈值：4 KB。
const int _tinyMax = 4 * 1024;

Directory _tempDir() => Directory.systemTemp.createTempSync('ferry_log_test_');

String _sep() => Platform.pathSeparator;

/// 写 [lines] 行，每行约 [lineLen] 字节。
void _writeLines(LogSink sink, int lines, {int lineLen = 100}) {
  for (var i = 0; i < lines; i++) {
    sink.write('${'A' * (lineLen - 1)}\n');
  }
}

/// 目录里属于 [tag] 的日志文件，按序号排好（小 → 大）。
List<File> _logsOf(Directory dir, String tag) {
  final prefix = 'ferry-$tag-';
  final files = dir
      .listSync()
      .whereType<File>()
      .where((f) => f.uri.pathSegments.last.startsWith(prefix) && f.path.endsWith('.log'))
      .toList();
  files.sort((a, b) => _indexOf(a).compareTo(_indexOf(b)));
  return files;
}

int _indexOf(File f) {
  final name = f.uri.pathSegments.last;
  return int.parse(name.substring(0, name.length - '.log'.length).split('-').last);
}

void main() {
  group('LogSink', () {
    late Directory dir;

    setUp(() => dir = _tempDir());
    tearDown(() {
      if (dir.existsSync()) dir.deleteSync(recursive: true);
    });

    test('第一条日志就建出文件，内容对得上', () {
      final sink = LogSink.tryCreate('main', overrideDir: dir)!;
      sink.write('hello world\n');

      final files = _logsOf(dir, 'main');
      expect(files, hasLength(1));
      expect(files.first.readAsStringSync(), 'hello world\n',
          reason: '每条都 flushSync，不调 dispose 也应当已经落盘');
      sink.dispose();
    });

    test('文件名只带序号，不带时间戳', () {
      final sink = LogSink.tryCreate('main', overrideDir: dir)!;
      sink.write('x\n');

      expect(_logsOf(dir, 'main').single.uri.pathSegments.last, 'ferry-main-0.log');
      sink.dispose();
    });

    test('超过阈值就换新文件', () {
      final sink = LogSink.tryCreate('main', overrideDir: dir, maxBytesForTest: _tinyMax)!;

      // 阈值 4 KB，每行 100 字节，写 100 行 = 10 KB，必然切出多个文件。
      _writeLines(sink, 100);

      final files = _logsOf(dir, 'main');
      expect(files.length, greaterThan(1), reason: '应当轮转过');
      for (final f in files) {
        // 最后一次写入会略微超过阈值（写完才判断），允许超一行
        expect(f.lengthSync(), lessThanOrEqualTo(_tinyMax + 200),
            reason: '${f.uri.pathSegments.last} 超过阈值');
      }
      sink.dispose();
    });

    test('只保留最近 5 个文件', () {
      final sink =
          LogSink.tryCreate('main', overrideDir: dir, maxBytesForTest: _tinyMax)!;
      addTearDown(sink.dispose);

      // 每 4 KB 一个文件，写 400 行（40 KB）会切出 10 个左右，触发清理。
      _writeLines(sink, 400);

      final files = _logsOf(dir, 'main');
      expect(files.length, lessThanOrEqualTo(5),
          reason: '最多留 5 个，实际 ${files.length}');
      expect(files.length, greaterThan(1), reason: '应当真的轮转过');

      // 留下的应当是最新的那些（序号大的）
      final kept = files.map(_indexOf).toList();
      final maxIdx = kept.reduce((a, b) => a > b ? a : b);
      expect(kept, contains(maxIdx), reason: '最新那个必须留着');
    });

    test('旧日志时间相同且晚于当前文件时，仍按序号保留最新 5 份', () {
      for (var i = 0; i < 5; i++) {
        File('${dir.path}${_sep()}ferry-main-$i.log')
          ..writeAsStringSync('A' * _tinyMax)
          ..setLastModifiedSync(DateTime.utc(2099, 1, 1));
      }
      final sink = LogSink.tryCreate('main', overrideDir: dir, maxBytesForTest: _tinyMax)!;
      addTearDown(sink.dispose);
      sink.write('new\n');

      expect(_logsOf(dir, 'main').map(_indexOf), [1, 2, 3, 4, 5]);
    });

    test('不碰别的 tag 的日志文件', () {
      File('${dir.path}${_sep()}ferry-rust-0.log').writeAsStringSync('other\n');
      File('${dir.path}${_sep()}ferry-main-worker-0.log').writeAsStringSync('worker\n');
      File('${dir.path}${_sep()}unrelated.txt').writeAsStringSync('keep me\n');

      final sink =
          LogSink.tryCreate('main', overrideDir: dir, maxBytesForTest: _tinyMax)!;
      _writeLines(sink, 400);

      final names = dir.listSync().whereType<File>().map((f) => f.uri.pathSegments.last).toList();
      expect(names, contains('ferry-rust-0.log'), reason: '别的 tag 的文件不能删');
      expect(names, contains('ferry-main-worker-0.log'), reason: '同一前缀的其他 tag 也要保留');
      expect(names, contains('unrelated.txt'), reason: '非日志文件不能删');
      sink.dispose();
    });

    test('重启后接着写同一个文件，不覆盖旧内容', () {
      final first = LogSink.tryCreate('main', overrideDir: dir)!;
      first.write('before restart\n');
      first.dispose();

      expect(_logsOf(dir, 'main'), hasLength(1));

      // 模拟重启：新建 sink 指向同一目录
      final second = LogSink.tryCreate('main', overrideDir: dir)!;
      second.write('after restart\n');

      final after = _logsOf(dir, 'main');
      expect(after, hasLength(1), reason: '重启不该多建文件');
      final content = after.first.readAsStringSync();
      expect(content, contains('before restart'));
      expect(content, contains('after restart'));
      second.dispose();
    });

    test('启动时如果当前文件已超限，换新文件', () {
      // 模拟「上次被强杀，写到超限没来得及轮转」
      final stale = File('${dir.path}${_sep()}ferry-main-0.log');
      stale.writeAsStringSync('A' * (_tinyMax + 500));

      final sink =
          LogSink.tryCreate('main', overrideDir: dir, maxBytesForTest: _tinyMax)!;
      sink.write('fresh\n');

      // 旧的超限文件内容不能被改动
      expect(stale.lengthSync(), _tinyMax + 500, reason: '旧文件不该被追加');

      final files = _logsOf(dir, 'main');
      expect(files, hasLength(2), reason: '应当新建一个文件');

      final fresh = files.firstWhere((f) => f.path != stale.path);
      expect(fresh.readAsStringSync(), 'fresh\n', reason: '新日志要写进新文件');
      expect(_indexOf(fresh), 1, reason: '新文件序号应当是 1');
      sink.dispose();
    });

    test('超长单条日志会被截断，不撑爆文件', () {
      final sink = LogSink.tryCreate('main', overrideDir: dir)!;
      sink.write('${'Z' * 100000}\n');

      final f = _logsOf(dir, 'main').single;
      expect(f.lengthSync(), lessThan(20 * 1024),
          reason: '单条日志应当被截断到 8 KB 以内');
      expect(f.readAsStringSync(), contains('已截断'));
      sink.dispose();
    });

    test('dispose 之后再写不抛异常', () {
      final sink = LogSink.tryCreate('main', overrideDir: dir)!;
      sink.write('first\n');
      sink.dispose();

      expect(() => sink.write('after dispose\n'), returnsNormally);
    });
  });
}
