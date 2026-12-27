// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
import 'dart:async';

import 'package:collection/collection.dart';
import 'package:localsend_app/provider/favorites_provider.dart';
import 'package:localsend_app/provider/local_ip_provider.dart';
import 'package:localsend_app/provider/network/nearby_devices_provider.dart';
import 'package:localsend_app/provider/settings_provider.dart';
import 'package:localsend_isolates/isolate.dart';
import 'package:refena_flutter/refena_flutter.dart';

/// Refreshes local physical IPs and restarts Rust multicast discovery if
/// the active network interfaces changed (e.g. toggling Clash TUN or switching Wi-Fi).
Future<List<String>> _refreshLocalIpsAndRebindIfNeeded(Ref ref) async {
  final prevState = ref.read(localIpProvider);
  final prevIps = prevState.localIps;
  await ref.redux(localIpProvider).dispatchAsync(FetchLocalIpAction());
  final nextIps = ref.read(localIpProvider).localIps;

  if (prevState.initialized && !const ListEquality<String>().equals(prevIps, nextIps)) {
    try {
      ref.redux(parentIsolateProvider).dispatch(IsolateDiscoveryRestartAction());
      await Future<void>.delayed(const Duration(milliseconds: 180));
    } catch (_) {
      // Discovery isolate may not be ready yet; safe to ignore.
    }
  }
  return nextIps;
}

/// Discovers devices in stages, cheapest first: multicast announcement and
/// favorite/known-device probes right away, http-based discovery on the subnets
/// in parallel when [manual] is true or after a short grace period otherwise.
class StartSmartScan extends AsyncGlobalAction {
  /// Maximum number of interfaces to scan.
  /// If there are more interfaces, the first ones will be used or the user needs to select one.
  static const maxInterfaces = 3;

  /// When true (user tapped "Scan"), run multicast + known probes + physical
  /// subnet scan in parallel, then smoothly prune unreachable devices.
  final bool manual;

  StartSmartScan({this.manual = false});

  @override
  Future<void> reduce() async {
    final localIps = await _refreshLocalIpsAndRebindIfNeeded(ref);
    final favorites = ref.read(favoritesProvider);
    final settings = ref.read(settingsProvider);
    final networkInterfaces = localIps.take(maxInterfaces).toList();
    final knownTargets = <(String, int)>[
      for (final d in ref.read(nearbyDevicesProvider).devices.values)
        if (d.ip != null && d.ip!.isNotEmpty) (d.ip!, d.port),
    ];

    final scanStartedAt = DateTime.now();
    await ref
        .redux(nearbyDevicesProvider)
        .dispatchAsync(
          StartStagedScan(
            favorites: favorites,
            extraTargets: knownTargets,
            interfaces: networkInterfaces,
            port: settings.port,
            https: settings.https,
            grace: manual ? Duration.zero : const Duration(milliseconds: 600),
          ),
        );

    if (manual) {
      ref.redux(nearbyDevicesProvider).dispatch(PruneStaleDevicesAction(scanStartedAt));
    }
  }
}

/// HTTP based discovery on a fixed set of subnets.
class StartLegacySubnetScan extends AsyncGlobalAction {
  final List<String> subnets;

  StartLegacySubnetScan({
    required this.subnets,
  });

  @override
  Future<void> reduce() async {
    await _refreshLocalIpsAndRebindIfNeeded(ref);
    final settings = ref.read(settingsProvider);
    final port = settings.port;
    final https = settings.https;
    final scanStartedAt = DateTime.now();

    // send announcement in parallel
    ref.redux(nearbyDevicesProvider).dispatch(StartMulticastScan());

    await Future.wait<void>([
      for (final subnet in subnets) ref.redux(nearbyDevicesProvider).dispatchAsync(StartLegacyScan(port: port, localIp: subnet, https: https)),
    ]);

    ref.redux(nearbyDevicesProvider).dispatch(PruneStaleDevicesAction(scanStartedAt));
  }
}
