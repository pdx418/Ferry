// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
import 'dart:async';

import 'package:flutter/material.dart';
import 'package:localsend_app/config/theme.dart';

enum _CapsuleTone { success, warning, error }

_CapsuleTone _inferTone(String text) {
  const errWords = ['失败', '错误', '是空', '为空', '丢失', '连不上', '打不开', '超过', '无法', '没有', '不存在'];
  for (final w in errWords) {
    if (text.contains(w)) return _CapsuleTone.error;
  }
  const warnWords = ['正在', '请先', '等待', '较慢'];
  for (final w in warnWords) {
    if (text.contains(w)) return _CapsuleTone.warning;
  }
  return _CapsuleTone.success;
}

OverlayEntry? _activeCapsuleEntry;

extension SnackbarExt on BuildContext {
  /// Ferry 专属「青黛森林绿」悬浮胶囊轻提示（居中紧凑药丸，不占满窗口底部）。
  void showSnackBar(String text) {
    final overlay = Overlay.maybeOf(this, rootOverlay: true);
    if (overlay == null) return;

    // 替换已有胶囊，避免连点叠加。
    _activeCapsuleEntry?.remove();
    _activeCapsuleEntry = null;

    final isDark = Theme.of(this).brightness == Brightness.dark;
    final tone = _inferTone(text);

    late OverlayEntry entry;
    entry = OverlayEntry(
      builder: (_) => _FerryCapsuleToast(
        text: text,
        isDark: isDark,
        tone: tone,
        onDone: () {
          if (_activeCapsuleEntry == entry) {
            entry.remove();
            _activeCapsuleEntry = null;
          }
        },
      ),
    );
    _activeCapsuleEntry = entry;
    overlay.insert(entry);
  }
}

class _FerryCapsuleToast extends StatefulWidget {
  final String text;
  final bool isDark;
  final _CapsuleTone tone;
  final VoidCallback onDone;

  const _FerryCapsuleToast({
    required this.text,
    required this.isDark,
    required this.tone,
    required this.onDone,
  });

  @override
  State<_FerryCapsuleToast> createState() => _FerryCapsuleToastState();
}

class _FerryCapsuleToastState extends State<_FerryCapsuleToast> with SingleTickerProviderStateMixin {
  late final AnimationController _ctrl;
  late final Animation<double> _opacity;
  late final Animation<Offset> _slide;
  Timer? _hideTimer;

  @override
  void initState() {
    super.initState();
    _ctrl = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 190),
      reverseDuration: const Duration(milliseconds: 160),
    );
    _opacity = CurvedAnimation(parent: _ctrl, curve: Curves.easeOutCubic, reverseCurve: Curves.easeIn);
    _slide = Tween<Offset>(
      begin: const Offset(0, 0.25),
      end: Offset.zero,
    ).animate(CurvedAnimation(parent: _ctrl, curve: Curves.easeOutCubic, reverseCurve: Curves.easeIn));
    unawaited(_ctrl.forward());
    _hideTimer = Timer(const Duration(milliseconds: 1850), () {
      if (!mounted) return;
      unawaited(_ctrl.reverse().whenComplete(() {
        if (mounted) widget.onDone();
      }));
    });
  }

  @override
  void dispose() {
    _hideTimer?.cancel();
    _ctrl.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.of(widget.isDark ? Brightness.dark : Brightness.light);
    final bg = widget.isDark ? const Color(0xF5223830) : const Color(0xF51F352D);
    final border = widget.isDark ? const Color(0x2EFFFFFF) : const Color(0x20FFFFFF);
    final dotColor = switch (widget.tone) {
      _CapsuleTone.success => const Color(0xFF4CE0A3),
      _CapsuleTone.warning => const Color(0xFFFBBF24),
      _CapsuleTone.error => const Color(0xFFF87171),
    };

    return Positioned(
      left: 24,
      right: 24,
      bottom: 26,
      child: IgnorePointer(
        child: Center(
          child: FadeTransition(
            opacity: _opacity,
            child: SlideTransition(
              position: _slide,
              child: Material(
                color: Colors.transparent,
                child: Container(
                  constraints: const BoxConstraints(maxWidth: 420),
                  padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 9),
                  decoration: BoxDecoration(
                    color: bg,
                    borderRadius: BorderRadius.circular(999),
                    border: Border.all(color: border),
                    boxShadow: [
                      BoxShadow(
                        color: Colors.black.withValues(alpha: widget.isDark ? 0.42 : 0.22),
                        blurRadius: 18,
                        offset: const Offset(0, 6),
                      ),
                    ],
                  ),
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Container(
                        width: 8,
                        height: 8,
                        decoration: BoxDecoration(
                          color: dotColor,
                          shape: BoxShape.circle,
                          boxShadow: [
                            BoxShadow(
                              color: dotColor.withValues(alpha: p.isDark ? 0.45 : 0.35),
                              blurRadius: 6,
                            ),
                          ],
                        ),
                      ),
                      const SizedBox(width: 9),
                      Flexible(
                        child: Text(
                          widget.text,
                          maxLines: 2,
                          overflow: TextOverflow.ellipsis,
                          style: const TextStyle(
                            color: Color(0xFFF1F7F4),
                            fontSize: 13,
                            fontWeight: FontWeight.w500,
                            height: 1.25,
                            letterSpacing: 0.1,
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
      ),
    );
  }
}
