import 'dart:ffi';
import 'dart:io';

/// 活跃 Windows 物理/局域网网卡信息（来自 Win32 `GetAdaptersAddresses`）。
class WindowsNicRecord {
  final String name;
  final String description;
  final int ifType;
  final int operStatus;
  final List<String> ipv4s;
  final List<String> ipv6s;

  const WindowsNicRecord({
    required this.name,
    required this.description,
    required this.ifType,
    required this.operStatus,
    required this.ipv4s,
    this.ipv6s = const [],
  });

  /// `IfOperStatusUp == 1`
  bool get isUp => operStatus == 1;

  /// `IF_TYPE_SOFTWARE_LOOPBACK (24)` / `IF_TYPE_PROP_VIRTUAL (53)` /
  /// `IF_TYPE_TUNNEL (131)` / `IF_TYPE_PPP (23)`
  bool get isVirtualType => ifType == 23 || ifType == 24 || ifType == 53 || ifType == 131;
}

// Win32 常量
const int _afUnspec = 0;
const int _afInet = 2;
const int _afInet6 = 23;
const int _errorSuccess = 0;
const int _errorBufferOverflow = 111;
const int _gaaFlagSkipAnycast = 0x0002;
const int _gaaFlagSkipMulticast = 0x0004;
const int _gaaFlagSkipDnsServer = 0x0008;
const int _heapZeroMemory = 0x00000008;

// IP_ADAPTER_UNICAST_ADDRESS_LH（仅需前部固定字段）
final class _SocketAddress extends Struct {
  external Pointer<Uint8> lpSockaddr;

  @Int32()
  external int iSockaddrLength;
}

final class _IpAdapterUnicastAddress extends Struct {
  @Uint32()
  external int length;

  @Uint32()
  external int flags;

  external Pointer<_IpAdapterUnicastAddress> next;

  external _SocketAddress address;
}

// IP_ADAPTER_ADDRESSES_LH（截至 OperStatus，ABI 自 Windows Vista 固定）
final class _IpAdapterAddresses extends Struct {
  @Uint32()
  external int length;

  @Uint32()
  external int ifIndex;

  external Pointer<_IpAdapterAddresses> next;

  external Pointer<Uint8> adapterName;

  external Pointer<_IpAdapterUnicastAddress> firstUnicastAddress;

  external Pointer<Void> firstAnycastAddress;

  external Pointer<Void> firstMulticastAddress;

  external Pointer<Void> firstDnsServerAddress;

  external Pointer<Uint16> dnsSuffix;

  external Pointer<Uint16> description;

  external Pointer<Uint16> friendlyName;

  @Array(8)
  external Array<Uint8> physicalAddress;

  @Uint32()
  external int physicalAddressLength;

  @Uint32()
  external int flags;

  @Uint32()
  external int mtu;

  @Uint32()
  external int ifType;

  @Int32()
  external int operStatus;
}

typedef _GetAdaptersAddressesNative = Uint32 Function(
  Uint32 family,
  Uint32 flags,
  Pointer<Void> reserved,
  Pointer<_IpAdapterAddresses> adapterAddresses,
  Pointer<Uint32> sizePointer,
);
typedef _GetAdaptersAddressesDart = int Function(
  int family,
  int flags,
  Pointer<Void> reserved,
  Pointer<_IpAdapterAddresses> adapterAddresses,
  Pointer<Uint32> sizePointer,
);

typedef _GetProcessHeapNative = Pointer<Void> Function();
typedef _GetProcessHeapDart = Pointer<Void> Function();

typedef _HeapAllocNative = Pointer<Void> Function(Pointer<Void> heap, Uint32 flags, IntPtr bytes);
typedef _HeapAllocDart = Pointer<Void> Function(Pointer<Void> heap, int flags, int bytes);

typedef _HeapFreeNative = Int32 Function(Pointer<Void> heap, Uint32 flags, Pointer<Void> mem);
typedef _HeapFreeDart = int Function(Pointer<Void> heap, int flags, Pointer<Void> mem);

String _readWideString(Pointer<Uint16> ptr) {
  if (ptr == nullptr) return '';
  final units = <int>[];
  for (var i = 0; i < 512; i++) {
    final code = ptr[i];
    if (code == 0) break;
    units.add(code);
  }
  return String.fromCharCodes(units);
}

/// 在 Windows 上直接通过 `iphlpapi.dll!GetAdaptersAddresses` 枚举所有带 IPv4 的网卡，
/// 附带真实的 `OperStatus`（区分插线 Up / 拔线 Down）、`IfType`（区分虚拟 TUN 53/131）
/// 和 `Description`（识别 VPN 驱动）。
///
/// 非 Windows 平台或调用失败时返回 `null`，调用方回退到标准 `NetworkInterface.list()`。
List<WindowsNicRecord>? queryWindowsIpv4Adapters() => _queryWindowsAdapters(_afInet);

/// 直连还需要识别只有 IPv6 的虚拟网卡。局域网仍按原来的 IPv4 方式枚举。
List<WindowsNicRecord>? queryWindowsDualStackAdapters() => _queryWindowsAdapters(_afUnspec);

List<WindowsNicRecord>? _queryWindowsAdapters(int addressFamily) {
  if (!Platform.isWindows) return null;

  try {
    final iphlpapi = DynamicLibrary.open('iphlpapi.dll');
    final kernel32 = DynamicLibrary.open('kernel32.dll');

    final getAdaptersAddresses = iphlpapi
        .lookupFunction<_GetAdaptersAddressesNative, _GetAdaptersAddressesDart>('GetAdaptersAddresses');
    final getProcessHeap = kernel32.lookupFunction<_GetProcessHeapNative, _GetProcessHeapDart>('GetProcessHeap');
    final heapAlloc = kernel32.lookupFunction<_HeapAllocNative, _HeapAllocDart>('HeapAlloc');
    final heapFree = kernel32.lookupFunction<_HeapFreeNative, _HeapFreeDart>('HeapFree');

    final heap = getProcessHeap();
    if (heap == nullptr) return null;

    final sizePtr = heapAlloc(heap, _heapZeroMemory, 4).cast<Uint32>();
    if (sizePtr == nullptr) return null;

    Pointer<Void> buf = nullptr;
    try {
      const flags = _gaaFlagSkipAnycast | _gaaFlagSkipMulticast | _gaaFlagSkipDnsServer;
      var bufSize = 16384;
      sizePtr.value = bufSize;

      for (var attempt = 0; attempt < 4; attempt++) {
        buf = heapAlloc(heap, _heapZeroMemory, bufSize);
        if (buf == nullptr) return null;

        final rc = getAdaptersAddresses(addressFamily, flags, nullptr, buf.cast<_IpAdapterAddresses>(), sizePtr);
        if (rc == _errorSuccess) {
          break;
        }
        heapFree(heap, 0, buf);
        buf = nullptr;
        if (rc == _errorBufferOverflow && sizePtr.value > bufSize) {
          bufSize = sizePtr.value;
          continue;
        }
        return null;
      }

      if (buf == nullptr) return null;

      final records = <WindowsNicRecord>[];
      var current = buf.cast<_IpAdapterAddresses>();
      while (current != nullptr) {
        final ref = current.ref;
        final ips = <String>[];
        final ipv6s = <String>[];
        var unicast = ref.firstUnicastAddress;
        while (unicast != nullptr) {
          final sockPtr = unicast.ref.address.lpSockaddr;
          final sockLen = unicast.ref.address.iSockaddrLength;
          if (sockPtr != nullptr && sockLen >= 8) {
            final family = sockPtr[0] | (sockPtr[1] << 8);
            if (family == _afInet) {
              ips.add('${sockPtr[4]}.${sockPtr[5]}.${sockPtr[6]}.${sockPtr[7]}');
            } else if (family == _afInet6 && sockLen >= 28 && addressFamily == _afUnspec) {
              // SOCKADDR_IN6.sin6_addr 紧跟端口和流标签，不包含作用域编号。
              ipv6s.add(InternetAddress.fromRawAddress((sockPtr + 8).asTypedList(16)).address);
            }
          }
          unicast = unicast.ref.next;
        }

        if (ips.isNotEmpty || ipv6s.isNotEmpty) {
          records.add(
            WindowsNicRecord(
              name: _readWideString(ref.friendlyName),
              description: _readWideString(ref.description),
              ifType: ref.ifType,
              operStatus: ref.operStatus,
              ipv4s: ips,
              ipv6s: ipv6s,
            ),
          );
        }
        current = ref.next;
      }
      return records;
    } finally {
      if (buf != nullptr) {
        heapFree(heap, 0, buf);
      }
      heapFree(heap, 0, sizePtr.cast<Void>());
    }
  } catch (_) {
    return null;
  }
}
