import 'package:localsend_app/util/markdown_helper.dart';
import 'package:test/test.dart';

void main() {
  group('suggestMarkdownFileName', () {
    test('uses first heading line stripped of #', () {
      final name = suggestMarkdownFileName(
        '# 会议纪要\n- 内容',
        now: DateTime(2026, 12, 18, 21, 0, 0),
      );
      expect(name, '会议纪要.md');
    });

    test('strips forbidden path chars and truncates long titles', () {
      final name = suggestMarkdownFileName(
        '## a/b:c*d?e"f<g>h|1234567890',
        now: DateTime(2026, 12, 18, 21, 0, 0),
      );
      expect(name, 'abcdefgh1234567890.md');
    });

    test('falls back to timestamp when short or Windows reserved', () {
      final dt = DateTime(2026, 12, 18, 21, 5, 9);
      expect(suggestMarkdownFileName('a', now: dt), '笔记-1218-210509.md');
      expect(suggestMarkdownFileName('CON', now: dt), '笔记-1218-210509.md');
      expect(suggestMarkdownFileName('  \n  ', now: dt), '笔记-1218-210509.md');
    });
  });

  group('isHttpUrl', () {
    test('matches standalone http/https urls only', () {
      expect(isHttpUrl('https://github.com/localsend/localsend'), isTrue);
      expect(isHttpUrl('  http://192.168.1.1:8080/a  '), isTrue);
      expect(isHttpUrl('https://a.com 看这个'), isFalse);
      expect(isHttpUrl('普通纯文字'), isFalse);
    });
  });
}
