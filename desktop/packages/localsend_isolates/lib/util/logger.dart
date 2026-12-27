// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
import 'dart:isolate';

import 'package:localsend_isolates/util/log_sink_stub.dart'
    if (dart.library.io) 'package:localsend_isolates/util/log_sink_io.dart';
import 'package:logging/logging.dart';

bool _installed = false;

void initLogger(Level level) {
  Logger.root.level = level;

  // 只挂一次监听。
  //
  // 这个函数会被主进程和多个 isolate 分别调用（见 `cache_helper.dart`、
  // `isolate/child/main.dart`）。重复注册会让每条日志被打印和写盘多次。
  if (_installed) return;
  _installed = true;

  LogSink? sink;
  try {
    // 用 isolate 的名字区分文件：主 isolate 没有名字，落到 'main'。
    //
    // 为什么必须分开：后台 isolate 也在跑网络收发，如果和主进程写同一个
    // 文件，两个进程的写入会互相穿插，还可能撞上文件锁。
    sink = LogSink.tryCreate(Isolate.current.debugName ?? 'main');
  } catch (_) {
    sink = null;
  }

  Logger.root.onRecord.listen((record) {
    // ── 控制台：保留原有行为，开发时 `flutter run` 还看得见 ──
    // ignore: avoid_print
    print('${record.time} ${'[${record.level.name}]'.padLeft(9)} [${record.loggerName}] ${record.message}');

    if (record.error != null) {
      // ignore: avoid_print
      print(record.error);
    }

    if (record.stackTrace != null) {
      // ignore: avoid_print
      print(record.stackTrace);
    }

    // ── 落盘：和上面控制台格式对齐，方便两边对照 ──
    sink?.write(_format(record));
  });
}

String _format(LogRecord r) {
  final b = StringBuffer()
    ..write(r.time.toIso8601String())
    ..write(' [')
    ..write(r.level.name)
    ..write('] [')
    ..write(r.loggerName)
    ..write('] ')
    ..write(r.message)
    ..write('\n');

  if (r.error != null) {
    b
      ..write('    error: ')
      ..write(r.error)
      ..write('\n');
  }

  if (r.stackTrace != null) {
    for (final line in r.stackTrace.toString().trimRight().split('\n')) {
      b
        ..write('    ')
        ..write(line)
        ..write('\n');
    }
  }

  return b.toString();
}
