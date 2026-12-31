import 'package:flutter/material.dart';
import 'package:localsend_app/config/theme.dart';

/// Keep padding inside the interactive surface, including the ends of the group.
class FerryLinkGroup extends StatelessWidget {
  final String title;
  final List<Widget> rows;
  const FerryLinkGroup(this.title, this.rows, {super.key});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return Padding(
      padding: const EdgeInsets.only(bottom: 16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (title.isNotEmpty)
            Padding(
              padding: const EdgeInsets.only(left: 4, bottom: 9),
              child: Text(
                title,
                style: TextStyle(color: p.text2, fontWeight: FontWeight.w700, fontSize: 14),
              ),
            ),
          Material(
            clipBehavior: Clip.antiAlias,
            color: p.card,
            surfaceTintColor: Colors.transparent,
            shape: RoundedRectangleBorder(
              side: BorderSide(color: p.border),
              borderRadius: BorderRadius.circular(18),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                for (int i = 0; i < rows.length; i++) ...[
                  if (i != 0) Divider(height: 1, thickness: 1, color: p.border, indent: 20, endIndent: 20),
                  rows[i],
                ],
              ],
            ),
          ),
        ],
      ),
    );
  }
}

class FerrySettingLink extends StatelessWidget {
  final IconData icon;
  final String title;
  final String hint;
  final String? value;
  final VoidCallback? onTap;
  const FerrySettingLink(this.icon, this.title, this.hint, this.onTap, {this.value, super.key});

  @override
  Widget build(BuildContext context) {
    final p = FerryPalette.ofContext(context);
    return InkWell(
      onTap: onTap,
      splashFactory: NoSplash.splashFactory,
      hoverColor: p.text.withValues(alpha: p.isDark ? .09 : .045),
      highlightColor: p.text.withValues(alpha: p.isDark ? .13 : .09),
      focusColor: p.accent.withValues(alpha: .16),
      child: ConstrainedBox(
        constraints: const BoxConstraints(minHeight: 70),
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 13),
          child: Row(
            children: [
              Container(
                width: 36,
                height: 36,
                decoration: BoxDecoration(color: p.accentSoft, borderRadius: BorderRadius.circular(11)),
                child: Icon(icon, size: 19, color: p.onAccentSoft),
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Text(
                      title,
                      style: TextStyle(fontSize: 14.5, fontWeight: FontWeight.w700, color: p.text),
                    ),
                    if (hint.isNotEmpty) Text(hint, style: TextStyle(fontSize: 12.5, height: 1.5, color: p.text2)),
                  ],
                ),
              ),
              if (value != null)
                Padding(
                  padding: const EdgeInsets.only(left: 8),
                  child: Text(value!, style: TextStyle(fontSize: 13, color: p.text2)),
                ),
              const SizedBox(width: 5),
              Icon(Icons.chevron_right_rounded, size: 17, color: p.text2),
            ],
          ),
        ),
      ),
    );
  }
}
