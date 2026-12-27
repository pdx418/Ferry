/// 把日志写到磁盘。
///
/// # 为什么要自己写，不用现成的日志包
///
/// 项目里已经有 20 多个模块在用 `package:logging`（见各处的 `Logger('xxx')`），
/// 这些调用一行都不用改 —— 只要在 `logger.dart` 里挂一个 `onRecord` 监听，
/// 把每条日志同时丢进这里就行。
///
/// # 为什么要按进程分文件
///
/// 这个项目开了后台 isolate 干活（`setupChildIsolateHelper`），
/// 它自己也会调 `initLogger`。两个进程如果往同一个文件写，
/// 内容会互相穿插、还会因为文件锁打架。所以文件名里带上 [tag]。
///
/// # 轮转规则（用户 2026-12-03 定的）
///
/// 单个文件超过 2 MB 就换新的，只保留最近 5 个，合计不超过 10 MB。
/// 不设开关，一直开着。
library;

import 'dart:convert';
import 'dart:io';

/// 单文件上限：2 MB。
const int _maxFileBytes = 2 * 1024 * 1024;

/// 保留几个文件（含正在写的那个）。
const int _maxFiles = 5;

/// 单条日志最多写多少字节。
///
/// 超过就先截断，避免一条超长日志把文件顶爆。
const int _maxLineBytes = 8 * 1024;

class LogSink {
  LogSink._(this._path, this._tag, this._index, this._written, this._maxBytes) {
    _open();
  }

  final String _tag;

  /// 单文件上限。生产固定 2 MB，测试会传小得多的值。
  final int _maxBytes;

  /// 当前正在写的文件路径。
  String _path;

  /// 当前文件序号。
  int _index;

  /// 当前文件已写入的字节数。
  ///
  /// 启动时从磁盘上已有的文件读出来，而不是从 0 算 ——
  /// 否则重启后会把一个已经很大的文件继续撑大。
  int _written;

  /// 保持打开的句柄。
  ///
  /// ★ 必须长期持有，不能每次都 `writeAsBytesSync(mode: append)`。
  /// 那种写法每调用一次就 open + append + close：
  /// 单次几微秒看似无所谓，日志密集时（蓝牙每个数据块都记一笔）
  /// 会把 CPU 全耗在开文件上。实测：写 3 MB（约 1.5 万条）
  /// 烧了 78 秒 CPU 还没写完。
  ///
  /// 用 `RandomAccessFile` 而不是 `IOSink`：前者是同步写，
  /// 日志落盘时机确定，测试和排查都不用等异步队列。
  RandomAccessFile? _raf;

  bool _broken = false;

  /// 创建 sink。拿不到目录就返回 null（比如目录不可写），调用方要能接受。
  ///
  /// [overrideDir] 和 [maxBytesForTest] 只给测试用：把日志写到指定目录、
  /// 用小得多的轮转阈值，这样不必真写好几 MB 就能验证轮转逻辑。
  /// 生产代码永远不传这两个参数。
  static LogSink? tryCreate(
    String tag, {
    Directory? overrideDir,
    int? maxBytesForTest,
  }) {
    try {
      final dir = overrideDir ?? _resolveLogDir();
      if (dir == null) return null;
      if (!dir.existsSync()) {
        dir.createSync(recursive: true);
      }

      final max = maxBytesForTest ?? _maxFileBytes;

      // 找到这个 tag 已有的最大序号，接着往后编。
      var maxIndex = -1;
      for (final f in dir.listSync()) {
        if (f is! File) continue;
        final idx = _parseIndex(f.uri.pathSegments.last, tag);
        if (idx != null && idx > maxIndex) {
          maxIndex = idx;
        }
      }
      var index = maxIndex < 0 ? 0 : maxIndex;
      var path = '${dir.path}${Platform.pathSeparator}${_fileName(tag, index)}';

      // ★ 如果「最大序号」那个文件已经超限，换一个新序号，别往里继续追加。
      //
      // 为什么会超限：上次被强杀，写到一半就没了，轮转没来得及执行。
      // 实测踩到过 —— 手动往目录里丢一个 3 MB 的 -0 文件再启动，
      // 程序照样用 -0，那个文件就一直超着。
      var written = File(path).existsSync() ? File(path).lengthSync() : 0;
      while (written >= max) {
        index += 1;
        path = '${dir.path}${Platform.pathSeparator}${_fileName(tag, index)}';
        written = File(path).existsSync() ? File(path).lengthSync() : 0;
      }

      return LogSink._(path, tag, index, written, max);
    } catch (_) {
      // 日志写不了不能影响主流程。
      return null;
    }
  }

  /// 打开（或重开）写入句柄。
  void _open() {
    try {
      final f = File(_path);
      if (!f.parent.existsSync()) {
        f.parent.createSync(recursive: true);
      }
      _raf = f.openSync(mode: FileMode.append);
    } catch (_) {
      _raf = null;
      _broken = true;
    }
  }

  /// 日志目录：程序旁边的 `log\`。
  ///
  /// 用 `Platform.resolvedExecutable` 而不是 `Directory.current` ——
  /// 双击启动时当前目录可能是 系统目录。
  static Directory? _resolveLogDir() {
    try {
      final exeDir = File(Platform.resolvedExecutable).parent;
      return Directory('${exeDir.path}${Platform.pathSeparator}log');
    } catch (_) {
      return null;
    }
  }

  /// 文件名：`ferry-<tag>-<序号>.log`。
  ///
  /// ★ 故意**不带时间戳**。
  ///
  /// 一开始是 `ferry-main-20261203-155223-0.log` 这种带时间的格式，
  /// 结果每次启动都新开一个文件、序号又都是 0，目录里会同时存在
  /// 一堆「-0」文件，按序号清理时根本分不清哪个是最新的。
  /// 文件名里只有序号，语义就唯一了：序号越大越新。
  ///
  /// 想知道某个文件是什么时候的，看文件修改时间即可，
  /// 或者看文件里每条日志自带的时间戳。
  static String _fileName(String tag, int index) {
    return 'ferry-$tag-$index.log';
  }

  /// 从文件名里解析出序号。不是这个 tag 的文件返回 null。
  ///
  /// 格式固定是 `ferry-<tag>-<序号>.log`。
  static int? _parseIndex(String name, String tag) {
    if (!name.startsWith('ferry-$tag-')) return null;
    if (!name.endsWith('.log')) return null;
    final digits = name.substring('ferry-$tag-'.length, name.length - '.log'.length);
    final index = int.tryParse(digits);
    return index != null && index >= 0 && name == _fileName(tag, index) ? index : null;
  }

  /// 写一条（已带换行的）文本。
  void write(String line) {
    if (_broken) return;
    try {
      final bytes = _encode(line);
      if (_written > 0 && _written + bytes.length > _maxBytes) {
        _rotate();
      }
      final raf = _raf;
      if (raf == null) {
        _broken = true;
        return;
      }
      raf.writeFromSync(bytes);
      // ★ 每条都刷盘。
      //
      // 不刷的后果实测过：程序启动后日志文件是 0 字节，因为 RandomAccessFile
      // 在进程内还有一层缓冲，只有 close 时才真正落盘。可日志的用处恰恰是
      // 「程序崩了 / 被强杀之后还能看」—— 那时候 close 根本轮不到执行。
      //
      // 代价：每条一次系统调用。实测跑 6 项测试（含写 11 MB）只花 1.4 秒，
      // 日常几秒一条日志的量完全无感。
      raf.flushSync();
      _written += bytes.length;

      // 每写一条都检查一次文件数。
      //
      // 为什么不在 _rotate 里做：轮转发生后新文件刚建、是 0 字节，
      // 此时清理一次是白跑；而且「最后一次轮转后立刻停止写入」的
      // 场景（测试就是这样）根本没机会再触发清理，目录里会多留一个。
      //
      // 开销：一次 listSync。实测写 400 行（触发约 10 次轮转）
      // 总耗时 3 秒，可接受。真实使用一分钟才几条日志。
      _pruneIfNeeded();
    } catch (_) {
      // 写一次失败就停用，避免每行日志都去撞同一个错误拖慢程序。
      _broken = true;
    }
  }

  /// 当前文件占一份。按轮转序号保留其余文件，避免修改时间相同或回拨时多留一份。
  void _pruneIfNeeded() {
    final dir = File(_path).parent;
    try {
      final closed = <({int index, File file})>[];
      for (final f in dir.listSync()) {
        if (f is! File) continue;
        final index = _parseIndex(f.uri.pathSegments.last, _tag);
        if (index != null && index != _index) closed.add((index: index, file: f));
      }
      if (closed.length < _maxFiles) return;
      closed.sort((a, b) => b.index.compareTo(a.index));
      for (final old in closed.skip(_maxFiles - 1)) {
        try {
          old.file.deleteSync();
        } catch (_) {
          // 文件暂时被占用，下次写入时重试。
        }
      }
    } catch (_) {
      // 清理失败不影响继续写。
    }
  }

  void _rotate() {
    // 先把旧文件关掉，再开新的。
    try {
      _raf?.closeSync();
    } catch (_) {
      // 关不掉也要继续，新文件还是要开。
    }
    _raf = null;

    _index += 1;
    final dir = File(_path).parent;
    _path = '${dir.path}${Platform.pathSeparator}${_fileName(_tag, _index)}';
    _written = 0;
    _open();
  }

  List<int> _encode(String line) {
    if (line.length > _maxLineBytes) {
      line = '${line.substring(0, _maxLineBytes)} …（单条日志过长，已截断）\n';
    }
    return utf8.encode(line);
  }

  /// 落盘并关闭。程序退出前调用。
  void dispose() {
    if (_broken) return;
    try {
      _raf?.flushSync();
      _raf?.closeSync();
    } catch (_) {
      // 退出时关不掉也无所谓，操作系统会回收。
    }
    _raf = null;
    _broken = true;
  }

  /// 只给测试用：把缓冲区刷到磁盘，好让断言读得到。
  ///
  /// 生产代码不需要 —— `writeFromSync` 本身就把数据交给操作系统了。
  void flushForTest() {
    try {
      _raf?.flushSync();
    } catch (_) {
      // 忽略
    }
  }
}
