import 'dart:async';
import 'dart:io';
import 'dart:isolate';

import 'package:collection/collection.dart';
import 'package:flutter/foundation.dart';
import 'package:localsend_app/model/cross_file.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/provider/remote/remote_store.dart';
import 'package:localsend_app/provider/remote/windows_network.dart';
import 'package:localsend_app/util/markdown_helper.dart';
import 'package:path/path.dart' as path;

typedef PublishReceived = Future<List<String>> Function(RemoteTask task, List<String> paths);

/// 常驻在主页，切换页面不影响配对、传输、自动接收和已校验文件的转存。
class RemoteController extends ChangeNotifier {
  final RemoteCall call;
  final List<String>? Function()? readExcludedIps;
  final Set<int>? Function()? readRoutes;
  final RemoteStore store;
  final Future<String> Function() defaultDirectory;
  final PublishReceived publish;
  final void Function(String) notify;
  final Future<void> Function(String id)? revealIncoming;
  RemoteState state = RemoteState({});
  final errors = <String, String>{};
  final busy = <String>{};
  final _completed = <String>{};
  final _prompted = <String>{};
  final _sending = <String>{};
  final _cleaned = <String>{};
  bool ready = false;
  bool foreground = true;
  bool deploying = false;
  bool verifyingEmqx = false;
  Completer<void>? _deploymentStarted;
  bool _closed = false;
  bool _starting = false;
  bool _again = false;
  String problem = '';
  Timer? _timer;
  Future<void>? _refreshing;
  RemoteJson? _previous;
  (String, String)? _identity;
  RemoteNetwork? _network;
  List<String> _excludedIps = const [];
  Set<int>? _routes;

  RemoteController({
    required this.call,
    this.readExcludedIps,
    this.readRoutes,
    required this.store,
    required this.defaultDirectory,
    required this.publish,
    required this.notify,
    this.revealIncoming,
  });

  Future<void> start(String name, String fingerprint, RemoteNetwork network) async {
    if (_starting || _closed || ready) return;
    _starting = true;
    try {
      store.loadSettings();
      final initial = await call('init', {'root': store.engine.absolute.path, 'name': name, 'fingerprint': fingerprint}) as RemoteJson;
      if (_closed) return;
      final restored = RemoteState(initial);
      if (initial.containsKey('tasks') && initial.containsKey('links')) await store.reconcileSources(restored);
      _identity = (name, fingerprint);
      await updateNetwork(network);
      if (_closed) return;
      ready = true;
      _apply(initial, restored: restored);
      await refresh();
      _schedule();
    } catch (e) {
      problem = remoteError(e);
      ready = false;
      if (!_closed) notifyListeners();
    } finally {
      _starting = false;
    }
  }

  Future<void> updateIdentity(String name, String fingerprint) async {
    if (!ready || _identity == (name, fingerprint)) return;
    await call('identity', {'name': name, 'fingerprint': fingerprint});
    _identity = (name, fingerprint);
  }

  Future<void> updateNetwork(RemoteNetwork network, {bool changed = false}) async {
    if (_closed) return;
    final excluded = readExcludedIps?.call() ?? _excludedIps;
    final routes = readRoutes?.call();
    final reset = changed || (_network != null && _network != network);
    final routeChanged = !reset && routes != null && _routes != null && !const SetEquality<int>().equals(routes, _routes);
    if (!reset && !routeChanged && network == _network && const ListEquality<String>().equals(excluded, _excludedIps)) {
      _routes ??= routes;
      return;
    }
    await call('network', {
      'online': network.online,
      'mobile': network.mobile,
      'changed': reset,
      if (routeChanged) 'routeChanged': true,
      'excludedIps': excluded,
    });
    _network = network;
    _excludedIps = excluded;
    if (routes != null || reset) _routes = routes;
  }

  void _schedule() {
    if (_closed || !ready) return;
    _timer?.cancel();
    final active = deploying || verifyingEmqx || state.pair != null || state.deployed;
    final interval = active && foreground ? const Duration(milliseconds: 500) : const Duration(seconds: 2);
    _timer = Timer(interval, () async {
      if (active || deploying || verifyingEmqx || problem.isNotEmpty || state.pair != null || state.deployed) await refresh();
      _schedule();
    });
  }

  /// 只合并相邻轮询。若命令发生在轮询中，旧响应返回后必须再读一次。
  Future<void> refresh() {
    if (_closed || !ready) return Future.value();
    if (_refreshing != null) {
      _again = true;
      return _refreshing!;
    }
    return _refreshing = _poll().whenComplete(() => _refreshing = null);
  }

  Future<void> _poll() async {
    do {
      _again = false;
      try {
        // 每一轮只引用其发起时的不可变清单，不保留已移除的任务或跨进程的缓存。
        final known = {
          for (final task in state.tasks)
            if (task.id.isNotEmpty && task.fileSet.isNotEmpty && task.files.length >= 32) task.id: task,
        };
        final json =
            await call('state', {
                  if (known.isNotEmpty) 'knownFiles': {for (final task in known.values) task.id: task.fileSet},
                })
                as RemoteJson;
        if (_closed) return;
        try {
          _apply(json, known: known);
        } on MissingRemoteFileSet {
          // 只补读一次。若仍然缺少清单，保留上个完整状态，不能用空列表确认收件。
          final full = await call('state') as RemoteJson;
          if (!_closed) _apply(full);
        }
      } catch (e) {
        // 状态查询失败时仍要允许用户尝试取消。
        _releaseCancel();
        final text = remoteError(e);
        if (problem != text && !_closed) {
          problem = text;
          notifyListeners();
        }
      }
    } while (_again && !_closed);
  }

  // 大清单只保留版本号用于深比较，首个完整快照和后续缩略快照不会造成虚假的变化。
  RemoteJson _summary(RemoteJson json) {
    final tasks = json['tasks'] as List?;
    if (tasks == null || tasks.isEmpty) return json;
    return {
      ...json,
      'tasks': [
        for (final task in tasks.cast<RemoteJson>())
          if (task.string('fileSet').isNotEmpty && task.containsKey('files')) (RemoteJson.of(task)..remove('files')) else task,
      ],
    };
  }

  void _apply(RemoteJson json, {RemoteState? restored, Map<String, RemoteTask> known = const {}}) {
    if (deploying && (!json.containsKey('deployStep') || json.string('deployStep').isNotEmpty)) _releaseCancel();
    final summary = _summary(json);
    if (problem.isEmpty && const DeepCollectionEquality().equals(_previous, summary)) return;
    final next = restored ?? RemoteState(json, known: known);
    final old = state;
    _previous = summary;
    problem = '';
    state = next;
    if (next.emqxHost.isNotEmpty &&
        next.emqxWarningLevel > 0 &&
        (old.emqxWarningLevel < next.emqxWarningLevel || old.month != next.month || old.emqxHost != next.emqxHost)) {
      notify(next.emqxWarningLevel == 2 ? 'EMQX 本月估算用量已达上限，仍可尝试直连。' : 'EMQX 本月估算用量已达上限的 80%。');
    }
    if (!next.emqxOnly && next.warningLevel > 0 && (old.warningLevel < next.warningLevel || old.month != next.month)) {
      final line = next.personal ? '个人自建' : 'Cloudflare';
      notify(next.warningLevel == 2 ? '$line 本月中转已达上限，仍可直连。' : '$line 本月加密中转流量已达上限的 80%。');
    }
    final active = next.tasks.map((t) => t.id).toSet();
    errors.removeWhere((id, _) => !active.contains(id));
    _completed.retainAll(active);
    _prompted.retainAll(active);
    for (final previous in old.tasks) {
      if (_retainReceipt(previous) && !active.contains(previous.id)) _forgetReceipt(previous.id);
    }
    for (final task in next.tasks) {
      if (busy.contains(task.id) || errors.containsKey(task.id)) continue;
      if (task.incoming && canAutoReceive(task)) {
        unawaited(accept(task));
      } else if (needsManualReceive(task) && _prompted.add(task.id)) {
        unawaited(_reveal(task.id));
      } else if (task.receiving && task.phase == 'received') {
        unawaited(save(task));
      } else if (task.terminal && !_completed.contains(task.id)) {
        unawaited(_finish(task));
      }
    }
    for (final link in next.links) {
      if (!link.active && !link.retainSource && link.clientId.isNotEmpty) _cleanup(link.clientId);
    }
    _cleaned.retainAll({...next.tasks.map((t) => t.clientId), ...next.links.map((l) => l.clientId)});
    notifyListeners();
  }

  Future<Object?> command(String op, [RemoteJson parameters = const {}]) async {
    if (!ready || _closed) throw RemoteError(problem.isEmpty ? '远程服务尚未就绪。' : problem);
    if (op == 'dismiss' && !_canDismiss(parameters.string('id'))) throw const RemoteError('本机记录尚未保存，请先完成转存。');
    final result = await call(op, parameters);
    await refresh();
    return result;
  }

  // 自动分配地址前只保存服务类型。若进程在部署成功时退出，重启也能从本机状态恢复实际地址。
  String? get revocationTarget {
    final target = store.remindRevocation;
    if (target == 'workers.dev' && state.deployed && state.owner && state.domain.endsWith('.workers.dev')) return state.domain;
    return target;
  }

  void _releaseCancel() {
    final started = _deploymentStarted;
    if (started != null && !started.isCompleted) started.complete();
  }

  // 部署在独立线程启动。过早发出取消会先于 deploy 到达内核，必须等到这一次部署进入状态快照。
  Future<void> cancelDeployment() async {
    final started = _deploymentStarted;
    if (_closed || started == null) return;
    if (!started.isCompleted) await refresh();
    await started.future;
    if (!_closed && identical(started, _deploymentStarted)) await command('cancelDeploy');
  }

  Future<void> configureEmqx(String host, String user, String password) async {
    if (verifyingEmqx || state.pairing(true) != null) throw const RemoteError('请先完成正在进行的验证、部署或配对。');
    verifyingEmqx = true;
    notifyListeners();
    _schedule();
    try {
      await command('configureEmqx', {'host': host.trim(), 'user': user.trim(), 'password': password});
    } finally {
      verifyingEmqx = false;
      if (!_closed) {
        await refresh();
        if (!_closed) notifyListeners();
      }
    }
  }

  Future<void> deploy(RemoteJson parameters) async {
    if (deploying) throw const RemoteError('部署进行中，请稍候。');
    if ((state.deployed && !state.emqxOnly) || state.pairing(false) != null) throw const RemoteError('本机服务或配对状态已变化，请返回远程互传查看。');
    deploying = true;
    _deploymentStarted = Completer<void>();
    _schedule();
    notifyListeners();
    try {
      store.setSettings(remind: parameters['mode'] == 'workers' ? 'workers.dev' : parameters.string('domain'));
      await command('deploy', parameters);
    } finally {
      deploying = false;
      _releaseCancel();
      _deploymentStarted = null;
      if (!_closed) {
        await refresh();
        final target = revocationTarget;
        if (!_closed && target != null && target != store.remindRevocation) {
          try {
            store.setSettings(remind: target);
          } on FileSystemException {
            // 已持久化通用撤销提醒，不因更新地址失败重复部署。
            problem = '无法保存完整的服务地址提醒，请到 Cloudflare 撤销部署 Token。';
          }
        }
        if (!_closed) notifyListeners();
      }
    }
  }

  void dismissReminder() {
    store.setSettings(dismissed: true);
    notifyListeners();
  }

  bool _trusted(RemotePeer peer) =>
      store.automatic.contains(peer.key) ||
      (!peer.inherited && peer.line == (peer.emqxOnly ? 'emqx' : 'cloud') && store.automatic.contains(peer.bindingKey));
  bool get autoReceive => state.targets.isNotEmpty && state.targets.every(_trusted);
  bool receivesOn(String line) {
    final peers = state.targets.where((p) => p.line == line);
    return !store.askDirectory && peers.isNotEmpty && peers.every(_trusted);
  }

  void setReceiveLine(String line, bool enabled) {
    final keys = <String>{
      for (final peer in state.targets)
        if (peer.line == line ? enabled : _trusted(peer)) peer.key,
    };
    store.setSettings(ask: enabled ? false : null, auto: keys);
    notifyListeners();
  }

  void setReceive({bool? automatic, bool? ask}) {
    store.setSettings(
      ask: ask,
      auto: ask == true
          ? <String>{}
          : automatic == null
          ? null
          : {
              if (automatic)
                for (final peer in state.targets)
                  if (peer.bound) peer.key,
            },
    );
    notifyListeners();
  }

  bool canAutoReceive(RemoteTask task) {
    final peer = state.byId(task.peer, task.line);
    if (!task.incoming || !state.enabled || peer == null) return false;
    if (task.live) return true;
    return !store.askDirectory &&
        (task.line.isEmpty
            ? store.automatic.contains(peer.key)
            : state.targets.any((target) => target.id == peer.id && target.line == task.line && _trusted(target)));
  }

  bool needsManualReceive(RemoteTask task) =>
      !_closed &&
      task.incoming &&
      !task.live &&
      !busy.contains(task.id) &&
      state.enabled &&
      state.byId(task.peer, task.line) != null &&
      !canAutoReceive(task);

  Future<void> _reveal(String id) async {
    try {
      await revealIncoming?.call(id);
    } catch (_) {
      // 窗口管理失败时仍保留首页的待接收提示，不阻断接收或持续抢占焦点。
    }
  }

  Future<void> accept(RemoteTask task, {String? directory}) async {
    await _handle(task, () async {
      final binding = state.byId(task.peer, task.line)?.key;
      if (binding == null || state.task(task.id)?.incoming != true) throw const RemoteError('该请求已失效。');
      if (task.liveImage && (task.files.length != 1 || task.files.single.size <= 0 || task.files.single.size > maxRealtimeImageBytes) ||
          (task.liveText || task.kind == 'text') && task.files.isNotEmpty) {
        await call('reject', {'id': task.id});
        throw const RemoteError('消息格式或大小异常，已拒绝接收。');
      }
      final existing = !task.live && task.files.isNotEmpty ? await store.plan(task, directory ?? await defaultDirectory()) : const [];
      if (state.byKey(binding) == null || state.task(task.id)?.incoming != true) throw const RemoteError('该请求已失效。');
      await call('accept', {'id': task.id, if (existing.isNotEmpty) 'existing': existing});
    });
  }

  static Future<List<String>> _saveOutsideUi(RemoteStore store, RemoteTask task) => Isolate.run(() => store.saveFiles(task));

  Future<void> save(RemoteTask task, {String? directory}) async {
    await _handle(task, () async {
      List<String> paths;
      if (store.published(task.id)) {
        paths = store.publishedPaths(task.id);
      } else {
        if (directory != null) await store.plan(task, directory);
        final files = task.live || task.files.isEmpty ? const <String>[] : await _saveOutsideUi(store, task);
        paths = await publish(task, files);
        if (paths.length != task.files.length) throw const RemoteError('转存尚未完成，请重试。');
        store.markPublished(task.id, paths);
      }
      await call('saved', {'id': task.id, 'paths': paths});
    });
  }

  bool _retainReceipt(RemoteTask task) => !task.receiving && task.phase == 'done' && task.kind == 'text';

  bool _requiresPublish(RemoteTask task) => !task.receiving && task.phase == 'done' && (task.live || task.kind == 'text');

  bool _canDismiss(String id) {
    final current = state.task(id);
    if (current == null || !current.terminal || busy.contains(id) || errors.containsKey(id)) return false;
    return !_requiresPublish(current) || _completed.contains(id);
  }

  void _forgetReceipt(String id) {
    try {
      store.forget(id);
    } on FileSystemException {
      // 内核任务已消失。清理失败的回执无需再次发布。
    }
  }

  Future<void> _finish(RemoteTask task, {bool retry = false}) async {
    if (_closed || _completed.contains(task.id) || !busy.add(task.id)) return;
    // 首次处理由 _apply 批量通知。避免重启后为每张已完成的卡片分别重建整个界面。
    if (retry) notifyListeners();
    var deferred = false;
    try {
      if (_requiresPublish(task) && !store.published(task.id)) {
        deferred = true;
        final paths = await publish(task, const []);
        store.markPublished(task.id, paths);
      }
      if (task.live && task.phase == 'done') {
        // 实时内容已经进入原有消息流，不让消息淹没普通文件进度。
        deferred = true;
        await call('dismiss', {'id': task.id});
      }
      // 普通文字完成后仍保留传输卡片，重启时不能把用户删除过的文字重新写进实时页。
      final removed = deferred && ready && state.task(task.id) == null;
      if (!_retainReceipt(task) || removed) _forgetReceipt(task.id);
      if (!removed) _completed.add(task.id);
      if (!task.receiving && task.clientId.isNotEmpty) _cleanup(task.clientId);
    } catch (e) {
      errors[task.id] = remoteError(e);
    } finally {
      busy.remove(task.id);
      if (deferred && !_closed) notifyListeners();
    }
  }

  void _cleanup(String clientId) {
    if (!_cleaned.add(clientId)) return;
    unawaited(
      store.release(clientId).catchError((Object _) {
        _cleaned.remove(clientId);
      }),
    );
  }

  Future<void> _handle(RemoteTask task, Future<void> Function() action) async {
    if (!busy.add(task.id)) return;
    errors.remove(task.id);
    notifyListeners();
    try {
      await action();
    } catch (error) {
      errors[task.id] = remoteError(error);
    } finally {
      busy.remove(task.id);
      if (!_closed) {
        // 此任务可能在等待落盘或命令响应期间已被轮询跳过，强制复核最终状态。
        _previous = null;
        await refresh();
        if (!_closed) notifyListeners();
      }
    }
  }

  Future<void> act(RemoteTask task, String op, [RemoteJson args = const {}]) async {
    if (op == 'dismiss' && !_canDismiss(task.id)) return;
    await _handle(task, () async {
      await call(op, {...args, 'id': task.id});
      if (op == 'dismiss') _forgetReceipt(task.id);
    });
  }

  Future<void> retryPublish(RemoteTask task) async {
    if (busy.contains(task.id) || !task.terminal || ready && state.task(task.id)?.terminal != true) return;
    errors.remove(task.id);
    await _finish(task, retry: true);
    await refresh();
    if (!_closed) notifyListeners();
  }

  Future<String> send(String key, RemoteDraft draft) async {
    final peer = state.byKey(key);
    if (peer == null || !state.enabled) throw const RemoteError('设备已解绑或远程互传已关闭。');
    final existing = state.sent(draft.clientId);
    if (existing != null) {
      if (existing.peer != peer.id || peer.line.isNotEmpty && peer.line != existing.line) throw const RemoteError('待发设备或线路不符。');
      if (existing.needsRetry) await command('resume', {'id': existing.id});
      return existing.id;
    }
    if (!_sending.add(draft.clientId)) throw const RemoteError('任务已在提交中。');
    try {
      final payload = await store.prepare(draft);
      if (state.byKey(key) == null || !state.enabled) throw const RemoteError('绑定已变更，请重新选择。');
      return await command('send', {...payload, 'peer': peer.id, 'binding': peer.binding, if (peer.line.isNotEmpty) 'line': peer.line}) as String;
    } catch (_) {
      if (state.sent(draft.clientId) == null) await store.release(draft.clientId);
      rethrow;
    } finally {
      _sending.remove(draft.clientId);
    }
  }

  Future<String> share(CrossFile file, {required int ttl, required int times, required bool pin}) async {
    if (!state.cloudAvailable) throw const RemoteError('远程临时链接需要连接 Cloudflare 服务。');
    final draft = RemoteDraft(files: [file], kind: 'share');
    try {
      final data = await store.prepare(draft);
      final item = (data['files'] as List).single as RemoteJson;
      return await command('share', {
            'clientId': draft.clientId,
            'path': item['path'],
            'name': path.posix.basename(item.string('name')),
            'ttl': ttl,
            'times': times,
            'pin': pin,
          })
          as String;
    } catch (_) {
      if (!state.links.any((link) => link.clientId == draft.clientId)) await store.release(draft.clientId);
      rethrow;
    }
  }

  @override
  void dispose() {
    _closed = true;
    _releaseCancel();
    _timer?.cancel();
    super.dispose();
  }
}

Directory privateRemoteDirectory() {
  final appData = Platform.environment['LOCALAPPDATA'];
  if (appData == null || !path.isAbsolute(appData)) throw const RemoteError('找不到 Windows 用户数据目录。');
  return Directory(path.join(appData, 'LocalSend', 'FerryRemote'));
}
