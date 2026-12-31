// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
import 'dart:async';
import 'dart:io';
import 'dart:math';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/gen/strings.g.dart';
import 'package:localsend_app/model/cross_file.dart';
import 'package:localsend_app/provider/local_ip_provider.dart';
import 'package:localsend_app/provider/network/server/server_provider.dart';
import 'package:localsend_app/provider/settings_provider.dart';
import 'package:localsend_app/util/native/platform_check.dart';
import 'package:localsend_app/util/native/windows_hotspot.dart';
import 'package:localsend_app/util/ui/snackbar.dart';
import 'package:localsend_app/widget/dialogs/pin_dialog.dart';
import 'package:localsend_app/widget/dialogs/qr_dialog.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/responsive_list_view.dart';
import 'package:localsend_isolates/util/sleep.dart';
import 'package:logging/logging.dart';
import 'package:pretty_qr_code/pretty_qr_code.dart';
import 'package:refena_flutter/refena_flutter.dart';
import 'package:routerino/routerino.dart';

final _logger = Logger('WebSharePage');

enum _ServerState { initializing, running, error, stopping }

enum _HotspotState { starting, active, error, lanFallback }

enum _PeerView { phone, pc }

/// The picker is independent of starting a hotspot or an HTTP server.
class WebSharePeerPicker extends StatelessWidget {
  const WebSharePeerPicker({required this.pc, required this.onChanged, super.key});
  final bool pc;
  final ValueChanged<bool> onChanged;

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return FerrySlidingSegmented<bool>(
      values: const [false, true],
      value: pc,
      onChanged: onChanged,
      trackRadius: 10,
      pillRadius: 8,
      pillColor: p.accent,
      pillInk: p.onAccent,
      trackBorder: Border.all(color: p.border),
      pillShadow: const [],
      itemBuilder: (_, item, selected, hover) => Padding(
        padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
        child: AnimatedDefaultTextStyle(
          duration: FerryThemeFrame.inkDuration(context, 180),
          curve: Curves.easeOutCubic,
          style: TextStyle(
            fontFamily: Theme.of(context).textTheme.bodyMedium?.fontFamily,
            fontSize: 12.5,
            fontWeight: FontWeight.w600,
            color: hover ? p.text : p.text2,
          ),
          child: Text(!item ? '手机接收（双二维码）' : '电脑接收（大字直连）'),
        ),
      ),
    );
  }
}

/// Ferry 面对面网页快传页面（完全替代原版 LocalSend 网页链接页）：
/// - 进入即自动开启 HTTP 网页服务 + Windows 临时热点 + 4 位 PIN，沿用自动放行设置
/// - 手机视图：双二维码（扫码连网 + 扫码直达下载/上传）
/// - 电脑视图：大字号 SSID / 密码 / 短网址 + 一键复制连接卡片
/// - 退出页面关闭临时热点，恢复进入前的监听开关
class WebSharePage extends StatefulWidget {
  /// 要分享的文件列表；为 `null` 时进入网页接收（上传）模式。
  final List<CrossFile>? files;

  const WebSharePage({this.files});

  @override
  State<WebSharePage> createState() => _WebSharePageState();
}

class _WebSharePageState extends State<WebSharePage> with Refena {
  _ServerState _stateEnum = _ServerState.initializing;
  String? _initializedError;

  _HotspotState _hotspotState = _HotspotState.starting;
  WindowsHotspotSession? _hotspotSession;
  String? _hotspotError;
  bool? _firewallPublicAllowed;
  bool? _listeningBeforeShare;
  bool _showWifiPassword = false;
  _PeerView _peerView = _PeerView.phone;

  bool get _sendMode => widget.files != null;
  bool get _isWindows => checkPlatform([TargetPlatform.windows]);

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) unawaited(_init());
    });
  }

  String _generateFourDigitPin() {
    final rng = Random.secure();
    return List.generate(4, (_) => rng.nextInt(10).toString()).join();
  }

  Future<void> _init() async {
    final settings = ref.read(settingsProvider);
    setState(() {
      _stateEnum = _ServerState.initializing;
      _initializedError = null;
    });
    await sleepAsync(300);
    if (!mounted) return;

    try {
      final files = widget.files;
      final previousState = ref.read(serverProvider);
      _listeningBeforeShare ??= previousState != null;
      final wasWebActive = previousState?.webSendState != null || previousState?.webUpload == true;
      final webPin = wasWebActive
          ? (previousState?.webPin ?? _generateFourDigitPin())
          : (files == null ? (settings.receivePin ?? _generateFourDigitPin()) : _generateFourDigitPin());

      if (files != null) {
        await ref
            .notifier(serverProvider)
            .restartServerWithWebSend(
              alias: settings.alias,
              port: settings.port,
              https: false,
              files: files,
              webPin: webPin,
            );
      } else {
        await ref
            .notifier(serverProvider)
            .restartServer(
              alias: settings.alias,
              port: settings.port,
              https: false,
              webUpload: true,
              webPin: webPin,
            );
      }

      if (!mounted) return;
      setState(() {
        _stateEnum = _ServerState.running;
      });

      if (_isWindows) {
        await _startHotspot();
      } else {
        setState(() {
          _hotspotState = _HotspotState.lanFallback;
        });
      }
    } catch (e) {
      if (mounted) {
        setState(() {
          _stateEnum = _ServerState.error;
          _initializedError = e.toString();
        });
      }
    }
  }

  Future<void> _startHotspot() async {
    if (!_isWindows) return;
    setState(() {
      _hotspotState = _HotspotState.starting;
      _hotspotError = null;
    });

    try {
      final session = await WindowsHotspotHelper.startHotspot();
      if (!mounted || _stateEnum != _ServerState.running) {
        await WindowsHotspotHelper.stopHotspot(session);
        return;
      }

      _hotspotSession = session;
      await ref.redux(localIpProvider).dispatchAsync(FetchLocalIpAction());
      final fwOk = await WindowsHotspotHelper.checkPublicFirewallAllowed();
      if (!mounted || _hotspotSession != session) return;

      setState(() {
        _hotspotState = _HotspotState.active;
        _firewallPublicAllowed = fwOk;
      });
    } catch (e) {
      _logger.warning('Failed to start Windows hotspot', e);
      if (!mounted) return;
      setState(() {
        _hotspotState = _HotspotState.error;
        _hotspotError = e.toString();
      });
    }
  }

  Future<void> _revertServerState() async {
    final session = _hotspotSession;
    _hotspotSession = null;
    final server = ref.notifier(serverProvider);
    try {
      if (session != null) await WindowsHotspotHelper.stopHotspot(session);
    } finally {
      if (_listeningBeforeShare == true) {
        await server.restartServerFromSettings();
      } else {
        await server.stopServer();
      }
    }
  }

  Future<void> _copyText(String text, String tip) async {
    await Clipboard.setData(ClipboardData(text: text));
    if (mounted) {
      context.showSnackBar(tip);
    }
  }

  void _copyPcBundle({
    required WindowsHotspotSession session,
    required int port,
    required String? pin,
  }) {
    final baseUrl = 'http://${session.gatewayIp}:$port';
    final urlWithPin = pin != null ? '$baseUrl/?pin=${Uri.encodeQueryComponent(pin)}' : baseUrl;
    final lines = <String>[
      '【Ferry 网页快传】',
      '1. 连接 Wi-Fi：${session.ssid}  密码：${session.passphrase}',
      '2. 浏览器打开：$urlWithPin',
      if (pin != null) '（若手输网址 $baseUrl，PIN 码为 $pin）',
    ];
    unawaited(_copyText(lines.join('\n'), '已复制电脑连接卡片（可直接发微信/QQ）'));
  }

  Future<void> _editPin() async {
    final String? newPin = await showDialog<String>(
      context: context,
      builder: (_) => const PinDialog(
        obscureText: false,
        generateRandom: true,
      ),
    );
    if (newPin != null && newPin.isNotEmpty) {
      await ref.notifier(serverProvider).setWebPin(newPin);
    }
  }

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);

    return PopScope(
      onPopInvokedWithResult: (_, _) async {
        if (_stateEnum == _ServerState.initializing || _stateEnum == _ServerState.stopping) {
          return;
        }

        setState(() {
          _stateEnum = _ServerState.stopping;
        });
        await sleepAsync(150);
        try {
          await _revertServerState();
        } catch (e) {
          _logger.warning('Failed to restore the server', e);
        }
        await sleepAsync(150);

        if (context.mounted) {
          context.pop();
        }
      },
      canPop: false,
      child: Scaffold(
        backgroundColor: p.bg,
        appBar: AppBar(
          backgroundColor: p.card,
          surfaceTintColor: Colors.transparent,
          title: Text(
            _sendMode ? '网页链接分享' : '网页链接接收',
            style: TextStyle(fontSize: 17, fontWeight: FontWeight.w700, color: p.text),
          ),
        ),
        body: Builder(
          builder: (context) {
            if (_stateEnum != _ServerState.running) {
              return Center(
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    if (_stateEnum == _ServerState.initializing || _stateEnum == _ServerState.stopping) ...[
                      CircularProgressIndicator(color: p.accent),
                      const SizedBox(height: 16),
                      Text(
                        _stateEnum == _ServerState.initializing
                            ? '正在启动网页快传服务…'
                            : (_hotspotSession != null && !_hotspotSession!.alreadyRunning
                                ? '正在关闭临时热点并恢复常规服务…'
                                : '正在恢复常规服务…'),
                        style: Theme.of(context).textTheme.titleMedium?.copyWith(color: p.text),
                      ),
                    ] else if (_initializedError != null) ...[
                      Icon(Icons.error_outline, size: 48, color: p.red),
                      const SizedBox(height: 10),
                      Text('网页快传启动失败', style: Theme.of(context).textTheme.titleLarge),
                      const SizedBox(height: 10),
                      SelectableText(_initializedError!, style: Theme.of(context).textTheme.bodyMedium),
                    ],
                  ],
                ),
              );
            }

            final serverState = context.watch(serverProvider);
            final webSendState = serverState?.webSendState;
            if (serverState == null || (_sendMode && webSendState == null)) {
              return Center(child: CircularProgressIndicator(color: p.accent));
            }
            final networkState = context.watch(localIpProvider);
            final settings = context.watch(settingsProvider);
            final pin = serverState.webPin;
            final hotspotActive = _hotspotState == _HotspotState.active && _hotspotSession != null;

            return ResponsiveListView(
              padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 18),
              maxWidth: 860,
              children: [
                // 1. 顶部精简状态条（自动管理热点，无需手动开关）
                _buildStatusStrip(p, serverState.port),
                const SizedBox(height: 14),

                // 2A. 热点拉起中
                if (_hotspotState == _HotspotState.starting) ...[
                  FerryCard(
                    child: Padding(
                      padding: const EdgeInsets.symmetric(vertical: 28),
                      child: Column(
                        children: [
                          CircularProgressIndicator(color: p.accent),
                          const SizedBox(height: 14),
                          Text(
                            '正在自动拉起临时热点并生成连接码…',
                            style: TextStyle(fontSize: 14, fontWeight: FontWeight.w600, color: p.text),
                          ),
                          const SizedBox(height: 4),
                          Text(
                            '退出本页时将自动关闭热点',
                            style: TextStyle(fontSize: 12, color: p.text3),
                          ),
                        ],
                      ),
                    ),
                  ),
                  const SizedBox(height: 14),
                ],

                // 2B. 主视图：手机双二维码 / 电脑大字直连
                if (hotspotActive) ...[
                  _buildPeerModeBar(
                    p: p,
                    session: _hotspotSession!,
                    port: serverState.port,
                    pin: pin,
                  ),
                  const SizedBox(height: 12),
                  _buildHotspotDualCards(
                    p: p,
                    session: _hotspotSession!,
                    port: serverState.port,
                    pin: pin,
                  ),
                  const SizedBox(height: 14),
                ],

                // 2C. 仅在无无线网卡或用户主动回退时显示当前局域网单地址
                if (_hotspotState == _HotspotState.lanFallback) ...[
                  _buildLanFallbackCard(
                    p: p,
                    ips: networkState.localIps,
                    port: serverState.port,
                    pin: pin,
                  ),
                  const SizedBox(height: 14),
                ],

                // 3. 连接与下载请求（分享模式）
                if (webSendState != null) ...[
                  FerryCard(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        FerryCardHeader(
                          title: t.webSharePage.requests,
                          trailing: FerryTag(
                            text: '${webSendState.sessions.length} 台',
                            color: p.text2,
                            background: p.fill,
                          ),
                        ),
                        const SizedBox(height: 8),
                        if (webSendState.sessions.isEmpty)
                          Padding(
                            padding: const EdgeInsets.symmetric(vertical: 8),
                            child: Text(
                              '等待对方连接，扫码或打开网址后会自动出现在这里',
                              style: TextStyle(fontSize: 12.5, color: p.text3),
                            ),
                          ),
                        ...webSendState.sessions.entries.map((entry) {
                          final session = entry.value;
                          return Container(
                            margin: const EdgeInsets.only(bottom: 8),
                            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
                            decoration: BoxDecoration(
                              color: p.fill,
                              borderRadius: BorderRadius.circular(10),
                            ),
                            child: Row(
                              children: [
                                Expanded(
                                  child: Column(
                                    crossAxisAlignment: CrossAxisAlignment.start,
                                    children: [
                                      Text(
                                        session.deviceInfo,
                                        style: TextStyle(
                                          fontSize: 13.5,
                                          fontWeight: FontWeight.w600,
                                          color: session.pending ? Theme.of(context).colorScheme.warning : p.text,
                                        ),
                                      ),
                                      const SizedBox(height: 2),
                                      Text(session.ip, style: TextStyle(fontSize: 12, color: p.text3)),
                                    ],
                                  ),
                                ),
                                if (session.pending) ...[
                                  FerryButton(
                                    label: '拒绝',
                                    style: FerryButtonStyle.danger,
                                    compact: true,
                                    onTap: () => ref.notifier(serverProvider).declineWebSendRequest(session.sessionId),
                                  ),
                                  const SizedBox(width: 8),
                                  FerryButton(
                                    label: '允许',
                                    style: FerryButtonStyle.primary,
                                    compact: true,
                                    onTap: () => ref.notifier(serverProvider).acceptWebSendRequest(session.sessionId),
                                  ),
                                ] else
                                  FerryTag(
                                    text: t.general.accepted,
                                    color: p.green,
                                    background: p.greenBg,
                                  ),
                              ],
                            ),
                          );
                        }),
                      ],
                    ),
                  ),
                  const SizedBox(height: 14),
                ],

                // 4. 精简安全控制（仅保留 PIN 保护 + 自动放行）
                FerryCard(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      const FerryCardHeader(title: '放行设置'),
                      const SizedBox(height: 10),
                      _buildOptionRow(
                        p: p,
                        title: 'PIN 码保护',
                        subtitle: pin != null ? '当前 PIN：$pin（扫码自动携带，手输网址需验证）' : '已关闭（依赖热点密码保护）',
                        value: pin != null,
                        onChanged: (value) async {
                          if (pin != null) {
                            await ref.notifier(serverProvider).setWebPin(null);
                          } else {
                            await _editPin();
                          }
                        },
                      ),
                      const SizedBox(height: 8),
                      _buildOptionRow(
                        p: p,
                        title: '自动放行下载',
                        subtitle: '验证 PIN 后直接放行，无需再回电脑点确认',
                        value: webSendState != null ? webSendState.autoAccept : settings.receiveViaLinkAutoAccept,
                        onChanged: (value) async {
                          if (webSendState != null) {
                            ref.notifier(serverProvider).setWebSendAutoAccept(value);
                            await ref.notifier(settingsProvider).setShareViaLinkAutoAccept(value);
                          } else {
                            await ref.notifier(settingsProvider).setReceiveViaLinkAutoAccept(value);
                          }
                        },
                      ),
                    ],
                  ),
                ),
              ],
            );
          },
        ),
      ),
    );
  }

  Widget _buildStatusStrip(FerryPalette p, int port) {
    final session = _hotspotSession;

    return FerryCard(
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              FerryIconTile(
                icon: _hotspotState == _HotspotState.lanFallback
                    ? Icons.lan_rounded
                    : Icons.wifi_tethering_rounded,
                color: _hotspotState == _HotspotState.error ? p.red : p.accent,
                background: _hotspotState == _HotspotState.error ? p.redBg : p.accentSoft,
              ),
              const SizedBox(width: 12),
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
                          _hotspotState == _HotspotState.lanFallback ? '当前局域网直传' : '面对面临时热点已托管',
                          style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: p.text),
                        ),
                        if (_hotspotState == _HotspotState.active && session != null)
                          FerryTag(
                            text: '运行中 · ${session.gatewayIp}:$port',
                            color: p.green,
                            background: p.greenBg,
                          )
                        else if (_hotspotState == _HotspotState.starting)
                          FerryTag(
                            text: '启动中…',
                            color: p.accent,
                            background: p.accentSoft,
                          )
                        else if (_hotspotState == _HotspotState.error)
                          FerryTag(
                            text: '热点启动失败',
                            color: p.red,
                            background: p.redBg,
                          )
                        else
                          FerryTag(
                            text: '同网直连',
                            color: p.text2,
                            background: p.fill,
                          ),
                      ],
                    ),
                    const SizedBox(height: 2),
                    Text(
                      _hotspotState == _HotspotState.lanFallback
                          ? '对方设备连入与本机相同的 Wi-Fi / 局域网后扫码即可访问。'
                          : '免同一 Wi-Fi、零流量；返回上一页时自动关闭热点并恢复常规传输。',
                      style: TextStyle(fontSize: 12, color: p.text2),
                    ),
                  ],
                ),
              ),
              if (_hotspotState == _HotspotState.error) ...[
                const SizedBox(width: 8),
                FerryButton(
                  label: '重试热点',
                  style: FerryButtonStyle.primary,
                  compact: true,
                  onTap: _startHotspot,
                ),
                const SizedBox(width: 6),
                FerryButton(
                  label: '改用局域网',
                  style: FerryButtonStyle.secondary,
                  compact: true,
                  onTap: () => setState(() => _hotspotState = _HotspotState.lanFallback),
                ),
              ] else if (_hotspotState == _HotspotState.lanFallback && _isWindows) ...[
                const SizedBox(width: 8),
                FerryButton(
                  label: '切回临时热点',
                  style: FerryButtonStyle.soft,
                  compact: true,
                  onTap: _startHotspot,
                ),
              ],
            ],
          ),
          if (_hotspotError != null && _hotspotState == _HotspotState.error) ...[
            const SizedBox(height: 10),
            Container(
              width: double.infinity,
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
              decoration: BoxDecoration(
                color: p.redBg,
                borderRadius: BorderRadius.circular(10),
              ),
              child: Text(
                '原因：$_hotspotError',
                style: TextStyle(fontSize: 12, color: p.red),
              ),
            ),
          ],
          if (_hotspotState == _HotspotState.active && session != null && !session.ipVerified) ...[
            const SizedBox(height: 10),
            Container(
              width: double.infinity,
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
              decoration: BoxDecoration(
                color: p.fill,
                borderRadius: BorderRadius.circular(10),
              ),
              child: Text(
                '提示：热点已启动（来源：${session.profileName}），若开启了代理 TUN 模式导致对方打不开网页，请暂时关闭 TUN 后重试。',
                style: TextStyle(fontSize: 12, color: p.text2),
              ),
            ),
          ],
          if (_hotspotState == _HotspotState.active && _firewallPublicAllowed == false) ...[
            const SizedBox(height: 10),
            Container(
              width: double.infinity,
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
              decoration: BoxDecoration(
                color: p.redBg,
                borderRadius: BorderRadius.circular(10),
              ),
              child: Row(
                children: [
                  Expanded(
                    child: Text(
                      '检测到 Windows 防火墙公用网络可能未放行 Ferry，对方连入热点后可能超时。',
                      style: TextStyle(fontSize: 12, color: p.red),
                    ),
                  ),
                  const SizedBox(width: 8),
                  FerryButton(
                    label: '复制放行命令',
                    style: FerryButtonStyle.secondary,
                    compact: true,
                    onTap: () {
                      final exe = Platform.resolvedExecutable;
                      final cmd =
                          'netsh advfirewall firewall add rule name="Ferry Hotspot" dir=in action=allow program="$exe" profile=private,public protocol=TCP localport=53317';
                      unawaited(_copyText(cmd, '已复制管理员放行命令'));
                    },
                  ),
                ],
              ),
            ),
          ],
        ],
      ),
    );
  }

  Widget _buildLanFallbackCard({
    required FerryPalette p,
    required List<String> ips,
    required int port,
    required String? pin,
  }) {
    final primaryIp = ips.isNotEmpty ? ips.first : '127.0.0.1';
    final baseUrl = 'http://$primaryIp:$port';
    final urlWithPin = pin != null ? '$baseUrl/?pin=${Uri.encodeQueryComponent(pin)}' : baseUrl;

    return FerryCard(
      child: Column(
        children: [
          Container(
            padding: const EdgeInsets.all(10),
            decoration: BoxDecoration(
              color: Colors.white,
              borderRadius: BorderRadius.circular(14),
              border: Border.all(color: p.border),
            ),
            child: SizedBox(
              width: 170,
              height: 170,
              child: PrettyQrView.data(
                errorCorrectLevel: QrErrorCorrectLevel.Q,
                data: urlWithPin,
                decoration: const PrettyQrDecoration(
                  shape: PrettyQrSmoothSymbol(roundFactor: 0, color: Color(0xFF132820)),
                ),
              ),
            ),
          ),
          const SizedBox(height: 12),
          SelectableText(
            baseUrl,
            style: TextStyle(
              fontFamily: 'Consolas',
              fontSize: 18,
              fontWeight: FontWeight.w800,
              color: p.accent,
            ),
          ),
          const SizedBox(height: 6),
          Text(
            pin != null ? 'PIN：$pin（扫码自动携带）' : '未设置 PIN',
            style: TextStyle(fontSize: 12.5, color: p.text2),
          ),
          const SizedBox(height: 10),
          FerryButton(
            label: '复制直达链接',
            icon: Icons.content_copy_rounded,
            style: FerryButtonStyle.primary,
            compact: true,
            onTap: () => _copyText(urlWithPin, '已复制直达链接'),
          ),
        ],
      ),
    );
  }

  Widget _buildPeerModeBar({
    required FerryPalette p,
    required WindowsHotspotSession session,
    required int port,
    required String? pin,
  }) {
    return Wrap(
      spacing: 10,
      runSpacing: 8,
      alignment: WrapAlignment.spaceBetween,
      crossAxisAlignment: WrapCrossAlignment.center,
      children: [
        WebSharePeerPicker(
          pc: _peerView == _PeerView.pc,
          onChanged: (pc) => setState(() => _peerView = pc ? _PeerView.pc : _PeerView.phone),
        ),
        FerryButton(
          label: '复制电脑连接卡片',
          icon: Icons.copy_all_rounded,
          style: FerryButtonStyle.primary,
          compact: true,
          onTap: () => _copyPcBundle(session: session, port: port, pin: pin),
        ),
      ],
    );
  }

  Widget _buildHotspotDualCards({
    required FerryPalette p,
    required WindowsHotspotSession session,
    required int port,
    required String? pin,
  }) {
    final wifiPayload = buildWifiQrPayload(ssid: session.ssid, passphrase: session.passphrase);
    final baseUrl = 'http://${session.gatewayIp}:$port';
    final urlWithPin = pin != null ? '$baseUrl/?pin=${Uri.encodeQueryComponent(pin)}' : baseUrl;
    final formattedPass = formatPassphraseForDisplay(session.passphrase);
    final isPc = _peerView == _PeerView.pc;

    final leftCard = FerryCard(
      borderColor: p.accent.withValues(alpha: 0.45),
      child: Column(
        children: [
          Row(
            children: [
              _stepBadge(p, '1'),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  isPc ? '电脑连入临时局域网' : '扫码连入临时局域网',
                  style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: p.text),
                ),
              ),
            ],
          ),
          const SizedBox(height: 14),
          if (!isPc)
            Container(
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(
                color: Colors.white,
                borderRadius: BorderRadius.circular(14),
                border: Border.all(color: p.border),
              ),
              child: SizedBox(
                width: 170,
                height: 170,
                child: PrettyQrView.data(
                  errorCorrectLevel: QrErrorCorrectLevel.M,
                  data: wifiPayload,
                  decoration: const PrettyQrDecoration(
                    shape: PrettyQrSmoothSymbol(roundFactor: 0, color: Color(0xFF132820)),
                  ),
                ),
              ),
            )
          else
            Container(
              width: double.infinity,
              padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 20),
              decoration: BoxDecoration(
                color: p.fill,
                borderRadius: BorderRadius.circular(14),
              ),
              child: Column(
                children: [
                  Text('Wi-Fi 名称', style: TextStyle(fontSize: 11.5, color: p.text3)),
                  const SizedBox(height: 4),
                  SelectableText(
                    session.ssid,
                    style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: p.text),
                  ),
                  const SizedBox(height: 12),
                  Text('热点密码', style: TextStyle(fontSize: 11.5, color: p.text3)),
                  const SizedBox(height: 4),
                  SelectableText(
                    formattedPass,
                    style: TextStyle(
                      fontFamily: 'Consolas',
                      fontSize: 24,
                      fontWeight: FontWeight.w800,
                      letterSpacing: 1.5,
                      color: p.accent,
                    ),
                  ),
                  const SizedBox(height: 10),
                  FerryButton(
                    label: '复制密码',
                    style: FerryButtonStyle.secondary,
                    compact: true,
                    onTap: () => _copyText(session.passphrase, '已复制热点密码'),
                  ),
                ],
              ),
            ),
          const SizedBox(height: 12),
          Container(
            padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
            decoration: BoxDecoration(color: p.fill, borderRadius: BorderRadius.circular(10)),
            child: Column(
              children: [
                Row(
                  children: [
                    Text('网络名', style: TextStyle(fontSize: 11.5, color: p.text3)),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        session.ssid,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w600, color: p.text),
                      ),
                    ),
                    InkWell(
                      onTap: () => _copyText(session.ssid, '已复制热点名称'),
                      child: Padding(
                        padding: const EdgeInsets.all(4),
                        child: Icon(Icons.content_copy_rounded, size: 14, color: p.text2),
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 4),
                Row(
                  children: [
                    Text('密码', style: TextStyle(fontSize: 11.5, color: p.text3)),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        _showWifiPassword ? formattedPass : '••••••••',
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(fontFamily: 'Consolas', fontSize: 12.5, fontWeight: FontWeight.w600, color: p.text),
                      ),
                    ),
                    InkWell(
                      onTap: () => setState(() => _showWifiPassword = !_showWifiPassword),
                      child: Padding(
                        padding: const EdgeInsets.all(4),
                        child: Icon(
                          _showWifiPassword ? Icons.visibility_off_rounded : Icons.visibility_rounded,
                          size: 14,
                          color: p.text2,
                        ),
                      ),
                    ),
                    InkWell(
                      onTap: () => _copyText(session.passphrase, '已复制热点密码'),
                      child: Padding(
                        padding: const EdgeInsets.all(4),
                        child: Icon(Icons.content_copy_rounded, size: 14, color: p.text2),
                      ),
                    ),
                  ],
                ),
              ],
            ),
          ),
          const SizedBox(height: 8),
          Text(
            isPc ? '电脑右下角选此 Wi-Fi 输密码连入；若提前收到了连接卡片可直接粘贴。' : '用手机自带相机扫描并点「加入」。提示无互联网时选「保持连接」，零流量消耗。',
            textAlign: TextAlign.center,
            style: TextStyle(fontSize: 11.5, color: p.text3),
          ),
        ],
      ),
    );

    final rightCard = FerryCard(
      borderColor: p.accent.withValues(alpha: 0.45),
      child: Column(
        children: [
          Row(
            children: [
              _stepBadge(p, '2'),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  isPc
                      ? (_sendMode ? '电脑浏览器打开下载' : '电脑浏览器打开上传')
                      : (_sendMode ? '扫码打开浏览器下载' : '扫码打开浏览器上传'),
                  style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: p.text),
                ),
              ),
              InkWell(
                onTap: () async {
                  await showDialog(
                    context: context,
                    builder: (_) => QrDialog(
                      data: urlWithPin,
                      label: baseUrl,
                      listenIncomingWebSendRequests: _sendMode,
                      pin: pin,
                    ),
                  );
                },
                child: Padding(
                  padding: const EdgeInsets.all(4),
                  child: Icon(Icons.open_in_full_rounded, size: 16, color: p.text2),
                ),
              ),
            ],
          ),
          const SizedBox(height: 14),
          if (!isPc)
            Container(
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(
                color: Colors.white,
                borderRadius: BorderRadius.circular(14),
                border: Border.all(color: p.border),
              ),
              child: SizedBox(
                width: 170,
                height: 170,
                child: PrettyQrView.data(
                  errorCorrectLevel: QrErrorCorrectLevel.Q,
                  data: urlWithPin,
                  decoration: const PrettyQrDecoration(
                    shape: PrettyQrSmoothSymbol(roundFactor: 0, color: Color(0xFF132820)),
                  ),
                ),
              ),
            )
          else
            Container(
              width: double.infinity,
              padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 20),
              decoration: BoxDecoration(
                color: p.fill,
                borderRadius: BorderRadius.circular(14),
              ),
              child: Column(
                children: [
                  Text('浏览器地址栏输入', style: TextStyle(fontSize: 11.5, color: p.text3)),
                  const SizedBox(height: 6),
                  SelectableText(
                    '${session.gatewayIp}:$port',
                    style: TextStyle(
                      fontFamily: 'Consolas',
                      fontSize: 20,
                      fontWeight: FontWeight.w800,
                      color: p.accent,
                    ),
                  ),
                  const SizedBox(height: 10),
                  Text(
                    pin != null ? '安全 PIN：$pin' : '免 PIN 直连（已由热点密码保护）',
                    style: TextStyle(fontSize: 13.5, fontWeight: FontWeight.w700, color: p.text),
                  ),
                  const SizedBox(height: 10),
                  FerryButton(
                    label: '复制免输 PIN 链接',
                    style: FerryButtonStyle.secondary,
                    compact: true,
                    onTap: () => _copyText(urlWithPin, '已复制直达链接'),
                  ),
                ],
              ),
            ),
          const SizedBox(height: 12),
          Container(
            padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
            decoration: BoxDecoration(color: p.fill, borderRadius: BorderRadius.circular(10)),
            child: Column(
              children: [
                Row(
                  children: [
                    Text('网址', style: TextStyle(fontSize: 11.5, color: p.text3)),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        baseUrl,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(fontFamily: 'Consolas', fontSize: 12.5, fontWeight: FontWeight.w600, color: p.text),
                      ),
                    ),
                    InkWell(
                      onTap: () => _copyText(baseUrl, '已复制访问地址'),
                      child: Padding(
                        padding: const EdgeInsets.all(4),
                        child: Icon(Icons.content_copy_rounded, size: 14, color: p.text2),
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 4),
                Row(
                  children: [
                    Text('PIN', style: TextStyle(fontSize: 11.5, color: p.text3)),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        pin != null ? '$pin（已嵌入二维码）' : '未启用',
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(fontFamily: 'Consolas', fontSize: 12.5, fontWeight: FontWeight.w600, color: p.text),
                      ),
                    ),
                    InkWell(
                      onTap: _editPin,
                      child: Padding(
                        padding: const EdgeInsets.all(4),
                        child: Icon(Icons.edit_rounded, size: 14, color: p.text2),
                      ),
                    ),
                  ],
                ),
              ],
            ),
          ),
          const SizedBox(height: 8),
          Text(
            _sendMode ? '扫码自动携带 PIN 免手动输入；手输网址则需验证 PIN 后下载。' : '扫码直接打开网页上传界面，选择文件即可满速传回本机。',
            textAlign: TextAlign.center,
            style: TextStyle(fontSize: 11.5, color: p.text3),
          ),
        ],
      ),
    );

    return LayoutBuilder(
      builder: (context, constraints) {
        if (constraints.maxWidth >= 620) {
          return Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Expanded(child: leftCard),
              const SizedBox(width: 14),
              Expanded(child: rightCard),
            ],
          );
        }
        return Column(
          children: [
            leftCard,
            const SizedBox(height: 12),
            rightCard,
          ],
        );
      },
    );
  }

  Widget _stepBadge(FerryPalette p, String text) {
    return Container(
      width: 24,
      height: 24,
      decoration: BoxDecoration(color: p.accent, shape: BoxShape.circle),
      alignment: Alignment.center,
      child: Text(
        text,
        style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: Colors.white),
      ),
    );
  }

  Widget _buildOptionRow({
    required FerryPalette p,
    required String title,
    required String subtitle,
    required bool value,
    required ValueChanged<bool> onChanged,
  }) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
      decoration: BoxDecoration(
        color: p.fill,
        borderRadius: BorderRadius.circular(10),
      ),
      child: Row(
        children: [
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(title, style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: p.text)),
                const SizedBox(height: 2),
                Text(subtitle, style: TextStyle(fontSize: 11.5, color: p.text3)),
              ],
            ),
          ),
          FerrySwitch(value: value, onChanged: onChanged),
        ],
      ),
    );
  }
}
