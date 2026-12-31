/// 远程授权、配对和带解密密钥的临时链接不参与自动同步或本机明文缓存。
final _privateFerryText = RegExp(
  r'(?:cfut_|cfat_)[A-Za-z0-9_-]+|ferry://join(?:[/?#]|\s|$)|/s/[A-Za-z0-9_-]{22}#[A-Za-z0-9_-]+',
  caseSensitive: false,
);

bool hasPrivateFerryText(String value) => _privateFerryText.hasMatch(value);

/// 仅拦截后台动作。用户在授权页主动粘贴、复制邀请码和分享链接不经过这个入口。
/// 使用代次挡住等待图片读取或历史落盘期间穿过向导边界的旧回调。
class ClipboardPrivacy {
  static int _screens = 0;
  static int _generation = 0;

  static bool get paused => _screens > 0;
  static int get generation => _generation;

  static void Function() pause() {
    _screens++;
    _generation++;
    var active = true;
    return () {
      if (!active) return;
      active = false;
      _screens--;
      _generation++;
    };
  }

  static bool canSync(int start, String text) => !paused && start == _generation && !hasPrivateFerryText(text);
}
