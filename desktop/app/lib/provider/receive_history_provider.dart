import 'dart:async';

import 'package:localsend_app/model/persistence/receive_history_entry.dart';
import 'package:localsend_app/provider/persistence_provider.dart';
import 'package:localsend_isolates/model/file_type.dart';
import 'package:refena_flutter/refena_flutter.dart';

const _maxHistoryEntries = 5000;

// The async reducer returns before Refena publishes its state. Keep the next
// read behind after() to cover both disk writes and that final publication.
abstract class _HistoryAction extends AsyncReduxAction<ReceiveHistoryService, List<ReceiveHistoryEntry>> {
  final _published = Completer<void>();

  @override
  Future<void> before() {
    final previous = notifier._tail;
    notifier._tail = _published.future;
    return previous;
  }

  @override
  void after() => _published.complete();
}

class SetHistoryLimitAction extends _HistoryAction {
  final int count;
  SetHistoryLimitAction(this.count);
  @override
  Future<List<ReceiveHistoryEntry>> reduce() async {
    await notifier._persistence.setHistoryLimit(count);
    final keep = state.take(count).toList();
    await notifier._persistence.setReceiveHistory(keep);
    return keep;
  }
}

/// This provider stores the history of received files.
/// It automatically saves the history to the device's storage.
final receiveHistoryProvider = ReduxProvider<ReceiveHistoryService, List<ReceiveHistoryEntry>>((ref) {
  return ReceiveHistoryService(ref.read(persistenceProvider));
});

class ReceiveHistoryService extends ReduxNotifier<List<ReceiveHistoryEntry>> {
  final PersistenceService _persistence;
  Future<void> _tail = Future.value();

  ReceiveHistoryService(this._persistence);

  @override
  List<ReceiveHistoryEntry> init() => _persistence.getReceiveHistory();
}

/// Adds a history entry.
class AddHistoryEntryAction extends _HistoryAction {
  final String entryId;
  final String fileName;
  final FileType fileType;
  final String? path;
  final bool savedToGallery;
  final bool isMessage;
  final int fileSize;
  final String senderAlias;
  final DateTime timestamp;

  AddHistoryEntryAction({
    required this.entryId,
    required this.fileName,
    required this.fileType,
    required this.path,
    required this.savedToGallery,
    required this.isMessage,
    required this.fileSize,
    required this.senderAlias,
    required this.timestamp,
  });

  @override
  Future<List<ReceiveHistoryEntry>> reduce() async {
    if (!notifier._persistence.isSaveToHistory()) {
      return state;
    }

    final updated = [
      ReceiveHistoryEntry(
        id: entryId,
        fileName: fileName,
        fileType: fileType,
        path: path,
        savedToGallery: savedToGallery,
        isMessage: isMessage,
        fileSize: fileSize,
        senderAlias: senderAlias,
        timestamp: timestamp,
      ),
      ...state,
    ].take(notifier._persistence.historyLimit).toList();
    await notifier._persistence.setReceiveHistory(updated);
    return updated;
  }
}

/// 批量接收按最新在前写一次。先截断再去重，恢复同一批任务不会重新插入已经淘汰的旧文件。
class AddHistoryBatchAction extends _HistoryAction {
  final List<ReceiveHistoryEntry> entries;

  AddHistoryBatchAction(Iterable<ReceiveHistoryEntry> newestFirst) : entries = List.unmodifiable(newestFirst.take(_maxHistoryEntries));

  @override
  Future<List<ReceiveHistoryEntry>> reduce() async {
    if (!notifier._persistence.isSaveToHistory()) return state;
    final known = state.map((entry) => entry.id).toSet();
    final incoming = entries.take(notifier._persistence.historyLimit).where((entry) => known.add(entry.id)).toList();
    if (incoming.isEmpty) return state;
    final updated = [...incoming, ...state].take(notifier._persistence.historyLimit).toList();
    await notifier._persistence.setReceiveHistory(updated);
    return updated;
  }
}

/// Removes a history entry.
class RemoveHistoryEntryAction extends _HistoryAction {
  final String entryId;

  RemoveHistoryEntryAction(this.entryId);

  @override
  Future<List<ReceiveHistoryEntry>> reduce() async {
    final index = state.indexWhere((e) => e.id == entryId);
    if (index == -1) {
      return state;
    }
    final updated = [...state]..removeAt(index);
    await notifier._persistence.setReceiveHistory(updated);
    return updated;
  }
}

/// Removes all history entries.
class RemoveAllHistoryEntriesAction extends _HistoryAction {
  @override
  Future<List<ReceiveHistoryEntry>> reduce() async {
    await notifier._persistence.setReceiveHistory([]);
    return [];
  }
}
