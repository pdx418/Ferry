//! Ferry 蓝牙帧协议。安卓端对应实现见 android/app/src/main/java/com/lsdlite/bt/BtProtocol.kt。
//!
//! # 为什么需要它
//!
//! SPP 是**裸字节流，没有消息边界**。连续发两个文件时，接收方无法知道第一个
//! 在哪里结束。所以必须自己定一层定长头的分帧。
//!
//! ```text
//! +--------+--------+----------+------------------+
//! | magic  | type   | length   | payload          |
//! | 2 byte | 1 byte | 4 byte   | length byte      |
//! | "FB"   |        |  大端    |                  |
//! +--------+--------+----------+------------------+
//! ```
//!
//! `magic` 用来在流错位之后尽早发现，别把半截数据当正文写进文件。

/// 帧头魔数 `"FB"`（Ferry Bluetooth）。
pub const MAGIC: [u8; 2] = [0x46, 0x42];

/// 帧头长度：2 magic + 1 type + 4 length。
pub const HEADER_SIZE: usize = 7;

/// 单个 DATA 帧的数据块大小。
///
/// 受 RFCOMM MTU 硬约束：实测 mtu = 990 字节。取 990 的整数倍（4 倍）
/// 而不是 4096，是为了让每次 write 恰好落在 MTU 边界上，避免
/// 「最后一个不完整的 MTU」这种浪费。
///
/// 实测（5 MB 文件，同一台手机同一台电脑）：
///   32 KB 块 + 每 256 KB flush → 57.0 KB/s
///   4 KB 块 + 每 64 KB flush   → 61.6 KB/s
///
/// 但真正的瓶颈不在块大小，而是 ACL 包类型退化。手机日志显示
/// Android 蓝牙栈在「读取对端特性完成」之前就协商了包类型，
/// 结果 EDR 的 2-DH / 3-DH 高速包被排除，只能用基础 DH1 包。
/// DH1 每次只能带 27 字节。这不是调参能解决的。
pub const CHUNK_SIZE: usize = 3960;

/// 单帧 payload 上限。OFFER 里的清单可能较长，但 4 MB 已远超合理范围。
pub const MAX_PAYLOAD: usize = 4 * 1024 * 1024;

/// 帧类型。
pub mod frame_type {
    /// 建连后第一帧，交换设备名。
    pub const HELLO: u8 = 0x01;
    /// 发起传输：带文件清单（JSON）。
    pub const OFFER: u8 = 0x02;
    /// 回应 OFFER：接受或拒绝。
    pub const ACCEPT: u8 = 0x03;
    /// 文件字节块。
    pub const DATA: u8 = 0x04;
    /// 单个文件传输结束。
    pub const DONE: u8 = 0x05;
    /// 出错说明（UTF-8 文本）。
    pub const ERROR: u8 = 0x06;
    /// 取消整个传输。
    pub const CANCEL: u8 = 0x07;
    /// 接收方确认「整个文件收全了」。
    ///
    /// 没有这个帧就不能安全关闭连接：蓝牙没有 TCP 的优雅关闭，
    /// 发送方 write() 成功只代表数据进了本地 RFCOMM 缓冲。
    /// 实测直接关闭会丢 46% 的数据。
    pub const DONE_ACK: u8 = 0x08;
}

/// 帧类型名，用于日志。
pub fn type_name(t: u8) -> &'static str {
    match t {
        frame_type::HELLO => "HELLO",
        frame_type::OFFER => "OFFER",
        frame_type::ACCEPT => "ACCEPT",
        frame_type::DATA => "DATA",
        frame_type::DONE => "DONE",
        frame_type::ERROR => "ERROR",
        frame_type::CANCEL => "CANCEL",
        frame_type::DONE_ACK => "DONE_ACK",
        _ => "UNKNOWN",
    }
}

/// 自定义 SPP UUID 的原始 16 字节（**大端 / 网络序**）。
///
/// `E691D39A-840D-5D52-AEA2-D276257C6D9A`
/// = uuid5(NAMESPACE_DNS, "ferry-bluetooth.lsdlite.local")
///
/// 与 Android 的 BtServer.kt 共用专属 UUID，避免与其他 SPP 服务占用同一条记录。
///
/// ⚠️ 送进 Winsock 的 `SOCKADDR_BTH.serviceClassId` 用的是**混合字节序**
/// （前 3 段小端、后 2 段大端），由 [`spp_guid_bytes`] 负责转换。
pub const SPP_UUID_BYTES: [u8; 16] = [
    0xE6, 0x91, 0xD3, 0x9A, // time_low
    0x84, 0x0D, // time_mid
    0x5D, 0x52, // time_hi_and_version
    0xAE, 0xA2, // clock_seq_hi_and_reserved, clock_seq_low
    0xD2, 0x76, 0x25, 0x7C, 0x6D, 0x9A, // node
];

/// 把 UUID 转成 Winsock `SOCKADDR_BTH.serviceClassId` 要求的字节序。
///
/// Winsock 的 GUID 布局是 `struct { u32; u16; u16; u8[8] }`，
/// 前三个字段在 x86 上是小端，后 8 字节保持原序。直接 memcpy 大端数组会连不上。
pub fn spp_guid_bytes() -> [u8; 16] {
    let s = SPP_UUID_BYTES;
    [
        s[3], s[2], s[1], s[0], // time_low，小端
        s[5], s[4], // time_mid，小端
        s[7], s[6], // time_hi_and_version，小端
        s[8], s[9], // clock_seq
        s[10], s[11], s[12], s[13], s[14], s[15], // node，原序
    ]
}

/// 编码后的帧头。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Header {
    pub frame_type: u8,
    pub payload_len: u32,
}

/// 把 payload 编码成完整帧。
///
/// 返回 `Err` 当 payload 超过 [`MAX_PAYLOAD`]。
pub fn encode_frame(frame_type: u8, payload: &[u8]) -> Result<Vec<u8>, String> {
    if payload.len() > MAX_PAYLOAD {
        return Err(format!(
            "payload 太大：{} > {}",
            payload.len(),
            MAX_PAYLOAD
        ));
    }
    let mut out = Vec::with_capacity(HEADER_SIZE + payload.len());
    out.extend_from_slice(&MAGIC);
    out.push(frame_type);
    out.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    out.extend_from_slice(payload);
    Ok(out)
}

/// 文本 payload 的便利方法。
pub fn encode_frame_text(frame_type: u8, text: &str) -> Result<Vec<u8>, String> {
    encode_frame(frame_type, text.as_bytes())
}

/// 只解析 7 字节帧头。payload 由调用方按长度再读。
///
/// 返回 `None` 表示 magic 不对或长度非法 —— 两种情况都说明流已错位，
/// 不能继续按它读取。
pub fn parse_header(buf: &[u8]) -> Option<Header> {
    if buf.len() < HEADER_SIZE {
        return None;
    }
    if buf[0] != MAGIC[0] || buf[1] != MAGIC[1] {
        return None;
    }
    let frame_type = buf[2];
    let n = u32::from_be_bytes([buf[3], buf[4], buf[5], buf[6]]);
    // 长度非法也说明流错位
    if n as usize > MAX_PAYLOAD {
        return None;
    }
    Some(Header {
        frame_type,
        payload_len: n,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 对照 Python 的 `frame()`：同样是 "FB" + type + 大端 4 字节长度 + payload。
    ///
    /// 这个测试把期望值硬编码成十六进制，等于把线上格式钉死。
    /// 安卓端改了协议就必须改这里，否则会静默不兼容。
    #[test]
    fn encode_matches_python_wire_format() {
        // frame_text(T_OFFER, "hi") 在 Python 里是：
        //   b"FB" + b"\x02" + b"\x00\x00\x00\x02" + b"hi"
        let got = encode_frame_text(frame_type::OFFER, "hi").unwrap();
        assert_eq!(
            got,
            vec![0x46, 0x42, 0x02, 0x00, 0x00, 0x00, 0x02, b'h', b'i']
        );
        assert_eq!(got.len(), HEADER_SIZE + 2);
    }

    #[test]
    fn encode_empty_payload() {
        // CANCEL 是空 payload，长度字段必须是 0
        let got = encode_frame(frame_type::CANCEL, &[]).unwrap();
        assert_eq!(got, vec![0x46, 0x42, 0x07, 0x00, 0x00, 0x00, 0x00]);
        assert_eq!(got.len(), HEADER_SIZE);
    }

    /// 大长度必须用大端。小端的话 258 会编码成 02 01 00 00，对端读成 0x02010000。
    #[test]
    fn length_is_big_endian() {
        let payload = vec![0u8; 258];
        let got = encode_frame(frame_type::DATA, &payload).unwrap();
        assert_eq!(&got[3..7], &[0x00, 0x00, 0x01, 0x02]);
        // 反过来解析也要对
        let h = parse_header(&got).unwrap();
        assert_eq!(h.payload_len, 258);
    }

    #[test]
    fn parse_header_roundtrip() {
        let payload = b"\xDE\xAD\xBE\xEF";
        let frame = encode_frame(frame_type::DATA, payload).unwrap();
        let h = parse_header(&frame).unwrap();
        assert_eq!(h.frame_type, frame_type::DATA);
        assert_eq!(h.payload_len, 4);
        assert_eq!(&frame[HEADER_SIZE..], payload);
    }

    #[test]
    fn parse_rejects_bad_magic() {
        // 首字节错
        let mut bad = vec![0x00, 0x42, 0x04, 0, 0, 0, 0];
        assert!(parse_header(&bad).is_none());
        // 次字节错
        bad = vec![0x46, 0x00, 0x04, 0, 0, 0, 0];
        assert!(parse_header(&bad).is_none());
    }

    #[test]
    fn parse_rejects_truncated_header() {
        for n in 0..HEADER_SIZE {
            assert!(parse_header(&vec![0x46; n]).is_none(), "长度 {n} 不该通过");
        }
    }

    #[test]
    fn parse_rejects_oversized_length() {
        // 声明超过 MAX_PAYLOAD 的长度 = 流错位
        let mut buf = vec![0x46, 0x42, 0x04];
        buf.extend_from_slice(&((MAX_PAYLOAD + 1) as u32).to_be_bytes());
        assert!(parse_header(&buf).is_none());
    }

    #[test]
    fn encode_rejects_oversized_payload() {
        let payload = vec![0u8; MAX_PAYLOAD + 1];
        assert!(encode_frame(frame_type::DATA, &payload).is_err());
        // 刚好等于上限是允许的
        let ok = vec![0u8; MAX_PAYLOAD];
        assert!(encode_frame(frame_type::DATA, &ok).is_ok());
    }

    /// 每种帧类型都要能往返，防止漏改某个常量。
    #[test]
    fn all_types_roundtrip() {
        for t in [
            frame_type::HELLO,
            frame_type::OFFER,
            frame_type::ACCEPT,
            frame_type::DATA,
            frame_type::DONE,
            frame_type::ERROR,
            frame_type::CANCEL,
            frame_type::DONE_ACK,
        ] {
            let f = encode_frame(t, b"x").unwrap();
            let h = parse_header(&f).unwrap();
            assert_eq!(h.frame_type, t, "type {} 往返失败", type_name(t));
        }
    }

    #[test]
    fn type_names_are_stable() {
        // 日志里用的名字，改了会影响排障对照
        assert_eq!(type_name(frame_type::HELLO), "HELLO");
        assert_eq!(type_name(frame_type::DONE_ACK), "DONE_ACK");
        assert_eq!(type_name(0x99), "UNKNOWN");
    }

    /// Winsock 的 GUID 是混合字节序：前 3 段小端，后 8 字节原序。
    /// 写反了会连不上手机，这个测试把顺序钉死。
    #[test]
    fn spp_guid_is_little_endian_for_first_three_fields() {
        let g = spp_guid_bytes();
        // time_low 0xE691D39A → 9A D3 91 E6
        assert_eq!(&g[0..4], &[0x9A, 0xD3, 0x91, 0xE6]);
        // time_mid 0x840D → 0D 84
        assert_eq!(&g[4..6], &[0x0D, 0x84]);
        // time_hi_and_version 0x5D52 → 52 5D
        assert_eq!(&g[6..8], &[0x52, 0x5D]);
        // 后 8 字节保持原序
        assert_eq!(&g[8..16], &[0xAE, 0xA2, 0xD2, 0x76, 0x25, 0x7C, 0x6D, 0x9A]);
    }

    /// 常量必须和安卓端 / Python 端一致，改任何一个都会两端不通。
    #[test]
    fn constants_match_upstream() {
        assert_eq!(HEADER_SIZE, 7);
        assert_eq!(CHUNK_SIZE, 3960);
        assert_eq!(CHUNK_SIZE, 990 * 4, "CHUNK_SIZE 必须是 RFCOMM MTU 的整数倍");
        assert_eq!(MAX_PAYLOAD, 4 * 1024 * 1024);
        assert_eq!(MAGIC, [b'F', b'B']);
        assert_eq!(frame_type::DONE_ACK, 0x08, "DONE_ACK 在 BtProtocol 里是后加的");
    }
}
