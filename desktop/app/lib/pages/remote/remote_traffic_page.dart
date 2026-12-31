import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/provider/remote/remote_controller.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/remote_ui.dart';

class RemoteTrafficPage extends StatelessWidget {
  final RemoteController controller;
  const RemoteTrafficPage(this.controller, {super.key});

  Future<void> _setLimit(BuildContext context, RemoteState before, bool mqtt) async {
    final unit = mqtt ? 1000000 : remoteGigabyte;
    final amount = await showDialog<int>(
      context: context,
      builder: (_) => _LimitDialog((mqtt ? before.emqxLimit : before.limit) ~/ unit, mqtt ? before.emqxUsage : before.usage, mqtt),
    );
    final current = controller.state;
    if (amount == null || before.id != current.id) return;
    if (mqtt ? current.emqxHost != before.emqxHost : !current.owner || current.domain != before.domain) return;
    await controller.command('settings', {(mqtt ? 'emqxLimit' : 'limit'): amount * unit});
  }

  Future<void> _relay(BuildContext context, RemoteState before, bool mqtt, bool enabled) async {
    if (enabled) {
      if (!context.mounted) return;
      final ok = await (mqtt
          ? confirmRemote(context, '启用 EMQX 加密中转？', '接收和发送都消耗 EMQX 配额，可能产生费用。只在直连失败且发送方本次同意后传输。', '启用')
          : allowRelayDialog(context));
      if (!ok) return;
    }
    final current = controller.state;
    if (before.id != current.id || (mqtt ? current.emqxHost != before.emqxHost : current.domain != before.domain)) return;
    await controller.command('settings', {(mqtt ? 'emqxRelay' : 'allowRelay'): enabled});
  }

  Widget _line(BuildContext context, RemoteState state, bool mqtt) {
    final p = FerryPalette.ofContext(context);
    final usage = mqtt ? state.emqxUsage : state.usage;
    final budget = mqtt ? state.emqxLimit : state.limit;
    final ratio = budget > 0 ? (usage / budget).clamp(0.0, 1.0) : 0.0;
    final configured = mqtt ? state.emqxHost.isNotEmpty : state.deployed && !state.emqxOnly;
    final adjustable = mqtt || configured && state.owner;
    return RemotePanel(
      children: [
        RemoteHeading(
          mqtt
              ? '国内线路 · EMQX'
              : state.personal
              ? '个人自建'
              : '国外线路 · Cloudflare',
          badge: configured ? '${(ratio * 100).floor()}%' : '未配置',
        ),
        Text(
          '${remoteBudget(usage)} / ${remoteBudget(budget)} 每月',
          style: TextStyle(color: p.text, fontSize: 20, fontWeight: FontWeight.w700),
        ),
        LinearProgressIndicator(
          value: ratio,
          backgroundColor: p.fill,
          color: ratio >= .8 ? p.red : p.accent,
          borderRadius: BorderRadius.circular(5),
          minHeight: 7,
        ),
        Text(mqtt ? '本机估算消息上下行。中转文件通常占两倍左右，另有加密、重传和配对等开销。' : '本服务统计的中转密文，包含重传。直连文件不计入中转额度。', style: TextStyle(color: p.text2, height: 1.5)),
        if (ratio >= .8) RemoteNote(ratio == 1 ? '本月中转已暂停，仍可配对和尝试直连。' : '已达到 80% 提醒线，还剩 ${remoteSize(budget - usage)}。', warning: true),
        RemoteRow(
          title: '月中转上限',
          subtitle: mqtt
              ? '本机生效 · MB'
              : !configured
              ? '新服务默认每月 5 GB，部署后可调整。'
              : state.owner
              ? '整个服务共用 · GB'
              : '由部署设备调整，整个服务共用。',
          icon: Icons.pie_chart_outline_rounded,
          onTap: adjustable ? () => remoteAction(context, () => _setLimit(context, state, mqtt)) : null,
        ),
        FerrySwitchRow(
          label: '允许加密中转',
          description: !configured
              ? '配置此线路后可开启。'
              : mqtt
              ? '双方均需开启，直连失败后仍需发送方按次授权。'
              : '开启后允许直连失败时中转，关闭后仅可按次授权。',
          descriptionColor: p.text2,
          value: mqtt ? state.emqxRelay : state.allowRelay,
          onChanged: !configured ? null : (v) => remoteAction(context, () => _relay(context, state, mqtt, v)),
        ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: controller,
    builder: (context, _) {
      final state = controller.state;
      final p = FerryPalette.ofContext(context);
      return RemoteFrame(
        title: '线路用量与限制',
        children: [
          Text('每月 1 日按 UTC 重置 · ${state.month.isEmpty ? '本月' : state.month}', style: TextStyle(color: p.text2)),
          _line(context, state, true),
          _line(context, state, false),
          RemotePanel(
            children: [
              const RemoteHeading('其他用量'),
              RemoteRow(title: '远程直连', icon: Icons.swap_horiz_rounded, trailing: Text(remoteSize(state.directBytes))),
              RemoteRow(title: '本机计费网络', icon: Icons.signal_cellular_alt_rounded, trailing: Text(remoteSize(state.mobileBytes))),
              FerrySwitchRow(
                label: '允许按流量计费的网络',
                description: '${state.mobile ? '当前网络按流量计费。' : ''}关闭时先暂停，可对单次任务放行。手机移动数据请在手机上设置。',
                descriptionColor: p.text2,
                value: state.allowMobile,
                onChanged: (v) => remoteAction(context, () async => controller.command('settings', {'allowMobile': v})),
              ),
            ],
          ),
          const RemoteNote('这些限制只控制 Ferry 文件中转。其他设备、同账号服务及协议开销可能另外计费，请以服务商控制台为准。'),
        ],
      );
    },
  );
}

class _LimitDialog extends StatefulWidget {
  final int limit;
  final int usage;
  final bool mqtt;
  const _LimitDialog(this.limit, this.usage, this.mqtt);

  @override
  State<_LimitDialog> createState() => _LimitDialogState();
}

class _LimitDialogState extends State<_LimitDialog> {
  late final _value = TextEditingController(text: widget.limit.toString());

  @override
  void dispose() {
    _value.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final number = int.tryParse(_value.text) ?? 0;
    final maximum = widget.mqtt ? 10000000 : 10000;
    final unit = widget.mqtt ? 'MB' : 'GB';
    final valid = number >= 1 && number <= maximum;
    return AlertDialog(
      title: Text(widget.mqtt ? 'EMQX 月中转上限' : '私人服务月中转上限'),
      scrollable: true,
      content: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        spacing: 12,
        children: [
          TextField(
            controller: _value,
            autofocus: true,
            keyboardType: TextInputType.number,
            inputFormatters: [FilteringTextInputFormatter.digitsOnly, LengthLimitingTextInputFormatter(widget.mqtt ? 8 : 5)],
            decoration: InputDecoration(
              border: const OutlineInputBorder(),
              suffixText: unit,
              helperText: '1 至 $maximum $unit',
              errorText: valid ? null : '请输入范围内的整数',
            ),
            onChanged: (_) => setState(() {}),
          ),
          if (valid && number * (widget.mqtt ? 1000000 : remoteGigabyte) <= widget.usage) const RemoteNote('用量已达到新上限，将暂停中转。', warning: true),
        ],
      ),
      actions: [
        TextButton(onPressed: () => Navigator.pop(context), child: const Text('取消')),
        FilledButton(onPressed: valid ? () => Navigator.pop(context, number) : null, child: const Text('保存')),
      ],
    );
  }
}
