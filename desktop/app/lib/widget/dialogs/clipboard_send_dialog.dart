import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/model/cross_file.dart';
import 'package:localsend_app/provider/bt_provider.dart';
import 'package:localsend_app/provider/favorites_provider.dart';
import 'package:localsend_app/provider/network/nearby_devices_provider.dart';
import 'package:localsend_app/provider/network/send_provider.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_runtime.dart';
import 'package:localsend_app/provider/selection/selected_sending_files_provider.dart';
import 'package:localsend_app/util/favorites.dart';
import 'package:localsend_app/util/markdown_helper.dart';
import 'package:localsend_app/util/ui/snackbar.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/remote_ui.dart';
import 'package:localsend_isolates/model/device.dart';
import 'package:localsend_isolates/model/file_type.dart';
import 'package:refena_flutter/refena_flutter.dart';

/// 点桌面「剪贴板内容」后弹出的极速发送框：
/// 可直接一键弹给当前在线手机 / 蓝牙设备，也可放入待发区与其他文件一起发。
class ClipboardSendDialog extends StatefulWidget {
  final String text;

  const ClipboardSendDialog({required this.text, super.key});

  static Future<void> open({required BuildContext context, required String text}) async {
    await showDialog(
      context: context,
      builder: (_) => ClipboardSendDialog(text: text),
    );
  }

  @override
  State<ClipboardSendDialog> createState() => _ClipboardSendDialogState();
}

class _ClipboardSendDialogState extends State<ClipboardSendDialog> {
  String get text => widget.text;
  bool _submitting = false;

  Future<void> _sendLan(BuildContext context, Ref ref, Device device, String displayName) async {
    final bytes = utf8.encode(text);
    final file = CrossFile(
      name: ferryClipboardFileName,
      fileType: FileType.text,
      size: bytes.length,
      thumbnail: null,
      asset: null,
      path: null,
      bytes: bytes,
      lastModified: null,
      lastAccessed: null,
    );
    Navigator.of(context).pop();
    context.showSnackBar('正在弹给 $displayName…');
    await ref.notifier(sendProvider).startSession(target: device, files: [file], background: true);
  }

  Future<void> _sendBt(BuildContext context, Ref ref) async {
    Navigator.of(context).pop();
    final ok = await ref.notifier(btControllerProvider).sendClipboardText(text);
    if (!context.mounted) return;
    final msg = ref.read(btControllerProvider).resultText;
    if (msg != null && msg.isNotEmpty) {
      context.showSnackBar(msg);
    } else if (ok) {
      context.showSnackBar('已通过蓝牙弹给对方');
    }
  }

  Future<void> _sendBound(BuildContext context, Receiver peer) async {
    if (_submitting) return;
    setState(() => _submitting = true);
    try {
      await remoteAction(context, () => _submit(context, peer));
    } finally {
      if (mounted) setState(() => _submitting = false);
    }
  }

  Future<void> _submit(BuildContext context, Receiver peer) async {
    final target = await ferryBox.verify(peer);
    if (!context.mounted) return;
    if (target == null) {
      if (peer.disconnected) throw const RemoteError('设备已解绑。');
      final auto = ferryBox.loaded && ferryBox.store.auto(peer);
      if (!await confirmRemote(
        context,
        '「${peer.name}」已离线',
        auto ? '加入待发送后，原设备上线将自动发送这段文字。' : '加入待发送后，原设备上线时会提醒你。',
        '加入待发送',
      )) {
        return;
      }
      await ferryBox.enqueue(peer, const [], text: text, kind: 'clipboardText');
      if (context.mounted) context.showSnackBar('已加入待发送');
    } else {
      final error = await ferryBox.sendRealtime(target, text, null, '', clipboard: true);
      if (error != null) throw RemoteError(error);
      if (context.mounted) context.showSnackBar(target.lan == null ? '已提交远程传输，可在发送页查看进度' : '已发送给 ${target.name}');
    }
    if (context.mounted && ModalRoute.of(context)?.isCurrent == true) Navigator.pop(context);
  }

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final ref = context.ref;
    final nearbyDevices = ref.watch(nearbyDevicesProvider.select((s) => s.allDevices.values.toList()));
    final favorites = ref.watch(favoritesProvider);
    final bt = ref.watch(btControllerProvider);

    return Dialog(
      backgroundColor: p.card,
      surfaceTintColor: Colors.transparent,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(18),
        side: BorderSide(color: p.border),
      ),
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 480),
        child: Padding(
          padding: const EdgeInsets.fromLTRB(22, 18, 22, 18),
          child: AbsorbPointer(
            absorbing: _submitting,
            child: SingleChildScrollView(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Row(
                    children: [
                      Expanded(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              '发送剪贴板',
                              style: TextStyle(fontSize: 16.5, fontWeight: FontWeight.w800, color: p.text),
                            ),
                            const SizedBox(height: 2),
                            Text('仅传纯文字 · 对方将直接弹窗显示，不生成文档', style: TextStyle(fontSize: 12, color: p.text3)),
                          ],
                        ),
                      ),
                      FerryHover(
                        onTap: () => Navigator.of(context).pop(),
                        builder: (context, hover) => Container(
                          width: 32,
                          height: 32,
                          decoration: BoxDecoration(
                            color: hover ? p.fill : Colors.transparent,
                            borderRadius: BorderRadius.circular(8),
                          ),
                          child: Icon(Icons.close_rounded, size: 18, color: p.text2),
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 12),
                  Container(
                    constraints: const BoxConstraints(minHeight: 72, maxHeight: 170),
                    padding: const EdgeInsets.all(13),
                    decoration: BoxDecoration(
                      color: p.bg,
                      borderRadius: BorderRadius.circular(12),
                      border: Border.all(color: p.border),
                    ),
                    child: SingleChildScrollView(
                      child: SelectableText(text, style: TextStyle(fontSize: 13.5, height: 1.5, color: p.text)),
                    ),
                  ),
                  const SizedBox(height: 6),
                  Text('共 ${text.length} 字', style: TextStyle(fontSize: 11.5, color: p.text3)),
                  if (_submitting) const LinearProgressIndicator(),
                  const SizedBox(height: 14),
                  ListenableBuilder(
                    listenable: ferryRemote,
                    builder: (context, _) => Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        for (final peer in ferryRemote.state.targets)
                          if (peer.bound)
                            Padding(
                              padding: const EdgeInsets.only(bottom: 8),
                              child: FerryButton(
                                label: '发送给 ${ferryBox.displayName(peer.key, peer.name)}（${peer.channel}）',
                                icon: Icons.devices_rounded,
                                style: FerryButtonStyle.soft,
                                onTap: () => _sendBound(context, Receiver.remote(peer)),
                              ),
                            ),
                      ],
                    ),
                  ),
                  if (nearbyDevices.isNotEmpty || bt.connected) ...[
                    for (var i = 0; i < nearbyDevices.length; i++) ...[
                      if (i > 0) const SizedBox(height: 8),
                      Builder(
                        builder: (context) {
                          final d = nearbyDevices[i];
                          final fav = favorites.findDevice(d);
                          final name = fav?.alias ?? d.alias;
                          return FerryButton(
                            label: i == 0 ? '立即弹给 $name（Wi-Fi）' : '弹给 $name（Wi-Fi）',
                            icon: Icons.send_rounded,
                            style: i == 0 ? FerryButtonStyle.primary : FerryButtonStyle.soft,
                            onTap: () async => _sendLan(context, ref, d, name),
                          );
                        },
                      ),
                    ],
                    if (bt.connected) ...[
                      if (nearbyDevices.isNotEmpty) const SizedBox(height: 8),
                      FerryButton(
                        label: '立即弹给 ${bt.peerAlias ?? '蓝牙手机'}（蓝牙）',
                        icon: Icons.bluetooth_connected_rounded,
                        style: nearbyDevices.isEmpty ? FerryButtonStyle.primary : FerryButtonStyle.soft,
                        onTap: bt.busy ? null : () async => _sendBt(context, ref),
                      ),
                    ],
                    const SizedBox(height: 10),
                  ] else ...[
                    Padding(
                      padding: const EdgeInsets.only(bottom: 10),
                      child: Text('暂无局域网或蓝牙设备，也可以加入待发列表后选择目标', style: TextStyle(fontSize: 12, color: p.text3)),
                    ),
                  ],
                  Row(
                    children: [
                      Expanded(
                        child: FerryButton(
                          label: '放入待发列表',
                          style: FerryButtonStyle.secondary,
                          compact: true,
                          onTap: () {
                            ref.redux(selectedSendingFilesProvider).dispatch(AddMessageAction(message: text));
                            Navigator.of(context).pop();
                          },
                        ),
                      ),
                      const SizedBox(width: 8),
                      FerryButton(
                        label: '取消',
                        style: FerryButtonStyle.ghost,
                        compact: true,
                        onTap: () => Navigator.of(context).pop(),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}
