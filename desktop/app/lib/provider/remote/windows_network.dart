import 'dart:ffi';
import 'dart:io';

import 'package:ffi/ffi.dart';
import 'package:localsend_app/provider/local_ip_provider.dart' show isVirtualInterfaceName, isVirtualOrProxyIp;
import 'package:localsend_app/util/native/windows_active_nics.dart';

// nldef.h / NL_NETWORK_CONNECTIVITY_HINT，从 Windows 10 2004 开始提供。
final class _NetworkHint extends Struct {
  @Uint32()
  external int level;
  @Uint32()
  external int cost;
  @Uint8()
  external int approachingLimit;
  @Uint8()
  external int overLimit;
  @Uint8()
  external int roaming;
}

typedef _GetHint = int Function(Pointer<_NetworkHint>);
final _GetHint? _getHint = () {
  if (!Platform.isWindows) return null;
  try {
    return DynamicLibrary.open('iphlpapi.dll').lookupFunction<Uint32 Function(Pointer<_NetworkHint>), _GetHint>('GetNetworkConnectivityHint');
  } on ArgumentError {
    return null;
  }
}();

typedef RemoteNetwork = ({bool online, bool mobile});

// 只排除明确识别的地址，不把局域网 IPv4 白名单当成远程允许列表。
List<String> remoteExcludedIps(Iterable<WindowsNicRecord> adapters) {
  final excluded = <String>{};
  final usable = <String>{};
  for (final nic in adapters) {
    final skip = !nic.isUp || nic.isVirtualType || isVirtualInterfaceName(nic.name) || isVirtualInterfaceName(nic.description);
    for (final ip in nic.ipv4s.followedBy(nic.ipv6s)) {
      (skip || isVirtualOrProxyIp(ip) ? excluded : usable).add(ip);
    }
  }
  return (excluded..removeAll(usable)).toList()..sort();
}

List<String>? windowsExcludedIps() {
  final adapters = queryWindowsDualStackAdapters();
  return adapters == null ? null : remoteExcludedIps(adapters);
}

RemoteNetwork windowsNetwork(List<String> localIps) {
  final getHint = _getHint;
  if (getHint != null) {
    final hint = calloc<_NetworkHint>();
    try {
      if (getHint(hint) == 0 && hint.ref.level != 0 && hint.ref.level != 5) {
        return (
          // 部分校园网会拦截系统联网检测，仍让引擎通过真实连接判断可达性。
          online: hint.ref.level != 1 || localIps.isNotEmpty,
          mobile: hint.ref.cost == 2 || hint.ref.cost == 3 || hint.ref.approachingLimit != 0 || hint.ref.overLimit != 0 || hint.ref.roaming != 0,
        );
      }
    } finally {
      calloc.free(hint);
    }
  }
  // 老版 Windows 依据已连接的 WWAN 物理网卡判断。
  final adapters = queryWindowsIpv4Adapters();
  final cellular = adapters?.any((a) => a.isUp && (a.ifType == 243 || a.ifType == 244)) ?? false;
  return (online: localIps.isNotEmpty || cellular, mobile: cellular);
}

// netioapi.h. The table has an aligned first row followed by NumEntries - 1
// additional rows. SOCKADDR_INET is a 28-byte union with 4-byte alignment.
final class _RouteRow extends Struct {
  @Uint64()
  external int luid;
  @Uint32()
  external int index;
  @Array(7)
  external Array<Uint32> destination;
  @Uint8()
  external int length;
  @Array(7)
  external Array<Uint32> gateway;
  @Uint8()
  external int siteLength;
  @Uint32()
  external int valid;
  @Uint32()
  external int preferred;
  @Uint32()
  external int metric;
  @Uint32()
  external int protocol;
  @Uint8()
  external int loopback;
  @Uint8()
  external int automatic;
  @Uint8()
  external int publish;
  @Uint8()
  external int immortal;
  @Uint32()
  external int age;
  @Uint32()
  external int origin;
}

final class _Routes extends Struct {
  @Uint32()
  external int count;
  @Array(1)
  external Array<_RouteRow> first;
}

typedef _TablePointer = Pointer<Pointer<_Routes>>;
typedef _ReadTable = int Function(int, _TablePointer);
typedef _ReleaseTable = void Function(Pointer<_Routes>);

final (_ReadTable, _ReleaseTable)? _routeApi = () {
  if (!Platform.isWindows || sizeOf<_RouteRow>() != 104 || sizeOf<_Routes>() != 112) return null;
  try {
    final dll = DynamicLibrary.open('iphlpapi.dll');
    return (
      dll.lookupFunction<Uint32 Function(Uint16, _TablePointer), _ReadTable>('GetIpForwardTable2'),
      dll.lookupFunction<Void Function(Pointer<_Routes>), _ReleaseTable>('FreeMibTable'),
    );
  } on ArgumentError {
    return null;
  }
}();

/// Compare only the default and split-default routes. The controller keeps
/// this unordered snapshot in memory and forwards a single change flag.
/// Lifetimes, uptime and unrelated per-host routes must never cause redials.
Set<int>? windowsRouteSnapshot() {
  final api = _routeApi;
  if (api == null) return null;
  final table = calloc<Pointer<_Routes>>();
  try {
    if (api.$1(0, table) != 0 || table.value == nullptr) return null;
    final rows = table.value;
    try {
      final count = rows.ref.count;
      if (count > 65536) return null;
      final first = rows.cast<Uint8>() + (sizeOf<_Routes>() - sizeOf<_RouteRow>());
      final keys = <int>{};
      for (var i = 0; i < count; i++) {
        final row = first.cast<_RouteRow>()[i];
        if (row.length > 1 || row.loopback != 0 || row.valid == 0) continue;
        final family = row.destination[0] & 0xffff;
        if (family != 2 && family != 23) continue;
        final ipv4 = family == 2;
        final half = row.length == 0 ? 0 : row.destination[ipv4 ? 1 : 2] & 0x80;
        final gateway = ipv4
            ? row.gateway[1]
            : Object.hash(row.gateway[2], row.gateway[3], row.gateway[4], row.gateway[5], row.gateway[6]);
        keys.add(Object.hash(row.luid, row.index, family, row.length, half, gateway, row.metric));
      }
      return keys;
    } finally {
      api.$2(rows);
    }
  } finally {
    calloc.free(table);
  }
}
