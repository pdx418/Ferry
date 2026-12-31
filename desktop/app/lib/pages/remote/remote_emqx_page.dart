import 'package:flutter/material.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_controller.dart';
import 'package:localsend_app/util/remote_privacy.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/remote_ui.dart';

class RemoteEmqxPage extends StatefulWidget {
  final RemoteController controller;
  const RemoteEmqxPage(this.controller, {super.key});

  @override
  State<RemoteEmqxPage> createState() => _RemoteEmqxPageState();
}

class _RemoteEmqxPageState extends State<RemoteEmqxPage> {
  RemoteController get _controller => widget.controller;
  late final _host = TextEditingController(text: _controller.state.emqxHost);
  final _user = TextEditingController();
  final _password = TextEditingController();
  final _resumeClipboard = ClipboardPrivacy.pause();
  bool _editing = false;
  String _problem = '';

  void _clear() {
    _password.clear();
    _user.clear();
  }

  @override
  void dispose() {
    _clear();
    _host.dispose();
    _user.dispose();
    _password.dispose();
    _resumeClipboard();
    super.dispose();
  }

  Future<void> _verify() async {
    if (_controller.verifyingEmqx) return;
    if (_host.text.trim().isEmpty || _user.text.trim().isEmpty || _password.text.trim().isEmpty) {
      setState(() => _problem = '请填写连接地址、客户端用户名和密码。');
      return;
    }
    setState(() => _problem = '');
    final secret = _password.text;
    _password.clear();
    try {
      await _controller.configureEmqx(_host.text, _user.text, secret);
      if (!mounted) return;
      _clear();
      _host.text = _controller.state.emqxHost;
      setState(() => _editing = false);
    } catch (e) {
      if (!mounted) return;
      // Never display the input or serialize a raw transport exception.
      final text = remoteError(e);
      setState(() => _problem = text.contains(secret) || text.contains(_user.text) ? '验证未通过，请核对国内线路和客户端认证。' : text);
    }
  }

  Widget _input(TextEditingController controller, String label, IconData icon, {bool secret = false}) => TextField(
    controller: controller,
    obscureText: secret,
    enabled: !_controller.verifyingEmqx,
    enableSuggestions: false,
    autocorrect: false,
    enableIMEPersonalizedLearning: false,
    autofillHints: null,
    textInputAction: secret ? TextInputAction.done : TextInputAction.next,
    onSubmitted: secret ? (_) => _verify() : null,
    decoration: InputDecoration(
      labelText: label,
      border: const OutlineInputBorder(),
      prefixIcon: Icon(icon),
    ),
  );

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: _controller,
    builder: (ctx, _) {
      final state = _controller.state;
      final busy = _controller.verifyingEmqx;
      final configured = state.emqxHost.isNotEmpty;
      final pair = state.pairing(true);
      return PopScope(
        canPop: !busy,
        child: RemoteFrame(
          title: '国内线路 · EMQX',
          children: [
            if (!configured || _editing)
              RemotePanel(
                children: [
                  RemoteHeading(configured ? '更换客户端认证' : '连接我的 EMQX', badge: state.emqxRelay ? '中转需确认' : '仅直连'),
                  const Text('在 EMQX 中国站创建 Serverless 部署，复制概览里的连接地址。到「访问控制 → 客户端认证」添加用户，两台设备都要配置同一个部署。'),
                  FerryButton(
                    label: '打开 EMQX 中国站',
                    icon: Icons.open_in_new_rounded,
                    style: FerryButtonStyle.soft,
                    onTap: busy ? null : () => remoteAction(context, () => openExternalRemote(Uri.https('cloud.emqx.com', '/console/'))),
                  ),
                  const Text('1　注册或登录 EMQX 中国站 → 部署列表 → Serverless → 概览 → 连接地址'),
                  _input(_host, '连接地址（不含端口）', Icons.dns_outlined),
                  const Text('2　访问控制 → 客户端认证 → 添加用户 → 用户名'),
                  _input(_user, '客户端用户名', Icons.person_outline_rounded),
                  const Text('3　填写该用户的客户端密码'),
                  _input(_password, '客户端密码', Icons.lock_outline_rounded, secret: true),
                  const RemoteNote('请勿填写控制台密码或 API Key。验证后只在本机加密保存，配对码不含客户端账号和密码。', icon: Icons.shield_outlined),
                  if (_problem.isNotEmpty) RemoteNote(_problem, error: true),
                  if (busy) ...[
                    const LinearProgressIndicator(),
                    const Text('正在验证安全连接、客户端认证和消息收发…'),
                    FerryButton(
                      label: '取消验证',
                      style: FerryButtonStyle.secondary,
                      onTap: state.emqxChecking ? () => remoteAction(context, () async => _controller.command('cancelEmqx')) : null,
                    ),
                  ] else ...[
                    FerryButton(label: '验证并保存', icon: Icons.check_circle_outline_rounded, onTap: _verify),
                    if (configured)
                      FerryButton(
                        label: '取消修改',
                        style: FerryButtonStyle.secondary,
                        onTap: () {
                          _clear();
                          _host.text = state.emqxHost;
                          setState(() {
                            _editing = false;
                            _problem = '';
                          });
                        },
                      ),
                  ],
                ],
              )
            else ...[
              RemotePanel(
                children: [
                  RemoteHeading('国内线路', badge: state.emqxAvailable ? '可用' : '未连接'),
                  RemoteRow(title: state.emqxHost, subtitle: state.emqxStatus, icon: Icons.dns_outlined),
                  FerrySwitchRow(
                    label: '启用国内线路',
                    description: '单独暂停此线路，保留设备绑定。',
                    descriptionColor: FerryPalette.ofContext(context).text2,
                    value: !state.emqxPaused,
                    onChanged: busy || pair != null
                        ? null
                        : (v) => remoteAction(context, () async => _controller.command('settings', {'emqxPaused': !v})),
                  ),
                  if (state.emqxAvailable)
                    const RemoteNote('已通过安全连接、客户端认证和消息收发检查。两台设备都上线后才能直连。', icon: Icons.verified_user_outlined)
                  else if (state.enabled && state.online && !state.emqxPaused)
                    FerryButton(
                      label: '重新连接',
                      icon: Icons.refresh_rounded,
                      onTap: () => remoteAction(context, () async => _controller.command('retryEmqx')),
                    )
                  else if (!state.enabled)
                    const RemoteNote('远程互传已暂停，请返回上一级开启。'),
                  const Text('配对请到「设置 → 绑定设备 → 国内线路设备」。'),
                ],
              ),
              RemotePanel(
                children: [
                  RemoteRow(
                    title: '修改连接配置',
                    subtitle: '更换地址或更新客户端认证',
                    icon: Icons.edit_outlined,
                    onTap: pair != null ? null : () => setState(() => _editing = true),
                  ),
                ],
              ),
            ],
            const RemoteNote('EMQX 默认只用于配对、在线和连接协商。双方开启加密中转后，直连失败仍需发送方按次授权。网页临时链接需兼容的 HTTPS 服务。'),
          ],
        ),
      );
    },
  );
}
