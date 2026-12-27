import 'package:flutter/material.dart';
import 'package:localsend_app/gen/strings.g.dart';
import 'package:localsend_app/provider/bt_provider.dart';
import 'package:localsend_app/provider/settings_provider.dart';
import 'package:localsend_isolates/rust/api/bt.dart' as rust_bt;
import 'package:refena_flutter/refena_flutter.dart';

/// 蓝牙接收确认框。
///
/// # 为什么单独拿出来
///
/// 原来这个弹窗逻辑写在 `BluetoothTab` 的 State 里。但 `HomePage` 用
/// `PageView`，**切到别的 Tab 时 BluetoothTab 会被销毁重建** ——
/// 于是「点完蓝牙连接 → 切到发送页 → 手机发文件过来」时：
///
/// - `onOffer` 回调指向那个已经被 dispose 的 State
/// - `mounted` 为 false，`showDialog` 直接返回
/// - 用户什么都看不到，手机那边一直转圈等确认
///
/// 现在由常驻的 `HomePage` 注册这个回调（见 `home_page.dart` 的 initState），
/// 只有 `HomePage` 自己被销毁时才失效 —— 那基本等于程序退出。
///
/// 注意这里用**传入的 context**，不用 State 的 context，
/// 免得又依赖某个会消失的 State。
Future<void> showBtOfferDialog(
  BuildContext context,
  Ref ref,
  rust_bt.RsBtOffer offer,
) async {
  final ctrl = ref.notifier(btControllerProvider);

  final accepted = await showDialog<bool>(
    context: context,
    barrierDismissible: false,
    builder: (ctx) => AlertDialog(
      title: Text('${offer.alias} 想给你发 ${offer.fileCount} 个文件'),
      content: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text('共 ${humanSize(offer.totalBytes)}'),
          const SizedBox(height: 12),
          ...offer.files.take(10).map(
                (f) => Padding(
                  padding: const EdgeInsets.only(bottom: 4),
                  child: Text(
                    '${f.name}  (${humanSize(f.size)})',
                    style: const TextStyle(fontSize: 13),
                  ),
                ),
              ),
          if (offer.files.length > 10)
            Text(
              '… 还有 ${offer.files.length - 10} 个',
              style: const TextStyle(fontSize: 13, color: Colors.grey),
            ),
        ],
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(ctx).pop(false),
          child: Text(t.general.decline),
        ),
        FilledButton(
          onPressed: () => Navigator.of(ctx).pop(true),
          child: Text(t.general.accept),
        ),
      ],
    ),
  );

  if (accepted == true) {
    // 保存目录每次现取 —— 用户可能在设置里改过
    ctrl.saveDir = ref.read(settingsProvider).destination;
    await ctrl.acceptAndReceive(offer);
  } else {
    await ctrl.rejectOffer();
  }
}

/// 把字节数说成人话。发送页/接收页/蓝牙页共用。
String humanSize(BigInt bytes) {
  final n = bytes.toInt();
  if (n < 1024) return '$n 字节';
  if (n < 1024 * 1024) return '${(n / 1024).toStringAsFixed(1)} KB';
  if (n < 1024 * 1024 * 1024) {
    return '${(n / 1024 / 1024).toStringAsFixed(1)} MB';
  }
  return '${(n / 1024 / 1024 / 1024).toStringAsFixed(2)} GB';
}
