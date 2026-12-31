import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_app/provider/persistence_provider.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/util/ui/snackbar.dart';
import 'package:localsend_app/widget/ferry_ui.dart';
import 'package:refena_flutter/refena_flutter.dart';
import 'package:url_launcher/url_launcher.dart';

Future<void> renameFerryTarget(BuildContext context, String key, String name, String channel) async {
  final prefs = context.ref.read(persistenceProvider);
  var alias = prefs.remoteAlias(key);
  final result = await showDialog<String>(
    context: context,
    builder: (ctx) => AlertDialog(
      title: Text('修改$channel名称'),
      content: TextFormField(
        initialValue: alias,
        autofocus: true,
        maxLength: 36,
        decoration: InputDecoration(labelText: name, helperText: '留空恢复设备名称，仅在本机生效'),
        onChanged: (value) => alias = value,
        onFieldSubmitted: (value) => Navigator.of(ctx).pop(value),
      ),
      actions: [
        TextButton(onPressed: () => Navigator.of(ctx).pop(), child: const Text('取消')),
        FilledButton(onPressed: () => Navigator.of(ctx).pop(alias), child: const Text('保存')),
      ],
    ),
  );
  if (result == null || !context.mounted) return;
  await prefs.setRemoteAlias(key, result);
}

Future<void> openRemoteView(BuildContext context, Widget child) => Navigator.of(context).push<void>(
  MaterialPageRoute(builder: (_) => child),
);

Future<void> copyRemote(BuildContext context, String value, String label) => remoteAction(context, () async {
  await Clipboard.setData(ClipboardData(text: value));
  if (context.mounted) context.showSnackBar('已复制$label');
});

Future<void> openExternalRemote(Uri uri) async {
  if (uri.scheme != 'https' ||
      uri.userInfo.isNotEmpty ||
      uri.host.isEmpty ||
      uri.port != 443 ||
      !await launchUrl(uri, mode: LaunchMode.externalApplication)) {
    throw const RemoteError('无法打开浏览器，请检查默认浏览器设置。');
  }
}

String remoteBudget(int bytes) {
  if (bytes >= 1000000000 && bytes % 1000000000 == 0) return '${bytes ~/ 1000000000} GB';
  if (bytes >= 1000000 && bytes % 1000000 == 0) return '${bytes ~/ 1000000} MB';
  return remoteSize(bytes);
}

String remoteSize(int bytes) {
  if (bytes < 1000) return '$bytes B';
  if (bytes < 1000000) return '${(bytes / 1000).toStringAsFixed(1)} KB';
  if (bytes < 1000000000) return '${(bytes / 1000000).toStringAsFixed(1)} MB';
  return '${(bytes / 1000000000).toStringAsFixed(2)} GB';
}

class RemoteHeading extends StatelessWidget {
  final String title;
  final String? badge;
  const RemoteHeading(this.title, {super.key, this.badge});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Row(
      children: [
        Expanded(
          child: Text(
            title,
            style: TextStyle(fontSize: 16, color: p.text, fontWeight: FontWeight.w700),
          ),
        ),
        if (badge != null) ...[
          const SizedBox(width: 6),
          FerryTag(text: badge!, color: p.onAccentSoft, background: p.accentSoft),
        ],
      ],
    );
  }
}

/// 只在输入框聚焦时接管 Ctrl+V，避免应用全局的“剪贴板发送”快捷键截获授权内容。
class RemoteSecretInput extends StatelessWidget {
  final TextEditingController controller;
  final String label;
  final int maxLength;
  final bool enabled;
  final VoidCallback onSubmit;

  const RemoteSecretInput({
    required this.controller,
    required this.label,
    required this.maxLength,
    required this.enabled,
    required this.onSubmit,
    super.key,
  });

  Future<void> _paste(BuildContext context) => remoteAction(context, () async {
    final before = controller.value;
    final text = (await Clipboard.getData(Clipboard.kTextPlain))?.text?.trim() ?? '';
    if (!context.mounted || context.widget != this || !enabled || controller.value != before) return;
    if (text.isEmpty || text.length > maxLength) throw RemoteError('请复制完整的$label。');
    controller.value = TextEditingValue(
      text: text,
      selection: TextSelection.collapsed(offset: text.length),
    );
  });

  @override
  Widget build(BuildContext context) => CallbackShortcuts(
    bindings: {if (enabled) const SingleActivator(LogicalKeyboardKey.keyV, control: true): () => unawaited(_paste(context))},
    child: TextField(
      controller: controller,
      enabled: enabled,
      obscureText: true,
      enableSuggestions: false,
      enableIMEPersonalizedLearning: false,
      autocorrect: false,
      autofillHints: null,
      maxLength: maxLength,
      decoration: InputDecoration(
        labelText: label,
        border: const OutlineInputBorder(),
        counterText: '',
        prefixIcon: const Icon(Icons.lock_outline_rounded),
        suffixIcon: IconButton(tooltip: '粘贴$label', icon: const Icon(Icons.content_paste_rounded), onPressed: enabled ? () => _paste(context) : null),
      ),
      onSubmitted: (_) => onSubmit(),
    ),
  );
}

Future<bool> allowRelayDialog(BuildContext context) => confirmRemote(
  context,
  '允许加密中转？',
  '无法直连时，文件会经由你的 Cloudflare 服务加密转发，可能产生费用。可在流量管理中调整或关闭。',
  '允许中转',
);

Future<void> remoteAction(BuildContext context, Future<void> Function() action) async {
  try {
    await action();
  } catch (e) {
    if (context.mounted) context.showSnackBar(remoteError(e));
  }
}

Future<bool> confirmRemote(BuildContext context, String title, String text, String action, {bool danger = false}) async {
  final p = FerryPalette.ofContext(context);
  return await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          backgroundColor: p.card,
          surfaceTintColor: p.card,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(18),
            side: BorderSide(color: p.border),
          ),
          scrollable: true,
          title: Text(
            title,
            style: TextStyle(fontSize: 18, color: p.text, fontWeight: FontWeight.w700),
          ),
          content: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 400),
            child: Text(text, style: TextStyle(fontSize: 14, color: p.text2, height: 1.55)),
          ),
          actions: [
            TextButton(onPressed: () => Navigator.pop(ctx, false), child: const Text('取消')),
            FilledButton(
              style: FilledButton.styleFrom(
                backgroundColor: danger ? p.redBg : p.accent,
                foregroundColor: danger
                    ? p.red
                    : p.isDark
                    ? p.bg
                    : Colors.white,
                shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
              ),
              onPressed: () => Navigator.pop(ctx, true),
              child: Text(action),
            ),
          ],
        ),
      ) ??
      false;
}

class RemoteFrame extends StatelessWidget {
  final String title;
  final List<Widget> children;
  final VoidCallback? onBack;

  const RemoteFrame({super.key, required this.title, required this.children, this.onBack});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Scaffold(
      backgroundColor: p.bg,
      body: SafeArea(
        child: DefaultTextStyle.merge(
          style: TextStyle(color: p.text),
          child: Align(
            alignment: Alignment.topCenter,
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: kFerryMaxContentWidth + 56),
              child: LayoutBuilder(
                builder: (ctx, c) => ListView(
                  padding: EdgeInsets.symmetric(horizontal: c.maxWidth < 560 ? 15 : 28, vertical: 20),
                  children: [
                    Row(
                      children: [
                        IconButton(
                          onPressed: onBack ?? () => Navigator.maybePop(context),
                          icon: Icon(Icons.arrow_back_rounded, color: p.onAccentSoft),
                        ),
                        const SizedBox(width: 4),
                        Expanded(
                          child: Text(
                            title,
                            style: TextStyle(fontSize: 22, color: p.text, fontWeight: FontWeight.w700),
                          ),
                        ),
                      ],
                    ),
                    for (final child in children) ...[const SizedBox(height: 14), child],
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

class RemotePanel extends StatelessWidget {
  final List<Widget> children;
  const RemotePanel({super.key, required this.children});

  @override
  Widget build(BuildContext context) => FerryCard(
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      spacing: 13,
      children: children,
    ),
  );
}

class RemoteNote extends StatelessWidget {
  final String text;
  final IconData icon;
  final bool warning;
  final bool error;

  const RemoteNote(this.text, {this.icon = Icons.info_outline_rounded, this.warning = false, this.error = false, super.key});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final foreground = error
        ? p.red
        : warning
        ? (p.isDark ? const Color(0xFFFFCE86) : const Color(0xFF8E581A))
        : p.onAccentSoft;
    final bg = error
        ? p.redBg
        : warning
        ? (p.isDark ? const Color(0xFF413324) : const Color(0xFFFBEFD9))
        : p.accentSoft;
    return DecoratedBox(
      decoration: BoxDecoration(color: bg, borderRadius: BorderRadius.circular(12)),
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 13, vertical: 11),
        child: Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Icon(icon, size: 18, color: foreground),
            const SizedBox(width: 8),
            Expanded(
              child: Text(text, style: TextStyle(color: foreground, height: 1.5, fontSize: 13)),
            ),
          ],
        ),
      ),
    );
  }
}

class RemoteRow extends StatelessWidget {
  final String title;
  final String subtitle;
  final IconData icon;
  final Widget? trailing;
  final VoidCallback? onTap;
  const RemoteRow({super.key, required this.title, this.subtitle = '', required this.icon, this.trailing, this.onTap});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Material(
      color: p.card,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
      clipBehavior: Clip.antiAlias,
      child: InkWell(
        onTap: onTap,
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 10),
          child: Row(
            children: [
              Icon(icon, color: p.onAccentSoft, size: 20),
              const SizedBox(width: 11),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      title,
                      maxLines: 2,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(fontWeight: FontWeight.w600, color: p.text),
                    ),
                    if (subtitle.isNotEmpty) ...[
                      const SizedBox(height: 3),
                      Text(
                        subtitle,
                        maxLines: 3,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(color: p.text2, fontSize: 12.5),
                      ),
                    ],
                  ],
                ),
              ),
              const SizedBox(width: 8),
              if (trailing != null) trailing! else if (onTap != null) Icon(Icons.chevron_right_rounded, color: p.text2, size: 18),
            ],
          ),
        ),
      ),
    );
  }
}

class RemoteBanner extends StatelessWidget {
  final String tag;
  final String title;
  final String subtitle;

  const RemoteBanner(this.tag, this.title, this.subtitle, {super.key});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final bg = p.isDark ? const Color(0xFF1B3C31) : const Color(0xFFE0EFE6);
    final ink = p.isDark ? const Color(0xFFCAF1DF) : const Color(0xFF164A38);
    return ClipRRect(
      borderRadius: BorderRadius.circular(17),
      child: LayoutBuilder(
        builder: (ctx, box) {
          final small = box.maxWidth < 460;
          return ColoredBox(
            color: bg,
            child: Stack(
              children: [
                Positioned.fill(
                  child: RepaintBoundary(child: CustomPaint(painter: _Coast(p.isDark))),
                ),
                Positioned.fill(
                  child: DecoratedBox(
                    decoration: BoxDecoration(
                      gradient: LinearGradient(
                        stops: small ? const [0.42, 0.67, 1] : const [.37, .55, .73],
                        colors: [
                          bg,
                          bg.withValues(alpha: small ? .92 : .78),
                          bg.withValues(alpha: small ? .35 : 0),
                        ],
                      ),
                    ),
                  ),
                ),
                Padding(
                  padding: EdgeInsets.fromLTRB(small ? 15 : 22, 19, box.maxWidth * (small ? .18 : .33), 19),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      FerryTag(text: tag, color: ink, background: p.card.withValues(alpha: .78)),
                      const SizedBox(height: 8),
                      Text(
                        title,
                        style: TextStyle(fontSize: small ? 19 : 23, fontWeight: FontWeight.w700, color: ink),
                      ),
                      const SizedBox(height: 3),
                      Text(subtitle, style: TextStyle(fontSize: 13, height: 1.55, color: ink)),
                    ],
                  ),
                ),
              ],
            ),
          );
        },
      ),
    );
  }
}

/// 复刻已确认原型的灯塔、山、帆船与水面，矢量绘制适应不同 DPI。
class _Coast extends CustomPainter {
  final bool dark;
  const _Coast(this.dark);

  @override
  void paint(Canvas canvas, Size size) {
    final scale = math.min(size.width / 344, size.height / 130);
    canvas.save();
    canvas.translate(size.width - 344 * scale, size.height - 130 * scale);
    canvas.scale(scale);
    final paint = Paint();
    Color color(int rgb) => Color.lerp(Color(0xFF000000 | rgb), const Color(0xFF0D271F), dark ? .34 : 0)!;
    void poly(int rgb, List<double> xy) {
      final shape = Path()..moveTo(xy[0], xy[1]);
      for (var i = 2; i < xy.length; i += 2) {
        shape.lineTo(xy[i], xy[i + 1]);
      }
      shape.close();
      canvas.drawPath(shape, paint..color = color(rgb));
    }

    void line(int rgb, double x, double y, double dx, double dy, [double width = 1.8]) {
      canvas.drawLine(
        Offset(x, y),
        Offset(x + dx, y + dy),
        paint
          ..color = color(rgb)
          ..strokeWidth = width
          ..strokeCap = StrokeCap.round,
      );
    }

    canvas.drawCircle(const Offset(222, 40), 26, paint..color = color(0xFFDA91));
    canvas.drawCircle(const Offset(222, 40), 20, paint..color = color(0xFFE5A7));
    for (final (x, y, w) in [(138.0, 34.0, 26.0), (300.0, 14.0, 23.0), (211.0, 46.0, 15.0)]) {
      canvas.drawOval(Rect.fromCenter(center: Offset(x, y), width: w * 2, height: w * .23), paint..color = color(0xF9FFF7));
      canvas.drawOval(Rect.fromCenter(center: Offset(x, y - 3), width: w, height: w * .45), paint);
    }
    poly(0xACD4C3, [19, 83, 63, 53, 96, 66, 128, 52, 174, 72, 200, 54, 236, 73, 284, 39, 344, 61, 344, 89, 19, 89]);
    poly(0x86BCAB, [8, 95, 60, 80, 100, 63, 136, 74, 166, 65, 207, 80, 254, 68, 281, 57, 315, 69, 344, 52, 344, 93]);
    poly(0x4C9687, [12, 84, 58, 77, 106, 68, 137, 80, 167, 78, 190, 85, 12, 85]);
    poly(0x7CC1BB, [0, 85, 344, 85, 344, 130, 0, 130]);
    for (final (x, y, w) in [(92.0, 93.0, 45.0), (101.0, 105.0, 52.0), (198.0, 91.0, 14.0), (202.0, 108.0, 38.0), (213.0, 117.0, 48.0)]) {
      line(0xB5E2D3, x, y, w, 0);
    }
    for (var i = 0; i < 5; i++) {
      line(0xFDEDBC, 212.0 + i % 2 * 4, 87.0 + i * 4, 18.0 - i * 2, 0, 2.3);
    }
    poly(0x37826C, [237, 90, 252, 80, 264, 82, 278, 67, 302, 70, 325, 57, 344, 58, 344, 101, 324, 95, 306, 92]);
    poly(0xFFF4D7, [282, 84, 282, 67, 301, 61, 313, 69, 313, 84]);
    poly(0xD47743, [275, 69, 283, 61, 305, 61, 315, 69]);
    poly(0x915342, [302, 83, 302, 72, 307, 72, 307, 83]);
    poly(0xFFF9E7, [264, 79, 270, 39, 281, 39, 287, 79]);
    poly(0xD97348, [266, 66, 267, 57, 284, 57, 285, 66]);
    poly(0xD97348, [269, 47, 270, 39, 281, 39, 282, 47]);
    poly(0x174D45, [265, 40, 286, 40, 286, 43, 265, 43]);
    poly(0x174D45, [268, 38, 268, 28, 283, 28, 283, 38]);
    poly(0x174D45, [265, 29, 275, 20, 286, 29]);
    poly(0xFFE29A, [271, 30, 280, 30, 280, 37, 271, 37]);
    line(0x174D45, 275, 21, 0, -6);
    poly(0x1E6657, [247, 91, 256, 84, 272, 79, 290, 81, 303, 85, 315, 77, 344, 68, 344, 100, 322, 94, 275, 94]);
    poly(0x236957, [212, 130, 255, 119, 282, 104, 327, 96, 344, 87, 344, 130]);
    poly(0x134B43, [246, 130, 286, 111, 307, 110, 344, 96, 344, 130]);
    for (final (x, y, w) in [
      (257.0, 80.0, 7.0),
      (294.0, 65.0, 8.0),
      (318.0, 76.0, 10.0),
      (330.0, 70.0, 14.0),
      (341.0, 70.0, 18.0),
      (303.0, 110.0, 16.0),
      (320.0, 112.0, 23.0),
      (335.0, 107.0, 14.0),
    ]) {
      canvas.save();
      canvas.translate(x, y);
      canvas.scale(w / 10);
      poly(0x1A5949, [0, -26, -6, -12, -3, -12, -9, -4, -5, -4, -11, 3, 11, 3, 5, -4, 9, -4, 3, -12, 6, -12]);
      canvas.restore();
    }
    for (final (x, y) in [(170.0, 19.0), (153.0, 41.0), (189.0, 31.0)]) {
      line(0x307160, x, y, 6, 3, 1.5);
      line(0x307160, x + 6, y + 3, 6, -4, 1.5);
    }
    poly(0x154F45, [137, 101, 201, 101, 189, 109, 152, 109]);
    poly(0xFAFFFB, [144, 98, 168, 98, 168, 63]);
    poly(0xF9BF73, [172, 66, 193, 98, 172, 98]);
    line(0x315B4A, 170, 59, 0, 43, 1.4);
    poly(0xD46743, [170, 60, 158, 60, 170, 65]);
    line(0xDFEFE3, 131, 110, 73, 0, 2.5);
    line(0xDFEFE3, 143, 114, 34, 0, 2.5);
    line(0xDFEFE3, 158, 118, 32, 0, 2.5);
    canvas.restore();
  }

  @override
  bool shouldRepaint(_Coast oldDelegate) => dark != oldDelegate.dark;
}

String remoteDuration(int millis) {
  final seconds = math.max(0, (millis / 1000).ceil());
  if (seconds >= 3600) return '${seconds ~/ 3600} 小时 ${seconds ~/ 60 % 60} 分钟';
  return '${seconds ~/ 60}:${(seconds % 60).toString().padLeft(2, '0')}';
}
