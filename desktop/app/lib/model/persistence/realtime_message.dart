enum RealtimeType { text, image }

enum RealtimeDirection { outgoing, incoming }

/// 「实时」对话流里的一条文字或图片记录（本地持久化最近 100 条）。
class RealtimeMessage {
  final String id;
  final RealtimeDirection direction;
  final String peerAlias;
  final String channel; // 'Wi-Fi' | '蓝牙'
  final RealtimeType type;
  final String text; // 正文或图片配文
  final String? imagePath;
  final String? imageName;
  final int imageSize;
  final String? imageDims;
  final DateTime timestamp;
  final bool failed;
  final String? errorMessage;
  final String? targetKey;
  final bool starred;

  bool matches(String query) {
    final term = query.trim().toLowerCase();
    return term.isEmpty || [text, imageName ?? '', peerAlias].any((value) => value.toLowerCase().contains(term));
  }

  bool needsRetryConfirmation(String destination) => failed && targetKey != destination;

  const RealtimeMessage({
    required this.id,
    required this.direction,
    required this.peerAlias,
    required this.channel,
    required this.type,
    this.text = '',
    this.imagePath,
    this.imageName,
    this.imageSize = 0,
    this.imageDims,
    required this.timestamp,
    this.failed = false,
    this.errorMessage,
    this.targetKey,
    this.starred = false,
  });

  RealtimeMessage copyWith({
    String? targetKey,
    String? peerAlias,
    String? channel,
    bool? failed,
    bool? starred,
    String? errorMessage,
    bool clearError = false,
  }) {
    return RealtimeMessage(
      id: id,
      direction: direction,
      peerAlias: peerAlias ?? this.peerAlias,
      channel: channel ?? this.channel,
      targetKey: targetKey ?? this.targetKey,
      type: type,
      text: text,
      imagePath: imagePath,
      imageName: imageName,
      imageSize: imageSize,
      imageDims: imageDims,
      timestamp: timestamp,
      failed: failed ?? this.failed,
      starred: starred ?? this.starred,
      errorMessage: clearError ? null : (errorMessage ?? this.errorMessage),
    );
  }

  Map<String, dynamic> toJson() => {
    'id': id,
    'direction': direction.name,
    'peerAlias': peerAlias,
    'channel': channel,
    if (targetKey != null) 'targetKey': targetKey,
    'type': type.name,
    'text': text,
    if (imagePath != null) 'imagePath': imagePath,
    if (imageName != null) 'imageName': imageName,
    'imageSize': imageSize,
    if (imageDims != null) 'imageDims': imageDims,
    'timestamp': timestamp.toUtc().toIso8601String(),
    if (failed) 'failed': true,
    if (starred) 'starred': true,
    if (errorMessage != null) 'errorMessage': errorMessage,
  };

  factory RealtimeMessage.fromJson(Map<String, dynamic> json) {
    final dirName = json['direction'] as String? ?? 'incoming';
    final typeName = json['type'] as String? ?? 'text';
    final rawTime = json['timestamp'] as String?;
    return RealtimeMessage(
      id: (json['id'] as String? ?? '').trim(),
      direction: dirName == 'outgoing' ? RealtimeDirection.outgoing : RealtimeDirection.incoming,
      peerAlias: (json['peerAlias'] as String? ?? '未知设备').trim(),
      channel: (json['channel'] as String? ?? 'Wi-Fi').trim(),
      type: typeName == 'image' ? RealtimeType.image : RealtimeType.text,
      text: json['text'] as String? ?? '',
      imagePath: json['imagePath'] as String?,
      imageName: json['imageName'] as String?,
      imageSize: (json['imageSize'] as num?)?.toInt() ?? 0,
      imageDims: json['imageDims'] as String?,
      timestamp: (rawTime != null ? DateTime.tryParse(rawTime)?.toUtc() : null) ?? DateTime.now().toUtc(),
      failed: json['failed'] as bool? ?? false,
      starred: json['starred'] == true,
      errorMessage: json['errorMessage'] as String?,
      targetKey: json['targetKey'] as String?,
    );
  }
}
