import 'dart:async';

import 'package:flutter/material.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/pages/remote/remote_deploy_page.dart';
import 'package:localsend_app/provider/persistence_provider.dart';
import 'package:localsend_app/provider/remote/remote_controller.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/remote_ui.dart';
import 'package:refena_flutter/refena_flutter.dart';

const _project = 'https://github.com/pdx418/Ferry';
const _guide = 'desktop/packages/ferry_remote/REMOTE.md';
const _connection = '设备通过 EMQX 或 Cloudflare 交换连接信息，再用 WebRTC 尝试加密直连。在线只代表双方能联系上。校园网、多层路由和移动网络下，直连成功率可能较低。';
const _cost = '支持断点续传。EMQX 文件中转默认关闭，双方开启后仍需发送方按次同意。Cloudflare 按你的授权执行。应用内用量是估算，不能保证不产生费用。';

final _pendingNotices = <NavigatorState>{};

Future<void> enterRemote(BuildContext context, Widget page) async {
  final prefs = context.ref.read(persistenceProvider);
  if (!prefs.remoteExplained) {
    final navigator = Navigator.of(context, rootNavigator: true);
    if (!_pendingNotices.add(navigator)) return;
    try {
      final agree = await showDialog<bool>(context: context, builder: (_) => const RemoteFirstUse());
      if (agree != true || !context.mounted) return;
      await prefs.acknowledgeRemote();
    } finally {
      _pendingNotices.remove(navigator);
    }
  }
  if (context.mounted) await openRemoteView(context, page);
}

class RemoteFirstUse extends StatefulWidget {
  const RemoteFirstUse({super.key});
  @override
  State<RemoteFirstUse> createState() => _RemoteFirstUseState();
}

class _RemoteFirstUseState extends State<RemoteFirstUse> {
  int seconds = 3;
  Timer? _countdown;
  @override
  void initState() {
    super.initState();
    _countdown = Timer.periodic(const Duration(seconds: 1), (t) {
      if (t.tick >= 3) t.cancel();
      if (mounted) setState(() => seconds = (3 - t.tick).clamp(0, 3));
    });
  }

  @override
  void dispose() {
    _countdown?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
    title: const Text('远程互传 · 实验性功能'),
    scrollable: true,
    content: const SizedBox(
      width: 465,
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: 14,
        children: [
          Text(_connection, style: TextStyle(height: 1.6)),
          RemoteNote(_cost, warning: true),
          Text('可在「远程互传 → 使用说明」离线查看详情。GitHub 文档见 $_guide。'),
          _ProjectLink(),
        ],
      ),
    ),
    actions: [
      TextButton(onPressed: () => Navigator.of(context).pop(false), child: const Text('取消')),
      FilledButton(onPressed: seconds == 0 ? () => Navigator.of(context).pop(true) : null, child: Text(seconds > 0 ? '我知道了（$seconds 秒）' : '我知道了')),
    ],
  );
}

class _ProjectLink extends StatelessWidget {
  const _ProjectLink();
  @override
  Widget build(BuildContext context) => FerryButton(
    label: '打开 GitHub 仓库',
    style: FerryButtonStyle.soft,
    icon: Icons.open_in_new_rounded,
    onTap: () => remoteAction(context, () => openExternalRemote(Uri.parse(_project))),
  );
}

class RemoteGuide extends StatelessWidget {
  const RemoteGuide({super.key});
  @override
  Widget build(BuildContext context) => const RemoteFrame(
    title: '远程互传说明',
    children: [
      RemotePanel(
        children: [
          RemoteHeading('连接与配对'),
          Text(_connection),
          Text('国内和国外线路分别配对。先在「远程互传」配置服务，再到「设置 → 绑定设备」出示或加入配对码。已经核验过的旧绑定会保留。移除一条线路的设备不影响另一条。'),
          Text('局域网和蓝牙独立使用。免确认发送仅跳过本机发送确认，不代表允许中转。'),
        ],
      ),
      RemotePanel(
        children: [
          RemoteHeading('用量与费用'),
          Text(_cost),
          Text('按 UTC 自然月统计。EMQX 估算本机观察到的消息上下行和加密开销，无法覆盖其他设备的独立用量。Cloudflare 显示当前私人服务的密文中转统计。实际账单请到各自控制台核对。'),
          Text('关闭中转不会关闭配对和在线消息。直连失败后保留进度，可换网重试。'),
        ],
      ),
      RemotePanel(
        children: [
          RemoteHeading('个人自建'),
          Text('使用兼容 Ferry 的服务或将其通过 Cloudflare Tunnel 发布为 HTTPS 域名。需要支持 /v1/ws、一次性配对和设备认证。域名本身不提供传输服务，速度和费用由网络、主机及服务商决定。'),
          Text('GitHub · $_guide'),
          _ProjectLink(),
        ],
      ),
    ],
  );
}

class CloudSettingsPage extends StatelessWidget {
  final RemoteController controller;
  final bool personal;
  const CloudSettingsPage(this.controller, {this.personal = false, super.key});
  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: controller,
    builder: (context, _) {
      final s = controller.state;
      final existing = s.deployed && !s.emqxOnly;
      final name = personal ? '个人自建' : '国外线路 · Cloudflare';
      final pair = s.pairing(false);
      final canAct = !controller.deploying;
      final p = FerryPalette.ofContext(context);
      return RemoteFrame(
        title: name,
        children: [
          if (existing && s.personal != personal) ...[
            RemotePanel(
              children: [
                const RemoteHeading('已有私人服务'),
                if (personal) const Text('1　准备支持 /v1/ws 的 Ferry 服务。使用 Cloudflare Tunnel 时，将自己的 HTTPS 子域名指向该服务。\n2　在未绑定其他服务的设备上核对域名，使用一次性配对码加入。'),
                const Text('Cloudflare 与自建服务共用一个 HTTPS 服务位置。本机已接入另一项，不会覆盖现有绑定。EMQX 可以同时使用。'),
              ],
            ),
          ] else ...[
            if (controller.revocationTarget != null && !controller.deploying) RevocationReminder(controller),
            if (personal)
              const RemotePanel(
                children: [
                  RemoteHeading('接入已有服务'),
                  Text('1　部署兼容 Ferry 的服务，使用自己的 HTTPS 子域名。使用 Tunnel 时，将已发布的主机名指向该服务，并支持 /v1/ws。'),
                  Text('2　在已连接的设备上获取一次性配对码。填写的域名必须与邀请码一致。'),
                  RemoteNote('普通网页、代理订阅或裸域名不能直接用来传文件。速度与费用受主机和服务商限制。'),
                ],
              )
            else if (!existing)
              RemotePanel(
                children: [
                  const RemoteHeading('在这台设备创建服务'),
                  const Text('还没有服务时，只需在一台设备上部署一次。可以使用免费的 workers.dev 地址，或绑定自己的域名。已有 EMQX 绑定会保留。'),
                  FerryButton(
                    label: '开始部署',
                    trailingChevron: true,
                    onTap: !canAct || pair != null ? null : () => openRemoteView(context, RemoteDeployPage(controller)),
                  ),
                ],
              ),
            if (existing)
              RemotePanel(
                children: [
                  RemoteHeading(s.domain, badge: !personal && controller.revocationTarget == s.domain ? '部署成功' : null),
                  FerrySwitchRow(
                    label: '启用$name',
                    description: s.cloudAvailable
                        ? '已连接'
                        : s.cloudError.isEmpty
                        ? '等待连接'
                        : s.cloudError,
                    descriptionColor: p.text2,
                    value: !s.cloudPaused,
                    onChanged: !canAct ? null : (v) => remoteAction(context, () async => controller.command('settings', {'cloudPaused': !v})),
                  ),
                ],
              ),
            RemoteNote(personal ? '请在「设置 → 绑定设备」选择个人自建配对。' : '请在「设置 → 绑定设备 → 国外线路设备」出示配对码或加入已有服务。'),
          ],
        ],
      );
    },
  );
}
