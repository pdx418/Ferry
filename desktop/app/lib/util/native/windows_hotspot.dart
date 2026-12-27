import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math';

import 'package:logging/logging.dart';

final _logger = Logger('WindowsHotspot');

class WindowsHotspotSession {
  final String ssid;
  final String passphrase;
  final String gatewayIp;
  final bool ipVerified;
  final bool alreadyRunning;
  final String profileName;
  final Process? _hostProcess;
  final File? _scriptFile;
  final int ifIndex;
  bool _stopped = false;

  WindowsHotspotSession({
    required this.ssid,
    required this.passphrase,
    required this.gatewayIp,
    required this.ipVerified,
    required this.alreadyRunning,
    required this.profileName,
    this.ifIndex = 0,
    Process? hostProcess,
    File? scriptFile,
  })  : _hostProcess = hostProcess,
        _scriptFile = scriptFile;

  bool get isStopped => _stopped;
}

class WindowsHotspotException implements Exception {
  final String message;

  const WindowsHotspotException(this.message);

  @override
  String toString() => message;
}

/// Escapes special characters in Wi-Fi QR fields per ZXing / iOS / Android spec.
String escapeWifiQrField(String input) {
  return input.replaceAllMapped(RegExp(r'([\\;,:"])'), (m) => '\\${m[1]}');
}

/// Builds a standard WPA2 Wi-Fi auto-join QR payload.
String buildWifiQrPayload({required String ssid, required String passphrase}) {
  return 'WIFI:T:WPA;S:${escapeWifiQrField(ssid)};P:${escapeWifiQrField(passphrase)};H:false;;';
}

/// Formats an 8-digit numeric passphrase as "XXXX XXXX" for easy typing on another PC.
String formatPassphraseForDisplay(String passphrase) {
  if (RegExp(r'^\d{8}$').hasMatch(passphrase)) {
    return '${passphrase.substring(0, 4)} ${passphrase.substring(4)}';
  }
  return passphrase;
}

/// Windows Wi-Fi Direct SoftAP helper (Route B):
/// - Uses WinRT `WiFiDirectAdvertisementPublisher` + `LegacySettings` instead of
///   `NetworkOperatorTetheringManager`, completely bypassing `icssvc` / ICS (`SharedAccess`)
///   so it never gets stuck in `InTransition` even with Clash TUN / Tailscale / VPN adapters active.
/// - Embeds a minimal interface-scoped DHCP server (UDP 67, filtered strictly by `IPPacketInformation.Interface`)
///   so phones receive a local `169.254.x.y/16` address instantly with zero rogue DHCP risk on Ethernet/LAN.
/// - Lifetime is tied directly to the child PowerShell host process stdin pipe: sending `STOP` or closing
///   Ferry (even force-kill) shuts down the hotspot cleanly and immediately.
class WindowsHotspotHelper {
  static WindowsHotspotSession? _activeSession;

  static String _generateSsid() {
    final rng = Random.secure();
    final suffix = List.generate(4, (_) => rng.nextInt(10).toString()).join();
    return 'Ferry-$suffix';
  }

  static String _generatePassphrase() {
    final rng = Random.secure();
    return List.generate(8, (_) => rng.nextInt(10).toString()).join();
  }

  static String _buildHostScript({required String ssid, required String passphrase}) {
    final safeSsid = ssid.replaceAll("'", "''");
    final safePass = passphrase.replaceAll("'", "''");
    return r'''
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -AssemblyName System.Runtime.WindowsRuntime
$null = [Windows.Devices.WiFiDirect.WiFiDirectAdvertisementPublisher, Windows.Devices.WiFiDirect, ContentType=WindowsRuntime]
$null = [Windows.Devices.WiFiDirect.WiFiDirectAdvertisementListenStateDiscoverability, Windows.Devices.WiFiDirect, ContentType=WindowsRuntime]
$null = [Windows.Devices.WiFiDirect.WiFiDirectLegacySettings, Windows.Devices.WiFiDirect, ContentType=WindowsRuntime]
$null = [Windows.Security.Credentials.PasswordCredential, Windows.Security.Credentials, ContentType=WindowsRuntime]

$dhcpSource = @"
using System;
using System.Collections.Generic;
using System.Net;
using System.Net.Sockets;
using System.Threading;

public class FerryMiniDhcp : IDisposable {
    private readonly int _ifIndex;
    private readonly byte[] _serverIp;
    private readonly Socket _rx;
    private readonly Socket _tx;
    private Thread _thread;
    private volatile bool _running;
    private readonly Dictionary<string, byte[]> _leases = new Dictionary<string, byte[]>();
    private int _nextHost = 100;

    public FerryMiniDhcp(int ifIndex, string serverIp) {
        _ifIndex = ifIndex;
        _serverIp = IPAddress.Parse(serverIp).GetAddressBytes();

        _rx = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
        _rx.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
        _rx.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.Broadcast, true);
        _rx.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.PacketInformation, true);
        _rx.ReceiveTimeout = 500;
        _rx.Bind(new IPEndPoint(IPAddress.Any, 67));

        _tx = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
        _tx.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
        _tx.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.Broadcast, true);
        // IP_UNICAST_IF (31) expects network byte order interface index on Windows
        int netIfIndex = IPAddress.HostToNetworkOrder(_ifIndex);
        _tx.SetSocketOption(SocketOptionLevel.IP, (SocketOptionName)31, BitConverter.GetBytes(netIfIndex));
        _tx.Bind(new IPEndPoint(IPAddress.Parse(serverIp), 0));
    }

    public void Start() {
        _running = true;
        _thread = new Thread(Loop) { IsBackground = true };
        _thread.Start();
    }

    private byte[] AllocateIp(string macKey) {
        byte[] existing;
        if (_leases.TryGetValue(macKey, out existing)) return existing;
        for (int tries = 0; tries < 200; tries++) {
            int candidate = _nextHost++;
            if (_nextHost > 250) _nextHost = 100;
            if (candidate == _serverIp[3]) continue;
            byte[] ip = new byte[] { _serverIp[0], _serverIp[1], _serverIp[2], (byte)candidate };
            _leases[macKey] = ip;
            return ip;
        }
        return new byte[] { _serverIp[0], _serverIp[1], _serverIp[2], 101 };
    }

    private void Loop() {
        byte[] buf = new byte[1500];
        EndPoint ep = new IPEndPoint(IPAddress.Any, 0);
        while (_running) {
            try {
                IPPacketInformation pktInfo;
                SocketFlags flags = SocketFlags.None;
                int len = _rx.ReceiveMessageFrom(buf, 0, buf.Length, ref flags, ref ep, out pktInfo);
                // Strictly only answer packets arriving on the Wi-Fi Direct virtual adapter
                if (pktInfo.Interface != _ifIndex) continue;
                if (len < 244) continue;
                if (buf[0] != 1) continue; // BOOTREQUEST
                if (buf[236] != 99 || buf[237] != 130 || buf[238] != 83 || buf[239] != 99) continue;

                byte msgType = 0;
                int idx = 240;
                while (idx < len) {
                    byte opt = buf[idx++];
                    if (opt == 255) break;
                    if (opt == 0) continue;
                    if (idx >= len) break;
                    int optLen = buf[idx++];
                    if (idx + optLen > len) break;
                    if (opt == 53 && optLen == 1) {
                        msgType = buf[idx];
                    }
                    idx += optLen;
                }

                byte replyType = 0;
                if (msgType == 1) replyType = 2;      // DISCOVER -> OFFER
                else if (msgType == 3) replyType = 5; // REQUEST -> ACK
                else continue;

                int hlen = Math.Min((int)buf[2], 16);
                string macKey = BitConverter.ToString(buf, 28, hlen);
                byte[] yiaddr = AllocateIp(macKey);

                byte[] rep = new byte[300];
                rep[0] = 2; // BOOTREPLY
                rep[1] = buf[1];
                rep[2] = buf[2];
                Array.Copy(buf, 4, rep, 4, 4);   // xid
                rep[10] = 0x80; rep[11] = 0x00;   // broadcast flag
                Array.Copy(yiaddr, 0, rep, 16, 4);
                Array.Copy(_serverIp, 0, rep, 20, 4);
                Array.Copy(buf, 28, rep, 28, 16); // chaddr
                rep[236] = 99; rep[237] = 130; rep[238] = 83; rep[239] = 99;

                int p = 240;
                // Option 53: DHCP Message Type
                rep[p++] = 53; rep[p++] = 1; rep[p++] = replyType;
                // Option 54: Server Identifier
                rep[p++] = 54; rep[p++] = 4; Array.Copy(_serverIp, 0, rep, p, 4); p += 4;
                // Option 51: Lease Time (3600s)
                rep[p++] = 51; rep[p++] = 4; rep[p++] = 0; rep[p++] = 0; rep[p++] = 0x0E; rep[p++] = 0x10;
                // Option 1: Subnet Mask (255.255.0.0)
                rep[p++] = 1; rep[p++] = 4; rep[p++] = 255; rep[p++] = 255; rep[p++] = 0; rep[p++] = 0;
                // Option 255: End
                rep[p++] = 255;

                _tx.SendTo(rep, 0, p, SocketFlags.None, new IPEndPoint(IPAddress.Broadcast, 68));
            } catch (SocketException se) {
                if (!_running) break;
                if (se.SocketErrorCode != SocketError.TimedOut) {
                    Thread.Sleep(50);
                }
            } catch {
                if (!_running) break;
            }
        }
    }

    public void Dispose() {
        _running = false;
        try { _rx.Close(); } catch {}
        try { _tx.Close(); } catch {}
        try { if (_thread != null) _thread.Join(500); } catch {}
    }
}
"@

$pub = $null
$dhcp = $null
try {
  $ssid = '__SSID__'
  $pass = '__PASS__'

  $pub = New-Object Windows.Devices.WiFiDirect.WiFiDirectAdvertisementPublisher
  $pub.Advertisement.ListenStateDiscoverability = [Windows.Devices.WiFiDirect.WiFiDirectAdvertisementListenStateDiscoverability]::Normal
  $pub.Advertisement.IsAutonomousGroupOwnerEnabled = $true
  $pub.Advertisement.LegacySettings.IsEnabled = $true
  $pub.Advertisement.LegacySettings.Ssid = $ssid
  $cred = New-Object Windows.Security.Credentials.PasswordCredential
  $cred.Password = $pass
  $pub.Advertisement.LegacySettings.Passphrase = $cred

  $pub.Start()

  $found = $null
  for ($i = 0; $i -lt 35; $i++) {
    $st = $pub.Status.ToString()
    if ($st -eq 'Aborted') {
      @{ ok = $false; error = 'Wi-Fi Direct 热点启动被中止（请确认无线网卡 Wi-Fi 已开启且未被占用）' } | ConvertTo-Json -Compress
      exit 0
    }
    if ($st -eq 'Started') {
      $ad = Get-NetAdapter | Where-Object { $_.InterfaceDescription -match 'Wi-Fi Direct Virtual Adapter' -and $_.Status -eq 'Up' } | Select-Object -First 1
      if ($ad) {
        $ipObj = Get-NetIPAddress -InterfaceIndex $ad.ifIndex -AddressFamily IPv4 -ErrorAction SilentlyContinue |
                 Where-Object { $_.IPAddress -ne '0.0.0.0' -and $_.AddressState -eq 'Preferred' } |
                 Select-Object -First 1
        if ($ipObj) {
          $found = @{ name = [string]$ad.Name; ifIndex = [int]$ad.ifIndex; ip = [string]$ipObj.IPAddress }
          break
        }
      }
    }
    Start-Sleep -Milliseconds 300
  }

  if (-not $found) {
    if ($pub) { try { $pub.Stop() } catch {} }
    @{ ok = $false; error = "Wi-Fi Direct 热点已尝试启动（状态：$($pub.Status)），但未获取到虚拟网卡地址" } | ConvertTo-Json -Compress
    exit 0
  }

  $dhcpOk = $false
  $dhcpErr = ''
  try {
    Add-Type -TypeDefinition $dhcpSource -ErrorAction Stop
    $dhcp = New-Object FerryMiniDhcp($found.ifIndex, $found.ip)
    $dhcp.Start()
    $dhcpOk = $true
  } catch {
    $dhcpErr = $_.Exception.Message
  }

  $payload = @{
    ok = $true
    ssid = $ssid
    passphrase = $pass
    ip = $found.ip
    ifIndex = $found.ifIndex
    adapterName = $found.name
    dhcpOk = $dhcpOk
    dhcpErr = $dhcpErr
  } | ConvertTo-Json -Compress
  [Console]::Out.WriteLine($payload)
  [Console]::Out.Flush()

  # Wait until parent writes STOP or closes stdin (even if Ferry is force-killed)
  while ($true) {
    $line = [Console]::In.ReadLine()
    if ($null -eq $line -or $line.Trim() -eq 'STOP') {
      break
    }
  }
} catch {
  $msg = if ($_.Exception.InnerException) { $_.Exception.InnerException.Message } else { $_.Exception.Message }
  [Console]::Out.WriteLine((@{ ok = $false; error = $msg } | ConvertTo-Json -Compress))
  [Console]::Out.Flush()
} finally {
  if ($dhcp) { try { $dhcp.Dispose() } catch {} }
  if ($pub) { try { $pub.Stop() } catch {} }
}
'''.replaceAll('__SSID__', safeSsid).replaceAll('__PASS__', safePass);
  }

  static Future<({String stdout, String stderr})> _runPowerShellWithTimeout(
    String script, {
    required Duration timeout,
  }) async {
    final proc = await Process.start(
      'powershell.exe',
      ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-Command', script],
    );
    final stdoutFuture = proc.stdout.transform(utf8.decoder).join();
    final stderrFuture = proc.stderr.transform(utf8.decoder).join();
    try {
      await proc.exitCode.timeout(timeout);
    } on TimeoutException {
      proc.kill(ProcessSignal.sigkill);
      throw const WindowsHotspotException('执行系统命令超时');
    }
    return (stdout: await stdoutFuture, stderr: await stderrFuture);
  }

  /// Starts a local-only Windows Wi-Fi Direct SoftAP + interface-scoped DHCP server.
  static Future<WindowsHotspotSession> startHotspot() async {
    if (!Platform.isWindows) {
      throw const WindowsHotspotException('仅支持 Windows 平台');
    }

    // Ensure any previous session is cleanly closed first.
    if (_activeSession != null) {
      await stopHotspot(_activeSession!);
    }

    final ssid = _generateSsid();
    final passphrase = _generatePassphrase();
    final script = _buildHostScript(ssid: ssid, passphrase: passphrase);

    // Write UTF-8 with BOM so Windows PowerShell 5.1 reads Chinese strings cleanly
    // and avoid CreateProcess command-line escaping issues with embedded C#.
    final scriptFile = File(
      '${Directory.systemTemp.path}${Platform.pathSeparator}ferry_wifidirect_${DateTime.now().millisecondsSinceEpoch}.ps1',
    );
    await scriptFile.writeAsBytes([0xEF, 0xBB, 0xBF, ...utf8.encode(script)], flush: true);

    final Process proc;
    try {
      proc = await Process.start(
        'powershell.exe',
        ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', scriptFile.path],
      );
    } catch (e) {
      try {
        await scriptFile.delete();
      } catch (_) {}
      rethrow;
    }

    final stderrBuffer = StringBuffer();
    proc.stderr.transform(utf8.decoder).listen(stderrBuffer.write);

    final firstLineCompleter = Completer<String>();
    proc.stdout.transform(utf8.decoder).transform(const LineSplitter()).listen(
      (line) {
        final trimmed = line.trim();
        if (!firstLineCompleter.isCompleted && trimmed.startsWith('{')) {
          firstLineCompleter.complete(trimmed);
        }
      },
      onDone: () {
        if (!firstLineCompleter.isCompleted) {
          final err = stderrBuffer.toString().trim();
          firstLineCompleter.completeError(
            WindowsHotspotException(err.isNotEmpty ? err : 'Wi-Fi Direct 热点进程意外退出'),
          );
        }
      },
      onError: (Object e) {
        if (!firstLineCompleter.isCompleted) {
          firstLineCompleter.completeError(WindowsHotspotException(e.toString()));
        }
      },
    );

    final String jsonLine;
    try {
      jsonLine = await firstLineCompleter.future.timeout(const Duration(seconds: 15));
    } on TimeoutException {
      proc.kill(ProcessSignal.sigkill);
      throw const WindowsHotspotException('启动 Wi-Fi Direct 临时热点超时，请确认无线网卡可用或点「改用局域网」');
    } catch (e) {
      proc.kill(ProcessSignal.sigkill);
      rethrow;
    }

    final Map<String, dynamic> data;
    try {
      data = jsonDecode(jsonLine) as Map<String, dynamic>;
    } catch (e) {
      proc.kill(ProcessSignal.sigkill);
      _logger.warning('Failed to parse Wi-Fi Direct output: $jsonLine', e);
      throw WindowsHotspotException('解析热点状态失败：$jsonLine');
    }

    if (data['ok'] != true) {
      proc.kill(ProcessSignal.sigkill);
      throw WindowsHotspotException((data['error'] as String?) ?? '启动 Wi-Fi Direct 临时热点失败');
    }

    if (data['dhcpOk'] != true) {
      _logger.warning('Embedded DHCP did not start: ${data['dhcpErr']}');
    }

    final ip = (data['ip'] as String?) ?? '';
    final ifIndex = (data['ifIndex'] as num?)?.toInt() ?? 0;
    final adapterName = (data['adapterName'] as String?) ?? 'Wi-Fi Direct';

    final session = WindowsHotspotSession(
      ssid: (data['ssid'] as String?) ?? ssid,
      passphrase: (data['passphrase'] as String?) ?? passphrase,
      gatewayIp: ip.isNotEmpty ? ip : '169.254.0.1',
      ipVerified: ip.isNotEmpty,
      alreadyRunning: false,
      profileName: '$adapterName (Wi-Fi Direct)',
      ifIndex: ifIndex,
      hostProcess: proc,
      scriptFile: scriptFile,
    );
    _activeSession = session;
    return session;
  }

  /// Stops the Wi-Fi Direct SoftAP cleanly by signaling the host process.
  static Future<void> stopHotspot(WindowsHotspotSession session) async {
    if (!Platform.isWindows || session._stopped) {
      return;
    }
    session._stopped = true;
    if (identical(_activeSession, session)) {
      _activeSession = null;
    }

    final proc = session._hostProcess;
    if (proc != null) {
      try {
        proc.stdin.writeln('STOP');
        await proc.stdin.flush();
        await proc.stdin.close();
        await proc.exitCode.timeout(const Duration(seconds: 3));
      } catch (e) {
        _logger.warning('Forcing Wi-Fi Direct host process termination', e);
        try {
          proc.kill(ProcessSignal.sigkill);
        } catch (_) {}
      }
    }

    final scriptFile = session._scriptFile;
    if (scriptFile != null) {
      try {
        if (await scriptFile.exists()) {
          await scriptFile.delete();
        }
      } catch (_) {}
    }
  }

  /// Checks whether Windows Firewall has an enabled inbound Allow rule for Ferry.exe on Public profile.
  static Future<bool> checkPublicFirewallAllowed() async {
    if (!Platform.isWindows) return true;
    final exePath = Platform.resolvedExecutable.replaceAll("'", "''");
    final script = '''
\$exe = '$exePath'
\$rules = Get-NetFirewallRule -Enabled True -Direction Inbound -Action Allow -ErrorAction SilentlyContinue | Where-Object {
  \$_.Profile -match 'Public|Any'
}
foreach (\$r in \$rules) {
  \$af = \$r | Get-NetFirewallApplicationFilter -ErrorAction SilentlyContinue
  if (\$af.Program -and (\$af.Program -ieq \$exe -or \$r.DisplayName -match 'Ferry')) {
    Write-Output 'ALLOW'
    exit 0
  }
}
Write-Output 'MISSING'
''';
    try {
      final res = await _runPowerShellWithTimeout(script, timeout: const Duration(seconds: 6));
      return res.stdout.contains('ALLOW');
    } catch (_) {
      return true; // Fail open so we don't show false alarm on slow WMI
    }
  }
}
