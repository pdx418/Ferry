/// 双端共用的 Markdown 命名与「实时」文字/图片通道辅助规则。
const String ferryClipboardFileName = '__ferry_clipboard__.txt';

/// 「实时」图片消息保留文件名前缀（Wi-Fi 与蓝牙共用）。
const String ferryRealtimeImagePrefix = '__ferry_clip_img__';

/// 蓝牙剪贴板文本直接内存接收上限（1 MB）。
const int maxBtClipboardBytes = 1024 * 1024;

/// 实时图片单张安全上限（20 MB，流式写盘，不提示压缩）。
const int maxRealtimeImageBytes = 20 * 1024 * 1024;

/// 蓝牙发送图片超过 2 MB 时给出温和慢速提示（无压缩按钮）。
const int btImageSlowHintBytes = 2 * 1024 * 1024;

bool isRealtimeImageFileName(String name) => name.startsWith(ferryRealtimeImagePrefix);

String realtimeImageFileName(String ext) {
  final clean = ext.trim().toLowerCase().replaceAll(RegExp(r'^\.+'), '').replaceAll(RegExp(r'[^a-z0-9]'), '');
  final safeExt = switch (clean) {
    'png' || 'jpg' || 'jpeg' || 'webp' || 'gif' || 'bmp' => clean,
    _ => 'png',
  };
  return '$ferryRealtimeImagePrefix.$safeExt';
}

String imageExtFromNameOrMime({String? fileName, String? mimeType}) {
  final mime = mimeType?.toLowerCase() ?? '';
  if (mime.contains('jpeg') || mime.contains('jpg')) return 'jpg';
  if (mime.contains('webp')) return 'webp';
  if (mime.contains('gif')) return 'gif';
  if (mime.contains('bmp')) return 'bmp';
  if (mime.contains('png')) return 'png';
  final dot = fileName?.lastIndexOf('.') ?? -1;
  if (fileName != null && dot >= 0 && dot + 1 < fileName.length) {
    final ext = fileName.substring(dot + 1).toLowerCase();
    if (ext == 'jpg' || ext == 'jpeg' || ext == 'webp' || ext == 'gif' || ext == 'bmp' || ext == 'png') {
      return ext == 'jpeg' ? 'jpg' : ext;
    }
  }
  return 'png';
}

String imageMimeFromExt(String ext) {
  final clean = ext.trim().toLowerCase().replaceAll(RegExp(r'^\.+'), '');
  return switch (clean) {
    'jpg' || 'jpeg' => 'image/jpeg',
    'webp' => 'image/webp',
    'gif' => 'image/gif',
    'bmp' => 'image/bmp',
    _ => 'image/png',
  };
}

final _forbiddenChars = RegExp(r'[\\/:*?"<>|\x00-\x1F]');
final _headingPrefix = RegExp(r'^#+\s*');
const _windowsReserved = {
  'CON', 'PRN', 'AUX', 'NUL',
  'COM1', 'COM2', 'COM3', 'COM4', 'COM5', 'COM6', 'COM7', 'COM8', 'COM9',
  'LPT1', 'LPT2', 'LPT3', 'LPT4', 'LPT5', 'LPT6', 'LPT7', 'LPT8', 'LPT9',
};

/// 根据正文第一行生成 `.md` 文件名；首行过短或不可用时退回 `笔记-MMDD-HHmmss.md`。
String suggestMarkdownFileName(String text, {DateTime? now}) {
  final firstLine = text
      .split(RegExp(r'\r?\n'))
      .map((l) => l.trim())
      .firstWhere((l) => l.isNotEmpty, orElse: () => '');

  var clean = firstLine
      .replaceFirst(_headingPrefix, '')
      .replaceAll(_forbiddenChars, '')
      .trim()
      .replaceAll(RegExp(r'\.+$'), '')
      .trim();

  final runes = clean.runes.toList();
  if (runes.length > 18) {
    clean = String.fromCharCodes(runes.take(18)).trim().replaceAll(RegExp(r'\.+$'), '').trim();
  }

  final valid = clean.runes.length >= 2 && !_windowsReserved.contains(clean.toUpperCase());
  if (valid) return '$clean.md';

  final dt = now ?? DateTime.now();
  String p(int n) => n.toString().padLeft(2, '0');
  return '笔记-${p(dt.month)}${p(dt.day)}-${p(dt.hour)}${p(dt.minute)}${p(dt.second)}.md';
}

/// 判断文本是否是一个独立的 http/https 链接。
bool isHttpUrl(String text) {
  final t = text.trim();
  if (t.isEmpty || t.contains(RegExp(r'\s'))) return false;
  final lower = t.toLowerCase();
  return lower.startsWith('http://') || lower.startsWith('https://');
}
