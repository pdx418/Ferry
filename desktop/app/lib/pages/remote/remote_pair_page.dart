import 'dart:async';

import 'package:file_selector/file_selector.dart';
import 'package:flutter/material.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_controller.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/util/native/remote_qr.dart';
import 'package:localsend_app/util/remote_privacy.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/remote_ui.dart';
import 'package:pasteboard/pasteboard.dart';
import 'package:pretty_qr_code/pretty_qr_code.dart';

class RemotePairPage extends StatefulWidget {
  final RemoteController controller;
  final bool host;
  final bool emqx;
  final bool personal;
  const RemotePairPage(this.controller, {required this.host, this.emqx = false, this.personal = false, super.key});

  @override
  State<RemotePairPage> createState() => _RemotePairPageState();
}

class _RemotePairPageState extends State<RemotePairPage> {
  final _resumeClipboard = ClipboardPrivacy.pause();
  RemoteController get _controller => widget.controller;
  RemotePair? get _pair => _controller.state.pairing(widget.emqx);
  String get _line => widget.emqx ? 'emqx' : 'cloud';
  final _code = TextEditingController();
  final _address = TextEditingController();
  late final Set<String> _known;
  late final bool _domestic;
  Timer? _clock;
  bool _busy = false;
  bool _tunnel = false;
  bool _requested = false;
  bool _allowExit = false;
  String _problem = '';

  @override
  void initState() {
    super.initState();
    _domestic = widget.emqx;
    _known = _controller.state.peers.map((peer) => peer.key).toSet();
    _controller.addListener(_refresh);
    _clock = Timer.periodic(const Duration(seconds: 1), (_) {
      if (_pair != null) _refresh();
    });
    if (_pair != null) {
      _requested = true;
    } else if (widget.host) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) unawaited(_act(_invite));
      });
    }
  }

  void _refresh() {
    if (mounted) setState(() {});
  }

  @override
  void dispose() {
    _resumeClipboard();
    _clock?.cancel();
    _controller.removeListener(_refresh);
    _code.clear();
    _code.dispose();
    _address.dispose();
    super.dispose();
  }

  Future<void> _act(Future<void> Function() action) async {
    if (_busy) return;
    setState(() {
      _busy = true;
      _problem = '';
    });
    try {
      await action();
    } catch (e) {
      if (mounted) _problem = remoteError(e);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _invite() async {
    if (_pair != null) await _controller.command('deny', {'line': _line});
    if (!mounted) return;
    _requested = true;
    await _controller.command(_domestic ? 'inviteEmqx' : 'invite', {'line': _line});
  }

  Future<void> _join() async {
    final code = _code.text.trim();
    if (code.isEmpty) throw const RemoteError('请粘贴完整邀请码。');
    if (code.startsWith('ferry://join/emqx/') != _domestic) throw const RemoteError('配对码属于另一条线路，请返回选择对应线路。');
    if (widget.personal && _address.text.trim().isEmpty) throw const RemoteError('请先输入自建服务的 HTTPS 域名。');
    _code.clear();
    _requested = true;
    await _controller.command('join', {'line': _line, 'code': code, if (widget.personal) 'privateHost': _address.text.trim()});
  }

  Future<void> _scan({required bool clipboard}) async {
    if (clipboard) {
      final image = await Pasteboard.image;
      if (image == null) throw const RemoteError('剪贴板没有图片。也可以直接粘贴邀请码。');
      final result = await decodePairingQr(image);
      if (mounted) _code.text = result;
    } else {
      final file = await openFile(
        acceptedTypeGroups: const [
          XTypeGroup(label: '配对码图片', extensions: ['png', 'jpg', 'jpeg', 'bmp', 'webp']),
        ],
      );
      if (file == null) return;
      if (await file.length() > 16 * 1024 * 1024) throw const RemoteError('请先裁剪图片到二维码区域。');
      final result = await decodePairingQr(await file.readAsBytes());
      if (mounted) _code.text = result;
    }
  }

  Future<void> _exit() async {
    if (_busy || _allowExit) return;
    if (_pair != null) {
      await _act(() async {
        await _controller.command('deny', {'line': _line});
      });
      if (!mounted) return;
      if (_problem.isNotEmpty && _pair != null) {
        if (!await confirmRemote(context, '无法立即取消配对', '服务暂时不可用，邀请码可能在到期之前仍然有效。要退出吗？', '退出')) return;
        if (!mounted) return;
      }
    }
    setState(() => _allowExit = true);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted && ModalRoute.of(context)?.isCurrent == true) Navigator.pop(context);
    });
  }

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final state = _controller.state;
    final now = DateTime.now().millisecondsSinceEpoch;
    final pair = _pair;
    final peer = _requested && pair == null
        ? state.peers.where((item) => (item.line.isEmpty ? item.emqxOnly == _domestic : item.line == _line) && !_known.contains(item.key)).firstOrNull
        : null;
    final domain = _domestic ? state.emqxHost : state.domain;
    final connected = _domestic ? state.emqxConnected : state.cloudConnected;
    final failure = _domestic
        ? state.emqxError
        : state.cloudError.isNotEmpty
        ? state.cloudError
        : state.error;
    return PopScope(
      canPop: _allowExit || !_busy && pair == null,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) unawaited(_exit());
      },
      child: RemoteFrame(
        title: _domestic
            ? '国内线路配对'
            : widget.personal
            ? '个人自建配对'
            : widget.host
            ? '出示国外线路配对码'
            : '加入国外线路配对',
        children: [
          RemotePanel(
            children: [
              if (_problem.isNotEmpty) RemoteNote(_problem, error: true),
              if (_busy) const LinearProgressIndicator(),
              if (peer != null) ...[
                const RemoteHeading('绑定成功'),
                RemoteRow(title: peer.name, subtitle: domain, icon: Icons.verified_user_outlined),
                FerryButton(label: '完成', onTap: _busy ? null : _exit),
              ] else if (pair != null) ...[
                if (pair.expired(now) || pair.phase == 'error') ...[
                  RemoteNote(
                    pair.error.isNotEmpty
                        ? pair.error
                        : pair.expired(now)
                        ? '邀请码已过期。'
                        : '未能完成配对。',
                    warning: true,
                  ),
                  if (widget.host)
                    FerryButton(label: '刷新邀请码', icon: Icons.refresh_rounded, onTap: _busy ? null : () => _act(_invite))
                  else
                    FerryButton(
                      label: '重新加入',
                      onTap: _busy
                          ? null
                          : () => _act(() async {
                              await _controller.command('deny', {'line': _line});
                              _requested = false;
                            }),
                    ),
                ] else ...[
                  if (pair.phase == 'activating') ...[
                    const RemoteHeading('正在完成绑定'),
                    const Text('已确认绑定，正在等待新设备登录。'),
                    const LinearProgressIndicator(),
                  ] else if (pair.verifying) ...[
                    RemoteHeading(pair.host ? '核对配对信息' : '等待原设备确认'),
                    Text('正在与「${pair.name}」配对。请核对两端的六位数字，确认完全一致后再绑定。'),
                    Center(
                      child: FittedBox(
                        fit: BoxFit.scaleDown,
                        child: Text(
                          pair.digits,
                          style: TextStyle(
                            fontFamily: 'Consolas',
                            fontSize: 38,
                            fontWeight: FontWeight.w800,
                            letterSpacing: 6,
                            color: p.onAccentSoft,
                          ),
                        ),
                      ),
                    ),
                    if (pair.host)
                      FerryButton(
                        label: '确认绑定',
                        icon: Icons.verified_user_outlined,
                        onTap: _busy
                            ? null
                            : () => _act(() async {
                                final current = _pair;
                                if (current == null ||
                                    !current.verifying ||
                                    current.digits != pair.digits ||
                                    current.expired(DateTime.now().millisecondsSinceEpoch)) {
                                  throw const RemoteError('配对信息已变化，请重新核对。');
                                }
                                await _controller.command('confirm', {'line': _line});
                              }),
                      ),
                  ] else if (pair.host && pair.code.isNotEmpty) ...[
                    const RemoteHeading('用另一台设备扫码'),
                    Text(
                      _domestic
                          ? '另一台设备也要连接同一个 EMQX 部署，再选择「设置 → 绑定设备 → 国内线路设备 → 加入配对」。'
                          : widget.personal
                          ? '在另一台设备打开「设置 → 绑定设备 → 加入个人自建配对」，填写相同的域名。'
                          : '在另一台设备打开「设置 → 绑定设备 → 加入国外线路配对」。',
                    ),
                    if (pair.code.length <= 2200)
                      Center(
                        child: Container(
                          width: 288,
                          padding: const EdgeInsets.all(18),
                          decoration: BoxDecoration(color: Colors.white, borderRadius: BorderRadius.circular(16)),
                          child: PrettyQrView.data(
                            data: pair.code,
                            errorCorrectLevel: QrErrorCorrectLevel.M,
                            decoration: const PrettyQrDecoration(shape: PrettyQrSmoothSymbol(roundFactor: 0, color: Color(0xFF132820))),
                          ),
                        ),
                      ),
                    FerryButton(
                      label: '复制邀请码',
                      icon: Icons.copy_rounded,
                      style: FerryButtonStyle.soft,
                      onTap: _busy ? null : () => copyRemote(context, pair.code, '邀请码'),
                    ),
                  ] else ...[
                    RemoteHeading(
                      !state.online
                          ? '等待网络恢复'
                          : connected
                          ? '等待另一台设备'
                          : '正在连接私人服务',
                    ),
                    if (!state.online)
                      const RemoteNote('网络已断开，恢复后会自动重连。', warning: true)
                    else if (!connected && failure.isNotEmpty)
                      RemoteNote(failure, warning: true)
                    else if (!connected)
                      const Text('连接成功后，原设备才能收到配对请求。'),
                    const LinearProgressIndicator(),
                  ],
                  Text(
                    [if (domain.isNotEmpty) domain, if (pair.expires > 0) '${remoteDuration(pair.expires - now)} 后失效'].join(' · '),
                    textAlign: TextAlign.center,
                  ),
                ],
                FerryButton(label: pair.verifying ? '拒绝本次绑定' : '取消配对', style: FerryButtonStyle.danger, onTap: _busy ? null : _exit),
              ] else if (widget.host) ...[
                if (!_busy) FerryButton(label: '重新生成邀请码', icon: Icons.refresh_rounded, onTap: () => _act(_invite)),
              ] else ...[
                if (widget.personal) ...[
                  if (!_busy)
                    SingleChildScrollView(
                      scrollDirection: Axis.horizontal,
                      primary: false,
                      child: FerrySlidingSegmented<bool>(
                        values: const [false, true],
                        value: _tunnel,
                        onChanged: (tunnel) {
                          if (_busy || tunnel == _tunnel) return;
                          _address.clear();
                          _code.clear();
                          setState(() {
                            _problem = '';
                            _tunnel = tunnel;
                          });
                        },
                        itemBuilder: (ctx, tunnel, selected, hover) => Padding(
                          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
                          child: Text(
                            tunnel ? '域名 + Tunnel' : '个人服务器',
                            style: TextStyle(
                              fontSize: 13,
                              fontWeight: selected ? FontWeight.bold : FontWeight.w500,
                              color: selected || hover ? p.text : p.text2,
                            ),
                          ),
                        ),
                      ),
                    ),
                  Text(
                    _tunnel
                        ? '1　在运行 Ferry 服务的主机上连接 cloudflared，发布支持 WebSocket 的 HTTPS 子域名。Tunnel 会经 Cloudflare 转发。'
                        : '1　在自己的服务器部署兼容 Ferry 的服务，启用 HTTPS、WebSocket 和设备认证。',
                  ),
                  Text(_tunnel ? '2　Cloudflare 控制台 → Tunnel → 已发布的应用 → 公开主机名' : '2　服务器管理 → Ferry 服务 → HTTPS 入口'),
                  TextField(
                    controller: _address,
                    enabled: !_busy,
                    maxLength: 265,
                    autocorrect: false,
                    enableSuggestions: false,
                    decoration: const InputDecoration(labelText: '服务域名', hintText: 'ferry.example.org', border: OutlineInputBorder()),
                  ),
                  const Text('3　已授权设备 → 个人自建 → 出示配对码。核对服务域名与双方显示的数字。'),
                ],
                const RemoteHeading('读取配对码'),
                Text(
                  _domestic
                      ? '在另一台设备上选择「国内线路 · EMQX → 出示配对码」。可导入配对码截图，或直接粘贴邀请码。'
                      : widget.personal
                      ? '导入一次性配对码，Ferry 会先核对服务地址。'
                      : '已部署设备 → 国外线路 · Cloudflare → 出示配对码。可导入配对码截图，或直接粘贴邀请码。',
                ),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: [
                    FerryButton(
                      label: '导入二维码',
                      icon: Icons.qr_code_scanner_rounded,
                      style: FerryButtonStyle.soft,
                      onTap: _busy ? null : () => _act(() => _scan(clipboard: false)),
                    ),
                    FerryButton(
                      label: '粘贴截图',
                      icon: Icons.content_paste_rounded,
                      style: FerryButtonStyle.secondary,
                      onTap: _busy ? null : () => _act(() => _scan(clipboard: true)),
                    ),
                  ],
                ),
                const Text('也可以在另一台设备选择「复制一次性邀请码」，粘贴到下方。'),
                RemoteSecretInput(
                  controller: _code,
                  label: '邀请码',
                  enabled: !_busy,
                  maxLength: 4096,
                  onSubmit: () => _act(_join),
                ),
                ValueListenableBuilder(
                  valueListenable: _code,
                  builder: (ctx, value, _) => FerryButton(label: '加入配对', onTap: _busy || value.text.trim().isEmpty ? null : () => _act(_join)),
                ),
              ],
              if (peer == null)
                RemoteNote(
                  _domestic ? '仅限同一 EMQX 部署的设备。配对码不含客户端密码，请勿公开分享。' : '只绑定自己信任的设备。邀请码使用一次就失效，请勿公开分享。加入已有服务无需 Cloudflare Token。',
                  icon: Icons.lock_outline_rounded,
                ),
            ],
          ),
        ],
      ),
    );
  }
}
