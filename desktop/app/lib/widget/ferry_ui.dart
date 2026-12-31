import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:localsend_app/config/theme.dart';
import 'package:localsend_isolates/model/file_type.dart';

/// Ferry v0.7「Forest Sage」桌面端共享组件。
///
/// 四个主页面（接收 / 发送 / 蓝牙 / 设置）都从这里取卡片、按钮、标签、
/// 开关，保证圆角、字号、配色一处定义。

/// 页面内容最大宽度。窗口再宽也居中，不铺满。
const double kFerryMaxContentWidth = 820;

/// 页面标准外边距。
const EdgeInsets kFerryPagePadding = EdgeInsets.fromLTRB(28, 24, 28, 32);

/// 标准页面：标题 + 副标题 + 右上角操作 + 居中限宽的内容。
class FerryPage extends StatelessWidget {
  final String title;
  final String? subtitle;
  final Widget? trailing;
  final List<Widget> children;

  /// 为 false 时不包 ListView（子组件自己负责滚动，比如发送页双栏）。
  final bool scrollable;

  const FerryPage({
    required this.title,
    required this.children,
    this.subtitle,
    this.trailing,
    this.scrollable = true,
    super.key,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final header = Row(
      crossAxisAlignment: CrossAxisAlignment.end,
      children: [
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                title,
                style: TextStyle(fontSize: 19, fontWeight: FontWeight.w700, color: p.text, height: 1.2),
              ),
              if (subtitle != null) ...[
                const SizedBox(height: 4),
                Text(subtitle!, style: TextStyle(fontSize: 12.5, color: p.text3)),
              ],
            ],
          ),
        ),
        ?trailing,
      ],
    );

    if (!scrollable) {
      return Align(
        alignment: Alignment.topCenter,
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: kFerryMaxContentWidth + 56),
          child: Padding(
            padding: kFerryPagePadding,
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                header,
                const SizedBox(height: 18),
                ...children,
              ],
            ),
          ),
        ),
      );
    }

    return ListView(
      padding: EdgeInsets.zero,
      children: [
        Align(
          alignment: Alignment.topCenter,
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: kFerryMaxContentWidth + 56),
            child: Padding(
              padding: kFerryPagePadding,
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  header,
                  const SizedBox(height: 18),
                  ...children,
                ],
              ),
            ),
          ),
        ),
      ],
    );
  }
}

/// 标准卡片：card 底、1px 边、圆角 16、极轻阴影。
class FerryCard extends StatelessWidget {
  final Widget child;
  final EdgeInsetsGeometry padding;
  final Color? color;
  final Color? borderColor;
  final double radius;

  const FerryCard({
    required this.child,
    this.padding = const EdgeInsets.all(18),
    this.color,
    this.borderColor,
    this.radius = 16,
    super.key,
  });

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Container(
      padding: padding,
      decoration: BoxDecoration(
        color: color ?? p.card,
        borderRadius: BorderRadius.circular(radius),
        border: Border.all(color: borderColor ?? p.border),
        boxShadow: p.isDark
            ? null
            : const [
                BoxShadow(color: Color(0x0A142E24), blurRadius: 10, offset: Offset(0, 2)),
              ],
      ),
      child: child,
    );
  }
}

/// 卡片标题行：标题 + 可选右侧操作。
class FerryCardHeader extends StatelessWidget {
  final String title;
  final Widget? trailing;

  const FerryCardHeader({required this.title, this.trailing, super.key});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Row(
      children: [
        Expanded(
          child: Text(
            title,
            style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: p.text),
          ),
        ),
        ?trailing,
      ],
    );
  }
}

enum FerryButtonStyle { primary, secondary, soft, ghost, danger }

/// 圆角按钮。primary = accent 实心；secondary = fill 底；soft = accentSoft 底；
/// ghost = 纯文字（hover 出 fill 底）；danger = 红色柔底。
class FerryButton extends StatefulWidget {
  final String label;
  final IconData? icon;
  final VoidCallback? onTap;
  final FerryButtonStyle style;
  final Color? foregroundColor;
  final bool compact;
  final bool trailingChevron;

  const FerryButton({
    required this.label,
    this.icon,
    this.onTap,
    this.style = FerryButtonStyle.primary,
    this.foregroundColor,
    this.compact = false,
    this.trailingChevron = false,
    super.key,
  });

  @override
  State<FerryButton> createState() => _FerryButtonState();
}

class _FerryButtonState extends State<FerryButton> {
  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final enabled = widget.onTap != null;

    final (Color bg, Color bgHover, Color fg) = switch (widget.style) {
      FerryButtonStyle.primary => (p.accent, p.accentHover, p.onAccent),
      FerryButtonStyle.secondary => (p.fill, Color.alphaBlend(p.text.withValues(alpha: 0.06), p.fill), p.text),
      FerryButtonStyle.soft => (p.accentSoft, Color.alphaBlend(p.accent.withValues(alpha: 0.10), p.accentSoft), p.onAccentSoft),
      // ghost 的「透明」不能用 Colors.transparent（= 透明黑）。
      // AnimatedContainer 在 Colors.transparent 和不透明的 p.fill 之间插值时，
      // 中间帧会把 RGB 从黑色混到浅绿 —— 观感就是「鼠标移上去闪一下黑」。
      // 用 p.fill 全透明（RGB 与目标色相同、alpha=0）做起点，只有 alpha 在变。
      FerryButtonStyle.ghost => (p.fill.withValues(alpha: 0), p.fill, p.accent),
      FerryButtonStyle.danger => (p.redBg, Color.alphaBlend(p.red.withValues(alpha: 0.10), p.redBg), p.red),
    };

    final effectiveFg = enabled ? widget.foregroundColor ?? fg : p.text3;
    final h = widget.compact ? 30.0 : 38.0;
    final fs = widget.compact ? 12.5 : 13.5;

    return FerryHover(
      cursor: enabled ? SystemMouseCursors.click : SystemMouseCursors.basic,
      onTap: widget.onTap,
      focusRadius: widget.compact ? 9 : 11,
      focusColor: widget.style == FerryButtonStyle.primary ? p.onAccent : p.accent,
      builder: (context, hover) => AnimatedContainer(
        duration: FerryThemeFrame.inkDuration(context, 120),
        height: h,
        padding: EdgeInsets.symmetric(horizontal: widget.compact ? 11 : 16),
        decoration: BoxDecoration(
          color: !enabled ? (widget.style == FerryButtonStyle.ghost ? p.fill.withValues(alpha: 0) : p.fill) : (hover ? bgHover : bg),
          borderRadius: BorderRadius.circular(widget.compact ? 9 : 11),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            if (widget.icon != null) ...[
              Icon(widget.icon, size: widget.compact ? 15 : 17, color: effectiveFg),
              const SizedBox(width: 6),
            ],
            Flexible(
              child: Text(
                widget.label,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(fontSize: fs, fontWeight: FontWeight.w600, color: effectiveFg),
              ),
            ),
            if (widget.trailingChevron) ...[
              const SizedBox(width: 2),
              Icon(Icons.chevron_right_rounded, size: widget.compact ? 16 : 18, color: effectiveFg),
            ],
          ],
        ),
      ),
    );
  }
}

/// 小标签：Wi-Fi / 蓝牙 / 文件类型。
class FerryTag extends StatelessWidget {
  final String text;
  final Color color;
  final Color background;

  const FerryTag({required this.text, required this.color, required this.background, super.key});

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2),
      decoration: BoxDecoration(color: background, borderRadius: BorderRadius.circular(6)),
      child: Text(
        text,
        style: TextStyle(fontSize: 11, fontWeight: FontWeight.w600, color: color, height: 1.3),
      ),
    );
  }
}

/// 圆角方形图标底。
class FerryIconTile extends StatelessWidget {
  final IconData icon;
  final Color color;
  final Color background;
  final double size;

  const FerryIconTile({required this.icon, required this.color, required this.background, this.size = 38, super.key});

  @override
  Widget build(BuildContext context) {
    return Container(
      width: size,
      height: size,
      decoration: BoxDecoration(color: background, borderRadius: BorderRadius.circular(size * 0.3)),
      child: Icon(icon, size: size * 0.5, color: color),
    );
  }
}

/// 状态圆点。
class FerryDot extends StatelessWidget {
  final Color color;
  final double size;

  const FerryDot({required this.color, this.size = 7, super.key});

  @override
  Widget build(BuildContext context) {
    return Container(
      width: size,
      height: size,
      decoration: BoxDecoration(shape: BoxShape.circle, color: color),
    );
  }
}

/// 无外框的 accent 开关（不依赖当前 ColorMode，始终是 Ferry 配色）。
class FerrySwitch extends StatelessWidget {
  final bool value;
  final ValueChanged<bool>? onChanged;

  const FerrySwitch({required this.value, required this.onChanged, super.key});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Transform.scale(
      scale: 0.82,
      child: Switch(
        value: value,
        onChanged: onChanged,
        activeThumbColor: Colors.white,
        activeTrackColor: p.accent,
        inactiveThumbColor: p.isDark ? p.text2 : Colors.white,
        inactiveTrackColor: p.isDark ? p.fill : const Color(0xFFCAD6D0),
        trackOutlineColor: WidgetStateProperty.all(Colors.transparent),
        thumbIcon: WidgetStateProperty.all(null),
        materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
      ),
    );
  }
}

/// 鼠标悬停状态构建器。
class FerryHover extends StatefulWidget {
  final Widget Function(BuildContext context, bool hover) builder;
  final VoidCallback? onTap;
  final MouseCursor? cursor;

  final bool? selected;
  final double focusRadius;
  final Color? focusColor;

  const FerryHover({required this.builder, this.onTap, this.cursor, this.selected, this.focusRadius = 10, this.focusColor, super.key});

  @override
  State<FerryHover> createState() => _FerryHoverState();
}

class _FerryHoverState extends State<FerryHover> {
  bool _hover = false;
  bool _focus = false;

  @override
  Widget build(BuildContext context) {
    final action = widget.onTap;
    final content = widget.builder(context, _hover);
    final cursor = widget.cursor ?? (action != null ? SystemMouseCursors.click : MouseCursor.defer);
    if (action == null) {
      return MouseRegion(
        cursor: cursor,
        onEnter: (_) => setState(() => _hover = true),
        onExit: (_) => setState(() => _hover = false),
        child: content,
      );
    }
    // A focus outline stays inside the target. The parent owns the only selected fill.
    return Semantics(
      button: true,
      selected: widget.selected,
      child: FocusableActionDetector(
        mouseCursor: cursor,
        onShowHoverHighlight: (value) => setState(() => _hover = value),
        onShowFocusHighlight: (value) {
          setState(() => _focus = value);
          if (!value) return;
          // Tab may wrap from the last control back to an off-screen first
          // row. Reveal only the final focus, also after rapid key presses.
          WidgetsBinding.instance.addPostFrameCallback((_) {
            if (mounted && _focus) context.findRenderObject()?.showOnScreen();
          });
        },
        shortcuts: const {
          SingleActivator(LogicalKeyboardKey.enter, includeRepeats: false): ActivateIntent(),
          SingleActivator(LogicalKeyboardKey.numpadEnter, includeRepeats: false): ActivateIntent(),
          SingleActivator(LogicalKeyboardKey.space, includeRepeats: false): ActivateIntent(),
        },
        actions: {
          ActivateIntent: CallbackAction<ActivateIntent>(
            onInvoke: (_) {
              action();
              return null;
            },
          ),
        },
        child: GestureDetector(
          behavior: HitTestBehavior.opaque,
          onTap: action,
          child: DecoratedBox(
            position: DecorationPosition.foreground,
            decoration: _focus
                ? BoxDecoration(
                    border: Border.all(color: widget.focusColor ?? FerryPalette.ofContext(context).accent, width: 1.5),
                    borderRadius: BorderRadius.circular(widget.focusRadius),
                  )
                : const BoxDecoration(),
            child: content,
          ),
        ),
      ),
    );
  }
}

/// 通用「单一滑动指示块」分段切换组件。
///
/// 底层只有一块实色滑块，通过测量选中项的真实位置和宽度平滑滑行，
/// 彻底避免各选项分别 `AnimatedContainer` 淡入淡出造成的双框重影或透明黑闪烁。
class FerrySlidingSegmented<T> extends StatefulWidget {
  final List<T> values;
  final T value;
  final ValueChanged<T> onChanged;
  final Widget Function(BuildContext context, T item, bool selected, bool hover) itemBuilder;
  final Color? trackColor;
  final Color? pillColor;

  /// Optional contrasting ink clipped to a solid, moving pill.
  final Color? pillInk;
  final double trackRadius;
  final double pillRadius;
  final EdgeInsetsGeometry padding;
  final BoxBorder? trackBorder;
  final List<BoxShadow>? pillShadow;
  final Duration duration;

  const FerrySlidingSegmented({
    required this.values,
    required this.value,
    required this.onChanged,
    required this.itemBuilder,
    this.trackColor,
    this.pillColor,
    this.pillInk,
    this.trackRadius = 11,
    this.pillRadius = 8,
    this.padding = const EdgeInsets.all(3),
    this.trackBorder,
    this.pillShadow,
    this.duration = const Duration(milliseconds: 210),
    super.key,
  });

  @override
  State<FerrySlidingSegmented<T>> createState() => _FerrySlidingSegmentedState<T>();
}

class _FerrySlidingSegmentedState<T> extends State<FerrySlidingSegmented<T>> {
  final GlobalKey _stackKey = GlobalKey();
  late List<GlobalKey> _itemKeys;
  int _measuredIndex = -1;
  double? _pillLeft;
  double? _pillWidth;
  double? _pillHeight;
  bool _animate = false;
  bool _measureScheduled = false;

  @override
  void initState() {
    super.initState();
    _itemKeys = List.generate(widget.values.length, (_) => GlobalKey());
    _scheduleMeasure();
  }

  @override
  void didUpdateWidget(covariant FerrySlidingSegmented<T> oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.values.length != widget.values.length) {
      _itemKeys = List.generate(widget.values.length, (_) => GlobalKey());
      _pillLeft = null;
      _animate = false;
    }
    _scheduleMeasure();
  }

  void _scheduleMeasure() {
    if (_measureScheduled) return;
    _measureScheduled = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _measureScheduled = false;
      if (!mounted) return;
      _measureSelected();
    });
  }

  void _measureSelected() {
    final idx = widget.values.indexOf(widget.value);
    if (idx < 0 || idx >= _itemKeys.length) return;
    final stackBox = _stackKey.currentContext?.findRenderObject() as RenderBox?;
    final itemBox = _itemKeys[idx].currentContext?.findRenderObject() as RenderBox?;
    if (stackBox == null || itemBox == null || !stackBox.hasSize || !itemBox.hasSize) return;

    final offset = itemBox.localToGlobal(Offset.zero, ancestor: stackBox);
    final nextLeft = offset.dx;
    final nextWidth = itemBox.size.width;
    final nextHeight = itemBox.size.height;

    final changed =
        _pillLeft == null || (_pillLeft! - nextLeft).abs() > 0.5 || (_pillWidth! - nextWidth).abs() > 0.5 || (_pillHeight! - nextHeight).abs() > 0.5;
    if (!changed) return;

    final wasNull = _pillLeft == null;
    setState(() {
      _measuredIndex = idx;
      _pillLeft = nextLeft;
      _pillWidth = nextWidth;
      _pillHeight = nextHeight;
      // 首次布局直接贴合就位，之后切换才开启滑行动画，避免进页从左侧飞入。
      _animate = !wasNull;
    });
  }

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final pillColor = widget.pillColor ?? p.card;
    final reduced = MediaQuery.disableAnimationsOf(context);
    // Reduced motion must also cover the frame before the post-layout measure.
    final inline = _pillLeft == null || (reduced && _measuredIndex != widget.values.indexOf(widget.value));
    final shadow = widget.pillShadow ?? (!p.isDark ? const [BoxShadow(color: Color(0x14142E24), blurRadius: 4, offset: Offset(0, 1))] : null);

    // 计数或文案动态变化导致宽度改变时，下一帧同步滑块尺寸。
    _scheduleMeasure();

    final decoration = BoxDecoration(
      color: pillColor,
      borderRadius: BorderRadius.circular(widget.pillRadius),
      boxShadow: shadow,
    );
    final ink = widget.pillInk;
    final labels = Row(
      mainAxisSize: MainAxisSize.min,
      children: List.generate(widget.values.length, (i) {
        final item = widget.values[i];
        final selected = item == widget.value;
        return KeyedSubtree(
          key: _itemKeys[i],
          child: FerryHover(
            selected: selected,
            focusRadius: widget.pillRadius,
            onTap: () => widget.onChanged(item),
            builder: (context, hover) {
              final content = widget.itemBuilder(context, item, selected, hover);
              if (!inline || !selected) return content;
              return DecoratedBox(
                decoration: decoration,
                child: ink == null ? content : ColorFiltered(colorFilter: ColorFilter.mode(ink, BlendMode.srcIn), child: content),
              );
            },
          ),
        );
      }),
    );
    final duration = _animate && !reduced ? widget.duration : Duration.zero;
    final target = inline ? null : Rect.fromLTWH(_pillLeft!, 0, _pillWidth!, _pillHeight!);
    final pill = IgnorePointer(child: DecoratedBox(decoration: decoration));
    return Container(
      padding: widget.padding,
      decoration: BoxDecoration(
        color: widget.trackColor ?? p.fill,
        borderRadius: BorderRadius.circular(widget.trackRadius),
        border: widget.trackBorder,
      ),
      child: ink != null && target != null
          // A solid accent pill needs its foreground to follow the exact same
          // edge. One text layer and a hard stop avoid a pale mid-transition.
          ? TweenAnimationBuilder<Rect?>(
              tween: RectTween(begin: target, end: target),
              duration: duration,
              curve: Curves.easeOutCubic,
              child: labels,
              builder: (context, value, child) {
                final rect = value!;
                final clear = ink.withValues(alpha: 0);
                return Stack(
                  key: _stackKey,
                  children: [
                    Positioned.fromRect(rect: rect, child: pill),
                    ShaderMask(
                      blendMode: BlendMode.srcATop,
                      shaderCallback: (bounds) => LinearGradient(
                        colors: [clear, ink, ink, clear],
                        stops: const [0, 0, 1, 1],
                      ).createShader(rect),
                      child: child,
                    ),
                  ],
                );
              },
            )
          : Stack(
              key: _stackKey,
              children: [
                if (target != null)
                  AnimatedPositioned.fromRect(
                    duration: duration,
                    curve: Curves.easeOutCubic,
                    rect: target,
                    child: pill,
                  ),
                labels,
              ],
            ),
    );
  }
}

/// 分段控件（设置页「通用 | 接收 | 网络与高级」、外观亮暗模式等）。
class FerrySegmented<T> extends StatelessWidget {
  final List<(T, String)> segments;
  final T value;
  final ValueChanged<T> onChanged;

  const FerrySegmented({required this.segments, required this.value, required this.onChanged, super.key});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    final labels = {for (final s in segments) s.$1: s.$2};
    return FerrySlidingSegmented<T>(
      values: segments.map((s) => s.$1).toList(),
      value: value,
      onChanged: onChanged,
      itemBuilder: (context, item, selected, hover) => Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 7),
        child: AnimatedDefaultTextStyle(
          duration: FerryThemeFrame.inkDuration(context, 180),
          curve: Curves.easeOutCubic,
          style: TextStyle(
            fontFamily: Theme.of(context).textTheme.bodyMedium?.fontFamily,
            fontSize: 13,
            fontWeight: selected ? FontWeight.w700 : FontWeight.w500,
            color: selected ? p.text : (hover ? p.text : p.text2),
          ),
          child: Text(labels[item] ?? ''),
        ),
      ),
    );
  }
}

/// 设置行：标签 + 说明 + 右侧控件。
class FerrySettingRow extends StatelessWidget {
  final String label;
  final String? description;
  final Color? descriptionColor;
  final Widget trailing;
  final bool divider;

  const FerrySettingRow({required this.label, required this.trailing, this.description, this.descriptionColor, this.divider = true, super.key});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Container(
      constraints: const BoxConstraints(minHeight: 52),
      decoration: BoxDecoration(
        border: divider ? Border(bottom: BorderSide(color: p.border)) : null,
      ),
      padding: const EdgeInsets.symmetric(vertical: 8),
      child: Row(
        children: [
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisSize: MainAxisSize.min,
              children: [
                Text(
                  label,
                  style: TextStyle(fontSize: 13.5, color: p.text, fontWeight: FontWeight.w500),
                ),
                if (description != null) ...[
                  const SizedBox(height: 2),
                  Text(description!, style: TextStyle(fontSize: 11.5, color: descriptionColor ?? p.text3)),
                ],
              ],
            ),
          ),
          const SizedBox(width: 16),
          trailing,
        ],
      ),
    );
  }
}

/// 开关设置行。
class FerrySwitchRow extends StatelessWidget {
  final String label;
  final String? description;
  final Color? descriptionColor;
  final bool value;
  final ValueChanged<bool>? onChanged;
  final bool divider;

  const FerrySwitchRow({
    required this.label,
    required this.value,
    required this.onChanged,
    this.description,
    this.descriptionColor,
    this.divider = true,
    super.key,
  });

  @override
  Widget build(BuildContext context) {
    return FerrySettingRow(
      label: label,
      description: description,
      descriptionColor: descriptionColor,
      divider: divider,
      trailing: FerrySwitch(value: value, onChanged: onChanged),
    );
  }
}

/// 文件类型 → 图标。
IconData ferryFileIcon(FileType type) {
  return switch (type) {
    FileType.image => Icons.image_outlined,
    FileType.video => Icons.movie_outlined,
    FileType.pdf => Icons.picture_as_pdf_outlined,
    FileType.text => Icons.notes_rounded,
    FileType.apk => Icons.android_rounded,
    FileType.other => Icons.insert_drive_file_outlined,
  };
}

/// 文件类型 → 中文标签。
String ferryFileLabel(FileType type) {
  return switch (type) {
    FileType.image => '图片',
    FileType.video => '视频',
    FileType.pdf => '文档',
    FileType.text => '文本',
    FileType.apk => '应用',
    FileType.other => '文件',
  };
}

/// 字节数 → 人类可读。
String ferryBytes(num bytes) {
  if (bytes < 1024) return '${bytes.toInt()} B';
  const units = ['KB', 'MB', 'GB', 'TB'];
  var v = bytes / 1024;
  var i = 0;
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024;
    i++;
  }
  return '${v.toStringAsFixed(v >= 100 ? 0 : 1)} ${units[i]}';
}
