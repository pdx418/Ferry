// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
import 'dart:async';
import 'dart:io';

import 'package:collection/collection.dart';
import 'package:desktop_drop/desktop_drop.dart';
import 'package:flutter/material.dart';
import 'package:localsend_app/config/init.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/gen/assets.gen.dart';
import 'package:localsend_app/gen/strings.g.dart';
import 'package:localsend_app/model/persistence/realtime_message.dart';
import 'package:localsend_app/pages/home_page_controller.dart';
import 'package:localsend_app/pages/tabs/bluetooth_tab.dart';
import 'package:localsend_app/pages/tabs/realtime_tab.dart';
import 'package:localsend_app/pages/tabs/receive_tab.dart';
import 'package:localsend_app/pages/tabs/send_tab.dart';
import 'package:localsend_app/pages/tabs/settings_tab.dart';
import 'package:localsend_app/provider/bt_provider.dart';
import 'package:localsend_app/provider/local_ip_provider.dart';
import 'package:localsend_app/provider/network/server/server_provider.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/provider/realtime_hub_provider.dart';
import 'package:localsend_app/provider/selection/selected_sending_files_provider.dart';
import 'package:localsend_app/provider/settings_provider.dart';
import 'package:localsend_app/util/native/cross_file_converters.dart';
import 'package:localsend_app/util/ui/snackbar.dart';
import 'package:localsend_app/widget/dialogs/bt_offer_dialog.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/outbox_dialog.dart';
import 'package:localsend_app/widget/quick_send.dart';
import 'package:localsend_app/widget/responsive_builder.dart';
import 'package:localsend_isolates/isolate.dart';
import 'package:localsend_isolates/rust/api/bt.dart' as rust_bt;
import 'package:refena_flutter/refena_flutter.dart';

enum HomeTab {
  receive(Icons.download_rounded),
  send(Icons.send_rounded),
  realtime(Icons.chat_bubble_outline_rounded),
  // Ferry patch: 蓝牙作为独立一页。
  // 只有 Windows 上有实现（Rust 侧的 bt 模块是 cfg(target_os = "windows")），
  // 其他平台点进来会显示「没有可用的蓝牙」。
  bluetooth(Icons.bluetooth_rounded),
  settings(Icons.settings_outlined)
  ;

  const HomeTab(this.icon);

  final IconData icon;

  String get label {
    switch (this) {
      case HomeTab.receive:
        return t.receiveTab.title;
      case HomeTab.send:
        return t.sendTab.title;
      case HomeTab.realtime:
        return '实时';
      case HomeTab.bluetooth:
        // 没有专门的翻译 key，直接用固定文案
        return '蓝牙';
      case HomeTab.settings:
        return t.settingsTab.title;
    }
  }
}

class HomePage extends StatefulWidget {
  final HomeTab initialTab;

  /// It is important for the initializing step
  /// because the first init clears the cache
  final bool appStart;

  const HomePage({
    required this.initialTab,
    required this.appStart,
    super.key,
  });

  @override
  State<HomePage> createState() => _HomePageState();
}

class _HomePageState extends State<HomePage> with Refena, WidgetsBindingObserver {
  final _realtimeDraft = RealtimeDraft();

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state != AppLifecycleState.resumed) {
      // 最小化/隐藏时可能没有下一帧，立即停止标已读。
      ref.notifier(realtimeHubProvider).setViewingTab(false);
    } else if (mounted) {
      setState(() {});
    }
  }

  bool _dragAndDropIndicator = false;
  Timer? _windowsNetWatchTimer;
  bool _netWatchBusy = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);

    ensureRef((ref) async {
      ref.redux(homePageControllerProvider).dispatch(ChangeTabAction(widget.initialTab));

      // ★ 蓝牙接收确认框挂在这里，不是挂在 BluetoothTab 上。
      //
      // HomePage 用 PageView，切到别的 Tab 时 BluetoothTab 会被 dispose。
      // 回调如果挂在它身上，「连着蓝牙 → 切到发送页 → 手机发文件过来」
      // 就会因为 mounted == false 而弹不出框，手机那边一直等确认。
      //
      // HomePage 从启动到退出一直活着，挂在这里才稳。
      _registerBluetoothOfferHandler(ref);
      ferryBox.start(ref, (message) {
        if (mounted) context.showSnackBar(message);
      });

      registerQuickSend(context);
      await postInit(context, ref, widget.appStart);

      if (mounted) {
        _startWindowsNetworkWatcher(ref);
        try {
          if (rust_bt.btAvailable()) {
            ref.notifier(btControllerProvider).startAutoConnectLoop();
          }
        } catch (_) {}
      }
    });
  }

  /// Windows 上 `connectivity_plus` 未启用监听；每 4 秒低开销复查活跃物理网卡，
  /// 仅当 IP 列表确实变化（插拔网线 / 切 USB 共享 / 开关代理）时刷新 UI 并重绑组播。
  void _startWindowsNetworkWatcher(Ref ref) {
    if (!Platform.isWindows) return;
    _windowsNetWatchTimer?.cancel();
    _windowsNetWatchTimer = Timer.periodic(const Duration(seconds: 4), (_) async {
      if (!mounted || _netWatchBusy) return;
      _netWatchBusy = true;
      try {
        final prev = ref.read(localIpProvider);
        final prevIps = prev.localIps;
        await ref.redux(localIpProvider).dispatchAsync(FetchLocalIpAction());
        final nextIps = ref.read(localIpProvider).localIps;
        if (prev.initialized && !const ListEquality<String>().equals(prevIps, nextIps)) {
          try {
            ref.redux(parentIsolateProvider).dispatch(IsolateDiscoveryRestartAction());
          } catch (_) {}
        }
      } catch (_) {
      } finally {
        _netWatchBusy = false;
      }
    });
  }

  /// 注册「收到蓝牙 OFFER 时弹确认框」的回调。
  ///
  /// 只有 Windows 有蓝牙实现；别的平台 `btAvailable()` 返回 false，
  /// 这里直接跳过，免得在手机端/web 上白跑一遍。
  void _registerBluetoothOfferHandler(Ref ref) {
    try {
      if (!rust_bt.btAvailable()) return;
    } catch (_) {
      // 拿不到蓝牙状态就当不可用
      return;
    }

    final ctrl = ref.notifier(btControllerProvider);
    ctrl.saveDir = ref.read(settingsProvider).destination;
    ctrl.onOffer = (offer) async {
      if (!mounted) return;

      // 「实时」消息直达（纯文字 / 单图 / 图片+配文）：免确认接收并写入实时对话流。
      if (BtController.isRealtimeOffer(offer)) {
        final hub = ref.notifier(realtimeHubProvider);
        final imgDir = await hub.ensureImagesDir();
        final res = await ctrl.acceptRealtimeOffer(offer, imageDir: imgDir);
        if (!mounted || res == null) return;
        final alias = offer.alias.isNotEmpty ? offer.alias : (ctrl.state.peerAlias ?? '蓝牙手机');
        if (res.imageFile != null) {
          await hub.addIncomingImage(
            senderAlias: alias,
            channel: '蓝牙',
            imageFile: res.imageFile!,
            caption: res.text,
          );
        } else if (res.text.trim().isNotEmpty) {
          await hub.addIncomingText(
            senderAlias: alias,
            channel: '蓝牙',
            text: res.text,
          );
        }
        return;
      }

      // Ferry patch: 先看「自动接受（蓝牙）」。
      //
      // 之前这个开关不存在，蓝牙收到的文件**永远**弹确认框；用户在设置页
      // 点开的「自动保存」其实只作用于局域网那条通道（见
      // receive_controller.dart 里 quickSave 的消费点）。
      //
      // 这里现读 settings，不缓存 —— 用户可能在弹框前刚改过设置。
      final auto = ref.read(settingsProvider).quickSaveBluetooth;
      if (auto) {
        ctrl.saveDir = ref.read(settingsProvider).destination;
        await ctrl.acceptAndReceive(offer);
        return;
      }

      // 用 HomePage 的 context，它一直在
      await showBtOfferDialog(context, ref, offer);
    };
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _realtimeDraft.dispose();
    unregisterQuickSend();
    ferryBox.stop();
    _windowsNetWatchTimer?.cancel();
    _windowsNetWatchTimer = null;
    // 把回调摘掉，避免程序退出后还有东西往里调
    try {
      if (rust_bt.btAvailable()) {
        ref.notifier(btControllerProvider).onOffer = null;
      }
    } catch (_) {
      // dispose 阶段拿不到 ref 也无所谓，进程都要结束了
    }
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    Translations.of(context); // rebuild on locale change
    final vm = context.watch(homePageControllerProvider);
    final realtime = context.watch(realtimeHubProvider);
    final viewing = vm.currentTab == HomeTab.realtime && ModalRoute.isCurrentOf(context) == true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      ref.notifier(realtimeHubProvider).setViewingTab(viewing && WidgetsBinding.instance.lifecycleState == AppLifecycleState.resumed);
    });

    return DropTarget(
      onDragEntered: (_) {
        setState(() {
          _dragAndDropIndicator = true;
        });
      },
      onDragExited: (_) {
        setState(() {
          _dragAndDropIndicator = false;
        });
      },
      onDragDone: (event) async {
        // the drop may contain a mix of files and directories
        final droppedDirectories = event.files.where((file) => Directory(file.path).existsSync()).toList();
        final droppedFiles = event.files.where((file) => !Directory(file.path).existsSync()).toList();

        for (final directory in droppedDirectories) {
          await ref.redux(selectedSendingFilesProvider).dispatchAsync(AddDirectoryAction(directory.path));
        }

        if (droppedFiles.isNotEmpty) {
          await ref
              .redux(selectedSendingFilesProvider)
              .dispatchAsync(
                AddFilesAction(
                  files: droppedFiles,
                  converter: CrossFileConverters.convertXFile,
                ),
              );
        }
        vm.changeTab(HomeTab.send);
      },
      child: ResponsiveBuilder(
        builder: (sizingInformation) {
          return Scaffold(
            body: Row(
              children: [
                if (!sizingInformation.isMobile)
                  _FerrySidebar(
                    currentTab: vm.currentTab,
                    realtimeUnread: realtime.unreadCount,
                    onTabSelected: (tab) => vm.changeTab(tab),
                  ),
                Expanded(
                  child: SafeArea(
                    left: sizingInformation.isMobile,
                    child: Stack(
                      children: [
                        // Ferry patch (v0.6): AnimatedSwitcher 包住当前页，
                        // 切 Tab 时 220ms 淡入 + 轻微上滑，替代 PageView 的生硬跳切。
                        //
                        // 注意 PageView 还保留着（拖放、键盘导航依赖它的 controller），
                        // 只是视觉上用 Offstage 隐藏、由 AnimatedSwitcher 播放当前页。
                        Column(
                          children: [
                            const OutboxNotice(),
                            Expanded(
                              child: AnimatedSwitcher(
                                  duration: const Duration(milliseconds: 220),
                                  switchInCurve: Curves.easeOutCubic,
                                  transitionBuilder: (child, animation) {
                                    return FadeTransition(
                                      opacity: animation,
                                      child: SlideTransition(
                                        position: Tween<Offset>(
                                          begin: const Offset(0, 0.02),
                                          end: Offset.zero,
                                        ).animate(animation),
                                        child: child,
                                      ),
                                    );
                                  },
                                  child: KeyedSubtree(
                                    key: ValueKey<HomeTab>(vm.currentTab),
                                    child: _pageFor(vm.currentTab),
                                  ),
                                ),
                            ),
                          ],
                        ),
                        if (_dragAndDropIndicator) const _DropOverlay(),
                        if (vm.currentTab != HomeTab.realtime && realtime.toastIncoming != null)
                          RealtimeIncomingToast(
                            msg: realtime.toastIncoming!,
                            onCopy: () async {
                              final msg = realtime.toastIncoming!;
                              final ok = await ref.notifier(realtimeHubProvider).copyMessage(msg);
                              ref.notifier(realtimeHubProvider).dismissToast(msg.id);
                              if (context.mounted) {
                                context.showSnackBar(
                                  ok ? (msg.type == RealtimeType.image ? '已复制图片到剪贴板' : '已复制到剪贴板') : '复制失败',
                                );
                              }
                            },
                            onOpen: () {
                              ref.notifier(realtimeHubProvider).dismissToast();
                              vm.changeTab(HomeTab.realtime);
                            },
                            onDismiss: () => ref.notifier(realtimeHubProvider).dismissToast(),
                          ),
                      ],
                    ),
                  ),
                ),
              ],
            ),
            bottomNavigationBar: sizingInformation.isMobile
                ? NavigationBar(
                    selectedIndex: vm.currentTab.index,
                    onDestinationSelected: (index) => vm.changeTab(HomeTab.values[index]),
                    destinations: HomeTab.values.map((tab) {
                      return NavigationDestination(icon: Icon(tab.icon), label: tab.label);
                    }).toList(),
                  )
                : null,
          );
        },
      ),
    );
  }

  /// 当前 Tab 对应的页面。
  ///
  /// 从 PageView 的 children 里抽出来单独写，是因为 AnimatedSwitcher
  /// 需要按 key 切换；PageView 保留是为了兼容 vm.controller。
  Widget _pageFor(HomeTab tab) {
    switch (tab) {
      case HomeTab.receive:
        return const ReceiveTab();
      case HomeTab.send:
        return const SendTab();
      case HomeTab.realtime:
        return RealtimeTab(draft: _realtimeDraft);
      case HomeTab.bluetooth:
        return const BluetoothTab();
      case HomeTab.settings:
        return const SettingsTab();
    }
  }
}

/// Ferry v0.7 自定义侧边栏（Forest Sage）。
///
/// 结构：Logo + 「Ferry」 → 4 个导航项 → 底部状态区（局域网 / 蓝牙 / 主题）。
/// 选中态 = accentSoft 圆角底 + 左侧 3.5px accent 指示条。
///
/// 窄屏由 ResponsiveBuilder 的 isMobile 分支走 bottomNavigationBar，不显示本组件。
class _FerrySidebar extends StatelessWidget {
  final HomeTab currentTab;
  final int realtimeUnread;
  final ValueChanged<HomeTab> onTabSelected;

  const _FerrySidebar({
    required this.currentTab,
    required this.realtimeUnread,
    required this.onTabSelected,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);

    return Container(
      width: 208,
      decoration: BoxDecoration(
        color: p.sidebar,
        border: Border(right: BorderSide(color: p.border)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          const SizedBox(height: 22),
          Padding(
            padding: const EdgeInsets.symmetric(horizontal: 20),
            child: Row(
              children: [
                // 用真实的应用图标（assets/img/logo-256.png），不要再用
                // Icons.sync_alt_rounded 画一个假的 —— 那样换图标时这里不会跟着变。
                ClipRRect(
                  borderRadius: BorderRadius.circular(9),
                  child: Assets.img.logo256.image(
                    width: 30,
                    height: 30,
                    fit: BoxFit.cover,
                  ),
                ),
                const SizedBox(width: 10),
                Text(
                  'Ferry',
                  style: TextStyle(fontSize: 18, fontWeight: FontWeight.w800, color: p.text, letterSpacing: 0.2),
                ),
              ],
            ),
          ),
          const SizedBox(height: 26),
          // 左侧主导航：单一滑动森绿高亮底 + 左侧指示条，切换丝滑且无双框重影。
          SizedBox(
            height: HomeTab.values.length * _SidebarItem.rowExtent,
            child: Stack(
              children: [
                AnimatedPositioned(
                  duration: const Duration(milliseconds: 220),
                  curve: Curves.easeOutCubic,
                  left: 12,
                  right: 12,
                  top: HomeTab.values.indexOf(currentTab) * _SidebarItem.rowExtent + 2,
                  height: _SidebarItem.itemHeight,
                  child: IgnorePointer(
                    child: Container(
                      decoration: BoxDecoration(
                        color: p.accentSoft,
                        borderRadius: BorderRadius.circular(10),
                      ),
                      child: Align(
                        alignment: Alignment.centerLeft,
                        child: Container(
                          width: 3.5,
                          height: 20,
                          decoration: BoxDecoration(
                            color: p.accent,
                            borderRadius: const BorderRadius.horizontal(right: Radius.circular(3)),
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
                Column(
                  children: HomeTab.values.map((tab) {
                    return _SidebarItem(
                      tab: tab,
                      selected: tab == currentTab,
                      badge: tab == HomeTab.realtime ? realtimeUnread : 0,
                      onTap: () => onTabSelected(tab),
                    );
                  }).toList(),
                ),
              ],
            ),
          ),
          const Spacer(),
          Divider(height: 1, thickness: 1, color: p.border, indent: 16, endIndent: 16),
          const SizedBox(height: 8),
          const _LanStatusBar(),
          _BtStatusBar(onTap: () => onTabSelected(HomeTab.bluetooth)),
          const SizedBox(height: 4),
          const Padding(
            padding: EdgeInsets.fromLTRB(16, 0, 16, 14),
            child: _ThemeToggle(),
          ),
        ],
      ),
    );
  }
}

class _SidebarItem extends StatelessWidget {
  static const double itemHeight = 40;
  static const double rowExtent = 44;

  final HomeTab tab;
  final bool selected;
  final int badge;
  final VoidCallback onTap;

  const _SidebarItem({
    required this.tab,
    required this.selected,
    required this.onTap,
    this.badge = 0,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);

    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 2),
      child: FerryHover(
        onTap: onTap,
        builder: (context, hover) => SizedBox(
          height: itemHeight,
          child: Row(
            children: [
              const SizedBox(width: 14),
              Icon(tab.icon, size: 19, color: selected ? p.accent : (hover ? p.text : p.text2)),
              const SizedBox(width: 12),
              AnimatedDefaultTextStyle(
                duration: const Duration(milliseconds: 180),
                curve: Curves.easeOutCubic,
                style: TextStyle(
                  fontSize: 14,
                  fontWeight: selected ? FontWeight.w700 : FontWeight.w500,
                  color: selected ? p.onAccentSoft : (hover ? p.text : p.text2),
                ),
                child: Text(tab.label),
              ),
              if (badge > 0) ...[
                const Spacer(),
                Container(
                  padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 1),
                  decoration: BoxDecoration(
                    color: p.accent,
                    borderRadius: BorderRadius.circular(20),
                  ),
                  child: Text(
                    badge > 99 ? '99+' : '$badge',
                    style: const TextStyle(fontSize: 10.5, fontWeight: FontWeight.w700, color: Colors.white),
                  ),
                ),
                const SizedBox(width: 12),
              ],
            ],
          ),
        ),
      ),
    );
  }
}

/// 局域网状态：点击切换监听（开 ↔ 停）。
class _LanStatusBar extends StatelessWidget {
  const _LanStatusBar();

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final server = context.watch(serverProvider);
    final online = server != null;
    final port = server?.port ?? context.watch(settingsProvider.select((s) => s.port));

    return _StatusBar(
      dotColor: online ? p.green : p.text3,
      text: online ? '$port 监听中' : '局域网已暂停',
      textColor: online ? p.text : p.text3,
      tooltip: online ? '点击停止局域网接收' : '点击开启局域网接收',
      onTap: () async {
        final notifier = context.ref.notifier(serverProvider);
        try {
          if (online) {
            await notifier.stopServer();
          } else {
            await notifier.startServerFromSettings();
          }
        } catch (e) {
          if (context.mounted) {
            ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(e.toString())));
          }
        }
      },
    );
  }
}

/// 蓝牙状态：点击跳到蓝牙页。
class _BtStatusBar extends StatelessWidget {
  final VoidCallback onTap;

  const _BtStatusBar({required this.onTap});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final bt = context.watch(btControllerProvider);
    final connected = bt.connected;
    final alias = bt.peerAlias;

    return _StatusBar(
      dotColor: connected ? p.blue : p.text3,
      text: connected ? (alias != null && alias.isNotEmpty ? '蓝牙 · $alias' : '蓝牙已连') : '蓝牙未连',
      textColor: connected ? p.text : p.text3,
      tooltip: '打开蓝牙页',
      onTap: onTap,
    );
  }
}

class _StatusBar extends StatelessWidget {
  final Color dotColor;
  final String text;
  final Color textColor;
  final String tooltip;
  final VoidCallback onTap;

  const _StatusBar({
    required this.dotColor,
    required this.text,
    required this.textColor,
    required this.tooltip,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 1),
      child: Tooltip(
        message: tooltip,
        waitDuration: const Duration(milliseconds: 600),
        child: FerryHover(
          onTap: onTap,
          builder: (context, hover) => Container(
            height: 32,
            padding: const EdgeInsets.symmetric(horizontal: 10),
            decoration: BoxDecoration(
              color: hover ? p.fill : Colors.transparent,
              borderRadius: BorderRadius.circular(8),
            ),
            child: Row(
              children: [
                FerryDot(color: dotColor),
                const SizedBox(width: 9),
                Expanded(
                  child: Text(
                    text,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 12.5, color: textColor, fontWeight: FontWeight.w500),
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

/// 紧凑的浅 / 深色切换。
class _ThemeToggle extends StatelessWidget {
  const _ThemeToggle();

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final isDark = Theme.of(context).brightness == Brightness.dark;

    Widget seg(IconData icon, bool active, ThemeMode mode, String tip) {
      return Expanded(
        child: Tooltip(
          message: tip,
          waitDuration: const Duration(milliseconds: 600),
          child: FerryHover(
            onTap: active
                ? null
                : () async {
                    await context.ref.notifier(settingsProvider).setTheme(mode);
                    await updateSystemOverlayStyleWithBrightness(mode == ThemeMode.dark ? Brightness.dark : Brightness.light);
                  },
            cursor: SystemMouseCursors.click,
            builder: (context, hover) => SizedBox(
              height: 26,
              child: Center(
                child: Icon(icon, size: 15, color: active ? p.accent : (hover ? p.text : p.text3)),
              ),
            ),
          ),
        ),
      );
    }

    return Container(
      padding: const EdgeInsets.all(3),
      decoration: BoxDecoration(color: p.fill, borderRadius: BorderRadius.circular(10)),
      child: SizedBox(
        height: 26,
        child: Stack(
          children: [
            AnimatedAlign(
              duration: const Duration(milliseconds: 210),
              curve: Curves.easeOutCubic,
              alignment: isDark ? Alignment.centerRight : Alignment.centerLeft,
              child: FractionallySizedBox(
                widthFactor: 0.5,
                heightFactor: 1.0,
                child: IgnorePointer(
                  child: DecoratedBox(
                    decoration: BoxDecoration(
                      color: p.card,
                      borderRadius: BorderRadius.circular(7),
                      boxShadow: !p.isDark
                          ? const [BoxShadow(color: Color(0x14142E24), blurRadius: 4, offset: Offset(0, 1))]
                          : null,
                    ),
                  ),
                ),
              ),
            ),
            Row(
              children: [
                seg(Icons.light_mode_outlined, !isDark, ThemeMode.light, '浅色'),
                seg(Icons.dark_mode_outlined, isDark, ThemeMode.dark, '深色'),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

/// 拖文件进窗口时的全屏提示。
class _DropOverlay extends StatelessWidget {
  const _DropOverlay();

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Container(
      color: p.bg.withValues(alpha: 0.94),
      padding: const EdgeInsets.all(24),
      child: Container(
        decoration: BoxDecoration(
          color: p.accentSoft,
          borderRadius: BorderRadius.circular(20),
          border: Border.all(color: p.accent, width: 2),
        ),
        child: Center(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(Icons.file_download_outlined, size: 64, color: p.accent),
              const SizedBox(height: 16),
              Text(
                t.sendTab.placeItems,
                style: TextStyle(fontSize: 17, fontWeight: FontWeight.w700, color: p.onAccentSoft),
              ),
              const SizedBox(height: 6),
              Text('松手后加入「发送」列表', style: TextStyle(fontSize: 12.5, color: p.text2)),
            ],
          ),
        ),
      ),
    );
  }
}
