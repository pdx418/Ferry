import 'dart:async';
import 'dart:io';

import 'package:localsend_app/model/persistence/receive_history_entry.dart';
import 'package:localsend_app/provider/local_ip_provider.dart';
import 'package:localsend_app/provider/realtime_hub_provider.dart';
import 'package:localsend_app/provider/receive_history_provider.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_controller.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/provider/remote/remote_store.dart';
import 'package:localsend_app/provider/remote/windows_network.dart';
import 'package:localsend_app/provider/security_provider.dart';
import 'package:localsend_app/provider/settings_provider.dart';
import 'package:localsend_app/util/markdown_helper.dart';
import 'package:localsend_app/util/native/directories.dart';
import 'package:localsend_app/util/native/platform_check.dart';
import 'package:localsend_app/util/native/tray_helper.dart';
import 'package:localsend_isolates/util/file_path_helper.dart';
import 'package:path/path.dart' as path;
import 'package:refena_flutter/refena_flutter.dart';
import 'package:window_manager/window_manager.dart';

final _bridge = RemoteNativeBridge();
late Ref _app;
void Function(String)? _message;

final ferryRemote = RemoteController(
  call: _bridge.call,
  readExcludedIps: windowsExcludedIps,
  readRoutes: windowsRouteSnapshot,
  store: RemoteStore(Platform.isWindows ? privateRemoteDirectory() : Directory.current),
  defaultDirectory: () async => _app.read(settingsProvider).destination ?? await getDefaultDestinationDirectory(),
  publish: _publishSequentially,
  notify: (text) => _message?.call(text),
  revealIncoming: _revealIncoming,
);

Future<void> _revealIncoming(String id) async {
  if (!checkPlatformHasTray()) return;
  if (await windowManager.isMinimized() || !await windowManager.isVisible() || !await windowManager.isFocused()) {
    final current = ferryRemote.state.task(id);
    if (current != null && ferryRemote.needsManualReceive(current)) await showFromTray();
  }
}

Future<void> startRemote(Ref ref, void Function(String) message) async {
  if (!Platform.isWindows) return;
  _app = ref;
  _message = message;
  await retryRemoteStart();
}

Future<void> retryRemoteStart() => ferryRemote.start(
  _app.read(settingsProvider).alias,
  _app.read(securityProvider).certificateHash,
  windowsNetwork(_app.read(localIpProvider).localIps),
);

Future<void> updateRemoteEnvironment(List<String> ips, {required bool changed}) async {
  if (!ferryRemote.ready) return;
  await ferryRemote.updateNetwork(windowsNetwork(ips), changed: changed);
  await ferryRemote.updateIdentity(_app.read(settingsProvider).alias, _app.read(securityProvider).certificateHash);
}

Future<void> stopRemote() async {
  if (!Platform.isWindows || !ferryRemote.ready) return;
  _message = null;
  ferryRemote.dispose();
  try {
    await _bridge.close().timeout(const Duration(seconds: 3));
  } catch (_) {
    // 退出不能永久卡在断网的会话上，内核会在下一次启动恢复未完成的记录。
  }
}

Future<void> _publishing = Future.value();

/// 本地历史的读改写必须串行，多个任务一同完成时不能互相覆盖。
Future<List<String>> _publishSequentially(RemoteTask task, List<String> paths) {
  final run = _publishing.then((_) => publishRemoteTask(_app, task, paths));
  _publishing = run.then<void>((_) {}, onError: (Object _) {});
  return run;
}

Future<List<String>> publishRemoteTask(Ref ref, RemoteTask task, List<String> paths) async {
  final stamp = DateTime.now().toUtc();
  final id = 'remote-${task.id}';
  if (task.receiving && !task.live && paths.isNotEmpty) {
    final newest = Iterable.generate(paths.length, (offset) {
      final index = paths.length - offset - 1;
      final target = paths[index];
      return ReceiveHistoryEntry(
        id: '$id-$index',
        fileName: path.basename(target),
        fileType: target.guessFileType(),
        path: target,
        savedToGallery: false,
        isMessage: false,
        fileSize: task.files[index].size,
        senderAlias: task.name,
        timestamp: stamp,
      );
    });
    await ref.redux(receiveHistoryProvider).dispatchAsync(AddHistoryBatchAction(newest));
  }
  if (!task.liveImage && task.text.trim().isEmpty) return paths;
  final hub = ref.notifier(realtimeHubProvider);
  await hub.loadFuture;
  final prior = hub.state.messages.where((m) => m.id == id).firstOrNull;
  if (prior != null) {
    if (task.liveImage) {
      final previous = prior.imagePath;
      if (previous == null ||
          !path.equals(path.dirname(previous), hub.imagesDir.path) ||
          !RegExp(r'^[0-9a-fA-F-]{36}\.[a-zA-Z0-9]+$').hasMatch(path.basename(previous))) {
        throw const RemoteError('实时图片副本无效，请删除该条消息后重新转存。');
      }
      await ensureRemoteImage(task.files.single, File(previous));
    }
    await hub.persistMessage(id);
    return task.liveImage ? [prior.imagePath!] : paths;
  }
  final state = ferryRemote.state;
  final key = task.line.isEmpty ? state.byId(task.peer)?.key : state.targets.where((p) => p.id == task.peer && p.line == task.line).firstOrNull?.key;
  if (!task.receiving && task.clientId.startsWith('retry_')) {
    final previous = task.clientId.substring('retry_'.length);
    final old = hub.state.messages.where((m) => m.id == previous).firstOrNull;
    if (old != null) {
      if (old.failed) {
        await hub.updateMessageStatus(previous, failed: false, peerAlias: task.name, channel: task.channel, targetKey: key, durable: true);
      } else {
        await hub.persistMessage(previous);
      }
      return paths;
    }
  }
  if (task.liveImage) {
    final file = task.files.single;
    final src = File(file.path);
    if (file.size <= 0 || file.size > maxRealtimeImageBytes || await src.length() != file.size) throw const RemoteError('实时图片副本无法读取。');
    final dest = await hub.createStoredImageFile(imageExtFromNameOrMime(fileName: file.name, mimeType: file.mime));
    await saveRemoteImage(file, dest);
    final message = task.receiving
        ? await hub.addIncomingImage(
            senderAlias: task.name,
            channel: task.channel,
            imageFile: dest,
            caption: task.text,
            imageName: file.name,
            messageId: id,
          )
        : await hub.addOutgoingImage(
            peerAlias: task.name,
            channel: task.channel,
            storedFile: dest,
            imageName: file.name,
            caption: task.text,
            targetKey: key,
            messageId: id,
          );
    if (message == null) throw const RemoteError('实时图片副本无法读取，请重新转存。');
    return [dest.path];
  }
  if (task.receiving) {
    await hub.addIncomingText(senderAlias: task.name, channel: task.channel, text: task.text, messageId: id);
  } else {
    await hub.addOutgoingText(peerAlias: task.name, channel: task.channel, text: task.text, targetKey: key, messageId: id);
  }
  return paths;
}
