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
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_runtime.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/provider/remote/remote_store.dart';
import 'package:localsend_app/provider/settings_provider.dart';
import 'package:localsend_app/util/favorites.dart';
import 'package:localsend_app/util/markdown_helper.dart';
import 'package:localsend_app/util/remote_privacy.dart';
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

/// LAN 只有已验证过的独立证书才允许替代远程通道，同名和历史共享证书都不行。
Device? findBoundLan(RemotePeer peer, Iterable<Device> nearby) {
  if (peer.line.isNotEmpty || !peer.bound || !canIdentifyDevice(peer.fingerprint)) return null;
  return nearby.where((d) => d.https && d.ip != null && d.fingerprint.toUpperCase() == peer.fingerprint.toUpperCase()).firstOrNull;
}

class Receiver {
  final String key;
  final String name;
  final Device? lan;
  // 快捷发送必须按弹窗里确认的动作执行。离线目标上线后也不能悄悄把暂存变成即时发送。
  final bool queueOnly;
  final bool personal;
  const Receiver(this.key, this.name, [this.lan, this.queueOnly = false, this.personal = false]);
  factory Receiver.wifi(Device d) => Receiver('wifi:${d.fingerprint}', d.alias, d);
  factory Receiver.remote(RemotePeer peer, [Device? lan]) => Receiver(peer.key, peer.name, lan, false, peer.personal);
  factory Receiver.fromMap(Map<String, dynamic> m) =>
      Receiver(m['key'], m['name'], m['lan'] == null ? null : DeviceMapper.fromJson(m['lan']), false, m['personal'] == true);
  Map<String, dynamic> toMap() => {'key': key, 'name': name, 'lan': remote ? null : lan?.toJson(), if (personal) 'personal': true};
  bool get remote => key.startsWith('remote:');
  bool get disconnected => remote && ferryRemote.ready && ferryRemote.state.byKey(key) == null;
  bool get offline => remote && lan == null && !(ferryRemote.state.available && ferryRemote.state.byKey(key)?.online == true);
  String get channel => lan != null
      ? '局域网'
      : remote
      ? (key.endsWith(':cloud')
            ? (personal ? '个人自建直连' : 'Cloudflare 直连')
            : key.endsWith(':emqx')
            ? 'EMQX 直连'
            : '远程互传')
      : '蓝牙';
  String get subtitle {
    if (remote && lan == null) {
      if (disconnected) return '设备已解绑';
      return offline || queueOnly ? '$channel · 离线，可暂存' : '$channel · 在线';
    }
    return '$channel · ${lan?.ip ?? key.substring(3)}${remote ? ' · 已绑定' : ''}';
  }

  String get recipient => remote || lan == null ? key : RealtimePresence.endpoint(lan!);
  bool get supportsAuto => remote
      ? RegExp(r'^remote:[A-Za-z0-9_-]+:[A-Za-z0-9_-]+(?::cloud|:emqx)?$').hasMatch(key)
      : lan == null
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
  static const _unbound = '原绑定已失效，副本已锁定，不会发送给其他设备';
  static const _inProgress = '远程传输中，可在发送页查看进度';
  static const _interrupted = '上次发送中断，请确认后重试';
  static const _changed = '原传输已变化，请确认后重试';
  final String id;
  final Receiver to;
  final List<CrossFile> files;
  final String text;
  final String ext;
  final String error;
  final String kind;
  // null 未批准；空串表示尚无内核任务；非空时只能恢复这一条已失败的内核任务。
  final String? retryTransfer;
  const Parcel(this.id, this.to, this.files, this.text, this.ext, this.error, [this.kind = '', this.retryTransfer]);
  bool get retryQueued => retryTransfer != null;
  Parcel queueRetry(RemoteState state) => Parcel(id, to, files, text, ext, error, kind, to.remote ? state.sent(id)?.id ?? '' : '');
  Parcel withStatus(String reason, [List<CrossFile>? pending]) => Parcel(id, to, pending ?? files, text, ext, reason, kind);
  bool get locked => to.remote && (error == _unbound || to.disconnected);

  bool canBatchRetry(RemoteState state) {
    if (error.isEmpty || !to.supportsAuto || error == _unbound || hasPrivateFerryText(text)) return false;
    if (error == _interrupted || error == _inProgress || error == _changed || error.contains('待确认') || error.contains('暂停')) return false;
    if (refused(error) || error.contains('拒收') || error.contains('拒绝') || error.contains('取消')) return false;
    final task = to.remote ? state.sent(id) : null;
    if (retryQueued && retryTransfer != (task?.id ?? '')) return false;
    if (to.remote) {
      final peer = state.byKey(to.key);
      if (peer == null) return false;
      if (task != null) return task.needsRetry && task.peer == peer.id && task.id.isNotEmpty && !refused(task.error);
    }
    return true;
  }

  /// 原绑定消失与内核取消可能同时到达。必须先校验绑定代次，才能决定是否清理副本。
  Parcel? syncRemoteStatus(RemoteState state) {
    if (!to.remote) return this;
    final peer = state.byKey(to.key);
    final task = state.sent(id);
    if (peer == null || task != null && task.peer != peer.id) return error == _unbound ? this : withStatus(_unbound);
    if (error == _unbound) return this;
    if (task == null) return retryTransfer?.isNotEmpty == true ? withStatus(_changed) : this;
    if (task.terminal) return null;
    final reason = task.needsRetry ? (task.error.isEmpty ? '远程发送失败，请重试' : task.error) : _inProgress;
    return error == reason && (!retryQueued || canBatchRetry(state)) ? this : withStatus(reason);
  }

  /// 已交给内核的失败或暂停任务只按原 id 继续，局域网恢复不能再创建第二份发送。
  bool useRemoteEngine(Receiver verified, RemoteState state) => verified.remote && (verified.lan == null || state.sent(id) != null);
  String get remoteKind => ext.isNotEmpty
      ? kind == 'clipboardImage'
            ? kind
            : 'realtimeImage'
      : files.isNotEmpty
      ? 'files'
      : const {'text', 'clipboardText'}.contains(kind)
      ? kind
      : 'realtimeText';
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
    if (retryQueued) 'retryTransfer': retryTransfer,
    if (kind.isNotEmpty) 'kind': kind,
    'files': [for (final f in files) f.copyWith(path: p_path.basename(f.path!)).toJson()],
  };
  static Parcel fromMap(Map<String, dynamic> m, Directory dir) {
    final files = <CrossFile>[];
    for (final item in m['files'] as List) {
      final f = CrossFileMapper.fromJson(item);
      if (!RegExp(r'^[0-9a-f-]{36}\.blob$').hasMatch(f.path!)) throw const FormatException('副本路径错误');
      files.add(f.copyWith(path: p_path.join(dir.path, f.path)));
    }
    return Parcel(
      m['id'],
      Receiver.fromMap(m['to']),
      files,
      m['text'],
      m['ext'],
      m['error'],
      m['kind'] as String? ?? '',
      m['retryTransfer'] as String?,
    );
  }
}

class OutboxStore {
  final Directory dir;
  final RemoteStore? remote;
  OutboxStore(this.dir, {this.remote});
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
    final blob = RegExp(r'^[0-9a-f-]{36}\.blob$');
    for (final file in dir.listSync(followLinks: false).whereType<File>()) {
      if (blob.hasMatch(p_path.basename(file.path)) && !keep.contains(file.path)) unawaited(_delete(file));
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
  Parcel? next(Set<String> online) => ClipboardPrivacy.paused
      ? null
      : jobs.where((p) => !p.retryQueued && p.error.isEmpty && !hasPrivateFerryText(p.text) && online.contains(p.to.key) && auto(p.to)).firstOrNull;

  Future<void> enqueue(Receiver to, List<CrossFile> files, {String text = '', String ext = '', String error = '', String kind = ''}) async {
    await createJob(to, files, text: text, ext: ext, error: error, kind: kind);
  }

  Future<Parcel> createJob(Receiver to, List<CrossFile> files, {String text = '', String ext = '', String error = '', String kind = ''}) async {
    if (hasPrivateFerryText(text) ||
        files.any(
          (file) =>
              file.fileType == FileType.text &&
              file.path == null &&
              file.bytes != null &&
              hasPrivateFerryText(utf8.decode(file.bytes!, allowMalformed: true)),
        )) {
      throw const RemoteError('含有部署凭证、邀请码或带密钥的链接，不会写入待发送或中转站。');
    }
    if ((to.remote || to.key == 'local:station') && ext.isEmpty) {
      final clips = files.where((f) => f.fileType == FileType.text && f.path == null && f.bytes != null).toList();
      if (clips.isNotEmpty) {
        if (kind.isEmpty) kind = clips.every((file) => file.name == ferryClipboardFileName) ? 'clipboardText' : 'text';
        files = files.where((file) => !clips.contains(file)).toList();
        text = [if (text.isNotEmpty) text, for (final clip in clips) utf8.decode(clip.bytes!)].join('\n\n');
      }
    }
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
    if (to.remote && utf8.encode(text).length > 64 * 1024) throw const RemoteError('远程文字最多 64 KB，请改存为 Markdown 文件后发送。');
    final copies = <CrossFile>[];
    final created = <File>[];
    try {
      for (final f in files) {
        final dest = File(p_path.join(dir.path, '${_uuid.v4()}.blob'));
        final source = f.path == null
            ? null
            : remote != null
            ? await remote!.sourceFile(f.path!, f.size)
            : File(f.path!);
        await dest.create(exclusive: true);
        created.add(dest);
        if (source != null) {
          await source.openRead().pipe(dest.openWrite());
        } else {
          await dest.writeAsBytes(f.bytes!, flush: true);
        }
        if (await dest.length() != f.size) throw Exception('${f.name} 大小已变化');
        if (ext.isNotEmpty && (f.size <= 0 || f.size > maxRealtimeImageBytes)) throw Exception('图片为空或超过 20 MB');
        copies.add(f.copyWith(path: dest.path, asset: null, thumbnail: null, bytes: null));
      }
      final job = Parcel(_uuid.v4(), to, copies, text, ext, error, kind);
      save(next: [...jobs, job]);
      return job;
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
  PersistenceService? _preferences;

  String displayName(String key, String name) {
    final alias = _preferences?.remoteAlias(key) ?? '';
    return alias.isEmpty ? name : alias;
  }

  late OutboxStore store;
  late OutboxStore station;
  bool stationReady = false;
  late void Function(String) message;
  Timer? _timer;
  bool loaded = false;
  bool _checking = false;
  bool _draining = false;
  bool busy = false;
  String? sending;
  Set<String> ready = {};
  final Set<String> _dismissed = {};
  Parcel? get notice => !loaded
      ? null
      : store.jobs
            .where(
              (job) =>
                  ready.contains(job.to.key) &&
                  !job.locked &&
                  !job.retryQueued &&
                  !inRemoteTransfer(job) &&
                  !_dismissed.contains(job.id) &&
                  job.id != sending &&
                  (job.error.isNotEmpty || !store.auto(job.to)),
            )
            .firstOrNull;

  void dismissNotice(Parcel job) {
    _dismissed.add(job.id);
    notifyListeners();
  }

  void start(Ref ref, void Function(String) message) {
    this.ref = ref;
    this.message = message;
    final preferences = ref.read(persistenceProvider);
    _preferences = preferences;
    final dir = resolveRealtimeBaseDir(portable: preferences.isPortableMode());
    final remote = Platform.isWindows ? ferryRemote.store : null;
    station = OutboxStore(Directory(p_path.join(dir.path, 'station')), remote: remote);
    try {
      station.load();
      stationReady = true;
    } catch (_) {
      stationReady = false;
      message('无法读取中转站，请检查本机数据目录。');
    }
    store = OutboxStore(Directory(p_path.join(dir.path, 'outbox')), remote: remote);
    try {
      store.load();
      loaded = true;
      ferryRemote.removeListener(_onRemoteChanged);
      ferryRemote.addListener(_onRemoteChanged);
      _onRemoteChanged();
      _timer?.cancel();
      _timer = Timer.periodic(const Duration(seconds: 4), (_) => unawaited(check()));
      unawaited(check());
    } catch (e) {
      message('无法读取待发送记录：$e');
    }
  }

  void stop() {
    ferryRemote.removeListener(_onRemoteChanged);
    stationReady = false;
    _timer?.cancel();
    _timer = null;
    loaded = false;
    ready = {};
  }

  bool inRemoteTransfer(Parcel job) {
    final task = job.to.remote ? ferryRemote.state.sent(job.id) : null;
    return !job.locked && task != null && !task.terminal && !task.needsRetry;
  }

  List<Parcel> get retryable => !loaded
      ? const []
      : [
          for (final job in store.jobs)
            if (job.id != sending && !job.retryQueued && !job.locked && job.canBatchRetry(ferryRemote.state)) job,
        ];

  /// 只批准确认对话框打开时展示的那些副本；确认期间被替换、撤销或解绑的项会被排除。
  int queueRetries(Iterable<Parcel> selection) {
    if (!loaded) return 0;
    final allowed = retryable.toSet().intersection(selection.toSet());
    if (allowed.isEmpty) return 0;
    store.save(next: [for (final job in store.jobs) allowed.contains(job) ? job.queueRetry(ferryRemote.state) : job]);
    notifyListeners();
    unawaited(check());
    return allowed.length;
  }

  void cancelRetry(Parcel job) {
    if (!loaded || !job.retryQueued || sending == job.id || !store.jobs.contains(job)) return;
    store.update(job.id, job.withStatus(job.error));
    notifyListeners();
  }

  bool get channelBusy =>
      ref.read(btControllerProvider).busy ||
      ref.read(sendProvider).values.any((s) => s.status == SessionStatus.waiting || s.status == SessionStatus.sending) ||
      ferryRemote.state.tasks.any((t) => !t.receiving && !t.terminal && !t.needsRetry && t.phase != 'paused' && t.phase != 'blocked');

  bool _retryReady(Parcel job) {
    if (!job.retryQueued || !ready.contains(job.to.key) || !job.canBatchRetry(ferryRemote.state)) return false;
    if (job.to.remote && (!ferryRemote.ready || ferryRemote.problem.isNotEmpty)) return false;
    if (job.retryTransfer!.isEmpty) return true;
    // 已交给远程内核的任务即使发现了局域网地址也只恢复原任务。
    return ferryRemote.state.available && ferryRemote.state.byKey(job.to.key)?.online == true && !ferryRemote.busy.contains(job.retryTransfer);
  }

  Future<void> drainRetries() async {
    if (_draining || !loaded) return;
    _draining = true;
    try {
      for (final job in store.jobs.where((p) => p.retryQueued).toList()) {
        if (!loaded || busy || ClipboardPrivacy.paused || channelBusy) break;
        if (store.jobs.contains(job) && _retryReady(job)) await send(job);
      }
    } finally {
      _draining = false;
    }
  }

  void _onRemoteChanged() {
    if (!loaded || !ferryRemote.ready || ferryRemote.problem.isNotEmpty) return;
    final current = ferryRemote.state;
    final auto = store.automatic.where((peer) => !peer.remote || current.byKey(peer.key) != null).toList();
    final next = <Parcel>[];
    var changed = auto.length != store.automatic.length;
    for (final job in store.jobs) {
      final updated = job.syncRemoteStatus(current);
      changed |= !identical(job, updated);
      if (updated != null) next.add(updated);
    }
    if (changed) {
      try {
        store.save(next: next, auto: auto);
      } catch (_) {
        message('无法更新待发送记录，请检查磁盘空间。');
      }
    }
    notifyListeners();
  }

  Future<void> stage(List<CrossFile> files) async {
    if (!stationReady) throw const RemoteError('中转站不可用，请检查本机数据目录。');
    await station.enqueue(const Receiver('local:station', '本机'), files);
    notifyListeners();
  }

  void removeStationParcel(Parcel parcel) {
    station.update(parcel.id, null);
    notifyListeners();
  }

  Future<void> sendFromStation(Parcel parcel, Receiver peer) async {
    if (!loaded || !stationReady || !station.jobs.contains(parcel)) throw const RemoteError('中转内容已变化，请刷新。');
    if (peer.remote && ferryRemote.state.byKey(peer.key) == null) throw const RemoteError('设备已解绑，请重新选择。');
    final job = await store.createJob(peer, parcel.files, text: parcel.text, ext: parcel.ext, kind: parcel.kind);
    notifyListeners();
    if (busy || peer.queueOnly) {
      message('已加入待发送');
      unawaited(check());
    } else {
      await send(job);
    }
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
      for (final peer in ferryRemote.state.targets)
        if (peer.bound) Receiver.remote(peer),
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
    return {
      for (final p in values.reversed)
        if (!p.remote || ferryRemote.ready && ferryRemote.state.byKey(p.key) != null) p.key: p,
    }.values.toList().reversed.toList();
  }

  Future<List<Receiver>> discoverTargets() async {
    if (!loaded) return [];
    final results = await Future.wait(
      peers.map((peer) async {
        final online = await verify(peer);
        if (online != null) return online;
        if (peer.remote && !peer.disconnected) return Receiver(peer.key, peer.name, null, true);
        return null;
      }),
    );
    final bound = {
      for (final peer in results.whereType<Receiver>())
        if (peer.remote && peer.lan != null) RealtimePresence.endpoint(peer.lan!),
    };
    return results.whereType<Receiver>().where((peer) => peer.remote || !bound.contains(peer.recipient)).toList();
  }

  Future<Receiver?> verify(Receiver peer) async {
    if (peer.remote) {
      final bound = ferryRemote.state.byKey(peer.key);
      if (bound == null || ferryRemote.problem.isNotEmpty) return null;
      final lan = findBoundLan(bound, nearby.map((p) => p.lan!));
      if (lan != null && await verifyReceiver(ref, lan) && ferryRemote.state.byKey(peer.key) != null) return Receiver.remote(bound, lan);
      final current = ferryRemote.state.byKey(peer.key);
      return current != null && ferryRemote.state.available && current.online ? Receiver.remote(current) : null;
    }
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
      await drainRetries();
      if (!loaded || busy || _timer == null) return;
      final next = store.next(online);
      if (next != null && !channelBusy) {
        await send(next, automatic: true);
      }
    } catch (e) {
      message('待发送检查失败：$e');
    } finally {
      _checking = false;
    }
  }

  Future<void> enqueue(Receiver peer, List<CrossFile> files, {String text = '', String ext = '', String error = '', String kind = ''}) async {
    if (!loaded) throw const RemoteError('待发送记录尚未加载。');
    if (peer.remote && ferryRemote.state.byKey(peer.key) == null) throw const RemoteError('该设备已解绑。');
    await store.enqueue(peer, files, text: text, ext: ext, error: error, kind: kind);
    notifyListeners();
    unawaited(check());
  }

  void revoke(Parcel p) {
    if (sending == p.id || p.to.remote && ferryRemote.state.sent(p.id) != null) return;
    store.update(p.id, null);
    notifyListeners();
  }

  Future<void> withdraw(Parcel job) async {
    if (sending == job.id) return;
    final task = job.to.remote ? ferryRemote.state.sent(job.id) : null;
    if (task != null) {
      if (!task.terminal) await ferryRemote.command('cancel', {'id': task.id});
      _onRemoteChanged();
      if (job.locked && ferryRemote.state.sent(job.id)?.terminal != false) {
        store.update(job.id, null);
        notifyListeners();
      }
      return;
    }
    revoke(job);
  }

  void setAuto(Receiver peer, bool enabled) {
    if (enabled && peer.remote && ferryRemote.state.byKey(peer.key) == null) throw const RemoteError('设备已解绑，请重新选择。');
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
    final clipboardEpoch = ClipboardPrivacy.generation;
    if (busy || !loaded || job.locked || !store.jobs.contains(job) || inRemoteTransfer(job)) return;
    bool stillApproved() => !job.retryQueued || _retryReady(job) && !channelBusy && ClipboardPrivacy.canSync(clipboardEpoch, job.text);
    if (!stillApproved()) return;
    busy = true;
    sending = job.id;
    notifyListeners();
    var pending = job;
    var marked = false;
    try {
      final target = await verify(job.to);
      if (target == null) {
        if (!job.retryQueued) message('原设备未上线，已保留待发送内容');
        return;
      }
      if (target.key != job.to.key || !loaded || !store.jobs.contains(job) || !stillApproved()) return;
      if (automatic && (!store.auto(target) || !ClipboardPrivacy.canSync(clipboardEpoch, job.text))) return;
      for (final f in job.files) {
        if (!await File(f.path!).exists() || await File(f.path!).length() != f.size) throw Exception('待发送副本缺失，请重新选择');
      }
      if (!loaded || !store.jobs.contains(job) || job.locked || inRemoteTransfer(job) || !stillApproved()) return;
      if (automatic && (!store.auto(target) || !ClipboardPrivacy.canSync(clipboardEpoch, job.text))) return;
      if (target.remote && ferryRemote.state.byKey(target.key) == null) throw const RemoteError('原设备已解绑。');
      // 在真正开始传输之前持久化“已消耗本次授权”，中断后不会再次自动发一遍。
      pending = job.withStatus(Parcel._interrupted);
      store.update(job.id, pending);
      marked = true;
      String? err;
      if (job.useRemoteEngine(target, ferryRemote.state)) {
        await ferryRemote.send(
          target.key,
          RemoteDraft(
            clientId: job.id,
            files: job.files,
            kind: job.remoteKind,
            text: job.text,
          ),
        );
        _onRemoteChanged();
        return;
      }
      if (job.ext.isNotEmpty || job.files.isEmpty) {
        err = await sendRealtime(target, job.text, job.files.firstOrNull, job.ext);
      } else {
        Future<void> checkpoint(List<int> indices) async {
          pending = job.withStatus(Parcel._interrupted, [for (final i in indices) job.files[i]]);
          store.update(job.id, indices.isEmpty && job.text.isEmpty ? null : pending);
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
        if (err == null && job.text.isNotEmpty) {
          await checkpoint(const []);
          err = await sendRealtime(target, job.text, null, '');
        }
      }
      if (err != null && !refused(err)) throw Exception(err);
      if (store.jobs.any((p) => p.id == job.id)) store.update(job.id, null);
      message(err ?? '已发送至 ${target.name}');
    } catch (e) {
      if (store.jobs.contains(marked ? pending : job)) {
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

  Future<String?> sendRealtime(Receiver target, String text, CrossFile? image, String ext, {bool clipboard = false}) async {
    if (target.remote && target.lan == null) {
      try {
        await ferryRemote.send(
          target.key,
          RemoteDraft(
            files: [?image],
            text: text,
            kind: image == null ? (clipboard ? 'clipboardText' : 'realtimeText') : (clipboard ? 'clipboardImage' : 'realtimeImage'),
          ),
        );
        return null;
      } catch (error) {
        return remoteError(error);
      }
    }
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
