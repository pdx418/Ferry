import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:localsend_app/model/cross_file.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/util/markdown_helper.dart';
import 'package:localsend_app/util/native/tray_helper.dart';
import 'package:localsend_app/util/ui/snackbar.dart';
import 'package:pasteboard/pasteboard.dart';

const _channel = MethodChannel('ferry/quick_send');
final quickBinding = ValueNotifier('关闭');
final shortcuts = ['关闭', for (final letter in 'ABCDEFGHIJKLMNOPQRSTUVWXYZ'.split('')) 'Ctrl + Alt + $letter'];
bool _binding = false;

Future<void> _bind(String name) => _channel.invokeMethod<void>('bind', name == '关闭' ? 0 : name.codeUnitAt(name.length - 1));

Future<void> setQuickBinding(BuildContext context, String name, {bool initial = false}) async {
  if (!Platform.isWindows || _binding || !shortcuts.contains(name)) return;
  _binding = true;
  final previous = quickBinding.value;
  try {
    await _bind(name);
    if (!initial) {
      try {
        ferryBox.store.save(binding: name);
      } catch (_) {
        await _bind(previous);
        rethrow;
      }
    }
    quickBinding.value = name;
  } on PlatformException {
    if (context.mounted) context.showSnackBar('$name 已被占用或不可用，请在设置中更换快捷键');
  } catch (e) {
    if (context.mounted) context.showSnackBar('快捷键设置失败：$e');
  } finally {
    _binding = false;
  }
}

void registerQuickSend(BuildContext context) {
  if (!Platform.isWindows || !ferryBox.loaded) return;
  var showing = false;
  _channel.setMethodCallHandler((call) async {
    if (call.method != 'preview' || showing || !context.mounted) return;
    showing = true;
    try {
      await showFromTray();
      Uint8List? bytes;
      try {
        bytes = await Pasteboard.image;
      } catch (_) {}
      final image = bytes != null && bytes.isNotEmpty ? snapshotFile(name: '剪贴板截图.png', size: bytes.length, bytes: bytes) : null;
      final text = image == null ? (await Clipboard.getData(Clipboard.kTextPlain))?.text ?? '' : '';
      if (!context.mounted) return;
      await showDialog<void>(
        context: context,
        barrierDismissible: false,
        builder: (_) => QuickSendPreview(
          text: text,
          image: image,
          discover: () async {
            final results = await Future.wait(ferryBox.peers.map(ferryBox.verify));
            return results.whereType<Receiver>().toList();
          },
          submit: (receiver) async {
            final verified = await ferryBox.verify(receiver);
            if (verified == null) return '设备已离线，请重新选择';
            final error = await ferryBox.sendRealtime(verified, text, image, image == null ? '' : 'png');
            if (error == null && context.mounted) context.showSnackBar('已发送至 ${verified.name}');
            return error;
          },
        ),
      );
    } catch (e) {
      if (context.mounted) context.showSnackBar('无法打开快捷发送：$e');
    } finally {
      showing = false;
    }
  });
  unawaited(setQuickBinding(context, ferryBox.store.shortcut, initial: true));
}

void unregisterQuickSend() {
  if (!Platform.isWindows) return;
  _channel.setMethodCallHandler(null);
  unawaited(_bind('关闭').catchError((Object _) {}));
}

class QuickSendPreview extends StatefulWidget {
  final String text;
  final CrossFile? image;
  final Future<List<Receiver>> Function() discover;
  final Future<String?> Function(Receiver) submit;
  const QuickSendPreview({super.key, required this.text, required this.image, required this.discover, required this.submit});

  @override
  State<QuickSendPreview> createState() => _QuickSendPreviewState();
}

class _QuickSendPreviewState extends State<QuickSendPreview> {
  List<Receiver> peers = [];
  Receiver? target;
  bool searching = false;
  bool sending = false;
  String? error;

  @override
  void initState() {
    super.initState();
    unawaited(_refresh());
  }

  Future<void> _refresh() async {
    if (searching || sending) return;
    setState(() {
      target = null;
      searching = true;
      error = null;
    });
    try {
      final found = await widget.discover();
      if (mounted) setState(() => peers = found);
    } catch (e) {
      if (mounted) setState(() => error = '查找设备失败：$e');
    } finally {
      if (mounted) setState(() => searching = false);
    }
  }

  Future<void> _confirm() async {
    final to = target;
    if (sending || searching || to == null) return;
    setState(() {
      sending = true;
      error = null;
    });
    try {
      final reason = await widget.submit(to);
      if (!mounted) return;
      if (reason == null) {
        Navigator.pop(context);
        return;
      }
      setState(() => error = reason);
    } catch (e) {
      if (mounted) setState(() => error = '发送失败：$e');
    } finally {
      if (mounted) setState(() => sending = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final image = widget.image;
    final empty = image == null && widget.text.trim().isEmpty;
    final oversized = image != null && image.size > maxRealtimeImageBytes;
    final colors = Theme.of(context).colorScheme;
    return PopScope(
      canPop: !sending,
      child: AlertDialog(
        title: const Text('快捷发送'),
        content: SizedBox(
          width: 460,
          child: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Text(image == null ? '剪贴板文字' : '剪贴板截图', style: Theme.of(context).textTheme.labelLarge),
                const SizedBox(height: 8),
                Container(
                  padding: const EdgeInsets.all(14),
                  constraints: const BoxConstraints(maxHeight: 220),
                  decoration: BoxDecoration(color: colors.surfaceContainerHighest, borderRadius: BorderRadius.circular(14)),
                  child: oversized
                      ? const Text('截图超过 20 MB，请改用文件发送')
                      : image != null
                      ? Image.memory(
                          image.bytes is Uint8List ? image.bytes! as Uint8List : Uint8List.fromList(image.bytes!),
                          fit: BoxFit.contain,
                          errorBuilder: (context, error, trace) => const Text('无法预览这张图片'),
                        )
                      : empty
                      ? const Text('剪贴板里没有可发送的文字或截图')
                      : SingleChildScrollView(child: SelectableText(widget.text)),
                ),
                const SizedBox(height: 12),
                Row(
                  children: [
                    const Expanded(child: Text('选择接收设备')),
                    IconButton(tooltip: '重新检查设备', icon: const Icon(Icons.refresh), onPressed: searching || sending ? null : _refresh),
                  ],
                ),
                if (searching)
                  const LinearProgressIndicator()
                else if (peers.isEmpty)
                  const Text('暂无在线设备，请连接后刷新')
                else
                  for (final peer in peers)
                    ListTile(
                      selected: target == peer,
                      selectedTileColor: colors.secondaryContainer,
                      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
                      title: Text(peer.name, maxLines: 1, overflow: TextOverflow.ellipsis),
                      subtitle: Text(peer.subtitle),
                      trailing: Icon(target == peer ? Icons.check_circle : Icons.radio_button_unchecked),
                      onTap: sending ? null : () => setState(() => target = peer),
                    ),
                if (error != null) Text(error!, style: TextStyle(color: colors.error)),
              ],
            ),
          ),
        ),
        actions: [
          TextButton(onPressed: sending ? null : () => Navigator.pop(context), child: const Text('取消')),
          FilledButton(
            onPressed: sending || searching || empty || oversized || target == null ? null : _confirm,
            child: Text(sending ? '正在发送…' : '确认发送'),
          ),
        ],
      ),
    );
  }
}
