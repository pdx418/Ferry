import 'dart:async';
import 'dart:convert' show utf8;
import 'dart:io';

import 'package:file_selector/file_selector.dart';
import 'package:flutter/foundation.dart' show defaultTargetPlatform, listEquals;
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/model/cross_file.dart';
import 'package:localsend_app/model/persistence/realtime_message.dart';
import 'package:localsend_app/provider/bt_provider.dart';
import 'package:localsend_app/provider/network/nearby_devices_provider.dart';
import 'package:localsend_app/provider/network/realtime_presence.dart';
import 'package:localsend_app/provider/network/scan_facade.dart';
import 'package:localsend_app/provider/network/send_provider.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/provider/realtime_hub_provider.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_runtime.dart';
import 'package:localsend_app/provider/remote/remote_store.dart';
import 'package:localsend_app/provider/settings_provider.dart';
import 'package:localsend_app/util/favorites.dart';
import 'package:localsend_app/util/markdown_helper.dart';
import 'package:localsend_app/util/native/directories.dart';
import 'package:localsend_app/util/remote_privacy.dart';
import 'package:localsend_app/util/ui/snackbar.dart';
import 'package:localsend_app/widget/dialogs/bt_offer_dialog.dart' show humanSize;
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/outbox_dialog.dart';
import 'package:localsend_app/widget/realtime_context_menu.dart';
import 'package:localsend_app/widget/remote_transfers.dart';
import 'package:localsend_app/widget/remote_ui.dart';
import 'package:localsend_isolates/model/device.dart';
import 'package:localsend_isolates/model/file_type.dart';
import 'package:pasteboard/pasteboard.dart';
import 'package:path/path.dart' as p_path;
import 'package:refena_flutter/refena_flutter.dart';
import 'package:url_launcher/url_launcher.dart';

enum _RtFilter { all, text, image }

final _fenceLangRe = RegExp(r'^[a-zA-Z0-9_+-]+\n');
final _inlineCodeRe = RegExp(r'`([^`\n]+)`');
final _dimsRe = RegExp(r'(\d+)\s*[×xX]\s*(\d+)');

/// 按长边目标像素返回单边解码上限（保持原比例不拉伸，高分屏清晰不爆内存）。
({int? cacheWidth, int? cacheHeight}) _thumbnailDecodeBounds(String? dims, {int maxWidth = 520, int maxHeight = 560}) {
  if (dims != null) {
    final m = _dimsRe.firstMatch(dims);
    if (m != null) {
      final w = int.tryParse(m.group(1)!) ?? 0;
      final h = int.tryParse(m.group(2)!) ?? 0;
      if (w > 0 && h > 0) {
        if (h > w) {
          return (cacheWidth: null, cacheHeight: maxHeight);
        }
        return (cacheWidth: maxWidth, cacheHeight: null);
      }
    }
  }
  return (cacheWidth: maxWidth, cacheHeight: null);
}

class _RtTarget {
  final String key;
  final String name;
  final String subtitle;
  final bool isBt;
  final Device? wifiDevice;
  final bool offline;
  final bool unbound;
  bool get isRemote => key.startsWith('remote:');
  String get recipient => unbound || isBt || isRemote ? key : RealtimePresence.endpoint(wifiDevice!);
  String get channel => isBt ? '蓝牙' : isRemote && wifiDevice == null ? '远程互传' : 'Wi-Fi';
  String get tag => offline ? '离线' : isRemote && wifiDevice == null ? '远程' : channel;

  const _RtTarget({
    required this.key,
    required this.name,
    required this.subtitle,
    required this.isBt,
    this.wifiDevice,
    this.offline = false,
    this.unbound = false,
  });
}

class _DraftImage {
  final File file;
  final String name;
  final String ext;
  final int size;
  final bool isTemp;

  const _DraftImage({
    required this.file,
    required this.name,
    required this.ext,
    required this.size,
    required this.isTemp,
  });

  void discardTemp() {
    if (!isTemp) return;
    unawaited(_deleteTemp());
  }

  Future<void> _deleteTemp() async {
    try {
      await file.delete();
      await file.parent.delete();
    } on FileSystemException {
      // 只清理本次粘贴创建的临时文件和空目录。
    }
  }
}

class _SmartPasteAction extends Action<PasteTextIntent> {
  final Future<void> Function(TextEditingController controller) onPaste;
  final TextEditingController controller;

  _SmartPasteAction({required this.controller, required this.onPaste});

  @override
  Object? invoke(PasteTextIntent intent) {
    unawaited(onPaste(controller));
    return null;
  }
}

/// 由主页持有，切换标签页时保留文字、选区和图片。
class RealtimeDraft {
  final input = TextEditingController();
  _DraftImage? _image;

  void dispose() {
    _image?.discardTemp();
    input.dispose();
  }
}

/// 桌面端「实时」页（Ferry · Forest Sage 对话流，支持文字与图片）。
class RealtimeTab extends StatefulWidget {
  final RealtimeDraft? draft;
  final bool Function() hasClipboardImage;

  const RealtimeTab({super.key, this.draft, this.hasClipboardImage = clipboardHasBitmap});

  @override
  State<RealtimeTab> createState() => _RealtimeTabState();
}

class _RealtimeTabState extends State<RealtimeTab> with Refena {
  late final RealtimeDraft _draft = widget.draft ?? RealtimeDraft();
  TextEditingController get _input => _draft.input;
  final _inputUndo = UndoHistoryController();
  late final FocusNode _inputFocus;
  final _scroll = ScrollController();
  final Set<String> _expanded = {};
  _RtFilter _filter = _RtFilter.all;
  bool _searchOpen = false;
  bool _onlyStars = false;
  String _query = '';
  _DraftImage? get _draftImg => _draft._image;
  set _draftImg(_DraftImage? value) => _draft._image = value;
  bool _sending = false;
  final ValueNotifier<bool> _inputFocused = ValueNotifier<bool>(false);
  int _lastCount = 0;
  _RtTarget? _currentActiveTarget;
  final _presence = RealtimePresence();
  int _round = 0;
  List<Object> _bindings = [];

  void _refreshBindings() {
    if (!mounted) return;
    final state = ferryRemote.state;
    final next = <Object>[
      state.available,
      for (final peer in state.targets) (peer.key, peer.name, peer.fingerprint, peer.online),
    ];
    if (listEquals(_bindings, next)) return;
    setState(() => _bindings = next);
  }

  @override
  void initState() {
    super.initState();
    _inputFocus = FocusNode(onKeyEvent: _handleInputKeyEvent);
    _inputFocus.addListener(_onFocusChanged);
    ferryRemote.addListener(_refreshBindings);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      _presence.start(_refreshDevices);
      if (ref.read(nearbyDevicesProvider).devices.isEmpty) {
        unawaited(ref.global.dispatchAsync(StartSmartScan()));
      }
    });
  }

  void _refreshDevices() {
    if (!mounted) return;
    if (++_round % 4 == 0) {
      ref.redux(nearbyDevicesProvider).dispatch(StartMulticastScan());
    }
    unawaited(_presence.refresh(
      discovered: () => ref.read(nearbyDevicesProvider).devices,
      probe: _checkReceiver,
      onResult: (device, alive, changed) {
        if (!mounted) return;
        final current = ref.read(nearbyDevicesProvider).devices[device.fingerprint];
        if (alive && current == null) {
          unawaited(ref.redux(nearbyDevicesProvider).dispatchAsync(RegisterDeviceAction(device)));
        } else if (!alive && current != null) {
          ref.redux(nearbyDevicesProvider).dispatch(RemoveDeviceAction(device.fingerprint));
        } else if (changed) {
          setState(() {});
        }
      },
    ));
  }

  Future<bool> _checkReceiver(Device device) async => mounted && await verifyReceiver(ref, device);

  KeyEventResult _handleInputKeyEvent(FocusNode node, KeyEvent event) {
    if (event is! KeyDownEvent) return KeyEventResult.ignored;
    final key = event.logicalKey;
    if (key != LogicalKeyboardKey.enter && key != LogicalKeyboardKey.numpadEnter) {
      return KeyEventResult.ignored;
    }
    // 中文/日文输入法正在组字选词时放行 Enter 给输入法，避免误发半截拼音。
    final composing = _input.value.composing;
    if (composing.isValid && !composing.isCollapsed) {
      return KeyEventResult.ignored;
    }
    final hw = HardwareKeyboard.instance;
    final ctrlOrMeta = hw.isControlPressed || hw.isMetaPressed;
    final shift = hw.isShiftPressed;
    final enterToSend = ref.read(realtimeHubProvider).enterToSend;

    if (enterToSend) {
      if (!shift) {
        unawaited(_sendCurrent(_currentActiveTarget));
        return KeyEventResult.handled;
      }
      return KeyEventResult.ignored;
    } else {
      if (ctrlOrMeta) {
        unawaited(_sendCurrent(_currentActiveTarget));
        return KeyEventResult.handled;
      }
      return KeyEventResult.ignored;
    }
  }

  void _onFocusChanged() {
    if (!mounted) return;
    if (_inputFocused.value != _inputFocus.hasFocus) {
      _inputFocused.value = _inputFocus.hasFocus;
    }
  }

  @override
  void dispose() {
    ferryRemote.removeListener(_refreshBindings);
    _presence.dispose();
    _inputFocus.removeListener(_onFocusChanged);
    _inputUndo.dispose();
    _inputFocus.dispose();
    _inputFocused.dispose();
    if (widget.draft == null) _draft.dispose();
    _scroll.dispose();
    super.dispose();
  }

  void _scrollToBottom() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !_scroll.hasClients) return;
      if (_scroll.offset <= 2) return;
      unawaited(_scroll.animateTo(
        0,
        duration: const Duration(milliseconds: 180),
        curve: Curves.easeOut,
      ));
    });
  }

  List<_RtTarget> _buildTargets(BuildContext context) {
    final devicesMap = context.watch(nearbyDevicesProvider.select((s) => s.devices));
    final nearby = devicesMap.values.where(_presence.isOnline).toList()..sort((a, b) => a.alias.compareTo(b.alias));
    final btInfo = context.watch(
      btControllerProvider.select((s) => (connected: s.connected, peerAlias: s.peerAlias, peerAddress: s.peerAddress)),
    );
    final display = ferryBox.displayName;
    final out = <_RtTarget>[];
    final state = ferryRemote.state;
    final bound = <_RtTarget>[];
    for (final peer in state.targets) {
      if (!peer.bound) continue;
      final local = findBoundLan(peer, nearby);
      final online = local != null || state.available && peer.online;
      bound.add(_RtTarget(
        key: peer.key,
        name: display(peer.key, peer.name),
        subtitle: local != null ? '已绑定 · 优先局域网' : online ? '${peer.channel} · 在线' : '${peer.channel} · 离线，可暂存',
        isBt: false,
        wifiDevice: local,
        offline: !online,
      ));
    }
    out.addAll(bound.where((target) => target.wifiDevice != null));
    for (final d in nearby) {
      if (bound.any((target) => identical(d, target.wifiDevice))) continue;
      out.add(_RtTarget(
        key: d.https && canIdentifyDevice(d.fingerprint) ? 'wifi:${d.fingerprint}' : RealtimePresence.endpoint(d),
        name: canIdentifyDevice(d.fingerprint) ? display(Receiver.wifi(d).key, d.alias) : d.alias,
        subtitle: '局域网 Wi-Fi · ${d.ip}',
        isBt: false,
        wifiDevice: d,
      ));
    }
    if (btInfo.connected) {
      final alias = (btInfo.peerAlias != null && btInfo.peerAlias!.trim().isNotEmpty) ? btInfo.peerAlias!.trim() : '蓝牙手机';
      out.add(_RtTarget(
        key: 'bt:${btInfo.peerAddress ?? alias}',
        name: display('bt:${btInfo.peerAddress ?? alias}', alias),
        subtitle: '蓝牙 SPP · 已连接',
        isBt: true,
      ));
    }
    out.addAll(bound.where((target) => target.wifiDevice == null && !target.offline));
    out.addAll(bound.where((target) => target.offline));
    return out;
  }

  _RtTarget? _activeTarget(List<_RtTarget> targets, String? manualKey) {
    if (manualKey == null) return targets.firstOrNull;
    final exact = targets.where((target) => target.key == manualKey).firstOrNull;
    if (exact != null) return exact;
    // 手选的 HTTPS 设备被归入远程绑定后，只能跟随唯一、独立的证书指纹切换通道。
    if (manualKey.startsWith('wifi:') && !manualKey.contains('@')) {
      final fingerprint = manualKey.substring('wifi:'.length).toUpperCase();
      if (canIdentifyDevice(fingerprint)) {
        final matches = ferryRemote.state.peers.where((peer) => peer.line.isEmpty && peer.bound && peer.fingerprint.toUpperCase() == fingerprint).take(2).toList();
        if (matches.length == 1) {
          final verified = targets.where((target) => target.key == matches.single.key).firstOrNull;
          if (verified != null) return verified;
        }
      }
    }
    // 离线、解绑或蓝牙断开时，保留草稿并要求重选，不能把下一次回车交给列表里的其他人。
    return _RtTarget(
      key: manualKey,
      name: manualKey.startsWith('remote:') ? '原设备已解绑' : '原设备已离线',
      subtitle: '请重新选择设备',
      isBt: false,
      offline: true,
      unbound: true,
    );
  }

  Future<void> _setTempDraftImage(Uint8List bytes, {required int epoch, String name = '剪贴板截图.png', String ext = 'png'}) async {
    if (!mounted || !ClipboardPrivacy.canSync(epoch, '')) return;
    final tmp = await Directory.systemTemp.createTemp('ferry_rt_draft_');
    final file = File(p_path.join(tmp.path, 'draft.$ext'));
    final image = _DraftImage(
      file: file,
      name: name,
      ext: ext,
      size: bytes.length,
      isTemp: true,
    );
    try {
      await file.writeAsBytes(bytes, flush: true);
    } catch (_) {
      image.discardTemp();
      rethrow;
    }
    if (!mounted || !ClipboardPrivacy.canSync(epoch, '')) {
      image.discardTemp();
      return;
    }
    _replaceDraftImage(image);
  }

  void _replaceDraftImage(_DraftImage? next) {
    _draftImg?.discardTemp();
    setState(() {
      _draftImg = next;
    });
  }

  Future<void> _handlePaste(TextEditingController ctrl) async {
    if (ClipboardPrivacy.paused) return;
    final epoch = ClipboardPrivacy.generation;
    Uint8List? image;
    try {
      image = await Pasteboard.image;
    } catch (_) {
      // 系统暂时无法读取图片时，仍尝试读取文字。
    }
    if (!mounted) return;
    if (image != null && image.isNotEmpty) {
      try {
        await _setTempDraftImage(image, epoch: epoch);
      } on FileSystemException {
        if (mounted) context.showSnackBar('无法保存剪贴板图片，请检查临时目录空间');
      }
      return;
    }

    final String? txt;
    try {
      txt = (await Clipboard.getData(Clipboard.kTextPlain))?.text;
    } on PlatformException {
      if (mounted) context.showSnackBar('暂时无法读取剪贴板，请重试');
      return;
    }
    if (!mounted || txt == null || txt.isEmpty || epoch != ClipboardPrivacy.generation) return;
    final value = ctrl.value;
    final selection = value.selection.isValid ? value.selection : TextSelection.collapsed(offset: value.text.length);
    ctrl.value = TextEditingValue(
      text: value.text.replaceRange(selection.start, selection.end, txt),
      selection: TextSelection.collapsed(offset: selection.start + txt.length),
    );
  }

  Future<void> _readSystemClipboard() async {
    if (ClipboardPrivacy.paused) return;
    final epoch = ClipboardPrivacy.generation;
    try {
      final imgBytes = await Pasteboard.image;
      if (imgBytes != null && imgBytes.isNotEmpty) {
        await _setTempDraftImage(imgBytes, epoch: epoch);
        return;
      }
    } catch (_) {}

    final data = await Clipboard.getData(Clipboard.kTextPlain);
    final txt = data?.text ?? '';
    if (!mounted || epoch != ClipboardPrivacy.generation) return;
    if (hasPrivateFerryText(txt)) {
      context.showSnackBar('已跳过敏感剪贴板内容，未发送或保存');
      return;
    }
    if (txt.trim().isEmpty) {
      if (mounted) context.showSnackBar('系统剪贴板里没有可用的文字或图片');
      return;
    }
    _input.text = txt;
    _input.selection = TextSelection.collapsed(offset: txt.length);
  }

  Future<void> _pickImageFile() async {
    const group = XTypeGroup(
      label: 'Images',
      extensions: ['png', 'jpg', 'jpeg', 'webp', 'gif', 'bmp'],
    );
    final picked = await openFile(acceptedTypeGroups: [group]);
    if (picked == null) return;
    final file = File(picked.path);
    if (!await file.exists()) return;
    final size = await file.length();
    final ext = imageExtFromNameOrMime(fileName: picked.name);
    _replaceDraftImage(_DraftImage(
      file: file,
      name: picked.name,
      ext: ext,
      size: size,
      isTemp: false,
    ));
  }

  Future<void> _openQueue() async {
    final image = _draftImg;
    final text = _input.text;
    final saved = await openOutbox(context, text: text.trim(), ext: image?.ext ?? '', files: [
      if (image != null) snapshotFile(name: image.name, size: image.size, path: image.file.path),
    ]);
    if (saved && mounted && identical(image, _draftImg) && text == _input.text) {
      _input.clear();
      _replaceDraftImage(null);
    }
  }

  Future<void> _sendCurrent(_RtTarget? target) async {
    if (_sending) return;
    if (target == null) {
      await _openQueue();
      return;
    }
    final text = _input.text.trim();
    final image = _draftImg;
    if (text.isEmpty && image == null) return;
    if (target.unbound) {
      context.showSnackBar('${target.name}，请重新选择设备');
      return;
    }
    if (hasPrivateFerryText(text)) {
      final confirmed = await confirmRemote(context, '确认发送敏感内容？', '这段文字可能含部署凭证、邀请码或带密钥的链接，请确认接收设备可信。本条消息不会自动写入实时历史文件。', '确认发送');
      if (!confirmed ||
          !mounted ||
          _sending ||
          _currentActiveTarget?.unbound == true ||
          target.recipient != _currentActiveTarget?.recipient ||
          _input.text.trim() != text ||
          !identical(_draftImg, image)) {
        return;
      }
    }
    if (target.isRemote && utf8.encode(text).length > 64 * 1024) {
      context.showSnackBar('远程文字最多 64 KB，请改存为 Markdown 文件');
      return;
    }
    if (target.offline) {
      final input = _input.text;
      final peer = Receiver(target.key, target.name);
      final auto = ferryBox.loaded && ferryBox.store.auto(peer);
      setState(() => _sending = true);
      try {
        await remoteAction(context, () async {
          final approved = await confirmRemote(
            context,
            '「${target.name}」暂时离线',
            auto ? '上线后将自动发送本条消息，仍受流量设置限制。' : '保存本条消息的副本，原设备上线后提醒你确认发送。',
            '加入待发送',
          );
          if (!approved || !mounted) return;
          await ferryBox.enqueue(
            peer,
            [
              if (image != null) snapshotFile(name: image.name, size: image.size, path: image.file.path),
            ],
            text: text,
            ext: image?.ext ?? '',
          );
          if (!mounted) return;
          if (_input.text == input && identical(_draftImg, image)) {
            _input.clear();
            _replaceDraftImage(null);
          }
          context.showSnackBar('已加入待发送');
        });
      } finally {
        if (mounted) setState(() => _sending = false);
      }
      return;
    }

    // 点击时把本次内容交给发送任务。之后输入的新内容始终归下一条草稿所有。
    _input.clear();
    _draftImg = null;
    await _deliver(target, text, image);
  }

  Future<void> _resend(RealtimeMessage msg, _RtTarget? target) async {
    if (_sending) return;
    if (msg.failed) {
      final existing = ferryRemote.state.sent('retry_${msg.id}');
      if (existing != null) {
        // 离线重发后接通局域网，也必须沿用原任务。不要重新走 LAN 应答。
        if (existing.phase == 'done') {
          context.showSnackBar('本条消息已送达，正在更新记录');
        } else if (existing.terminal) {
          await remoteAction(context, () => ferryRemote.act(existing, 'dismiss'));
          if (mounted) context.showSnackBar('上次任务已结束，请再次确认重发');
        } else {
          await openRemoteTransfers(context);
        }
        return;
      }
    }
    if (target == null || target.offline || target.unbound) {
      context.showSnackBar('当前没有在线设备，无法重发');
      return;
    }
    if (_currentActiveTarget?.offline == true || target.recipient != _currentActiveTarget?.recipient) {
      context.showSnackBar('设备已变化，请重新选择重发对象');
      return;
    }
    if (msg.needsRetryConfirmation(target.recipient)) {
      final p = FerryPalette.ofContext(context);
      final confirmed = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          backgroundColor: p.card,
          title: Text('确认重发对象', style: TextStyle(fontSize: 16, fontWeight: FontWeight.w700, color: p.text)),
          content: Text('原发送目标为 ${msg.peerAlias}（${msg.channel}）。确认改发给 ${target.name}（${target.subtitle}）？',
              style: TextStyle(color: p.text2, fontSize: 14)),
          actions: [
            TextButton(onPressed: () => Navigator.of(ctx).pop(false), child: const Text('取消')),
            TextButton(onPressed: () => Navigator.of(ctx).pop(true), child: const Text('确认发送')),
          ],
        ),
      );
      if (confirmed != true || !mounted || _sending) return;
      if (_currentActiveTarget?.offline == true || target.recipient != _currentActiveTarget?.recipient) {
        context.showSnackBar('设备已变化，请重新选择重发对象');
        return;
      }
    }
    // 历史消息直接取自己的文字与附件，不借用当前编辑框。
    _DraftImage? image;
    if (msg.type == RealtimeType.image) {
      final path = msg.imagePath;
      if (path == null || !File(path).existsSync()) {
        context.showSnackBar('本地图片副本已丢失');
        return;
      }
      image = _DraftImage(
        file: File(path),
        name: msg.imageName ?? p_path.basename(path),
        ext: imageExtFromNameOrMime(fileName: path),
        size: msg.imageSize,
        isTemp: false,
      );
    }
    await _deliver(target, msg.text, image, history: msg);
  }

  Future<void> _deliver(_RtTarget target, String text, _DraftImage? image, {RealtimeMessage? history}) async {
    setState(() => _sending = true);
    final hub = ref.notifier(realtimeHubProvider);
    final sender = ref.notifier(sendProvider);
    final bluetooth = ref.notifier(btControllerProvider);
    final retry = history?.failed == true;
    File? stored;
    var restore = false;
    var channel = target.channel;
    var local = target.wifiDevice;
    String? error;
    try {
      if (target.isRemote) {
        try {
          final receiver = await ferryBox.verify(Receiver(target.key, target.name));
          if (receiver == null) throw const RemoteError('原设备已离线或解绑，请确认发送对象后重试。');
          local = receiver.lan;
          if (local == null) {
            channel = '远程互传';
            await ferryRemote.send(
              target.key,
              RemoteDraft(
                files: [if (image != null) snapshotFile(name: image.name, size: image.size, path: image.file.path)],
                text: text,
                kind: image == null ? 'realtimeText' : 'realtimeImage',
                clientId: retry ? 'retry_${history!.id}' : null,
              ),
            );
            // 送达回执由常驻控制器写入历史，切换页面也不会丢失。
            if (mounted) context.showSnackBar('已提交远程消息，送达后显示在实时记录中');
            return;
          }
          channel = 'Wi-Fi';
        } catch (e) {
          error = remoteError(e);
        }
      }
      if (image != null) {
        if (retry) {
          stored = image.file;
        } else {
          final copy = await hub.createStoredImageFile(image.ext);
          stored = await image.file.copy(copy.path);
        }
      }
      if (error == null) {
        try {
          if (stored != null && await stored.length() > maxRealtimeImageBytes) {
            error = '图片超过 20 MB 上限，请改用「选择文件」发送';
          } else if (target.isBt) {
            final link = bluetooth.state;
            final current = 'bt:${link.peerAddress ?? link.peerAlias ?? '蓝牙手机'}';
            if (!link.connected || target.recipient != current) {
              error = '蓝牙连接已变化，请重新选择设备';
            } else if (link.busy) {
              error = '蓝牙正在传输中，请稍候';
            } else {
              final ok = stored == null
                  ? await bluetooth.sendClipboardText(text)
                  : await bluetooth.sendRealtimeImage(imageFile: stored, ext: image!.ext, caption: text);
              if (!ok) error = bluetooth.state.resultText ?? '蓝牙发送失败';
            }
          } else {
            final device = local!;
            final bytes = stored == null ? utf8.encode(text) : null;
            final file = CrossFile(
              name: stored == null ? ferryClipboardFileName : realtimeImageFileName(image!.ext),
              fileType: stored == null ? FileType.text : FileType.image,
              size: bytes?.length ?? await stored!.length(),
              thumbnail: null,
              asset: null,
              path: stored?.path,
              bytes: bytes,
              lastModified: null,
              lastAccessed: null,
            );
            error = await sender.startSession(
              target: device,
              files: [file],
              background: true,
              previewOverride: stored != null && text.isNotEmpty ? text : null,
              closeOnError: true,
            );
            if (error != null && mounted && !(await _checkReceiver(device)) && mounted) {
              error = '手机局域网接收不可用，请确认手机已开启接收';
              _presence.forget(device);
              final current = ref.read(nearbyDevicesProvider).devices[device.fingerprint];
              if (current != null && RealtimePresence.endpoint(current) == RealtimePresence.endpoint(device)) {
                ref.redux(nearbyDevicesProvider).dispatch(RemoveDeviceAction(device.fingerprint));
              }
            }
          }
        } catch (e) {
          error = e.toString();
        }
      }
      if (retry) {
        await hub.updateMessageStatus(
          history!.id,
          peerAlias: target.name,
          channel: channel,
          targetKey: target.recipient,
          failed: error != null,
          errorMessage: error,
        );
      } else if (stored != null) {
        await hub.addOutgoingImage(
          peerAlias: target.name,
          channel: channel,
          targetKey: target.recipient,
          storedFile: stored,
          imageName: image!.name,
          caption: text,
          failed: error != null,
          errorMessage: error,
        );
      } else {
        await hub.addOutgoingText(
          peerAlias: target.name,
          channel: channel,
          targetKey: target.recipient,
          text: text,
          failed: error != null,
          errorMessage: error,
        );
      }
    } catch (e) {
      if (mounted) {
        if (history == null && image != null && stored == null && _input.text.isEmpty && _draftImg == null) {
          _input.text = text;
          _draftImg = image;
          restore = true;
        }
        context.showSnackBar('处理消息失败：$e');
      }
    } finally {
      if (!restore) image?.discardTemp();
      if (mounted) setState(() => _sending = false);
    }
  }

  Future<void> _showErrorDialog(RealtimeMessage msg, _RtTarget? target) async {
    final p = FerryPalette.ofContext(context);
    final retry = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: p.card,
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(18)),
        title: Text('发送失败', style: TextStyle(fontSize: 16, fontWeight: FontWeight.w700, color: p.text)),
        content: Text(
          (msg.errorMessage != null && msg.errorMessage!.trim().isNotEmpty)
              ? msg.errorMessage!.trim()
              : '发送过程中出现未知错误，请检查对方设备是否在线。',
          style: TextStyle(fontSize: 13.5, color: p.text2),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(false),
            child: Text('关闭', style: TextStyle(color: p.text2)),
          ),
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(true),
            child: Text('重发', style: TextStyle(color: p.accent, fontWeight: FontWeight.w700)),
          ),
        ],
      ),
    );
    if (retry == true) {
      await _resend(msg, target);
    }
  }

  Future<void> _saveMarkdown(String text) async {
    final hubState = ref.read(realtimeHubProvider);
    final suggested = suggestMarkdownFileName(text);
    final File target;
    if (!hubState.useDefaultSaveDir) {
      const group = XTypeGroup(label: 'Markdown', extensions: ['md', 'txt']);
      final loc = await getSaveLocation(suggestedName: suggested, acceptedTypeGroups: [group]);
      if (loc == null) return;
      target = File(loc.path);
    } else {
      final dirPath = hubState.defaultSaveDir?.trim().isNotEmpty == true
          ? hubState.defaultSaveDir!.trim()
          : (ref.read(settingsProvider).destination ?? await getDefaultDestinationDirectory());
      await Directory(dirPath).create(recursive: true);
      target = await _uniqueFile(dirPath, suggested);
    }
    await target.writeAsString(text);
    if (mounted) {
      final folder = p_path.basename(p_path.dirname(target.path));
      context.showSnackBar('已存至 $folder\\${p_path.basename(target.path)}');
    }
  }

  Future<void> _saveImage(RealtimeMessage msg) async {
    final path = msg.imagePath;
    if (path == null) return;
    final src = File(path);
    if (!await src.exists()) {
      if (mounted) context.showSnackBar('图片文件不存在');
      return;
    }
    final hubState = ref.read(realtimeHubProvider);
    final suggested = msg.imageName?.trim().isNotEmpty == true ? msg.imageName!.trim() : p_path.basename(src.path);
    final File target;
    if (!hubState.useDefaultSaveDir) {
      final ext = p_path.extension(suggested).replaceFirst('.', '').toLowerCase();
      final group = XTypeGroup(
        label: 'Images',
        extensions: ext.isNotEmpty ? [ext] : const ['png', 'jpg', 'jpeg', 'webp', 'gif', 'bmp'],
      );
      final loc = await getSaveLocation(suggestedName: suggested, acceptedTypeGroups: [group]);
      if (loc == null) return;
      target = File(loc.path);
    } else {
      final dirPath = hubState.defaultSaveDir?.trim().isNotEmpty == true
          ? hubState.defaultSaveDir!.trim()
          : (ref.read(settingsProvider).destination ?? await getDefaultDestinationDirectory());
      await Directory(dirPath).create(recursive: true);
      target = await _uniqueFile(dirPath, suggested);
    }
    await src.copy(target.path);
    if (mounted) {
      final folder = p_path.basename(p_path.dirname(target.path));
      context.showSnackBar('已存至 $folder\\${p_path.basename(target.path)}');
    }
  }

  Future<File> _uniqueFile(String dir, String name) async {
    var candidate = File(p_path.join(dir, name));
    if (!await candidate.exists()) return candidate;
    final stem = p_path.basenameWithoutExtension(name);
    final ext = p_path.extension(name);
    var idx = 1;
    while (await candidate.exists()) {
      candidate = File(p_path.join(dir, '$stem ($idx)$ext'));
      idx++;
    }
    return candidate;
  }

  Future<void> _confirmClear() async {
    final p = FerryPalette.ofContext(context);
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: p.card,
        title: Text('清空未收藏的记录？', style: TextStyle(color: p.text, fontWeight: FontWeight.w700)),
        content: Text('所有未收藏的文字和图片副本将被删除，收藏内容会保留。', style: TextStyle(color: p.text2)),
        actions: [
          TextButton(onPressed: () => Navigator.of(ctx).pop(false), child: Text('取消', style: TextStyle(color: p.text2))),
          TextButton(onPressed: () => Navigator.of(ctx).pop(true), child: Text('清空', style: TextStyle(color: p.red, fontWeight: FontWeight.w700))),
        ],
      ),
    );
    if (ok == true) {
      await ref.notifier(realtimeHubProvider).clearAll();
      if (mounted) context.showSnackBar('已清空未收藏的记录');
    }
  }

  void _openLightbox(RealtimeMessage msg) {
    final path = msg.imagePath;
    if (path == null) return;
    final meta = [if (msg.imageDims != null) msg.imageDims!, humanSize(BigInt.from(msg.imageSize))].join(' · ');
    unawaited(showDialog<void>(
      context: context,
      barrierColor: const Color(0xEB0D1512),
      builder: (ctx) => Dialog(
        insetPadding: EdgeInsets.zero,
        backgroundColor: Colors.transparent,
        elevation: 0,
        child: Stack(
          fit: StackFit.expand,
          children: [
            // 点击空白背景关闭
            GestureDetector(
              behavior: HitTestBehavior.opaque,
              onTap: () => Navigator.of(ctx).pop(),
              child: const SizedBox.expand(),
            ),
            // 无边框全比例缩放图片
            Padding(
              padding: const EdgeInsets.fromLTRB(32, 72, 32, 86),
              child: Center(
                child: InteractiveViewer(
                  minScale: 0.8,
                  maxScale: 4.0,
                  child: Image.file(
                    File(path),
                    fit: BoxFit.contain,
                    errorBuilder: (_, _, _) => const Text(
                      '图片文件已丢失',
                      style: TextStyle(color: Colors.white70, fontSize: 13.5),
                    ),
                  ),
                ),
              ),
            ),
            // 悬浮顶部信息与圆形关闭按钮
            Positioned(
              top: 18,
              left: 24,
              right: 20,
              child: Row(
                children: [
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Text(
                          msg.imageName ?? '图片',
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: const TextStyle(
                            fontSize: 14.5,
                            fontWeight: FontWeight.w600,
                            color: Colors.white,
                          ),
                        ),
                        if (meta.isNotEmpty)
                          Text(
                            meta,
                            style: TextStyle(fontSize: 11.5, color: Colors.white.withValues(alpha: 0.68)),
                          ),
                      ],
                    ),
                  ),
                  const SizedBox(width: 12),
                  Material(
                    color: Colors.white.withValues(alpha: 0.2),
                    shape: const CircleBorder(),
                    child: InkWell(
                      customBorder: const CircleBorder(),
                      onTap: () => Navigator.of(ctx).pop(),
                      child: const SizedBox(
                        width: 36,
                        height: 36,
                        child: Icon(Icons.close_rounded, color: Colors.white, size: 20),
                      ),
                    ),
                  ),
                ],
              ),
            ),
            // 悬浮毛玻璃胶囊底部操作栏
            Positioned(
              bottom: 24,
              left: 0,
              right: 0,
              child: Center(
                child: Container(
                  padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 6),
                  decoration: BoxDecoration(
                    color: const Color(0xCC1A2622),
                    borderRadius: BorderRadius.circular(30),
                    border: Border.all(color: Colors.white.withValues(alpha: 0.2)),
                  ),
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      _LightboxCapsuleAction(
                        icon: Icons.copy_rounded,
                        label: '复制图片',
                        onTap: () async {
                          final ok = await ref.notifier(realtimeHubProvider).copyMessage(msg);
                          if (ctx.mounted && !ok) {
                            ctx.showSnackBar('复制图片失败');
                          }
                        },
                      ),
                      Container(
                        width: 1,
                        height: 16,
                        margin: const EdgeInsets.symmetric(horizontal: 4),
                        color: Colors.white.withValues(alpha: 0.2),
                      ),
                      _LightboxCapsuleAction(
                        icon: Icons.download_rounded,
                        label: '另存为',
                        onTap: () => unawaited(_saveImage(msg)),
                      ),
                    ],
                  ),
                ),
              ),
            ),
          ],
        ),
      ),
    ));
  }

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final (messages, autoCopy, enterToSend, manualTargetKey) = context.watch(
      realtimeHubProvider.select((s) => (s.messages, s.autoCopy, s.enterToSend, s.manualTargetKey)),
    );
    final targets = _buildTargets(context);
    final activeTarget = _activeTarget(targets, manualTargetKey);
    _currentActiveTarget = activeTarget;

    final allCount = messages.length;
    final textCount = messages.where((m) => m.type == RealtimeType.text).length;
    final imageCount = allCount - textCount;

    final normalCount = messages.where((m) => !m.starred).length;
    final onlyStars = _onlyStars;
    final query = _query;
    final filter = _filter;
    bool visible(RealtimeMessage m) {
      if ((onlyStars && !m.starred) || !m.matches(query)) return false;
      return switch (filter) {
        _RtFilter.all => true,
        _RtFilter.text => m.type == RealtimeType.text,
        _RtFilter.image => m.type == RealtimeType.image,
      };
    }

    final filtered = messages.where(visible).toList();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) ref.notifier(realtimeHubProvider).setMessageFilter(visible);
    });

    if (filtered.length > _lastCount && _lastCount > 0) {
      _scrollToBottom();
    }
    _lastCount = filtered.length;

    final connLabel = activeTarget == null
        ? '未连接设备'
        : '${activeTarget.name} · ${activeTarget.unbound || activeTarget.isRemote ? activeTarget.subtitle : activeTarget.isBt ? '蓝牙已连接' : 'Wi-Fi 已连接'}';
    final connDotColor = activeTarget == null || activeTarget.offline
        ? p.text3
        : (activeTarget.isBt ? p.blue : p.green);

    return Align(
      alignment: Alignment.topCenter,
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: kFerryMaxContentWidth + 56),
        child: Padding(
          padding: const EdgeInsets.fromLTRB(28, 18, 28, 18),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              // ---- 顶部第 1 行：标题 + 连接状态胶囊 + 计数胶囊 ----
              Row(
                crossAxisAlignment: CrossAxisAlignment.center,
                children: [
                  Text(
                    '实时',
                    style: TextStyle(fontSize: 20, fontWeight: FontWeight.w700, color: p.text, height: 1.2),
                  ),
                  const SizedBox(width: 10),
                  Expanded(child: Align(alignment: Alignment.centerLeft, child: Container(
                    padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
                    decoration: BoxDecoration(
                      color: activeTarget == null || activeTarget.offline
                          ? p.fill
                          : (activeTarget.isBt ? p.blueBg : p.greenBg),
                      borderRadius: BorderRadius.circular(20),
                    ),
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        FerryDot(color: connDotColor, size: 6),
                        const SizedBox(width: 6),
                        Flexible(child: ConstrainedBox(
                          constraints: const BoxConstraints(maxWidth: 260),
                          child: Text(
                            connLabel,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(
                              fontSize: 11.5,
                              fontWeight: FontWeight.w600,
                              color: activeTarget == null || activeTarget.offline
                                  ? p.text3
                                  : (activeTarget.isBt ? p.blue : p.green),
                            ),
                          ),
                        )),
                      ],
                    ),
                  ))),
                IconButton(
                  tooltip: '搜索消息', visualDensity: VisualDensity.compact,
                  icon: Icon(_searchOpen ? Icons.close : Icons.search, size: 19, color: p.text2),
                  onPressed: () => setState(() {
                    _searchOpen = !_searchOpen;
                    if (!_searchOpen) _query = '';
                  }),
                ),
                IconButton(
                  tooltip: _onlyStars ? '显示所有消息' : '只看收藏', visualDensity: VisualDensity.compact,
                  icon: Icon(_onlyStars ? Icons.star : Icons.star_border, size: 20, color: _onlyStars ? p.accent : p.text2),
                  onPressed: () => setState(() => _onlyStars = !_onlyStars),
                ),
                const SizedBox(width: 6),
                Container(
                  padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
                    decoration: BoxDecoration(
                      color: p.fill,
                      borderRadius: BorderRadius.circular(20),
                    ),
                    child: Text(
                      '$normalCount / $maxRealtimeEntries',
                      style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w600, color: p.text2),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 10),

              if (_searchOpen)
                Padding(
                  padding: const EdgeInsets.only(bottom: 10),
                  child: TextField(
                    autofocus: true,
                    contextMenuBuilder: realtimeContextMenu,
                    style: TextStyle(color: p.text, fontSize: 14),
                    onChanged: (s) => setState(() => _query = s),
                    decoration: InputDecoration(
                      isDense: true, hintText: '搜索消息、配文、文件名或设备', prefixIcon: const Icon(Icons.search, size: 18),
                      border: OutlineInputBorder(borderRadius: BorderRadius.circular(14)),
                    ),
                  ),
                ),
              // ---- 顶部第 2 行：无边框轻工具条（单一滑动分段筛选 + 自动写入开关 + 悬停变红清空）----
              Row(
                children: [
                  FerrySlidingSegmented<_RtFilter>(
                    values: const [_RtFilter.all, _RtFilter.text, _RtFilter.image],
                    value: _filter,
                    onChanged: (next) => setState(() => _filter = next),
                    trackRadius: 20,
                    pillRadius: 16,
                    pillColor: p.isDark ? const Color(0xFF1A231F) : Colors.white,
                    pillShadow: [
                      BoxShadow(
                        color: Colors.black.withValues(alpha: p.isDark ? 0.28 : 0.06),
                        blurRadius: 4,
                        offset: const Offset(0, 1),
                      ),
                    ],
                    itemBuilder: (_, item, active, hover) {
                      final (label, count) = switch (item) {
                        _RtFilter.all => ('全部', allCount),
                        _RtFilter.text => ('文字', textCount),
                        _RtFilter.image => ('图片', imageCount),
                      };
                      return _FilterChipContent(
                        label: label,
                        count: count,
                        active: active,
                        hover: hover,
                      );
                    },
                  ),
                  const Spacer(),
                  Text('自动写入剪贴板', style: TextStyle(fontSize: 12, color: p.text2)),
                  const SizedBox(width: 4),
                  SizedBox(
                    height: 28,
                    child: FittedBox(
                      fit: BoxFit.contain,
                      child: Switch(
                        value: autoCopy,
                        activeThumbColor: Colors.white,
                        activeTrackColor: p.accent,
                        materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
                        onChanged: (v) async => ref.notifier(realtimeHubProvider).setAutoCopy(v),
                      ),
                    ),
                  ),
                  Container(
                    width: 1,
                    height: 14,
                    margin: const EdgeInsets.symmetric(horizontal: 10),
                    color: p.border,
                  ),
                  _HoverClearButton(
                    enabled: normalCount > 0,
                    onTap: _confirmClear,
                  ),
                ],
              ),
              const SizedBox(height: 10),

              // ---- 对话流 ----
              Expanded(
                child: filtered.isEmpty
                    ? Center(
                        child: Column(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Icon(Icons.chat_bubble_outline_rounded, size: 36, color: p.text3),
                            const SizedBox(height: 10),
                            Text(
                              _query.trim().isNotEmpty ? '没有匹配的消息' : _onlyStars ? '没有符合条件的收藏' : switch (_filter) {
                            _RtFilter.all => '还没有实时消息',
                                _RtFilter.text => '还没有文字记录',
                                _RtFilter.image => '还没有图片记录',
                              },
                              style: TextStyle(fontSize: 14.5, fontWeight: FontWeight.w600, color: p.text2),
                            ),
                            const SizedBox(height: 4),
                            Text('在下方输入文字、按 Ctrl+V 粘贴截图，或点「图片」发送', style: TextStyle(fontSize: 12, color: p.text3)),
                          ],
                        ),
                      )
                    : ListView.builder(
                        controller: _scroll,
                        reverse: true,
                        padding: const EdgeInsets.only(top: 4, bottom: 12),
                        itemCount: filtered.length,
                        itemBuilder: (ctx, i) {
                          final origIdx = filtered.length - 1 - i;
                          final msg = filtered[origIdx];
                          final showHeader = _startsNewGroup(filtered, origIdx);
                          return Padding(
                            key: ValueKey(msg.id),
                            padding: EdgeInsets.only(top: origIdx == 0 ? 0 : (showHeader ? 15 : 7)),
                            child: RepaintBoundary(
                              child: _RealtimeBubble(
                                msg: msg,
                                showHeader: showHeader,
                                expanded: _expanded.contains(msg.id),
                                onToggleExpand: () => setState(() {
                                  if (!_expanded.add(msg.id)) _expanded.remove(msg.id);
                                }),
                                onCopy: ({bool showToast = true}) async {
                                  final ok = await ref.notifier(realtimeHubProvider).copyMessage(msg);
                                  if (showToast && ctx.mounted) {
                                    ctx.showSnackBar(
                                      ok ? (msg.type == RealtimeType.image ? '已复制图片到剪贴板' : '已复制到剪贴板') : '复制失败',
                                    );
                                  }
                                  return ok;
                                },
                                onSave: () async {
                                  if (msg.type == RealtimeType.image) {
                                    await _saveImage(msg);
                                  } else {
                                    await _saveMarkdown(msg.text);
                                  }
                                },
                                onOpenUrl: () async {
                                  final uri = Uri.tryParse(msg.text.trim());
                                  if (uri != null) {
                                    await launchUrl(uri, mode: LaunchMode.externalApplication);
                                  }
                                },
                                onResend: () async => _resend(msg, activeTarget),
                                onErrorTap: () => unawaited(_showErrorDialog(msg, activeTarget)),
                                onStar: () async => ref.notifier(realtimeHubProvider).toggleStar(msg.id),
                          onDelete: () async => ref.notifier(realtimeHubProvider).deleteMessage(msg.id),
                                onPreviewImage: () => _openLightbox(msg),
                              ),
                            ),
                          );
                        },
                      ),
              ),
              const SizedBox(height: 8),

              // ---- 底部一体化输入胶囊（radius 16，无横分割线，聚焦态局部刷新不重建消息流）----
              ValueListenableBuilder<bool>(
                valueListenable: _inputFocused,
                builder: (context, focused, child) => AnimatedContainer(
                  duration: FerryThemeFrame.inkDuration(context, 160),
                  padding: const EdgeInsets.fromLTRB(14, 8, 12, 10),
                  decoration: BoxDecoration(
                    color: p.isDark ? const Color(0xFF1A231F) : Colors.white,
                    borderRadius: BorderRadius.circular(16),
                    border: Border.all(
                      color: focused ? p.accent.withValues(alpha: 0.72) : p.border,
                      width: focused ? 1.4 : 1,
                    ),
                    boxShadow: [
                      if (focused)
                        BoxShadow(
                          color: p.accentSoft.withValues(alpha: p.isDark ? 0.5 : 0.85),
                          blurRadius: 14,
                          spreadRadius: 1,
                        )
                      else
                        BoxShadow(
                          color: Colors.black.withValues(alpha: p.isDark ? 0.24 : 0.04),
                          blurRadius: 10,
                          offset: const Offset(0, 2),
                        ),
                    ],
                  ),
                  child: child,
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    if (_draftImg != null) ...[
                      Padding(
                        padding: const EdgeInsets.only(top: 2, bottom: 4),
                        child: Wrap(
                          children: [
                            Container(
                              padding: const EdgeInsets.all(6),
                              decoration: BoxDecoration(
                                color: p.fill,
                                borderRadius: BorderRadius.circular(12),
                                border: Border.all(color: p.border),
                              ),
                              child: Row(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  ClipRRect(
                                    borderRadius: BorderRadius.circular(8),
                                    child: Image.file(
                                      _draftImg!.file,
                                      width: 42,
                                      height: 42,
                                      cacheWidth: 96,
                                      fit: BoxFit.cover,
                                    ),
                                  ),
                                  const SizedBox(width: 10),
                                  ConstrainedBox(
                                    constraints: const BoxConstraints(maxWidth: 220),
                                    child: Column(
                                      crossAxisAlignment: CrossAxisAlignment.start,
                                      children: [
                                        Text(_draftImg!.name, maxLines: 1, overflow: TextOverflow.ellipsis, style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: p.text)),
                                        Text(humanSize(BigInt.from(_draftImg!.size)), style: TextStyle(fontSize: 11, color: p.text3)),
                                      ],
                                    ),
                                  ),
                                  const SizedBox(width: 6),
                                  IconButton(
                                    tooltip: '移除图片',
                                    icon: Icon(Icons.close_rounded, size: 16, color: p.text2),
                                    visualDensity: VisualDensity.compact,
                                    onPressed: () => _replaceDraftImage(null),
                                  ),
                                ],
                              ),
                            ),
                          ],
                        ),
                      ),
                      if (activeTarget?.isBt == true && _draftImg!.size > btImageSlowHintBytes) ...[
                        const SizedBox(height: 4),
                        Container(
                          padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 5),
                          decoration: BoxDecoration(
                            color: p.isDark ? const Color(0x29FBBF24) : const Color(0xFFFDF1DF),
                            borderRadius: BorderRadius.circular(8),
                          ),
                          child: Text(
                            '当前走蓝牙通道，图片较大传输会较慢，建议切回 Wi-Fi',
                            style: TextStyle(fontSize: 11.5, color: p.isDark ? const Color(0xFFFBBF24) : const Color(0xFFB86E18)),
                          ),
                        ),
                        const SizedBox(height: 4),
                      ],
                    ],
                    Actions(
                      actions: {
                        PasteTextIntent: _SmartPasteAction(controller: _input, onPaste: _handlePaste),
                      },
                      child: ConstrainedBox(
                        constraints: const BoxConstraints(minHeight: 46),
                        child: Align(
                          alignment: Alignment.centerLeft,
                          child: TextField(
                            controller: _input,
                            undoController: _inputUndo,
                            contextMenuBuilder: defaultTargetPlatform == TargetPlatform.windows
                                ? (context, state) => realtimeComposerMenu(
                                    context,
                                    state,
                                    undo: _inputUndo,
                                    hasImage: widget.hasClipboardImage(),
                                    onPaste: () => unawaited(_handlePaste(_input)),
                                  )
                                : realtimeContextMenu,
                            focusNode: _inputFocus,
                            minLines: 1,
                            maxLines: 5,
                            textAlignVertical: TextAlignVertical.center,
                            style: TextStyle(fontSize: 14, color: p.text, height: 1.48),
                            cursorColor: p.accent,
                            decoration: InputDecoration(
                              filled: false,
                              fillColor: Colors.transparent,
                              hoverColor: Colors.transparent,
                              isCollapsed: true,
                              border: InputBorder.none,
                              enabledBorder: InputBorder.none,
                              focusedBorder: InputBorder.none,
                              disabledBorder: InputBorder.none,
                              errorBorder: InputBorder.none,
                              focusedErrorBorder: InputBorder.none,
                              hintText: enterToSend
                                  ? '输入要发到手机的文字，按 Enter 发送（Shift+Enter 换行），或 Ctrl+V 粘贴截图…'
                                  : '输入要发到手机的文字，或直接 Ctrl+V 粘贴文字 / 截图…',
                              hintStyle: TextStyle(fontSize: 13.5, color: p.text3, height: 1.48),
                              contentPadding: const EdgeInsets.symmetric(horizontal: 2, vertical: 10),
                            ),
                          ),
                        ),
                      ),
                    ),
                    const SizedBox(height: 6),
                    Wrap(
                      crossAxisAlignment: WrapCrossAlignment.center,
                      runSpacing: 6,
                      alignment: WrapAlignment.spaceBetween,
                      children: [
                        _ComposerToolButton(
                          icon: Icons.content_paste_rounded,
                          label: '剪贴板',
                          onTap: _readSystemClipboard,
                        ),
                        const SizedBox(width: 4),
                        _ComposerToolButton(
                          icon: Icons.image_outlined,
                          label: '图片',
                          onTap: _pickImageFile,
                        ),
                        const SizedBox(width: 6),
                        _EnterSendToggle(
                          checked: enterToSend,
                          onToggle: () => unawaited(ref.notifier(realtimeHubProvider).setEnterToSend(!enterToSend)),
                        ),
                        IconButton(
                    icon: const Icon(Icons.schedule, size: 19), visualDensity: VisualDensity.compact,
                    tooltip: '待发送',
                    onPressed: _sending ? null : _openQueue,
                  ),
                        if (targets.isEmpty)
                          Container(
                            height: 34,
                            padding: const EdgeInsets.symmetric(horizontal: 12),
                            alignment: Alignment.center,
                            decoration: BoxDecoration(
                              color: p.fill,
                              borderRadius: BorderRadius.circular(20),
                              border: Border.all(color: p.border),
                            ),
                            child: Text('暂无在线设备', style: TextStyle(fontSize: 12, color: p.text3)),
                          )
                        else
                          _TargetPickerButton(
                            targets: targets,
                            selected: activeTarget!,
                            onSelected: (t) => ref.notifier(realtimeHubProvider).setManualTargetKey(t.key),
                          ),
                        const SizedBox(width: 8),
                        _SendPrimaryButton(
                          sending: _sending,
                          enabled: !_sending && activeTarget?.unbound != true,
                          offline: activeTarget == null || activeTarget.offline,
                          enterToSend: enterToSend,
                          onTap: () => unawaited(_sendCurrent(activeTarget)),
                        ),
                      ],
                    ),
                  ],
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

/// 自定义 Forest Sage 发送目标悬浮选择器（取代原生 DropdownButton 的灰色矩形菜单）。
class _TargetPickerButton extends StatefulWidget {
  final List<_RtTarget> targets;
  final _RtTarget selected;
  final ValueChanged<_RtTarget> onSelected;

  const _TargetPickerButton({
    required this.targets,
    required this.selected,
    required this.onSelected,
  });

  @override
  State<_TargetPickerButton> createState() => _TargetPickerButtonState();
}

class _TargetPickerButtonState extends State<_TargetPickerButton> {
  final _link = LayerLink();
  final _overlayCtrl = OverlayPortalController();
  bool _open = false;

  void _toggle() {
    if (_open) {
      _close();
    } else {
      setState(() => _open = true);
      _overlayCtrl.show();
    }
  }

  void _close() {
    if (!_open) return;
    _overlayCtrl.hide();
    setState(() => _open = false);
  }

  @override
  void dispose() {
    if (_overlayCtrl.isShowing) {
      _overlayCtrl.hide();
    }
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final sel = widget.selected;
    final tagColor = sel.offline
        ? p.text2
        : sel.isBt
        ? p.blue
        : p.green;
    final tagBg = sel.offline
        ? p.fill
        : sel.isBt
        ? p.blueBg
        : p.greenBg;

    return CompositedTransformTarget(
      link: _link,
      child: OverlayPortal(
        controller: _overlayCtrl,
        overlayChildBuilder: (ctx) => Stack(
          children: [
            Positioned.fill(
              child: GestureDetector(
                behavior: HitTestBehavior.translucent,
                onTap: _close,
              ),
            ),
            CompositedTransformFollower(
              link: _link,
              targetAnchor: Alignment.topRight,
              followerAnchor: Alignment.bottomRight,
              offset: const Offset(0, -10),
              child: TweenAnimationBuilder<double>(
                tween: Tween(begin: 0, end: 1),
                duration: const Duration(milliseconds: 140),
                curve: Curves.easeOutCubic,
                builder: (_, v, child) => Opacity(
                  opacity: v,
                  child: Transform.translate(
                    offset: Offset(0, (1 - v) * 6),
                    child: child,
                  ),
                ),
                child: Material(
                  color: Colors.transparent,
                  child: Container(
                    width: 288,
                    constraints: BoxConstraints(maxHeight: MediaQuery.sizeOf(context).height * 0.55),
                    padding: const EdgeInsets.fromLTRB(8, 10, 8, 8),
                    decoration: BoxDecoration(
                      color: p.card,
                      borderRadius: BorderRadius.circular(16),
                      border: Border.all(color: p.border),
                      boxShadow: [
                        BoxShadow(
                          color: Colors.black.withValues(alpha: p.isDark ? 0.48 : 0.16),
                          blurRadius: 28,
                          offset: const Offset(0, 10),
                        ),
                      ],
                    ),
                    child: SingleChildScrollView(
                      primary: false,
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          Padding(
                            padding: const EdgeInsets.fromLTRB(10, 0, 10, 8),
                            child: Row(
                              children: [
                                Text(
                                  '选择发送目标',
                                  style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w700, color: p.text3),
                                ),
                                const Spacer(),
                                Text(
                                  '${widget.targets.where((target) => !target.offline).length} 个在线',
                                  style: TextStyle(fontSize: 11, color: p.text3),
                                ),
                              ],
                            ),
                          ),
                          for (var i = 0; i < widget.targets.length; i++) ...[
                            if (i > 0) const SizedBox(height: 4),
                            _TargetPopoverRow(
                              target: widget.targets[i],
                              selected: widget.targets[i].key == sel.key,
                              onTap: () {
                                final chosen = widget.targets[i];
                                _close();
                                widget.onSelected(chosen);
                              },
                            ),
                          ],
                        ],
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ],
        ),
        child: FerryHover(
          onTap: _toggle,
          cursor: SystemMouseCursors.click,
          builder: (_, hover) => AnimatedContainer(
            duration: FerryThemeFrame.inkDuration(context, 140),
            height: 34,
            padding: const EdgeInsets.fromLTRB(10, 0, 8, 0),
            decoration: BoxDecoration(
              color: _open ? p.accentSoft.withValues(alpha: p.isDark ? 0.35 : 0.65) : (hover ? p.accentSoft.withValues(alpha: 0.45) : p.fill),
              borderRadius: BorderRadius.circular(20),
              border: Border.all(
                color: _open ? p.accent.withValues(alpha: 0.6) : p.border,
              ),
            ),
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                FerryDot(color: tagColor, size: 7),
                const SizedBox(width: 7),
                Flexible(
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 160),
                    child: Text(
                      sel.name,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w600, color: p.text),
                    ),
                  ),
                ),
                const SizedBox(width: 6),
                Container(
                  padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 1.5),
                  decoration: BoxDecoration(
                    color: tagBg,
                    borderRadius: BorderRadius.circular(10),
                  ),
                  child: Text(
                    sel.tag,
                    style: TextStyle(fontSize: 10.5, fontWeight: FontWeight.w700, color: tagColor),
                  ),
                ),
                const SizedBox(width: 3),
                AnimatedRotation(
                  turns: _open ? 0.5 : 0,
                  duration: const Duration(milliseconds: 160),
                  child: Icon(Icons.keyboard_arrow_up_rounded, size: 17, color: p.text2),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class _TargetPopoverRow extends StatelessWidget {
  final _RtTarget target;
  final bool selected;
  final VoidCallback onTap;

  const _TargetPopoverRow({
    required this.target,
    required this.selected,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final accent = target.offline ? p.text2 : target.isBt ? p.blue : p.green;
    final accentBg = target.offline ? p.fill : target.isBt ? p.blueBg : p.greenBg;

    return FerryHover(
      selected: selected,
      focusRadius: 12,
      onTap: onTap,
      cursor: SystemMouseCursors.click,
      builder: (_, hover) => Container(
        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
        decoration: BoxDecoration(
          color: selected ? p.accentSoft : (hover ? p.fill : p.fill.withValues(alpha: 0)),
          borderRadius: BorderRadius.circular(12),
          border: Border.all(
            color: selected ? p.accent.withValues(alpha: 0.25) : p.accent.withValues(alpha: 0),
          ),
        ),
        child: Row(
          children: [
            Container(
              width: 34,
              height: 34,
              decoration: BoxDecoration(
                color: selected ? p.card : accentBg,
                borderRadius: BorderRadius.circular(10),
              ),
              child: Icon(
                target.isRemote ? Icons.devices_rounded : target.isBt ? Icons.bluetooth_rounded : Icons.wifi_rounded,
                size: 18,
                color: accent,
              ),
            ),
            const SizedBox(width: 10),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    target.name,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(
                      fontSize: 13,
                      fontWeight: FontWeight.w700,
                      color: selected ? p.onAccentSoft : p.text,
                    ),
                  ),
                  const SizedBox(height: 1),
                  Text(
                    target.subtitle,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 11, color: p.text3),
                  ),
                ],
              ),
            ),
            if (selected) ...[
              const SizedBox(width: 6),
              Icon(Icons.check_rounded, size: 17, color: p.accent),
            ],
          ],
        ),
      ),
    );
  }
}

bool _startsNewGroup(List<RealtimeMessage> list, int index) {
  if (index == 0) return true;
  final prev = list[index - 1];
  final cur = list[index];
  if (prev.direction != cur.direction) return true;
  if (prev.peerAlias != cur.peerAlias) return true;
  if (prev.channel != cur.channel) return true;
  return cur.timestamp.difference(prev.timestamp).abs().inMilliseconds > 60 * 1000;
}

class _FilterChipContent extends StatelessWidget {
  final String label;
  final int count;
  final bool active;
  final bool hover;

  const _FilterChipContent({
    required this.label,
    required this.count,
    required this.active,
    required this.hover,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: 11, vertical: 4),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          AnimatedDefaultTextStyle(
            duration: FerryThemeFrame.inkDuration(context, 160),
            curve: Curves.easeOutCubic,
            style: TextStyle(
              fontFamily: Theme.of(context).textTheme.bodyMedium?.fontFamily,
              fontSize: 12,
              fontWeight: active ? FontWeight.w700 : FontWeight.w500,
              color: active ? p.text : (hover ? p.text : p.text2),
            ),
            child: Text(label),
          ),
          const SizedBox(width: 4),
          AnimatedDefaultTextStyle(
            duration: FerryThemeFrame.inkDuration(context, 160),
            curve: Curves.easeOutCubic,
            style: TextStyle(
              fontFamily: Theme.of(context).textTheme.bodyMedium?.fontFamily,
              fontSize: 11,
              fontWeight: FontWeight.w600,
              color: active ? p.onAccentSoft : p.text3,
            ),
            child: Text('$count'),
          ),
        ],
      ),
    );
  }
}

class _HoverClearButton extends StatelessWidget {
  final bool enabled;
  final VoidCallback onTap;

  const _HoverClearButton({required this.enabled, required this.onTap});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    if (!enabled) {
      return Padding(
        padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
        child: Text('清空', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w500, color: p.text3.withValues(alpha: 0.55))),
      );
    }
    return FerryHover(
      onTap: onTap,
      cursor: SystemMouseCursors.click,
      builder: (_, hover) => AnimatedContainer(
        duration: FerryThemeFrame.inkDuration(context, 130),
        padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 4),
        decoration: BoxDecoration(
          color: hover ? p.redBg : p.redBg.withValues(alpha: 0),
          borderRadius: BorderRadius.circular(8),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(Icons.delete_outline_rounded, size: 14, color: hover ? p.red : p.text3),
            const SizedBox(width: 3),
            Text(
              '清空',
              style: TextStyle(
                fontSize: 12,
                fontWeight: FontWeight.w600,
                color: hover ? p.red : p.text3,
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _ComposerToolButton extends StatelessWidget {
  final IconData icon;
  final String label;
  final VoidCallback onTap;

  const _ComposerToolButton({
    required this.icon,
    required this.label,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return FerryHover(
      onTap: onTap,
      cursor: SystemMouseCursors.click,
      builder: (_, hover) => AnimatedContainer(
        duration: FerryThemeFrame.inkDuration(context, 130),
        height: 32,
        padding: const EdgeInsets.symmetric(horizontal: 10),
        decoration: BoxDecoration(
          color: hover ? p.fill : p.fill.withValues(alpha: 0),
          borderRadius: BorderRadius.circular(10),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(icon, size: 15.5, color: hover ? p.text : p.text2),
            const SizedBox(width: 5),
            Text(
              label,
              style: TextStyle(
                fontSize: 12.5,
                fontWeight: FontWeight.w600,
                color: hover ? p.text : p.text2,
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _EnterSendToggle extends StatelessWidget {
  final bool checked;
  final VoidCallback onToggle;

  const _EnterSendToggle({required this.checked, required this.onToggle});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return FerryHover(
      onTap: onToggle,
      cursor: SystemMouseCursors.click,
      builder: (_, hover) => AnimatedContainer(
        duration: FerryThemeFrame.inkDuration(context, 140),
        height: 30,
        padding: const EdgeInsets.symmetric(horizontal: 9),
        decoration: BoxDecoration(
          color: checked
              ? p.accentSoft.withValues(alpha: p.isDark ? 0.55 : 0.8)
              : (hover ? p.fill : p.fill.withValues(alpha: 0)),
          borderRadius: BorderRadius.circular(9),
          border: Border.all(
            color: checked ? p.accent.withValues(alpha: 0.45) : p.border.withValues(alpha: hover ? 1 : 0),
          ),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Container(
              width: 14,
              height: 14,
              decoration: BoxDecoration(
                color: checked ? p.accent : p.accent.withValues(alpha: 0),
                borderRadius: BorderRadius.circular(4),
                border: Border.all(
                  color: checked ? p.accent : p.text3.withValues(alpha: 0.7),
                  width: 1.4,
                ),
              ),
              child: checked ? const Icon(Icons.check_rounded, size: 11, color: Colors.white) : null,
            ),
            const SizedBox(width: 6),
            Text(
              'Enter 发送',
              style: TextStyle(
                fontSize: 12,
                fontWeight: checked ? FontWeight.w600 : FontWeight.w500,
                color: checked ? p.onAccentSoft : p.text2,
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _SendPrimaryButton extends StatelessWidget {
  final bool offline;
  final bool sending;
  final bool enabled;
  final bool enterToSend;
  final VoidCallback onTap;

  const _SendPrimaryButton({
    required this.offline,
    required this.sending,
    required this.enabled,
    required this.enterToSend,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return FerryHover(
      onTap: enabled ? onTap : null,
      cursor: enabled ? SystemMouseCursors.click : SystemMouseCursors.basic,
      builder: (_, hover) => AnimatedContainer(
        duration: FerryThemeFrame.inkDuration(context, 130),
        height: 34,
        padding: const EdgeInsets.symmetric(horizontal: 13),
        decoration: BoxDecoration(
          color: !enabled
              ? p.fill
              : (hover ? p.accentHover : p.accent),
          borderRadius: BorderRadius.circular(11),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Text(
              sending ? '发送中…' : !enabled ? '请重选' : offline ? '暂存' : '发送',
              style: TextStyle(
                fontSize: 12.5,
                fontWeight: FontWeight.w700,
                color: enabled ? Colors.white : p.text3,
              ),
            ),
            if (!sending) ...[
              const SizedBox(width: 6),
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 4, vertical: 1),
                decoration: BoxDecoration(
                  color: enabled ? Colors.white.withValues(alpha: 0.18) : p.border,
                  borderRadius: BorderRadius.circular(5),
                ),
                child: Text(
                  enterToSend ? '↵' : 'Ctrl+↵',
                  style: TextStyle(
                    fontSize: 10,
                    fontWeight: FontWeight.w600,
                    color: enabled ? Colors.white.withValues(alpha: 0.92) : p.text3,
                  ),
                ),
              ),
            ],
          ],
        ),
      ),
    );
  }
}

class _LightboxCapsuleAction extends StatelessWidget {
  final IconData icon;
  final String label;
  final VoidCallback onTap;

  const _LightboxCapsuleAction({
    required this.icon,
    required this.label,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    return InkWell(
      onTap: onTap,
      borderRadius: BorderRadius.circular(24),
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 7),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(icon, size: 15, color: Colors.white),
            const SizedBox(width: 6),
            Text(label, style: const TextStyle(fontSize: 12.5, fontWeight: FontWeight.w500, color: Colors.white)),
          ],
        ),
      ),
    );
  }
}

class _RealtimeBubble extends StatefulWidget {
  final RealtimeMessage msg;
  final bool showHeader;
  final bool expanded;
  final VoidCallback onToggleExpand;
  final Future<bool> Function({bool showToast}) onCopy;
  final VoidCallback onSave;
  final VoidCallback onOpenUrl;
  final VoidCallback onStar;
  final VoidCallback onResend;
  final VoidCallback onErrorTap;
  final VoidCallback onDelete;
  final VoidCallback onPreviewImage;

  const _RealtimeBubble({
    required this.msg,
    required this.showHeader,
    required this.expanded,
    required this.onToggleExpand,
    required this.onCopy,
    required this.onSave,
    required this.onOpenUrl,
    required this.onStar,
    required this.onResend,
    required this.onErrorTap,
    required this.onDelete,
    required this.onPreviewImage,
  });

  @override
  State<_RealtimeBubble> createState() => _RealtimeBubbleState();
}

class _RealtimeBubbleState extends State<_RealtimeBubble> {
  bool _hovered = false;
  bool _copied = false;
  Timer? _copiedTimer;

  @override
  void dispose() {
    _copiedTimer?.cancel();
    super.dispose();
  }

  Future<void> _triggerCopy() async {
    final ok = await widget.onCopy(showToast: true);
    if (!ok || !mounted) return;
    _copiedTimer?.cancel();
    setState(() => _copied = true);
    _copiedTimer = Timer(const Duration(milliseconds: 1400), () {
      if (mounted) setState(() => _copied = false);
    });
  }

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final msg = widget.msg;
    final isMe = msg.direction == RealtimeDirection.outgoing;
    final isBt = msg.channel == '蓝牙';
    final isUrl = msg.type == RealtimeType.text && isHttpUrl(msg.text);
    final isLongText = msg.type == RealtimeType.text && (msg.text.split('\n').length > 6 || msg.text.length > 220);

    // 严格对齐主题气泡色：对方纯白 / 深灰，本机浅森绿 / 深森绿
    final bg = isMe
        ? (p.isDark ? const Color(0xFF17372B) : const Color(0xFFE3F2EB))
        : (p.isDark ? const Color(0xFF1A231F) : Colors.white);
    final bd = (isMe && msg.failed)
        ? p.red.withValues(alpha: 0.6)
        : (isMe
            ? (p.isDark ? const Color(0x4738A881) : const Color(0x261D6A52))
            : p.border);
    final localTime = msg.timestamp.toLocal();
    String two(int n) => n.toString().padLeft(2, '0');
    final timeStr = '${two(localTime.hour)}:${two(localTime.minute)}';

    final copyPill = _CopyPillButton(
      copied: _copied,
      onTap: () => unawaited(_triggerCopy()),
    );

    final hoverBar = AnimatedOpacity(
      opacity: _hovered ? 1 : 0,
      duration: const Duration(milliseconds: 150),
      curve: Curves.easeOut,
      child: IgnorePointer(
        ignoring: !_hovered,
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            if (isUrl)
              _HoverIconAct(
                icon: Icons.open_in_new_rounded,
                label: '打开',
                onTap: widget.onOpenUrl,
              ),
            _HoverIconAct(
              icon: msg.type == RealtimeType.image ? Icons.download_rounded : Icons.note_add_outlined,
              label: msg.type == RealtimeType.image ? '存图' : '存.md',
              onTap: widget.onSave,
            ),
            _HoverIconAct(
              icon: Icons.refresh_rounded,
              onTap: widget.onResend,
            ),
              _HoverIconAct(icon: msg.starred ? Icons.star : Icons.star_border, onTap: widget.onStar),
              _HoverDeleteAct(onTap: widget.onDelete),
          ],
        ),
      ),
    );

    final bubbleWidget = Flexible(
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 500),
        child: GestureDetector(
          onDoubleTap: msg.type == RealtimeType.text ? () => unawaited(_triggerCopy()) : null,
          child: Container(
            padding: msg.type == RealtimeType.image && msg.text.isEmpty
                ? const EdgeInsets.all(6)
                : const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
            decoration: BoxDecoration(
              color: bg,
              border: Border.all(color: bd),
              borderRadius: BorderRadius.only(
                topLeft: Radius.circular(isMe ? 15 : (widget.showHeader ? 5 : 15)),
                topRight: Radius.circular(isMe ? (widget.showHeader ? 5 : 15) : 15),
                bottomLeft: const Radius.circular(15),
                bottomRight: const Radius.circular(15),
              ),
              boxShadow: [
                if (!isMe && !p.isDark)
                  BoxShadow(
                    color: Colors.black.withValues(alpha: 0.03),
                    blurRadius: 6,
                    offset: const Offset(0, 1),
                  ),
              ],
            ),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                if (msg.type == RealtimeType.image && msg.imagePath != null) ...[
                  MouseRegion(
                    cursor: SystemMouseCursors.click,
                    child: GestureDetector(
                      onTap: widget.onPreviewImage,
                      child: ClipRRect(
                        borderRadius: BorderRadius.circular(10),
                        child: Container(
                          color: p.fill,
                          constraints: const BoxConstraints(maxWidth: 260, maxHeight: 280),
                          child: () {
                            final bounds = _thumbnailDecodeBounds(msg.imageDims);
                            return RepaintBoundary(
                              child: Image.file(
                                File(msg.imagePath!),
                                cacheWidth: bounds.cacheWidth,
                                cacheHeight: bounds.cacheHeight,
                                fit: BoxFit.contain,
                                errorBuilder: (_, _, _) => Container(
                                  width: 180,
                                  height: 100,
                                  color: p.fill,
                                  alignment: Alignment.center,
                                  child: Text('图片文件已丢失', style: TextStyle(fontSize: 12, color: p.text3)),
                                ),
                              ),
                            );
                          }(),
                        ),
                      ),
                    ),
                  ),
                  if (msg.text.isNotEmpty) ...[
                    const SizedBox(height: 8),
                    Padding(
                      padding: const EdgeInsets.symmetric(horizontal: 4),
                      child: _MessageTextContent(
                        text: msg.text,
                        isUrl: false,
                        expanded: true,
                        onOpenUrl: widget.onOpenUrl,
                      ),
                    ),
                  ],
                ] else ...[
                  _MessageTextContent(
                    text: msg.text,
                    isUrl: isUrl,
                    expanded: !isLongText || widget.expanded,
                    onOpenUrl: widget.onOpenUrl,
                  ),
                  if (isLongText)
                    Padding(
                      padding: const EdgeInsets.only(top: 5),
                      child: InkWell(
                        onTap: widget.onToggleExpand,
                        borderRadius: BorderRadius.circular(6),
                        child: Text(
                          widget.expanded ? '收起' : '展开全文',
                          style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w600, color: p.accent),
                        ),
                      ),
                    ),
                ],
              ],
            ),
          ),
        ),
      ),
    );

    final failBadge = (isMe && msg.failed)
        ? Padding(
            padding: const EdgeInsets.only(right: 6, bottom: 2),
            child: Tooltip(
              message: msg.errorMessage?.isNotEmpty == true ? '发送失败：${msg.errorMessage}' : '发送失败，点击查看原因',
              child: InkWell(
                onTap: widget.onErrorTap,
                customBorder: const CircleBorder(),
                child: Container(
                  width: 22,
                  height: 22,
                  decoration: BoxDecoration(color: p.red, shape: BoxShape.circle),
                  alignment: Alignment.center,
                  child: const Icon(Icons.priority_high_rounded, size: 14, color: Colors.white),
                ),
              ),
            ),
          )
        : const SizedBox.shrink();

    return MouseRegion(
      onEnter: (_) => setState(() => _hovered = true),
      onExit: (_) => setState(() => _hovered = false),
      child: Column(
        crossAxisAlignment: isMe ? CrossAxisAlignment.end : CrossAxisAlignment.start,
        children: [
          if (widget.showHeader || msg.starred)
            Padding(
              padding: const EdgeInsets.fromLTRB(4, 0, 4, 5),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Flexible(
                    child: Text(isMe ? '我 → ${msg.peerAlias}' : msg.peerAlias, maxLines: 1, overflow: TextOverflow.ellipsis,
                      style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w600, color: p.text2)),
                  ),
                  const SizedBox(width: 6),
                  Container(
                    padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 1.5),
                    decoration: BoxDecoration(
                      color: isBt ? p.blueBg : p.greenBg,
                      borderRadius: BorderRadius.circular(10),
                    ),
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        FerryDot(color: isBt ? p.blue : p.green, size: 5),
                        const SizedBox(width: 4),
                        Text(
                          msg.channel == 'Wi-Fi' ? '局域网' : msg.channel,
                          style: TextStyle(fontSize: 10.5, fontWeight: FontWeight.w600, color: isBt ? p.blue : p.green),
                        ),
                      ],
                    ),
                  ),
                  const SizedBox(width: 6),
                  if (msg.starred) Icon(Icons.star, color: p.accent, size: 16),
                  Text(timeStr, style: TextStyle(fontSize: 11, color: p.text3)),
                ],
              ),
            ),
          Row(
            mainAxisAlignment: isMe ? MainAxisAlignment.end : MainAxisAlignment.start,
            crossAxisAlignment: CrossAxisAlignment.end,
            children: isMe
                ? [
                    hoverBar,
                    const SizedBox(width: 6),
                    copyPill,
                    const SizedBox(width: 6),
                    failBadge,
                    bubbleWidget,
                  ]
                : [
                    bubbleWidget,
                    const SizedBox(width: 6),
                    copyPill,
                    const SizedBox(width: 6),
                    hoverBar,
                  ],
          ),
        ],
      ),
    );
  }
}

class _MessageTextContent extends StatelessWidget {
  final String text;
  final bool isUrl;
  final bool expanded;
  final VoidCallback onOpenUrl;

  const _MessageTextContent({
    required this.text,
    required this.isUrl,
    required this.expanded,
    required this.onOpenUrl,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    if (isUrl) {
      return SelectionArea(
        child: InkWell(
          onTap: onOpenUrl,
          child: Text(
            text,
            maxLines: expanded ? null : 6,
            overflow: expanded ? TextOverflow.visible : TextOverflow.ellipsis,
            style: TextStyle(
              fontSize: 14.5,
              fontWeight: FontWeight.w500,
              color: p.accent,
              decoration: TextDecoration.underline,
              decorationColor: p.accent.withValues(alpha: 0.45),
              height: 1.5,
            ),
          ),
        ),
      );
    }

    // 识别三反引号代码块 ```...``` 并用等宽字体渲染
    if (text.contains('```')) {
      final parts = text.split('```');
      return SelectionArea(
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisSize: MainAxisSize.min,
          children: [
            for (var i = 0; i < parts.length; i++)
              if (parts[i].trim().isNotEmpty)
                i.isOdd
                    ? Container(
                        margin: const EdgeInsets.symmetric(vertical: 4),
                        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 7),
                        decoration: BoxDecoration(
                          color: p.isDark ? const Color(0xFF101714) : const Color(0xFFEDF3F0),
                          borderRadius: BorderRadius.circular(8),
                          border: Border.all(color: p.border),
                        ),
                        child: Text(
                          parts[i].replaceFirst(_fenceLangRe, '').trimRight(),
                          style: TextStyle(
                            fontFamily: 'Consolas',
                            fontFamilyFallback: const ['Cascadia Mono', 'monospace'],
                            fontSize: 12.8,
                            color: p.text,
                            height: 1.48,
                          ),
                        ),
                      )
                    : Text(
                        parts[i].trim(),
                        style: TextStyle(fontSize: 14.5, fontWeight: FontWeight.w500, color: p.text, height: 1.5),
                      ),
          ],
        ),
      );
    }

    // 识别行内 `code`
    if (text.contains('`')) {
      final spans = <InlineSpan>[];
      var cursor = 0;
      for (final m in _inlineCodeRe.allMatches(text)) {
        if (m.start > cursor) {
          spans.add(TextSpan(text: text.substring(cursor, m.start)));
        }
        spans.add(TextSpan(
          text: m.group(1),
          style: TextStyle(
            fontFamily: 'Consolas',
            fontFamilyFallback: const ['Cascadia Mono', 'monospace'],
            fontSize: 13,
            backgroundColor: p.isDark ? const Color(0x33FFFFFF) : const Color(0x14132820),
          ),
        ));
        cursor = m.end;
      }
      if (cursor < text.length) {
        spans.add(TextSpan(text: text.substring(cursor)));
      }
      return SelectionArea(
        child: Text.rich(
          TextSpan(children: spans),
          maxLines: expanded ? null : 6,
          overflow: expanded ? TextOverflow.visible : TextOverflow.ellipsis,
          style: TextStyle(fontSize: 14.5, fontWeight: FontWeight.w500, color: p.text, height: 1.5),
        ),
      );
    }

    return SelectionArea(
      child: Text(
        text,
        maxLines: expanded ? null : 6,
        overflow: expanded ? TextOverflow.visible : TextOverflow.ellipsis,
        style: TextStyle(
          fontSize: 14.5,
          fontWeight: FontWeight.w500,
          color: p.text,
          height: 1.5,
        ),
      ),
    );
  }
}

class _CopyPillButton extends StatelessWidget {
  final bool copied;
  final VoidCallback onTap;

  const _CopyPillButton({required this.copied, required this.onTap});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return FerryHover(
      onTap: onTap,
      cursor: SystemMouseCursors.click,
      builder: (_, hover) => AnimatedContainer(
        duration: FerryThemeFrame.inkDuration(context, 140),
        height: 28,
        padding: const EdgeInsets.symmetric(horizontal: 9),
        decoration: BoxDecoration(
          color: copied
              ? p.accent
              : (hover ? p.accentSoft : (p.isDark ? const Color(0xFF1A231F) : Colors.white.withValues(alpha: 0.88))),
          borderRadius: BorderRadius.circular(14),
          border: Border.all(
            color: copied
                ? p.accent
                : (hover ? p.accent.withValues(alpha: 0.35) : p.border),
          ),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(
              copied ? Icons.check_rounded : Icons.copy_rounded,
              size: 13.5,
              color: copied ? Colors.white : p.accent,
            ),
            const SizedBox(width: 4),
            Text(
              copied ? '已复制' : '复制',
              style: TextStyle(
                fontSize: 11.5,
                fontWeight: FontWeight.w600,
                color: copied ? Colors.white : (hover ? p.onAccentSoft : p.accent),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _HoverIconAct extends StatelessWidget {
  final IconData icon;
  final String? label;
  final VoidCallback onTap;

  const _HoverIconAct({
    required this.icon,
    required this.onTap,
    this.label,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return FerryHover(
      onTap: onTap,
      cursor: SystemMouseCursors.click,
      builder: (_, hover) => AnimatedContainer(
        duration: FerryThemeFrame.inkDuration(context, 120),
        height: 28,
        padding: EdgeInsets.symmetric(horizontal: label != null ? 8 : 6),
        decoration: BoxDecoration(
          color: hover ? p.fill : p.fill.withValues(alpha: 0),
          borderRadius: BorderRadius.circular(8),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(icon, size: 15, color: hover ? p.text : p.text3),
            if (label != null) ...[
              const SizedBox(width: 3),
              Text(
                label!,
                style: TextStyle(fontSize: 11, fontWeight: FontWeight.w600, color: hover ? p.text : p.text3),
              ),
            ],
          ],
        ),
      ),
    );
  }
}

class _HoverDeleteAct extends StatelessWidget {
  final VoidCallback onTap;

  const _HoverDeleteAct({required this.onTap});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return FerryHover(
      onTap: onTap,
      cursor: SystemMouseCursors.click,
      builder: (_, hover) => AnimatedContainer(
        duration: FerryThemeFrame.inkDuration(context, 120),
        width: 28,
        height: 28,
        decoration: BoxDecoration(
          color: hover ? p.redBg : p.redBg.withValues(alpha: 0),
          borderRadius: BorderRadius.circular(8),
        ),
        alignment: Alignment.center,
        child: Icon(Icons.delete_outline_rounded, size: 15.5, color: hover ? p.red : p.text3),
      ),
    );
  }
}

class _MiniAct extends StatelessWidget {
  final String label;
  final Color color;
  final VoidCallback onTap;

  const _MiniAct({required this.label, required this.color, required this.onTap});

  @override
  Widget build(BuildContext context) {
    return InkWell(
      onTap: onTap,
      borderRadius: BorderRadius.circular(6),
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 5, vertical: 3),
        child: Text(label, style: TextStyle(fontSize: 11, fontWeight: FontWeight.w500, color: color)),
      ),
    );
  }
}

/// 在非「实时」页收到新文字/图片时，右上角浮出的轻量通知条（不抢焦点、不遮挡主界面）。
class RealtimeIncomingToast extends StatelessWidget {
  final RealtimeMessage msg;
  final VoidCallback onCopy;
  final VoidCallback onOpen;
  final VoidCallback onDismiss;

  const RealtimeIncomingToast({
    required this.msg,
    required this.onCopy,
    required this.onOpen,
    required this.onDismiss,
    super.key,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final isBt = msg.channel == '蓝牙';
    final preview = msg.type == RealtimeType.image
        ? (msg.text.isNotEmpty ? '[图片] ${msg.text}' : '[图片] ${msg.imageName ?? "收到一张图片"}')
        : msg.text;

    return Positioned(
      top: 16,
      right: 18,
      child: Material(
        color: Colors.transparent,
        child: Container(
          width: 320,
          padding: const EdgeInsets.fromLTRB(13, 10, 10, 10),
          decoration: BoxDecoration(
            color: p.card,
            borderRadius: BorderRadius.circular(15),
            border: Border.all(color: p.border),
            boxShadow: [
              BoxShadow(
                color: Colors.black.withValues(alpha: p.isDark ? 0.45 : 0.16),
                blurRadius: 24,
                offset: const Offset(0, 8),
              ),
            ],
          ),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                children: [
                  FerryDot(color: isBt ? p.blue : p.green, size: 7),
                  const SizedBox(width: 7),
                  Expanded(
                    child: Text(
                      '来自 ${msg.peerAlias} · ${msg.channel}',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w600, color: p.text2),
                    ),
                  ),
                  InkWell(
                    onTap: onDismiss,
                    child: Icon(Icons.close_rounded, size: 17, color: p.text3),
                  ),
                ],
              ),
              const SizedBox(height: 5),
              Text(
                preview,
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(fontSize: 12.5, color: p.text),
              ),
              const SizedBox(height: 8),
              Row(
                mainAxisAlignment: MainAxisAlignment.end,
                children: [
                  _MiniAct(label: msg.type == RealtimeType.image ? '复制图片' : '复制', color: p.accent, onTap: onCopy),
                  const SizedBox(width: 6),
                  FerryButton(
                    label: '查看实时',
                    compact: true,
                    onTap: () async => onOpen(),
                  ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }
}
