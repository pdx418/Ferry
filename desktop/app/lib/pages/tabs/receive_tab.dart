// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/gen/assets.gen.dart';
import 'package:localsend_app/gen/strings.g.dart';
import 'package:localsend_app/model/persistence/receive_history_entry.dart';
import 'package:localsend_app/model/state/server/server_state.dart';
import 'package:localsend_app/pages/receive_history_page.dart';
import 'package:localsend_app/provider/local_ip_provider.dart';
import 'package:localsend_app/provider/network/server/server_provider.dart';
import 'package:localsend_app/provider/receive_history_provider.dart';
import 'package:localsend_app/provider/settings_provider.dart';
import 'package:localsend_app/util/native/directories.dart';
import 'package:localsend_app/util/native/open_file.dart';
import 'package:localsend_app/util/native/open_folder.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/remote_transfers.dart';
import 'package:path/path.dart' as path;
import 'package:refena_flutter/refena_flutter.dart';

/// 接收页（Ferry v0.7 · Forest Sage）。
///
/// 自上而下：身份卡（设备名 + IP + 两个入口）→ 三张接收策略卡 → 最近收到。
/// 所有开关直接调原有 provider，逻辑与 v0.6 完全一致。
class ReceiveTab extends StatelessWidget {
  const ReceiveTab();

  @override
  Widget build(BuildContext context) {
    final alias = context.watch(settingsProvider.select((s) => s.alias));
    final serverState = context.watch(serverProvider);
    final localIps = context.watch(localIpProvider.select((s) => s.localIps));

    return FerryPage(
      title: t.receiveTab.title,
      subtitle: serverState != null ? '同一局域网内的设备可以直接发文件给这台电脑' : '局域网接收已暂停，蓝牙和远程接收可独立使用',
      children: [
        _IdentityCard(
          alias: serverState?.alias ?? alias,
          serverState: serverState,
          localIps: localIps,
        ),
        const SizedBox(height: 14),
        _StrategyCards(serverState: serverState),
        const SizedBox(height: 14),
        const _RecentReceives(),
      ],
    );
  }
}

/// 身份卡：图标 + 设备名 + 可复制 IP 胶囊；右侧「网页快传链接」「打开保存目录」。
class _IdentityCard extends StatelessWidget {
  final String alias;
  final ServerState? serverState;
  final List<String> localIps;

  const _IdentityCard({
    required this.alias,
    required this.serverState,
    required this.localIps,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final port = serverState?.port ?? context.watch(settingsProvider.select((s) => s.port)) ?? 53317;
    final online = serverState != null;

    final info = Row(
      children: [
        ClipRRect(
          borderRadius: BorderRadius.circular(13),
          child: Assets.img.logo256.image(width: 48, height: 48, fit: BoxFit.cover),
        ),
        const SizedBox(width: 14),
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                alias,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(fontSize: 17, fontWeight: FontWeight.w700, color: p.text),
              ),
              const SizedBox(height: 6),
              Wrap(
                spacing: 6,
                runSpacing: 6,
                children: [
                  if (localIps.isEmpty)
                    FerryTag(text: '未连接网络', color: p.text3, background: p.fill)
                  else
                    ...localIps.take(2).map((ip) => _IpPill(ip: ip, port: port, online: online)),
                  if (localIps.length > 2)
                    Tooltip(
                      message: localIps.skip(2).join('\n'),
                      child: FerryTag(text: '+${localIps.length - 2}', color: p.text2, background: p.fill),
                    ),
                ],
              ),
            ],
          ),
        ),
      ],
    );

    final openFolderBtn = FerryButton(
      label: '打开保存目录',
      icon: Icons.folder_open_outlined,
      style: FerryButtonStyle.secondary,
      onTap: () async {
        final destination = context.read(settingsProvider).destination;
        await openFolder(folderPath: destination ?? await getDefaultDestinationDirectory());
      },
    );

    return FerryCard(
      padding: const EdgeInsets.all(18),
      child: LayoutBuilder(
        builder: (context, constraints) {
          if (constraints.maxWidth < 560) {
            return Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                info,
                const SizedBox(height: 14),
                openFolderBtn,
              ],
            );
          }
          return Row(
            children: [
              Expanded(child: info),
              const SizedBox(width: 14),
              openFolderBtn,
            ],
          );
        },
      ),
    );
  }
}

/// 绿色等宽 IP 胶囊，点击复制 `ip:port`。
class _IpPill extends StatelessWidget {
  final String ip;
  final int port;
  final bool online;

  const _IpPill({required this.ip, required this.port, required this.online});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final fg = online ? p.green : p.text3;
    final bg = online ? p.greenBg : p.fill;
    return Tooltip(
      message: '点击复制',
      waitDuration: const Duration(milliseconds: 500),
      child: FerryHover(
        onTap: () {
          final addr = '$ip:$port';
          unawaited(Clipboard.setData(ClipboardData(text: addr)));
          ScaffoldMessenger.of(context).showSnackBar(
            SnackBar(content: Text('已复制 $addr'), duration: const Duration(seconds: 1)),
          );
        },
        builder: (context, hover) => Container(
          padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 4),
          decoration: BoxDecoration(
            color: hover ? Color.alphaBlend(fg.withValues(alpha: 0.10), bg) : bg,
            borderRadius: BorderRadius.circular(8),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(
                '$ip : $port',
                style: TextStyle(fontSize: 12.5, color: fg, fontFamily: 'Consolas', fontWeight: FontWeight.w600),
              ),
              const SizedBox(width: 6),
              Icon(Icons.content_copy_rounded, size: 12, color: fg),
            ],
          ),
        ),
      ),
    );
  }
}

/// 三张接收策略卡：免确认直存 / 仅常用免确认 / 局域网监听。
class _StrategyCards extends StatelessWidget {
  final ServerState? serverState;

  const _StrategyCards({required this.serverState});

  @override
  Widget build(BuildContext context) {
    final settings = context.watch(settingsProvider);
    final notifier = context.ref.notifier(settingsProvider);

    final cards = [
      _StrategyCard(
        icon: Icons.bolt_rounded,
        title: '免确认直存',
        activeText: '已开启',
        inactiveText: '未开启',
        active: settings.quickSave,
        onTap: () async {
          final b = !settings.quickSave;
          await notifier.setQuickSave(b);
          if (b) {
            await notifier.setQuickSaveFromFavorites(false);
          }
        },
      ),
      _StrategyCard(
        icon: Icons.star_outline_rounded,
        title: '仅常用免确认',
        activeText: '已开启',
        inactiveText: '未开启',
        active: settings.quickSaveFromFavorites,
        onTap: () async {
          final b = !settings.quickSaveFromFavorites;
          await notifier.setQuickSaveFromFavorites(b);
          if (b) {
            await notifier.setQuickSave(false);
          }
        },
      ),
      _StrategyCard(
        icon: Icons.wifi_tethering_rounded,
        title: '局域网监听',
        activeText: '运行中 · ${serverState?.port ?? settings.port}',
        inactiveText: '已停止',
        active: serverState != null,
        onTap: () async {
          final server = context.ref.notifier(serverProvider);
          try {
            if (serverState == null) {
              await server.startServerFromSettings();
            } else {
              await server.stopServer();
            }
          } catch (e) {
            if (context.mounted) {
              ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(e.toString())));
            }
          }
        },
      ),
    ];

    return LayoutBuilder(
      builder: (context, constraints) {
        if (constraints.maxWidth < 600) {
          return Column(
            children: [
              for (final (i, c) in cards.indexed) ...[
                if (i > 0) const SizedBox(height: 10),
                c,
              ],
            ],
          );
        }
        return IntrinsicHeight(
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              for (final (i, c) in cards.indexed) ...[
                if (i > 0) const SizedBox(width: 12),
                Expanded(child: c),
              ],
            ],
          ),
        );
      },
    );
  }
}

class _StrategyCard extends StatelessWidget {
  final IconData icon;
  final String title;
  final String activeText;
  final String inactiveText;
  final bool active;
  final VoidCallback onTap;

  const _StrategyCard({
    required this.icon,
    required this.title,
    required this.activeText,
    required this.inactiveText,
    required this.active,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return FerryHover(
      onTap: onTap,
      builder: (context, hover) => AnimatedContainer(
        duration: FerryThemeFrame.inkDuration(context, 160),
        padding: const EdgeInsets.all(14),
        decoration: BoxDecoration(
          color: active ? p.accentSoft : (hover ? Color.alphaBlend(p.fill.withValues(alpha: 0.5), p.card) : p.card),
          borderRadius: BorderRadius.circular(16),
          border: Border.all(color: active ? p.accent.withValues(alpha: 0.55) : p.border, width: active ? 1.3 : 1),
        ),
        child: Row(
          children: [
            FerryIconTile(
              icon: icon,
              size: 36,
              color: active ? Colors.white : p.text2,
              background: active ? p.accent : p.fill,
            ),
            const SizedBox(width: 12),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text(
                    title,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 13.5, fontWeight: FontWeight.w700, color: active ? p.onAccentSoft : p.text),
                  ),
                  const SizedBox(height: 3),
                  Row(
                    children: [
                      FerryDot(color: active ? p.green : p.text3, size: 6),
                      const SizedBox(width: 5),
                      Flexible(
                        child: Text(
                          active ? activeText : inactiveText,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(fontSize: 12, color: active ? p.onAccentSoft : p.text3),
                        ),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }
}

/// 最近收到：最多 6 条，悬停出现「打开目录」（在资源管理器中选中该文件）。
class _RecentReceives extends StatelessWidget {
  const _RecentReceives();

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final history = context.watch(receiveHistoryProvider);
    final recent = history.take(6).toList();

    return FerryCard(
      padding: const EdgeInsets.fromLTRB(18, 14, 10, 10),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Padding(
            padding: const EdgeInsets.only(right: 4),
            child: FerryCardHeader(
              title: '最近收到',
              trailing: FerryButton(
                label: '全部历史',
                style: FerryButtonStyle.ghost,
                compact: true,
                trailingChevron: true,
                onTap: () => openReceiveHistory(context),
              ),
            ),
          ),
          const SizedBox(height: 6),
          if (Platform.isWindows) const RemoteTransferList(receiving: true),
          if (recent.isEmpty)
            Padding(
              padding: const EdgeInsets.symmetric(vertical: 26),
              child: Column(
                children: [
                  Icon(Icons.inbox_outlined, size: 30, color: p.text3),
                  const SizedBox(height: 8),
                  Text('还没有收到文件', style: TextStyle(fontSize: 13, color: p.text3)),
                ],
              ),
            )
          else
            ...recent.map((e) => _RecentRow(entry: e)),
        ],
      ),
    );
  }
}

class _RecentRow extends StatelessWidget {
  final ReceiveHistoryEntry entry;

  const _RecentRow({required this.entry});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final canOpen = entry.path != null && !entry.isMessage;
    final typeLabel = entry.isMessage ? '消息' : ferryFileLabel(entry.fileType);
    final meta = [
      if (!entry.isMessage) ferryBytes(entry.fileSize),
      if (entry.senderAlias.isNotEmpty) entry.senderAlias,
      _relativeTime(entry.timestamp),
    ].join(' · ');

    return FerryHover(
      onTap: canOpen
          ? () async => openFile(
              context,
              entry.fileType,
              entry.path!,
              onDeleteTap: () => context.redux(receiveHistoryProvider).dispatchAsync(RemoveHistoryEntryAction(entry.id)),
            )
          : null,
      builder: (context, hover) => Container(
        height: 54,
        padding: const EdgeInsets.only(left: 6, right: 6),
        decoration: BoxDecoration(
          color: hover ? p.fill.withValues(alpha: 0.6) : Colors.transparent,
          borderRadius: BorderRadius.circular(10),
        ),
        child: Row(
          children: [
            FerryIconTile(
              icon: entry.isMessage ? Icons.chat_bubble_outline_rounded : ferryFileIcon(entry.fileType),
              color: p.accent,
              background: p.accentSoft,
              size: 34,
            ),
            const SizedBox(width: 12),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisAlignment: MainAxisAlignment.center,
                children: [
                  Row(
                    children: [
                      Flexible(
                        child: Text(
                          entry.fileName,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(fontSize: 13.5, fontWeight: FontWeight.w600, color: p.text),
                        ),
                      ),
                      const SizedBox(width: 8),
                      FerryTag(text: typeLabel, color: p.text2, background: p.fill),
                    ],
                  ),
                  const SizedBox(height: 2),
                  Text(
                    meta,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 11.5, color: p.text3),
                  ),
                ],
              ),
            ),
            if (canOpen) ...[
              const SizedBox(width: 8),
              AnimatedOpacity(
                opacity: hover ? 1 : 0,
                duration: const Duration(milliseconds: 120),
                child: IgnorePointer(
                  ignoring: !hover,
                  child: FerryButton(
                    label: '打开目录',
                    icon: Icons.folder_open_outlined,
                    style: FerryButtonStyle.soft,
                    compact: true,
                    onTap: () async {
                      await openFolder(
                        folderPath: File(entry.path!).parent.path,
                        fileName: path.basename(entry.path!),
                      );
                    },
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

String _relativeTime(DateTime ts) {
  final local = ts.toLocal();
  final diff = DateTime.now().difference(local);
  if (diff.inMinutes < 1) return '刚刚';
  if (diff.inHours < 1) return '${diff.inMinutes} 分钟前';
  String two(int v) => v.toString().padLeft(2, '0');
  final hm = '${two(local.hour)}:${two(local.minute)}';
  final now = DateTime.now();
  if (local.year == now.year && local.month == now.month && local.day == now.day) return '今天 $hm';
  final yesterday = now.subtract(const Duration(days: 1));
  if (local.year == yesterday.year && local.month == yesterday.month && local.day == yesterday.day) return '昨天 $hm';
  if (local.year == now.year) return '${local.month}月${local.day}日 $hm';
  return '${local.year}/${local.month}/${local.day}';
}
