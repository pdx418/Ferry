import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/provider/clipboard_popup_provider.dart';
import 'package:localsend_app/provider/receive_history_provider.dart';
import 'package:localsend_app/provider/settings_provider.dart';
import 'package:localsend_app/util/markdown_helper.dart';
import 'package:localsend_app/util/native/directories.dart';
import 'package:localsend_app/util/ui/snackbar.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:localsend_isolates/model/file_type.dart';
import 'package:path/path.dart' as p_path;
import 'package:refena_flutter/refena_flutter.dart';
import 'package:url_launcher/url_launcher.dart';
import 'package:uuid/uuid.dart';

/// 收到手机端发来的纯文字剪贴板时，直接在桌面窗口中央浮出的轻量弹窗。
class ClipboardReceiveOverlay extends StatelessWidget {
  final ClipboardPopupPayload payload;

  const ClipboardReceiveOverlay({required this.payload, super.key});

  Future<void> _saveAsMarkdown(BuildContext context, Ref ref) async {
    final dirPath = ref.read(settingsProvider).destination ?? await getDefaultDestinationDirectory();
    await Directory(dirPath).create(recursive: true);
    final base = suggestMarkdownFileName(payload.text, now: payload.receivedAt);
    final file = await _uniqueFile(dirPath, base);
    await file.writeAsString(payload.text);
    await ref.redux(receiveHistoryProvider).dispatchAsync(
      AddHistoryEntryAction(
        entryId: const Uuid().v4(),
        fileName: p_path.basename(file.path),
        fileType: FileType.other,
        path: file.path,
        savedToGallery: false,
        isMessage: false,
        fileSize: await file.length(),
        senderAlias: payload.senderAlias,
        timestamp: DateTime.now().toUtc(),
      ),
    );
    ref.notifier(clipboardPopupProvider).dismiss(payload.id);
    if (context.mounted) {
      context.showSnackBar('已另存为 ${p_path.basename(file.path)}');
    }
  }

  Future<File> _uniqueFile(String dir, String name) async {
    var candidate = File(p_path.join(dir, name));
    if (!await candidate.exists()) return candidate;
    final stem = p_path.basenameWithoutExtension(name);
    final ext = p_path.extension(name);
    var idx = 1;
    while (await candidate.exists()) {
      candidate = File(p_path.join(dir, '$stem ($idx)$ext'));
      idx++;
    }
    return candidate;
  }

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final ref = context.ref;
    final isUrl = isHttpUrl(payload.text);
    final isBt = payload.channel == '蓝牙';

    return Positioned.fill(
      child: Material(
        color: Colors.black.withValues(alpha: p.isDark ? 0.52 : 0.34),
        child: GestureDetector(
          behavior: HitTestBehavior.opaque,
          onTap: () => ref.notifier(clipboardPopupProvider).dismiss(payload.id),
          child: Center(
            child: GestureDetector(
              onTap: () {},
              child: Container(
                width: 490,
                margin: const EdgeInsets.symmetric(horizontal: 20),
                padding: const EdgeInsets.fromLTRB(22, 18, 22, 18),
                decoration: BoxDecoration(
                  color: p.card,
                  borderRadius: BorderRadius.circular(18),
                  border: Border.all(color: p.border),
                  boxShadow: [
                    BoxShadow(
                      color: Colors.black.withValues(alpha: p.isDark ? 0.45 : 0.22),
                      blurRadius: 36,
                      offset: const Offset(0, 14),
                    ),
                  ],
                ),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Row(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Row(
                                children: [
                                  Flexible(
                                    child: Text(
                                      '来自「${payload.senderAlias}」的剪贴板',
                                      maxLines: 1,
                                      overflow: TextOverflow.ellipsis,
                                      style: TextStyle(fontSize: 16.5, fontWeight: FontWeight.w800, color: p.text),
                                    ),
                                  ),
                                  const SizedBox(width: 8),
                                  FerryTag(
                                    text: payload.channel,
                                    color: isBt ? p.blue : p.green,
                                    background: isBt ? p.blueBg : p.greenBg,
                                  ),
                                ],
                              ),
                              const SizedBox(height: 3),
                              Text('直达弹窗展示，未在下载目录生成文档', style: TextStyle(fontSize: 12, color: p.text3)),
                            ],
                          ),
                        ),
                        FerryHover(
                          onTap: () => ref.notifier(clipboardPopupProvider).dismiss(payload.id),
                          builder: (context, hover) => Container(
                            width: 32,
                            height: 32,
                            decoration: BoxDecoration(
                              color: hover ? p.fill : Colors.transparent,
                              borderRadius: BorderRadius.circular(8),
                            ),
                            child: Icon(Icons.close_rounded, size: 18, color: p.text2),
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 14),
                    Container(
                      constraints: const BoxConstraints(minHeight: 84, maxHeight: 240),
                      padding: const EdgeInsets.all(14),
                      decoration: BoxDecoration(
                        color: p.bg,
                        borderRadius: BorderRadius.circular(12),
                        border: Border.all(color: p.border),
                      ),
                      child: SingleChildScrollView(
                        child: SelectableText(
                          payload.text,
                          style: TextStyle(fontSize: 14, height: 1.55, color: p.text),
                        ),
                      ),
                    ),
                    const SizedBox(height: 16),
                    Row(
                      children: [
                        FerryButton(
                          label: '存为 .md',
                          icon: Icons.description_outlined,
                          style: FerryButtonStyle.secondary,
                          compact: true,
                          onTap: () async => _saveAsMarkdown(context, ref),
                        ),
                        const Spacer(),
                        if (isUrl) ...[
                          FerryButton(
                            label: '打开链接',
                            icon: Icons.open_in_new_rounded,
                            style: FerryButtonStyle.soft,
                            compact: true,
                            onTap: () {
                              unawaited(launchUrl(Uri.parse(payload.text.trim()), mode: LaunchMode.externalApplication));
                              ref.notifier(clipboardPopupProvider).dismiss(payload.id);
                            },
                          ),
                          const SizedBox(width: 8),
                        ],
                        FerryButton(
                          label: '关闭',
                          style: FerryButtonStyle.ghost,
                          compact: true,
                          onTap: () => ref.notifier(clipboardPopupProvider).dismiss(payload.id),
                        ),
                        const SizedBox(width: 8),
                        FerryButton(
                          label: '复制并关闭',
                          icon: Icons.content_copy_rounded,
                          style: FerryButtonStyle.primary,
                          compact: true,
                          onTap: () {
                            unawaited(Clipboard.setData(ClipboardData(text: payload.text)));
                            ref.notifier(clipboardPopupProvider).dismiss(payload.id);
                            context.showSnackBar('已复制到剪贴板');
                          },
                        ),
                      ],
                    ),
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}
