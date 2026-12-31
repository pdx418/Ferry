import 'dart:convert';
import 'dart:io';

typedef RemoteHealth = ({bool dns, bool https, bool service, String error});

bool isFerryHealth(String input) {
  try {
    final data = jsonDecode(input);
    return data is Map && data['service'] == 'ferry' && data['version'] == 1 && data['instance'] is String && (data['instance'] as String).isNotEmpty;
  } on FormatException {
    return false;
  }
}

/// 诊断只访问已配置服务的固定路径，采用系统信任链，禁止跳转。
Future<RemoteHealth> checkRemoteHealth(String domain) async {
  var dns = false;
  var https = false;
  final client = HttpClient()
    ..connectionTimeout = const Duration(seconds: 6)
    ..userAgent = 'Ferry/0.6.0';
  try {
    if (domain.length > 253 || !RegExp(r'^[a-zA-Z0-9-]+(?:\.[a-zA-Z0-9-]+)+$').hasMatch(domain)) {
      return (dns: false, https: false, service: false, error: '私人服务地址无效。');
    }
    final addresses = await InternetAddress.lookup(domain).timeout(const Duration(seconds: 6));
    if (addresses.isEmpty) throw const SocketException('DNS');
    dns = true;
    final request = await client.getUrl(Uri.https(domain, '/v1/health')).timeout(const Duration(seconds: 7));
    request.followRedirects = false;
    final response = await request.close().timeout(const Duration(seconds: 8));
    https = true;
    if (response.statusCode != HttpStatus.ok || response.contentLength > 8192) {
      return (dns: dns, https: https, service: false, error: '服务响应异常，请确认域名绑定和部署状态。');
    }
    final bytes = await response
        .fold(<int>[], (buffer, chunk) {
          if (buffer.length + chunk.length > 8192) throw const FormatException();
          return buffer..addAll(chunk);
        })
        .timeout(const Duration(seconds: 6));
    final ok = isFerryHealth(utf8.decode(bytes));
    return (dns: dns, https: https, service: ok, error: ok ? '' : '此地址未返回兼容的 Ferry 服务。');
  } catch (_) {
    return (
      dns: dns,
      https: https,
      service: false,
      error: !dns
          ? '无法解析域名，请检查网络和 DNS。'
          : !https
          ? '无法建立安全连接，请检查网络、证书和系统时间。'
          : '服务检查失败，请稍后重试。',
    );
  } finally {
    client.close(force: true);
  }
}
