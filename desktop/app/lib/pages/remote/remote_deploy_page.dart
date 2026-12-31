import 'dart:async';

import 'package:flutter/material.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_controller.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/util/remote_privacy.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/remote_ui.dart';

bool validServiceLabel(String label) => RegExp(r'^[a-z0-9](?:[a-z0-9-]{0,38}[a-z0-9])?$').hasMatch(label);

/// 只接受前缀或此区域的一级完整子域名。禁止将拼错的其他域名当成前缀再次拼接。
String? serviceHostname(String input, String zone) {
  if (zone.length > 251 || !zone.contains('.') || !RegExp(r'^[a-zA-Z0-9.-]+$').hasMatch(zone)) return null;
  if (zone.split('.').any((part) => part.isEmpty || part.length > 63 || part.startsWith('-') || part.endsWith('-'))) return null;
  final suffix = '.${zone.toLowerCase()}';
  final trimmed = input.trim();
  if (trimmed.length > 253 + 'https://'.length + './'.length || trimmed.codeUnits.any((c) => c < 33 || c > 126)) return null;
  final raw = trimmed.toLowerCase();
  var host = raw.startsWith('https://') ? raw.substring('https://'.length) : raw;
  if (host.endsWith('/')) host = host.substring(0, host.length - 1);
  if (host.endsWith('.')) host = host.substring(0, host.length - 1);
  // 只把完整域名当作可粘贴的网址，不将 https://name 或 name/ 扩写成另一地址。
  if (host != raw && !host.endsWith(suffix)) return null;
  final label = host.endsWith(suffix) ? host.substring(0, host.length - suffix.length) : host;
  if (!validServiceLabel(label) || label.length + suffix.length > 253) return null;
  return '$label$suffix';
}

class RevocationReminder extends StatelessWidget {
  final RemoteController controller;
  const RevocationReminder(this.controller, {super.key});

  @override
  Widget build(BuildContext context) {
    final domain = controller.revocationTarget;
    if (domain == null) return const SizedBox.shrink();
    return RemotePanel(
      children: [
        const RemoteHeading('部署凭证'),
        RemoteNote('Ferry 已清空本次部署输入的 Token。请到 Cloudflare 撤销用于 $domain 的授权。已部署的服务不受影响。', warning: true),
        Wrap(
          spacing: 8,
          runSpacing: 8,
          children: [
            FerryButton(
              label: '前往 Cloudflare 撤销',
              icon: Icons.open_in_new_rounded,
              onTap: () => remoteAction(context, () => openExternalRemote(Uri.https('dash.cloudflare.com', '/profile/api-tokens'))),
            ),
            FerryButton(
              label: '我已处理',
              style: FerryButtonStyle.secondary,
              onTap: () => remoteAction(context, () async {
                if (await confirmRemote(context, '关闭撤销提醒？', 'Ferry 无法代你撤销凭证。请先确认已在 Cloudflare 处理本次授权。', '关闭提醒')) {
                  controller.dismissReminder();
                }
              }),
            ),
          ],
        ),
      ],
    );
  }
}

class RemoteDeployPage extends StatefulWidget {
  final RemoteController controller;
  const RemoteDeployPage(this.controller, {super.key});

  @override
  State<RemoteDeployPage> createState() => _RemoteDeployPageState();
}

enum _Stage { authorize, checking, select, deploying }

class _RemoteDeployPageState extends State<RemoteDeployPage> {
  final _resumeClipboard = ClipboardPrivacy.pause();
  final _token = TextEditingController();
  final _prefix = TextEditingController(text: 'ferry');
  RemoteController get _controller => widget.controller;
  bool _workers = true;
  bool _networkWarning = false;
  bool _relay = false;
  bool _opening = false;
  bool _confirmStop = false;
  bool _stopping = false;
  _Stage _stage = _Stage.authorize;
  int _generation = 0;
  String _problem = '';
  DateTime? _expires;
  Timer? _expiry;
  RemoteJson? _authorization;
  List<RemoteJson> _choices = const [];
  RemoteJson? _selected;
  bool get _running => _stage == _Stage.deploying;
  bool get _expired => _expires != null && !_expires!.isAfter(DateTime.now());
  String? get _domain => _workers || _selected == null ? null : serviceHostname(_prefix.text, _selected!.string('name'));

  Color? get _actionForeground {
    final p = FerryPalette.ofContext(context);
    return p.isDark ? p.bg : null;
  }

  bool _active(int generation) => mounted && _generation == generation;

  void _clearAuthorization() {
    _generation++;
    _expiry?.cancel();
    _expiry = null;
    _expires = null;
    _authorization?.clear();
    _authorization = null;
    _token.clear();
  }

  @override
  void dispose() {
    _clearAuthorization();
    _resumeClipboard();
    _token.dispose();
    _prefix.dispose();
    super.dispose();
  }

  void _reset({bool? workers, String problem = ''}) {
    setState(() {
      _clearAuthorization();
      _stage = _Stage.authorize;
      _workers = workers ?? _workers;
      _networkWarning = false;
      _choices = const [];
      _selected = null;
      _prefix.text = 'ferry';
      _relay = _opening = _confirmStop = _stopping = false;
      _problem = problem;
    });
  }

  Future<void> _tokenUrl() async {
    if (_opening || _stage != _Stage.authorize) return;
    final generation = ++_generation;
    setState(() {
      _opening = true;
      _problem = '';
    });
    try {
      final value = _workers ? await _controller.command('tokenUrl', {'mode': 'workers'}) : await _controller.command('tokenUrl');
      if (!_active(generation)) return;
      final uri = value is String ? Uri.tryParse(value) : null;
      if (uri == null || uri.host != 'dash.cloudflare.com') throw const RemoteError('无法打开 Cloudflare 授权页。');
      await openExternalRemote(uri);
    } catch (e) {
      if (_active(generation)) _problem = remoteError(e);
    } finally {
      if (_active(generation)) setState(() => _opening = false);
    }
  }

  String _message(Object error, RemoteJson? request) {
    final message = remoteError(error);
    final secret = request?.string('token') ?? '';
    if ((secret.isNotEmpty && message.contains(secret)) || hasPrivateFerryText(message)) {
      return '授权或部署失败。请检查 Token 权限和有效期。';
    }
    return message;
  }

  // 免费模式仅在明确点击一键部署后查询账号。切换、取消或退出后，迟到的结果不得继续部署。
  Future<void> _check() async {
    if (_stage != _Stage.authorize || _opening || _token.text.trim().isEmpty) return;
    final generation = ++_generation;
    final request = <String, dynamic>{'token': _token.text.trim()};
    setState(() {
      _stage = _Stage.checking;
      _authorization = request;
      _token.clear();
      _problem = '';
    });
    try {
      final key = _workers ? 'accounts' : 'zones';
      final result = await _controller.command(key, request) as RemoteJson;
      if (!_active(generation)) return;
      final options = result.entriesOf(key, (item) => item);
      if (options.isEmpty) {
        throw RemoteError(
          _workers ? '未找到可部署的 Cloudflare 账号，请检查 Token 的账号范围和权限。' : '未找到已授权的可用域名。没有域名可切换到「免费地址」，已有域名请核对接入状态和授权范围。',
        );
      }
      // 不能先剔除异常项再认作单账号。账号名单不完整时拒绝自动部署。
      final ids = <String>{};
      for (final item in options) {
        if (item.string('id').trim().isEmpty ||
            !ids.add(item.string('id')) ||
            item.string('name').trim().isEmpty ||
            (!_workers && item.string('accountId').trim().isEmpty)) {
          throw const RemoteError('Cloudflare 返回的授权范围不完整，请重新验证。');
        }
      }
      final expires = result.string('expiresOn');
      if (expires.isNotEmpty) {
        _expires = DateTime.tryParse(expires);
        if (_expires == null || _expired) throw const RemoteError('Token 已过期或有效期无效，请重新授权。');
      }
      _choices = options;
      _networkWarning = _workers && result['networkWarning'] == true;
      _selected = !_workers || options.length == 1 ? options.first : null;
      _stage = _Stage.select;
      if (_workers && _selected != null && !_networkWarning) {
        await _deploy();
        return;
      }
      if (_expires != null) {
        _expiry = Timer(_expires!.difference(DateTime.now()), () {
          if (_active(generation)) _reset(problem: 'Token 已过期，请重新授权。');
        });
      }
      setState(() {});
    } catch (e) {
      if (_active(generation)) _reset(problem: _message(e, request));
    }
  }

  Future<void> _deploy() async {
    final choice = _selected;
    final domain = _domain;
    if (_stage != _Stage.select || choice == null || _authorization == null || (!_workers && domain == null)) return;
    if (_expired) {
      _reset(problem: 'Token 已过期，请重新授权。');
      return;
    }
    final params = <String, dynamic>{
      ..._authorization!,
      'allowRelay': _relay,
      if (_workers) ...{
        'mode': 'workers',
        'accountId': choice.string('id'),
      } else ...{
        'accountId': choice.string('accountId'),
        'zoneId': choice.string('id'),
        'domain': domain,
      },
    };
    setState(() {
      _clearAuthorization();
      _stage = _Stage.deploying;
      _problem = '';
    });
    final generation = _generation;
    try {
      await _controller.deploy(params);
      if (!mounted || generation != _generation) return;
      Navigator.pop(context);
    } catch (e) {
      if (_active(generation)) _reset(problem: _message(e, params));
    } finally {
      params.remove('token');
    }
  }

  Future<void> _stop() async {
    if (!_running || !_confirmStop || _stopping || !_controller.deploying) return;
    final generation = _generation;
    setState(() => _stopping = true);
    try {
      await _controller.cancelDeployment();
    } catch (e) {
      if (_active(generation)) {
        setState(() {
          _stopping = _confirmStop = false;
          _problem = remoteError(e);
        });
      }
    }
  }

  Future<void> _chooseZone() async {
    final generation = _generation;
    final selected = await showDialog<RemoteJson>(
      context: context,
      builder: (ctx) => SimpleDialog(
        title: const Text('选择已接入的域名'),
        children: [
          RadioGroup<RemoteJson>(
            groupValue: _selected,
            onChanged: (value) => Navigator.pop(ctx, value),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                for (final zone in _choices)
                  RadioListTile<RemoteJson>(value: zone, title: Text(zone.string('name')), subtitle: Text(zone.string('accountName'))),
              ],
            ),
          ),
        ],
      ),
    );
    if (_active(generation) && selected != null) setState(() => _selected = selected);
  }

  Widget _relaySwitch() => FerrySwitchRow(
    label: '允许加密中转',
    description: '无法直连时生效，可能产生 Cloudflare 费用。',
    descriptionColor: FerryPalette.ofContext(context).text2,
    value: _relay,
    divider: false,
    onChanged: (value) async {
      final generation = _generation;
      if (value && !await allowRelayDialog(context)) return;
      if (_active(generation)) setState(() => _relay = value);
    },
  );

  List<Widget> _authorizationForm(FerryPalette p) => [
    RemoteHeading(_workers ? '使用免费的 workers.dev 地址' : '使用自己的域名'),
    Text(
      _workers ? '无需购买域名，也不申请域名权限。沿用已有账号前缀，首次开通时自动分配随机前缀。' : '选择已接入 Cloudflare 的域名，再填写前缀或完整子域名。请为 Ferry 使用独立的地址。',
      style: TextStyle(color: p.text2, height: 1.5),
    ),
    const Text('1　注册或登录 Cloudflare → 个人资料 → API 令牌 → 创建令牌'),
    FerryButton(
      label: _opening ? '正在打开授权页…' : '创建部署 Token',
      icon: Icons.open_in_new_rounded,
      style: FerryButtonStyle.soft,
      onTap: _opening ? null : _tokenUrl,
    ),
    const Text('2　核对账号与权限 → 设置短有效期 → 创建并复制 Token → 粘贴到下方。'),
    RemoteSecretInput(
      // 一轮授权结束后丢弃输入框内部的撤销历史，避免 Ctrl+Z 恢复已经清空的凭证。
      key: ValueKey(_generation),
      controller: _token,
      label: '部署 Token',
      enabled: true,
      maxLength: 512,
      onSubmit: () => FocusScope.of(context).unfocus(),
    ),
    const RemoteNote('Token 仅本次使用，不写入磁盘。请勿粘贴全局密钥。结束后请到 Cloudflare 手动撤销。', icon: Icons.lock_outline_rounded),
    if (_workers) _relaySwitch(),
    ValueListenableBuilder(
      valueListenable: _token,
      builder: (ctx, value, _) => FerryButton(
        label: _workers ? '一键部署' : '选择域名',
        foregroundColor: _actionForeground,
        icon: _workers ? Icons.cloud_upload_outlined : null,
        trailingChevron: !_workers,
        onTap: _opening || value.text.trim().isEmpty ? null : _check,
      ),
    ),
  ];

  Widget _accounts() => RadioGroup<RemoteJson>(
    groupValue: _selected,
    onChanged: (value) => setState(() => _selected = value),
    child: ConstrainedBox(
      constraints: const BoxConstraints(maxHeight: 265),
      child: ListView.builder(
        primary: false,
        shrinkWrap: true,
        itemCount: _choices.length,
        itemBuilder: (ctx, i) {
          final account = _choices[i];
          return RadioListTile<RemoteJson>(
            value: account,
            title: Text(account.string('name')),
            subtitle: Text('账号 ID  ${account.string('id')}'),
          );
        },
      ),
    ),
  );

  List<Widget> _selection() {
    final domain = _domain;
    return [
      RemoteHeading(_workers ? (_choices.length == 1 ? '确认部署账号' : '选择部署账号') : '选择域名'),
      if (_workers) ...[
        if (_networkWarning) const RemoteNote('当前网络未能访问 workers.dev，部署后可能连不上。尚未创建服务，可以换个网络重试或改用自有域名。', warning: true),
        if (_choices.length > 1) const Text('这枚 Token 可以访问多个账号。请选择一个账号，Ferry 只会在选中的账号中部署。'),
        _accounts(),
      ] else ...[
        RemoteRow(
          title: _selected!.string('name'),
          subtitle: _selected!.string('accountName'),
          icon: Icons.language_rounded,
          onTap: _choices.length > 1 ? _chooseZone : null,
        ),
        const Text('3　Cloudflare 控制台 → 已激活的域名 → 选择未占用的子域名'),
        TextField(
          controller: _prefix,
          autocorrect: false,
          enableSuggestions: false,
          onChanged: (_) => setState(() {}),
          decoration: const InputDecoration(labelText: '前缀或完整子域名', border: OutlineInputBorder()),
        ),
        if (domain != null) ...[
          SelectableText(domain),
          const RemoteNote('部署时会检查地址是否已被占用。请使用专用的子域名。'),
        ] else
          RemoteNote(
            _prefix.text.contains('.') || _prefix.text.contains('/')
                ? '完整地址应为所选域名 ${_selected!.string('name')} 下的一级子域名。可带 https://，请勿包含账号、端口、路径或参数。'
                : '前缀可用 1 至 40 个英文字母、数字或短横线，首尾不能是短横线。',
            warning: true,
          ),
      ],
      if (_expires != null)
        RemoteNote('Token 到期时间为 ${_expires!.toLocal().toString().split('.').first}。', icon: Icons.schedule_rounded)
      else
        const RemoteNote('未获取到到期时间。完成部署后请及时撤销 Token。', warning: true),
      _relaySwitch(),
      Wrap(
        spacing: 10,
        runSpacing: 8,
        children: [
          FerryButton(label: '返回', style: FerryButtonStyle.secondary, onTap: () => _reset()),
          FerryButton(
            label: _networkWarning ? '继续部署' : '一键部署',
            icon: Icons.cloud_upload_outlined,
            foregroundColor: _actionForeground,
            onTap: _selected == null || (!_workers && domain == null) ? null : _deploy,
          ),
        ],
      ),
    ];
  }

  List<Widget> _progress() => [
    const RemoteHeading('正在部署'),
    Text(_workers ? '${_selected!.string('name')} · workers.dev' : _domain!),
    const LinearProgressIndicator(),
    ListenableBuilder(
      listenable: _controller,
      builder: (ctx, _) {
        final step = _controller.state.deployStep;
        return RemoteNote(step.isEmpty ? '正在连接 Cloudflare…' : step, icon: Icons.cloud_sync_outlined);
      },
    ),
    if (_stopping)
      const Text('正在取消部署…')
    else if (_confirmStop) ...[
      const RemoteNote('取消本次部署？已完成的云端操作可能保留。退出后请在 Cloudflare 检查资源并撤销本次授权。', warning: true),
      Wrap(
        spacing: 10,
        runSpacing: 8,
        children: [
          FerryButton(label: '继续部署', foregroundColor: _actionForeground, onTap: () => setState(() => _confirmStop = false)),
          FerryButton(label: '确认取消', style: FerryButtonStyle.danger, onTap: _stop),
        ],
      ),
    ] else
      FerryButton(label: '取消部署', style: FerryButtonStyle.secondary, onTap: () => setState(() => _confirmStop = true)),
  ];

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return PopScope(
      canPop: !_running,
      onPopInvokedWithResult: (popped, _) {
        if (popped) {
          _clearAuthorization();
        } else if (_running && !_stopping) {
          setState(() => _confirmStop = true);
        }
      },
      child: RemoteFrame(
        title: '部署私人服务',
        children: [
          RemotePanel(
            children: [
              if (!_running)
                SingleChildScrollView(
                  scrollDirection: Axis.horizontal,
                  primary: false,
                  child: FerrySlidingSegmented<bool>(
                    values: const [true, false],
                    value: _workers,
                    onChanged: (workers) {
                      if (workers != _workers && !_running) _reset(workers: workers);
                    },
                    itemBuilder: (ctx, workers, selected, hover) => Semantics(
                      selected: selected,
                      button: true,
                      child: Padding(
                        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
                        child: Text(
                          workers ? '免费地址' : '自有域名',
                          style: Theme.of(ctx).textTheme.bodyMedium!.copyWith(
                            fontSize: 13,
                            fontWeight: selected ? FontWeight.w700 : FontWeight.w500,
                            color: selected || hover ? p.text : p.text2,
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
              if (_problem.isNotEmpty) RemoteNote(_problem, error: true),
              if (_stage == _Stage.authorize)
                ..._authorizationForm(p)
              else if (_stage == _Stage.checking) ...[
                RemoteHeading(_workers ? '正在检查网络和账号' : '正在读取域名'),
                const LinearProgressIndicator(),
                FerryButton(label: '取消验证', style: FerryButtonStyle.secondary, onTap: () => _reset()),
              ] else if (_stage == _Stage.select)
                ..._selection()
              else
                ..._progress(),
            ],
          ),
          if (_problem.isNotEmpty && !_running && _controller.revocationTarget != null)
            ListenableBuilder(listenable: _controller, builder: (_, _) => RevocationReminder(_controller)),
        ],
      ),
    );
  }
}
