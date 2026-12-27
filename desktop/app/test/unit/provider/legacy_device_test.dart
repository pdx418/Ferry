import 'dart:io';

import 'package:localsend_app/model/persistence/favorite_device.dart';
import 'package:localsend_app/provider/network/send_provider.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/util/favorites.dart';
import 'package:localsend_isolates/model/device.dart';
import 'package:test/test.dart';

void main() {
  final old = Device.empty.copyWith(ip: '192.168.1.21', port: 53317, fingerprint: legacySharedFingerprint, https: true);
  final upgraded = old.copyWith(fingerprint: 'A' * 64);
  FavoriteDevice record(Device device) =>
      FavoriteDevice.fromValues(fingerprint: device.fingerprint, ip: device.ip!, port: device.port, alias: 'Saved');

  test('shared identity never selects a saved alias or a trusted sender, even after a case change', () {
    for (final fingerprint in [legacySharedFingerprint, legacySharedFingerprint.toLowerCase(), '']) {
      final phone = old.copyWith(fingerprint: fingerprint);
      final saved = [record(phone)];
      expect(saved.findByFingerprint(fingerprint), isNull);
      expect(saved.findDevice(phone), isNull);
      expect(saved.containsDevice(phone), isFalse);
      expect(saved.containsDevice(upgraded), isFalse);
      expect(saved.single.alias, 'Saved');
      expect(Receiver.wifi(phone).supportsAuto, isFalse);
    }
    final saved = [record(upgraded)];
    expect(saved.containsDevice(upgraded), isTrue);
    expect(saved.findDevice(upgraded)?.alias, 'Saved');
  });

  test('an old saved auto-send stays on disk but cannot run, even for the same IP and name', () async {
    final temp = await Directory.systemTemp.createTemp('ferry_identity_');
    addTearDown(() => temp.delete(recursive: true));
    final store = OutboxStore(temp)..load();
    final peer = Receiver.wifi(old);
    final next = Receiver.wifi(upgraded);
    await store.enqueue(peer, [], text: 'draft');
    store.save(auto: [peer]);
    final restored = OutboxStore(temp)..load();
    expect(restored.automatic.single.key, peer.key);
    expect(restored.jobs.single.text, 'draft');
    expect(restored.jobs.single.to.lan?.ip, old.ip);
    expect(restored.auto(peer), isFalse);
    expect(restored.auto(next), isFalse);
    expect(restored.next({peer.key, next.key}), isNull);
    expect(Receiver(peer.key, 'Saved', upgraded).supportsAuto, isFalse);
    await restored.enqueue(next, [], text: 'confirmed');
    restored.save(auto: [peer, next]);
    expect(restored.next({peer.key, next.key})?.text, 'confirmed');
    expect(const Receiver('bt:01', 'Phone').supportsAuto, isTrue);
  });

  test('manual retries stay on the original shared endpoint while unique devices may move', () {
    for (final phone in [old, upgraded]) {
      final peer = Receiver.wifi(phone);
      final moved = phone.copyWith(ip: '192.168.1.50');
      final expected = phone == old ? phone : moved;
      expect(retryDestination(phone, {phone.fingerprint: moved}), same(expected));
      expect(peer.resolveNearby([Receiver.wifi(moved)]).lan, same(expected));
      expect(peer.resolveNearby([Receiver.wifi(moved.copyWith(https: false))]), same(peer));
    }
  });
}
