import 'dart:ffi' as ffi;
import 'dart:io' show Platform;

import 'package:flutter/material.dart';
import 'package:localsend_app/config/theme.dart';

// 和 Windows pasteboard 插件读取的图片格式一致。右键时只查格式，点击粘贴才取图。
final _hasFormat = ffi.DynamicLibrary.open('user32.dll').lookupFunction<ffi.Int32 Function(ffi.Uint32), int Function(int)>(
  'IsClipboardFormatAvailable',
);
const _cfDib = 8;

bool clipboardHasBitmap() => Platform.isWindows && _hasFormat(_cfDib) != 0;

/// 实时搜索框保留系统文字菜单。
Widget realtimeContextMenu(BuildContext context, EditableTextState state) => _menu(context, state, state.contextMenuButtonItems);

/// 输入框为空时也保留完整编辑菜单，操作不可用时置灰。
Widget realtimeComposerMenu(
  BuildContext context,
  EditableTextState state, {
  required UndoHistoryController undo,
  required bool hasImage,
  required VoidCallback onPaste,
}) {
  return ListenableBuilder(
    listenable: Listenable.merge([undo, state.clipboardStatus, state.widget.controller]),
    builder: (context, _) {
      ContextMenuButtonItem action(String label, bool enabled, VoidCallback run) => ContextMenuButtonItem(
        label: label,
        onPressed: enabled
            ? () {
                state.hideToolbar();
                run();
              }
            : null,
      );

      const cause = SelectionChangedCause.toolbar;
      return _menu(context, state, [
        action('撤销', undo.value.canUndo, undo.undo),
        action('剪切', state.cutEnabled, () => state.cutSelection(cause)),
        action('复制', state.copyEnabled, () => state.copySelection(cause)),
        action('粘贴', state.pasteEnabled || hasImage, onPaste),
        action('全选', state.selectAllEnabled, () => state.selectAll(cause)),
      ]);
    },
  );
}

Widget _menu(BuildContext context, EditableTextState state, List<ContextMenuButtonItem> items) {
  if (items.isEmpty) return const SizedBox.shrink();
  final palette = FerryPalette.ofContext(context);
  const margin = 8.0;
  return Padding(
    padding: const EdgeInsets.all(margin),
    child: CustomSingleChildLayout(
      delegate: DesktopTextSelectionToolbarLayoutDelegate(
        anchor: state.contextMenuAnchors.primaryAnchor - const Offset(margin, margin),
      ),
      child: Material(
        color: palette.card,
        elevation: 4,
        shadowColor: Colors.black38,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(10),
          side: BorderSide(color: palette.border),
        ),
        clipBehavior: Clip.antiAlias,
        child: ConstrainedBox(
          constraints: const BoxConstraints(minWidth: 84, maxWidth: 222),
          child: SingleChildScrollView(
            child: IntrinsicWidth(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  for (final item in items)
                    InkWell(
                      onTap: item.onPressed,
                      canRequestFocus: false,
                      hoverColor: palette.accentSoft,
                      child: Padding(
                        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 7),
                        child: Text(
                          AdaptiveTextSelectionToolbar.getButtonLabel(context, item),
                          style: TextStyle(color: item.onPressed == null ? palette.text3 : palette.text, fontSize: 14, height: 1.3),
                        ),
                      ),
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
