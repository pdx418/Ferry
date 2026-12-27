// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
import 'dart:async';
import 'dart:io';

import 'package:collection/collection.dart';
import 'package:connectivity_plus/connectivity_plus.dart';
import 'package:flutter/foundation.dart';
import 'package:localsend_app/model/state/network_state.dart';
import 'package:localsend_app/provider/settings_provider.dart';
import 'package:localsend_app/util/native/platform_check.dart';
import 'package:localsend_app/util/native/windows_active_nics.dart';
import 'package:localsend_isolates/util/network_interfaces.dart';
import 'package:logging/logging.dart';
import 'package:network_info_plus/network_info_plus.dart' as plugin;
import 'package:refena_flutter/refena_flutter.dart';

final _logger = Logger('NetworkInfo');

final localIpProvider = ReduxProvider<LocalIpService, NetworkState>((ref) {
  return LocalIpService(
    ref.notifier(settingsProvider),
  );
});

StreamSubscription? _subscription;

class LocalIpService extends ReduxNotifier<NetworkState> {
  final SettingsService _settingsService;

  LocalIpService(this._settingsService);

  @override
  NetworkState init() {
    return const NetworkState(
      localIps: [],
      initialized: false,
    );
  }

  @override
  get initialAction => InitLocalIpAction();
}

/// Fetches the local IP address and registers a listener to update the IP address
class InitLocalIpAction extends ReduxAction<LocalIpService, NetworkState> {
  @override
  NetworkState reduce() {
    if (!kIsWeb) {
      // ignore: discarded_futures
      _subscription?.cancel();

      if (checkPlatform([TargetPlatform.windows])) {
        // https://github.com/localsend/localsend/issues/12
        // https://github.com/localsend/localsend/issues/78
      } else {
        _subscription = Connectivity().onConnectivityChanged.listen((_) async {
          await dispatchAsync(FetchLocalIpAction());
        });
      }
    }

    return state;
  }

  @override
  void after() {
    // ignore: discarded_futures
    dispatchAsync(FetchLocalIpAction());
  }
}

class FetchLocalIpAction extends AsyncReduxAction<LocalIpService, NetworkState> {
  @override
  Future<NetworkState> reduce() async {
    final nextIps = await _getIp(
      whitelist: notifier._settingsService.state.networkWhitelist,
      blacklist: notifier._settingsService.state.networkBlacklist,
    );
    if (state.initialized && const ListEquality<String>().equals(state.localIps, nextIps)) {
      return state;
    }
    return NetworkState(
      localIps: nextIps,
      initialized: true,
    );
  }
}

Future<List<String>> _getIp({
  required List<String>? whitelist,
  required List<String>? blacklist,
}) async {
  final info = plugin.NetworkInfo();
  String? ip;
  try {
    ip = await info.getWifiIP();
  } catch (e) {
    _logger.warning('Failed to get wifi IP', e);
  }
  if (whitelist == null && ip != null && isVirtualOrProxyIp(ip)) {
    ip = null;
  }

  List<String>? nativeResult;
  if (!kIsWeb && Platform.isWindows) {
    final winAdapters = queryWindowsIpv4Adapters();
    if (winAdapters != null && winAdapters.isNotEmpty) {
      final filteredByUser = winAdapters
          .where(
            (a) => !isNetworkIgnoredRaw(
              networkWhitelist: whitelist,
              networkBlacklist: blacklist,
              interface: a.ipv4s,
            ),
          )
          .toList();
      final upIps = filteredByUser.where((a) => a.isUp).expand((a) => a.ipv4s).toSet();
      if (ip != null && upIps.isNotEmpty && !upIps.contains(ip)) {
        // 避免 network_info_plus 返回已拔线或虚拟网卡的旧 IP
        ip = null;
      }
      nativeResult = filterWindowsActiveLanIps(
        filteredByUser,
        respectExplicitWhitelist: whitelist != null,
      );
    }
  }

  if (nativeResult == null) {
    final rawInterfaces = await getNetworkInterfaces(
      whitelist: whitelist,
      blacklist: blacklist,
    );
    final ifaceRecords = rawInterfaces
        .map((iface) => (
              name: iface.name,
              ips: iface.addresses.map((a) => a.address).where((addr) => !addr.contains(':')).toList(),
            ))
        .where((r) => r.ips.isNotEmpty)
        .toList();

    nativeResult = filterPhysicalLanIps(
      ifaceRecords,
      respectExplicitWhitelist: whitelist != null,
    );
  }

  final addresses = rankIpAddresses(nativeResult, ip);
  _logger.info('Network state: $addresses');
  return addresses;
}

final _virtualIfaceTokenRe = RegExp(
  r'(^|[^a-z0-9])(meta|clash|mihomo|sing-?box|wintun|utun\d*|tun\d*|tap\d*|v2ray|flclash|nekobox|shadowsocks|surge|wireguard|wg\d*|tailscale|zerotier|vethernet|wsl|hyper-?v|vmware|vmnet\d*|virtualbox|vboxnet\d*|docker\d*|openvpn|nordlynx|radmin|hamachi|bluetooth|loopback|pseudo|vpn|virtual|tunnel)($|[^a-z0-9])',
  caseSensitive: false,
);

/// 判断 IPv4 是否属于代理 TUN（如 Clash `198.18.0.0/15`）、APIPA 或回环网段。
bool isVirtualOrProxyIp(String ip) {
  final parts = ip.split('.');
  if (parts.length != 4) return false;
  final a = int.tryParse(parts[0]);
  final b = int.tryParse(parts[1]);
  if (a == null || b == null) return false;
  if (a == 127) return true; // 127.0.0.0/8 loopback
  if (a == 169 && b == 254) return true; // 169.254.0.0/16 link-local / APIPA
  if (a == 198 && (b == 18 || b == 19)) return true; // 198.18.0.0/15 Clash / Mihomo TUN
  return false;
}

/// 判断网卡名是否属于常见代理、VPN、虚拟机或蓝牙 PAN 虚拟网卡。
bool isVirtualInterfaceName(String name) {
  final trimmed = name.trim();
  if (trimmed.isEmpty) return false;
  if (trimmed.contains('蓝牙')) return true;
  return _virtualIfaceTokenRe.hasMatch(trimmed);
}

/// 优先保留物理局域网网卡 IPv4，过滤掉代理 TUN 与虚拟网卡；
/// 若用户已显式配置白名单则尊重白名单；若过滤后为空则安全回退。
List<String> filterPhysicalLanIps(
  List<({String name, List<String> ips})> interfaces, {
  bool respectExplicitWhitelist = false,
}) {
  final allIps = interfaces.expand((r) => r.ips).toList();
  if (respectExplicitWhitelist || allIps.isEmpty) {
    return allIps;
  }

  final physical = <String>[];
  for (final iface in interfaces) {
    if (isVirtualInterfaceName(iface.name)) continue;
    for (final ip in iface.ips) {
      if (!isVirtualOrProxyIp(ip)) {
        physical.add(ip);
      }
    }
  }
  if (physical.isNotEmpty) {
    return physical;
  }

  final nonProxyIps = allIps.where((ip) => !isVirtualOrProxyIp(ip)).toList();
  return nonProxyIps.isNotEmpty ? nonProxyIps : allIps;
}

/// Windows 专用：基于 `GetAdaptersAddresses` 过滤掉拔线（`OperStatus != Up`）、
/// 虚拟/隧道类型（`IfType = 23/24/53/131`）与驱动描述含 VPN/Virtual/Tunnel 的网卡。
List<String> filterWindowsActiveLanIps(
  List<WindowsNicRecord> adapters, {
  bool respectExplicitWhitelist = false,
}) {
  final upAdapters = adapters.where((a) => a.isUp).toList();
  final source = upAdapters.isNotEmpty ? upAdapters : adapters;
  final allIps = source.expand((a) => a.ipv4s).toList();
  if (respectExplicitWhitelist || allIps.isEmpty) {
    return allIps;
  }

  final physical = <String>[];
  for (final nic in source) {
    if (nic.isVirtualType) continue;
    if (isVirtualInterfaceName(nic.name) || isVirtualInterfaceName(nic.description)) continue;
    for (final ip in nic.ipv4s) {
      if (!isVirtualOrProxyIp(ip)) {
        physical.add(ip);
      }
    }
  }
  if (physical.isNotEmpty) {
    return physical;
  }

  final nonProxyIps = allIps.where((ip) => !isVirtualOrProxyIp(ip)).toList();
  return nonProxyIps.isNotEmpty ? nonProxyIps : allIps;
}

List<String> rankIpAddresses(List<String> nativeResult, String? thirdPartyResult) {
  if (thirdPartyResult == null) {
    // only take the list
    return nativeResult._rankIpAddresses(null);
  } else if (nativeResult.isEmpty) {
    // only take the first IP from third party library
    return [thirdPartyResult];
  } else if (thirdPartyResult.endsWith('.1')) {
    // merge
    return {thirdPartyResult, ...nativeResult}.toList()._rankIpAddresses(null);
  } else {
    // merge but prefer result from third party library
    return {thirdPartyResult, ...nativeResult}.toList()._rankIpAddresses(thirdPartyResult);
  }
}

/// Sorts Ip addresses with first being the most likely primary local address
/// Currently,
/// - sorts ending with ".1" last
/// - primary is always first
extension ListIpExt on List<String> {
  List<String> _rankIpAddresses(String? primary) {
    return sorted((a, b) {
      int scoreA = a == primary ? 10 : (a.endsWith('.1') ? 0 : 1);
      int scoreB = b == primary ? 10 : (b.endsWith('.1') ? 0 : 1);
      return scoreB.compareTo(scoreA);
    });
  }
}
