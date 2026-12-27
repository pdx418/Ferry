import 'package:refena_flutter/refena_flutter.dart';

/// 收到的纯文字剪贴板弹窗载荷。
class ClipboardPopupPayload {
  final int id;
  final String senderAlias;
  final String channel;
  final String text;
  final DateTime receivedAt;

  const ClipboardPopupPayload({
    required this.id,
    required this.senderAlias,
    required this.channel,
    required this.text,
    required this.receivedAt,
  });
}

/// 全局剪贴板弹窗状态：非空时在 [HomePage] 居中浮出轻量展示框。
final clipboardPopupProvider = NotifierProvider<ClipboardPopupNotifier, ClipboardPopupPayload?>((ref) {
  return ClipboardPopupNotifier();
});

class ClipboardPopupNotifier extends Notifier<ClipboardPopupPayload?> {
  int _seq = 0;

  @override
  ClipboardPopupPayload? init() => null;

  void show({
    required String senderAlias,
    required String channel,
    required String text,
  }) {
    if (text.trim().isEmpty) return;
    _seq += 1;
    state = ClipboardPopupPayload(
      id: _seq,
      senderAlias: senderAlias.trim().isEmpty ? '未知设备' : senderAlias,
      channel: channel,
      text: text,
      receivedAt: DateTime.now(),
    );
  }

  void dismiss([int? id]) {
    if (id == null || state?.id == id) {
      state = null;
    }
  }
}
