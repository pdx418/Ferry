// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
import 'package:collection/collection.dart';
import 'package:localsend_app/model/persistence/favorite_device.dart';
import 'package:localsend_isolates/model/device.dart';

// All earlier Ferry Android builds shipped the same TLS certificate.
// Its public fingerprint cannot distinguish one installation from another.
const legacySharedFingerprint = '0C1960524C8982C755DA8A93A2F667610B19F48294E6CAE99354E87DC2E087E3';

bool canIdentifyDevice(String fingerprint) => fingerprint.isNotEmpty && fingerprint.toUpperCase() != legacySharedFingerprint;

extension FavoriteDevicesExt on Iterable<FavoriteDevice> {
  /// Retain the stored record for manual use without trusting the shared certificate.
  FavoriteDevice? findByFingerprint(String fingerprint) {
    if (!canIdentifyDevice(fingerprint)) return null;
    return firstWhereOrNull((e) => e.fingerprint == fingerprint);
  }

  FavoriteDevice? findDevice(Device device) => findByFingerprint(device.fingerprint);

  bool containsDevice(Device device) => findDevice(device) != null;
}
