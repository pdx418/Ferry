// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
import 'dart:async';
import 'dart:convert';
import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/gen/strings.g.dart';
import 'package:localsend_app/model/cross_file.dart';
import 'package:localsend_app/model/send_mode.dart';
import 'package:localsend_app/model/state/send/send_session_state.dart';
import 'package:localsend_app/pages/device_details_page.dart';
import 'package:localsend_app/pages/home_page.dart';
import 'package:localsend_app/pages/home_page_controller.dart';
import 'package:localsend_app/pages/tabs/send_tab_vm.dart';
import 'package:localsend_app/pages/troubleshoot_page.dart';
import 'package:localsend_app/provider/animation_provider.dart';
import 'package:localsend_app/provider/bt_provider.dart';
import 'package:localsend_app/provider/device_info_provider.dart';
import 'package:localsend_app/provider/file_transfer_provider.dart';
import 'package:localsend_app/provider/http_provider.dart';
import 'package:localsend_app/provider/last_devices.provider.dart';
import 'package:localsend_app/provider/network/nearby_devices_provider.dart';
import 'package:localsend_app/provider/network/realtime_presence.dart';
import 'package:localsend_app/provider/network/scan_facade.dart';
import 'package:localsend_app/provider/network/send_provider.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/provider/selection/selected_sending_files_provider.dart';
import 'package:localsend_app/provider/settings_provider.dart';
import 'package:localsend_app/util/device_type_ext.dart';
import 'package:localsend_app/util/favorites.dart';
import 'package:localsend_app/util/native/file_picker.dart';
import 'package:localsend_app/widget/dialogs/add_file_dialog.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/outbox_dialog.dart';
import 'package:localsend_app/widget/rotating_widget.dart';
import 'package:localsend_isolates/model/device.dart';
import 'package:localsend_isolates/model/file_type.dart';
import 'package:localsend_isolates/model/session_status.dart';
import 'package:localsend_isolates/rust/api/bt.dart' as rust_bt;
import 'package:localsend_isolates/rust/api/model.dart';
import 'package:localsend_isolates/util/rust.dart';
import 'package:refena_flutter/refena_flutter.dart';
import 'package:routerino/routerino.dart';

final pickerOptions = FilePickerOption.getOptionsForPlatform();

/// 窗口内容区低于这个宽度时，双栏折叠为单栏。
const double _twoColumnBreakpoint = 720;

/// 发送页（Ferry v0.7 · Forest Sage）。
///
/// 左栏：要发送的内容（拖放区 + 2×2 选择按钮 / 已选文件列表）。
/// 右栏：附近设备（局域网 + 蓝牙统一列表），传输中的会话以进度卡置顶。
///
/// 点设备 = 立即发送。局域网发送走 [SendTabVm.onTapDeviceMultiSend]
/// （后台会话），这样进度直接显示在本页，不再整页跳转；
/// 点进度卡可以打开原有的等待 / 进度详情页。
class SendTab extends StatelessWidget {
  const SendTab();

  @override
  Widget build(BuildContext context) {
    return ViewModelBuilder(
      provider: (ref) => sendTabVmProvider,
      init: (context) async => context.global.dispatchAsync(SendTabInitAction(context)), // ignore: discarded_futures
      builder: (context, vm) {
        return LayoutBuilder(
          builder: (context, constraints) {
            final wide = constraints.maxWidth >= _twoColumnBreakpoint;
            if (wide) {
              return FerryPage(
                title: t.sendTab.title,
                subtitle: '选好内容，点一下设备就发出去',
                scrollable: false,
                children: [
                  Expanded(
                    child: Row(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        Expanded(flex: 11, child: _ContentPanel(vm: vm, expand: true)),
                        const SizedBox(width: 16),
                        Expanded(flex: 10, child: _DevicePanel(vm: vm, expand: true)),
                      ],
                    ),
                  ),
                ],
              );
            }
            return FerryPage(
              title: t.sendTab.title,
              subtitle: '选好内容，点一下设备就发出去',
              children: [
                _ContentPanel(vm: vm, expand: false),
                const SizedBox(height: 14),
                _DevicePanel(vm: vm, expand: false),
              ],
            );
          },
        );
      },
    );
  }
}

Future<void> _pick(BuildContext context, FilePickerOption option) async {
  if (option == FilePickerOption.clipboard) {
    context.ref.redux(homePageControllerProvider).dispatch(ChangeTabAction(HomeTab.realtime));
    return;
  }
  await context.global.dispatchAsync(PickFileAction(option: option, context: context));
}

Future<void> _openAddDialog(BuildContext context) async {
  if (pickerOptions.length == 1) {
    await _pick(context, pickerOptions.first);
    return;
  }
  await AddFileDialog.open(context: context, options: pickerOptions);
}

// ---------------------------------------------------------------------------
// 左栏：要发送的内容
// ---------------------------------------------------------------------------

class _ContentPanel extends StatelessWidget {
  final SendTabVm vm;
  final bool expand;

  const _ContentPanel({required this.vm, required this.expand});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final files = vm.selectedFiles;

    if (files.isEmpty) {
      return FerryCard(
        child: Column(
          mainAxisSize: expand ? MainAxisSize.max : MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            const Row(children: [
                Expanded(child: Text('要发送的内容', style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700))),
                OutboxButton(),
              ]),
            const SizedBox(height: 14),
            if (expand) const Expanded(child: _DropZone()) else const SizedBox(height: 170, child: _DropZone()),
            const SizedBox(height: 12),
            _PickerGrid(vm: vm),
          ],
        ),
      );
    }

    final totalSize = files.fold<int>(0, (prev, f) => prev + f.size);
    final list = ListView.builder(
      shrinkWrap: !expand,
      physics: expand ? null : const NeverScrollableScrollPhysics(),
      padding: EdgeInsets.zero,
      itemCount: files.length,
      itemBuilder: (context, index) => _FileRow(file: files[index], index: index),
    );

    return FerryCard(
      padding: const EdgeInsets.fromLTRB(18, 14, 18, 18),
      child: Column(
        mainAxisSize: expand ? MainAxisSize.max : MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Expanded(
                child: Text.rich(
                  TextSpan(
                    children: [
                      TextSpan(
                        text: '已选 ${files.length} 项',
                        style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: p.text),
                      ),
                      TextSpan(
                        text: '  ·  共 ${ferryBytes(totalSize)}',
                        style: TextStyle(fontSize: 12.5, color: p.text3),
                      ),
                    ],
                  ),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
              ),
              OutboxButton(files: files, onSaved: () {
                  if (context.mounted && identical(files, context.ref.read(selectedSendingFilesProvider))) {
                    context.ref.redux(selectedSendingFilesProvider).dispatch(ClearSelectionAction());
                  }
                }),
                FerryButton(
                label: '清空',
                style: FerryButtonStyle.secondary,
                compact: true,
                onTap: () => context.ref.redux(selectedSendingFilesProvider).dispatch(ClearSelectionAction()),
              ),
            ],
          ),
          const SizedBox(height: 8),
          if (expand) Expanded(child: Scrollbar(child: list)) else list,
          const SizedBox(height: 12),
          _PickerGrid(vm: vm),
        ],
      ),
    );
  }
}

/// 虚线拖放区。真正的拖放由 HomePage 的 DropTarget 接收，这里只是提示 + 点击选文件。
class _DropZone extends StatelessWidget {
  const _DropZone();

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return FerryHover(
      onTap: () async => _pick(context, pickerOptions.first),
      builder: (context, hover) => CustomPaint(
        painter: _DashedRRectPainter(color: hover ? p.accent : p.text3.withValues(alpha: 0.6), radius: 14),
        child: AnimatedContainer(
          duration: const Duration(milliseconds: 150),
          decoration: BoxDecoration(
            color: hover ? p.accentSoft.withValues(alpha: 0.6) : p.bg.withValues(alpha: 0.5),
            borderRadius: BorderRadius.circular(14),
          ),
          child: Center(
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  FerryIconTile(icon: Icons.upload_file_rounded, color: p.accent, background: p.accentSoft, size: 46),
                  const SizedBox(height: 12),
                  Text(
                    '拖拽文件或文件夹到这里',
                    style: TextStyle(fontSize: 14, fontWeight: FontWeight.w600, color: p.text),
                  ),
                  const SizedBox(height: 4),
                  Text('也可以点击这里，或用下方按钮选择', style: TextStyle(fontSize: 12, color: p.text3)),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _DashedRRectPainter extends CustomPainter {
  final Color color;
  final double radius;

  _DashedRRectPainter({required this.color, required this.radius});

  @override
  void paint(Canvas canvas, Size size) {
    final paint = Paint()
      ..color = color
      ..style = PaintingStyle.stroke
      ..strokeWidth = 1.4;
    final rrect = RRect.fromRectAndRadius(Offset.zero & size, Radius.circular(radius)).deflate(0.7);
    final path = Path()..addRRect(rrect);
    const dash = 6.0;
    const gap = 5.0;
    for (final metric in path.computeMetrics()) {
      var d = 0.0;
      while (d < metric.length) {
        canvas.drawPath(metric.extractPath(d, math.min(d + dash, metric.length)), paint);
        d += dash + gap;
      }
    }
  }

  @override
  bool shouldRepaint(covariant _DashedRRectPainter old) => old.color != color || old.radius != radius;
}

/// 2×2 选择按钮：第一个（选择文件）为主按钮，第四个为「网页链接分享」。
class _PickerGrid extends StatelessWidget {
  final SendTabVm vm;

  const _PickerGrid({required this.vm});

  @override
  Widget build(BuildContext context) {
    final options = pickerOptions;
    final rows = <Widget>[];
    for (var i = 0; i < options.length; i += 2) {
      if (i > 0) rows.add(const SizedBox(height: 8));
      rows.add(
        Row(
          children: [
            Expanded(child: _pickerButton(context, options[i], i == 0)),
            const SizedBox(width: 8),
            Expanded(child: i + 1 < options.length ? _pickerButton(context, options[i + 1], false) : const SizedBox()),
          ],
        ),
      );
    }
    return Column(children: rows);
  }

  Widget _pickerButton(BuildContext context, FilePickerOption option, bool primary) {
    if (option == FilePickerOption.clipboard) {
      return FerryButton(
        label: '网页链接分享',
        icon: Icons.link_rounded,
        style: FerryButtonStyle.soft,
        onTap: () async => vm.onTapSendMode(context, SendMode.link),
      );
    }
    final label = switch (option) {
      FilePickerOption.file => '选择文件',
      FilePickerOption.folder => '选择文件夹',
      FilePickerOption.text => '发送文本 (.md)',
      _ => option.label,
    };
    final icon = switch (option) {
      FilePickerOption.file => Icons.add_rounded,
      FilePickerOption.folder => Icons.folder_outlined,
      FilePickerOption.text => Icons.notes_rounded,
      _ => option.icon,
    };
    return FerryButton(
      label: label,
      icon: icon,
      style: primary ? FerryButtonStyle.primary : FerryButtonStyle.secondary,
      onTap: () async => _pick(context, option),
    );
  }
}

/// 已选文件行：图标 + 名称 + 大小 + 删除（36px 热区，悬停变红）。
class _FileRow extends StatelessWidget {
  final CrossFile file;
  final int index;

  const _FileRow({required this.file, required this.index});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    // 「剪贴板」生成的是内存里的消息（无路径）；`.md` 文本会走真实文件。
    final isMessage = file.fileType == FileType.text && file.path == null && file.bytes != null;
    final isMd = !isMessage && file.name.toLowerCase().endsWith('.md');
    final title = isMessage ? utf8.decode(file.bytes!, allowMalformed: true).replaceAll(RegExp(r'\s+'), ' ').trim() : file.name;
    return FerryHover(
      builder: (context, hover) => Container(
        height: 50,
        padding: const EdgeInsets.only(left: 4, right: 4),
        decoration: BoxDecoration(
          color: isMessage
              ? p.accentSoft.withValues(alpha: hover ? 0.85 : 0.65)
              : (hover ? p.fill.withValues(alpha: 0.55) : Colors.transparent),
          borderRadius: BorderRadius.circular(10),
        ),
        child: Row(
          children: [
            _Thumb(file: file),
            const SizedBox(width: 11),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisAlignment: MainAxisAlignment.center,
                children: [
                  Text(
                    title.isEmpty ? file.name : title,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 13.5, fontWeight: FontWeight.w500, color: p.text),
                  ),
                  const SizedBox(height: 1),
                  Text(
                    isMessage
                        ? '剪贴板文本 · 对方直接弹窗'
                        : (isMd ? 'Markdown · ${ferryBytes(file.size)}' : '${ferryFileLabel(file.fileType)} · ${ferryBytes(file.size)}'),
                    style: TextStyle(fontSize: 11.5, color: isMessage ? p.onAccentSoft : p.text3),
                  ),
                ],
              ),
            ),
            const SizedBox(width: 6),
            _DeleteButton(
              onTap: () => context.ref.redux(selectedSendingFilesProvider).dispatch(RemoveSelectedFileAction(index)),
            ),
          ],
        ),
      ),
    );
  }
}

class _Thumb extends StatelessWidget {
  final CrossFile file;

  const _Thumb({required this.file});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final thumb = file.thumbnail;
    if (thumb != null) {
      return ClipRRect(
        borderRadius: BorderRadius.circular(9),
        child: Image.memory(thumb, width: 34, height: 34, fit: BoxFit.cover, gaplessPlayback: true),
      );
    }
    return FerryIconTile(icon: ferryFileIcon(file.fileType), color: p.accent, background: p.accentSoft, size: 34);
  }
}

class _DeleteButton extends StatelessWidget {
  final VoidCallback onTap;

  const _DeleteButton({required this.onTap});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Tooltip(
      message: '移除',
      waitDuration: const Duration(milliseconds: 600),
      child: FerryHover(
        onTap: onTap,
        builder: (context, hover) => AnimatedContainer(
          duration: const Duration(milliseconds: 120),
          width: 36,
          height: 36,
          decoration: BoxDecoration(
            color: hover ? p.redBg : p.redBg.withValues(alpha: 0),
            borderRadius: BorderRadius.circular(9),
          ),
          child: Icon(Icons.close_rounded, size: 18, color: hover ? p.red : p.text3),
        ),
      ),
    );
  }
}

// ---------------------------------------------------------------------------
// 右栏：附近设备
// ---------------------------------------------------------------------------

class _DevicePanel extends StatefulWidget {
  final SendTabVm vm;
  final bool expand;

  const _DevicePanel({required this.vm, required this.expand});

  @override
  State<_DevicePanel> createState() => _DevicePanelState();
}

class _DevicePanelState extends State<_DevicePanel> with Refena {
  bool _showIpBar = false;

  /// 上一帧的会话，用来在后台会话「成功后自行消失」时弹一条提示。
  Map<String, SendSessionState> _prevSessions = const {};

  /// 用户自己点了取消的会话，消失时不提示「已发送」。
  final Set<String> _cancelled = {};

  final _presence = RealtimePresence();
  int _round = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) _presence.start(_refreshDevices, every: const Duration(seconds: 15));
    });
  }

  void _refreshDevices() {
    if (!mounted) return;
    if (++_round % 4 == 0) ref.redux(nearbyDevicesProvider).dispatch(StartMulticastScan());
    unawaited(_presence.refresh(
      discovered: () => ref.read(nearbyDevicesProvider).devices,
      probe: (device) => verifyReceiver(ref, device),
      onResult: (device, alive, _) {
        if (!mounted) return;
        final current = ref.read(nearbyDevicesProvider).devices[device.fingerprint];
        if (alive && current == null) {
          unawaited(ref.redux(nearbyDevicesProvider).dispatchAsync(RegisterDeviceAction(device)));
        } else if (!alive && current != null) {
          ref.redux(nearbyDevicesProvider).dispatch(RemoveDeviceAction(device.fingerprint));
        }
      },
    ));
  }

  @override
  void dispose() {
    _presence.dispose();
    super.dispose();
  }

  void _onSessionsChanged(Map<String, SendSessionState> sessions) {
    final prev = _prevSessions;
    _prevSessions = sessions;
    for (final entry in prev.entries) {
      if (sessions.containsKey(entry.key)) continue;
      final wasCancelled = _cancelled.remove(entry.key);
      if (!wasCancelled && entry.value.status == SessionStatus.sending) {
        final name = entry.value.target.alias;
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (!mounted) return;
          ScaffoldMessenger.of(context).showSnackBar(
            SnackBar(content: Text('已发送给 $name'), duration: const Duration(seconds: 2)),
          );
        });
      }
    }
  }

  Future<void> _sendToDevice(Device device) async {
    await widget.vm.onTapDeviceMultiSend(context, device);
  }

  Future<void> _sendViaBluetooth() async {
    var files = ref.read(selectedSendingFilesProvider);
    if (files.isEmpty) {
      await _openAddDialog(context);
      files = ref.read(selectedSendingFilesProvider);
      if (files.isEmpty) return;
    }
    final target = ferryBox.bluetooth;
    var pending = List<CrossFile>.of(files);
    final error = await ref.notifier(btControllerProvider).sendCrossFiles(files, onRemaining: (indices) async {
      pending = [for (final i in indices) files[i]];
    });
    if (target != null && error != null && !refused(error) && pending.isNotEmpty) {
      try {
        await ferryBox.enqueue(target, pending, error: error);
      } catch (e) {
        if (mounted) ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('保存重试副本失败：$e')));
      }
    }
    if (!mounted) return;
    final s = ref.read(btControllerProvider);
    final msg = s.resultText ?? '';
    if (msg.isNotEmpty) {
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text(msg), backgroundColor: s.resultIsError ? FerryPalette.ofContext(context).red : null),
      );
    }
  }

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final vm = widget.vm;
    final sessions = context.watch(sendProvider);
    _onSessionsChanged(sessions);
    final bt = context.watch(btControllerProvider);
    final btAvailable = _btAvailable();
    final hasFiles = vm.selectedFiles.isNotEmpty;

    final activeSessions = sessions.values.toList();
    final btSending = bt.progress != null && bt.progress!.direction != 'recv';

    final items = <Widget>[
      for (final s in activeSessions)
        _SessionCard(
          session: s,
          onOpen: () async => _sendToDevice(s.target),
          onCancel: () {
            _cancelled.add(s.sessionId);
            ref.notifier(sendProvider).cancelSession(s.sessionId);
          },
          onClose: () => ref.notifier(sendProvider).closeSession(s.sessionId),
        ),
      if (btSending) _BtProgressCard(state: bt),
      if (btAvailable)
        _BluetoothDeviceRow(
          state: bt,
          hasFiles: hasFiles,
          onSend: _sendViaBluetooth,
          onConnect: () => ref.redux(homePageControllerProvider).dispatch(ChangeTabAction(HomeTab.bluetooth)),
        ),
      ...vm.nearbyDevices.map((device) {
        final fav = vm.favoriteDevices.findDevice(device);
        return _LanDeviceRow(
          device: device,
          name: fav?.alias ?? device.alias,
          isFavorite: fav != null,
          hasFiles: hasFiles,
          busy: sessions.values.any((s) => s.target.ip == device.ip && s.status == SessionStatus.sending),
          onTap: () async => _sendToDevice(device),
        );
      }),
      if (vm.nearbyDevices.isEmpty) const _EmptyLan(),
    ];

    final list = ListView.separated(
      shrinkWrap: !widget.expand,
      physics: widget.expand ? null : const NeverScrollableScrollPhysics(),
      padding: EdgeInsets.zero,
      itemCount: items.length,
      separatorBuilder: (_, _) => const SizedBox(height: 6),
      itemBuilder: (_, i) => items[i],
    );

    return FerryCard(
      padding: const EdgeInsets.fromLTRB(16, 14, 12, 12),
      child: Column(
        mainAxisSize: widget.expand ? MainAxisSize.max : MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  '附近设备',
                  style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: p.text),
                ),
              ),
              FerryButton(
                label: 'IP',
                icon: _showIpBar ? Icons.remove_rounded : Icons.add_rounded,
                style: _showIpBar ? FerryButtonStyle.soft : FerryButtonStyle.ghost,
                compact: true,
                onTap: () => setState(() => _showIpBar = !_showIpBar),
              ),
              _ScanButton(ips: vm.localIps),
              _MoreButton(vm: vm),
            ],
          ),
          AnimatedSize(
            duration: const Duration(milliseconds: 180),
            curve: Curves.easeOutCubic,
            alignment: Alignment.topCenter,
            child: _showIpBar
                ? Padding(
                    padding: const EdgeInsets.only(top: 10),
                    child: _ManualIpBar(
                      onFound: (device) async {
                        setState(() => _showIpBar = false);
                        await _sendToDevice(device);
                      },
                    ),
                  )
                : const SizedBox(width: double.infinity),
          ),
          const SizedBox(height: 10),
          if (widget.expand) Expanded(child: list) else list,
        ],
      ),
    );
  }
}

/// 蓝牙可用性只查一次（同步 FFI 调用），之后复用。
final bool _btAvailableCached = () {
  try {
    return rust_bt.btAvailable();
  } catch (_) {
    return false;
  }
}();

bool _btAvailable() => _btAvailableCached;

/// 扫描按钮：文字 + 旋转图标。网卡多于 [StartSmartScan.maxInterfaces] 时弹出网段选择。
class _ScanButton extends StatelessWidget {
  final List<String> ips;

  const _ScanButton({required this.ips});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final (scanningFavorites, scanningIps) = context.ref.watch(nearbyDevicesProvider.select((s) => (s.runningFavoriteScan, s.runningIps)));
    final animations = context.ref.watch(animationProvider);
    final scanning = scanningFavorites || scanningIps.isNotEmpty;

    final content = FerryHover(
      builder: (context, hover) => Container(
        height: 30,
        padding: const EdgeInsets.symmetric(horizontal: 10),
        decoration: BoxDecoration(color: hover ? p.fill : Colors.transparent, borderRadius: BorderRadius.circular(9)),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            RotatingWidget(
              duration: const Duration(seconds: 2),
              spinning: scanning && animations,
              reverse: true,
              child: Icon(Icons.sync_rounded, size: 16, color: p.accent),
            ),
            const SizedBox(width: 5),
            Text(
              scanning ? '扫描中' : '扫描',
              style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w600, color: p.accent),
            ),
          ],
        ),
      ),
    );

    if (ips.length <= StartSmartScan.maxInterfaces) {
      return Tooltip(
        message: t.sendTab.scan,
        waitDuration: const Duration(milliseconds: 600),
        child: GestureDetector(
          onTap: () async {
            await context.global.dispatchAsync(StartSmartScan(manual: true));
          },
          child: MouseRegion(cursor: SystemMouseCursors.click, child: content),
        ),
      );
    }

    return PopupMenuButton<String>(
      tooltip: t.sendTab.scan,
      offset: const Offset(0, 34),
      onSelected: (ip) async {
        await context.global.dispatchAsync(StartLegacySubnetScan(subnets: [ip]));
      },
      itemBuilder: (_) => ips
          .map(
            (ip) => PopupMenuItem(
              value: ip,
              child: Text(ip, style: const TextStyle(fontFamily: 'Consolas')),
            ),
          )
          .toList(),
      child: content,
    );
  }
}

/// 「更多」：收藏的设备 / 疑难解答。
class _MoreButton extends StatelessWidget {
  final SendTabVm vm;

  const _MoreButton({required this.vm});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return PopupMenuButton<int>(
      tooltip: '更多',
      offset: const Offset(0, 34),
      onSelected: (v) async {
        switch (v) {
          case 0:
            await vm.onTapFavorite(context);
          case 1:
            await context.push(() => const TroubleshootPage());
        }
      },
      itemBuilder: (_) => [
        _menuItem(0, Icons.star_outline_rounded, t.dialogs.favoriteDialog.title),
        _menuItem(1, Icons.help_outline_rounded, t.troubleshootPage.title),
      ],
      child: SizedBox(
        width: 30,
        height: 30,
        child: Icon(Icons.more_horiz_rounded, size: 18, color: p.text2),
      ),
    );
  }

  PopupMenuItem<int> _menuItem(int value, IconData icon, String label) {
    return PopupMenuItem(
      value: value,
      height: 38,
      child: Row(
        children: [
          Icon(icon, size: 17),
          const SizedBox(width: 10),
          Text(label, style: const TextStyle(fontSize: 13.5)),
        ],
      ),
    );
  }
}

/// 手动输入 IP。连接逻辑与 AddressInputDialog 相同（register 成功即视为找到设备）。
class _ManualIpBar extends StatefulWidget {
  final Future<void> Function(Device device) onFound;

  const _ManualIpBar({required this.onFound});

  @override
  State<_ManualIpBar> createState() => _ManualIpBarState();
}

class _ManualIpBarState extends State<_ManualIpBar> with Refena {
  final _controller = TextEditingController();
  bool _fetching = false;
  String? _error;

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  Future<void> _submit([String? candidate]) async {
    final ip = (candidate ?? _controller.text).trim();
    if (ip.isEmpty || _fetching) return;
    setState(() {
      _fetching = true;
      _error = null;
    });

    final settings = ref.read(settingsProvider);
    final https = settings.https;
    final port = settings.port;
    Device? found;
    String? error;
    try {
      final response = await ref
          .read(httpProvider)
          .discovery
          .register(
            protocol: https ? ProtocolType.https : ProtocolType.http,
            ip: ip,
            port: port,
            payload: ref.read(deviceFullInfoProvider).toRegisterDto(),
          );
      found = response.body.toDevice(ip, port, https);
    } catch (e) {
      error = e.toString();
    }

    if (!mounted) return;
    if (found != null) {
      ref.redux(lastDevicesProvider).dispatch(AddLastDeviceAction(found));
      setState(() => _fetching = false);
      _controller.clear();
      await widget.onFound(found);
    } else {
      setState(() {
        _fetching = false;
        _error = error == null ? '连接失败' : '连接失败：${error.length > 80 ? '${error.substring(0, 80)}…' : error}';
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final lastDevices = context.watch(lastDevicesProvider);
    return Container(
      padding: const EdgeInsets.all(10),
      decoration: BoxDecoration(
        color: p.bg,
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: p.border),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Expanded(
                child: SizedBox(
                  height: 34,
                  child: TextField(
                    controller: _controller,
                    autofocus: true,
                    enabled: !_fetching,
                    onSubmitted: (_) async => _submit(),
                    style: TextStyle(fontSize: 13, fontFamily: 'Consolas', color: p.text),
                    decoration: InputDecoration(
                      hintText: '对方 IP，例如 192.168.1.23',
                      hintStyle: TextStyle(fontSize: 12.5, color: p.text3, fontFamily: null),
                      filled: true,
                      fillColor: p.card,
                      contentPadding: const EdgeInsets.symmetric(horizontal: 10),
                      border: OutlineInputBorder(
                        borderRadius: BorderRadius.circular(9),
                        borderSide: BorderSide(color: p.border),
                      ),
                      enabledBorder: OutlineInputBorder(
                        borderRadius: BorderRadius.circular(9),
                        borderSide: BorderSide(color: p.border),
                      ),
                      focusedBorder: OutlineInputBorder(
                        borderRadius: BorderRadius.circular(9),
                        borderSide: BorderSide(color: p.accent, width: 1.4),
                      ),
                    ),
                  ),
                ),
              ),
              const SizedBox(width: 8),
              FerryButton(
                label: _fetching ? '连接中…' : '连接',
                compact: true,
                onTap: _fetching ? null : () async => _submit(),
              ),
            ],
          ),
          if (_error != null) ...[
            const SizedBox(height: 6),
            Text(
              _error!,
              style: TextStyle(fontSize: 11.5, color: p.red),
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
            ),
          ],
          if (lastDevices.isNotEmpty) ...[
            const SizedBox(height: 8),
            Wrap(
              spacing: 6,
              runSpacing: 6,
              crossAxisAlignment: WrapCrossAlignment.center,
              children: [
                Text('最近：', style: TextStyle(fontSize: 11.5, color: p.text3)),
                ...lastDevices
                    .where((d) => d.ip != null)
                    .take(4)
                    .map(
                      (d) => FerryHover(
                        onTap: () async => _submit(d.ip),
                        builder: (context, hover) => FerryTag(
                          text: d.ip!,
                          color: p.accent,
                          background: hover ? p.accentSoft : p.fill,
                        ),
                      ),
                    ),
              ],
            ),
          ],
        ],
      ),
    );
  }
}

/// 设备行的共用外观。
class _DeviceRowShell extends StatelessWidget {
  final IconData icon;
  final Color iconColor;
  final Color iconBg;
  final String name;
  final String subtitle;
  final List<Widget> tags;
  final Widget trailing;
  final VoidCallback? onTap;
  final Widget? hoverAction;

  const _DeviceRowShell({
    required this.icon,
    required this.iconColor,
    required this.iconBg,
    required this.name,
    required this.subtitle,
    required this.tags,
    required this.trailing,
    required this.onTap,
    this.hoverAction,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return FerryHover(
      onTap: onTap,
      builder: (context, hover) => AnimatedContainer(
        duration: const Duration(milliseconds: 120),
        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 9),
        decoration: BoxDecoration(
          color: hover ? p.fill.withValues(alpha: 0.6) : p.fill.withValues(alpha: 0),
          borderRadius: BorderRadius.circular(12),
          border: Border.all(color: hover ? p.border : p.border.withValues(alpha: 0)),
        ),
        child: Row(
          children: [
            FerryIconTile(icon: icon, color: iconColor, background: iconBg, size: 38),
            const SizedBox(width: 12),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Flexible(
                        child: Text(
                          name,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(fontSize: 13.5, fontWeight: FontWeight.w600, color: p.text),
                        ),
                      ),
                      for (final tag in tags) ...[const SizedBox(width: 6), tag],
                    ],
                  ),
                  const SizedBox(height: 2),
                  Text(
                    subtitle,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 11.5, color: p.text3, fontFamily: 'Consolas'),
                  ),
                ],
              ),
            ),
            if (hoverAction != null)
              AnimatedOpacity(
                opacity: hover ? 1 : 0,
                duration: const Duration(milliseconds: 120),
                child: IgnorePointer(ignoring: !hover, child: hoverAction),
              ),
            const SizedBox(width: 6),
            trailing,
          ],
        ),
      ),
    );
  }
}

class _LanDeviceRow extends StatelessWidget {
  final Device device;
  final String name;
  final bool isFavorite;
  final bool hasFiles;
  final bool busy;
  final VoidCallback onTap;

  const _LanDeviceRow({
    required this.device,
    required this.name,
    required this.isFavorite,
    required this.hasFiles,
    required this.busy,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final addr = device.ip == null ? (device.deviceModel ?? '') : (device.port == 53317 ? device.ip! : '${device.ip}:${device.port}');
    final subtitle = [
      if (device.deviceModel != null && device.deviceModel!.isNotEmpty && device.ip != null) device.deviceModel!,
      addr,
    ].join(' · ');

    return _DeviceRowShell(
      icon: device.deviceType.icon,
      iconColor: p.accent,
      iconBg: p.accentSoft,
      name: name,
      subtitle: subtitle,
      tags: [
        FerryTag(text: 'Wi-Fi', color: p.green, background: p.greenBg),
        if (isFavorite) Icon(Icons.star_rounded, size: 14, color: p.accent),
      ],
      onTap: busy ? null : onTap,
      hoverAction: Tooltip(
        message: '设备详情',
        waitDuration: const Duration(milliseconds: 600),
        child: FerryHover(
          onTap: () async => context.push(() => DeviceDetailsPage(device: device)),
          builder: (context, hover) => SizedBox(
            width: 30,
            height: 30,
            child: Icon(Icons.info_outline_rounded, size: 17, color: hover ? p.text : p.text3),
          ),
        ),
      ),
      trailing: busy
          ? FerryTag(text: '传输中', color: p.accent, background: p.accentSoft)
          : FerryButton(
              label: hasFiles ? '发送' : '选文件',
              style: hasFiles ? FerryButtonStyle.primary : FerryButtonStyle.secondary,
              compact: true,
              trailingChevron: true,
              onTap: onTap,
            ),
    );
  }
}

class _BluetoothDeviceRow extends StatelessWidget {
  final BtState state;
  final bool hasFiles;
  final Future<void> Function() onSend;
  final VoidCallback onConnect;

  const _BluetoothDeviceRow({
    required this.state,
    required this.hasFiles,
    required this.onSend,
    required this.onConnect,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final connected = state.connected;
    final alias = state.peerAlias;

    if (!connected) {
      return _DeviceRowShell(
        icon: Icons.bluetooth_disabled_rounded,
        iconColor: p.text3,
        iconBg: p.fill,
        name: state.connectingTo != null ? '蓝牙正在连接…' : '蓝牙未连接',
        subtitle: '连接手机后可以直接用蓝牙发送',
        tags: [FerryTag(text: '蓝牙', color: p.blue, background: p.blueBg)],
        onTap: onConnect,
        trailing: FerryButton(label: '去连接', style: FerryButtonStyle.ghost, compact: true, trailingChevron: true, onTap: onConnect),
      );
    }

    return _DeviceRowShell(
      icon: Icons.bluetooth_connected_rounded,
      iconColor: p.blue,
      iconBg: p.blueBg,
      name: alias != null && alias.isNotEmpty ? alias : '蓝牙设备',
      subtitle: 'Ferry SPP · 已连接',
      tags: [FerryTag(text: '蓝牙', color: p.blue, background: p.blueBg)],
      onTap: state.busy ? null : () async => onSend(),
      trailing: state.busy
          ? FerryTag(text: '传输中', color: p.blue, background: p.blueBg)
          : FerryButton(
              label: hasFiles ? '发送' : '选文件',
              style: hasFiles ? FerryButtonStyle.primary : FerryButtonStyle.secondary,
              compact: true,
              trailingChevron: true,
              onTap: () async => onSend(),
            ),
    );
  }
}

class _EmptyLan extends StatelessWidget {
  const _EmptyLan();

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final scanning = context.ref.watch(nearbyDevicesProvider.select((s) => s.runningFavoriteScan || s.runningIps.isNotEmpty));
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 22, horizontal: 12),
      child: Column(
        children: [
          Icon(scanning ? Icons.radar_rounded : Icons.wifi_find_rounded, size: 30, color: p.text3),
          const SizedBox(height: 8),
          Text(
            scanning ? '正在搜索局域网设备…' : '没有发现局域网设备',
            style: TextStyle(fontSize: 13, color: p.text2, fontWeight: FontWeight.w500),
          ),
          const SizedBox(height: 4),
          Text(
            '确认对方打开了 Ferry / LocalSend，并连着同一个 Wi-Fi',
            textAlign: TextAlign.center,
            style: TextStyle(fontSize: 11.5, color: p.text3),
          ),
        ],
      ),
    );
  }
}

/// 局域网会话进度卡（置顶）。点卡片打开原有的等待 / 进度详情页。
class _SessionCard extends StatelessWidget {
  final SendSessionState session;
  final VoidCallback onOpen;
  final VoidCallback onCancel;
  final VoidCallback onClose;

  const _SessionCard({
    required this.session,
    required this.onOpen,
    required this.onCancel,
    required this.onClose,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final transfer = context.watch(fileTransferProvider);

    final files = session.files.values.where((f) => f.token != null);
    final total = files.fold<int>(0, (prev, f) => prev + f.file.size);
    final done = files.fold<int>(
      0,
      (prev, f) => prev + (transfer.getProgress(sessionId: session.sessionId, fileId: f.file.id) * f.file.size).round(),
    );
    final hashing = session.hashedFileCount < session.files.length;

    final status = session.status;
    final ended = switch (status) {
      SessionStatus.declined ||
      SessionStatus.recipientBusy ||
      SessionStatus.tooManyAttempts ||
      SessionStatus.finished ||
      SessionStatus.finishedWithErrors ||
      SessionStatus.canceledBySender ||
      SessionStatus.canceledByReceiver => true,
      _ => false,
    };
    final isError = status != SessionStatus.finished && ended;

    final String text;
    double? progress;
    if (hashing && status == SessionStatus.waiting) {
      text = t.sendPage.calculatingChecksum(curr: session.hashedFileCount, n: session.files.length);
    } else if (status == SessionStatus.waiting) {
      text = '等待对方接受…';
    } else if (status == SessionStatus.sending) {
      progress = total == 0 ? 0 : done / total;
      text = '${ferryBytes(done)} / ${ferryBytes(total)}  ·  ${(progress * 100).toStringAsFixed(0)}%';
    } else {
      text = switch (status) {
        SessionStatus.declined => t.sendPage.rejected,
        SessionStatus.recipientBusy => t.sendPage.busy,
        SessionStatus.tooManyAttempts => t.sendPage.tooManyAttempts,
        SessionStatus.finished => t.general.finished,
        SessionStatus.finishedWithErrors => session.errorMessage ?? t.progressPage.total.title.finishedError,
        SessionStatus.canceledBySender => t.progressPage.total.title.canceledSender,
        SessionStatus.canceledByReceiver => t.progressPage.total.title.canceledReceiver,
        _ => '',
      };
    }

    final accent = isError ? p.red : p.accent;
    final soft = isError ? p.redBg : p.accentSoft;

    return FerryHover(
      onTap: onOpen,
      builder: (context, hover) => Container(
        padding: const EdgeInsets.fromLTRB(12, 10, 8, 10),
        decoration: BoxDecoration(
          color: soft,
          borderRadius: BorderRadius.circular(12),
          border: Border.all(color: accent.withValues(alpha: hover ? 0.6 : 0.3)),
        ),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Row(
              children: [
                Icon(isError ? Icons.error_outline_rounded : Icons.north_east_rounded, size: 17, color: accent),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    '发送给 ${session.target.alias}',
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 13.5, fontWeight: FontWeight.w700, color: isError ? p.red : p.onAccentSoft),
                  ),
                ),
                if (retryableSession(session.status))
                  IconButton(
                    tooltip: '批量重试未发送的文件',
                    icon: Icon(Icons.refresh, size: 20, color: p.accent),
                    onPressed: () => context.ref.notifier(sendProvider).retryBatch(session.sessionId),
                  ),
                Text('${session.files.length} 项', style: TextStyle(fontSize: 11.5, color: p.text2)),
                const SizedBox(width: 6),
                FerryButton(
                  label: ended ? '关闭' : '取消',
                  style: ended ? FerryButtonStyle.secondary : FerryButtonStyle.danger,
                  compact: true,
                  onTap: ended ? onClose : onCancel,
                ),
              ],
            ),
            const SizedBox(height: 8),
            ClipRRect(
              borderRadius: BorderRadius.circular(3),
              child: LinearProgressIndicator(
                value: ended ? 1 : progress,
                minHeight: 5,
                color: accent,
                backgroundColor: p.card.withValues(alpha: 0.7),
              ),
            ),
            const SizedBox(height: 6),
            Text(
              text,
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: TextStyle(fontSize: 11.5, color: isError ? p.red : p.text2),
            ),
          ],
        ),
      ),
    );
  }
}

/// 蓝牙发送进度卡（只读）。
class _BtProgressCard extends StatelessWidget {
  final BtState state;

  const _BtProgressCard({required this.state});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final pr = state.progress!;
    return Container(
      padding: const EdgeInsets.fromLTRB(12, 10, 12, 10),
      decoration: BoxDecoration(
        color: p.blueBg,
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: p.blue.withValues(alpha: 0.3)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Icon(Icons.bluetooth_rounded, size: 17, color: p.blue),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  '蓝牙发送 ${pr.currentIndex}/${pr.fileCount} · ${pr.fileName}',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(fontSize: 13.5, fontWeight: FontWeight.w700, color: p.blue),
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          ClipRRect(
            borderRadius: BorderRadius.circular(3),
            child: LinearProgressIndicator(value: pr.fraction, minHeight: 5, color: p.blue, backgroundColor: p.card.withValues(alpha: 0.7)),
          ),
          const SizedBox(height: 6),
          Text(
            '${ferryBytes(pr.doneBytes.toInt())} / ${ferryBytes(pr.totalBytes.toInt())}  ·  ${(pr.fraction * 100).toStringAsFixed(0)}%',
            style: TextStyle(fontSize: 11.5, color: p.text2),
          ),
        ],
      ),
    );
  }
}
