import 'package:flutter/material.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/pages/receive_history_page.dart';
import 'package:localsend_app/provider/remote/remote_controller.dart';
import 'package:localsend_app/provider/remote/remote_runtime.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/util/native/pick_directory_path.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_app/widget/remote_ui.dart';

String transferStatus(RemoteTask task) => switch (task.phase) {
  'hashing' => '正在计算摘要',
  'waiting' => task.reason == 'peer' ? '等待对方上线' : '等待接收',
  'incoming' => '等待你接收',
  'verifying' => '校验已有内容',
  'connecting' => '正在连接',
  'transferring' => '传输中',
  'paused' => '已暂停',
  'blocked' => '等待处理',
  'received' => '等待转存',
  'done' =>
    task.duplicate
        ? '重复内容免传'
        : task.receiving
        ? '已接收'
        : '已送达',
  'rejected' => task.receiving ? '已拒绝' : '对方已拒绝',
  'cancelled' => '已取消',
  'failed' => '传输失败',
  _ => '准备中',
};

bool needsAttention(RemoteController controller, RemoteTask task) =>
    controller.errors.containsKey(task.id) ||
    task.needsRetry ||
    task.incoming && !controller.busy.contains(task.id) ||
    task.phase == 'blocked' && const {'mobile', 'relay', 'limit', 'disabled', 'directOnly'}.contains(task.reason);

Future<void> openRemoteTransfers(BuildContext context, {RemoteController? controller}) {
  final remote = controller ?? ferryRemote;
  return openRemoteView(
    context,
    ListenableBuilder(
      listenable: remote,
      builder: (ctx, _) {
        final tasks = remote.state.tasks.toList();
        int rank(RemoteTask task) => needsAttention(remote, task)
            ? 0
            : task.terminal
            ? 2
            : 1;
        tasks.sort((a, b) {
          final difference = rank(a).compareTo(rank(b));
          return difference != 0 ? difference : b.created.compareTo(a.created);
        });
        return RemoteFrame(
          title: '远程传输',
          children: [
            if (tasks.isEmpty) const RemoteNote('还没有远程传输任务。'),
            for (final task in tasks) RemoteTransferCard(remote, task, key: ValueKey(task.id)),
          ],
        );
      },
    ),
  );
}

class RemoteNotice extends StatefulWidget {
  const RemoteNotice({super.key});
  @override
  State<RemoteNotice> createState() => _RemoteNoticeState();
}

class _RemoteNoticeState extends State<RemoteNotice> {
  final _seen = <String>{};
  bool _open = false;

  @override
  void initState() {
    super.initState();
    ferryRemote.addListener(_check);
    _check();
  }

  @override
  void dispose() {
    ferryRemote.removeListener(_check);
    super.dispose();
  }

  void _check() {
    _seen.retainAll(ferryRemote.state.tasks.map((t) => t.id).toSet());
    if (_open || !ferryRemote.state.tasks.any((t) => !_seen.contains(t.id) && ferryRemote.needsManualReceive(t))) return;
    _open = true;
    WidgetsBinding.instance.addPostFrameCallback((_) async {
      if (!mounted) return;
      final task = ferryRemote.state.tasks.where((t) => !_seen.contains(t.id) && ferryRemote.needsManualReceive(t)).firstOrNull;
      if (task == null) {
        _open = false;
        return;
      }
      _seen.add(task.id);
      await showDialog<void>(
        context: context,
        builder: (ctx) => ListenableBuilder(
          listenable: ferryRemote,
          builder: (ctx, _) {
            final current = ferryRemote.state.task(task.id);
            final route = ModalRoute.of(ctx);
            if (current == null || !current.incoming || !ferryRemote.state.enabled || ferryRemote.state.byId(current.peer, current.line) == null) {
              WidgetsBinding.instance.addPostFrameCallback((_) {
                if (ctx.mounted && route != null && route.isActive) {
                  if (route.isCurrent) {
                    Navigator.of(ctx).pop();
                  } else {
                    Navigator.of(ctx).removeRoute(route);
                  }
                }
              });
              return const SizedBox.shrink();
            }
            return AlertDialog(
              title: const Text('确认接收'),
              content: SizedBox(
                width: 460,
                child: SingleChildScrollView(child: RemoteTransferCard(ferryRemote, current, key: ValueKey(current.id))),
              ),
              actions: [TextButton(onPressed: () => Navigator.of(ctx).pop(), child: const Text('稍后处理'))],
            );
          },
        ),
      );
      if (mounted) {
        _open = false;
        _check();
      }
    });
    WidgetsBinding.instance.ensureVisualUpdate();
  }

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return ListenableBuilder(
      listenable: ferryRemote,
      builder: (context, _) {
        final tasks = ferryRemote.state.tasks.where((task) => !task.receiving && needsAttention(ferryRemote, task)).toList();
        if (tasks.isEmpty) return const SizedBox.shrink();
        final first = tasks.first;
        return Material(
          color: p.accentSoft,
          child: InkWell(
            onTap: () => openRemoteTransfers(context),
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 9),
              child: Row(
                children: [
                  Icon(Icons.cloud_queue_rounded, color: p.onAccentSoft, size: 19),
                  const SizedBox(width: 9),
                  Expanded(
                    child: Text(
                      tasks.length > 1
                          ? '有 ${tasks.length} 个远程任务需要处理'
                          : first.incoming
                          ? '${first.name} 发来 ${first.contentLabel}'
                          : '${first.contentLabel} · ${transferStatus(first)}',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(color: p.onAccentSoft, fontWeight: FontWeight.w600),
                    ),
                  ),
                  const SizedBox(width: 8),
                  Text('查看', style: TextStyle(color: p.onAccentSoft, fontSize: 13)),
                  Icon(Icons.chevron_right_rounded, color: p.onAccentSoft, size: 17),
                ],
              ),
            ),
          ),
        );
      },
    );
  }
}

class RemoteTransferList extends StatelessWidget {
  final bool receiving;
  const RemoteTransferList({required this.receiving, super.key});

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: ferryRemote,
    builder: (ctx, _) {
      final tasks = ferryRemote.state.tasks
          .where((task) => task.receiving == receiving && (!receiving || task.phase != 'done' || ferryRemote.errors.containsKey(task.id)))
          .toList();
      if (tasks.isEmpty) return const SizedBox.shrink();
      tasks.sort(
        (a, b) => a.terminal == b.terminal
            ? b.created.compareTo(a.created)
            : a.terminal
            ? 1
            : -1,
      );
      return Padding(
        padding: const EdgeInsets.only(bottom: 10),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          spacing: 8,
          children: [
            for (final task in tasks.take(2)) RemoteTransferCard(ferryRemote, task, key: ValueKey(task.id)),
            if (tasks.length > 2)
              FerryButton(label: '查看全部远程传输', style: FerryButtonStyle.soft, compact: true, onTap: () => openRemoteTransfers(context)),
          ],
        ),
      );
    },
  );
}

class RemoteTransferCard extends StatelessWidget {
  final RemoteController controller;
  final RemoteTask task;
  const RemoteTransferCard(this.controller, this.task, {super.key});

  Future<void> _accept({required bool choose, bool retry = false}) async {
    final directory = choose ? await pickDirectoryPath() : null;
    if (choose && directory == null) return;
    if (controller.state.task(task.id)?.phase != task.phase) return;
    if (retry) {
      await controller.save(task, directory: directory);
    } else {
      await controller.accept(task, directory: directory);
    }
  }

  Future<void> _cancel(BuildContext context) async {
    if (!await confirmRemote(context, '取消这次传输？', '本次传输会停止，已完成的部分将无法继续。', '取消传输', danger: true)) return;
    final current = controller.state.task(task.id);
    if (current == null || current.terminal || current.phase == 'received') return;
    await controller.act(current, 'cancel');
  }

  Future<void> _details(BuildContext context) => showDialog<void>(
    context: context,
    builder: (ctx) => AlertDialog(
      title: Text('${task.files.length} 个文件'),
      content: SizedBox(
        width: 420,
        height: 320,
        child: ListView.builder(
          itemCount: task.files.length,
          itemBuilder: (ctx, index) {
            final file = task.files[index];
            return ListTile(
              title: Text(file.name),
              subtitle: Text('${remoteSize(file.size)}${file.duplicate ? ' · 已复用' : ''}'),
            );
          },
        ),
      ),
      actions: [TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('关闭'))],
    ),
  );

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final error = controller.errors[task.id] ?? task.error;
    final busy = controller.busy.contains(task.id);
    final files = !task.live && task.files.isNotEmpty;
    final ask = files && controller.store.askDirectory;
    final action = <Widget>[];
    void button(String title, Future<void> Function() onTap, [FerryButtonStyle style = FerryButtonStyle.soft]) {
      action.add(FerryButton(label: title, compact: true, style: style, onTap: busy ? null : () => remoteAction(context, onTap)));
    }

    if (task.incoming) {
      button(ask ? '选择目录并接收' : '接收', () => _accept(choose: ask), FerryButtonStyle.primary);
      if (files && !ask) button('另存到…', () => _accept(choose: true));
      button('拒绝', () => controller.act(task, 'reject'), FerryButtonStyle.danger);
    } else if (task.phase == 'received') {
      if (!busy) {
        button('重试保存', () => _accept(choose: false, retry: true), FerryButtonStyle.primary);
        if (files && !controller.store.published(task.id)) button('更换目录', () => _accept(choose: true, retry: true));
      }
    } else if (task.terminal && !busy) {
      if (controller.errors.containsKey(task.id)) {
        button('重试记录', () => controller.retryPublish(task), FerryButtonStyle.primary);
      } else {
        if (task.receiving && files && task.phase == 'done') button('接收历史', () => openReceiveHistory(context));
        button('关闭', () => controller.act(task, 'dismiss'), FerryButtonStyle.secondary);
      }
    } else if (!task.terminal) {
      if (task.phase == 'blocked' && task.reason == 'directOnly') {
        button('重试直连', () => controller.act(task, 'resume'), FerryButtonStyle.primary);
      } else if (task.phase == 'paused' || task.needsRetry) {
        button(task.needsRetry ? '重试' : '继续', () => controller.act(task, 'resume'), FerryButtonStyle.primary);
      } else {
        if (task.reason == 'mobile' || task.reason == 'relay') {
          button(
            task.reason == 'mobile' ? '本次允许计费网络' : '本次允许中转',
            () async {
              final domestic = task.reason == 'relay' && task.line == 'emqx';
              if (domestic && !await confirmRemote(context, '本次允许 EMQX 加密中转？', '仅限本次发送。EMQX 上下行都会计量，预计约为剩余文件大小的两倍，另有加密和重传开销，可能产生费用。', '仅本次允许')) {
                return;
              }
              await controller.act(task, domestic ? 'permitEmqx' : 'permit', {task.reason: true});
            },
            FerryButtonStyle.primary,
          );
        }
        button('暂停', () => controller.act(task, 'pause'));
      }
      button('取消', () => _cancel(context), FerryButtonStyle.danger);
    }
    final progress = task.phase == 'transferring' || task.done > 0 || task.phase == 'done' || task.phase == 'paused';
    return FerryCard(
      padding: const EdgeInsets.all(13),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: 8,
        children: [
          RemoteHeading('${task.receiving ? '来自' : '发往'} ${task.name}', badge: busy ? '处理中' : transferStatus(task)),
          Text(
            task.contentLabel,
            maxLines: 3,
            overflow: TextOverflow.ellipsis,
            style: TextStyle(color: p.text, fontSize: 13.5),
          ),
          if (progress || busy)
            LinearProgressIndicator(
              value: busy && !progress ? null : task.fraction,
              borderRadius: BorderRadius.circular(5),
              minHeight: 6,
              backgroundColor: p.fill,
              color: p.accent,
            ),
          Text(
            [
              task.channel,
              if (progress) '${remoteSize(task.done)} / ${remoteSize(task.total)}' else remoteSize(task.total),
              if (task.speed > 0 && task.phase == 'transferring') '${remoteSize(task.speed)}/s',
              if (task.skipped > 0) '已免传 ${remoteSize(task.skipped)}',
              if (task.textSize > 0 && task.files.isNotEmpty) '附文 ${remoteSize(task.textSize)}',
            ].join(' · '),
            style: TextStyle(fontSize: 12.5, color: p.text2),
          ),
          if (task.files.length > 1)
            Align(
              alignment: Alignment.centerLeft,
              child: TextButton(onPressed: () => _details(context), child: const Text('查看文件清单')),
            ),
          if (error.isNotEmpty)
            RemoteNote(error, error: true)
          else if (task.phase == 'blocked' || task.reason.isNotEmpty && !task.terminal && task.phase != 'paused')
            RemoteNote(task.blockedHint, warning: task.phase == 'blocked'),
          if (action.isNotEmpty) Wrap(spacing: 8, runSpacing: 8, children: action),
        ],
      ),
    );
  }
}
