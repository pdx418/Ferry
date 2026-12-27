import 'dart:convert';
import 'dart:io';

import 'package:localsend_app/model/persistence/realtime_message.dart';
import 'package:localsend_app/provider/realtime_hub_provider.dart';
import 'package:localsend_app/util/markdown_helper.dart';
import 'package:path/path.dart' as p_path;
import 'package:refena_flutter/refena_flutter.dart';
import 'package:test/test.dart';

void main() {
  test('favorites survive overflow, clear and restart', () async {
    final tmp = await Directory.systemTemp.createTemp('ferry_rt_star_');
    addTearDown(() => tmp.delete(recursive: true));
    final hub = Notifier.test(notifier: RealtimeHubController(null, tmp));
    await hub.notifier.loadFuture;
    final file = await hub.notifier.createStoredImageFile('png');
    await file.writeAsBytes([1, 2, 3]);
    final item = (await hub.notifier.addOutgoingImage(
      peerAlias: 'PHONE', channel: '蓝牙', storedFile: file, imageName: 'Trips.PNG', caption: '照片',
    ))!;
    await hub.notifier.toggleStar(item.id);
    final star = hub.state.messages.single;
    expect(star.matches('trip') && star.matches('照片') && star.matches('phone'), isTrue);
    final capped = appendRealtimeEntry([star, item], item, maxEntries: 1);
    expect(capped.kept.first.starred, isTrue);
    expect(capped.evicted.single.starred, isFalse);
    await hub.notifier.addIncomingText(senderAlias: 'B', channel: 'Wi-Fi', text: 'abc');
    await hub.notifier.clearAll();
    final loaded = Notifier.test(notifier: RealtimeHubController(null, tmp));
    await loaded.notifier.loadFuture;
    expect(loaded.state.messages.single.starred, isTrue);
    expect(await file.exists(), isTrue);
    await loaded.notifier.toggleStar(item.id);
    await loaded.notifier.clearAll();
    expect(await file.exists(), isFalse);
  });

  test('failed retry confirms a different or unknown target and persists the actual recipient', () async {
    final tmp = await Directory.systemTemp.createTemp('ferry_rt_retry_');
    addTearDown(() => tmp.delete(recursive: true));
    final ctrl = Notifier.test(notifier: RealtimeHubController(null, tmp));
    await ctrl.notifier.loadFuture;
    final msg = (await ctrl.notifier.addOutgoingText(
      peerAlias: 'Phone A', channel: 'Wi-Fi', text: 'hi', targetKey: 'wifi:A', failed: true, errorMessage: 'offline',
    ))!;
    expect(msg.needsRetryConfirmation('wifi:A'), isFalse);
    expect(msg.needsRetryConfirmation('bt:B'), isTrue);
    final legacy = RealtimeMessage.fromJson(msg.toJson()..remove('targetKey'));
    expect(legacy.needsRetryConfirmation('wifi:A'), isTrue);
    await ctrl.notifier.updateMessageStatus(msg.id, failed: false, peerAlias: 'Phone B', channel: '蓝牙', targetKey: 'bt:B');
    final loaded = Notifier.test(notifier: RealtimeHubController(null, tmp));
    await loaded.notifier.loadFuture;
    final sent = loaded.state.messages.single;
    expect(sent.id, msg.id);
    expect(sent.targetKey, 'bt:B');
    expect(sent.peerAlias, 'Phone B');
    expect(sent.channel, '蓝牙');
    expect(sent.failed, isFalse);
    expect(sent.errorMessage, isNull);
  });

  test('realtime image filename and mime helpers', () {
    expect(isRealtimeImageFileName('__ferry_clip_img__.png'), isTrue);
    expect(isRealtimeImageFileName('__ferry_clipboard__.txt'), isFalse);
    expect(realtimeImageFileName('webp'), '__ferry_clip_img__.webp');
    expect(realtimeImageFileName('../bad'), '__ferry_clip_img__.png');
    expect(imageExtFromNameOrMime(mimeType: 'image/jpeg'), 'jpg');
    expect(imageMimeFromExt('png'), 'image/png');
  });

  test('appendRealtimeEntry caps at maxEntries and returns evicted entries', () {
    var list = <RealtimeMessage>[];
    final evictedAll = <RealtimeMessage>[];
    for (var i = 0; i < maxRealtimeEntries + 3; i++) {
      final res = appendRealtimeEntry(
        list,
        RealtimeMessage(
          id: '$i',
          direction: RealtimeDirection.outgoing,
          peerAlias: 'tst',
          channel: 'Wi-Fi',
          type: RealtimeType.text,
          text: 'msg-$i',
          timestamp: DateTime.utc(2026, 12, 19, 12, 0, i % 60),
        ),
      );
      list = res.kept;
      evictedAll.addAll(res.evicted);
    }
    expect(list.length, maxRealtimeEntries);
    expect(list.first.id, '3');
    expect(list.last.id, '${maxRealtimeEntries + 2}');
    expect(evictedAll.map((e) => e.id).toList(), ['0', '1', '2']);
  });

  test('background and filtered incoming messages stay unread until visible or deleted', () async {
    final tmp = await Directory.current.createTemp('ferry_rt_unread_');
    addTearDown(() => tmp.delete(recursive: true));
    final ctrl = Notifier.test(notifier: RealtimeHubController(null, tmp));
    final hub = ctrl.notifier;
    await hub.loadFuture;
    hub.setMessageFilter((m) => m.starred || m.type == RealtimeType.image);
    hub.setViewingTab(true);
    final first = (await hub.addIncomingText(senderAlias: 'a', channel: 'Wi-Fi', text: 'one'))!;
    expect(ctrl.state.unreadCount, 1);
    hub.setViewingTab(false);
    hub.setMessageFilter((m) => m.text == 'two');
    await hub.addIncomingText(senderAlias: 'b', channel: 'Wi-Fi', text: 'two');
    expect(ctrl.state.unreadCount, 2);
    hub.setViewingTab(true);
    expect(ctrl.state.unreadCount, 1);
    expect(ctrl.state.toastIncoming, isNull);
    await hub.addIncomingText(senderAlias: 'b', channel: 'Wi-Fi', text: 'two');
    expect(ctrl.state.unreadCount, 1);
    await hub.deleteMessage(first.id);
    expect(ctrl.state.unreadCount, 0);
    await hub.addIncomingText(senderAlias: 'a', channel: 'Wi-Fi', text: 'three');
    expect(ctrl.state.unreadCount, 1);
    hub.setMessageFilter((_) => true);
    expect(ctrl.state.unreadCount, 0);
  });

  test('RealtimeHubController tracks unread/toast and cleans up deleted image files', () async {
    final tmp = await Directory.systemTemp.createTemp('ferry_rt_test_');
    addTearDown(() async {
      if (await tmp.exists()) await tmp.delete(recursive: true);
    });

    final ctrl = Notifier.test(notifier: RealtimeHubController(null, tmp));
    expect(ctrl.state.autoCopy, isFalse);

    final m1 = await ctrl.notifier.addIncomingText(senderAlias: 'tst', channel: 'Wi-Fi', text: 'hello');
    expect(m1, isNotNull);
    expect(ctrl.state.unreadCount, 1);
    expect(ctrl.state.toastIncoming?.text, 'hello');

    ctrl.notifier.setViewingTab(true);
    expect(ctrl.state.unreadCount, 0);
    expect(ctrl.state.toastIncoming, isNull);

    final img = await ctrl.notifier.createStoredImageFile('png');
    await img.writeAsBytes([1, 2, 3, 4]);
    final m2 = await ctrl.notifier.addOutgoingImage(
      peerAlias: 'tst',
      channel: '蓝牙',
      storedFile: img,
      imageName: 'shot.png',
      caption: 'note',
    );
    expect(m2, isNotNull);
    expect(await img.exists(), isTrue);

    await ctrl.notifier.deleteMessage(m2!.id);
    expect(await img.exists(), isFalse);
    expect(ctrl.state.messages.length, 1);
  });

  test('RealtimeHubController merges messages arriving during async history load', () async {
    final tmp = await Directory.systemTemp.createTemp('ferry_rt_merge_');
    addTearDown(() async {
      if (await tmp.exists()) await tmp.delete(recursive: true);
    });

    final oldMsg = RealtimeMessage(
      id: 'old-1',
      direction: RealtimeDirection.incoming,
      peerAlias: 'tst',
      channel: '蓝牙',
      type: RealtimeType.text,
      text: 'from-disk',
      timestamp: DateTime.utc(2026, 12, 18, 10, 0, 0),
    );
    final historyFile = File(p_path.join(tmp.path, 'history.json'));
    await historyFile.writeAsString(jsonEncode([oldMsg.toJson()]));

    final ctrl = Notifier.test(notifier: RealtimeHubController(null, tmp));
    // 在异步历史加载尚未完成前立即写入一条新消息。
    final newMsg = await ctrl.notifier.addIncomingText(senderAlias: 'tst', channel: 'Wi-Fi', text: 'arrived-early');
    expect(newMsg, isNotNull);

    await ctrl.notifier.loadFuture;
    expect(ctrl.state.messages.map((m) => m.id).toList(), ['old-1', newMsg!.id]);

    // 确认合并后的完整历史已回写磁盘，未丢失旧记录。
    final saved = jsonDecode(await historyFile.readAsString()) as List<dynamic>;
    expect(saved.length, 2);
  });
}
