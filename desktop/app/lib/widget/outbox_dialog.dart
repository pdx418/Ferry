import 'package:flutter/material.dart';
import 'package:localsend_app/model/cross_file.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/util/ui/snackbar.dart';

class OutboxButton extends StatelessWidget {
  final List<CrossFile> files;
  final VoidCallback? onSaved;
  const OutboxButton({super.key, this.files = const [], this.onSaved});

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: ferryBox,
    builder: (context, _) {
      final count = ferryBox.loaded ? ferryBox.store.jobs.length : 0;
      return TextButton.icon(
        icon: const Icon(Icons.schedule, size: 17),
        label: Text(count == 0 ? '待发送' : '待发送 · $count'),
        onPressed: () async {
          if (await openOutbox(context, files: files)) onSaved?.call();
        },
      );
    },
  );
}

Future<bool> openOutbox(BuildContext context, {List<CrossFile> files = const [], String text = '', String ext = ''}) async {
  final box = ferryBox;
  if (!box.loaded) {
    context.showSnackBar('待发送记录尚未加载');
    return false;
  }
  final draft = files.isNotEmpty || text.trim().isNotEmpty;
  var choosing = draft && box.store.jobs.isEmpty;
  var saving = false;
  String? error;
  final saved = await showDialog<bool>(
    context: context,
    barrierDismissible: false,
    builder: (ctx) => StatefulBuilder(
      builder: (ctx, set) => ListenableBuilder(
        listenable: box,
        builder: (ctx, _) {
          final store = box.store;
          final peers = box.peers;
          void run(void Function() action) {
            try {
              action();
            } catch (e) {
              set(() => error = '保存失败：$e');
            }
          }

          return PopScope(
            canPop: !saving,
            child: AlertDialog(
              title: Text(choosing ? '选择待发送设备' : '待发送 · ${store.jobs.length}'),
              content: SizedBox(
                width: 480,
                child: ListView(
                  shrinkWrap: true,
                  children: [
                    Text(choosing ? '保留本机副本，发送成功或撤销后清理。' : '原设备上线后提醒你确认。失败的任务只手动重试。'),
                    if (draft)
                      Align(
                        alignment: Alignment.centerLeft,
                        child: TextButton.icon(
                          onPressed: saving ? null : () => set(() => choosing = !choosing),
                          icon: Icon(choosing ? Icons.schedule : Icons.add),
                          label: Text(choosing ? '查看待发送' : '加入当前内容'),
                        ),
                      ),
                    if (!choosing) ...[
                      if (store.jobs.isEmpty) const Padding(padding: EdgeInsets.symmetric(vertical: 18), child: Text('暂无任务。选好文件或输入消息后，可在这里暂存。')),
                      for (final job in store.jobs)
                        Card(
                          child: Padding(
                            padding: const EdgeInsets.all(14),
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Text(job.title, maxLines: 3, overflow: TextOverflow.ellipsis, style: Theme.of(ctx).textTheme.titleMedium),
                                Text(
                                  '${job.to.name} · ${job.to.channel} · ${box.sending == job.id
                                      ? '正在发送'
                                      : box.ready.contains(job.to.key)
                                      ? '已上线'
                                      : '等待上线'}',
                                ),
                                if (job.error.isNotEmpty && box.sending != job.id)
                                  Text(
                                    job.error,
                                    maxLines: 3,
                                    overflow: TextOverflow.ellipsis,
                                    style: TextStyle(color: Theme.of(ctx).colorScheme.error),
                                  ),
                                const SizedBox(height: 8),
                                Wrap(
                                  spacing: 8,
                                  children: [
                                    FilledButton.tonal(
                                      onPressed: box.busy || !box.ready.contains(job.to.key) ? null : () => box.send(job),
                                      child: Text(job.error.isEmpty ? '确认发送' : '重试全部失败项'),
                                    ),
                                    TextButton(onPressed: box.sending == job.id ? null : () => run(() => box.revoke(job)), child: const Text('撤销')),
                                  ],
                                ),
                              ],
                            ),
                          ),
                        ),
                      const Divider(),
                      const Text('按设备开启上线自动发送'),
                    ],
                    if (peers.isEmpty) const Padding(padding: EdgeInsets.symmetric(vertical: 14), child: Text('请先在局域网发现手机，或通过蓝牙连接一次。')),
                    for (final peer in peers)
                      ListTile(
                        contentPadding: EdgeInsets.zero,
                        title: Text(peer.name, maxLines: 1, overflow: TextOverflow.ellipsis),
                        subtitle: Text(peer.subtitle),
                        trailing: choosing
                            ? FilledButton.tonal(
                                onPressed: saving
                                    ? null
                                    : () async {
                                        set(() {
                                          saving = true;
                                          error = null;
                                        });
                                        try {
                                          await box.enqueue(peer, List.of(files), text: text, ext: ext);
                                          if (ctx.mounted) Navigator.pop(ctx, true);
                                        } catch (e) {
                                          if (ctx.mounted) {
                                            set(() {
                                              saving = false;
                                              error = '暂存失败：$e';
                                            });
                                          }
                                        }
                                      },
                                child: Text(store.auto(peer) ? '加入后自动发送' : '加入待发送'),
                              )
                            : Switch(value: store.auto(peer), onChanged: peer.supportsAuto ? (v) => run(() => box.setAuto(peer, v)) : null),
                      ),
                    if (error != null) Text(error!, style: TextStyle(color: Theme.of(ctx).colorScheme.error)),
                    if (saving) const LinearProgressIndicator(),
                  ],
                ),
              ),
              actions: [TextButton(onPressed: saving ? null : () => Navigator.pop(ctx, false), child: const Text('关闭'))],
            ),
          );
        },
      ),
    ),
  );
  if (saved == true && context.mounted) context.showSnackBar('已加入待发送');
  return saved == true;
}

class OutboxNotice extends StatelessWidget {
  const OutboxNotice({super.key});

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: ferryBox,
    builder: (context, _) {
      final job = ferryBox.notice;
      if (job == null) return const SizedBox.shrink();
      final colors = Theme.of(context).colorScheme;
      return Material(
        color: colors.secondaryContainer,
        child: Padding(
          padding: const EdgeInsets.fromLTRB(16, 6, 6, 6),
          child: Row(
            children: [
              Expanded(
                child: Text(
                  '${job.to.name} 已上线 · ${job.title}',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(color: colors.onSecondaryContainer),
                ),
              ),
              TextButton(onPressed: () => openOutbox(context), child: const Text('查看')),
              FilledButton(onPressed: ferryBox.busy ? null : () => ferryBox.send(job), child: Text(job.error.isEmpty ? '确认发送' : '重试')),
              IconButton(tooltip: '稍后提醒', onPressed: () => ferryBox.dismissNotice(job), icon: const Icon(Icons.close, size: 18)),
            ],
          ),
        ),
      );
    },
  );
}
