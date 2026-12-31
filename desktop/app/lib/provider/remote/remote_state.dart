import 'package:localsend_app/provider/remote/native_bridge.dart';

const int remoteGigabyte = 1000000000;

extension RemoteFields on RemoteJson {
  String string(String key) => this[key] as String? ?? '';
  int number(String key) => (this[key] as num?)?.toInt() ?? 0;
  bool flag(String key) => this[key] == true;
  List<T> entriesOf<T>(String key, T Function(RemoteJson) parse) => List.unmodifiable(
    ((this[key] as List?) ?? const []).cast<RemoteJson>().map(parse),
  );
}

class RemotePeer {
  final String id;
  final String name;
  final String fingerprint;
  final String binding;
  final bool online;
  final bool owner;
  final bool emqx;
  final bool emqxOnly;
  final bool? cloudOnline;
  final bool? emqxOnline;
  final bool emqxPaired;
  final bool inherited;
  final bool personal;
  final String line;

  RemotePeer(RemoteJson json)
    : id = json.string('id'),
      name = json.string('name'),
      line = json.string('line'),
      cloudOnline = json['cloudOnline'] as bool?,
      emqxOnline = json['emqxOnline'] as bool?,
      emqxPaired = json.flag('emqxPaired'),
      inherited = json.flag('inherited'),
      personal = json.flag('personal'),
      fingerprint = json.string('fingerprint'),
      binding = json.string('binding'),
      online = json.flag('online'),
      emqx = json.flag('emqx'),
      emqxOnly = json.flag('emqxOnly'),
      owner = json.flag('owner');

  // 同一台机器解绑再绑定，旧待发和自动发送授权均不能转移到新关系。
  String get bindingKey => 'remote:$id:$binding';
  String get key => line.isEmpty ? bindingKey : '$bindingKey:$line';
  String get channel => switch (line) {
    'cloud' => personal ? '个人自建直连' : 'Cloudflare 直连',
    'emqx' => 'EMQX 直连',
    _ => '远程互传',
  };
  RemotePeer forLine(String route, bool available, {bool personal = false}) => RemotePeer({
    'personal': personal,
    'id': id,
    'binding': binding,
    'name': name,
    'fingerprint': fingerprint,
    'owner': owner,
    'emqxOnly': emqxOnly,
    'emqx': route == 'emqx',
    'line': route,
    'online': available,
    'emqxOnline': emqxOnline,
    'cloudOnline': cloudOnline,
    'emqxPaired': emqxPaired,
    'inherited': inherited,
  });
  bool get bound => id.isNotEmpty && binding.isNotEmpty;
}

/// 服务管理员可撤销成员资格。没有 binding 或传输密钥，不提供收发接口。
class RemoteMember {
  final String id;
  final String name;
  final bool online;
  RemoteMember(RemoteJson json) : id = json.string('id'), name = json.string('name'), online = json.flag('online');
}

class RemotePair {
  final bool emqx;
  final String role;
  final String phase;
  final String code;
  final String digits;
  final String name;
  final int expires;
  final String error;

  RemotePair(RemoteJson json)
    : emqx = json.flag('emqx'),
      role = json.string('role'),
      phase = json.string('phase'),
      code = json.string('code'),
      digits = json.string('digits'),
      name = json.string('name'),
      expires = json.number('expires'),
      error = json.string('error');

  bool get host => role == 'host';
  bool get verifying => phase == 'confirm' && RegExp(r'^[0-9]{6}$').hasMatch(digits);
  bool expired(int now) => phase == 'expired' || (expires > 0 && now >= expires);
}

class RemoteFile {
  final String name;
  final String path;
  final int size;
  final String mime;
  final String sha256;
  final bool duplicate;

  RemoteFile(RemoteJson json)
    : name = json.string('name'),
      path = json.string('path'),
      size = json.number('size'),
      mime = json.string('mime'),
      sha256 = json.string('sha256'),
      duplicate = json.flag('duplicate');
}

class MissingRemoteFileSet extends RemoteError {
  const MissingRemoteFileSet() : super('文件清单已变化，等待重新读取。');
}

class RemoteTask {
  final String id;
  final String clientId;
  final String peer;
  final String name;
  final bool receiving;
  final String kind;
  final String text;
  final int textSize;
  final String phase;
  final String route;
  final String reason;
  final String mapping;
  final String line;
  final bool personal;
  final String error;
  final int total;
  final int done;
  final int speed;
  final int skipped;
  final int created;
  final String fileSet;
  final List<RemoteFile> files;

  RemoteTask(RemoteJson json, {RemoteTask? known})
    : id = json.string('id'),
      clientId = json.string('clientId'),
      peer = json.string('peer'),
      name = json.string('name'),
      receiving = json.string('direction') == 'receive',
      kind = json.string('kind'),
      text = json.string('text'),
      textSize = json.number('textSize'),
      phase = json.string('phase'),
      route = json.string('route'),
      reason = json.string('reason'),
      mapping = json.string('mapping'),
      line = json.string('line'),
      personal = json.flag('personal'),
      error = json.string('error'),
      total = json.number('total'),
      done = json.number('done'),
      speed = json.number('speed'),
      skipped = json.number('skipped'),
      created = json.number('created'),
      fileSet = json.string('fileSet'),
      files = _files(json, known);

  String get blockedHint {
    final message = blockedReason(reason);
    if (phase != 'blocked' || !const {'directOnly', 'relay', 'peerRelay'}.contains(reason)) return message;
    return message +
        switch (mapping) {
          'same' => '两个检测点看到的本机 IPv4 出口地址和端口一致。',
          'portChanged' => '两个检测点看到的本机 IPv4 出口地址相同，端口不同。',
          'addressChanged' => '两个检测点看到的本机 IPv4 出口地址不同。',
          'unstable' => '向同一检测点复测时，本机 IPv4 出口地址或端口发生变化。',
          'different' => '两个检测点看到的本机 IPv4 出口地址或端口不同。',
          'insufficient' => '本机 IPv4 出口检测样本不足。',
          _ => '',
        };
  }

  static List<RemoteFile> _files(RemoteJson json, RemoteTask? known) {
    // 旧内核不提供版本号。新内核只在版本和任务 ID 同时匹配时才允许省略清单。
    final version = json.string('fileSet');
    if (version.isEmpty || json['files'] is List) return json.entriesOf('files', RemoteFile.new);
    if (known == null || known.id != json.string('id') || known.fileSet != version) throw const MissingRemoteFileSet();
    return known.files;
  }

  bool get terminal => const {'done', 'rejected', 'cancelled'}.contains(phase);
  bool get needsRetry => phase == 'failed';
  bool get incoming => receiving && phase == 'incoming';
  bool get liveText => const {'realtimeText', 'clipboardText'}.contains(kind);
  bool get liveImage => const {'realtimeImage', 'clipboardImage'}.contains(kind);
  bool get live => liveText || liveImage;
  bool get duplicate => phase == 'done' && files.isNotEmpty && (files.every((file) => file.duplicate) || (total > 0 && skipped == total));
  double get fraction => phase == 'done'
      ? 1
      : total <= 0
      ? 0
      : (done / total).clamp(0, 1);
  String get contentLabel => kind == 'text'
      ? '文字消息'
      : liveText
      ? '实时文字'
      : liveImage
      ? '实时图片'
      : files.isEmpty
      ? '文件'
      : files.length == 1
      ? files.first.name
      : '${files.first.name} 等 ${files.length} 个文件';
  String get channel {
    final name = switch (line) {
      'cloud' => personal ? '个人自建' : 'Cloudflare',
      'emqx' => 'EMQX',
      _ => '',
    };
    if (name.isEmpty) return routeLabel(route);
    final prefix = personal && line == 'cloud' ? name : '$name ';
    return switch (route) {
      'relay' => '$prefix加密中转',
      'direct' => '$prefix直连',
      _ => name,
    };
  }
}

String routeLabel(String route) => switch (route) {
  'relay' => '加密中转',
  'direct' => '远程直连',
  _ => '远程互传',
};

String blockedReason(String reason) => switch (reason) {
  'offline' => '当前网络不可用，恢复后会继续传输。',
  'disabled' => '远程互传已暂停。在「设置 → 远程互传」开启后可以继续。',
  'mobile' => '当前使用按流量计费的网络，传输已暂停。',
  'relay' => '无法直连，使用加密中转可能产生费用。',
  'directOnly' => '直连未成功，本次没有使用中转，进度已保留。请检查双方的中转设置或切换网络后重试。',
  'limit' => '本月中转已达上限。可改用直连，或在「设置 → 线路用量与限制」查看。',
  'peer' => '正在等待已绑定的设备上线。',
  'peerRelay' => '等待对方允许加密中转。请在另一台设备上确认。',
  'peerMobile' => '等待对方允许使用移动数据或计费网络。',
  'peerLimit' => '对方的中转用量已达上限，正在等待恢复。',
  'peerDisabled' => '对方已暂停远程互传，开启后继续。',
  'peerNetwork' => '对方正在恢复网络连接。',
  'peerWaiting' => '等待对方恢复传输。',
  'network' => '网络发生变化，正在恢复连接。',
  _ => '等待可用通道，进度已保留。',
};

class RemoteLink {
  final String id;
  final String clientId;
  final String name;
  final String path;
  final String url;
  final String pin;
  final String state;
  final String error;
  final String reason;
  final String route;
  final int size;
  final int expires;
  final int left;
  final int times;
  final int done;
  final bool retainSource;

  RemoteLink(RemoteJson json)
    : id = json.string('id'),
      clientId = json.string('clientId'),
      name = json.string('name'),
      path = json.string('path'),
      url = json.string('url'),
      pin = json.string('pin'),
      state = json.string('state'),
      error = json.string('error'),
      reason = json.string('reason'),
      route = json.string('route'),
      size = json.number('size'),
      expires = json.number('expires'),
      left = json.number('left'),
      times = json.number('times'),
      done = json.number('done'),
      retainSource = json.flag('retainSource');

  bool get active => const {'preparing', 'ready', 'downloading'}.contains(state);
  Uri? publicUri(String domain, int now) {
    final uri = Uri.tryParse(url);
    if (uri == null || !{'ready', 'downloading'}.contains(state) || expires <= now || left <= 0) return null;
    if (uri.scheme != 'https' || uri.host.isEmpty || uri.host != domain.toLowerCase() || uri.userInfo.isNotEmpty || uri.port != 443) return null;
    if (uri.path != '/s/$id' || uri.hasQuery || !RegExp(r'^[A-Za-z0-9_-]+$').hasMatch(uri.fragment)) return null;
    return uri;
  }
}

class RemoteState {
  final bool deployed;
  final bool enabled;
  final bool connected;
  final bool cloudConnected;
  final String cloudError;
  final bool emqxOnly;
  final bool emqxConnected;
  final bool emqxChecking;
  final bool emqxPaused;
  final bool cloudPaused;
  final bool emqxRelay;
  final int emqxUsage;
  final int emqxLimit;
  final int emqxPort;
  final String emqxHost;
  final String emqxError;
  final bool personal;
  final String domain;
  final String id;
  final bool owner;
  final bool allowRelay;
  final bool allowMobile;
  final bool online;
  final bool mobile;
  final int usage;
  final int limit;
  final int directBytes;
  final int mobileBytes;
  final String month;
  final String error;
  final String deployStep;
  final List<RemotePeer> peers;
  final List<RemoteMember> otherMembers;
  final List<RemoteTask> tasks;
  final List<RemoteLink> links;
  final RemotePair? pair;
  final RemotePair? cloudPair;
  final RemotePair? emqxPair;
  final String cloudId;
  final String emqxId;

  RemoteState(RemoteJson json, {Map<String, RemoteTask> known = const {}})
    : deployed = json.flag('deployed'),
      enabled = json.flag('enabled'),
      connected = json.flag('connected'),
      cloudConnected = json.containsKey('cloudConnected') ? json.flag('cloudConnected') : json.flag('connected') && !json.flag('emqxOnly'),
      cloudError = json.string('cloudError'),
      emqxOnly = json.flag('emqxOnly'),
      emqxConnected = json.flag('emqxConnected'),
      emqxChecking = json.flag('emqxChecking'),
      emqxPaused = json.flag('emqxPaused'),
      cloudPaused = json.flag('cloudPaused'),
      emqxRelay = json.flag('emqxRelay'),
      emqxUsage = json.number('emqxUsage'),
      emqxLimit = json.containsKey('emqxLimit') ? json.number('emqxLimit') : 250000000,
      emqxPort = json.number('emqxPort'),
      emqxHost = json.string('emqxHost'),
      emqxError = json.string('emqxError'),
      domain = json.string('domain'),
      personal = json.flag('personal'),
      id = json.string('id'),
      owner = json.flag('owner'),
      allowRelay = json.flag('allowRelay'),
      allowMobile = json.flag('allowMobile'),
      online = json.flag('online'),
      mobile = json.flag('mobile'),
      usage = json.number('usage'),
      limit = json.containsKey('limit') ? json.number('limit') : 5 * remoteGigabyte,
      directBytes = json.number('directBytes'),
      mobileBytes = json.number('mobileBytes'),
      month = json.string('month'),
      error = json.string('error'),
      deployStep = json.string('deployStep'),
      peers = json.entriesOf('peers', RemotePeer.new),
      otherMembers = json.flag('owner') ? json.entriesOf('otherMembers', RemoteMember.new) : const [],
      tasks = json.entriesOf('tasks', (item) => RemoteTask(item, known: known[item.string('id')])),
      links = json.entriesOf('links', RemoteLink.new),
      cloudId = json.containsKey('cloudId') ? json.string('cloudId') : (json.flag('emqxOnly') ? '' : json.string('id')),
      emqxId = json.containsKey('emqxId') ? json.string('emqxId') : (json.string('emqxHost').isEmpty ? '' : json.string('id')),
      cloudPair = _pair(json, 'cloudPair'),
      emqxPair = _pair(json, 'emqxPair'),
      pair = _pair(json, 'pair');

  static RemotePair? _pair(RemoteJson json, String field) => json[field] is RemoteJson ? RemotePair(json[field] as RemoteJson) : null;

  RemotePair? pairing(bool domestic) => (domestic ? emqxPair : cloudPair) ?? (pair?.emqx == domestic ? pair : null);

  bool get available => deployed && enabled && connected && online;
  bool get cloudAvailable => available && cloudConnected && !emqxOnly;
  bool get emqxAvailable => available && emqxConnected;
  String get emqxStatus {
    if (emqxHost.isEmpty) return '使用自己的 EMQX 中国站服务，支持配对和直连';
    if (!enabled || emqxPaused) return '已暂停';
    if (!online) return '等待网络恢复';
    if (emqxAvailable) return '已连接 · ${emqxPort == 8084 ? 'WSS 8084' : 'TLS 8883'} · ${emqxRelay ? '中转需确认' : '仅直连'}';
    if (emqxError.isNotEmpty) return emqxError;
    return '正在连接 EMQX';
  }

  double get ratio => limit > 0 ? (usage / limit).clamp(0, 1) : 0;
  double get emqxRatio => emqxLimit > 0 ? (emqxUsage / emqxLimit).clamp(0, 1) : 0;
  int get emqxWarningLevel => emqxRatio >= 1
      ? 2
      : emqxRatio >= .8
      ? 1
      : 0;
  int get warningLevel => ratio >= 1
      ? 2
      : ratio >= 0.8
      ? 1
      : 0;
  late final List<RemotePeer> targets = List.unmodifiable([
    for (final p in peers.where((p) => p.bound))
      if (p.line == 'emqx')
        p.forLine('emqx', emqxAvailable && p.emqxOnline == true)
      else if (p.line == 'cloud')
        p.forLine('cloud', cloudAvailable && p.cloudOnline == true, personal: personal)
      else if (p.cloudOnline == null && p.emqxOnline == null)
        p
      else ...[
        if (!p.emqxOnly && !emqxOnly) p.forLine('cloud', cloudAvailable && p.cloudOnline == true, personal: personal),
        if (p.emqxOnly || p.emqxPaired || p.emqxOnline == true) p.forLine('emqx', emqxAvailable && p.emqxOnline == true),
      ],
  ]);
  RemotePeer? byKey(String key) =>
      targets.where((p) => p.key == key).firstOrNull ?? peers.where((p) => p.bound && !p.inherited && p.bindingKey == key).firstOrNull;
  RemotePeer? byId(String id, [String line = '']) => line.isEmpty
      ? peers.where((p) => p.bound && !p.inherited && p.id == id).firstOrNull
      : targets.where((p) => p.id == id && p.line == line).firstOrNull;
  RemoteTask? task(String id) => tasks.where((t) => t.id == id).firstOrNull;
  RemoteTask? sent(String clientId) => clientId.isEmpty ? null : tasks.where((t) => !t.receiving && t.clientId == clientId).firstOrNull;
}
