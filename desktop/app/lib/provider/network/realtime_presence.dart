import 'dart:async';

import 'package:localsend_isolates/model/device.dart';

/// 发现记录只是候选。离线后保留最后地址，方便手机重新开启接收时自动恢复。
class RealtimePresence {
  static const interval = Duration(seconds: 3);
  final _known = <String, Device>{};
  final _online = <String>{};
  final _checking = <String>{};
  bool _disposed = false;
  Timer? _timer;

  static String endpoint(Device d) => 'wifi:${d.fingerprint}@${d.ip}:${d.port}:${d.https}';

  bool isOnline(Device device) => _online.contains(endpoint(device));

  void start(void Function() refresh, {Duration every = interval}) {
    _timer?.cancel();
    _timer = Timer.periodic(every, (_) => refresh());
    refresh();
  }

  void dispose() {
    _disposed = true;
    _timer?.cancel();
  }

  void forget(Device device) {
    _online.remove(endpoint(device));
  }

  Future<void> refresh({
    required Map<String, Device> Function() discovered,
    required Future<bool> Function(Device) probe,
    required void Function(Device, bool, bool) onResult,
  }) async {
    if (_disposed) return;
    for (final d in discovered().values) {
      if (d.ip == null || d.ip!.isEmpty) continue;
      final old = _known[d.fingerprint];
      if (old != null && endpoint(old) != endpoint(d)) forget(old);
      _known[d.fingerprint] = d;
    }
    await Future.wait(_known.values.toList().map((d) async {
      final key = endpoint(d);
      if (!_checking.add(key)) return;
      try {
        var alive = await probe(d);
        if (!alive && !_disposed && isOnline(d)) {
          // 连续两次失败才下线，单次无线抖动不会切换发送对象。
          await Future<void>.delayed(const Duration(milliseconds: 200));
          if (_disposed) return;
          alive = await probe(d);
        }
        if (_disposed) return;
        final latest = discovered()[d.fingerprint] ?? _known[d.fingerprint];
        if (latest == null || key != endpoint(latest)) return;
        final changed = alive ? _online.add(key) : _online.remove(key);
        onResult(latest, alive, changed);
      } finally {
        _checking.remove(key);
      }
    }));
  }
}
