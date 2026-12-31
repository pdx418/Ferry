import 'dart:async';

import 'package:localsend_app/model/persistence/bt_history_device.dart';
import 'package:localsend_app/provider/bt_provider.dart';
import 'package:localsend_app/provider/receive_history_provider.dart';
import 'package:localsend_isolates/rust/api/bt.dart' as rust_bt;
import 'package:refena_flutter/refena_flutter.dart';
import 'package:test/test.dart';

import '../../mocks.mocks.dart';

class _TestPersistence extends MockPersistenceService {
  List<BtHistoryDevice> stored;

  _TestPersistence([List<BtHistoryDevice>? initial]) : stored = List.of(initial ?? const []);

  @override
  List<BtHistoryDevice> getBtHistory() => List.of(stored);

  @override
  Future<void> setBtHistory(List<BtHistoryDevice>? entries) async {
    stored = List.of(entries!);
  }
}

class _FakeBtLink implements rust_bt.RsBtLink {
  final String alias;
  Stream<rust_bt.RsBtProgress> received = const Stream.empty();
  bool closed = false;
  bool failNextWaitOffer = false;

  _FakeBtLink({this.alias = 'XiaoMi-15'});

  @override
  Future<void> close() async {
    closed = true;
  }

  @override
  void dispose() {
    closed = true;
  }

  @override
  bool get isDisposed => closed;

  @override
  Future<bool> isClosed() async => closed;

  @override
  Future<String> peerAlias() async => alias;

  @override
  Stream<rust_bt.RsBtProgress> receive({required rust_bt.RsBtOffer offer, required String saveDir}) => received;

  @override
  Stream<rust_bt.RsBtProgress> send({required List<rust_bt.RsBtSendItem> items, required String alias}) => const Stream.empty();

  @override
  Future<void> sendAccept({required bool accepted, required String reason}) async {}

  @override
  Future<void> sendHello({required String alias}) async {}

  @override
  Future<rust_bt.RsBtOffer?> waitOffer({required BigInt timeoutMs}) async {
    if (failNextWaitOffer) {
      throw StateError('对端关闭');
    }
    return null;
  }
}

void main() {
  test('a finished file is recorded under its actual path even when a later item fails', () async {
    final link = _FakeBtLink();
    final ctrl = Notifier.test(notifier: BtController(_TestPersistence(), null, (_) async => link, () => true));
    final entries = <AddHistoryEntryAction>[];
    ctrl.notifier.onSaved = (entry) async => entries.add(entry);
    await ctrl.notifier.connect(const rust_bt.RsBtDevice(name: 'phone', address: 'AA:BB:CC:DD:EE:01', connected: true));
    Stream<rust_bt.RsBtProgress> receive() async* {
      for (final direction in ['recv', 'saved']) {
        yield rust_bt.RsBtProgress(
          direction: direction,
          fileName: 'folder/report(1).txt',
          currentIndex: 1,
          fileCount: 2,
          doneBytes: BigInt.from(12),
          totalBytes: BigInt.from(24),
          fraction: 0.5,
        );
      }
      throw StateError('storage full');
    }

    link.received = receive();
    await ctrl.notifier.acceptAndReceive(
      rust_bt.RsBtOffer(
        alias: 'phone',
        files: [
          for (final id in ['1', '2']) rust_bt.RsBtFile(id: id, name: 'report.txt', size: BigInt.from(12)),
        ],
        totalBytes: BigInt.from(24),
        fileCount: 2,
      ),
    );
    final entry = entries.single;
    expect(entry.path, 'folder/report(1).txt');
    expect(entry.fileName, 'report(1).txt');
    expect(entry.fileSize, 12);
    expect(entry.senderAlias, 'phone');
    expect(ctrl.state.resultIsError, isTrue);
    await ctrl.notifier.disconnect();
  });

  test('upsertBtHistory puts latest first and preserves prior alias', () {
    final t1 = DateTime.utc(2026, 12, 18, 10, 0);
    final t2 = DateTime.utc(2026, 12, 18, 11, 0);
    final t3 = DateTime.utc(2026, 12, 18, 12, 0);

    var list = upsertBtHistory(
      const [],
      address: 'aa:bb:cc:dd:ee:01',
      name: 'Phone A',
      alias: 'My Phone',
      now: t1,
    );
    list = upsertBtHistory(
      list,
      address: 'aa:bb:cc:dd:ee:02',
      name: 'Phone B',
      now: t2,
    );
    // Reconnect Phone A without alias -> should keep 'My Phone' and move to index 0
    list = upsertBtHistory(
      list,
      address: 'AA:BB:CC:DD:EE:01',
      name: 'Phone A',
      now: t3,
    );

    expect(list.length, 2);
    expect(list[0].address, 'AA:BB:CC:DD:EE:01');
    expect(list[0].alias, 'My Phone');
    expect(list[1].address, 'AA:BB:CC:DD:EE:02');
  });

  test('selectAutoConnectCandidates strictly uses history order and returns empty for no history', () {
    final paired = [
      const rust_bt.RsBtDevice(name: 'Headphones', address: '11:22:33:44:55:66', connected: true),
      const rust_bt.RsBtDevice(name: 'Phone B', address: 'AA:BB:CC:DD:EE:02', connected: false),
      const rust_bt.RsBtDevice(name: 'Phone A', address: 'aa:bb:cc:dd:ee:01', connected: false),
    ];

    expect(selectAutoConnectCandidates(const [], paired), isEmpty);

    final history = [
      BtHistoryDevice(
        address: 'AA:BB:CC:DD:EE:99', // no longer paired
        name: 'Old Phone',
        lastConnectedAt: DateTime.utc(2026, 12, 18, 12, 0),
      ),
      BtHistoryDevice(
        address: 'AA:BB:CC:DD:EE:01',
        name: 'Phone A',
        lastConnectedAt: DateTime.utc(2026, 12, 18, 11, 0),
      ),
      BtHistoryDevice(
        address: 'AA:BB:CC:DD:EE:02',
        name: 'Phone B',
        lastConnectedAt: DateTime.utc(2026, 12, 18, 10, 0),
      ),
    ];

    final candidates = selectAutoConnectCandidates(history, paired);
    expect(candidates.map((d) => d.name).toList(), ['Phone A', 'Phone B']);
  });

  test('BtController auto-connects from history quietly, pauses on manual disconnect, and saves history', () async {
    final oldTime = DateTime.utc(2026, 12, 18, 10, 0);
    final persistence = _TestPersistence([
      BtHistoryDevice(
        address: 'AA:BB:CC:DD:EE:01',
        name: 'Phone A',
        lastConnectedAt: oldTime,
      ),
    ]);

    var attempt = 0;
    final fakeLink = _FakeBtLink(alias: 'tst-phone');

    final ctrl = Notifier.test(
      notifier: BtController(
        persistence,
        () async => const [
          rust_bt.RsBtDevice(name: 'Headset', address: '11:11:11:11:11:11', connected: true),
          rust_bt.RsBtDevice(name: 'Phone A', address: 'aa:bb:cc:dd:ee:01', connected: false),
        ],
        (mac) async {
          attempt++;
          if (attempt == 1) {
            throw StateError('WSA 10061 · 对方拒绝连接');
          }
          return fakeLink;
        },
        () => true,
        const Duration(milliseconds: 30),
      ),
    );

    // 1st attempt fails silently: no red error shown!
    await ctrl.notifier.tryAutoConnect();
    expect(ctrl.state.connected, isFalse);
    expect(ctrl.state.error, isNull);
    expect(ctrl.state.resultIsError, isFalse);
    expect(attempt, 1);

    // Retry fires after delay and connects
    await Future<void>.delayed(const Duration(milliseconds: 80));
    expect(ctrl.state.connected, isTrue);
    expect(ctrl.state.peerAddress, 'AA:BB:CC:DD:EE:01');
    expect(ctrl.state.peerAlias, 'tst-phone');
    expect(persistence.stored.first.alias, 'tst-phone');
    expect(persistence.stored.first.lastConnectedAt.isAfter(oldTime), isTrue);

    // Manual disconnect pauses auto-reconnect
    await ctrl.notifier.disconnect();
    expect(ctrl.state.connected, isFalse);
    expect(ctrl.state.autoReconnectPaused, isTrue);
    expect(fakeLink.closed, isTrue);

    final attemptsBeforeWait = attempt;
    await Future<void>.delayed(const Duration(milliseconds: 80));
    expect(attempt, attemptsBeforeWait);
  });

  test('BtController removes history cleanly', () async {
    final persistence = _TestPersistence([
      BtHistoryDevice(
        address: 'AA:BB:CC:DD:EE:01',
        name: 'Phone A',
        lastConnectedAt: DateTime.utc(2026, 12, 18, 10, 0),
      ),
    ]);
    final ctrl = Notifier.test(
      notifier: BtController(
        persistence,
        () async => const [],
        (_) async => _FakeBtLink(),
        () => true,
      ),
    );

    expect(ctrl.state.history.length, 1);
    await ctrl.notifier.removeHistory('aa:bb:cc:dd:ee:01');
    expect(ctrl.state.history, isEmpty);
    expect(persistence.stored, isEmpty);
  });
}
