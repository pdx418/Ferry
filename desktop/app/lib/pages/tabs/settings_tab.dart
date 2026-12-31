// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/gen/strings.g.dart';
import 'package:localsend_app/model/persistence/color_mode.dart';
import 'package:localsend_app/pages/changelog_page.dart';
import 'package:localsend_app/pages/remote/remote_page.dart';
import 'package:localsend_app/pages/settings/network_interfaces_page.dart';
import 'package:localsend_app/pages/tabs/settings_tab_controller.dart';
import 'package:localsend_app/pages/tabs/settings_tab_vm.dart';
import 'package:localsend_app/provider/network/server/server_provider.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/provider/persistence_provider.dart';
import 'package:localsend_app/provider/realtime_hub_provider.dart';
import 'package:localsend_app/provider/receive_history_provider.dart';
import 'package:localsend_app/provider/remote/remote_runtime.dart';
import 'package:localsend_app/provider/settings_provider.dart';
import 'package:localsend_app/provider/version_provider.dart';
import 'package:localsend_app/util/alias_generator.dart';
import 'package:localsend_app/util/device_type_ext.dart';
import 'package:localsend_app/util/i18n.dart';
import 'package:localsend_app/util/native/directories.dart';
import 'package:localsend_app/util/native/macos_channel.dart';
import 'package:localsend_app/util/native/pick_directory_path.dart';
import 'package:localsend_app/util/native/platform_check.dart';
import 'package:localsend_app/widget/dialogs/encryption_disabled_notice.dart';
import 'package:localsend_app/widget/dialogs/pin_dialog.dart';
import 'package:localsend_app/widget/dialogs/quick_save_from_favorites_notice.dart';
import 'package:localsend_app/widget/ferry_setting_links.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/outbox_dialog.dart';
import 'package:localsend_app/widget/quick_send.dart';
import 'package:localsend_app/widget/remote_transfers.dart';
import 'package:localsend_app/widget/remote_ui.dart';
import 'package:localsend_isolates/constants.dart';
import 'package:localsend_isolates/model/device.dart';
import 'package:refena_flutter/refena_flutter.dart';
import 'package:routerino/routerino.dart';

enum _SettingsSection {
  home('设置'),
  rules('免确认设置'),
  general('外观与偏好'),
  receive('接收与保存'),
  network('本地与蓝牙')
  ;

  final String title;
  const _SettingsSection(this.title);
}

class SettingsTab extends StatefulWidget {
  const SettingsTab();

  @override
  State<SettingsTab> createState() => _SettingsTabState();
}

class _SettingsTabState extends State<SettingsTab> {
  _SettingsSection _section = _SettingsSection.home;
  void open(_SettingsSection section) => setState(() => _section = section);

  @override
  Widget build(BuildContext context) => ViewModelBuilder(
    provider: (ref) => settingsTabControllerProvider,
    builder: (context, vm) {
      final p = FerryPalette.ofContext(context);
      final version = context.ref
          .watch(versionProvider)
          .maybeWhen(
            data: (v) => 'Ferry ${v.version}',
            orElse: () => 'Ferry',
          );
      return KeyedSubtree(
        key: ValueKey(_section),
        child: FerryPage(
          title: _section.title,
          trailing: _section == _SettingsSection.home
              ? Text(version, style: TextStyle(fontSize: 12, color: p.text3))
              : FerryButton(
                  label: '返回设置',
                  icon: Icons.arrow_back_rounded,
                  compact: true,
                  style: FerryButtonStyle.secondary,
                  onTap: () => open(_SettingsSection.home),
                ),
          children: [
            switch (_section) {
              _SettingsSection.home => ListenableBuilder(
                listenable: Listenable.merge([ferryRemote, ferryBox]),
                builder: (context, _) {
                  final remote = ferryRemote.state;
                  final prefs = context.ref.read(persistenceProvider);
                  final count = ferryBox.loaded ? ferryBox.store.jobs.length : 0;
                  final sending = _lines.keys.where(prefs.skipSendConfirmation).length;
                  final receiving = _lines.keys.where((id) => _receives(vm, id)).length;
                  return Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      FerryLinkGroup('收发与保存', [
                        FerrySettingLink(Icons.bolt_outlined, '免确认设置', '直接发送 $sending/4 · 自动接收 $receiving/4', () => open(_SettingsSection.rules)),
                        FerrySettingLink(Icons.folder_outlined, '接收与保存', '保存位置、接收历史保留数量', () => open(_SettingsSection.receive)),
                        FerrySettingLink(Icons.schedule_rounded, '待发送', '管理待发任务和上线自动发送', () => openOutbox(context), value: '$count 项'),
                      ]),
                      FerryLinkGroup('设备与连接', [
                        if (Platform.isWindows) ...[
                          FerrySettingLink(Icons.language_rounded, '远程互传', '国内线路、国外线路、个人自建', () => openRemoteSettings(context)),
                          FerrySettingLink(
                            Icons.devices_rounded,
                            '绑定设备',
                            '分线路配对、改名和解绑',
                            () => openDevicePairing(context),
                            value: '${remote.targets.length} 个绑定',
                          ),
                          FerrySettingLink(
                            Icons.pie_chart_outline_rounded,
                            '线路用量与限制',
                            'EMQX ${remoteBudget(remote.emqxLimit)} · ${remote.personal ? "个人自建" : "Cloudflare"} ${remoteBudget(remote.limit)} / 月',
                            () => openRemoteTraffic(context),
                          ),
                          if (remote.tasks.isNotEmpty)
                            FerrySettingLink(Icons.swap_horiz_rounded, '远程传输', '查看待处理任务和进度', () => openRemoteTransfers(context)),
                        ],
                        FerrySettingLink(Icons.wifi_rounded, '本地与蓝牙', '管理本机名称、局域网监听和网络接口', () => open(_SettingsSection.network)),
                      ]),
                      FerryLinkGroup('偏好', [
                        FerrySettingLink(
                          Icons.light_mode_outlined,
                          '外观与偏好',
                          '主题、语言和动画',
                          () => open(_SettingsSection.general),
                          value: p.isDark ? '深色' : '浅色',
                        ),
                        FerrySettingLink(
                          Icons.info_outline_rounded,
                          '关于 Ferry',
                          '版本信息与更新记录',
                          () => context.push(() => const ChangelogPage()),
                          value: version,
                        ),
                      ]),
                    ],
                  );
                },
              ),
              _SettingsSection.rules => _PermissionMatrix(vm),
              _SettingsSection.receive => _ReceiveSection(vm: vm),
              _SettingsSection.general => _GeneralSection(vm: vm),
              _SettingsSection.network => _NetworkSection(vm: vm),
            },
          ],
        ),
      );
    },
  );
}

Map<String, String> get _lines => {'lan': '局域网', 'bt': '蓝牙', 'cloud': ferryRemote.state.personal ? '个人自建直连' : 'Cloudflare 直连', 'emqx': 'EMQX 直连'};
bool _receives(SettingsTabVm vm, String id) => switch (id) {
  'lan' => vm.settings.quickSave,
  'bt' => vm.settings.quickSaveBluetooth,
  _ => ferryRemote.receivesOn(id),
};

class _PermissionMatrix extends StatefulWidget {
  final SettingsTabVm vm;
  const _PermissionMatrix(this.vm);
  @override
  State<_PermissionMatrix> createState() => _PermissionMatrixState();
}

class _PermissionMatrixState extends State<_PermissionMatrix> {
  Future<void> receive(String id, bool value) async {
    final ref = context.ref;
    if (value &&
        !await confirmRemote(context, '允许${_lines[id]}自动接收？', switch (id) {
          'lan' => '局域网中的设备可直接发文件到你的保存目录。请仅在可信网络内开启。',
          'bt' => '已连接的蓝牙设备可直接发文件到你的保存目录。',
          _ => '只对这条线路当前已绑定的设备生效。将关闭每次询问接收目录。',
        }, '允许')) {
      return;
    }
    if (!mounted) return;
    switch (id) {
      case 'lan':
        if (value && widget.vm.settings.quickSaveFromFavorites) {
          await ref.notifier(settingsProvider).setQuickSaveFromFavorites(false);
        }
        await ref.notifier(settingsProvider).setQuickSave(value);
      case 'bt':
        await ref.notifier(settingsProvider).setQuickSaveBluetooth(value);
      default:
        ferryRemote.setReceiveLine(id, value);
    }
  }

  @override
  Widget build(BuildContext context) {
    final prefs = context.ref.read(persistenceProvider);
    final p = FerryPalette.ofContext(context);
    return ListenableBuilder(
      listenable: ferryRemote,
      builder: (context, _) => Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          _Group(
            children: [
              Table(
                columnWidths: const {0: FlexColumnWidth(), 1: FixedColumnWidth(84), 2: FixedColumnWidth(84)},
                defaultVerticalAlignment: TableCellVerticalAlignment.middle,
                children: [
                  TableRow(
                    children: [
                      for (final name in ['传输方式', '直接发送', '自动接收'])
                        Padding(
                          padding: const EdgeInsets.symmetric(vertical: 12),
                          child: Text(
                            name,
                            textAlign: name == '传输方式' ? TextAlign.left : TextAlign.center,
                            style: TextStyle(fontSize: 13, color: p.text2),
                          ),
                        ),
                    ],
                  ),
                  for (final e in _lines.entries)
                    TableRow(
                      decoration: BoxDecoration(
                        border: Border(top: BorderSide(color: p.border)),
                      ),
                      children: [
                        Padding(
                          padding: const EdgeInsets.symmetric(vertical: 18),
                          child: Text(
                            e.value,
                            style: TextStyle(fontWeight: FontWeight.w600, color: p.text),
                          ),
                        ),
                        Center(
                          child: Semantics(
                            label: '${e.value}直接发送',
                            child: FerrySwitch(
                              value: prefs.skipSendConfirmation(e.key),
                              onChanged: (v) async {
                                await prefs.setSkipSendConfirmation(e.key, v);
                                if (mounted) setState(() {});
                              },
                            ),
                          ),
                        ),
                        Center(
                          child: Tooltip(
                            message: _available(e.key) ? '自动接收' : '请先在这条线路绑定设备',
                            child: Semantics(
                              label: '${e.value}自动接收',
                              child: FerrySwitch(
                                value: _receives(widget.vm, e.key),
                                onChanged: !_available(e.key) ? null : (v) => remoteAction(context, () => receive(e.key, v)),
                              ),
                            ),
                          ),
                        ),
                      ],
                    ),
                ],
              ),
            ],
          ),
          Text('点击在线设备后，直接发送可跳过本机发送确认。远程自动接收只对当前绑定设备生效。中转、计费网络、接收 PIN 和实时消息仍按各自规则处理。', style: TextStyle(fontSize: 13, height: 1.6, color: p.text2)),
        ],
      ),
    );
  }

  bool _available(String id) => id == 'lan' || id == 'bt' || ferryRemote.state.targets.any((p) => p.line == id);
}

class _HistoryLimitRow extends StatefulWidget {
  const _HistoryLimitRow();
  @override
  State<_HistoryLimitRow> createState() => _HistoryLimitRowState();
}

class _HistoryLimitRowState extends State<_HistoryLimitRow> {
  Future<void> edit(int current) async {
    var draft = current.toString();
    final result = await showDialog<int>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, refresh) {
          final n = int.tryParse(draft);
          final valid = n != null && n >= 1 && n <= 5000;
          return AlertDialog(
            title: const Text('保留多少条接收历史？'),
            content: TextFormField(
              initialValue: current.toString(),
              autofocus: true,
              keyboardType: TextInputType.number,
              onChanged: (s) => refresh(() => draft = s.trim()),
              decoration: InputDecoration(
                labelText: '保留条数',
                errorText: valid ? null : '请输入 1 至 5000 的整数',
                helperText: '保存后立即移除多余的旧记录，保留实际文件。',
                helperMaxLines: 3,
              ),
            ),
            actions: [
              TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('取消')),
              FilledButton(onPressed: valid ? () => Navigator.pop(ctx, n) : null, child: const Text('保存')),
            ],
          );
        },
      ),
    );
    if (result == null || !mounted) return;
    await context.redux(receiveHistoryProvider).dispatchAsync(SetHistoryLimitAction(result));
    if (mounted) setState(() {});
  }

  @override
  Widget build(BuildContext context) {
    final count = context.ref.read(persistenceProvider).historyLimit;
    return FerryLinkGroup('接收历史', [FerrySettingLink(Icons.history_rounded, '保留条数', '超出后清理最早的记录，文件保留', () => edit(count), value: '$count 条')]);
  }
}

/// 一组设置：卡片 + 若干行（最后一行不画分隔线）。
class _Group extends StatelessWidget {
  final String? title;
  final List<Widget> children;

  const _Group({required this.children, this.title});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Padding(
      padding: const EdgeInsets.only(bottom: 14),
      child: FerryCard(
        padding: const EdgeInsets.fromLTRB(18, 8, 18, 8),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            if (title != null)
              Padding(
                padding: const EdgeInsets.only(top: 6, bottom: 2),
                child: Text(
                  title!,
                  style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: p.text3, letterSpacing: 0.3),
                ),
              ),
            ...children,
          ],
        ),
      ),
    );
  }
}

/// [_Group] 的子行列表里，把最后一行的分隔线去掉。
List<Widget> _rows(List<Widget?> rows) {
  final list = rows.whereType<Widget>().toList();
  if (list.isEmpty) return list;
  final last = list.last;
  if (last is FerrySwitchRow) {
    list[list.length - 1] = FerrySwitchRow(
      label: last.label,
      description: last.description,
      value: last.value,
      onChanged: last.onChanged,
      divider: false,
    );
  } else if (last is FerrySettingRow) {
    list[list.length - 1] = FerrySettingRow(label: last.label, description: last.description, trailing: last.trailing, divider: false);
  }
  return list;
}

// ---------------------------------------------------------------------------
// 通用
// ---------------------------------------------------------------------------

class _GeneralSection extends StatelessWidget {
  final SettingsTabVm vm;

  const _GeneralSection({required this.vm});

  @override
  Widget build(BuildContext context) {
    final ref = context.ref;
    final desktop = checkPlatformIsDesktop();

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        _Group(
          title: '外观',
          children: _rows([
            FerrySettingRow(
              label: t.settingsTab.general.brightness,
              trailing: FerrySegmented<ThemeMode>(
                value: vm.settings.theme,
                segments: vm.themeModes.map((m) => (m, m.humanName)).toList(),
                onChanged: (m) => vm.onChangeTheme(context, m),
              ),
            ),
            if (vm.advanced)
              FerrySettingRow(
                label: t.settingsTab.general.color,
                trailing: _Dropdown<ColorMode>(
                  value: vm.settings.colorMode,
                  items: vm.colorModes.map((m) => (m, m.humanName)).toList(),
                  onChanged: (m) => vm.onChangeColorMode(context, m),
                ),
              ),
            FerrySettingRow(
              label: t.settingsTab.general.language,
              trailing: FerryButton(
                label: vm.settings.locale?.getLocaleName() ?? t.settingsTab.general.languageOptions.system,
                style: FerryButtonStyle.secondary,
                compact: true,
                trailingChevron: true,
                onTap: () => vm.onTapLanguage(context),
              ),
            ),
            FerrySwitchRow(
              label: t.settingsTab.general.animations,
              value: vm.settings.enableAnimations,
              onChanged: (b) async => ref.notifier(settingsProvider).setEnableAnimations(b),
            ),
          ]),
        ),
        if (desktop)
          _Group(
            title: '窗口与启动',
            children: _rows([
              if (Platform.isWindows)
                FerrySettingRow(
                  label: '全局快捷发送',
                  description: '预览剪贴板文字或截图，选择设备后确认发送',
                  trailing: ValueListenableBuilder<String>(
                    valueListenable: quickBinding,
                    builder: (context, value, _) => _Dropdown<String>(
                      value: value,
                      items: [for (final name in shortcuts) (name, name)],
                      onChanged: (name) => setQuickBinding(context, name),
                    ),
                  ),
                ),
              if (checkPlatformHasTray())
                FerrySwitchRow(
                  label: '点 × 收进托盘',
                  description: '关闭窗口时继续在后台接收文件',
                  value: vm.settings.minimizeToTray,
                  onChanged: (b) async => ref.notifier(settingsProvider).setMinimizeToTray(b),
                ),
              FerrySwitchRow(
                label: t.settingsTab.general.launchAtStartup,
                value: vm.autoStart,
                onChanged: (_) => vm.onToggleAutoStart(context),
              ),
              if (vm.autoStart)
                FerrySwitchRow(
                  label: t.settingsTab.general.launchMinimized,
                  value: vm.autoStartLaunchHidden,
                  onChanged: (_) => vm.onToggleAutoStartLaunchHidden(context),
                ),
              // Wayland 自己管理窗口位置，不需要这个开关。
              if (vm.advanced && checkPlatformIsNotWaylandDesktop())
                FerrySwitchRow(
                  label: defaultTargetPlatform == TargetPlatform.windows
                      ? t.settingsTab.general.saveWindowPlacementWindows
                      : t.settingsTab.general.saveWindowPlacement,
                  value: vm.settings.saveWindowPlacement,
                  onChanged: (b) async => ref.notifier(settingsProvider).setSaveWindowPlacement(b),
                ),
              if (vm.advanced && checkPlatform([TargetPlatform.windows]))
                FerrySwitchRow(
                  label: t.settingsTab.general.showInContextMenu,
                  value: vm.showInContextMenu,
                  onChanged: (_) => vm.onToggleShowInContextMenu(context),
                ),
            ]),
          ),
      ],
    );
  }
}

// ---------------------------------------------------------------------------
// 接收
// ---------------------------------------------------------------------------

class _ReceiveSection extends StatelessWidget {
  final SettingsTabVm vm;

  const _ReceiveSection({required this.vm});

  @override
  Widget build(BuildContext context) {
    final ref = context.ref;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const _HistoryLimitRow(),
        if (Platform.isWindows)
          ListenableBuilder(
            listenable: ferryRemote,
            builder: (context, _) => _Group(
              title: '远程接收',
              children: [
                FerrySwitchRow(
                  label: '每次询问接收目录',
                  description: '开启后关闭两条远程线路的自动接收，关闭后使用本机接收目录。',
                  value: ferryRemote.store.askDirectory,
                  onChanged: ferryRemote.ready ? (v) => remoteAction(context, () async => ferryRemote.setReceive(ask: v)) : null,
                ),
              ],
            ),
          ),
        _Group(
          title: '确认方式',
          children: _rows([
            FerrySwitchRow(
              label: '仅常用设备免确认',
              description: '只有收藏的设备发来的文件才直接保存',
              value: vm.settings.quickSaveFromFavorites,
              onChanged: (b) async {
                final old = vm.settings.quickSaveFromFavorites;
                await ref.notifier(settingsProvider).setQuickSaveFromFavorites(b);
                if (b) {
                  await ref.notifier(settingsProvider).setQuickSave(false);
                }
                if (!old && b && context.mounted) {
                  await QuickSaveFromFavoritesNotice.open(context);
                }
              },
            ),
            FerrySwitchRow(
              label: t.settingsTab.receive.requirePin,
              description: vm.settings.receivePin != null ? '已设置 PIN，对方发送前需要输入' : '对方发送前需要输入 PIN',
              value: vm.settings.receivePin != null,
              onChanged: (b) async {
                final currentPIN = vm.settings.receivePin;
                if (currentPIN != null) {
                  await ref.notifier(settingsProvider).setReceivePin(null);
                } else {
                  final String? newPin = await showDialog<String>(
                    context: context,
                    builder: (_) => const PinDialog(
                      obscureText: false,
                      generateRandom: false,
                    ),
                  );

                  if (newPin != null && newPin.isNotEmpty) {
                    await ref.notifier(settingsProvider).setReceivePin(newPin);
                  }
                }

                // The pin is enforced by the Rust server, so it needs a restart.
                if (ref.read(serverProvider) != null) {
                  await ref.notifier(serverProvider).restartServerFromSettings();
                }
              },
            ),
          ]),
        ),
        _Group(
          title: '实时保存',
          children: _rows([
            FerrySwitchRow(
              label: '存图 / 存 .md 使用默认文件夹',
              description: '关闭时每次点击手动选择保存路径；开启后直接存入下方指定文件夹',
              value: context.ref.watch(realtimeHubProvider).useDefaultSaveDir,
              onChanged: (b) async => ref.notifier(realtimeHubProvider).setUseDefaultSaveDir(b),
            ),
            if (checkPlatformWithFileSystem())
              _RealtimeDefaultDirRow(
                customDir: context.ref.watch(realtimeHubProvider).defaultSaveDir,
                fallbackDir: vm.settings.destination,
              ),
          ]),
        ),
        _Group(
          title: '保存',
          children: _rows([
            if (checkPlatformWithFileSystem()) _DestinationRow(destination: vm.settings.destination),
            if (checkPlatformWithGallery())
              FerrySwitchRow(
                label: t.settingsTab.receive.saveToGallery,
                value: vm.settings.saveToGallery,
                onChanged: (b) async => ref.notifier(settingsProvider).setSaveToGallery(b),
              ),
            FerrySwitchRow(
              label: '传完自动关闭进度页',
              value: vm.settings.autoFinish,
              onChanged: (b) async => ref.notifier(settingsProvider).setAutoFinish(b),
            ),
            FerrySwitchRow(
              label: '直存完成后提示打开文件',
              description: '关闭后免确认收到文件静默保存，不再弹出「打开文件」提示框',
              value: vm.settings.openFilePrompt,
              onChanged: (b) async => ref.notifier(settingsProvider).setOpenFilePrompt(b),
            ),
            FerrySwitchRow(
              label: t.settingsTab.receive.saveToHistory,
              value: vm.settings.saveToHistory,
              onChanged: (b) async => ref.notifier(settingsProvider).setSaveToHistory(b),
            ),
            if (vm.advanced)
              FerrySwitchRow(
                label: t.settingsTab.receive.verifyChecksums,
                value: vm.settings.verifyChecksums,
                onChanged: (b) async {
                  await ref.notifier(settingsProvider).setVerifyChecksums(b);
                  // The checksums are verified by the Rust server, so it needs a restart.
                  if (ref.read(serverProvider) != null) {
                    await ref.notifier(serverProvider).restartServerFromSettings();
                  }
                },
              ),
          ]),
        ),
      ],
    );
  }
}

/// 保存目录：完整路径 + 「更改目录」，自定义过时再给「恢复默认」。
class _DestinationRow extends StatefulWidget {
  final String? destination;

  const _DestinationRow({required this.destination});

  @override
  State<_DestinationRow> createState() => _DestinationRowState();
}

class _DestinationRowState extends State<_DestinationRow> {
  late final Future<String> _defaultDir = getDefaultDestinationDirectory();

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final ref = context.ref;
    return Container(
      decoration: BoxDecoration(
        border: Border(bottom: BorderSide(color: p.border)),
      ),
      padding: const EdgeInsets.symmetric(vertical: 10),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  t.settingsTab.receive.destination,
                  style: TextStyle(fontSize: 13.5, color: p.text, fontWeight: FontWeight.w500),
                ),
              ),
              if (widget.destination != null) ...[
                FerryButton(
                  label: '恢复默认',
                  style: FerryButtonStyle.ghost,
                  compact: true,
                  onTap: () async {
                    await ref.notifier(settingsProvider).setDestination(null);
                    if (defaultTargetPlatform == TargetPlatform.macOS) {
                      await removeExistingDestinationAccess();
                    }
                  },
                ),
                const SizedBox(width: 6),
              ],
              FerryButton(
                label: '更改目录',
                icon: Icons.folder_open_outlined,
                style: FerryButtonStyle.secondary,
                compact: true,
                onTap: () async {
                  final directory = await pickDirectoryPath();
                  if (directory != null) {
                    if (defaultTargetPlatform == TargetPlatform.macOS) {
                      await persistDestinationFolderAccess(directory);
                    }
                    await ref.notifier(settingsProvider).setDestination(directory);
                  }
                },
              ),
            ],
          ),
          const SizedBox(height: 8),
          Container(
            padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
            decoration: BoxDecoration(color: p.fill, borderRadius: BorderRadius.circular(9)),
            child: FutureBuilder<String>(
              future: _defaultDir,
              builder: (context, snap) {
                final path = widget.destination ?? snap.data ?? '…';
                return SelectableText(
                  widget.destination == null ? '$path（默认）' : path,
                  style: TextStyle(fontSize: 12, fontFamily: 'Consolas', color: p.text2),
                );
              },
            ),
          ),
        ],
      ),
    );
  }
}

class _RealtimeDefaultDirRow extends StatefulWidget {
  final String? customDir;
  final String? fallbackDir;

  const _RealtimeDefaultDirRow({required this.customDir, required this.fallbackDir});

  @override
  State<_RealtimeDefaultDirRow> createState() => _RealtimeDefaultDirRowState();
}

class _RealtimeDefaultDirRowState extends State<_RealtimeDefaultDirRow> {
  late final Future<String> _defaultDir = getDefaultDestinationDirectory();

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final ref = context.ref;
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 10),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  '默认保存文件夹',
                  style: TextStyle(fontSize: 13.5, color: p.text, fontWeight: FontWeight.w500),
                ),
              ),
              if (widget.customDir != null) ...[
                FerryButton(
                  label: '恢复默认',
                  style: FerryButtonStyle.ghost,
                  compact: true,
                  onTap: () async => ref.notifier(realtimeHubProvider).setDefaultSaveDir(null),
                ),
                const SizedBox(width: 6),
              ],
              FerryButton(
                label: '选择文件夹',
                icon: Icons.folder_open_outlined,
                style: FerryButtonStyle.secondary,
                compact: true,
                onTap: () async {
                  final directory = await pickDirectoryPath();
                  if (directory != null) {
                    await ref.notifier(realtimeHubProvider).setDefaultSaveDir(directory);
                  }
                },
              ),
            ],
          ),
          const SizedBox(height: 8),
          Container(
            padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
            decoration: BoxDecoration(color: p.fill, borderRadius: BorderRadius.circular(9)),
            child: FutureBuilder<String>(
              future: _defaultDir,
              builder: (context, snap) {
                final shown = widget.customDir ?? widget.fallbackDir ?? snap.data ?? '…';
                return SelectableText(
                  widget.customDir == null ? '$shown（跟随接收默认目录）' : shown,
                  style: TextStyle(fontSize: 12, fontFamily: 'Consolas', color: p.text2),
                );
              },
            ),
          ),
        ],
      ),
    );
  }
}

// ---------------------------------------------------------------------------
// 网络与高级
// ---------------------------------------------------------------------------

class _NetworkSection extends StatelessWidget {
  final SettingsTabVm vm;

  const _NetworkSection({required this.vm});

  @override
  Widget build(BuildContext context) {
    final ref = context.ref;
    final p = FerryPalette.ofContext(context);
    final server = vm.serverState;
    final needRestart = server != null && (server.alias != vm.settings.alias || server.port != vm.settings.port || server.https != vm.settings.https);

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        _Group(
          title: '本机',
          children: _rows([
            FerrySettingRow(
              label: t.settingsTab.network.alias,
              description: '其他设备看到的名字',
              trailing: SizedBox(
                width: 260,
                child: Row(
                  children: [
                    Expanded(
                      child: _Input(
                        controller: vm.aliasController,
                        onChanged: (s) async => ref.notifier(settingsProvider).setAlias(s),
                      ),
                    ),
                    _IconAction(
                      icon: Icons.casino_outlined,
                      tooltip: t.settingsTab.network.generateRandomAlias,
                      onTap: () async {
                        final newAlias = generateRandomAlias();
                        vm.aliasController.text = newAlias;
                        await ref.notifier(settingsProvider).setAlias(newAlias);
                      },
                    ),
                    _IconAction(
                      icon: Icons.desktop_windows_outlined,
                      tooltip: t.settingsTab.network.useSystemName,
                      onTap: () async {
                        final String newAlias;
                        if (Platform.isMacOS) {
                          final result = await Process.run('scutil', ['--get', 'ComputerName']);
                          newAlias = result.stdout.toString().trim();
                        } else {
                          newAlias = Platform.localHostname;
                        }
                        vm.aliasController.text = newAlias;
                        await ref.notifier(settingsProvider).setAlias(newAlias);
                      },
                    ),
                  ],
                ),
              ),
            ),
            FerrySettingRow(
              label: '局域网服务',
              description: server == null ? '已停止 · 其他设备发现不了这台电脑' : '运行中 · 端口 ${server.port}${server.https ? ' · 加密' : ''}',
              trailing: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  if (server == null)
                    FerryButton(label: t.general.start, icon: Icons.play_arrow_rounded, compact: true, onTap: () => vm.onTapStartServer(context))
                  else
                    FerryButton(
                      label: '重启服务',
                      icon: Icons.refresh_rounded,
                      style: needRestart ? FerryButtonStyle.primary : FerryButtonStyle.secondary,
                      compact: true,
                      onTap: () => vm.onTapRestartServer(context),
                    ),
                  const SizedBox(width: 6),
                  FerryButton(
                    label: t.general.stop,
                    style: FerryButtonStyle.danger,
                    compact: true,
                    onTap: server == null ? null : vm.onTapStopServer,
                  ),
                ],
              ),
            ),
          ]),
        ),
        if (needRestart)
          Padding(
            padding: const EdgeInsets.only(bottom: 14),
            child: Container(
              padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
              decoration: BoxDecoration(color: p.accentSoft, borderRadius: BorderRadius.circular(12)),
              child: Row(
                children: [
                  Icon(Icons.info_outline_rounded, size: 16, color: p.onAccentSoft),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(t.settingsTab.network.needRestart, style: TextStyle(fontSize: 12.5, color: p.onAccentSoft)),
                  ),
                ],
              ),
            ),
          ),
        _Group(
          children: _rows([
            FerrySwitchRow(
              label: t.settingsTab.advancedSettings,
              description: '显示端口、加密、组播等网络选项',
              value: vm.advanced,
              onChanged: (b) async {
                vm.onTapAdvanced(b);
                await ref.notifier(settingsProvider).setAdvancedSettingsEnabled(b);
              },
            ),
          ]),
        ),
        if (vm.advanced) ...[
          _Group(
            title: t.settingsTab.network.title,
            children: _rows([
              FerrySettingRow(
                label: t.settingsTab.network.port,
                description: vm.settings.port != defaultPort ? t.settingsTab.network.portWarning(defaultPort: defaultPort) : null,
                trailing: SizedBox(
                  width: 120,
                  child: _Input(
                    controller: vm.portController,
                    mono: true,
                    onChanged: (s) async {
                      final port = int.tryParse(s);
                      if (port != null) {
                        await ref.notifier(settingsProvider).setPort(port);
                      }
                    },
                  ),
                ),
              ),
              FerrySwitchRow(
                label: t.settingsTab.network.encryption,
                value: vm.settings.https,
                onChanged: (b) async {
                  final old = vm.settings.https;
                  await ref.notifier(settingsProvider).setHttps(b);
                  if (old && !b && context.mounted) {
                    await EncryptionDisabledNotice.open(context);
                  }
                },
              ),
              FerrySettingRow(
                label: t.settingsTab.network.network,
                trailing: FerryButton(
                  label: switch (vm.settings.networkWhitelist != null || vm.settings.networkBlacklist != null) {
                    true => t.settingsTab.network.networkOptions.filtered,
                    false => t.settingsTab.network.networkOptions.all,
                  },
                  style: FerryButtonStyle.secondary,
                  compact: true,
                  trailingChevron: true,
                  onTap: () async => context.push(() => const NetworkInterfacesPage()),
                ),
              ),
              FerrySettingRow(
                label: t.settingsTab.network.discoveryTimeout,
                trailing: SizedBox(
                  width: 120,
                  child: _Input(
                    controller: vm.timeoutController,
                    mono: true,
                    onChanged: (s) async {
                      final timeout = int.tryParse(s);
                      if (timeout != null) {
                        await ref.notifier(settingsProvider).setDiscoveryTimeout(timeout);
                      }
                    },
                  ),
                ),
              ),
              FerrySettingRow(
                label: t.settingsTab.network.multicastGroup,
                description: vm.settings.multicastGroup != defaultMulticastGroup
                    ? t.settingsTab.network.multicastGroupWarning(defaultMulticast: defaultMulticastGroup)
                    : null,
                trailing: SizedBox(
                  width: 160,
                  child: _Input(
                    controller: vm.multicastController,
                    mono: true,
                    onChanged: (s) async => ref.notifier(settingsProvider).setMulticastGroup(s),
                  ),
                ),
              ),
            ]),
          ),
          _Group(
            title: '设备信息',
            children: _rows([
              FerrySettingRow(
                label: t.settingsTab.network.deviceType,
                trailing: _Dropdown<DeviceType>(
                  value: vm.deviceInfo.deviceType,
                  items: DeviceType.values.map((type) => (type, type.name)).toList(),
                  iconOf: (type) => type.icon,
                  onChanged: (type) async => ref.notifier(settingsProvider).setDeviceType(type),
                ),
              ),
              FerrySettingRow(
                label: t.settingsTab.network.deviceModel,
                trailing: SizedBox(
                  width: 200,
                  child: _Input(
                    controller: vm.deviceModelController,
                    onChanged: (s) async => ref.notifier(settingsProvider).setDeviceModel(s),
                  ),
                ),
              ),
            ]),
          ),
          _Group(
            title: t.settingsTab.send.title,
            children: _rows([
              FerrySwitchRow(
                label: t.settingsTab.send.shareViaLinkAutoAccept,
                value: vm.settings.shareViaLinkAutoAccept,
                onChanged: (b) async => ref.notifier(settingsProvider).setShareViaLinkAutoAccept(b),
              ),
              FerrySwitchRow(
                label: t.settingsTab.send.createChecksums,
                value: vm.settings.createChecksums,
                onChanged: (b) async => ref.notifier(settingsProvider).setCreateChecksums(b),
              ),
            ]),
          ),
        ],
        Center(
          child: FerryButton(
            label: t.changelogPage.title,
            icon: Icons.history_rounded,
            style: FerryButtonStyle.ghost,
            compact: true,
            onTap: () async => context.push(() => const ChangelogPage()),
          ),
        ),
      ],
    );
  }
}

/// 紧凑输入框：fill 底、无外框，聚焦时 accent 细边。
class _Input extends StatelessWidget {
  final TextEditingController controller;
  final ValueChanged<String> onChanged;
  final bool mono;

  const _Input({required this.controller, required this.onChanged, this.mono = false});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final border = OutlineInputBorder(borderRadius: BorderRadius.circular(9), borderSide: BorderSide.none);
    return SizedBox(
      height: 34,
      child: TextField(
        controller: controller,
        onChanged: onChanged,
        style: TextStyle(fontSize: 13, color: p.text, fontFamily: mono ? 'Consolas' : null),
        decoration: InputDecoration(
          isDense: true,
          filled: true,
          fillColor: p.fill,
          contentPadding: const EdgeInsets.symmetric(horizontal: 10, vertical: 9),
          border: border,
          enabledBorder: border,
          focusedBorder: OutlineInputBorder(
            borderRadius: BorderRadius.circular(9),
            borderSide: BorderSide(color: p.accent, width: 1.4),
          ),
        ),
      ),
    );
  }
}

class _IconAction extends StatelessWidget {
  final IconData icon;
  final String tooltip;
  final VoidCallback onTap;

  const _IconAction({required this.icon, required this.tooltip, required this.onTap});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Tooltip(
      message: tooltip,
      waitDuration: const Duration(milliseconds: 500),
      child: FerryHover(
        onTap: onTap,
        builder: (context, hover) => Container(
          width: 32,
          height: 32,
          margin: const EdgeInsets.only(left: 4),
          decoration: BoxDecoration(color: hover ? p.fill : Colors.transparent, borderRadius: BorderRadius.circular(8)),
          child: Icon(icon, size: 17, color: hover ? p.text : p.text2),
        ),
      ),
    );
  }
}

/// 紧凑下拉：fill 底圆角。
class _Dropdown<T> extends StatelessWidget {
  final T value;
  final List<(T, String)> items;
  final ValueChanged<T> onChanged;
  final IconData Function(T)? iconOf;

  const _Dropdown({required this.value, required this.items, required this.onChanged, this.iconOf});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Container(
      height: 32,
      padding: const EdgeInsets.only(left: 10, right: 4),
      decoration: BoxDecoration(color: p.fill, borderRadius: BorderRadius.circular(9)),
      child: DropdownButtonHideUnderline(
        child: DropdownButton<T>(
          value: value,
          isDense: true,
          borderRadius: BorderRadius.circular(10),
          dropdownColor: p.card,
          icon: Icon(Icons.expand_more_rounded, size: 18, color: p.text2),
          style: TextStyle(fontFamily: Theme.of(context).textTheme.bodyMedium?.fontFamily, fontSize: 13, color: p.text),
          items: items.map((e) {
            return DropdownMenuItem<T>(
              value: e.$1,
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  if (iconOf != null) ...[Icon(iconOf!(e.$1), size: 16, color: p.text2), const SizedBox(width: 6)],
                  Text(e.$2),
                ],
              ),
            );
          }).toList(),
          onChanged: (v) {
            if (v != null) onChanged(v);
          },
        ),
      ),
    );
  }
}

extension on ThemeMode {
  String get humanName {
    switch (this) {
      case ThemeMode.system:
        return t.settingsTab.general.brightnessOptions.system;
      case ThemeMode.light:
        return t.settingsTab.general.brightnessOptions.light;
      case ThemeMode.dark:
        return t.settingsTab.general.brightnessOptions.dark;
    }
  }
}

extension on ColorMode {
  String get humanName {
    return switch (this) {
      ColorMode.system => t.settingsTab.general.colorOptions.system,
      ColorMode.localsend => t.appName,
      ColorMode.oled => t.settingsTab.general.colorOptions.oled,
      ColorMode.yaru => 'Yaru',
      ColorMode.custom => t.settingsTab.general.colorOptions.custom,
    };
  }
}
