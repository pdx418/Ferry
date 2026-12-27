import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:localsend_app/gen/strings.g.dart';
import 'package:localsend_app/model/state/send/send_session_state.dart';
import 'package:localsend_app/model/state/send/sending_file.dart';
import 'package:localsend_app/model/state/send/web/web_send_state.dart';
import 'package:localsend_app/model/state/server/receive_session_state.dart';
import 'package:localsend_app/model/state/server/receiving_file.dart';
import 'package:localsend_app/model/state/server/server_state.dart';
import 'package:localsend_app/pages/progress_page.dart';
import 'package:localsend_app/pages/web_share_page.dart';
import 'package:localsend_app/provider/network/send_provider.dart';
import 'package:localsend_app/provider/network/server/server_provider.dart';
import 'package:localsend_app/provider/persistence_provider.dart';
import 'package:localsend_app/widget/dialogs/cancel_session_dialog.dart';
import 'package:localsend_isolates/model/device.dart';
import 'package:localsend_isolates/model/dto/file_dto.dart';
import 'package:localsend_isolates/model/file_type.dart';
import 'package:localsend_isolates/model/session_status.dart';
import 'package:refena_flutter/addons.dart';
import 'package:refena_flutter/refena_flutter.dart';
import 'package:routerino/routerino.dart';

import '../mocks.mocks.dart';

class _Prefs extends MockPersistenceService {
  final writes = <bool?>[];

  @override
  bool isQuickSaveBluetooth() => false;

  @override
  bool isOpenFilePrompt() => false;

  @override
  bool getShareViaLinkAutoAccept() => false;

  @override
  bool getReceiveViaLinkAutoAccept() => false;

  @override
  Future<void> setReceiveViaLinkAutoAccept(bool? value) async => writes.add(value);

  @override
  Future<void> setShareViaLinkAutoAccept(bool? value) async => writes.add(value);
}

// 只替换底层监听操作，真正执行分享页面和下载权限的初始化。
class _Server extends ServerService {
  final bool listening;
  _Server(this.listening);

  final calls = <String>[];

  @override
  ServerState? init() =>
      listening ? const ServerState(alias: 'pc', port: 53317, https: true, session: null, webSendState: null, webUpload: false, webPin: null) : null;

  @override
  Future<ServerState?> restartServer({
    required String alias,
    required int port,
    required bool https,
    WebSendState? webSendState,
    bool webUpload = false,
    String? webPin,
  }) async {
    calls.add(webUpload ? 'upload' : 'download-${webSendState!.autoAccept}');
    return state;
  }

  @override
  void setWebSendAutoAccept(bool autoAccept) => calls.add('changed-$autoAccept');

  @override
  Future<void> stopServer() async => calls.add('stop');

  @override
  Future<ServerState?> restartServerFromSettings() async {
    calls.add('restore');
    return state;
  }
}

class _Receiver extends ServerService {
  bool cancelled = false;

  @override
  ServerState init() => ServerState(
    alias: 'pc',
    port: 53317,
    https: true,
    session: ReceiveSessionState(
      sessionId: 'incoming',
      status: SessionStatus.sending,
      sender: Device.empty,
      senderAlias: 'phone',
      files: const {
        'a': ReceivingFile(
          file: FileDto(id: 'a', fileName: 'receive.pdf', size: 512, fileType: FileType.pdf, hash: null, preview: null, metadata: null),
          token: 'a',
          desiredName: 'receive.pdf',
          path: null,
          savedToGallery: false,
          errorMessage: null,
        ),
      },
      startTime: null,
      endTime: null,
      destinationDirectory: 'inbox',
      cacheDirectory: '',
      saveToGallery: false,
      createdDirectories: {},
    ),
    webSendState: null,
    webUpload: false,
    webPin: null,
  );

  @override
  void cancelSession() => cancelled = true;
}

class _Sender extends SendNotifier {
  _Sender(this.fileSize);

  final int fileSize;
  String? cancelled;

  @override
  Map<String, SendSessionState> init() => {
    'outgoing': SendSessionState(
      sessionId: 'outgoing',
      remoteSessionId: null,
      background: true,
      status: SessionStatus.sending,
      target: Device.empty,
      files: {
        'b': SendingFile(
          file: FileDto(id: 'b', fileName: 'send.pdf', size: fileSize, fileType: FileType.pdf, hash: null, preview: null, metadata: null),
          token: 'b',
          thumbnail: null,
          asset: null,
          path: null,
          bytes: null,
          errorMessage: null,
        ),
      },
      hashedFileCount: 0,
      startTime: null,
      endTime: null,
      sendingTasks: null,
      errorMessage: null,
    ),
  };

  @override
  void cancelSession(String sessionId) => cancelled = sessionId;
}

void main() {
  for (final (incoming, fileSize) in [(true, 1200), (false, 1200), (false, 0)]) {
    testWidgets(
      'progress shows and cancels only its own concurrent transfer (incoming=$incoming, size=$fileSize)',
      (tester) async {
        final receiver = _Receiver();
        final sender = _Sender(fileSize);
        late GlobalKey<NavigatorState> navigator;
        await tester.pumpWidget(
          RefenaScope(
            overrides: [
              persistenceProvider.overrideWithValue(_Prefs()),
              serverProvider.overrideWithNotifier((_) => receiver),
              sendProvider.overrideWithNotifier((_) => sender),
            ],
            child: Builder(
              builder: (context) {
                navigator = context.read(navigationProvider).key;
                return MaterialApp(
                  theme: ThemeData(inputDecorationTheme: const InputDecorationThemeData(fillColor: Colors.white)),
                  navigatorKey: navigator,
                  home: RouterinoHome(builder: () => const Scaffold()),
                );
              },
            ),
          ),
        );
        unawaited(
          navigator.currentState!.push(
            MaterialPageRoute<void>(
              builder: (_) => ProgressPage(
                showAppBar: true,
                closeSessionOnClose: true,
                sessionId: incoming ? 'incoming' : 'outgoing',
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(find.text(incoming ? t.progressPage.titleReceiving : t.progressPage.titleSending), findsOneWidget);
        expect(find.text(incoming ? 'receive.pdf' : 'send.pdf'), findsOneWidget);
        expect(find.text(incoming ? 'send.pdf' : 'receive.pdf'), findsNothing);
        await tester.tap(find.text(t.general.cancel));
        await tester.pumpAndSettle();
        await tester.tap(find.descendant(of: find.byType(CancelSessionDialog), matching: find.text(t.general.cancel)));
        await tester.pumpAndSettle();
        expect(receiver.cancelled, incoming);
        expect(sender.cancelled, incoming ? isNull : equals('outgoing'));
        expect(find.byType(ProgressPage), findsNothing);
      },
      variant: const TargetPlatformVariant({TargetPlatform.android}),
    );
  }

  for (final listening in [true, false]) {
    for (final upload in [true, false]) {
      testWidgets(
        'web share respects approval settings and restores listener (listening=$listening, upload=$upload)',
        (tester) async {
          final prefs = _Prefs();
          final server = _Server(listening);
          final navigator = GlobalKey<NavigatorState>();
          await tester.pumpWidget(
            RefenaScope(
              overrides: [
                persistenceProvider.overrideWithValue(prefs),
                serverProvider.overrideWithNotifier((_) => server),
              ],
              child: MaterialApp(navigatorKey: navigator, home: const Scaffold()),
            ),
          );
          unawaited(navigator.currentState!.push(MaterialPageRoute<void>(builder: (_) => WebSharePage(files: upload ? null : const []))));
          await tester.pump();
          await tester.pump(const Duration(milliseconds: 450));
          await tester.pump();
          expect(server.calls, [upload ? 'upload' : 'download-false']);
          expect(prefs.writes, isEmpty);
          await tester.binding.handlePopRoute();
          await tester.pump(const Duration(milliseconds: 400));
          await tester.pumpAndSettle();
          expect(server.calls.last, listening ? 'restore' : 'stop');
          expect(find.byType(WebSharePage), findsNothing);
        },
        variant: const TargetPlatformVariant({TargetPlatform.android}),
      );
    }
  }
}
