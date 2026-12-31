import 'dart:typed_data';

import 'package:image/image.dart' as img;
import 'package:localsend_app/pages/remote/remote_deploy_page.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_health.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/util/native/remote_qr.dart';
import 'package:test/test.dart';
import 'package:zxing2/qrcode.dart';

void main() {
  test('从二维码截图读取四段 workers.dev 配对码，保留大小写、路径和 URL 片段', () async {
    for (final invite in [
      'ferry://join/ferry.personal.workers.dev/${'a' * 22}/${'b' * 22}/${'QR-0abcXYZ_9' * 3}QRe91_0/1800000000000',
      'https://example.invalid/pair#${'QR-0abcXYZ_9' * 14}',
    ]) {
      final qr = Encoder.encode(invite, ErrorCorrectionLevel.m).matrix!;
      const scale = 4;
      final image = img.Image(width: (qr.width + 8) * scale, height: (qr.height + 8) * scale);
      img.fill(image, color: img.ColorRgb8(255, 255, 255));
      for (var y = 0; y < qr.height; y++) {
        for (var x = 0; x < qr.width; x++) {
          if (qr.get(x, y) == 0) continue;
          final a = (x + 4) * scale;
          final b = (y + 4) * scale;
          img.fillRect(image, x1: a, y1: b, x2: a + scale - 1, y2: b + scale - 1, color: img.ColorRgb8(19, 40, 32));
        }
      }
      expect(await decodePairingQr(img.encodePng(image)), invite);
    }
  });

  test('拒绝无效图片和空白截图', () async {
    for (final data in [Uint8List(0), Uint8List(1024), img.encodePng(img.Image(width: 80, height: 80))]) {
      await expectLater(decodePairingQr(data), throwsA(isA<RemoteError>()));
    }
  });

  test('子域名前缀仅允许 DNS 标签，冲突由部署端检查', () {
    for (final label in ['a', 'ferry', 'x-42', 'www', 'z' * 40]) {
      expect(validServiceLabel(label), true);
    }
    for (final label in ['', 'A', '-a', 'b-', 'x_y', 'www.example', 'z' * 41, 'a/b', 'a.']) {
      expect(validServiceLabel(label), false);
    }
  });

  test('自有域名同时接受前缀和对应的完整子域名，拒绝其他域名、路径和多级前缀', () {
    for (final input in [
      'my-2',
      'MY-2',
      'my-2.example.org',
      '  My-2.EXAMPLE.ORG  ',
      'My-2.Example.Org.',
      'my-2.example.org/',
      'https://My-2.Example.Org',
      'https://My-2.Example.Org/',
      '  HTTPS://My-2.Example.Org./  ',
    ]) {
      expect(serviceHostname(input, 'example.org'), 'my-2.example.org');
    }
    for (final input in [
      '',
      'x.y.example.org',
      'x.example.org.evil',
      'http://x.example.org',
      'https://x',
      'https://x/',
      'x/',
      'x.',
      'https://x.example.org//',
      'x.example.org..',
      'https://x.example.org/path',
      'https://user@x.example.org',
      'https://x.example.org:443/',
      'https://x.example.org:1234',
      'https://x.example.org?link',
      'https://x.example.org/#key',
      'https://x.other.org/',
      'https://x.y.example.org/',
      'https://x%2ey.example.org',
      'https://K.example.org/',
      'x.example.org:80',
      'example.org',
      '.example.org',
    ]) {
      expect(serviceHostname(input, 'example.org'), isNull);
    }
    expect(serviceHostname('one', 'test.example.org'), 'one.test.example.org');
    expect(serviceHostname('one', '${'z' * 248}.org'), isNull);
    for (final zone in ['example', 'bad..org', '-bad.org', 'test.org:443', 'test.org/path', '${'z' * 64}.org']) {
      expect(serviceHostname('one', zone), isNull);
    }
  });

  test('临时链接只允许本机部署的四段 workers.dev 服务地址', () {
    const domain = 'ferry.personal.workers.dev';
    const url = 'https://$domain/s/abc#test-value';
    final link = RemoteLink({'id': 'abc', 'state': 'ready', 'left': 1, 'expires': 101, 'url': url});
    expect(link.publicUri(domain, 100).toString(), url);
    expect(link.publicUri('other.personal.workers.dev', 100), isNull);
    expect(link.publicUri('personal.workers.dev', 100), isNull);
  });

  test('诊断校验服务名、版本与实例，拒绝 HTML 和不兼容响应', () async {
    expect(isFerryHealth('{"service":"ferry","version":1,"instance":"a"}'), true);
    for (final input in ['<html>', '{}', '{"service":"ferry","version":1}', '{"service":"ferry","version":2,"instance":"x"}']) {
      expect(isFerryHealth(input), false);
    }
    expect((await checkRemoteHealth('https://untrusted.invalid/path')).dns, false);
  });
}
