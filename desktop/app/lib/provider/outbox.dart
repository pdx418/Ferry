import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'package:flutter/foundation.dart';
import 'package:localsend_app/model/cross_file.dart';
import 'package:localsend_app/provider/bt_provider.dart';
import 'package:localsend_app/provider/device_info_provider.dart';
import 'package:localsend_app/provider/favorites_provider.dart';
import 'package:localsend_app/provider/http_provider.dart';
import 'package:localsend_app/provider/network/nearby_devices_provider.dart';
import 'package:localsend_app/provider/network/realtime_presence.dart';
import 'package:localsend_app/provider/network/send_provider.dart';
import 'package:localsend_app/provider/persistence_provider.dart';
import 'package:localsend_app/provider/realtime_hub_provider.dart';
import 'package:localsend_app/provider/settings_provider.dart';
import 'package:localsend_app/util/favorites.dart';
import 'package:localsend_app/util/markdown_helper.dart';
import 'package:localsend_isolates/model/device.dart';
import 'package:localsend_isolates/model/file_type.dart';
import 'package:localsend_isolates/model/session_status.dart';
import 'package:localsend_isolates/util/rust.dart';
import 'package:path/path.dart' as p_path;
import 'package:refena_flutter/refena_flutter.dart' hide ChangeNotifier;
import 'package:uuid/uuid.dart';

Future<bool> verifyReceiver(Ref ref, Device device) async {
  if (device.ip == null) return false;
  try {
    final client = ref.read(httpProvider).pinnedTo(device.fingerprint, timeoutMs: 800);
    try {
      final local = ref.read(deviceFullInfoProvider);
      final info = local.port > 0 ? local : local.copyWith(port: ref.read(settingsProvider).port);
      final result = await client.register(
        protocol: device.getProtocolType(),
        ip: device.ip!,
        port: device.port,
        payload: info.toRegisterDto(),
      );
      return result.body.token == device.fingerprint;
    } finally {
      client.dispose();
    }
  } catch (_) {
    return false;
  }
}

const _uuid = Uuid();
final ferryBox = FerryOutbox();

class Receiver {
  final String key;
  final String name;
  final Device? lan;
  const Receiver(this.key, this.name, [this.lan]);
  factory Receiver.wifi(Device d) => Receiver('wifi:${d.fingerprint}', d.alias, d);
  factory Receiver.fromMap(Map<String, dynamic> m) => Receiver(m['key'], m['name'], m['lan'] == null ? null : DeviceMapper.fromJson(m['lan']));
  Map<String, dynamic> toMap() => {'key': key, 'name': name, 'lan': lan?.toJson()};
  String get channel => lan == null ? '蓝牙' : 'Wi-Fi';
  String get subtitle => '$channel · ${lan?.ip ?? key.substring(3)}';
  String get recipient => lan == null ? key : RealtimePresence.endpoint(lan!);
  bool get supportsAuto => lan == null
      ? key.startsWith('bt:') && key.length > 3
      : lan!.https && key == 'wifi:${lan!.fingerprint}' && canIdentifyDevice(lan!.fingerprint);

  Receiver resolveNearby(Iterable<Receiver> online) {
    // Keep manual retries on their original endpoint if different phones can share the same certificate.
    if (lan == null || !canIdentifyDevice(lan!.fingerprint)) return this;
    return online.where((p) => p.key == key && p.lan?.https == lan!.https).firstOrNull ?? this;
  }
}

bool refused(String reason) => reason.contains('已拒绝') || reason.contains('对方拒绝了') || reason == '对方已取消' || reason == '传输已取消' || reason == '发送已取消';

class Parcel {
  final String id;
  final Receiver to;
  final List<CrossFile> files;
  final String text;
  final String ext;
  final String error;
  const Parcel(this.id, this.to, this.files, this.text, this.ext, this.error);
  Parcel withStatus(String reason, [List<CrossFile>? pending]) => Parcel(id, to, pending ?? files, text, ext, reason);
  String get title => files.isEmpty
      ? text
      : [
          files.first.name,
          if (files.length > 1) '等 ${files.length} 个文件',
          if (text.isNotEmpty) '· $text',
        ].join(' ');
  Map<String, dynamic> toMap() => {
    'id': id,
    'to': to.toMap(),
    'text': text,
    'ext': ext,
    'error': error,
    'files': [for (final f in files) f.copyWith(path: p_path.basename(f.path!)).toJson()],
  };
  static Parcel fromMap(Map<String, dynamic> m, Directory dir) {
    final files = <CrossFile>[];
    for (final item in m['files'] as List) {
      final f = CrossFileMapper.fromJson(item);
      if (!RegExp(r'^[0-9a-f-]{36}\.blob$').hasMatch(f.path!)) throw const FormatException('副本路径错误');
      files.add(f.copyWith(path: p_path.join(dir.path, f.path)));
    }
    return Parcel(m['id'], Receiver.fromMap(m['to']), files, m['text'], m['ext'], m['error']);
  }
}

class OutboxStore {
  final Directory dir;
  OutboxStore(this.dir);
  File get index => File(p_path.join(dir.path, 'tasks.json'));
  List<Parcel> jobs = [];
  List<Receiver> automatic = [];
  List<Receiver> recent = [];
  String shortcut = 'Ctrl + Alt + F';
  Set<String> get paths => {
    for (final p in jobs)
      for (final f in p.files) f.path!,
  };

  void load() {
    dir.createSync(recursive: true);
    if (index.existsSync()) {
      final m = jsonDecode(index.readAsStringSync());
      jobs = [for (final item in m['jobs']) Parcel.fromMap(item, dir)];
      automatic = [for (final item in m['automatic']) Receiver.fromMap(item)];
      recent = [for (final item in m['recent']) Receiver.fromMap(item)];
      shortcut = m['shortcut'];
    }
    final keep = paths;
    for (final file in dir.listSync().whereType<File>()) {
      if (p_path.basename(file.path).endsWith('.blob') && !keep.contains(file.path)) unawaited(_delete(file));
    }
  }

  Future<void> _delete(File file) async {
    try {
      await file.delete();
    } on FileSystemException {
      /* Clean up next launch if still in use. */
    }
  }

  // Index writes are serialized on the UI isolate. Blob copies use streams outside this section.
  void save({List<Parcel>? next, List<Receiver>? auto, List<Receiver>? seen, String? binding}) {
    final temp = File('${index.path}.tmp');
    temp.writeAsStringSync(
      jsonEncode({
        'jobs': [for (final p in next ?? jobs) p.toMap()],
        'automatic': [for (final p in auto ?? automatic) p.toMap()],
        'recent': [for (final p in seen ?? recent) p.toMap()],
        'shortcut': binding ?? shortcut,
      }),
      flush: true,
    );
    temp.renameSync(index.path);
    final old = paths;
    jobs = next ?? jobs;
    automatic = auto ?? automatic;
    recent = seen ?? recent;
    shortcut = binding ?? shortcut;
    for (final path in old.difference(paths)) {
      unawaited(_delete(File(path)));
    }
  }

  void update(String id, Parcel? value) => save(
    next: [
      for (final job in jobs)
        if (job.id != id) job else ?value,
    ],
  );
  bool auto(Receiver peer) => peer.supportsAuto && automatic.any((p) => p.key == peer.key);
  Parcel? next(Set<String> online) => jobs.where((p) => p.error.isEmpty && online.contains(p.to.key) && auto(p.to)).firstOrNull;

  Future<void> enqueue(Receiver to, List<CrossFile> files, {String text = '', String ext = '', String error = ''}) async {
    if (files.length == 1 &&
        files.first.fileType == FileType.text &&
        files.first.path == null &&
        files.first.bytes != null &&
        ext.isEmpty &&
        text.isEmpty) {
      text = utf8.decode(files.first.bytes!);
      files = const [];
    }
    if (files.isEmpty && text.trim().isEmpty) throw const FormatException('没有待发送内容');
    final copies = <CrossFile>[];
    final created = <File>[];
    try {
      for (final f in files) {
        final dest = File(p_path.join(dir.path, '${_uuid.v4()}.blob'));
        created.add(dest);
        if (f.path != null) {
          await File(f.path!).copy(dest.path);
        } else {
          await dest.writeAsBytes(f.bytes!, flush: true);
        }
        if (await dest.length() != f.size) throw Exception('${f.name} 大小已变化');
        if (ext.isNotEmpty && (f.size <= 0 || f.size > maxRealtimeImageBytes)) throw Exception('图片为空或超过 20 MB');
        copies.add(f.copyWith(path: dest.path, asset: null, thumbnail: null, bytes: null));
      }
      save(next: [...jobs, Parcel(_uuid.v4(), to, copies, text, ext, error)]);
    } catch (_) {
      for (final file in created) {
        await _delete(file);
      }
      rethrow;
    }
  }
}

CrossFile snapshotFile({required String name, required int size, String? path, List<int>? bytes, FileType type = FileType.image}) =>
    CrossFile(name: name, fileType: type, size: size, thumbnail: null, asset: null, path: path, bytes: bytes, lastModified: null, lastAccessed: null);

class FerryOutbox extends ChangeNotifier {
  late Ref ref;
  late OutboxStore store;
  late void Function(String) message;
  Timer? _timer;
  bool loaded = false;
  bool _checking = false;
  bool busy = false;
  String? sending;
  Set<String> ready = {};
  final Set<String> _dismissed = {};
  Parcel? get notice => !loaded
      ? null
      : store.jobs
            .where(
              (job) =>
                  ready.contains(job.to.key) && !_dismissed.contains(job.id) && job.id != sending && (job.error.isNotEmpty || !store.auto(job.to)),
            )
            .firstOrNull;

  void dismissNotice(Parcel job) {
    _dismissed.add(job.id);
    notifyListeners();
  }

  void start(Ref ref, void Function(String) message) {
    this.ref = ref;
    this.message = message;
    final dir = resolveRealtimeBaseDir(portable: ref.read(persistenceProvider).isPortableMode());
    store = OutboxStore(Directory(p_path.join(dir.path, 'outbox')));
    try {
      store.load();
      loaded = true;
      _timer?.cancel();
      _timer = Timer.periodic(const Duration(seconds: 4), (_) => unawaited(check()));
      unawaited(check());
    } catch (e) {
      message('无法读取待发送记录：$e');
    }
  }

  void stop() {
    _timer?.cancel();
    _timer = null;
    loaded = false;
    ready = {};
  }

  List<Receiver> get nearby => [
    for (final d in ref.read(nearbyDevicesProvider).devices.values)
      if (d.ip != null && d.fingerprint.isNotEmpty) Receiver.wifi(d),
  ];

  Receiver? get bluetooth {
    final bt = ref.read(btControllerProvider);
    return bt.connected && (bt.peerAddress?.isNotEmpty ?? false) ? Receiver('bt:${bt.peerAddress}', bt.peerAlias ?? '蓝牙手机') : null;
  }

  List<Receiver> get peers {
    final values = <Receiver>[
      ...nearby,
      ?bluetooth,
      ...store.recent,
      for (final f in ref.read(favoritesProvider))
        if (f.fingerprint.isNotEmpty)
          Receiver.wifi(
            Device.empty.copyWith(
              alias: f.alias,
              fingerprint: f.fingerprint,
              ip: f.ip,
              port: f.port,
              https: true,
              channels: [HttpChannel(host: f.ip, port: f.port, https: true)],
            ),
          ),
      for (final b in ref.read(btControllerProvider).history) Receiver('bt:${b.address}', b.displayName),
      ...store.jobs.map((p) => p.to),
      ...store.automatic,
    ];
    return {for (final p in values.reversed) p.key: p}.values.toList().reversed.toList();
  }

  Future<Receiver?> verify(Receiver peer) async {
    if (peer.lan == null) return bluetooth?.key == peer.key ? bluetooth : null;
    final candidate = peer.resolveNearby(nearby);
    return await verifyReceiver(ref, candidate.lan!) ? candidate : null;
  }

  Future<void> check() async {
    if (!loaded || _checking || _timer == null) return;
    _checking = true;
    try {
      final newPeers = nearby
          .take(20)
          .where((p) => !store.recent.any((old) => old.key == p.key && p.recipient == old.recipient && p.name == old.name))
          .toList();
      if (newPeers.isNotEmpty) {
        store.save(seen: [...newPeers, ...store.recent.where((old) => !newPeers.any((p) => p.key == old.key))].take(20).toList());
      }
      final pending = {for (final job in store.jobs) job.to.key: job.to};
      final results = await Future.wait(pending.values.map(verify));
      if (_timer == null) return;
      final online = results.whereType<Receiver>().map((p) => p.key).toSet();
      if (!setEquals(online, ready) || newPeers.isNotEmpty) {
        ready = online;
        notifyListeners();
      }
      if (busy) return;
      _dismissed.retainAll(store.jobs.where((p) => online.contains(p.to.key)).map((p) => p.id));
      final next = store.next(online);
      if (next != null &&
          !ref.read(btControllerProvider).busy &&
          !ref.read(sendProvider).values.any((s) => s.status == SessionStatus.waiting || s.status == SessionStatus.sending)) {
        await send(next, automatic: true);
      }
    } catch (e) {
      message('待发送检查失败：$e');
    } finally {
      _checking = false;
    }
  }

  Future<void> enqueue(Receiver peer, List<CrossFile> files, {String text = '', String ext = '', String error = ''}) async {
    await store.enqueue(peer, files, text: text, ext: ext, error: error);
    notifyListeners();
    unawaited(check());
  }

  void revoke(Parcel p) {
    if (sending == p.id) return;
    store.update(p.id, null);
    notifyListeners();
  }

  void setAuto(Receiver peer, bool enabled) {
    store.save(
      auto: [
        for (final p in store.automatic)
          if (p.key != peer.key) p,
        if (enabled && peer.supportsAuto) peer,
      ],
    );
    notifyListeners();
    unawaited(check());
  }

  Future<void> send(Parcel job, {bool automatic = false}) async {
    if (busy || !store.jobs.contains(job)) return;
    busy = true;
    sending = job.id;
    notifyListeners();
    var pending = job;
    var marked = false;
    try {
      final target = await verify(job.to);
      if (target == null) {
        message('原设备未上线，已保留待发送内容');
        return;
      }
      if (automatic && !store.auto(target)) return;
      pending = job.withStatus('上次发送中断，请确认后重试');
      store.update(job.id, pending);
      marked = true;
      for (final f in job.files) {
        if (!await File(f.path!).exists() || await File(f.path!).length() != f.size) throw Exception('待发送副本缺失，请重新选择');
      }
      String? err;
      if (job.ext.isNotEmpty || job.files.isEmpty) {
        err = await sendRealtime(target, job.text, job.files.firstOrNull, job.ext);
      } else {
        Future<void> checkpoint(List<int> indices) async {
          pending = job.withStatus('上次发送中断，请确认后重试', [for (final i in indices) job.files[i]]);
          store.update(job.id, indices.isEmpty ? null : pending);
          notifyListeners();
        }

        if (target.lan == null) {
          if (bluetooth?.key != target.key) throw Exception('蓝牙连接已变化');
          err = await ref.notifier(btControllerProvider).sendCrossFiles(job.files, onRemaining: checkpoint);
        } else {
          err = await ref
              .notifier(sendProvider)
              .startSession(target: target.lan!, files: job.files, background: true, closeOnError: true, onRemaining: checkpoint);
        }
      }
      if (err != null && !refused(err)) throw Exception(err);
      if (store.jobs.any((p) => p.id == job.id)) store.update(job.id, null);
      message(err ?? '已发送至 ${target.name}');
    } catch (e) {
      if (marked) {
        try {
          store.update(job.id, pending.withStatus(e.toString()));
        } catch (_) {
          message('无法写入待发送记录');
        }
      }
      message('发送失败，已保留未完成项：$e');
    } finally {
      busy = false;
      sending = null;
      notifyListeners();
    }
  }

  Future<String?> sendRealtime(Receiver target, String text, CrossFile? image, String ext) async {
    final hub = ref.notifier(realtimeHubProvider);
    final bt = ref.notifier(btControllerProvider);
    final sender = ref.notifier(sendProvider);
    File? stored;
    try {
      if (image != null) {
        if (image.size > maxRealtimeImageBytes) return '图片超过 20 MB 上限';
        stored = await hub.createStoredImageFile(ext);
        if (image.path != null) {
          await File(image.path!).copy(stored.path);
        } else {
          await stored.writeAsBytes(image.bytes!);
        }
      }
      if (target.lan == null) {
        if (bluetooth?.key != target.key || !bt.state.canSend) return '蓝牙连接已变化或正在传输';
        final ok = stored == null ? await bt.sendClipboardText(text) : await bt.sendRealtimeImage(imageFile: stored, ext: ext, caption: text);
        if (!ok) return bt.state.resultText ?? '蓝牙发送失败';
      } else {
        final bytes = stored == null ? utf8.encode(text) : null;
        final file = stored == null
            ? snapshotFile(name: ferryClipboardFileName, size: bytes!.length, bytes: bytes, type: FileType.text)
            : snapshotFile(name: realtimeImageFileName(ext), size: image!.size, path: stored.path);
        final err = await sender.startSession(
          target: target.lan!,
          files: [file],
          background: true,
          closeOnError: true,
          previewOverride: stored != null && text.isNotEmpty ? text : null,
        );
        if (err != null) return err;
      }
      final saved = stored;
      stored = null;
      try {
        if (saved == null) {
          await hub.addOutgoingText(peerAlias: target.name, channel: target.channel, targetKey: target.recipient, text: text);
        } else {
          await hub.addOutgoingImage(
            peerAlias: target.name,
            channel: target.channel,
            targetKey: target.recipient,
            storedFile: saved,
            imageName: image!.name,
            caption: text,
          );
        }
      } catch (e) {
        message('已发送，写入实时记录失败：$e');
      }
      return null;
    } finally {
      if (stored != null) await store._delete(stored);
    }
  }
}
