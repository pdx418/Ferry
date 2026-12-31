// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:localsend_app/gen/strings.g.dart';
import 'package:localsend_app/model/persistence/color_mode.dart';
import 'package:localsend_app/provider/device_info_provider.dart';
import 'package:localsend_app/util/native/platform_check.dart';
import 'package:localsend_app/util/ui/dynamic_colors.dart';
import 'package:refena_flutter/refena_flutter.dart';
import 'package:yaru/yaru.dart' as yaru;

final _borderRadius = BorderRadius.circular(5);

/// An opaque backing keeps the previous route out of every visible frame,
/// including the exposed edge of the incoming page and a pop mid-animation.
class _FerryPageTransitions extends PageTransitionsBuilder {
  const _FerryPageTransitions();

  @override
  Duration get transitionDuration => const Duration(milliseconds: 220);

  @override
  Widget buildTransitions<T>(
    PageRoute<T> route,
    BuildContext context,
    Animation<double> animation,
    Animation<double> secondaryAnimation,
    Widget child,
  ) {
    final offset = MediaQuery.disableAnimationsOf(context)
        ? const AlwaysStoppedAnimation(Offset.zero)
        : Tween<Offset>(begin: const Offset(0, 0.02), end: Offset.zero).chain(CurveTween(curve: Curves.easeOutCubic)).animate(animation);
    return ColoredBox(
      color: Theme.of(context).scaffoldBackgroundColor,
      child: ClipRect(
        child: SlideTransition(position: offset, child: child),
      ),
    );
  }
}

/// Button hovers and selected text normally animate within a palette. On a
/// palette change all ink and fill must switch with the scaffold, including
/// controls already halfway through a hover. Keep focus, input and scroll state.
class FerryThemeFrame extends StatefulWidget {
  const FerryThemeFrame({required this.child, super.key});
  final Widget child;

  static Duration inkDuration(BuildContext context, int milliseconds) {
    final frame = context.dependOnInheritedWidgetOfExactType<_PaletteChange>();
    return frame?.changing == true || MediaQuery.disableAnimationsOf(context) ? Duration.zero : Duration(milliseconds: milliseconds);
  }

  @override
  State<FerryThemeFrame> createState() => _FerryThemeFrameState();
}

class _FerryThemeFrameState extends State<FerryThemeFrame> {
  ColorScheme? _previous;
  bool _changing = false;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final scheme = Theme.of(context).colorScheme;
    if (scheme == _previous) return;
    if (!kIsWeb && defaultTargetPlatform == TargetPlatform.windows && scheme.brightness != _previous?.brightness) {
      unawaited(_setCaption(scheme.brightness));
    }
    if (_previous != null && !_changing) {
      _changing = true;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) setState(() => _changing = false);
      });
    }
    _previous = scheme;
  }

  Future<void> _setCaption(Brightness brightness) async {
    try {
      await const MethodChannel('ferry/windowAppearance').invokeMethod<void>('setDark', brightness == Brightness.dark);
    } on MissingPluginException {
      // Other embedders can use the same shell without a native title bar.
    } on PlatformException {
      // A native frame is optional. Content always follows the app preference.
    }
  }

  @override
  Widget build(BuildContext context) => _PaletteChange(changing: _changing, child: widget.child);
}

class _PaletteChange extends InheritedWidget {
  const _PaletteChange({required this.changing, required super.child});
  final bool changing;

  @override
  bool updateShouldNotify(_PaletteChange oldWidget) => changing != oldWidget.changing;
}

// ---------------------------------------------------------------------------
// Ferry v0.7「森林鼠尾草 · Forest Sage」
//
// 和安卓端共用一套色值。ColorScheme 只是给 Material 组件（对话框、输入框、
// 菜单）兜底；Ferry 自己的组件一律从 [FerryPalette] 取语义色。
// ---------------------------------------------------------------------------

/// Forest Sage 色板。侧边栏、卡片、状态点、标签等自定义组件用。
class FerryPalette {
  final bool isDark;
  final Color bg;
  final Color sidebar;
  final Color card;
  final Color fill;
  final Color accent;
  final Color accentHover;
  Color get onAccent => isDark ? bg : Colors.white;
  final Color accentSoft;
  final Color onAccentSoft;
  final Color text;
  final Color text2;
  final Color text3;
  final Color green;
  final Color greenBg;
  final Color blue;
  final Color blueBg;
  final Color red;
  final Color redBg;
  final Color border;

  const FerryPalette({
    required this.isDark,
    required this.bg,
    required this.sidebar,
    required this.card,
    required this.fill,
    required this.accent,
    required this.accentHover,
    required this.accentSoft,
    required this.onAccentSoft,
    required this.text,
    required this.text2,
    required this.text3,
    required this.green,
    required this.greenBg,
    required this.blue,
    required this.blueBg,
    required this.red,
    required this.redBg,
    required this.border,
  });

  static const light = FerryPalette(
    isDark: false,
    bg: Color(0xFFF2F5F3),
    sidebar: Color(0xFFEBF0ED),
    card: Color(0xFFFCFDFC),
    fill: Color(0xFFE8EFEA),
    accent: Color(0xFF1D6A52),
    accentHover: Color(0xFF165541),
    accentSoft: Color(0xFFDCECE4),
    onAccentSoft: Color(0xFF155641),
    text: Color(0xFF132820),
    text2: Color(0xFF4A6359),
    text3: Color(0xFF546E62),
    green: Color(0xFF1FA36E),
    greenBg: Color(0xFFDEF4E9),
    blue: Color(0xFF2C6E91),
    blueBg: Color(0xFFE1EFF6),
    red: Color(0xFFC94A4A),
    redBg: Color(0xFFFBEAEA),
    border: Color(0x16142E24),
  );

  static const dark = FerryPalette(
    isDark: true,
    bg: Color(0xFF111715),
    sidebar: Color(0xFF151C19),
    card: Color(0xFF1A2320),
    fill: Color(0xFF222E2A),
    accent: Color(0xFF38A881),
    accentHover: Color(0xFF45B88F),
    accentSoft: Color(0x2938A881),
    onAccentSoft: Color(0xFF6AD2AD),
    text: Color(0xFFEDF4F0),
    text2: Color(0xFF9BB1A7),
    text3: Color(0xFF90A79D),
    green: Color(0xFF34D399),
    greenBg: Color(0x2934D399),
    blue: Color(0xFF60A5FA),
    blueBg: Color(0x2960A5FA),
    red: Color(0xFFF87171),
    redBg: Color(0x29F87171),
    border: Color(0x1AFFFFFF),
  );

  static FerryPalette of(Brightness brightness) => brightness == Brightness.light ? light : dark;

  /// 从 context 取当前主题对应的色板。
  static FerryPalette ofContext(BuildContext context) => of(Theme.of(context).brightness);
}

ThemeData getTheme(ColorMode colorMode, Color customColor, Brightness brightness, DynamicColors? dynamicColors) {
  if (colorMode == ColorMode.yaru) {
    return _getYaruTheme(brightness);
  }

  final colorScheme = _determineColorScheme(colorMode, customColor, brightness, dynamicColors);

  final lightInputBorder = OutlineInputBorder(
    borderSide: BorderSide(color: colorScheme.secondaryContainer),
    borderRadius: _borderRadius,
  );

  final darkInputBorder = OutlineInputBorder(
    borderSide: BorderSide(color: colorScheme.secondaryContainer),
    borderRadius: _borderRadius,
  );

  // https://github.com/localsend/localsend/issues/52
  final String? fontFamily;
  if (checkPlatform([TargetPlatform.windows])) {
    fontFamily = switch (LocaleSettings.currentLocale) {
      AppLocale.ja => 'Yu Gothic UI',
      AppLocale.ko => 'Malgun Gothic',
      AppLocale.zhCn => 'Microsoft YaHei UI',
      AppLocale.zhHk || AppLocale.zhTw => 'Microsoft JhengHei UI',
      _ => 'Segoe UI Variable Display',
    };
  } else if (checkPlatform([TargetPlatform.linux])) {
    fontFamily = switch (LocaleSettings.currentLocale) {
      AppLocale.ja => 'Noto Sans CJK JP',
      AppLocale.ko => 'Noto Sans CJK KR',
      AppLocale.zhCn => 'Noto Sans CJK SC',
      AppLocale.zhHk || AppLocale.zhTw => 'Noto Sans CJK TC',
      _ => 'Noto Sans',
    };
  } else {
    fontFamily = null;
  }

  final palette = FerryPalette.of(brightness);
  final isFerry = colorMode == ColorMode.localsend;

  return ThemeData(
    colorScheme: colorScheme,
    useMaterial3: true,
    pageTransitionsTheme: PageTransitionsTheme(
      builders: {
        ...const PageTransitionsTheme().builders,
        TargetPlatform.windows: const _FerryPageTransitions(),
      },
    ),
    // Ferry patch (v0.6): 桌面端紧凑密度。
    visualDensity: VisualDensity.compact,
    // Ferry patch (v0.7): Forest Sage —— 页面底色 bg，卡片 card。
    scaffoldBackgroundColor: isFerry ? palette.bg : null,
    // Ferry patch (v0.7): 卡片统一风格 —— 圆角 16、无阴影、1px 细边框。
    cardTheme: CardThemeData(
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(16),
        side: BorderSide(color: colorScheme.outlineVariant),
      ),
      color: colorScheme.surfaceContainerLowest,
      surfaceTintColor: Colors.transparent,
      clipBehavior: Clip.antiAlias,
    ),
    dialogTheme: DialogThemeData(
      backgroundColor: isFerry ? palette.card : null,
      surfaceTintColor: Colors.transparent,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(18)),
    ),
    popupMenuTheme: PopupMenuThemeData(
      color: isFerry ? palette.card : null,
      surfaceTintColor: Colors.transparent,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
    ),
    // Ferry patch (v0.7): 开关去掉外框，开启 = accent 轨道 + 白色圆点。
    switchTheme: SwitchThemeData(
      thumbColor: WidgetStateProperty.resolveWith((s) => s.contains(WidgetState.selected) ? Colors.white : colorScheme.outline),
      trackColor: WidgetStateProperty.resolveWith(
        (s) => s.contains(WidgetState.selected) ? colorScheme.primary : colorScheme.surfaceContainerHighest,
      ),
      trackOutlineColor: WidgetStateProperty.resolveWith((s) => s.contains(WidgetState.selected) ? Colors.transparent : colorScheme.outlineVariant),
    ),
    snackBarTheme: const SnackBarThemeData(behavior: SnackBarBehavior.floating),
    dividerTheme: DividerThemeData(color: colorScheme.outlineVariant),
    navigationBarTheme: colorScheme.brightness == Brightness.dark
        ? NavigationBarThemeData(
            iconTheme: WidgetStateProperty.all(const IconThemeData(color: Colors.white)),
          )
        : null,
    inputDecorationTheme: InputDecorationTheme(
      filled: true,
      fillColor: colorScheme.secondaryContainer,
      border: colorScheme.brightness == Brightness.light ? lightInputBorder : darkInputBorder,
      focusedBorder: colorScheme.brightness == Brightness.light ? lightInputBorder : darkInputBorder,
      enabledBorder: colorScheme.brightness == Brightness.light ? lightInputBorder : darkInputBorder,
      contentPadding: const EdgeInsets.symmetric(vertical: 0, horizontal: 10),
    ),
    elevatedButtonTheme: ElevatedButtonThemeData(
      style: ElevatedButton.styleFrom(
        foregroundColor: colorScheme.brightness == Brightness.dark ? Colors.white : null,
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
      ),
    ),
    textButtonTheme: TextButtonThemeData(
      style: TextButton.styleFrom(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
      ),
    ),
    fontFamily: fontFamily,
  );
}

Future<void> updateSystemOverlayStyle(BuildContext context) async {
  final brightness = Theme.of(context).brightness;
  await updateSystemOverlayStyleWithBrightness(brightness);
}

Future<void> updateSystemOverlayStyleWithBrightness(Brightness brightness) async {
  if (checkPlatform([TargetPlatform.android])) {
    // See https://github.com/flutter/flutter/issues/90098
    final darkMode = brightness == Brightness.dark;
    final androidSdkInt = RefenaScope.defaultRef.read(deviceInfoProvider).androidSdkInt ?? 0;
    final bool edgeToEdge = androidSdkInt >= 29;

    SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge); // ignore: unawaited_futures

    SystemChrome.setSystemUIOverlayStyle(
      SystemUiOverlayStyle(
        statusBarColor: Colors.transparent,
        statusBarIconBrightness: brightness == Brightness.light ? Brightness.dark : Brightness.light,
        systemNavigationBarColor: edgeToEdge ? Colors.transparent : (darkMode ? Colors.black : Colors.white),
        systemNavigationBarContrastEnforced: false,
        systemNavigationBarIconBrightness: darkMode ? Brightness.light : Brightness.dark,
      ),
    );
  } else {
    SystemChrome.setSystemUIOverlayStyle(
      SystemUiOverlayStyle(
        statusBarBrightness: brightness, // iOS
        statusBarColor: Colors.transparent, // Not relevant to this issue
      ),
    );
  }
}

extension ThemeDataExt on ThemeData {
  /// This is the actual [cardColor] being used.
  Color get cardColorWithElevation {
    return ElevationOverlay.applySurfaceTint(cardColor, colorScheme.surfaceTint, 1);
  }
}

extension ColorSchemeExt on ColorScheme {
  Color get warning {
    return Colors.orange;
  }

  Color? get secondaryContainerIfDark {
    return brightness == Brightness.dark ? secondaryContainer : null;
  }

  Color? get onSecondaryContainerIfDark {
    return brightness == Brightness.dark ? onSecondaryContainer : null;
  }
}

extension InputDecorationThemeExt on InputDecorationThemeData {
  BorderRadius get borderRadius => _borderRadius;
}

/// Forest Sage（ColorMode.localsend / Ferry 主题）的 ColorScheme。
///
/// 用 fromSeed 打底拿到完整派生槽位，再把会被看到的槽位钉成规范色，
/// 免得 Material 组件（对话框、菜单、输入框）冒出默认的薰衣草紫。
ColorScheme _ferryColorScheme(Brightness brightness) {
  final p = FerryPalette.of(brightness);
  return ColorScheme.fromSeed(
    seedColor: p.accent,
    brightness: brightness,
  ).copyWith(
    primary: p.accent,
    onPrimary: p.onAccent,
    primaryContainer: p.accentSoft,
    onPrimaryContainer: p.onAccentSoft,
    secondary: p.accent,
    onSecondary: p.onAccent,
    secondaryContainer: p.fill,
    onSecondaryContainer: p.text,
    tertiary: p.blue,
    error: p.red,
    errorContainer: p.redBg,
    onErrorContainer: p.red,
    surface: p.card,
    onSurface: p.text,
    onSurfaceVariant: p.text2,
    outline: p.text3,
    outlineVariant: p.border,
    surfaceTint: Colors.transparent,
    surfaceContainerLowest: p.card,
    surfaceContainerLow: p.bg,
    surfaceContainer: p.card,
    surfaceContainerHigh: p.card,
    surfaceContainerHighest: p.fill,
  );
}

ColorScheme _determineColorScheme(ColorMode mode, Color customColor, Brightness brightness, DynamicColors? dynamicColors) {
  // Ferry patch (v0.7): Ferry 主题 = Forest Sage 规范色。
  final defaultColorScheme = _ferryColorScheme(brightness);

  final colorScheme = switch (mode) {
    ColorMode.system => brightness == Brightness.light ? dynamicColors?.light : dynamicColors?.dark,
    // ColorMode.localsend 在 Ferry 里就是「Ferry 官方主题」= Forest Sage
    ColorMode.localsend => null,
    ColorMode.oled => _ferryColorScheme(Brightness.dark).copyWith(
      surface: Colors.black,
      surfaceContainerLowest: Colors.black,
      surfaceContainerLow: Colors.black,
      surfaceContainer: const Color(0xFF121212),
      surfaceContainerHigh: const Color(0xFF1E1E1E),
    ),
    ColorMode.yaru => throw 'Should reach here',
    ColorMode.custom => ColorScheme.fromSeed(
      seedColor: customColor,
      brightness: brightness,
    ),
  };

  return colorScheme ?? defaultColorScheme;
}

ThemeData _getYaruTheme(Brightness brightness) {
  final baseTheme = brightness == Brightness.light ? yaru.yaruLight : yaru.yaruDark;
  final colorScheme = baseTheme.colorScheme;

  final lightInputBorder = OutlineInputBorder(
    borderSide: BorderSide(color: colorScheme.secondaryContainer),
    borderRadius: _borderRadius,
  );

  final darkInputBorder = OutlineInputBorder(
    borderSide: BorderSide(color: colorScheme.secondaryContainer),
    borderRadius: _borderRadius,
  );

  InputDecorationThemeData;

  return baseTheme.copyWith(
    // same density on all platforms so desktop matches mobile (defaults to compact on desktop)
    visualDensity: VisualDensity.standard,
    navigationBarTheme: colorScheme.brightness == Brightness.dark
        ? NavigationBarThemeData(
            iconTheme: WidgetStateProperty.all(const IconThemeData(color: Colors.white)),
          )
        : null,
    inputDecorationTheme: InputDecorationTheme(
      filled: true,
      fillColor: colorScheme.secondaryContainer,
      border: colorScheme.brightness == Brightness.light ? lightInputBorder : darkInputBorder,
      focusedBorder: colorScheme.brightness == Brightness.light ? lightInputBorder : darkInputBorder,
      enabledBorder: colorScheme.brightness == Brightness.light ? lightInputBorder : darkInputBorder,
      contentPadding: const EdgeInsets.symmetric(vertical: 0, horizontal: 10),
    ),
    elevatedButtonTheme: ElevatedButtonThemeData(
      style: ElevatedButton.styleFrom(
        foregroundColor: colorScheme.brightness == Brightness.dark ? Colors.white : null,
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
      ),
    ),
    textButtonTheme: TextButtonThemeData(
      style: TextButton.styleFrom(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
      ),
    ),
  );
}
