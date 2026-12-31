import 'dart:isolate';
import 'dart:typed_data';

import 'package:image/image.dart' as img;
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:zxing2/qrcode.dart';

/// 仅在本机解析用户选择的图片。先读尺寸再解码单帧，避免超大截图阻塞或耗尽内存。
Future<String> decodePairingQr(Uint8List bytes) => Isolate.run(() {
  if (bytes.isEmpty || bytes.length > 16 * 1024 * 1024) throw const RemoteError('请使用小于 16 MB 的二维码截图。');
  try {
    final decoder = img.findDecoderForData(bytes);
    final info = decoder?.startDecode(bytes);
    if (decoder == null || info == null || info.width <= 0 || info.height <= 0 || info.width * info.height > 12000000) {
      throw const RemoteError('无法识别图片或分辨率过高，请裁剪到二维码区域再试。');
    }
    final image = decoder.decodeFrame(0);
    if (image != null) {
      final pixels = image.convert(numChannels: 4).getBytes(order: img.ChannelOrder.bgra);
      final src = RGBLuminanceSource(image.width, image.height, pixels.buffer.asInt32List(pixels.offsetInBytes, pixels.length ~/ 4));
      for (final converter in [HybridBinarizer(src), GlobalHistogramBinarizer(src)]) {
        try {
          final result = QRCodeReader().decode(BinaryBitmap(converter));
          if (result.text.trim().isNotEmpty && result.text.length <= 4096) return result.text.trim();
        } on ReaderException {
          continue;
        }
      }
    }
  } on RemoteError {
    rethrow;
  } catch (_) {
    // 不将二维码中的敏感信息交给日志。
  }
  throw const RemoteError('没有找到清晰的配对码，请裁剪图片或粘贴完整邀请码。');
});
