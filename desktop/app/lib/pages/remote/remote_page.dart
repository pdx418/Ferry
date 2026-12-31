import 'package:flutter/material.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/pages/remote/remote_deploy_page.dart';
import 'package:localsend_app/pages/remote/remote_emqx_page.dart';
import 'package:localsend_app/pages/remote/remote_pair_page.dart';
import 'package:localsend_app/pages/remote/remote_routes.dart';
import 'package:localsend_app/pages/remote/remote_traffic_page.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_controller.dart';
import 'package:localsend_app/provider/remote/remote_health.dart';
import 'package:localsend_app/provider/remote/remote_runtime.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/widget/ferry_setting_links.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/remote_ui.dart';

Future<void> openRemoteSettings(BuildContext context) => enterRemote(context, RemotePage(ferryRemote));
Future<void> openRemoteTraffic(BuildContext context) => enterRemote(context, RemoteTrafficPage(ferryRemote));
Future<void> openDevicePairing(BuildContext context) => enterRemote(context, RemoteDevicesPage(ferryRemote));

String remoteServiceStatus(RemoteState state) {
  if (!state.deployed) return '暂未部署';
  if (!state.enabled) return '远程已暂停';
  if (!state.online) return '网络不可用';
  if (state.emqxAvailable && !state.cloudAvailable) return '国内线路可用';
  if (state.available) return '服务可用';
  return '正在连接';
}

class RemotePage extends StatelessWidget {
  final RemoteController controller;
  const RemotePage(this.controller, {super.key});

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: controller,
    builder: (ctx, _) {
      final p = FerryPalette.ofContext(ctx);
      final state = controller.state;
      final active = state.deployed;
      final reminder = controller.revocationTarget;
      final status = remoteServiceStatus(state);
      final problem = controller.problem.isNotEmpty ? controller.problem : state.error;
      final canAct = !controller.deploying && !controller.verifyingEmqx;
      final existing = active && !state.emqxOnly;
      String routeStatus(bool configured, bool enabled, bool connected) => !configured
          ? '未配置'
          : !state.enabled || !enabled
          ? '已暂停'
          : connected
          ? '已连接'
          : '未连接';
      void route(Widget page) => openRemoteView(context, page);
      return RemoteFrame(
        title: '远程互传',
        children: [
          if (problem.isNotEmpty) RemoteNote(problem, error: true),
          if (!controller.ready) ...[
            if (problem.isEmpty)
              const LinearProgressIndicator()
            else
              FerryButton(label: '重试连接', icon: Icons.refresh_rounded, onTap: () => remoteAction(context, retryRemoteStart)),
          ] else ...[
            RemoteBanner(
              '实验性功能',
              reminder == state.domain && active ? '部署成功' : '跨网络传文件',
              active ? '$status · 选择线路查看连接设置。' : '选择线路配置连接，再到「设置 → 绑定设备」配对。',
            ),
            if (reminder != null && !controller.deploying) RevocationReminder(controller),
            if (active || !state.enabled)
              RemotePanel(
                children: [
                  FerrySwitchRow(
                    label: '启用远程互传',
                    description: '关闭后仍可使用局域网和蓝牙。',
                    descriptionColor: p.text2,
                    value: state.enabled,
                    onChanged: !canAct ? null : (v) => remoteAction(context, () async => controller.command('settings', {'enabled': v})),
                  ),
                ],
              ),
            FerryLinkGroup('选择线路', [
              FerrySettingLink(
                Icons.swap_horiz_rounded,
                '国内线路 · EMQX',
                '使用自己的 EMQX 服务。直连失败可按次授权加密中转。',
                !controller.verifyingEmqx ? () => route(RemoteEmqxPage(controller)) : null,
                value: routeStatus(state.emqxHost.isNotEmpty, !state.emqxPaused, state.emqxAvailable),
              ),
              FerrySettingLink(
                Icons.public_rounded,
                '国外线路 · Cloudflare',
                '部署免费的 workers.dev 地址或使用自有域名，支持网页链接分享。',
                !controller.deploying ? () => route(CloudSettingsPage(controller)) : null,
                value: routeStatus(existing && !state.personal, !state.cloudPaused, state.cloudAvailable),
              ),
              FerrySettingLink(
                Icons.dns_outlined,
                '个人自建',
                '使用自己的服务器或 Cloudflare Tunnel 接入兼容服务。',
                !controller.deploying ? () => route(CloudSettingsPage(controller, personal: true)) : null,
                value: routeStatus(existing && state.personal, !state.cloudPaused, state.cloudAvailable),
              ),
            ]),
            FerryLinkGroup('使用与管理', [
              FerrySettingLink(Icons.info_outline_rounded, '使用说明', '实验性功能、用量估算和 GitHub 文档', () => route(const RemoteGuide())),
            ]),
            if (active && !state.emqxOnly) ...[
              RemotePanel(
                children: [
                  RemoteRow(
                    title: '检测连接',
                    subtitle: '检查 Cloudflare 域名、证书和私人服务',
                    icon: Icons.settings_input_antenna_rounded,
                    onTap: () => openRemoteView(context, _CheckPage(controller)),
                  ),
                ],
              ),
            ],
          ],
        ],
      );
    },
  );
}

class RemoteDevicesPage extends StatefulWidget {
  final RemoteController controller;
  const RemoteDevicesPage(this.controller, {super.key});

  @override
  State<RemoteDevicesPage> createState() => _RemoteDevicesPageState();
}

class _RemoteDevicesPageState extends State<RemoteDevicesPage> {
  RemoteController get controller => widget.controller;

  Future<void> _remove(BuildContext context, RemotePeer peer, String line) async {
    final name = ferryBox.displayName(peer.key, peer.name);
    final service = line == 'emqx'
        ? '国内线路'
        : controller.state.personal
        ? '个人自建'
        : '国外线路';
    if (!await confirmRemote(context, '移除「$name」？', '只解除$service的绑定。该线路上与此设备的未完成传输会取消，其他线路不受影响。', '移除设备', danger: true)) return;
    if (controller.state.byKey(peer.key) == null) throw const RemoteError('绑定已发生变化，请重新选择。');
    await controller.command('remove', {'peer': peer.id, 'binding': peer.binding, 'line': line});
  }

  Future<void> _disconnect(BuildContext context, String line, String title, String id) async {
    if (!await confirmRemote(context, '退出$title？', '将清除此线路的本机连接配置与绑定。已保存的文件、接收历史和其他线路会保留。服务端资源不会删除。', '退出线路', danger: true)) return;
    final state = controller.state;
    if (id.isEmpty || id != (line == 'emqx' ? state.emqxId : state.cloudId)) throw const RemoteError('当前服务已变化。');
    await controller.command('disconnect', {'line': line, 'id': id});
    controller.setReceiveLine(line, false);
  }

  Future<void> _removeMember(BuildContext context, RemoteMember member) async {
    final accepted = await confirmRemote(context, '撤销「${member.name}」的服务资格？', '此设备将失去使用私人服务和临时分享的权限。其他设备的权限会保留。', '撤销资格', danger: true);
    if (!accepted) return;
    final state = controller.state;
    if (!state.owner || state.byId(member.id, 'cloud') != null || !state.otherMembers.any((item) => item.id == member.id)) {
      throw const RemoteError('服务成员发生变化，请重新选择。');
    }
    await controller.command('remove', {'peer': member.id, 'line': 'cloud', 'member': true});
  }

  Widget _group(BuildContext context, RemoteState state, bool domestic) {
    final line = domestic ? 'emqx' : 'cloud';
    final personal = !domestic && state.personal;
    final name = domestic
        ? '国内线路'
        : personal
        ? '个人自建'
        : '国外线路';
    final configured = domestic ? state.emqxHost.isNotEmpty : state.deployed && !state.emqxOnly;
    final id = domestic ? state.emqxId : state.cloudId;
    final online = domestic ? state.emqxAvailable : state.cloudAvailable;
    final pair = state.pairing(domestic);
    final busy = domestic ? controller.verifyingEmqx : controller.deploying;
    final canJoin = !busy && state.enabled;
    final peers = state.targets.where((peer) => peer.line.isEmpty ? peer.emqxOnly == domestic : peer.line == line).toList();
    final ongoing = state.tasks.any((t) => !t.terminal && (t.line.isEmpty || t.line == line)) || (!domestic && state.links.any((l) => l.active));
    void open(bool host, {bool custom = false}) =>
        openRemoteView(context, RemotePairPage(controller, host: host, emqx: domestic, personal: personal || custom));
    return RemotePanel(
      children: [
        RemoteHeading(
          '$name设备',
          badge: configured
              ? '${peers.length} 个绑定'
              : domestic
              ? '未配置'
              : '未加入',
        ),
        if (configured)
          RemoteRow(
            title: domestic
                ? 'EMQX'
                : personal
                ? '个人自建'
                : 'Cloudflare',
            subtitle: '${online ? '在线' : '未连接'} · ${domestic ? state.emqxHost : state.domain}',
            icon: domestic ? Icons.swap_horiz_rounded : Icons.public_rounded,
          ),
        for (final peer in peers)
          RemoteRow(
            title: ferryBox.displayName(peer.key, peer.name),
            subtitle: [
              if (peer.owner) '管理员',
              '${peer.channel} ${peer.online ? '在线' : '离线'}',
              peer.id.substring(0, peer.id.length.clamp(0, 7)),
            ].join(' · '),
            icon: Icons.devices_rounded,
            trailing: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                IconButton(
                  tooltip: '修改线路名称',
                  icon: const Icon(Icons.edit_outlined, size: 18),
                  onPressed: () => remoteAction(context, () async {
                    await renameFerryTarget(context, peer.key, peer.name, peer.channel);
                    if (mounted) setState(() {});
                  }),
                ),
                FerryButton(
                  label: '移除',
                  compact: true,
                  style: FerryButtonStyle.danger,
                  onTap: busy ? null : () => remoteAction(context, () => _remove(context, peer, line)),
                ),
              ],
            ),
          ),
        if (pair != null)
          FerryButton(label: '继续$name配对', icon: Icons.qr_code_rounded, onTap: () => open(pair.host))
        else if (domestic && !configured)
          const RemoteNote('请先在两台设备的「远程互传」中配置同一个 EMQX 服务。')
        else if (configured) ...[
          if (!online) const RemoteNote('连接此线路后即可配对。'),
          FerryButton(label: '出示配对码', icon: Icons.qr_code_rounded, onTap: online && !busy ? () => open(true) : null),
          if (domestic)
            FerryButton(
              label: '加入配对',
              style: FerryButtonStyle.soft,
              icon: Icons.qr_code_scanner_rounded,
              onTap: online && !busy ? () => open(false) : null,
            ),
        ] else ...[
          const Text('已有服务时，请在已连接的设备上出示配对码。新建 Cloudflare 服务请到「远程互传」。'),
          FerryButton(label: '加入国外线路配对', icon: Icons.qr_code_scanner_rounded, onTap: canJoin ? () => open(false) : null),
          FerryButton(
            label: '加入个人自建配对',
            style: FerryButtonStyle.soft,
            icon: Icons.dns_outlined,
            onTap: canJoin ? () => open(false, custom: true) : null,
          ),
        ],
        if (configured) ...[
          if (ongoing) const RemoteNote('请先完成或取消此线路的传输和分享，再退出。'),
          FerryButton(
            label: '退出$name',
            style: FerryButtonStyle.danger,
            onTap: ongoing || busy || pair != null || id.isEmpty ? null : () => remoteAction(context, () => _disconnect(context, line, name, id)),
          ),
        ],
      ],
    );
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: controller,
    builder: (context, _) {
      final state = controller.state;
      return RemoteFrame(
        title: '绑定设备',
        children: [
          if (!controller.ready)
            RemoteNote(controller.problem.isEmpty ? '正在读取设备绑定…' : controller.problem)
          else ...[
            const Text('国内和国外线路分别配对。名称和移除操作只对所选线路生效。'),
            if (!state.enabled) const RemoteNote('远程互传已暂停。请在「远程互传」开启后配对。'),
            LayoutBuilder(
              builder: (ctx, constraints) {
                final domestic = _group(context, state, true);
                final foreign = _group(context, state, false);
                if (constraints.maxWidth < 780) {
                  return Column(crossAxisAlignment: CrossAxisAlignment.stretch, spacing: 14, children: [domestic, foreign]);
                }
                return Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  spacing: 14,
                  children: [
                    Expanded(child: domestic),
                    Expanded(child: foreign),
                  ],
                );
              },
            ),
            if (state.owner && state.otherMembers.isNotEmpty)
              RemotePanel(
                children: [
                  const RemoteHeading('服务内其他设备'),
                  const RemoteNote('这些设备已加入你的服务，尚未与本机配对。只能撤销其服务资格，不能直接向它们发送内容。'),
                  for (final member in state.otherMembers)
                    RemoteRow(
                      title: member.name,
                      subtitle: '${member.online ? '在线' : '离线'} · ${member.id.substring(0, member.id.length.clamp(0, 7))}',
                      icon: Icons.devices_other_rounded,
                      trailing: FerryButton(
                        label: '撤销资格',
                        compact: true,
                        style: FerryButtonStyle.danger,
                        onTap: () => remoteAction(context, () => _removeMember(context, member)),
                      ),
                    ),
                ],
              ),
          ],
        ],
      );
    },
  );
}

class _CheckPage extends StatefulWidget {
  final RemoteController controller;
  const _CheckPage(this.controller);

  @override
  State<_CheckPage> createState() => _CheckPageState();
}

class _CheckPageState extends State<_CheckPage> {
  late final _domain = widget.controller.state.domain;
  late Future<RemoteHealth> _probe = checkRemoteHealth(_domain);

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return FutureBuilder<RemoteHealth>(
      future: _probe,
      builder: (ctx, snapshot) {
        final result = snapshot.connectionState == ConnectionState.done ? snapshot.data : null;
        return RemoteFrame(
          title: '检测连接',
          children: [
            RemotePanel(
              children: [
                RemoteHeading(_domain),
                if (result == null)
                  const LinearProgressIndicator()
                else ...[
                  for (final (label, done, available) in [
                    ('域名解析', result.dns, true),
                    ('HTTPS 证书', result.https, result.dns),
                    ('私人服务', result.service, result.https),
                  ])
                    RemoteRow(
                      title: label,
                      icon: done ? Icons.check_circle_outline : Icons.info_outline_rounded,
                      trailing: Text(
                        done
                            ? '正常'
                            : available
                            ? '失败'
                            : '未检测',
                        style: TextStyle(
                          color: done
                              ? p.accent
                              : available
                              ? p.red
                              : p.text2,
                        ),
                      ),
                    ),
                  if (result.error.isNotEmpty) RemoteNote(result.error, error: true),
                ],
                ListenableBuilder(
                  listenable: widget.controller,
                  builder: (ctx, _) {
                    final state = widget.controller.state;
                    if (state.domain != _domain) return const RemoteNote('私人服务已更换，请返回后重新检测。', warning: true);
                    return Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        RemoteRow(
                          title: '配对与消息通道',
                          subtitle: state.cloudAvailable
                              ? '已连接'
                              : state.emqxAvailable
                              ? 'Cloudflare 未连接'
                              : remoteServiceStatus(state),
                          icon: Icons.devices_rounded,
                        ),
                        if (state.emqxHost.isNotEmpty) RemoteRow(title: '国内线路 · EMQX', subtitle: state.emqxStatus, icon: Icons.swap_horiz_rounded),
                        if (!state.cloudConnected && (state.cloudError.isNotEmpty || state.error.isNotEmpty))
                          RemoteNote(state.cloudError.isNotEmpty ? state.cloudError : state.error, warning: true)
                        else if (result?.service == true && state.enabled && state.online && !state.cloudConnected)
                          const RemoteNote('服务已响应，正在等待本机连上，暂时无法配对。', warning: true),
                      ],
                    );
                  },
                ),
                const RemoteNote('远程直连和加密中转取决于两端网络，传输时会显示实际通道。'),
                FerryButton(
                  label: '重新检测',
                  icon: Icons.refresh_rounded,
                  onTap: result == null ? null : () => setState(() => _probe = checkRemoteHealth(_domain)),
                ),
              ],
            ),
          ],
        );
      },
    );
  }
}
