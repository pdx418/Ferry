import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/provider/selection/selected_sending_files_provider.dart';
import 'package:localsend_app/util/markdown_helper.dart';
import 'package:localsend_app/util/remote_privacy.dart';
import 'package:localsend_app/util/ui/snackbar.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:refena_flutter/refena_flutter.dart';

/// Forest Sage 风格的「发送文本（自动存为 Markdown）」弹窗。
class MarkdownTextDialog extends StatefulWidget {
  final String? initialText;

  const MarkdownTextDialog({this.initialText, super.key});

  @override
  State<MarkdownTextDialog> createState() => _MarkdownTextDialogState();
}

class _MarkdownTextDialogState extends State<MarkdownTextDialog> {
  final _controller = TextEditingController();

  @override
  void initState() {
    super.initState();
    _controller.text = widget.initialText ?? '';
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  Future<void> _pasteFromClipboard() async {
    if (ClipboardPrivacy.paused) return;
    final epoch = ClipboardPrivacy.generation;
    final data = await Clipboard.getData(Clipboard.kTextPlain);
    final text = data?.text;
    if (!mounted || text == null || text.isEmpty) return;
    if (!ClipboardPrivacy.canSync(epoch, text)) {
      context.showSnackBar('已跳过敏感剪贴板内容，未发送或保存');
      return;
    }
    final cur = _controller.text;
    _controller.text = cur.isEmpty ? text : '$cur\n$text';
    _controller.selection = TextSelection.collapsed(offset: _controller.text.length);
  }

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Dialog(
      backgroundColor: p.card,
      surfaceTintColor: Colors.transparent,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(18),
        side: BorderSide(color: p.border),
      ),
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 500),
        child: Padding(
          padding: const EdgeInsets.fromLTRB(22, 18, 22, 18),
          child: ValueListenableBuilder<TextEditingValue>(
            valueListenable: _controller,
            builder: (context, value, _) {
              final trimmed = value.text.trim();
              final sensitive = hasPrivateFerryText(trimmed);
              final hasText = trimmed.isNotEmpty && !sensitive;
              final previewName = hasText ? suggestMarkdownFileName(trimmed) : '笔记.md';
              final byteCount = utf8.encode(trimmed).length;
              return SingleChildScrollView(
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Row(
                      children: [
                        Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                '发送文本',
                                style: TextStyle(fontSize: 16.5, fontWeight: FontWeight.w800, color: p.text),
                              ),
                              const SizedBox(height: 2),
                              Text('以纯文字发送，或存为 Markdown 文件保留格式', style: TextStyle(fontSize: 12, color: p.text3)),
                            ],
                          ),
                        ),
                        FerryHover(
                          onTap: () => Navigator.of(context).pop(),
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
                    TextField(
                      controller: _controller,
                      autofocus: true,
                      minLines: 6,
                      maxLines: 12,
                      style: TextStyle(fontSize: 13.5, height: 1.5, color: p.text),
                      decoration: InputDecoration(
                        hintText: '输入或粘贴 Markdown 正文，首行将自动作为文件名…',
                        hintStyle: TextStyle(fontSize: 13, color: p.text3),
                        filled: true,
                        fillColor: p.bg,
                        contentPadding: const EdgeInsets.all(14),
                        border: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(12),
                          borderSide: BorderSide(color: p.border),
                        ),
                        enabledBorder: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(12),
                          borderSide: BorderSide(color: p.border),
                        ),
                        focusedBorder: OutlineInputBorder(
                          borderRadius: BorderRadius.circular(12),
                          borderSide: BorderSide(color: p.accent, width: 1.4),
                        ),
                      ),
                    ),
                    const SizedBox(height: 10),
                    Container(
                      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
                      decoration: BoxDecoration(
                        color: p.fill,
                        borderRadius: BorderRadius.circular(10),
                      ),
                      child: Row(
                        children: [
                          Expanded(
                            child: Text(
                              sensitive ? '检测到凭证或密钥，不生成明文文件。如需发送，请在「实时」中确认。' : '将存为：$previewName',
                              maxLines: sensitive ? 3 : 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: p.text2),
                            ),
                          ),
                          const SizedBox(width: 8),
                          Text(ferryBytes(byteCount), style: TextStyle(fontSize: 11.5, color: p.text3)),
                        ],
                      ),
                    ),
                    const SizedBox(height: 16),
                    Wrap(
                      spacing: 8,
                      runSpacing: 8,
                      alignment: WrapAlignment.end,
                      children: [
                        FerryButton(
                          label: '粘贴',
                          icon: Icons.content_paste_rounded,
                          style: FerryButtonStyle.secondary,
                          compact: true,
                          onTap: _pasteFromClipboard,
                        ),
                        FerryButton(
                          label: '加入纯文字',
                          style: FerryButtonStyle.soft,
                          compact: true,
                          onTap: hasText && byteCount <= 64 * 1024
                              ? () {
                                  context.ref.redux(selectedSendingFilesProvider).dispatch(AddMessageAction(message: trimmed, clipboard: false));
                                  Navigator.of(context).pop();
                                }
                              : null,
                        ),
                        FerryButton(
                          label: '存为 .md 并加入待发',
                          style: FerryButtonStyle.primary,
                          compact: true,
                          onTap: hasText ? () => Navigator.of(context).pop(trimmed) : null,
                        ),
                      ],
                    ),
                  ],
                ),
              );
            },
          ),
        ),
      ),
    );
  }
}
