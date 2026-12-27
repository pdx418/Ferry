/// Web 平台用的空实现。
///
/// 浏览器里没有文件系统，日志只能进控制台（`logger.dart` 里的 print 已经做了）。
/// 这个桩存在的唯一目的，是让 `dart:io` 不出现在 web 编译产物里。
class LogSink {
  LogSink._();

  /// Web 上永远拿不到文件 sink。
  static LogSink? tryCreate(String tag) => null;

  void write(String line) {}

  void dispose() {}
}
