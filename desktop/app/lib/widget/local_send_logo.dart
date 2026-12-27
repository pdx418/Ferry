// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
import 'package:flutter/material.dart';
import 'package:localsend_app/gen/assets.gen.dart';

class LocalSendLogo extends StatelessWidget {
  final bool withText;

  const LocalSendLogo({required this.withText});

  @override
  Widget build(BuildContext context) {
    // 保留纸船图标的原始配色，矢量源文件见 assets/icon/ferry_icon.svg。
    final logo = ClipRRect(
      borderRadius: BorderRadius.circular(24),
      child: Assets.img.logo512.image(
        width: 200,
        height: 200,
        fit: BoxFit.contain,
      ),
    );

    if (withText) {
      return Column(
        children: [
          logo,
          // Ferry patch: hardcoded wordmark, was 'LocalSend'.
          const Text(
            'Ferry',
            style: TextStyle(fontSize: 36, fontWeight: FontWeight.bold),
            textAlign: TextAlign.center,
          ),
        ],
      );
    } else {
      return logo;
    }
  }
}
