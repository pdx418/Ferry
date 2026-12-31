import 'package:file_selector/file_selector.dart';
import 'package:flutter/material.dart';
import 'package:localsend_app/model/cross_file.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/util/native/cross_file_converters.dart';
import 'package:localsend_app/util/ui/snackbar.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/remote_ui.dart';

class StationPage extends StatefulWidget {
  final List<CrossFile> selection;
  final FerryOutbox box;
  const StationPage(this.box, {required this.selection, super.key});

  @override
  State<StationPage> createState() => _StationPageState();
}

class _StationPageState extends State<StationPage> {
  bool _working = false;
  bool _savedSelection = false;
  FerryOutbox get _box => widget.box;

  Future<void> _run(Future<void> Function() action) async {
    if (_working) return;
    setState(() => _working = true);
    try {
      await remoteAction(context, action);
    } finally {
      if (mounted) setState(() => _working = false);
    }
  }

  Future<void> _stage({required bool selected}) async {
    final files = selected ? widget.selection : await Future.wait((await openFiles()).map(CrossFileConverters.convertXFile));
    if (files.isEmpty || !mounted) return;
    await _box.stage(files);
    if (!mounted) return;
    if (selected) _savedSelection = true;
    context.showSnackBar('已暂存到本机中转站');
  }

  Future<void> _remove(Parcel parcel) async {
    if (await confirmRemote(context, '移出中转站？', '只删除这份中转副本，原文件不受影响。', '移除', danger: true)) {
      _box.removeStationParcel(parcel);
    }
  }

  Future<void> _send(Parcel parcel) async {
    final targets = await _box.discoverTargets();
    if (!mounted) return;
    if (targets.isEmpty) throw const RemoteError('请先绑定设备，或连接局域网、蓝牙设备。');
    final peer = await showDialog<Receiver>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('选择接收设备'),
        scrollable: true,
        content: SizedBox(
          width: 400,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            spacing: 8,
            children: [
              Text(parcel.title, maxLines: 3, overflow: TextOverflow.ellipsis),
              for (final peer in targets)
                RemoteRow(
                  title: peer.name,
                  subtitle: peer.subtitle,
                  icon: peer.remote
                      ? Icons.devices_rounded
                      : peer.lan != null
                      ? Icons.wifi_rounded
                      : Icons.bluetooth_rounded,
                  trailing: FerryButton(
                    label: peer.queueOnly
                        ? _box.store.auto(peer)
                              ? '自动待发'
                              : '待发送'
                        : '发送',
                    compact: true,
                    onTap: () => Navigator.pop(ctx, peer),
                  ),
                ),
            ],
          ),
        ),
        actions: [TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('取消'))],
      ),
    );
    if (peer == null || !mounted) return;
    if (peer.queueOnly && _box.store.auto(peer) && !await confirmRemote(context, '加入待发送？', '「${peer.name}」上线后会自动发送这份副本。', '加入后自动发送')) return;
    await _box.sendFromStation(parcel, peer);
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: _box,
    builder: (ctx, _) {
      final ready = _box.stationReady;
      final items = ready ? _box.station.jobs.reversed : const <Parcel>[];
      return RemoteFrame(
        title: '中转站',
        children: [
          if (!ready)
            const RemoteNote('无法读取中转站，请检查本机数据目录。', error: true)
          else ...[
            RemotePanel(
              children: [
                const RemoteNote('内容暂存在本机。发送后仍保留中转副本，移除时不会删除原文件。', icon: Icons.inventory_2_outlined),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: [
                    if (widget.selection.isNotEmpty)
                      FerryButton(
                        label: _savedSelection ? '当前选择已暂存' : '暂存已选 ${widget.selection.length} 项',
                        icon: Icons.save_alt_rounded,
                        onTap: _working || _savedSelection ? null : () => _run(() => _stage(selected: true)),
                      ),
                    FerryButton(
                      label: '添加文件',
                      icon: Icons.add_rounded,
                      style: widget.selection.isEmpty ? FerryButtonStyle.primary : FerryButtonStyle.soft,
                      onTap: _working ? null : () => _run(() => _stage(selected: false)),
                    ),
                  ],
                ),
                if (_working) const LinearProgressIndicator(),
              ],
            ),
            if (items.isEmpty) const Center(child: Text('还没有暂存内容。')),
            for (final parcel in items)
              RemotePanel(
                key: ValueKey(parcel.id),
                children: [
                  Text(
                    parcel.title,
                    maxLines: 3,
                    overflow: TextOverflow.ellipsis,
                    style: const TextStyle(fontWeight: FontWeight.w600),
                  ),
                  if (parcel.files.isNotEmpty)
                    Text('${parcel.files.length} 个文件 · ${remoteSize(parcel.files.fold<int>(0, (size, file) => size + file.size))}'),
                  if (parcel.files.length > 1 || parcel.text.isNotEmpty)
                    ExpansionTile(
                      title: const Text('查看内容'),
                      children: [
                        if (parcel.text.isNotEmpty) SelectableText(parcel.text),
                        for (final file in parcel.files) ListTile(title: Text(file.name), subtitle: Text(remoteSize(file.size))),
                      ],
                    ),
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      FerryButton(label: '发送', compact: true, icon: Icons.send_rounded, onTap: _working ? null : () => _run(() => _send(parcel))),
                      FerryButton(
                        label: '移除',
                        compact: true,
                        style: FerryButtonStyle.danger,
                        onTap: _working ? null : () => _run(() => _remove(parcel)),
                      ),
                    ],
                  ),
                ],
              ),
          ],
        ],
      );
    },
  );
}
