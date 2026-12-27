import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/widget/quick_send.dart';

void main() {
  testWidgets('quick send always requires selection and confirmation; cancellation sends nothing', (tester) async {
    const peer = Receiver('bt:1234', 'Android');
    var calls = 0;
    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (context) => Scaffold(
            body: TextButton(
              onPressed: () => showDialog<void>(
                context: context,
                builder: (_) => QuickSendPreview(
                  text: '只有预览',
                  image: null,
                  discover: () async => [peer],
                  submit: (to) async {
                    expect(to, peer);
                    calls++;
                    return null;
                  },
                ),
              ),
              child: const Text('快捷键'),
            ),
          ),
        ),
      ),
    );
    for (final action in ['取消', '确认发送']) {
      await tester.tap(find.text('快捷键'));
      await tester.pumpAndSettle();
      expect(find.text('只有预览'), findsOneWidget);
      expect(tester.widget<FilledButton>(find.byType(FilledButton)).onPressed, isNull);
      await tester.tap(find.text('Android'));
      await tester.pumpAndSettle();
      expect(calls, 0);
      await tester.tap(find.text(action));
      await tester.pumpAndSettle();
    }
    expect(calls, 1);
  });
}
