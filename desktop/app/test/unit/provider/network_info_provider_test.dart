// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
import 'dart:io';

import 'package:localsend_app/provider/local_ip_provider.dart';
import 'package:localsend_app/util/native/windows_active_nics.dart';
import 'package:test/test.dart';

void main() {
  group('rankIpAddresses', () {
    test('should only sort list if no primary', () {
      expect(rankIpAddresses(['123.456', '222.1', '321.222'], null), ['123.456', '321.222', '222.1']);
    });

    test('should only take primary', () {
      expect(rankIpAddresses([], '123.123'), ['123.123']);
    });

    test('should sort primary first', () {
      expect(rankIpAddresses(['123.456', '222.1', '321.222'], '123.123'), ['123.123', '123.456', '321.222', '222.1']);
    });

    test('should sort primary first and remove duplicates', () {
      expect(rankIpAddresses(['123.456', '123.123', '222.1', '222.1', '321.222'], '123.123'), ['123.123', '123.456', '321.222', '222.1']);
    });
  });

  group('filterPhysicalLanIps', () {
    test('filters Clash Meta TUN and Tailscale virtual adapters', () {
      final filtered = filterPhysicalLanIps([
        (name: '以太网', ips: ['172.22.10.56']),
        (name: 'Meta', ips: ['198.18.0.1']),
        (name: 'Tailscale', ips: ['100.88.1.2']),
        (name: 'vEthernet (WSL)', ips: ['172.24.16.1']),
        (name: '蓝牙网络连接 2', ips: ['169.254.126.82']),
      ]);
      expect(filtered, ['172.22.10.56']);
    });

    test('falls back when only virtual interfaces exist', () {
      final filtered = filterPhysicalLanIps([
        (name: 'Tailscale', ips: ['100.88.1.2']),
        (name: 'Meta', ips: ['198.18.0.1']),
      ]);
      expect(filtered, ['100.88.1.2']);
    });

    test('respects explicit user whitelist', () {
      final filtered = filterPhysicalLanIps(
        [
          (name: 'Meta', ips: ['198.18.0.1']),
        ],
        respectExplicitWhitelist: true,
      );
      expect(filtered, ['198.18.0.1']);
    });

    test('identifies proxy and link-local ranges accurately', () {
      expect(isVirtualOrProxyIp('198.18.0.1'), isTrue);
      expect(isVirtualOrProxyIp('198.19.255.1'), isTrue);
      expect(isVirtualOrProxyIp('169.254.10.2'), isTrue);
      expect(isVirtualOrProxyIp('127.0.0.1'), isTrue);
      expect(isVirtualOrProxyIp('172.22.10.56'), isFalse);
      expect(isVirtualOrProxyIp('192.168.1.8'), isFalse);
      expect(isVirtualInterfaceName('WLAN'), isFalse);
      expect(isVirtualInterfaceName('以太网'), isFalse);
      expect(isVirtualInterfaceName('Meta'), isTrue);
      expect(isVirtualInterfaceName('Array Networks SSL VPN Adapter'), isTrue);
    });
  });

  group('filterWindowsActiveLanIps', () {
    test('drops unplugged Down Ethernet and virtual/VPN adapters, keeping active USB RNDIS', () {
      final filtered = filterWindowsActiveLanIps([
        const WindowsNicRecord(
          name: 'Meta',
          description: 'Meta Tunnel',
          ifType: 53,
          operStatus: 1,
          ipv4s: ['198.18.0.1'],
        ),
        const WindowsNicRecord(
          name: 'Tailscale',
          description: 'Tailscale Tunnel',
          ifType: 53,
          operStatus: 1,
          ipv4s: ['100.88.1.2'],
        ),
        const WindowsNicRecord(
          name: '以太网',
          description: 'Example Ethernet Adapter',
          ifType: 6,
          operStatus: 2, // Down (unplugged)
          ipv4s: ['172.22.10.56'],
        ),
        const WindowsNicRecord(
          name: '以太网 2',
          description: 'Array Networks SSL VPN Adapter',
          ifType: 6,
          operStatus: 1,
          ipv4s: ['10.200.1.5'],
        ),
        const WindowsNicRecord(
          name: '以太网 3',
          description: 'Remote NDIS Compatible Device',
          ifType: 6,
          operStatus: 1,
          ipv4s: ['10.42.12.40'],
        ),
      ]);
      expect(filtered, ['10.42.12.40']);
    });

    test('live Windows FFI query succeeds on Windows host', () {
      if (!Platform.isWindows) return;
      final adapters = queryWindowsIpv4Adapters();
      expect(adapters, isNotNull);
      expect(adapters!, isNotEmpty);
      final active = filterWindowsActiveLanIps(adapters);
      expect(active, isNotEmpty);
      expect(active, isNot(contains('198.18.0.1')));
    });
  });
}
