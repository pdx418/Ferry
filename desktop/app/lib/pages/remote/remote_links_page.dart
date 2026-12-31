import 'dart:async';
import 'dart:io';

import 'package:file_selector/file_selector.dart';
import 'package:flutter/material.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/model/cross_file.dart';
import 'package:localsend_app/pages/remote/remote_routes.dart';
import 'package:localsend_app/pages/web_share_page.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_controller.dart';
import 'package:localsend_app/provider/remote/remote_runtime.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/util/native/cross_file_converters.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/remote_ui.dart';
import 'package:routerino/routerino.dart';

/// 用户先选通道。只有选择局域网时才启动原有网页服务器。
Future<void> openShareChoice(BuildContext context, List<CrossFile> files, {Future<List<CrossFile>> Function()? pickLocal}) async {
  Future<void> localShare() async {
    final selected = files.isEmpty && pickLocal != null ? await pickLocal() : files;
    if (!context.mounted || selected.isEmpty) return;
    await context.push(() => WebSharePage(files: selected));
  }

  if (!Platform.isWindows) return localShare();
  final remote = await showDialog<bool>(
    context: context,
    builder: (ctx) => AlertDialog(
      title: const Text('网页链接分享'),
      scrollable: true,
      content: SizedBox(
        width: 410,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          spacing: 10,
          children: [
            RemoteRow(
              title: '局域网网页分享',
              subtitle: files.isEmpty ? '选择文件后，在同一网络下用浏览器接收。' : '同一网络下，用浏览器接收已选内容。',
              icon: Icons.wifi_rounded,
              onTap: () => Navigator.pop(ctx, false),
            ),
            if (!ferryRemote.state.emqxOnly)
              RemoteRow(
                title: '远程临时链接',
                subtitle: '通过 Cloudflare 分享一个文件，查看或撤销已有链接。',
                icon: Icons.add_link_rounded,
                onTap: () => Navigator.pop(ctx, true),
              )
            else
              const RemoteNote('EMQX 支持已绑定设备互传。远程临时链接需要 Cloudflare。'),
          ],
        ),
      ),
      actions: [TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('取消'))],
    ),
  );
  if (!context.mounted || remote == null) return;
  if (remote) {
    await enterRemote(context, RemoteLinksPage(ferryRemote, selection: List.unmodifiable(files)));
  } else {
    await localShare();
  }
}

class RemoteLinksPage extends StatefulWidget {
  final RemoteController controller;
  final List<CrossFile> selection;
  const RemoteLinksPage(this.controller, {this.selection = const [], super.key});

  @override
  State<RemoteLinksPage> createState() => _RemoteLinksPageState();
}

class _RemoteLinksPageState extends State<RemoteLinksPage> {
  RemoteController get _controller => widget.controller;
  late CrossFile? _file = widget.selection.length == 1 ? widget.selection.single : null;
  late bool _creating = widget.selection.isNotEmpty || _controller.state.links.isEmpty;
  Timer? _timer;
  int _ttl = 900;
  int _times = 1;
  bool _pin = true;
  bool _busy = false;
  String? _expanded;
  String _problem = '';

  @override
  void initState() {
    super.initState();
    _timer = Timer.periodic(const Duration(seconds: 1), (_) {
      if (mounted && _controller.state.links.any((link) => link.active)) setState(() {});
    });
  }

  @override
  void dispose() {
    _timer?.cancel();
    super.dispose();
  }

  Future<void> _pickFile() async {
    if (widget.selection.length > 1) {
      final index = await showDialog<int>(
        context: context,
        builder: (ctx) => AlertDialog(
          title: const Text('选择一个分享文件'),
          content: SizedBox(
            width: 410,
            height: 320,
            child: ListView.builder(
              itemCount: widget.selection.length,
              itemBuilder: (ctx, i) => ListTile(
                title: Text(widget.selection[i].name),
                subtitle: Text(remoteSize(widget.selection[i].size)),
                onTap: () => Navigator.pop(ctx, i),
              ),
            ),
          ),
          actions: [
            TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('取消')),
            TextButton(onPressed: () => Navigator.pop(ctx, -1), child: const Text('选择其他文件')),
          ],
        ),
      );
      if (index == null || !mounted) return;
      if (index >= 0) {
        setState(() => _file = widget.selection[index]);
        return;
      }
    }
    final picked = await openFile();
    if (picked == null) return;
    final file = await CrossFileConverters.convertXFile(picked);
    if (mounted) setState(() => _file = file);
  }

  Future<void> _create() async {
    final file = _file;
    if (file == null || _busy) return;
    setState(() {
      _busy = true;
      _problem = '';
    });
    try {
      final id = await _controller.share(file, ttl: _ttl, times: _times, pin: _pin);
      if (!mounted) return;
      setState(() {
        _expanded = id;
        _creating = false;
      });
    } catch (e) {
      if (mounted) setState(() => _problem = remoteError(e));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _revoke(RemoteLink link) async {
    if (await confirmRemote(context, '撤销临时链接？', '链接将失效，正在进行的下载也会停止。', '撤销链接', danger: true)) {
      await _controller.command('revoke', {'id': link.id});
    }
  }

  String _status(RemoteLink link, int now) {
    if (link.active && link.expires > 0 && link.expires <= now) return '已过期';
    return switch (link.state) {
      'ready' => '可取件',
      'preparing' => '正在生成',
      'downloading' => '下载中',
      'expired' => '已过期',
      'empty' => '次数用尽',
      'revoked' => '已撤销',
      'failed' => '生成失败',
      _ => '准备中',
    };
  }

  Widget _link(RemoteLink link, RemoteState state, int now) {
    final selectable = link.publicUri(state.domain, now);
    final open = _expanded == link.id;
    final expiresIn = link.expires - now;
    final active = link.active && (link.expires == 0 || expiresIn > 0);
    final blocked = link.reason.isNotEmpty && active;
    final p = FerryPalette.ofContext(context);
    return RemotePanel(
      key: ValueKey(link.id),
      children: [
        RemoteHeading(link.name, badge: _status(link, now)),
        Text(
          [
            remoteSize(link.size),
            if (link.times > 0) '剩余 ${link.left} / ${link.times} 次',
            if (active && link.expires > 0) '${remoteDuration(expiresIn)} 后失效',
          ].join(' · '),
          style: TextStyle(color: p.text2, fontSize: 13),
        ),
        if (link.state == 'preparing' && active) const LinearProgressIndicator(),
        if (link.state == 'downloading' && active) ...[
          LinearProgressIndicator(
            value: link.size > 0 ? (link.done / link.size).clamp(0, 1) : null,
            minHeight: 6,
            borderRadius: BorderRadius.circular(8),
          ),
          Text('${routeLabel(link.route)} · ${remoteSize(link.done)} / ${remoteSize(link.size)}'),
        ],
        if (link.error.isNotEmpty) RemoteNote(link.error, error: true),
        if (blocked) ...[
          RemoteNote(blockedReason(link.reason), warning: true),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              if (link.reason == 'relay' || link.reason == 'mobile')
                FerryButton(
                  label: link.reason == 'relay' ? '本次允许中转' : '本次允许计费网络',
                  compact: true,
                  onTap: () => remoteAction(context, () async => _controller.command('permit', {'id': link.id, link.reason: true})),
                ),
              const RemoteNote('用量和授权请在「设置 → 线路用量与限制」查看。'),
            ],
          ),
        ],
        if (selectable != null && open) ...[
          SelectableText(selectable.toString()),
          if (link.pin.isNotEmpty)
            RemoteRow(
              title: '取件码  ${link.pin}',
              icon: Icons.pin_outlined,
              trailing: FerryButton(label: '复制取件码', compact: true, style: FerryButtonStyle.soft, onTap: () => copyRemote(context, link.pin, '取件码')),
            ),
          const RemoteNote('请保持本机在线。对方只能下载本次分享的文件，建议将取件码与链接分开发送。', icon: Icons.lock_outline_rounded),
        ],
        if (active)
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              if (selectable != null) ...[
                FerryButton(label: '复制链接', icon: Icons.copy_rounded, compact: true, onTap: () => copyRemote(context, selectable.toString(), '临时链接')),
                FerryButton(
                  label: open ? '收起' : '查看链接',
                  compact: true,
                  style: FerryButtonStyle.secondary,
                  onTap: () => setState(() => _expanded = open ? null : link.id),
                ),
                if (open)
                  FerryButton(
                    label: '浏览器查看',
                    compact: true,
                    style: FerryButtonStyle.soft,
                    onTap: () => remoteAction(context, () => openExternalRemote(selectable)),
                  ),
              ],
              FerryButton(label: '撤销链接', compact: true, style: FerryButtonStyle.danger, onTap: () => remoteAction(context, () => _revoke(link))),
            ],
          ),
      ],
    );
  }

  Widget _form() => RemotePanel(
    children: [
      const RemoteHeading('远程临时链接', badge: '无需安装'),
      RemoteRow(
        title: _file?.name ?? (widget.selection.length > 1 ? '从 ${widget.selection.length} 项中选择一个文件' : '选择分享文件'),
        subtitle: _file == null ? '每条链接只分享一个文件。' : '${remoteSize(_file!.size)} · 更换分享文件',
        icon: Icons.insert_drive_file_outlined,
        onTap: _busy ? null : () => remoteAction(context, _pickFile),
      ),
      const Text('链接有效期'),
      SingleChildScrollView(
        scrollDirection: Axis.horizontal,
        primary: false,
        child: FerrySegmented<int>(
          segments: const [(900, '15 分钟'), (3600, '1 小时'), (86400, '24 小时')],
          value: _ttl,
          onChanged: (v) {
            if (!_busy) setState(() => _ttl = v);
          },
        ),
      ),
      const Text('允许下载'),
      SingleChildScrollView(
        scrollDirection: Axis.horizontal,
        primary: false,
        child: FerrySegmented<int>(
          segments: const [(1, '1 次'), (3, '3 次'), (10, '10 次')],
          value: _times,
          onChanged: (v) {
            if (!_busy) setState(() => _times = v);
          },
        ),
      ),
      FerrySwitchRow(
        label: '生成取件码',
        description: '建议将取件码与链接分开发送。',
        descriptionColor: FerryPalette.ofContext(context).text2,
        value: _pin,
        divider: false,
        onChanged: _busy ? null : (v) => setState(() => _pin = v),
      ),
      if (!_pin) const RemoteNote('获得链接的人都可以下载该文件。', warning: true),
      if (_problem.isNotEmpty) RemoteNote(_problem, error: true),
      FerryButton(
        label: _busy ? '正在提交…' : '生成临时链接',
        icon: Icons.add_link_rounded,
        onTap: _file == null || _busy || !_controller.state.cloudAvailable ? null : _create,
      ),
      const RemoteNote('文件留在发送设备上，取件期间请保持在线。未开启中转时，无法直连的网络可能无法下载。', icon: Icons.shield_outlined),
    ],
  );

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: _controller,
    builder: (ctx, _) {
      final state = _controller.state;
      final now = DateTime.now().millisecondsSinceEpoch;
      final links = state.links.toList();
      links.sort((a, b) {
        if (a.id == b.id) return 0;
        if (a.id == _expanded) return -1;
        if (b.id == _expanded) return 1;
        if (a.active != b.active) return a.active ? -1 : 1;
        return b.expires.compareTo(a.expires);
      });
      return RemoteFrame(
        title: '网页链接分享',
        children: [
          if (!state.cloudAvailable) ...[
            const RemoteNote('远程链接需要连接 Cloudflare。请在「设置 → 远程互传」查看连接状态，或使用局域网网页分享。', warning: true),
          ],
          if (state.deployed && !state.emqxOnly && (_creating || state.links.isEmpty))
            _form()
          else if (state.cloudAvailable)
            FerryButton(
              label: '新建临时链接',
              icon: Icons.add_rounded,
              style: FerryButtonStyle.soft,
              onTap: () => setState(() {
                _file = null;
                _expanded = null;
                _creating = true;
                _pin = true;
                _problem = '';
              }),
            ),
          for (final link in links) _link(link, state, now),
        ],
      );
    },
  );
}
