import 'package:flutter/material.dart';
import 'package:localsend_app/model/cross_file.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/util/ui/snackbar.dart';
import 'package:localsend_app/widget/remote_transfers.dart';
import 'package:localsend_app/widget/remote_ui.dart';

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

Future<bool> openOutbox(BuildContext context, {List<CrossFile> files = const [], String text = '', String ext = '', FerryOutbox? controller}) async {
  final box = controller ?? ferryBox;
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
          final failures = box.retryable;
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
              constraints: BoxConstraints(maxHeight: MediaQuery.sizeOf(ctx).height * .5, maxWidth: 560),
              title: Text(choosing ? '选择待发送设备' : '待发送 · ${store.jobs.length}'),
              content: SizedBox(
                width: 480,
                child: ListView(
                  shrinkWrap: true,
                  children: [
                    Text(choosing ? '保留本机副本，发送成功或撤销后清理。' : '原设备上线后提醒你确认。失败的任务需要手动确认重试。'),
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
                      if (failures.isNotEmpty)
                        Align(
                          alignment: Alignment.centerLeft,
                          child: TextButton.icon(
                            icon: const Icon(Icons.restart_alt_rounded),
                            label: const Text('批量重试失败项'),
                            onPressed: () => remoteAction(ctx, () async {
                              final counts = <String, int>{};
                              final recipients = <String, Receiver>{};
                              for (final job in failures) {
                                counts[job.to.key] = (counts[job.to.key] ?? 0) + 1;
                                recipients[job.to.key] = job.to;
                              }
                              final summary = recipients.values
                                  .map((peer) => '${box.displayName(peer.key, peer.name)} · ${peer.channel} · ${counts[peer.key]} 项')
                                  .join('\n');
                              final ok = await confirmRemote(
                                ctx,
                                '批量重试 ${failures.length} 项？',
                                '仅向下列原设备依次重试一次。当前传输完成、原设备上线后继续，重启后仍有效。可随时取消排队。\n\n$summary',
                                '确认重试',
                              );
                              if (!ctx.mounted || !ok) return;
                              final accepted = box.queueRetries(failures);
                              ctx.showSnackBar(accepted == 0 ? '任务状态已变化，没有可重试的内容' : '已将 $accepted 项加入重试队列');
                            }),
                          ),
                        ),
                      for (final job in store.jobs)
                        Card(
                          child: Padding(
                            padding: const EdgeInsets.all(14),
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Text(job.title, maxLines: 3, overflow: TextOverflow.ellipsis, style: Theme.of(ctx).textTheme.titleMedium),
                                Text(
                                  '${box.displayName(job.to.key, job.to.name)} · ${job.to.channel} · ${box.sending == job.id
                                      ? '正在发送'
                                      : job.locked
                                      ? '原设备已解绑，不会自动发送'
                                      : job.retryQueued
                                      ? '已排队重试，等待原设备和传输通道可用'
                                      : box.inRemoteTransfer(job)
                                      ? '已交给远程传输'
                                      : box.ready.contains(job.to.key)
                                      ? '已上线'
                                      : '等待上线'}',
                                ),
                                if (job.error.isNotEmpty && !job.retryQueued && box.sending != job.id && !box.inRemoteTransfer(job))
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
                                    if (box.inRemoteTransfer(job))
                                      FilledButton.tonal(onPressed: () => openRemoteTransfers(ctx), child: const Text('查看远程传输'))
                                    else if (job.retryQueued)
                                      FilledButton.tonal(
                                        onPressed: box.sending == job.id ? null : () => run(() => box.cancelRetry(job)),
                                        child: const Text('取消排队'),
                                      )
                                    else
                                      FilledButton.tonal(
                                        onPressed: box.busy || job.locked || !box.ready.contains(job.to.key) ? null : () => box.send(job),
                                        child: Text(job.error.isEmpty ? '确认发送' : '重试'),
                                      ),
                                    TextButton(
                                      onPressed: box.sending == job.id
                                          ? null
                                          : () => remoteAction(ctx, () async {
                                              if (await confirmRemote(ctx, '撤销待发送内容？', '将停止这次发送并清理待发副本，原文件不受影响。', '撤销', danger: true)) {
                                                await box.withdraw(job);
                                              }
                                            }),
                                      child: const Text('撤销'),
                                    ),
                                  ],
                                ),
                              ],
                            ),
                          ),
                        ),
                      const Divider(),
                      const Text('按设备开启上线自动发送'),
                    ],
                    if (peers.isEmpty) const Padding(padding: EdgeInsets.symmetric(vertical: 14), child: Text('请先绑定远程设备，或在局域网、蓝牙中连接一次。')),
                    for (final peer in peers)
                      ListTile(
                        contentPadding: EdgeInsets.zero,
                        title: Text(box.displayName(peer.key, peer.name), maxLines: 1, overflow: TextOverflow.ellipsis),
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
                            : Switch(
                                value: store.auto(peer),
                                onChanged: peer.supportsAuto
                                    ? (v) async {
                                        if (v &&
                                            !await confirmRemote(
                                              ctx,
                                              '向「${box.displayName(peer.key, peer.name)}」自动发送？',
                                              '仅向该设备发送待发副本。上线后将无需再次确认，远程传输仍受流量设置限制。',
                                              '开启',
                                            )) {
                                          return;
                                        }
                                        if (ctx.mounted) run(() => box.setAuto(peer, v));
                                      }
                                    : null,
                              ),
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
                  '${ferryBox.displayName(job.to.key, job.to.name)} 已上线 · ${job.title}',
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
