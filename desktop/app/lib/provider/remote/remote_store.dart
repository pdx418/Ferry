import 'dart:convert';
import 'dart:io';
import 'dart:isolate';

import 'package:crypto/crypto.dart' as crypto;
import 'package:ffi/ffi.dart';
import 'package:localsend_app/model/cross_file.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/util/markdown_helper.dart';
import 'package:localsend_isolates/model/file_type.dart';
import 'package:mime/mime.dart';
import 'package:path/path.dart' as path;
import 'package:uuid/uuid.dart';
import 'package:win32/win32.dart' as windows;

final _deviceName = RegExp(r'^(?:CON|PRN|NUL|AUX|COM[1-9¹²³]|LPT[1-9¹²³]|CONIN\$|CONOUT\$)\s*(?:\.|$)', caseSensitive: false);
final _invalidPart = RegExp(r'[\x00-\x1F<>:"|?*]|[ .]$');
final _id = RegExp(r'^[A-Za-z0-9_-]{1,100}$');

/// 文件夹只允许相对路径，禁止盘符、父级、NTFS 数据流和设备名。
String remoteName(String name) {
  final normalized = name.replaceAll('\\', '/');
  for (final part in normalized.split('/')) {
    if (part.isEmpty || part.length > 255 || _deviceName.hasMatch(part) || _invalidPart.hasMatch(part)) {
      throw const RemoteError('包含 Windows 无法安全保存的文件名，请重命名后再发。');
    }
  }
  return normalized;
}

String _safeId(String raw) {
  if (!_id.hasMatch(raw)) throw const RemoteError('远程任务标识无效。');
  return raw;
}

Future<bool> _same(File onDisk, RemoteFile file) async {
  if (await FileSystemEntity.type(onDisk.path, followLinks: false) != FileSystemEntityType.file || await onDisk.length() != file.size) return false;
  final digest = await crypto.sha256.bind(onDisk.openRead()).single;
  return digest.toString() == file.sha256;
}

/// 免传副本可能来自聊天缓存或其他目录。读取时仍须核对哈希，不能信任旧索引或仅比较大小。
Future<void> _copyVerified(RemoteFile file, File output) async {
  final src = File(file.path);
  if (await FileSystemEntity.type(src.path, followLinks: false) != FileSystemEntityType.file || await src.length() != file.size) {
    throw const RemoteError('接收副本已更改或被移走，请重新传输。');
  }
  await output.create(exclusive: true);
  try {
    await src.openRead().pipe(output.openWrite());
    if (!await _same(output, file)) throw const RemoteError('转存后内容校验失败，已保留原文件。');
  } catch (_) {
    if (await output.exists()) await output.delete();
    rethrow;
  }
}

Future<void> saveRemoteImage(RemoteFile file, File output) => Isolate.run(() => _copyVerified(file, output));

Future<void> ensureRemoteImage(RemoteFile file, File output) => Isolate.run(() async {
  if (!await output.exists()) {
    await _copyVerified(file, output);
  } else if (!await _same(output, file)) {
    throw const RemoteError('实时图片副本已修改，请移走副本后重试。');
  }
});

/// 文件名不取本地临时路径，跨端保留文件夹层级和原始名称。
class RemoteDraft {
  final String clientId;
  final List<CrossFile> files;
  final String text;
  final String kind;

  RemoteDraft({required this.files, this.text = '', this.kind = 'files', String? clientId}) : clientId = _safeId(clientId ?? const Uuid().v4());
}

class RemoteStore {
  final Directory root;

  RemoteStore(this.root);

  Directory get engine => Directory(path.join(root.path, 'engine'));
  Directory get sources => Directory(path.join(root.path, 'sources'));
  File get preferences => File(path.join(root.path, 'choices.json'));
  File _record(String id) => File(path.join(root.path, 'receipts', 'r-${_safeId(id)}.json'));
  File _changes(String id) => File(path.join(root.path, 'receipts', 'r-${_safeId(id)}.jsonl'));

  RemoteJson _read(File file) {
    if (!file.existsSync()) return {};
    return jsonDecode(file.readAsStringSync()) as RemoteJson;
  }

  void _write(File file, RemoteJson data) {
    file.parent.createSync(recursive: true);
    final temporary = File('${file.path}.tmp');
    temporary.writeAsStringSync(jsonEncode(data), flush: true);
    temporary.renameSync(file.path);
  }

  bool askDirectory = false;
  Set<String> automatic = {};
  String? remindRevocation;

  void loadSettings() {
    final data = _read(preferences);
    askDirectory = data.flag('ask');
    automatic = (data['automatic'] as List? ?? const []).whereType<String>().toSet();
    remindRevocation = data['remind'] as String?;
  }

  void setSettings({bool? ask, Set<String>? auto, String? remind, bool dismissed = false}) {
    final next = dismissed ? null : remind ?? remindRevocation;
    _write(preferences, {'ask': ask ?? askDirectory, 'automatic': (auto ?? automatic).toList(), 'remind': next});
    askDirectory = ask ?? askDirectory;
    automatic = auto ?? automatic;
    remindRevocation = next;
  }

  /// 在复制之前检查原始路径，阻止通过中转站或实时图片副本绕过内核的私有目录保护。
  Future<File> sourceFile(String source, int expectedSize) async {
    final file = File(source).absolute;
    if (await FileSystemEntity.type(file.path, followLinks: false) != FileSystemEntityType.file || await file.length() != expectedSize) {
      throw const RemoteError('原文件已变化或无法访问，请重新选择。');
    }
    final resolved = await file.resolveSymbolicLinks();
    final protected = await root.exists() ? await root.resolveSymbolicLinks() : root.absolute.path;
    if (path.equals(protected, resolved) || path.isWithin(protected, resolved)) {
      throw const RemoteError('不能发送远程服务的私有数据。');
    }
    return File(resolved);
  }

  /// 仅为内存项、实时图片和应用缓存建稳定副本，大文件直接交给内核按需流式读取。
  Future<RemoteJson> prepare(RemoteDraft draft) async {
    final captions = [if (draft.text.isNotEmpty) draft.text];
    final files = <RemoteJson>[];
    final owned = <File>[];
    try {
      for (final file in draft.files) {
        final name = remoteName(file.name);
        if (file.fileType == FileType.text && file.path == null && file.bytes != null && draft.kind == 'files') {
          captions.add(utf8.decode(file.bytes!));
          continue;
        }
        final image = const {'realtimeImage', 'clipboardImage'}.contains(draft.kind);
        if (image && (file.size <= 0 || file.size > maxRealtimeImageBytes)) throw const RemoteError('实时图片须在 20 MB 以内。');
        File? src = file.path == null ? null : await sourceFile(file.path!, file.size);
        if (src == null || image || {'text-share', 'station'}.contains(path.basename(src.parent.path))) {
          await sources.create(recursive: true);
          final dest = File(path.join(sources.path, 'f-${draft.clientId}-${files.length}.blob'));
          await dest.create(exclusive: true);
          owned.add(dest);
          if (src == null) {
            if (file.bytes == null) throw const RemoteError('所选内容已不可用。');
            await dest.writeAsBytes(file.bytes!, flush: true);
          } else {
            await src.copy(dest.path);
          }
          if (await dest.length() != file.size) throw const RemoteError('文件在读取时发生变化，请重新选择。');
          src = dest;
        }
        files.add({'name': name, 'path': src.path, 'mime': lookupMimeType(name) ?? 'application/octet-stream'});
      }
      final text = captions.join('\n\n');
      if (utf8.encode(text).length > 64 * 1024) throw const RemoteError('远程文字最多 64 KB，较长内容请存为 Markdown 文件发送。');
      if (files.isEmpty && text.trim().isEmpty) throw const RemoteError('没有可发送的内容。');
      return {
        'clientId': draft.clientId,
        'kind': draft.kind == 'files' && files.isEmpty
            ? draft.files.isNotEmpty && draft.files.every((file) => file.name == ferryClipboardFileName)
                  ? 'clipboardText'
                  : 'text'
            : draft.kind,
        'files': files,
        'text': text,
      };
    } catch (_) {
      for (final file in owned) {
        await _remove(file);
      }
      rethrow;
    }
  }

  /// 仅清理由 prepare 生成的文件，不能根据网络端提供的任意 path 删除文件。
  Future<void> release(String clientId) async {
    if (!_id.hasMatch(clientId) || !await sources.exists()) return;
    final name = RegExp(
      '^f-${RegExp.escape(clientId)}-'
      r'[0-9]+\.blob$',
    );
    await for (final item in sources.list(followLinks: false)) {
      if (item is File && name.hasMatch(path.basename(item.path))) await _remove(item);
    }
  }

  /// 应用若在副本写完、内核登记任务之前中止，恢复时仅删除未被快照引用的应用副本。
  Future<void> reconcileSources(RemoteState state) async {
    if (!await sources.exists()) return;
    final ids = {...state.tasks.map((t) => t.clientId), ...state.links.map((l) => l.clientId)};
    final fileName = RegExp(r'^f-([A-Za-z0-9_-]{1,100})-[0-9]+\.blob$');
    await for (final item in sources.list(followLinks: false)) {
      if (item is! File) continue;
      final id = fileName.firstMatch(path.basename(item.path))?.group(1);
      if (id != null && !ids.contains(id)) await _remove(item);
    }
  }

  Future<void> _remove(File file) async {
    try {
      await file.delete();
    } on FileSystemException {
      // 文件仍被内核占用，保留到下次清理。
    }
  }

  void forget(String id) {
    for (final file in [_record(id), _changes(id)]) {
      if (file.existsSync()) file.deleteSync();
    }
  }

  /// 保存接收决定和目标目录，重启后仍按原位置转存，不使用可能已改过的新默认目录。
  Future<List<RemoteJson>> plan(RemoteTask task, String destination) async {
    if (!path.isAbsolute(destination)) throw const RemoteError('请先选择有效的接收目录。');
    final root = Directory(destination);
    if (!await root.exists()) await root.create(recursive: true);
    final directory = await root.resolveSymbolicLinks();
    final existing = <RemoteJson>[];
    await this.root.create(recursive: true);
    final privateRoot = await this.root.resolveSymbolicLinks();
    if (path.equals(directory, privateRoot) || path.isWithin(privateRoot, directory)) throw const RemoteError('请勿将文件保存到远程服务的内部数据目录。');
    for (final (i, file) in task.files.indexed) {
      final candidate = await _destination(directory, file.name, create: false);
      if (candidate == null) continue;
      if (await FileSystemEntity.type(candidate, followLinks: false) == FileSystemEntityType.file && await File(candidate).length() == file.size) {
        existing.add({'index': i, 'path': candidate});
      }
    }
    _write(_record(task.id), {'directory': directory});
    return existing;
  }

  Future<String?> _destination(String root, String name, {required bool create}) async {
    final parts = remoteName(name).split('/');
    var current = root;
    for (final part in parts.take(parts.length - 1)) {
      current = path.join(current, part);
      final dir = Directory(current);
      if (!await dir.exists()) {
        if (!create) return null;
        await dir.create();
      }
      if (await FileSystemEntity.type(current, followLinks: false) != FileSystemEntityType.directory ||
          !path.equals(await dir.resolveSymbolicLinks(), current)) {
        throw const RemoteError('接收目录中包含链接，已停止写入。');
      }
    }
    final result = path.join(current, parts.last);
    if (!path.isWithin(root, result) || path.isWithin(this.root.absolute.path, result)) throw const RemoteError('接收文件路径无效。');
    return result;
  }

  bool published(String id) => _read(_record(id)).flag('published');

  void markPublished(String id, List<String> paths) {
    final file = _record(id);
    _write(file, {..._read(file), 'published': true, 'paths': paths});
  }

  List<String> publishedPaths(String id) => (_read(_record(id))['paths'] as List).cast<String>();

  /// 每个文件在同目录完成校验后再原子落位。记录写在落位之前，重启重试不会重复另存。
  Future<List<String>> saveFiles(RemoteTask task) async {
    final record = _record(task.id);
    final data = _read(record);
    final root = data.string('directory');
    if (root.isEmpty || !path.isAbsolute(root) || !path.equals(await Directory(root).resolveSymbolicLinks(), root)) {
      throw const RemoteError('接收目录不可用，请重新选择保存位置。');
    }
    final previous = (data['planned'] as RemoteJson?) ?? <String, dynamic>{};
    final changes = _changes(task.id);
    if (changes.existsSync()) {
      for (final line in changes.readAsLinesSync(encoding: const Utf8Codec(allowMalformed: true))) {
        if (line.isEmpty) continue;
        try {
          final change = jsonDecode(line);
          if (change is List && change.length == 3 && change.first == data['batch'] && change.last is String) {
            previous['${change[1]}'] = change.last;
          }
        } on FormatException {
          // 打断在追加中途的记录尚未执行移动，忽略这一行即可。
        }
      }
    }
    final batch = const Uuid().v4();
    void recordChange(int i, String target) {
      changes.writeAsStringSync('\n${jsonEncode([batch, i, target])}\n', mode: FileMode.append, flush: true);
    }

    final planned = <String, String>{};
    final destinations = <String>[];
    final reserved = <String>{};
    final reuse = <int, DateTime>{};
    for (final file in task.files) {
      final dest = (await _destination(root, file.name, create: true))!;
      destinations.add(dest);
      if (!reserved.add(path.canonicalize(dest))) throw const RemoteError('所选文件夹中存在重名文件。');
    }

    Future<String> available(String dest, {int start = 0}) async {
      for (var n = start; ; n++) {
        final target = n == 0 ? dest : '${path.withoutExtension(dest)} ($n)${path.extension(dest)}';
        if (n > 0 && reserved.contains(path.canonicalize(target))) continue;
        if (await FileSystemEntity.type(target, followLinks: false) != FileSystemEntityType.notFound) continue;
        reserved.add(path.canonicalize(target));
        return target;
      }
    }

    // 先在本次接收目录核对原名或中断前已落位的副本。只在目标匹配时原地复用。
    for (final (i, file) in task.files.indexed) {
      final dest = destinations[i];
      final last = previous['$i'] as String?;
      for (final candidate in {dest, ?last}) {
        if (!path.equals(path.dirname(candidate), path.dirname(dest))) continue;
        if (!path.equals(candidate, dest) && reserved.contains(path.canonicalize(candidate))) continue;
        if (await _same(File(candidate), file)) {
          reuse[i] = await File(candidate).lastModified();
          planned['$i'] = candidate;
          reserved.add(path.canonicalize(candidate));
          break;
        }
      }
      planned['$i'] ??= await available(dest);
    }
    // 批量写一次落盘计划。正常传输不会随文件数反复重写整份清单。
    _write(record, {...data, 'batch': batch, 'planned': planned});
    final paths = <String>[];
    for (final (i, file) in task.files.indexed) {
      final dest = (await _destination(root, file.name, create: true))!;
      var target = planned['$i']!;
      if (reuse.containsKey(i)) {
        final stat = await FileStat.stat(target);
        if (stat.type == FileSystemEntityType.file &&
            stat.size == file.size &&
            stat.modified == reuse[i] &&
            await FileSystemEntity.type(target, followLinks: false) == FileSystemEntityType.file) {
          paths.add(target);
          continue;
        }
        target = planned['$i'] = await available(dest);
        recordChange(i, target);
      }
      final temporary = File(path.join(path.dirname(dest), '.ferry-${const Uuid().v4()}.part'));
      await _copyVerified(file, temporary);
      try {
        while (!_moveIfFree(temporary.path, target)) {
          // 另一批传输在校验期间先完成，保留它的文件并改用新名称。
          target = planned['$i'] = await available(dest, start: 1);
          recordChange(i, target);
        }
        paths.add(target);
      } finally {
        if (await temporary.exists()) await _remove(temporary);
      }
    }
    return paths;
  }

  bool _moveIfFree(String temporary, String target) => using((arena) {
    final src = temporary.toNativeUtf16(allocator: arena);
    final dst = target.toNativeUtf16(allocator: arena);
    if (windows.MoveFileEx(src, dst, windows.MOVEFILE_WRITE_THROUGH) != 0) return true;
    final code = windows.GetLastError();
    if (code == windows.ERROR_ALREADY_EXISTS || code == windows.ERROR_FILE_EXISTS) return false;
    throw const FileSystemException('无法将文件写入接收目录。');
  });
}
