// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
import 'package:flutter/material.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/gen/strings.g.dart';
import 'package:localsend_app/util/native/file_picker.dart';
import 'package:localsend_app/util/native/platform_check.dart';
import 'package:localsend_app/widget/dialogs/custom_bottom_sheet.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:refena_flutter/addons.dart';
import 'package:refena_flutter/refena_flutter.dart';
import 'package:routerino/routerino.dart';

/// 选一个「要添加什么」的弹窗。
///
/// 桌面端用 2 列等宽网格（不是 Wrap + BigButton）：
/// 4 个选项正好 2×2 排满，不会出现「3 个一行 + 1 个掉到第二行」的错位。
/// 每个选项是图标方块 + 文字的卡片，用 Ferry 的色板（Forest Sage），
/// 和主界面其余部分一致。
class AddFileDialog extends StatelessWidget {
  final List<FilePickerOption> options;

  const AddFileDialog({required this.options});

  static Future<void> open({required BuildContext context, required List<FilePickerOption> options}) async {
    if (checkPlatformIsDesktop()) {
      await showDialog(
        context: context,
        builder: (_) => _PickerDialog(options: options),
      );
    } else {
      await context.pushBottomSheet(
        () => CustomBottomSheet(
          title: t.dialogs.addFile.title,
          description: t.dialogs.addFile.content,
          child: _PickerGrid(options: options, onPicked: (option) async {
            final ref = context.ref;
            await ref.global.dispatchAsync(PickFileAction(option: option, context: context));
            ref.global.dispatch(NavigateAction.popUntilRoot());
          }),
        ),
      );
    }
  }

  @override
  Widget build(BuildContext context) {
    return _PickerGrid(options: options, onPicked: (option) async {
      final ref = context.ref;
      await ref.global.dispatchAsync(PickFileAction(option: option, context: context));
      ref.global.dispatch(NavigateAction.popUntilRoot());
    });
  }
}

/// 弹窗本体。宽度固定 440，标题区 + 选项网格。
class _PickerDialog extends StatelessWidget {
  final List<FilePickerOption> options;

  const _PickerDialog({required this.options});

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
        constraints: const BoxConstraints(maxWidth: 440),
        child: Padding(
          padding: const EdgeInsets.fromLTRB(22, 20, 22, 16),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Text(
                t.dialogs.addFile.title,
                style: TextStyle(fontSize: 17, fontWeight: FontWeight.w800, color: p.text),
              ),
              const SizedBox(height: 4),
              Text(
                t.dialogs.addFile.content,
                style: TextStyle(fontSize: 12.5, color: p.text3),
              ),
              const SizedBox(height: 16),
              _PickerGrid(
                options: options,
                onPicked: (option) async {
                  final ref = context.ref;
                  await ref.global.dispatchAsync(PickFileAction(option: option, context: context));
                  ref.global.dispatch(NavigateAction.popUntilRoot());
                },
              ),
              const SizedBox(height: 8),
              Align(
                alignment: Alignment.centerRight,
                child: FerryButton(
                  label: t.general.close,
                  style: FerryButtonStyle.ghost,
                  compact: true,
                  onTap: () => Navigator.of(context).pop(),
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

/// 2 列等宽网格。奇数个选项时最后一行补一个等宽的占位，
/// 这样每个格子的宽度都一样，不会出现「最后一个被拉伸」或「悬空」。
class _PickerGrid extends StatelessWidget {
  final List<FilePickerOption> options;
  final void Function(FilePickerOption) onPicked;

  const _PickerGrid({required this.options, required this.onPicked});

  @override
  Widget build(BuildContext context) {
    final rows = <Widget>[];
    for (var i = 0; i < options.length; i += 2) {
      if (i > 0) rows.add(const SizedBox(height: 10));
      rows.add(
        Row(
          children: [
            Expanded(child: _OptionCard(option: options[i], onTap: () => onPicked(options[i]))),
            const SizedBox(width: 10),
            Expanded(
              child: i + 1 < options.length
                  ? _OptionCard(option: options[i + 1], onTap: () => onPicked(options[i + 1]))
                  : const SizedBox(),
            ),
          ],
        ),
      );
    }
    return Column(mainAxisSize: MainAxisSize.min, children: rows);
  }
}

/// 单个选项：图标方块 + 标题，整块可点，悬停换底色。
class _OptionCard extends StatefulWidget {
  final FilePickerOption option;
  final VoidCallback onTap;

  const _OptionCard({required this.option, required this.onTap});

  @override
  State<_OptionCard> createState() => _OptionCardState();
}

class _OptionCardState extends State<_OptionCard> {
  bool _hover = false;

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return MouseRegion(
      cursor: SystemMouseCursors.click,
      onEnter: (_) => setState(() => _hover = true),
      onExit: (_) => setState(() => _hover = false),
      child: GestureDetector(
        onTap: widget.onTap,
        child: AnimatedContainer(
          duration: FerryThemeFrame.inkDuration(context, 120),
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
          decoration: BoxDecoration(
            color: _hover ? p.accentSoft : p.fill,
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: _hover ? p.accent.withValues(alpha: 0.35) : p.border),
          ),
          child: Row(
            children: [
              Container(
                width: 38,
                height: 38,
                decoration: BoxDecoration(
                  // 悬停时图标块**保持 accentSoft**，不再变白（p.card）。
                  // 变白会让卡片中间突然出现一块白色，很难看（用户反馈的「最中间会变白」）。
                  color: p.accentSoft,
                  borderRadius: BorderRadius.circular(11),
                ),
                child: Icon(
                  widget.option.icon,
                  size: 20,
                  color: _hover ? p.accent : p.onAccentSoft,
                ),
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Text(
                  switch (widget.option) {
                    FilePickerOption.file => '选择文件',
                    FilePickerOption.folder => '选择文件夹',
                    FilePickerOption.text => '发送文本 (.md)',
                    FilePickerOption.clipboard => '剪贴板内容',
                    _ => widget.option.label,
                  },
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(fontSize: 13.5, fontWeight: FontWeight.w600, color: p.text),
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}
