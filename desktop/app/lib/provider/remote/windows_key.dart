import 'dart:convert';
import 'dart:ffi';
import 'dart:io';
import 'dart:math';
import 'dart:typed_data';

import 'package:ffi/ffi.dart';
import 'package:path/path.dart' as path;
import 'package:uuid/uuid.dart';
import 'package:win32/win32.dart' as windows;

/// 用当前 Windows 用户的 DPAPI 保护远程密钥，便携目录拷贝到其他电脑也不能直接使用。
/// 仅在后台 isolate 中调用，解密失败时保留原件，避免覆盖已绑定的身份。
String readWindowsMaster(Directory root) {
  if (!Platform.isWindows) throw UnsupportedError('请在 Windows 上启用远程互传');
  root.createSync(recursive: true);
  final key = File(path.join(root.path, 'master.dpapi'));
  if (!key.existsSync()) {
    if (root.listSync(followLinks: false).any((item) => !path.basename(item.path).endsWith('.dpapi.tmp')) && !key.existsSync()) {
      throw const FormatException('远程密钥缺失，请恢复原设备的私人服务数据');
    }
    if (!key.existsSync()) _createKey(key);
  }
  final length = key.lengthSync();
  if (length < 32 || length > 16384) throw const FormatException('本机远程密钥文件损坏');
  final clear = _dpapi(key.readAsBytesSync(), protect: false);
  try {
    if (clear.length != 32) throw const FormatException('本机远程密钥格式错误');
    return base64Url.encode(clear).replaceAll('=', '');
  } finally {
    clear.fillRange(0, clear.length, 0);
  }
}

void _createKey(File target) {
  final random = Random.secure();
  final clear = Uint8List(32);
  for (var i = 0; i < clear.length; i++) {
    clear[i] = random.nextInt(256);
  }
  final temporary = File(path.join(target.parent.path, '${const Uuid().v4()}.dpapi.tmp'));
  try {
    final protected = _dpapi(clear, protect: true);
    temporary.createSync(exclusive: true);
    try {
      temporary.writeAsBytesSync(protected, flush: true);
      // 不设 REPLACE_EXISTING，并发首次启动的两个进程最终必须读到同一把密钥。
      using((arena) {
        final src = temporary.path.toNativeUtf16(allocator: arena);
        final dst = target.path.toNativeUtf16(allocator: arena);
        if (windows.MoveFileEx(src, dst, windows.MOVEFILE_WRITE_THROUGH) == 0 && !target.existsSync()) {
          throw const FileSystemException('无法保存本机远程密钥');
        }
      });
    } finally {
      if (temporary.existsSync()) temporary.deleteSync();
    }
  } finally {
    clear.fillRange(0, clear.length, 0);
  }
}

Uint8List _dpapi(Uint8List bytes, {required bool protect}) {
  // dpapi.h 的 CRYPTPROTECT_UI_FORBIDDEN。不能使用 LOCAL_MACHINE 范围。
  const noPrompt = 0x1;
  return using((arena) {
    final source = arena<windows.CRYPT_INTEGER_BLOB>();
    final result = arena<windows.CRYPT_INTEGER_BLOB>();
    final buffer = arena<Uint8>(bytes.length);
    final input = buffer.asTypedList(bytes.length)..setAll(0, bytes);
    source.ref
      ..cbData = bytes.length
      ..pbData = buffer;
    try {
      final ok = protect
          ? windows.CryptProtectData(source, nullptr, nullptr, nullptr, nullptr, noPrompt, result)
          : windows.CryptUnprotectData(source, nullptr, nullptr, nullptr, nullptr, noPrompt, result);
      if (ok == 0 || result.ref.pbData == nullptr) {
        throw FormatException(protect ? 'Windows 无法保护远程密钥' : '无法解锁远程身份，请使用原设备和原 Windows 账户');
      }
      final output = result.ref.pbData.asTypedList(result.ref.cbData);
      try {
        return Uint8List.fromList(output);
      } finally {
        output.fillRange(0, output.length, 0);
        windows.LocalFree(result.ref.pbData);
      }
    } finally {
      input.fillRange(0, input.length, 0);
    }
  });
}
