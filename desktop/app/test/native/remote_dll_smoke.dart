import 'dart:convert';
import 'dart:io';

import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';

/// Windows 原生冒烟。运行时传入待验证的 DLL 路径，不接触真实应用目录或云端账号。
Future<void> main(List<String> arguments) async {
  if (!Platform.isWindows || arguments.length != 1) throw ArgumentError('请在 Windows 传入一个动态库路径。');
  final library = File(arguments.single).absolute;
  if (!library.existsSync()) throw ArgumentError('动态库不存在。');
  final root = (Directory('build')..createSync(recursive: true)).createTempSync('ffi_check_').absolute;
  final bridge = RemoteNativeBridge(libraryPath: library.path);
  try {
    final init = await bridge.call('init', {'root': root.path, 'name': 'Ferry 本机测试', 'fingerprint': '0' * 64}) as RemoteJson;
    if (RemoteState(init).deployed) throw StateError('临时目录不应包含已部署的服务。');
    await bridge.call('network', {
      'online': false,
      'changed': false,
      'mobile': false,
      'excludedIps': ['192.0.2.1', '2001:db8::2'],
    });
    final state = RemoteState(await bridge.call('state') as RemoteJson);
    if (state.online || state.connected || state.tasks.isNotEmpty || state.links.isNotEmpty) throw StateError('离线状态异常。');
    for (final workers in [true, false]) {
      final value = workers ? await bridge.call('tokenUrl', {'mode': 'workers'}) : await bridge.call('tokenUrl');
      final url = Uri.parse(value as String);
      if (url.host != 'dash.cloudflare.com' || url.scheme != 'https' || !url.hasQuery) throw StateError('授权地址异常。');
      final permissions = (jsonDecode(url.queryParameters['permissionGroupKeys']!) as List).cast<RemoteJson>();
      final keys = {for (final p in permissions) '${p['key']}:${p['type']}'};
      if (!keys.contains('workers_scripts:edit')) throw StateError('缺少部署 Worker 权限。');
      if (workers && (keys.length != 1 || permissions.length != 1)) throw StateError('免费地址申请了额外权限。');
      if (!workers && !keys.containsAll(['zone:read', 'dns:read', 'workers_routes:read'])) throw StateError('自有域名缺少查询权限。');
    }
    stdout.writeln('FFI init / network / state / tokenUrl (workers + custom) passed.');
  } finally {
    try {
      await bridge.close();
      stdout.writeln('FFI shutdown passed.');
    } finally {
      root.deleteSync(recursive: true);
    }
  }
}
