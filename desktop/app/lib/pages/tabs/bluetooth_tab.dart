import 'dart:async';

import 'package:flutter/material.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/model/persistence/bt_history_device.dart';
import 'package:localsend_app/provider/bt_provider.dart';
import 'package:localsend_app/provider/settings_provider.dart';
import 'package:localsend_app/widget/dialogs/bt_offer_dialog.dart' show humanSize;
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_isolates/rust/api/bt.dart' as rust_bt;
import 'package:refena_flutter/refena_flutter.dart';

/// 蓝牙页（Ferry v0.7 · Forest Sage）。
///
/// # 这一页只负责「连接」
///
/// 选文件、发文件全部在「发送」页 —— 连接后，蓝牙设备会出现在发送页的
/// 设备列表里（带「蓝牙」标签），点它就发。
///
/// # 这里不持有链路状态
///
/// 所有链路状态都在 [btControllerProvider] 里。
/// 原因（真实踩过的 bug）：切 Tab 时非当前页会被销毁重建。状态若放在 `State` 里，
/// 切走再切回就「变成未连接」，但 Rust 侧的 SPP 连接其实还活着，再点连接就报 `WSA 10048`。
/// 本页只缓存「已配对设备列表」这种可以随时重新读的东西。
class BluetoothTab extends StatefulWidget {
  const BluetoothTab({super.key});

  @override
  State<BluetoothTab> createState() => _BluetoothTabState();
}

class _BluetoothTabState extends State<BluetoothTab> with Refena {
  List<rust_bt.RsBtDevice> _devices = const [];
  bool _loadingDevices = true;
  String? _deviceError;
  bool _available = false;

  @override
  void initState() {
    super.initState();
    _available = rust_bt.btAvailable();
    if (_available) {
      // 不 await：initState 里不能等异步，刷新完会 setState
      unawaited(_refreshDevices());
    }
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      final ctrl = context.ref.notifier(btControllerProvider);
      ctrl.saveDir = context.ref.read(settingsProvider).destination;
      // onOffer 不在这里注册 —— 见 home_page.dart 的 _registerBluetoothOfferHandler。
    });
  }

  Future<void> _refreshDevices() async {
    setState(() {
      _loadingDevices = true;
      _deviceError = null;
    });
    try {
      final list = await rust_bt.btListPairedDevices();
      if (!mounted) return;
      setState(() {
        _devices = list;
        _loadingDevices = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _deviceError = e.toString();
        _loadingDevices = false;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);

    if (!_available) {
      return FerryPage(
        title: '蓝牙',
        children: [
          FerryCard(
            padding: const EdgeInsets.symmetric(vertical: 40, horizontal: 24),
            child: Column(
              children: [
                FerryIconTile(icon: Icons.bluetooth_disabled_rounded, color: p.text3, background: p.fill, size: 52),
                const SizedBox(height: 14),
                Text(
                  '这台电脑没有可用的蓝牙',
                  style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: p.text),
                ),
                const SizedBox(height: 6),
                Text('需要蓝牙适配器，并且在系统设置里打开', style: TextStyle(fontSize: 12.5, color: p.text3)),
              ],
            ),
          ),
        ],
      );
    }

    final state = context.watch(btControllerProvider);

    return FerryPage(
      title: '蓝牙',
      subtitle: '没有 Wi-Fi 时，用蓝牙和手机互传',
      children: [
        _StatusCard(state: state, loading: _loadingDevices, onRefresh: _refreshDevices),
        const SizedBox(height: 14),
        _DeviceList(
          state: state,
          devices: _devices,
          loading: _loadingDevices,
          error: _deviceError,
        ),
      ],
    );
  }
}

/// 状态卡：标题 + 状态胶囊 + 说明 + 刷新列表；传输时显示只读进度。
class _StatusCard extends StatelessWidget {
  final BtState state;
  final bool loading;
  final Future<void> Function() onRefresh;

  const _StatusCard({required this.state, required this.loading, required this.onRefresh});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final connected = state.connected;
    final connecting = state.connectingTo != null;

    final (String pillText, Color pillFg, Color pillBg) = connected
        ? ('已连接${state.peerAlias != null && state.peerAlias!.isNotEmpty ? ' · ${state.peerAlias}' : ''}', p.blue, p.blueBg)
        : connecting
        ? ('正在连接…', p.accent, p.accentSoft)
        : ('未连接', p.text2, p.fill);

    return FerryCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              FerryIconTile(
                icon: connected ? Icons.bluetooth_connected_rounded : Icons.bluetooth_rounded,
                color: connected ? p.blue : p.text2,
                background: connected ? p.blueBg : p.fill,
                size: 42,
              ),
              const SizedBox(width: 14),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Wrap(
                      spacing: 8,
                      runSpacing: 4,
                      crossAxisAlignment: WrapCrossAlignment.center,
                      children: [
                        Text(
                          '蓝牙传输（Ferry SPP）',
                          style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: p.text),
                        ),
                        Container(
                          padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
                          decoration: BoxDecoration(color: pillBg, borderRadius: BorderRadius.circular(20)),
                          child: Row(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              FerryDot(color: pillFg, size: 6),
                              const SizedBox(width: 5),
                              Text(
                                pillText,
                                style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w600, color: pillFg),
                              ),
                            ],
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 4),
                    Text(
                      connected
                          ? '已连上手机。到「发送」页选好文件，点设备列表里带「蓝牙」标签的那一项。'
                          : state.history.isNotEmpty
                          ? (state.autoReconnectPaused
                              ? '本次已手动断开，点下方设备卡片可重新连接并恢复自动重连。'
                              : '已记住常用手机，手机打开 Ferry 后会自动尝试连接；也可以直接点下方连接。')
                          : '先在 Windows 设置里和手机配对，连过一次后下次打开会自动连接。',
                      style: TextStyle(fontSize: 12.5, color: p.text2, height: 1.45),
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 12),
              FerryButton(
                label: '刷新列表',
                icon: Icons.refresh_rounded,
                style: FerryButtonStyle.secondary,
                compact: true,
                onTap: loading ? null : () async => onRefresh(),
              ),
            ],
          ),
          if (state.error != null) ...[
            const SizedBox(height: 12),
            Container(
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(color: p.redBg, borderRadius: BorderRadius.circular(10)),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Icon(Icons.error_outline_rounded, size: 16, color: p.red),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(state.error!, style: TextStyle(fontSize: 12.5, color: p.red)),
                  ),
                ],
              ),
            ),
          ],
          if (state.progress != null) ...[
            const SizedBox(height: 14),
            Text(
              '${state.progress!.direction == "recv" ? "接收" : "发送"} '
              '${state.progress!.currentIndex}/${state.progress!.fileCount} · '
              '${state.progress!.fileName}',
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w600, color: p.text),
            ),
            const SizedBox(height: 8),
            ClipRRect(
              borderRadius: BorderRadius.circular(3),
              child: LinearProgressIndicator(value: state.progress!.fraction, minHeight: 5, color: p.blue, backgroundColor: p.fill),
            ),
            const SizedBox(height: 6),
            Text(
              '${humanSize(state.progress!.doneBytes)} / ${humanSize(state.progress!.totalBytes)}'
              '  ·  ${(state.progress!.fraction * 100).toStringAsFixed(0)}%',
              style: TextStyle(fontSize: 11.5, color: p.text3),
            ),
          ],
          if (state.resultText != null && state.progress == null) ...[
            const SizedBox(height: 10),
            Text(
              state.resultText!,
              style: TextStyle(fontSize: 12.5, color: state.resultIsError ? p.red : p.green),
            ),
          ],
        ],
      ),
    );
  }
}

/// 已配对设备列表。正在连接的设备是 Ferry SPP 对端时高亮。
class _DeviceList extends StatelessWidget {
  final BtState state;
  final List<rust_bt.RsBtDevice> devices;
  final bool loading;
  final String? error;

  const _DeviceList({required this.state, required this.devices, required this.loading, required this.error});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);

    Widget body;
    if (loading) {
      body = Padding(
        padding: const EdgeInsets.symmetric(vertical: 28),
        child: Center(
          child: SizedBox(width: 22, height: 22, child: CircularProgressIndicator(strokeWidth: 2.4, color: p.accent)),
        ),
      );
    } else if (error != null) {
      body = Padding(
        padding: const EdgeInsets.symmetric(vertical: 12),
        child: Text('读取失败：$error', style: TextStyle(fontSize: 12.5, color: p.red)),
      );
    } else if (devices.isEmpty) {
      body = Padding(
        padding: const EdgeInsets.symmetric(vertical: 24),
        child: Column(
          children: [
            Icon(Icons.bluetooth_searching_rounded, size: 30, color: p.text3),
            const SizedBox(height: 8),
            Text(
              '没有已配对的设备',
              style: TextStyle(fontSize: 13, color: p.text2, fontWeight: FontWeight.w500),
            ),
            const SizedBox(height: 4),
            Text('先在 Windows 设置 → 蓝牙和设备 里和手机配对', style: TextStyle(fontSize: 11.5, color: p.text3)),
          ],
        ),
      );
    } else {
      // 当前连着的那台排最前，其次历史最近连接过的设备，再其次系统已连接。
      final sorted = [...devices]..sort((a, b) => _rank(b).compareTo(_rank(a)));
      final historySet = state.history.map((e) => e.normalizedAddress).toSet();
      final peerMac = _peerAddress(devices, state);
      body = Column(
        children: [
          for (final (i, d) in sorted.indexed) ...[
            if (i > 0) const SizedBox(height: 8),
            _DeviceRow(
              device: d,
              state: state,
              isPeer: normalizeBtMac(d.address) == peerMac,
              inHistory: historySet.contains(normalizeBtMac(d.address)),
            ),
          ],
        ],
      );
    }

    return FerryCard(
      padding: const EdgeInsets.fromLTRB(18, 14, 18, 16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          FerryCardHeader(
            title: '已配对的设备',
            trailing: !loading && devices.isNotEmpty ? Text('${devices.length} 台', style: TextStyle(fontSize: 12, color: p.text3)) : null,
          ),
          const SizedBox(height: 12),
          body,
        ],
      ),
    );
  }

  int _rank(rust_bt.RsBtDevice d) {
    final mac = normalizeBtMac(d.address);
    if (mac == _peerAddress(devices, state)) return 1000;
    if (state.connectingTo != null && normalizeBtMac(state.connectingTo!) == mac) return 900;
    final histIdx = state.history.indexWhere((e) => e.normalizedAddress == mac);
    if (histIdx >= 0) return 800 - histIdx;
    if (d.connected) return 10;
    return 0;
  }
}

/// 当前 Ferry SPP 链路的对端是列表里哪一台（返回规范化 MAC）。
String? _peerAddress(List<rust_bt.RsBtDevice> devices, BtState state) {
  if (!state.connected) return null;
  if (state.peerAddress != null && state.peerAddress!.isNotEmpty) {
    final peerMac = normalizeBtMac(state.peerAddress!);
    for (final d in devices) {
      if (normalizeBtMac(d.address) == peerMac) return peerMac;
    }
  }
  final alias = state.peerAlias;
  if (alias != null && alias.isNotEmpty) {
    for (final d in devices) {
      if (d.name == alias) return normalizeBtMac(d.address);
    }
  }
  final connected = devices.where((d) => d.connected).toList();
  return connected.length == 1 ? normalizeBtMac(connected.first.address) : null;
}

class _DeviceRow extends StatelessWidget {
  final rust_bt.RsBtDevice device;
  final BtState state;
  final bool isPeer;
  final bool inHistory;

  const _DeviceRow({
    required this.device,
    required this.state,
    required this.isPeer,
    required this.inHistory,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final isConnecting = state.connectingTo == device.address;

    final Widget trailing;
    if (isConnecting) {
      trailing = SizedBox(width: 20, height: 20, child: CircularProgressIndicator(strokeWidth: 2.2, color: p.accent));
    } else if (isPeer) {
      trailing = FerryButton(
        label: '断开',
        style: FerryButtonStyle.danger,
        compact: true,
        onTap: state.busy ? null : () async => context.ref.notifier(btControllerProvider).disconnect(),
      );
    } else if (state.connected) {
      // 已经连着别的设备：一次只能有一条 SPP 链路。
      trailing = const SizedBox.shrink();
    } else {
      trailing = FerryButton(
        label: '连接',
        style: FerryButtonStyle.soft,
        compact: true,
        onTap: state.connectingTo != null
            ? null
            : () async {
                final ctrl = context.ref.notifier(btControllerProvider);
                ctrl.clearError();
                await ctrl.connect(device);
              },
      );
    }

    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
      decoration: BoxDecoration(
        color: isPeer ? p.blueBg : p.bg.withValues(alpha: p.isDark ? 0.5 : 0.7),
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: isPeer ? p.blue.withValues(alpha: 0.45) : p.border),
      ),
      child: Row(
        children: [
          FerryIconTile(
            icon: isPeer ? Icons.bluetooth_connected_rounded : Icons.smartphone_rounded,
            color: isPeer ? p.blue : p.text2,
            background: isPeer ? p.card : p.fill,
            size: 36,
          ),
          const SizedBox(width: 12),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Flexible(
                      child: Text(
                        device.name,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(fontSize: 13.5, fontWeight: FontWeight.w600, color: p.text),
                      ),
                    ),
                    if (isPeer) ...[
                      const SizedBox(width: 8),
                      FerryTag(text: 'Ferry SPP', color: p.blue, background: p.card),
                    ] else ...[
                      if (inHistory) ...[
                        const SizedBox(width: 8),
                        FerryTag(text: '历史自动连', color: p.accent, background: p.accentSoft),
                      ],
                      if (device.connected) ...[
                        const SizedBox(width: 8),
                        FerryTag(text: '系统已连接', color: p.text2, background: p.fill),
                      ],
                    ],
                  ],
                ),
                const SizedBox(height: 2),
                Text(
                  device.address,
                  style: TextStyle(fontSize: 11.5, fontFamily: 'Consolas', color: p.text3),
                ),
              ],
            ),
          ),
          if (inHistory && !isPeer && !isConnecting) ...[
            const SizedBox(width: 6),
            IconButton(
              tooltip: '移除连接历史',
              icon: Icon(Icons.close_rounded, size: 16, color: p.text3),
              visualDensity: VisualDensity.compact,
              onPressed: () async => context.ref.notifier(btControllerProvider).removeHistory(device.address),
            ),
          ],
          const SizedBox(width: 10),
          trailing,
        ],
      ),
    );
  }
}
