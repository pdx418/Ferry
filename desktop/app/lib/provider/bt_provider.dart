import 'dart:async';
import 'dart:convert' show utf8;
import 'dart:io' show Directory, File, Platform;
import 'dart:typed_data' show Uint8List;

import 'package:localsend_app/model/cross_file.dart';
import 'package:localsend_app/model/persistence/bt_history_device.dart';
import 'package:localsend_app/provider/persistence_provider.dart';
import 'package:localsend_app/provider/receive_history_provider.dart';
import 'package:localsend_app/util/markdown_helper.dart';
import 'package:localsend_isolates/model/file_type.dart';
import 'package:localsend_isolates/rust/api/bt.dart' as rust_bt;
import 'package:localsend_isolates/util/file_path_helper.dart';
import 'package:path/path.dart' as path;
import 'package:refena_flutter/refena_flutter.dart';
import 'package:uuid/uuid.dart';

/// 蓝牙链路状态。
///
/// # 为什么状态要放在全局
///
/// 一开始蓝牙状态是 `BluetoothTab` 的 `State` 私有字段，结果出现一个真实的 bug：
///
/// > 第一次连接成功；切到别的 Tab 再切回来，界面变回「未连接」；
/// > 再点连接就报 `WSA 10048：本地蓝牙端点已被绑定`。
///
/// 原因：`HomePage` 用 `PageView`，切 Tab 时**非当前页会被销毁重建**
/// （`State` 被 dispose，`_link` 字段跟着没了）。但 Rust 侧的 `RsBtLink`
/// 还在 —— 底层 SPP 连接根本没断，本地端点仍被占着。
///
/// 修法：链路状态放全局 `NotifierProvider`，Tab 组件只渲染不持有。
/// 当前已连接的蓝牙设备信息与历史自动重连状态。
class BtState {
  /// 当前链路。null = 未连接。
  final rust_bt.RsBtLink? link;

  /// 当前连接对端的蓝牙 MAC（规范化大写）。
  final String? peerAddress;

  /// 对端设备名（收到 HELLO 后填）。
  final String? peerAlias;

  /// 正在连的目标 MAC。
  final String? connectingTo;

  /// 连接错误。
  final String? error;

  /// 当前传输进度。
  final rust_bt.RsBtProgress? progress;

  /// 传输结果文字。
  final String? resultText;

  /// 结果是不是错误。
  final bool resultIsError;

  /// 传输中。
  final bool busy;

  /// 连接成功过的蓝牙设备历史（按最近连接时间倒序）。
  final List<BtHistoryDevice> history;

  /// 本次运行中是否因手动点击「断开」而暂停自动重连。
  final bool autoReconnectPaused;

  const BtState({
    this.link,
    this.peerAddress,
    this.peerAlias,
    this.connectingTo,
    this.error,
    this.progress,
    this.resultText,
    this.resultIsError = false,
    this.busy = false,
    this.history = const [],
    this.autoReconnectPaused = false,
  });

  bool get connected => link != null;

  /// 已连接且空闲 —— 可以发东西。
  bool get canSend => link != null && !busy;
}

/// 更新历史记录并把目标设备放到最前（保留既有 alias，如果本次没传入）。
List<BtHistoryDevice> upsertBtHistory(
  List<BtHistoryDevice> current, {
  required String address,
  required String name,
  String? alias,
  DateTime? now,
  int maxEntries = 10,
}) {
  final normalized = normalizeBtMac(address);
  if (normalized.isEmpty) return current;

  BtHistoryDevice? existing;
  final remaining = <BtHistoryDevice>[];
  for (final item in current) {
    if (item.normalizedAddress == normalized) {
      existing ??= item;
    } else {
      remaining.add(item);
    }
  }

  final cleanedAlias = alias?.trim();
  final resolvedAlias = (cleanedAlias != null && cleanedAlias.isNotEmpty)
      ? cleanedAlias
      : existing?.alias;

  final updated = BtHistoryDevice(
    address: normalized,
    name: name.trim().isNotEmpty ? name.trim() : (existing?.name ?? normalized),
    alias: resolvedAlias,
    lastConnectedAt: (now ?? DateTime.now()).toUtc(),
  );

  return [updated, ...remaining].take(maxEntries).toList();
}

/// 按历史最近连接顺序，从系统已配对列表中挑出可尝试自动连接的目标。
///
/// 历史记录为空时返回空列表（不做未记录设备的猜测连接）。
List<rust_bt.RsBtDevice> selectAutoConnectCandidates(
  List<BtHistoryDevice> history,
  List<rust_bt.RsBtDevice> paired,
) {
  if (history.isEmpty || paired.isEmpty) return const [];

  final pairedByMac = <String, rust_bt.RsBtDevice>{};
  for (final device in paired) {
    final mac = normalizeBtMac(device.address);
    if (mac.isNotEmpty) {
      pairedByMac[mac] = device;
    }
  }

  final sortedHistory = [...history]
    ..sort((a, b) => b.lastConnectedAt.compareTo(a.lastConnectedAt));

  final seen = <String>{};
  final candidates = <rust_bt.RsBtDevice>[];
  for (final item in sortedHistory) {
    final mac = item.normalizedAddress;
    if (!seen.add(mac)) continue;
    final match = pairedByMac[mac];
    if (match != null) {
      candidates.add(match);
    }
  }
  return candidates;
}

/// 蓝牙操作中枢。
///
/// 界面只调这里的方法，通过 `btControllerProvider` 观察状态。
class BtController extends Notifier<BtState> {
  final PersistenceService? _persistence;
  final Future<List<rust_bt.RsBtDevice>> Function() _listPairedDevices;
  final Future<rust_bt.RsBtLink> Function(String mac) _connectFn;
  final bool Function() _btAvailableFn;
  final Duration _autoReconnectDelay;

  BtController([
    this._persistence,
    Future<List<rust_bt.RsBtDevice>> Function()? listPairedDevices,
    Future<rust_bt.RsBtLink> Function(String mac)? connectFn,
    bool Function()? btAvailableFn,
    Duration autoReconnectDelay = const Duration(seconds: 20),
  ])  : _listPairedDevices = listPairedDevices ?? rust_bt.btListPairedDevices,
        _connectFn = connectFn ?? ((mac) => rust_bt.btConnect(mac: mac)),
        _btAvailableFn = btAvailableFn ?? _defaultBtAvailable,
        _autoReconnectDelay = autoReconnectDelay;

  static bool _defaultBtAvailable() {
    try {
      return rust_bt.btAvailable();
    } catch (_) {
      return false;
    }
  }

  Timer? _offerTimer;
  Timer? _autoReconnectTimer;
  bool _autoReconnectStarted = false;
  bool _autoConnectInFlight = false;
  bool _isDisposed = false;

  /// 界面可以替换这个回调来弹确认框。
  Future<void> Function(rust_bt.RsBtOffer offer)? onOffer;

  Future<void> Function(AddHistoryEntryAction entry)? onSaved;

  /// 保存目录（接收时用）。界面在 initState 里设置。
  String? saveDir;

  @override
  BtState init() {
    final history = _persistence?.getBtHistory() ?? const <BtHistoryDevice>[];
    return BtState(history: history);
  }

  @override
  void dispose() {
    _isDisposed = true;
    _stopAutoReconnect();
    _stopListening();
    super.dispose();
  }

  BtState _connectedCopy({
    rust_bt.RsBtProgress? progress,
    String? resultText,
    bool resultIsError = false,
    bool busy = false,
    String? peerAlias,
    List<BtHistoryDevice>? history,
  }) {
    return BtState(
      link: state.link,
      peerAddress: state.peerAddress,
      peerAlias: peerAlias ?? state.peerAlias,
      progress: progress,
      resultText: resultText,
      resultIsError: resultIsError,
      busy: busy,
      history: history ?? state.history,
      autoReconnectPaused: state.autoReconnectPaused,
    );
  }

  // ---------------------------------------------------------------- 自动重连与历史

  /// 启动蓝牙历史自动连接（幂等，只在启动后挂起一次）。
  void startAutoConnectLoop() {
    if (_isDisposed || _autoReconnectStarted) return;
    if (!_btAvailableFn()) return;
    _autoReconnectStarted = true;
    if (state.history.isNotEmpty && state.link == null && !state.autoReconnectPaused) {
      unawaited(tryAutoConnect());
    }
  }

  /// 按最近连接历史静默尝试连上一台在 Windows 已配对列表里的手机。
  Future<void> tryAutoConnect() async {
    if (_isDisposed ||
        _autoConnectInFlight ||
        state.autoReconnectPaused ||
        state.link != null ||
        state.connectingTo != null ||
        state.history.isEmpty ||
        !_btAvailableFn()) {
      return;
    }

    _autoConnectInFlight = true;
    try {
      final paired = await _listPairedDevices();
      if (_isDisposed ||
          state.autoReconnectPaused ||
          state.link != null ||
          state.connectingTo != null) {
        return;
      }

      final candidates = selectAutoConnectCandidates(state.history, paired);
      for (final device in candidates) {
        if (_isDisposed ||
            state.autoReconnectPaused ||
            state.link != null ||
            state.connectingTo != null) {
          break;
        }
        final ok = await connect(device, silent: true);
        if (ok) break;
      }
    } catch (_) {
      // 静默重试失败不向界面吐红字错误
    } finally {
      _autoConnectInFlight = false;
      if (!_isDisposed &&
          !state.autoReconnectPaused &&
          state.link == null &&
          state.history.isNotEmpty) {
        _scheduleAutoReconnect();
      }
    }
  }

  Future<void> removeHistory(String address) async {
    final normalized = normalizeBtMac(address);
    final nextHistory = state.history.where((e) => e.normalizedAddress != normalized).toList();
    await _persistence?.setBtHistory(nextHistory);
    if (nextHistory.isEmpty) {
      _stopAutoReconnect();
    }
    state = BtState(
      link: state.link,
      peerAddress: state.peerAddress,
      peerAlias: state.peerAlias,
      connectingTo: state.connectingTo,
      error: state.error,
      progress: state.progress,
      resultText: state.resultText,
      resultIsError: state.resultIsError,
      busy: state.busy,
      history: nextHistory,
      autoReconnectPaused: state.autoReconnectPaused,
    );
  }

  Future<List<BtHistoryDevice>> _recordConnectedDevice({
    required String address,
    required String name,
    String? alias,
  }) async {
    final nextHistory = upsertBtHistory(
      state.history,
      address: address,
      name: name,
      alias: alias,
    );
    await _persistence?.setBtHistory(nextHistory);
    return nextHistory;
  }

  Future<void> _updateHistoryAlias(String address, String alias) async {
    final normalized = normalizeBtMac(address);
    if (normalized.isEmpty || alias.trim().isEmpty) return;
    final idx = state.history.indexWhere((e) => e.normalizedAddress == normalized);
    if (idx < 0) return;
    final existing = state.history[idx];
    if (existing.alias == alias.trim()) return;
    final nextHistory = [...state.history];
    nextHistory[idx] = existing.copyWith(alias: alias.trim());
    await _persistence?.setBtHistory(nextHistory);
    if (_isDisposed) return;
    state = BtState(
      link: state.link,
      peerAddress: state.peerAddress,
      peerAlias: state.peerAlias,
      connectingTo: state.connectingTo,
      error: state.error,
      progress: state.progress,
      resultText: state.resultText,
      resultIsError: state.resultIsError,
      busy: state.busy,
      history: nextHistory,
      autoReconnectPaused: state.autoReconnectPaused,
    );
  }

  void _scheduleAutoReconnect() {
    _autoReconnectTimer?.cancel();
    if (_isDisposed || state.autoReconnectPaused || state.link != null || state.history.isEmpty) {
      return;
    }
    _autoReconnectTimer = Timer(_autoReconnectDelay, () {
      if (_isDisposed) return;
      unawaited(tryAutoConnect());
    });
  }

  void _stopAutoReconnect() {
    _autoReconnectTimer?.cancel();
    _autoReconnectTimer = null;
  }

  // ---------------------------------------------------------------- 连接

  Future<bool> connect(rust_bt.RsBtDevice device, {bool silent = false}) async {
    if (_isDisposed || state.link != null || state.connectingTo != null) return false;

    final pausedAfterAttempt = silent ? state.autoReconnectPaused : false;
    if (!silent) {
      _stopAutoReconnect();
    }

    state = BtState(
      connectingTo: device.address,
      history: state.history,
      autoReconnectPaused: pausedAfterAttempt,
    );

    try {
      final link = await _connectFn(device.address);
      if (_isDisposed) {
        unawaited(link.close().catchError((_) {}));
        return false;
      }
      try {
        await link.sendHello(alias: 'Ferry-Windows');
      } catch (_) {
        // HELLO 发不出去不影响主流程
      }
      final alias = await link.peerAlias();
      if (_isDisposed) {
        unawaited(link.close().catchError((_) {}));
        return false;
      }
      final resolvedAlias = alias.isNotEmpty ? alias : device.name;
      final nextHistory = await _recordConnectedDevice(
        address: device.address,
        name: device.name,
        alias: alias.isNotEmpty ? alias : null,
      );
      if (_isDisposed) {
        unawaited(link.close().catchError((_) {}));
        return false;
      }
      state = BtState(
        link: link,
        peerAddress: normalizeBtMac(device.address),
        peerAlias: resolvedAlias,
        resultText: '已连接 ${device.name}',
        history: nextHistory,
        autoReconnectPaused: false,
      );
      _startListening();
      return true;
    } catch (e) {
      if (_isDisposed) return false;
      state = silent
          ? BtState(
              history: state.history,
              autoReconnectPaused: state.autoReconnectPaused,
            )
          : BtState(
              error: _friendlyError(e.toString()),
              history: state.history,
              autoReconnectPaused: false,
            );
      return false;
    }
  }

  Future<void> disconnect() async {
    _stopAutoReconnect();
    _stopListening();
    final link = state.link;
    if (link != null) {
      try {
        await link.close();
      } catch (_) {}
    }
    if (_isDisposed) return;
    state = BtState(
      history: state.history,
      autoReconnectPaused: true,
    );
  }

  void clearError() {
    if (state.error != null) {
      state = _connectedCopy(
        progress: state.progress,
        resultText: state.resultText,
        resultIsError: state.resultIsError,
        busy: state.busy,
      );
    }
  }

  // ---------------------------------------------------------------- 发送

  /// 把「发送」页选中的一批 [CrossFile] 通过蓝牙发出去。
  ///
  /// 这是给「发送」页上那个蓝牙图标用的 —— 选文件的逻辑完全复用发送页，
  /// 这里只负责把 [CrossFile] 转成 Rust 侧能吃的形态。
  Future<String?> sendCrossFiles(List<CrossFile> files, {Future<void> Function(List<int>)? onRemaining}) async {
    if (files.isEmpty || state.busy) return '蓝牙正在传输';
    final link = state.link;
    if (link == null) return '蓝牙未连接手机';
    final regular = <int>[];
    final clips = <int>[];
    for (final (index, f) in files.indexed) {
      (f.fileType == FileType.text && f.path == null && f.bytes != null ? clips : regular).add(index);
    }
    if (regular.isNotEmpty) {
      final error = await _sendRawCrossFiles([for (final i in regular) files[i]], (count) async {
        if (onRemaining != null) await onRemaining([...regular.skip(count), ...clips]);
      });
      if (error != null) return error;
    }
    while (clips.isNotEmpty) {
      if (!identical(state.link, link)) return '蓝牙连接已变化';
      final text = utf8.decode(files[clips.first].bytes!, allowMalformed: true);
      if (!await sendClipboardText(text)) return state.resultText ?? '蓝牙发送失败';
      clips.removeAt(0);
      if (onRemaining != null) await onRemaining(clips.toList());
    }
    return null;
  }

  Future<String?> _sendRawCrossFiles(List<CrossFile> files, Future<void> Function(int) checkpoint) async {
    final link = state.link;
    if (link == null) {
      state = _connectedCopy(
        resultText: '蓝牙未连接手机',
        resultIsError: true,
      );
      return state.resultText;
    }
    if (files.isEmpty || state.busy) return '蓝牙正在传输';

    // CrossFile 有两种形态：
    //   - 文件 / 文件夹：path 有值
    //   - 文本 / 剪贴板：path 为 null，bytes 是 UTF-8 内容
    final items = <rust_bt.RsBtSendItem>[];
    for (final f in files) {
      if (f.path != null) {
        items.add(rust_bt.RsBtSendItem(
          name: f.name,
          path: f.path,
          bytes: null,
        ));
      } else if (f.bytes != null) {
        items.add(rust_bt.RsBtSendItem(
          name: _ensureExtension(f.name),
          path: null,
          // CrossFile.bytes 是 List<int>?，Rust 侧要 Uint8List
          bytes: Uint8List.fromList(f.bytes!),
        ));
      }
    }

    if (items.length != files.length) {
      state = _connectedCopy(
        resultText: '这批文件没有可发送的内容',
        resultIsError: true,
      );
      return state.resultText;
    }

    state = _connectedCopy(busy: true);

    try {
      final stream = link.send(items: items, alias: 'Ferry-Windows');
      var confirmed = 0;
      await for (final p in stream) {
        // The next file starts only after DONE_ACK for its predecessor.
        if (p.currentIndex - 1 > confirmed) {
          confirmed = p.currentIndex - 1;
          await checkpoint(confirmed);
        }
        state = _connectedCopy(progress: p, busy: true);
      }
      await checkpoint(items.length);
      state = _connectedCopy(resultText: '蓝牙发送完成（${items.length} 个）');
      return null;
    } catch (e) {
      // ★ 这里必须真的标红。
      //
      // frb 把「StreamSink + Result」生成成 Dart 的 Stream，返回值被丢掉，
      // 所以 Rust 侧已经把失败翻成 Err（见 api/bt.rs 的 send）。
      // catch 到就是真的失败：拒收、超时、校验不过、对端断链。
      final msg = _friendlyError(e.toString());
      state = _connectedCopy(
        resultText: '蓝牙发送失败：$msg',
        resultIsError: true,
      );
      _maybeDropLink(msg);
      return msg;
    }
  }

  /// 文本类来源如果没扩展名，补个 `.txt`，否则对端可能当二进制存。
  String _ensureExtension(String name) {
    if (name.contains('.')) return name;
    return '$name.txt';
  }

  /// 通过已连接的蓝牙链路发送纯文字剪贴板（对端直接弹窗，不写磁盘）。
  Future<bool> sendClipboardText(String text) async {
    final link = state.link;
    if (link == null) {
      state = _connectedCopy(
        resultText: '蓝牙未连接手机',
        resultIsError: true,
      );
      return false;
    }
    final bytes = Uint8List.fromList(utf8.encode(text));
    if (bytes.isEmpty) return false;
    if (bytes.length > maxBtClipboardBytes) {
      state = _connectedCopy(
        resultText: '剪贴板超过 1 MB，请改用「发送文本」存成 .md 发送',
        resultIsError: true,
      );
      return false;
    }
    if (state.busy) return false;

    state = _connectedCopy(busy: true);
    try {
      final stream = link.send(
        items: [rust_bt.RsBtSendItem(name: ferryClipboardFileName, path: null, bytes: bytes)],
        alias: 'Ferry-Windows',
      );
      await for (final _ in stream) {}
      state = _connectedCopy(resultText: '已通过蓝牙弹给对方');
      return true;
    } catch (e) {
      final msg = _friendlyError(e.toString());
      state = _connectedCopy(
        resultText: '蓝牙弹剪贴板失败：$msg',
        resultIsError: true,
      );
      _maybeDropLink(msg);
      return false;
    }
  }

  /// 判断是否为「实时」消息 OFFER（纯文字 / 单图 / 图片+配文）。
  static bool isRealtimeOffer(rust_bt.RsBtOffer offer) {
    if (offer.files.length == 1) {
      final f = offer.files.first;
      if (f.name == ferryClipboardFileName) {
        return f.size > BigInt.zero && f.size <= BigInt.from(maxBtClipboardBytes);
      }
      if (isRealtimeImageFileName(f.name)) {
        return f.size > BigInt.zero && f.size <= BigInt.from(maxRealtimeImageBytes);
      }
      return false;
    }
    if (offer.files.length == 2) {
      final img = offer.files.where((f) => isRealtimeImageFileName(f.name)).firstOrNull;
      final txt = offer.files.where((f) => f.name == ferryClipboardFileName).firstOrNull;
      return img != null &&
          txt != null &&
          img.size > BigInt.zero &&
          img.size <= BigInt.from(maxRealtimeImageBytes) &&
          txt.size > BigInt.zero &&
          txt.size <= BigInt.from(maxBtClipboardBytes);
    }
    return false;
  }

  /// 通过蓝牙发送「实时」图片（可选配文，不提示压缩）。
  Future<bool> sendRealtimeImage({
    required File imageFile,
    required String ext,
    String caption = '',
  }) async {
    final link = state.link;
    if (link == null) {
      state = _connectedCopy(
        resultText: '蓝牙未连接手机',
        resultIsError: true,
      );
      return false;
    }
    if (!await imageFile.exists()) {
      state = _connectedCopy(resultText: '图片文件不存在', resultIsError: true);
      return false;
    }
    final size = await imageFile.length();
    if (size <= 0 || size > maxRealtimeImageBytes) {
      state = _connectedCopy(resultText: '图片超过 20 MB 上限，请改用「选择文件」发送', resultIsError: true);
      return false;
    }
    if (state.busy) return false;

    // 磁盘路径用于流式读取，手机按清单中的保留名识别实时图片。
    final items = <rust_bt.RsBtSendItem>[
      rust_bt.RsBtSendItem(name: realtimeImageFileName(ext), path: imageFile.path, bytes: null),
    ];
    final capBytes = utf8.encode(caption.trim());
    if (capBytes.isNotEmpty && capBytes.length <= maxBtClipboardBytes) {
      items.add(rust_bt.RsBtSendItem(name: ferryClipboardFileName, path: null, bytes: Uint8List.fromList(capBytes)));
    }

    state = _connectedCopy(busy: true);
    try {
      final stream = link.send(items: items, alias: 'Ferry-Windows');
      await for (final _ in stream) {}
      state = _connectedCopy(resultText: '已通过蓝牙发送图片');
      return true;
    } catch (e) {
      final msg = _friendlyError(e.toString());
      state = _connectedCopy(
        resultText: '蓝牙发送图片失败：$msg',
        resultIsError: true,
      );
      _maybeDropLink(msg);
      return false;
    }
  }

  /// 自动接收「实时」消息 OFFER（纯文字、单图或图片+配文）。
  Future<({String text, File? imageFile})?> acceptRealtimeOffer(
    rust_bt.RsBtOffer offer, {
    required Directory imageDir,
  }) async {
    final link = state.link;
    if (link == null) return null;

    try {
      await link.sendAccept(accepted: true, reason: '');
    } catch (e) {
      state = _connectedCopy(
        resultText: '实时消息回接受失败：$e',
        resultIsError: true,
      );
      return null;
    }

    final tmpDir = await Directory.systemTemp.createTemp('ferry_bt_rt_');
    state = _connectedCopy(busy: true);
    try {
      final stream = link.receive(offer: offer, saveDir: tmpDir.path);
      await for (final _ in stream) {}
      var text = '';
      File? imageFile;
      final txtFile = File('${tmpDir.path}${Platform.pathSeparator}$ferryClipboardFileName');
      if (await txtFile.exists()) {
        text = await txtFile.readAsString();
      }
      for (final f in offer.files) {
        if (isRealtimeImageFileName(f.name)) {
          final src = File('${tmpDir.path}${Platform.pathSeparator}${f.name}');
          if (await src.exists()) {
            if (!await imageDir.exists()) {
              await imageDir.create(recursive: true);
            }
            final ext = imageExtFromNameOrMime(fileName: f.name);
            final target = File('${imageDir.path}${Platform.pathSeparator}${DateTime.now().microsecondsSinceEpoch}.$ext');
            imageFile = await src.copy(target.path);
          }
          break;
        }
      }
      state = _connectedCopy(resultText: imageFile != null ? '收到蓝牙实时图片' : '收到蓝牙实时消息');
      return (text: text, imageFile: imageFile);
    } catch (e) {
      final msg = _friendlyError(e.toString());
      state = _connectedCopy(
        resultText: '接收蓝牙实时消息失败：$msg',
        resultIsError: true,
      );
      _maybeDropLink(msg);
      return null;
    } finally {
      try {
        if (await tmpDir.exists()) await tmpDir.delete(recursive: true);
      } catch (_) {}
    }
  }

  /// 自动接收纯文字剪贴板 OFFER 到临时目录后读出字符串并清理临时目录。
  Future<String?> acceptClipboardOffer(rust_bt.RsBtOffer offer) async {
    final res = await acceptRealtimeOffer(offer, imageDir: Directory.systemTemp);
    return res?.text;
  }

  // ---------------------------------------------------------------- 接收

  Future<void> acceptAndReceive(rust_bt.RsBtOffer offer) async {
    final link = state.link;
    if (link == null) return;

    try {
      await link.sendAccept(accepted: true, reason: '');
    } catch (e) {
      state = _connectedCopy(
        resultText: '回接受失败：$e',
        resultIsError: true,
      );
      return;
    }

    final dir = saveDir ?? _defaultSaveDir();
    state = _connectedCopy(busy: true);

    try {
      final stream = link.receive(offer: offer, saveDir: dir);
      var historyFailed = false;
      await for (final p in stream) {
        if (p.direction != 'saved') {
          state = _connectedCopy(progress: p, busy: true);
          continue;
        }
        // 单个文件完成关闭后才有最终路径。即便下一项失败，已保存的文件仍应入历史。
        final name = path.basename(p.fileName);
        try {
          await onSaved?.call(
            AddHistoryEntryAction(
              entryId: const Uuid().v4(),
              fileName: name,
              fileType: name.guessFileType(),
              path: p.fileName,
              savedToGallery: false,
              isMessage: false,
              fileSize: offer.files[p.currentIndex - 1].size.toInt(),
              senderAlias: offer.alias.isEmpty ? state.peerAlias ?? '蓝牙手机' : offer.alias,
              timestamp: DateTime.now().toUtc(),
            ),
          );
        } catch (_) {
          historyFailed = true;
        }
      }
      state = _connectedCopy(resultText: '接收完成，存在 $dir${historyFailed ? '（接收历史写入失败）' : ''}');
    } catch (e) {
      // 同 send：Rust 侧已把 Failed/Cancelled 翻成 Err，到这里就是真失败。
      // 之前这里的 Ok(Failed) 被 frb 丢弃，界面永远显示「接收完成」。
      final msg = _friendlyError(e.toString());
      state = _connectedCopy(
        resultText: '接收失败：$msg',
        resultIsError: true,
      );
      _maybeDropLink(msg);
    }
  }

  Future<void> rejectOffer() async {
    final link = state.link;
    if (link == null) return;
    try {
      await link.sendAccept(accepted: false, reason: '已拒绝');
    } catch (_) {}
    state = _connectedCopy(resultText: '已拒绝对方的文件');
  }

  // ---------------------------------------------------------------- 内部

  /// 是否正在处理一个已经弹出来的 OFFER。
  ///
  /// # 为什么需要它
  ///
  /// `_startListening` 是 3 秒一次的 `Timer.periodic`。回调里 `await`
  /// 用户点弹窗的过程中，定时器**照样会再次触发** —— 于是第二次
  /// `waitOffer` 会去抢正在被处理的那一帧，把 OFFER 吞掉。
  ///
  /// 表现出两个症状：弹窗点完没反应、或者同一批文件弹两次框。
  bool _handlingOffer = false;

  /// 每 3 秒轮询一次 OFFER。
  ///
  /// 放在 controller 里而不是 Tab 里，切 Tab 不会停。
  void _startListening() {
    _offerTimer?.cancel();
    _offerTimer = Timer.periodic(const Duration(seconds: 3), (_) async {
      // 上一轮还在等用户点弹窗 —— 这一轮直接跳过，别抢帧
      if (_handlingOffer) return;

      final link = state.link;
      if (link == null) {
        _stopListening();
        return;
      }
      if (state.busy) return;

      _handlingOffer = true;
      try {
        final offer = await link.waitOffer(timeoutMs: BigInt.from(2500));

        // ★ 每次轮询完都同步一次对端设备名，不管这轮有没有收到 OFFER。
        //
        // `peerAlias` 是连上那一刻读的（`connect()` 里 `await link.peerAlias()`），
        // 但那时候对端的 HELLO 可能还没到 —— 尤其是我们先连过去、
        // 对方稍后才发 HELLO 的情况，界面就一直是「已连接」（没有名字），
        // 或者显示成设备列表里那个不一定准的蓝牙名。
        //
        // Rust 侧 `wait_offer` 现在会把等 OFFER 期间顺带收到的 HELLO
        // 同步进 `RsBtLink.peer_alias`（见 api/bt.rs），所以每次轮询
        // 之后取一次就能拿到最新值。成本极低：一个 RwLock 读。
        final alias = await link.peerAlias();
        if (alias.isNotEmpty && alias != state.peerAlias) {
          state = _connectedCopy(peerAlias: alias);
          if (state.peerAddress != null) {
            unawaited(_updateHistoryAlias(state.peerAddress!, alias));
          }
        }

        if (offer == null) return;

        final handler = onOffer;
        if (handler != null) {
          await handler(offer);
        } else {
          await rejectOffer();
        }
      } catch (e) {
        // ★ 链路可能已经断了（对端关蓝牙、走远、断电）。
        //
        // 老实现这里只是 `catch (_) {}` 什么也不做 —— 界面就永远停在
        // 「已连接」，用户以为还能发，一点发送就报错。
        //
        // 这里判断一下：如果是「对端关闭 / socket 关了 / WSA 错误」这类
        // 说明链路真没了，就主动收敛成未连接并给出原因。
        final msg = e.toString();
        if (_looksLikeDisconnected(msg)) {
          _dropDeadLink(
            error: _friendlyError(msg),
            resultText: '蓝牙连接已断开',
          );
        }
        // 其它异常（比如只是这一轮没等到）忽略，下一轮继续
      } finally {
        _handlingOffer = false;
      }
    });
  }

  /// 这个错误看起来像不像「链路已经断了」。
  ///
  /// 只匹配底层明确的断链信号，不要误伤「暂时没有帧」这种正常情况。
  bool _looksLikeDisconnected(String raw) {
    final s = raw.toLowerCase();
    return s.contains('对端关闭') ||
        s.contains('peerclosed') ||
        s.contains('socket 已关闭') ||
        s.contains('socket已关闭') ||
        s.contains('链路已关闭') ||
        s.contains('连接已断开') ||
        s.contains('断开了连接') ||
        s.contains('wsa') ||
        s.contains('10054') || // WSAECONNRESET
        s.contains('10058'); // WSAESHUTDOWN
  }

  /// 如果错误说明链路断了，顺手把状态收敛成未连接，并在允许时安排温和重连。
  void _maybeDropLink(String msg) {
    if (!_looksLikeDisconnected(msg)) return;
    _dropDeadLink(error: msg, resultText: '蓝牙连接已断开');
  }

  void _dropDeadLink({String? error, String? resultText}) {
    _stopListening();
    final dead = state.link;
    if (dead != null) {
      unawaited(dead.close().catchError((_) {}));
    }
    if (_isDisposed) return;
    state = BtState(
      error: error,
      resultText: resultText,
      resultIsError: resultText != null,
      history: state.history,
      autoReconnectPaused: state.autoReconnectPaused,
    );
    if (!state.autoReconnectPaused && state.history.isNotEmpty) {
      _scheduleAutoReconnect();
    }
  }

  void _stopListening() {
    _offerTimer?.cancel();
    _offerTimer = null;
    _handlingOffer = false;
  }

  String _defaultSaveDir() {
    final profile = Platform.environment['USERPROFILE'] ?? '.';
    return '$profile\\Downloads\\FerryBT';
  }

  /// 把 WSA 码翻成人话。
  String _friendlyError(String raw) {
    if (raw.contains('10048')) {
      return 'WSA 10048 · 本地蓝牙端点被占用。\n'
          '通常是上一次连接还没释放。等 10 秒再试，'
          '或者在手机上把「蓝牙传输」关掉重开。';
    }
    if (raw.contains('10049')) {
      return 'WSA 10049 · 连不上手机。\n'
          '确认手机上 Ferry 的「蓝牙传输」开关已打开。';
    }
    if (raw.contains('10061')) {
      return 'WSA 10061 · 对方拒绝连接。\n'
          '手机上开一下蓝牙传输开关。';
    }
    if (raw.contains('10060')) {
      return 'WSA 10060 · 连接超时。\n'
          '手机可能不在范围内，或蓝牙没开。';
    }
    return raw;
  }
}

final btControllerProvider = NotifierProvider<BtController, BtState>((ref) {
  return BtController(ref.read(persistenceProvider))
    ..onSaved = (entry) async {
      await ref.redux(receiveHistoryProvider).dispatchAsync(entry);
    };
}, debugLabel: 'btControllerProvider');
