/// 已连接过的蓝牙设备历史记录，用于电脑端启动与断线后按历史自动重连。
class BtHistoryDevice {
  /// 设备蓝牙 MAC 地址（规范化为大写 `AA:BB:CC:DD:EE:FF`）。
  final String address;

  /// Windows 系统蓝牙列表中的设备名。
  final String name;

  /// Ferry HELLO 帧拿到的设备别名（如有）。
  final String? alias;

  /// 最近一次连接或确认在线时间（UTC）。
  final DateTime lastConnectedAt;

  const BtHistoryDevice({
    required this.address,
    required this.name,
    this.alias,
    required this.lastConnectedAt,
  });

  String get normalizedAddress => normalizeBtMac(address);

  String get displayName {
    final trimmedAlias = alias?.trim();
    if (trimmedAlias != null && trimmedAlias.isNotEmpty) {
      return trimmedAlias;
    }
    return name;
  }

  BtHistoryDevice copyWith({
    String? address,
    String? name,
    String? alias,
    bool clearAlias = false,
    DateTime? lastConnectedAt,
  }) {
    return BtHistoryDevice(
      address: address ?? this.address,
      name: name ?? this.name,
      alias: clearAlias ? null : (alias ?? this.alias),
      lastConnectedAt: lastConnectedAt ?? this.lastConnectedAt,
    );
  }

  Map<String, dynamic> toJson() => {
    'address': normalizedAddress,
    'name': name,
    if (alias != null && alias!.trim().isNotEmpty) 'alias': alias!.trim(),
    'lastConnectedAt': lastConnectedAt.toUtc().toIso8601String(),
  };

  factory BtHistoryDevice.fromJson(Map<String, dynamic> json) {
    final rawAddr = (json['address'] as String? ?? '').trim();
    final rawName = (json['name'] as String? ?? '').trim();
    final rawAlias = (json['alias'] as String?)?.trim();
    final rawTime = json['lastConnectedAt'] as String?;
    final parsedTime = rawTime != null ? DateTime.tryParse(rawTime)?.toUtc() : null;
    return BtHistoryDevice(
      address: normalizeBtMac(rawAddr),
      name: rawName.isNotEmpty ? rawName : normalizeBtMac(rawAddr),
      alias: (rawAlias != null && rawAlias.isNotEmpty) ? rawAlias : null,
      lastConnectedAt: parsedTime ?? DateTime.fromMillisecondsSinceEpoch(0, isUtc: true),
    );
  }

  @override
  bool operator ==(Object other) =>
      identical(this, other) ||
      other is BtHistoryDevice &&
          runtimeType == other.runtimeType &&
          normalizedAddress == other.normalizedAddress &&
          name == other.name &&
          alias == other.alias &&
          lastConnectedAt == other.lastConnectedAt;

  @override
  int get hashCode => Object.hash(normalizedAddress, name, alias, lastConnectedAt);
}

String normalizeBtMac(String raw) => raw.trim().toUpperCase();
