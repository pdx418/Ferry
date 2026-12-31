import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:ui' as ui;

import 'package:ffi/ffi.dart';
import 'package:flutter/services.dart';
import 'package:localsend_app/model/persistence/realtime_message.dart';
import 'package:localsend_app/provider/persistence_provider.dart';
import 'package:localsend_app/util/markdown_helper.dart';
import 'package:localsend_app/util/remote_privacy.dart';
import 'package:pasteboard/pasteboard.dart';
import 'package:path/path.dart' as p_path;
import 'package:refena_flutter/refena_flutter.dart';
import 'package:uuid/uuid.dart';
import 'package:win32/win32.dart' as windows;

const int maxRealtimeEntries = 100;
const _uuid = Uuid();

class RealtimeHubState {
  final List<RealtimeMessage> messages;
  final int unreadCount;
  final RealtimeMessage? toastIncoming;
  final bool autoCopy;
  final bool viewingTab;
  final bool useDefaultSaveDir;
  final String? defaultSaveDir;
  final bool enterToSend;

  /// 本次运行期间用户手动切换的发送目标 key（仅存内存，退出软件重启后归零，
  /// 重新按「优先局域网、无则蓝牙」自动检测）。
  final String? manualTargetKey;

  const RealtimeHubState({
    this.messages = const [],
    this.unreadCount = 0,
    this.toastIncoming,
    this.autoCopy = false,
    this.viewingTab = false,
    this.useDefaultSaveDir = false,
    this.defaultSaveDir,
    this.enterToSend = false,
    this.manualTargetKey,
  });

  RealtimeHubState copyWith({
    List<RealtimeMessage>? messages,
    int? unreadCount,
    RealtimeMessage? toastIncoming,
    bool clearToast = false,
    bool? autoCopy,
    bool? viewingTab,
    bool? useDefaultSaveDir,
    String? defaultSaveDir,
    bool clearDefaultSaveDir = false,
    bool? enterToSend,
    String? manualTargetKey,
    bool clearManualTargetKey = false,
  }) {
    return RealtimeHubState(
      messages: messages ?? this.messages,
      unreadCount: unreadCount ?? this.unreadCount,
      toastIncoming: clearToast ? null : (toastIncoming ?? this.toastIncoming),
      autoCopy: autoCopy ?? this.autoCopy,
      viewingTab: viewingTab ?? this.viewingTab,
      useDefaultSaveDir: useDefaultSaveDir ?? this.useDefaultSaveDir,
      defaultSaveDir: clearDefaultSaveDir ? null : (defaultSaveDir ?? this.defaultSaveDir),
      enterToSend: enterToSend ?? this.enterToSend,
      manualTargetKey: clearManualTargetKey ? null : (manualTargetKey ?? this.manualTargetKey),
    );
  }
}

/// 决定「实时」本地存储根目录（便携模式放在 exe 旁，否则放 `%APPDATA%\LocalSend\FerryRealtime`）。
Directory resolveRealtimeBaseDir({required bool portable}) {
  if (portable) {
    final exeDir = p_path.dirname(Platform.resolvedExecutable);
    return Directory(p_path.join(exeDir, 'realtime_data'));
  }
  final appData = Platform.environment['APPDATA'];
  if (appData != null && appData.isNotEmpty) {
    return Directory(p_path.join(appData, 'LocalSend', 'FerryRealtime'));
  }
  return Directory(p_path.join(Directory.systemTemp.path, 'FerryRealtime'));
}

Future<Directory> ensureRealtimeImagesDir({required bool portable}) async {
  final dir = Directory(p_path.join(resolveRealtimeBaseDir(portable: portable).path, 'images'));
  if (!await dir.exists()) {
    await dir.create(recursive: true);
  }
  return dir;
}

/// 纯函数：追加一条记录并按上限 100 条淘汰最旧条目，返回保留列表与被淘汰列表。
({List<RealtimeMessage> kept, List<RealtimeMessage> evicted}) appendRealtimeEntry(
  List<RealtimeMessage> current,
  RealtimeMessage entry, {
  int maxEntries = maxRealtimeEntries,
}) {
  return _capHistory([...current, entry], maxEntries);
}

({List<RealtimeMessage> kept, List<RealtimeMessage> evicted}) _capHistory(List<RealtimeMessage> list, int limit) {
  var extra = list.where((m) => !m.starred).length - limit;
  if (extra <= 0) return (kept: list, evicted: const []);
  final kept = <RealtimeMessage>[];
  final evicted = <RealtimeMessage>[];
  for (final m in list) {
    if (!m.starred && extra > 0) {
      evicted.add(m);
      extra--;
    } else {
      kept.add(m);
    }
  }
  return (kept: kept, evicted: evicted);
}

final realtimeHubProvider = NotifierProvider<RealtimeHubController, RealtimeHubState>((ref) {
  return RealtimeHubController(ref.read(persistenceProvider));
}, debugLabel: 'realtimeHubProvider');

class RealtimeHubController extends Notifier<RealtimeHubState> {
  final PersistenceService? _persistence;
  final Directory? _overrideBaseDir;
  bool _historyLoaded = false;
  bool _needsSaveAfterLoad = false;
  final Set<String> _unreadIds = {};
  bool Function(RealtimeMessage) _visible = (_) => true;
  final Set<String> _deletedWhileLoading = {};
  Future<void> _saveChain = Future.value();
  Future<void>? _loadFuture;

  RealtimeHubController([this._persistence, this._overrideBaseDir]);

  /// 仅供测试或需要等待首次异步历史加载完成时使用。
  Future<void> get loadFuture => _loadFuture ?? Future.value();

  Directory get _baseDir =>
      _overrideBaseDir ?? resolveRealtimeBaseDir(portable: _persistence?.isPortableMode() ?? false);

  File get _historyFile => File(p_path.join(_baseDir.path, 'history.json'));

  Directory get imagesDir => Directory(p_path.join(_baseDir.path, 'images'));

  @override
  RealtimeHubState init() {
    final autoCopy = _persistence?.isRealtimeAutoCopy() ?? false;
    final useDefaultSaveDir = _persistence?.isRealtimeUseDefaultDir() ?? false;
    final defaultSaveDir = _persistence?.getRealtimeDefaultDir();
    final enterToSend = _persistence?.isRealtimeEnterToSend() ?? false;
    // 不在 UI 首帧同步读盘和逐个 existsSync，改为异步读取并在完成后安全合并。
    _loadFuture ??= _loadAsync();
    return RealtimeHubState(
      messages: const [],
      autoCopy: autoCopy,
      useDefaultSaveDir: useDefaultSaveDir,
      defaultSaveDir: defaultSaveDir,
      enterToSend: enterToSend,
    );
  }

  Future<Directory> ensureImagesDir() async {
    final d = imagesDir;
    if (!await d.exists()) {
      await d.create(recursive: true);
    }
    return d;
  }

  Future<File> createStoredImageFile(String ext) async {
    final d = await ensureImagesDir();
    final safeExt = imageExtFromNameOrMime(fileName: 'x.$ext');
    return File(p_path.join(d.path, '${_uuid.v4()}.$safeExt'));
  }

  void setMessageFilter(bool Function(RealtimeMessage) visible) {
    _visible = visible;
    if (state.viewingTab) setViewingTab(true);
  }

  void setViewingTab(bool viewing) {
    if (viewing && _unreadIds.isNotEmpty) {
      for (final message in state.messages) {
        if (_unreadIds.contains(message.id) && _visible(message)) _unreadIds.remove(message.id);
      }
    }
    if (state.viewingTab == viewing && state.unreadCount == _unreadIds.length) return;
    state = state.copyWith(
      viewingTab: viewing,
      unreadCount: _unreadIds.length,
      clearToast: !_unreadIds.contains(state.toastIncoming?.id),
    );
  }

  void dismissToast([String? id]) {
    if (state.toastIncoming == null) return;
    if (id == null || state.toastIncoming!.id == id) {
      state = state.copyWith(clearToast: true);
    }
  }

  Future<void> setAutoCopy(bool value) async {
    await _persistence?.setRealtimeAutoCopy(value);
    state = state.copyWith(autoCopy: value);
  }

  Future<void> setUseDefaultSaveDir(bool value) async {
    await _persistence?.setRealtimeUseDefaultDir(value);
    state = state.copyWith(useDefaultSaveDir: value);
  }

  Future<void> setDefaultSaveDir(String? dir) async {
    await _persistence?.setRealtimeDefaultDir(dir);
    final clean = dir?.trim();
    state = (clean == null || clean.isEmpty)
        ? state.copyWith(clearDefaultSaveDir: true)
        : state.copyWith(defaultSaveDir: clean);
  }

  Future<void> setEnterToSend(bool value) async {
    await _persistence?.setRealtimeEnterToSend(value);
    state = state.copyWith(enterToSend: value);
  }

  /// 记录本次软件运行期间用户手动切换的目标通道（不落盘）。
  void setManualTargetKey(String? key) {
    if (key == null || key.isEmpty) {
      state = state.copyWith(clearManualTargetKey: true);
    } else {
      state = state.copyWith(manualTargetKey: key);
    }
  }

  Future<String?> _probeDims(File file) async {
    try {
      final bytes = await file.readAsBytes();
      final buffer = await ui.ImmutableBuffer.fromUint8List(bytes);
      final descriptor = await ui.ImageDescriptor.encoded(buffer);
      final dims = '${descriptor.width} × ${descriptor.height}';
      descriptor.dispose();
      buffer.dispose();
      return dims;
    } catch (_) {
      return null;
    }
  }

  Future<RealtimeMessage?> addIncomingText({
    required String senderAlias,
    required String channel,
    required String text,
    String? messageId,
  }) async {
    if (text.trim().isEmpty) return null;
    final receivedAt = ClipboardPrivacy.generation;
    final msg = RealtimeMessage(
      id: messageId ?? _uuid.v4(),
      direction: RealtimeDirection.incoming,
      peerAlias: senderAlias.trim().isNotEmpty ? senderAlias.trim() : '未知设备',
      channel: channel,
      type: RealtimeType.text,
      text: text,
      timestamp: DateTime.now().toUtc(),
    );
    await _append(msg, incoming: true, durable: messageId != null);
    if (state.autoCopy) {
      await copyMessage(msg, automaticAt: receivedAt);
    }
    return msg;
  }

  Future<RealtimeMessage?> addIncomingImage({
    required String senderAlias,
    required String channel,
    required File imageFile,
    String? imageName,
    String caption = '',
    String? messageId,
  }) async {
    final receivedAt = ClipboardPrivacy.generation;
    if (!await imageFile.exists()) return null;
    final size = await imageFile.length();
    if (size <= 0) return null;

    // 确保副本落入受管的 realtime_data/images 目录
    final managedDir = await ensureImagesDir();
    File stored = imageFile;
    if (p_path.dirname(imageFile.path).toLowerCase() != managedDir.path.toLowerCase()) {
      final ext = imageExtFromNameOrMime(fileName: imageFile.path);
      final target = File(p_path.join(managedDir.path, '${_uuid.v4()}.$ext'));
      stored = await imageFile.copy(target.path);
    }

    final ext = imageExtFromNameOrMime(fileName: stored.path);
    final display = (imageName != null && imageName.trim().isNotEmpty && !isRealtimeImageFileName(imageName))
        ? imageName.trim()
        : '图片-${p_path.basenameWithoutExtension(stored.path).substring(0, 8)}.$ext';
    final dims = await _probeDims(stored);

    final msg = RealtimeMessage(
      id: messageId ?? _uuid.v4(),
      direction: RealtimeDirection.incoming,
      peerAlias: senderAlias.trim().isNotEmpty ? senderAlias.trim() : '未知设备',
      channel: channel,
      type: RealtimeType.image,
      text: caption.trim(),
      imagePath: stored.path,
      imageName: display,
      imageSize: size,
      imageDims: dims,
      timestamp: DateTime.now().toUtc(),
    );
    await _append(msg, incoming: true, durable: messageId != null);
    if (state.autoCopy) {
      await copyMessage(msg, automaticAt: receivedAt);
    }
    return msg;
  }

  Future<RealtimeMessage?> addOutgoingText({
    required String peerAlias,
    required String channel,
    required String text,
    bool failed = false,
    String? errorMessage,
    String? targetKey,
    String? messageId,
  }) async {
    if (text.trim().isEmpty) return null;
    final msg = RealtimeMessage(
      id: messageId ?? _uuid.v4(),
      direction: RealtimeDirection.outgoing,
      peerAlias: peerAlias.trim().isNotEmpty ? peerAlias.trim() : '对方设备',
      channel: channel,
      type: RealtimeType.text,
      text: text,
      timestamp: DateTime.now().toUtc(),
      failed: failed,
      errorMessage: errorMessage,
      targetKey: targetKey,
    );
    await _append(msg, incoming: false, durable: messageId != null);
    return msg;
  }

  Future<RealtimeMessage?> addOutgoingImage({
    required String peerAlias,
    required String channel,
    required File storedFile,
    required String imageName,
    String caption = '',
    bool failed = false,
    String? errorMessage,
    String? targetKey,
    String? messageId,
  }) async {
    if (!await storedFile.exists()) return null;
    final size = await storedFile.length();
    if (size <= 0) return null;
    final dims = await _probeDims(storedFile);

    final msg = RealtimeMessage(
      id: messageId ?? _uuid.v4(),
      direction: RealtimeDirection.outgoing,
      peerAlias: peerAlias.trim().isNotEmpty ? peerAlias.trim() : '对方设备',
      channel: channel,
      type: RealtimeType.image,
      text: caption.trim(),
      imagePath: storedFile.path,
      imageName: imageName,
      imageSize: size,
      imageDims: dims,
      timestamp: DateTime.now().toUtc(),
      failed: failed,
      errorMessage: errorMessage,
      targetKey: targetKey,
    );
    await _append(msg, incoming: false, durable: messageId != null);
    return msg;
  }

  Future<void> updateMessageStatus(
    String id, {
    required bool failed, String? errorMessage, String? peerAlias, String? channel, String? targetKey,
    bool durable = false,
  }) async {
    final next = state.messages.map((m) {
      if (m.id != id) return m;
      return m.copyWith(
        failed: failed, errorMessage: errorMessage, clearError: !failed,
        peerAlias: peerAlias, channel: channel, targetKey: targetKey,
      );
    }).toList();
    state = state.copyWith(messages: next);
    await _save(next, durable: durable);
  }

  /// 远程重试可能已存在于内存，仍需确认实际写盘成功才允许清理传输副本。
  Future<void> persistMessage(String id) async {
    await loadFuture;
    final message = state.messages.where((item) => item.id == id).firstOrNull;
    if (message == null) throw const FileSystemException('消息已移除。');
    if (message.type == RealtimeType.image) {
      final path = message.imagePath;
      if (path == null || await File(path).length() != message.imageSize) {
        throw const FileSystemException('实时图片副本已移除或修改。');
      }
      if (!state.messages.any((item) => item.id == id)) throw const FileSystemException('消息已移除。');
    }
    await _save(state.messages, durable: true);
  }

  Future<void> deleteMessage(String id) async {
    if (!_historyLoaded) {
      _deletedWhileLoading.add(id);
    }
    final target = state.messages.where((m) => m.id == id).firstOrNull;
    final next = state.messages.where((m) => m.id != id).toList();
    _unreadIds.remove(id);
    state = state.copyWith(
      messages: next,
      unreadCount: _unreadIds.length,
      clearToast: state.toastIncoming?.id == id,
    );
    if (!await _save(next)) return;
    if (target?.imagePath != null) {
      await _safeDelete(target!.imagePath!);
    }
  }

  Future<void> toggleStar(String id) async {
    final entries = state.messages.map((m) => m.id == id ? m.copyWith(starred: !m.starred) : m).toList();
    final cap = _capHistory(entries, maxRealtimeEntries);
    _updateHistory(cap.kept);
    if (!await _save(cap.kept)) return;
    for (final item in cap.evicted) {
      if (item.imagePath != null) await _safeDelete(item.imagePath!);
    }
  }

  Future<void> clearAll() async {
    await loadFuture;
    final old = state.messages;
    final kept = old.where((m) => m.starred).toList();
    _updateHistory(kept);
    if (!await _save(kept)) return;
    for (final item in old) {
      if (!item.starred && item.imagePath != null) await _safeDelete(item.imagePath!);
    }
  }

  Future<bool> copyMessage(RealtimeMessage msg, {int? automaticAt}) async {
    bool allowed() => automaticAt == null || state.autoCopy && ClipboardPrivacy.canSync(automaticAt, msg.text);
    if (!allowed()) return false;
    try {
      if (msg.type == RealtimeType.image) {
        final path = msg.imagePath;
        if (path == null) return false;
        final file = File(path);
        if (!await file.exists()) return false;
        final bytes = await file.readAsBytes();
        if (!allowed()) return false;
        await Pasteboard.writeImage(bytes);
        return true;
      } else {
        await Clipboard.setData(ClipboardData(text: msg.text));
        return true;
      }
    } catch (_) {
      return false;
    }
  }

  void _updateHistory(List<RealtimeMessage> kept, {RealtimeMessage? toast}) {
    if (_unreadIds.isNotEmpty) {
      _unreadIds.retainAll(kept.map((m) => m.id));
    }
    final latest = toast ?? state.toastIncoming;
    state = state.copyWith(
      messages: kept,
      unreadCount: _unreadIds.length,
      toastIncoming: latest,
      clearToast: !_unreadIds.contains(latest?.id),
    );
  }

  Future<void> _append(RealtimeMessage msg, {required bool incoming, required bool durable}) async {
    if (durable) await loadFuture;
    final res = appendRealtimeEntry(state.messages, msg);
    final unread = incoming && !(state.viewingTab && _visible(msg));
    if (unread) _unreadIds.add(msg.id);
    _updateHistory(res.kept, toast: unread && !hasPrivateFerryText(msg.text) && !ClipboardPrivacy.paused ? msg : null);
    if (!await _save(res.kept, durable: durable)) return;
    for (final e in res.evicted) {
      if (e.imagePath != null) {
        await _safeDelete(e.imagePath!);
      }
    }
  }

  Future<void> _loadAsync() async {
    final loaded = <RealtimeMessage>[];
    try {
      final f = _historyFile;
      if (await f.exists()) {
        final raw = await f.readAsString();
        if (raw.trim().isNotEmpty) {
          final decoded = jsonDecode(raw);
          if (decoded is List) {
            for (final item in decoded) {
              if (item is Map<String, dynamic>) {
                final m = RealtimeMessage.fromJson(item);
                if (m.id.isEmpty) continue;
                if (m.type == RealtimeType.image) {
                  if (m.imagePath == null || !await File(m.imagePath!).exists()) continue;
                } else {
                  if (m.text.trim().isEmpty) continue;
                }
                loaded.add(m);
              }
            }
          }
        }
      }
    } catch (_) {}

    final current = state.messages;
    final currentById = {for (final m in current) m.id: m};
    final merged = <RealtimeMessage>[];
    for (final m in loaded) {
      if (_deletedWhileLoading.contains(m.id)) continue;
      final newer = currentById.remove(m.id);
      merged.add(newer ?? m);
    }
    // 合并异步读取期间新到达或刚发出的消息，不覆盖、不重复。
    merged.addAll(currentById.values);
    merged.sort((a, b) => a.timestamp.compareTo(b.timestamp));
    final cap = _capHistory(merged, maxRealtimeEntries);
    final capped = cap.kept;
    _historyLoaded = true;
    _deletedWhileLoading.clear();
    if (capped.isNotEmpty || current.isNotEmpty) {
      _updateHistory(capped);
    }
    if (_needsSaveAfterLoad || cap.evicted.isNotEmpty) {
      _needsSaveAfterLoad = false;
      if (!await _save(capped)) return;
      for (final old in cap.evicted) {
        if (old.imagePath != null) await _safeDelete(old.imagePath!);
      }
    }
  }

  Future<bool> _save(List<RealtimeMessage> list, {bool durable = false}) async {
    // 首次异步历史尚未合并完前先不落盘，避免用半份列表覆盖磁盘上的旧历史。
    if (!_historyLoaded) {
      _needsSaveAfterLoad = true;
      if (durable) throw const FileSystemException('历史记录仍在加载。');
      return false;
    }
    final snapshot = List<RealtimeMessage>.unmodifiable(list);
    final run = _saveChain.then((_) => _writeSnapshotToDisk(snapshot));
    _saveChain = run.catchError((_) {});
    try {
      await run;
      return true;
    } on Object {
      if (durable) rethrow;
      return false;
    }
  }

  Future<void> _writeSnapshotToDisk(List<RealtimeMessage> list) async {
    await _baseDir.create(recursive: true);
    final tmp = File('${_historyFile.path}.${_uuid.v4()}.tmp');
    await tmp.create(exclusive: true);
    try {
      final records = <Map<String, dynamic>>[];
      for (final message in list) {
        final private = hasPrivateFerryText(message.text);
        // 可在当前会话主动复制，敏感正文和配文不进入明文历史文件。
        if (private && message.type == RealtimeType.text) continue;
        records.add({...message.toJson(), if (private) 'text': ''});
      }
      await tmp.writeAsString(jsonEncode(records), flush: true);
      if (Platform.isWindows) {
        // 同目录原子替换。遇到共享锁、磁盘不足等情况，原历史必须保持可用。
        using((arena) {
          final src = tmp.path.toNativeUtf16(allocator: arena);
          final dst = _historyFile.path.toNativeUtf16(allocator: arena);
          if (windows.MoveFileEx(src, dst, windows.MOVEFILE_REPLACE_EXISTING | windows.MOVEFILE_WRITE_THROUGH) == 0) {
            throw const FileSystemException('无法更新实时历史记录。');
          }
        });
      } else {
        await tmp.rename(_historyFile.path);
      }
    } catch (_) {
      await _safeDelete(tmp.path);
      rethrow;
    }
  }

  Future<void> _safeDelete(String path) async {
    try {
      final f = File(path);
      if (await f.exists()) {
        await f.delete();
      }
    } catch (_) {}
  }
}
