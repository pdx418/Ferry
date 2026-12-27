import 'dart:async';

import 'package:localsend_app/provider/network/realtime_presence.dart';
import 'package:localsend_isolates/model/device.dart';
import 'package:test/test.dart';

void main() {
  final phone = Device.empty.copyWith(fingerprint: 'A', ip: '192.168.1.20', port: 53317, https: true);

  test('refreshes immediately and periodically until the page closes', () async {
    final presence = RealtimePresence();
    addTearDown(presence.dispose);
    var checks = 0;
    final second = Completer<void>();
    presence.start(() {
      if (++checks == 2) second.complete();
    });
    expect(checks, 1);
    await second.future.timeout(RealtimePresence.interval * 2);
    presence.dispose();
    await Future<void>.delayed(RealtimePresence.interval + const Duration(milliseconds: 50));
    expect(checks, 2);
  });

  test('stale discovery is hidden, dropout is retried and reconnect is automatic', () async {
    final presence = RealtimePresence();
    addTearDown(presence.dispose);
    final devices = {'A': phone};
    final replies = [false, true, false, true, false, false, true].iterator;
    Future<void> refresh() => presence.refresh(
      discovered: () => devices,
      probe: (d) async {
        expect(replies.moveNext(), isTrue);
        return replies.current;
      },
      onResult: (d, alive, changed) {
        if (alive) {
          devices[d.fingerprint] = d;
        } else {
          devices.remove(d.fingerprint);
        }
      },
    );
    expect(presence.isOnline(phone), isFalse);
    await refresh();
    expect(devices, isEmpty);
    await refresh();
    expect(presence.isOnline(phone), isTrue);
    await refresh();
    expect(presence.isOnline(phone), isTrue);
    await refresh();
    expect(devices, isEmpty);
    expect(presence.isOnline(phone), isFalse);
    await refresh();
    expect(devices['A'], phone);
    expect(presence.isOnline(phone), isTrue);
  });

  test('late probes cannot remove a new address or update a closed tab', () async {
    final presence = RealtimePresence();
    final devices = {'A': phone};
    final updated = phone.copyWith(ip: '192.168.1.21');
    final pending = Completer<bool>();
    final events = <Device>[];
    Future<void> refresh() => presence.refresh(
      discovered: () => devices,
      probe: (d) => d == phone ? pending.future : Future.value(true),
      onResult: (d, alive, changed) => events.add(d),
    );
    final oldProbe = refresh();
    devices['A'] = updated;
    await refresh();
    pending.complete(false);
    await oldProbe;
    expect(events, [updated]);
    expect(presence.isOnline(updated), isTrue);
    final lastProbe = refresh();
    presence.dispose();
    await lastProbe;
    expect(events, [updated]);
  });
}
