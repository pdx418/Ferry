//! SPP（RFCOMM）连接与已配对设备枚举。
//!
//! 连接过程：
//! ```text
//! 1. WSASocket(AF_BTH, SOCK_STREAM, BTHPROTO_RFCOMM)
//! 2. 立刻置非阻塞          ← 顺序很重要，见下面说明
//! 3. bind 到本地（btAddr = 0, port = BT_PORT_ANY）
//! 4. connect 到远端（btAddr = 手机 MAC, serviceClassId = Ferry 的 SPP UUID）
//! 5. 等连接完成（带超时）
//! ```
//!
//! 第 2 步必须在第 4 步之前。踩过的坑：先 connect 再设非阻塞，`connect`
//! 就完全没有超时，手机不在范围时进程无限挂住（实测跑了 10 分钟没退出）。

#![cfg(target_os = "windows")]

use std::mem::size_of;

// SOCKADDR_BTH / AF_BTH 都在 Devices::Bluetooth，不在 Networking::WinSock。
// （WinSock 模块里没有它们，这么写编译会报 E0432 unresolved import。）
use windows_sys::Win32::Devices::Bluetooth::{AF_BTH, SOCKADDR_BTH};
use windows_sys::Win32::Networking::WinSock::{
    bind, closesocket, connect, WSAGetLastError, SOCKADDR, SOCKET_ERROR, WSAEWOULDBLOCK,
};

use super::protocol::spp_guid_bytes;
use super::win_socket::{self, wsa_reason, BtSocket, SocketError};

/// `BT_PORT_ANY`：让协议栈自己选一个 RFCOMM 通道号。
pub const BT_PORT_ANY: u32 = 0xFFFF_FFFF;

/// 连接超时。手机不在范围内时 `connect` 会卡很久，必须限时。
const CONNECT_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(30);

/// 把 `"AA:BB:CC:DD:EE:FF"` 转成 Winsock 要的 48 位整数。
///
/// 字节序：蓝牙地址在线路上是小端的（最低字节在前）。
/// `AA:BB:CC:DD:EE:FF` 对应的 u64 是 `0x0000_FFEE_DDCC_BBAA`。
///
/// 这个转换写反了会「连不上但没有任何报错」，很难查。
pub fn parse_mac(s: &str) -> Result<u64, String> {
    let cleaned: String = s
        .chars()
        .filter(|c| c.is_ascii_hexdigit())
        .collect::<String>()
        .to_ascii_uppercase();

    if cleaned.len() != 12 {
        return Err(format!(
            "MAC 地址格式不对：{s:?}（需要 12 个十六进制字符，如 AA:BB:CC:DD:EE:FF）"
        ));
    }

    // 按小端拼：从左到右是低字节到高字节
    let mut value: u64 = 0;
    for i in 0..6 {
        let byte = u8::from_str_radix(&cleaned[i * 2..i * 2 + 2], 16)
            .map_err(|e| format!("MAC 解析失败：{e}"))?;
        value |= (byte as u64) << (8 * i);
    }
    Ok(value)
}

/// 反向：把 u64 变回可读的 MAC 字符串。
pub fn format_mac(value: u64) -> String {
    let b: Vec<String> = (0..6)
        .map(|i| format!("{:02X}", (value >> (8 * i)) & 0xFF))
        .collect();
    b.join(":")
}

/// 构造本端地址（`btAddr = 0`，端口任意）。
fn local_addr() -> SOCKADDR_BTH {
    SOCKADDR_BTH {
        addressFamily: AF_BTH,
        btAddr: 0,
        serviceClassId: guid_from_bytes([0u8; 16]),
        port: BT_PORT_ANY,
    }
}

/// 构造远端地址。
fn remote_addr(mac: u64) -> SOCKADDR_BTH {
    SOCKADDR_BTH {
        addressFamily: AF_BTH,
        btAddr: mac,
        serviceClassId: guid_from_bytes(spp_guid_bytes()),
        port: BT_PORT_ANY,
    }
}

/// 把 16 字节转成 WinSock 的 GUID 结构。
///
/// Winsock 的 GUID 是混合字节序：前 3 段小端、后 8 字节原序。
/// `spp_guid_bytes()` 已经按这个规则排好了，这里只是逐字段填进去。
fn guid_from_bytes(b: [u8; 16]) -> windows_sys::core::GUID {
    windows_sys::core::GUID {
        data1: u32::from_le_bytes([b[0], b[1], b[2], b[3]]),
        data2: u16::from_le_bytes([b[4], b[5]]),
        data3: u16::from_le_bytes([b[6], b[7]]),
        data4: [b[8], b[9], b[10], b[11], b[12], b[13], b[14], b[15]],
    }
}

/// 连到手机的 Ferry SPP 服务。
///
/// 失败时返回的错误里带 WSA 码和中文说明，直接能贴进排障话术。
pub fn spp_connect(mac: &str) -> Result<BtSocket, SocketError> {
    let mac_int = parse_mac(mac).map_err(SocketError::Other)?;

    let handle = win_socket::create_bluetooth_socket()?;

    // ---- 先置非阻塞，再 bind/connect。
    // 顺序反了会让 connect 没有超时（见文件头说明）。
    if let Err(e) = win_socket::set_nonblocking(handle) {
        // SAFETY: 刚创建、还没交给别人
        unsafe { closesocket(handle) };
        return Err(e);
    }

    // ---- bind 到本地
    let local = local_addr();
    // SAFETY: local 是有效结构体，大小正确。
    let r = unsafe {
        bind(
            handle,
            &local as *const SOCKADDR_BTH as *const SOCKADDR,
            size_of::<SOCKADDR_BTH>() as i32,
        )
    };
    if r == SOCKET_ERROR {
        let code = unsafe { WSAGetLastError() };
        unsafe { closesocket(handle) };
        return Err(SocketError::Wsa(
            code,
            format!("bind 蓝牙 socket 失败 · WSA {code} {}", wsa_reason(code)),
        ));
    }

    // ---- connect 到远端（非阻塞下会立刻返回 WSAEWOULDBLOCK）
    let remote = remote_addr(mac_int);
    // SAFETY: remote 有效，大小正确。
    let r = unsafe {
        connect(
            handle,
            &remote as *const SOCKADDR_BTH as *const SOCKADDR,
            size_of::<SOCKADDR_BTH>() as i32,
        )
    };
    if r == SOCKET_ERROR {
        let code = unsafe { WSAGetLastError() };
        if code == WSAEWOULDBLOCK as i32 {
            // 正常：连接正在建立，等它完成
            if let Err(e) = win_socket::wait_connected(handle, CONNECT_TIMEOUT) {
                unsafe { closesocket(handle) };
                let hint = match &e {
                    SocketError::Wsa(c, _) => wsa_reason(*c),
                    _ => "",
                };
                return Err(if hint.is_empty() {
                    e
                } else {
                    SocketError::Other(format!("{e} · {hint}"))
                });
            }
        } else {
            unsafe { closesocket(handle) };
            let hint = wsa_reason(code);
            let msg = if hint.is_empty() {
                format!(
                    "连接手机失败（WSA {code}）。确认：已配对、手机上 Ferry 在前台、蓝牙传输开关已打开"
                )
            } else {
                format!("连接手机失败（WSA {code} · {hint}）")
            };
            return Err(SocketError::Wsa(code, msg));
        }
    }

    // socket 已经是非阻塞的，BtSocket::new 会再设一次（幂等）。
    BtSocket::new(handle)
}

/// 蓝牙标准设备大类：Phone（手机）。
///
/// 来自 Bluetooth SIG Baseband Class of Device（24 位位域，bits 8..=12）。
pub const BT_MAJOR_CLASS_PHONE: u32 = 0x02;

/// 判断 `BLUETOOTH_DEVICE_INFO.ulClassofDevice` 是否属于「手机」设备大类。
///
/// 实机核对示例：
/// - `0x5A420C`（Example phone）-> Major = 2（Phone）-> `true`
/// - `0x240418` / `0x240404`（蓝牙耳机）-> Major = 4（Audio/Video）-> `false`
pub fn is_phone_device_class(class_of_device: u32) -> bool {
    ((class_of_device >> 8) & 0x1F) == BT_MAJOR_CLASS_PHONE
}

/// 一个已配对的蓝牙设备。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PairedDevice {
    /// 显示名，例如 `"TST 的手机"`。
    pub name: String,
    /// `AA:BB:CC:DD:EE:FF` 格式。
    pub address: String,
    /// 是否当前连着。
    pub connected: bool,
}

/// 枚举系统里已配对的蓝牙设备。
///
/// 用 Windows 的蓝牙 API 而不是自己扫 —— 只有配对过的设备才可能连上，
/// 扫出来的未配对设备对用户没意义。
pub fn list_paired_devices() -> Result<Vec<PairedDevice>, String> {
    use windows_sys::Win32::Devices::Bluetooth::{
        BluetoothFindDeviceClose, BluetoothFindFirstDevice, BluetoothFindNextDevice,
        BLUETOOTH_DEVICE_INFO, BLUETOOTH_DEVICE_SEARCH_PARAMS,
    };

    let mut params = BLUETOOTH_DEVICE_SEARCH_PARAMS {
        dwSize: size_of::<BLUETOOTH_DEVICE_SEARCH_PARAMS>() as u32,
        fReturnAuthenticated: 1, // 只要已认证（= 已配对）
        fReturnRemembered: 1,
        fReturnUnknown: 0,
        fReturnConnected: 1,
        fIssueInquiry: 0, // 不主动扫描
        cTimeoutMultiplier: 0,
        hRadio: std::ptr::null_mut(),
    };

    let mut info = BLUETOOTH_DEVICE_INFO {
        dwSize: size_of::<BLUETOOTH_DEVICE_INFO>() as u32,
        ..Default::default()
    };

    let mut out = Vec::new();
    // SAFETY: params / info 都是有效结构体且 dwSize 正确。
    let find = unsafe { BluetoothFindFirstDevice(&mut params, &mut info) };
    if find.is_null() {
        // 没有设备也会返回 null，不当成错误
        return Ok(out);
    }

    loop {
        if is_phone_device_class(info.ulClassofDevice) {
            let name_end = info
                .szName
                .iter()
                .position(|&c| c == 0)
                .unwrap_or(info.szName.len());
            let name = String::from_utf16_lossy(&info.szName[..name_end]);

            // Address 是 union 包着的，要经 .Anonymous 取 ullLong。
            // SAFETY: ullLong 和 rgBytes 是同一个 union 的两种视图，读哪个都合法。
            let mac_int = unsafe { info.Address.Anonymous.ullLong };
            let addr = format!(
                "{:02X}:{:02X}:{:02X}:{:02X}:{:02X}:{:02X}",
                (mac_int & 0xFF) as u8,
                ((mac_int >> 8) & 0xFF) as u8,
                ((mac_int >> 16) & 0xFF) as u8,
                ((mac_int >> 24) & 0xFF) as u8,
                ((mac_int >> 32) & 0xFF) as u8,
                ((mac_int >> 40) & 0xFF) as u8,
            );
            out.push(PairedDevice {
                name,
                address: addr,
                connected: info.fConnected != 0,
            });
        }

        info.dwSize = size_of::<BLUETOOTH_DEVICE_INFO>() as u32;
        // SAFETY: find 有效；info 复用同一块内存。
        if unsafe { BluetoothFindNextDevice(find, &mut info) } == 0 {
            break;
        }
    }

    // SAFETY: find 是由 BluetoothFindFirstDevice 拿到的，只关一次。
    unsafe { BluetoothFindDeviceClose(find) };

    out.sort_by(|a, b| a.name.cmp(&b.name));
    Ok(out)
}

/// 本机蓝牙适配器是否可用。
pub fn is_bluetooth_available() -> bool {
    // 能建出 AF_BTH socket 就说明有这个地址族（有蓝牙栈）。
    match win_socket::create_bluetooth_socket() {
        Ok(h) => {
            // SAFETY: 刚创建的句柄
            unsafe { closesocket(h) };
            true
        }
        Err(_) => false,
    }
}

/// 连接超时值（给调用方参考）。
pub fn connect_timeout() -> std::time::Duration {
    CONNECT_TIMEOUT
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::bt::protocol::SPP_UUID_BYTES;

    #[test]
    fn mac_parsing_is_little_endian() {
        // AA:BB:CC:DD:EE:FF -> 最低字节 AA 在最低位
        let v = parse_mac("AA:BB:CC:DD:EE:FF").unwrap();
        assert_eq!(v, 0x0000_FFEE_DDCC_BBAA);
        // 无分隔
        assert_eq!(parse_mac("AABBCCDDEEFF").unwrap(), v);
        // 小写
        assert_eq!(parse_mac("aa:bb:cc:dd:ee:ff").unwrap(), v);
        // 混用分隔符
        assert_eq!(parse_mac("aa-bb-cc-dd-ee-ff").unwrap(), v);
    }

    #[test]
    fn mac_roundtrip() {
        for s in [
            "00:11:22:33:44:55",
            "AA:BB:CC:DD:EE:FF",
            "12:34:56:78:9A:BC",
        ] {
            let v = parse_mac(s).unwrap();
            assert_eq!(format_mac(v), s, "往返失败：{s}");
        }
    }

    #[test]
    fn mac_rejects_bad_input() {
        assert!(parse_mac("").is_err());
        assert!(parse_mac("AA:BB").is_err());
        assert!(parse_mac("GG:HH:II:JJ:KK:LL").is_err());
        assert!(parse_mac("AA:BB:CC:DD:EE:FF:00").is_err());
    }

    /// 本机蓝牙适配器状态。这是第 3 步的关键信息：
    /// 失败说明这台机器没有可用蓝牙栈，后面所有步骤都做不了。
    #[test]
    fn reports_bluetooth_availability() {
        let available = is_bluetooth_available();
        println!("蓝牙适配器可用：{available}");
        assert!(available, "本机没有可用的蓝牙栈（AF_BTH socket 建不出来）");
    }

    /// 列出已配对设备。空列表是合法的（没配对过任何东西），
    /// 但调用本身不能失败。
    #[test]
    fn lists_paired_devices_without_error() {
        match list_paired_devices() {
            Ok(devices) => {
                println!("已配对设备 {} 台：", devices.len());
                for d in &devices {
                    println!(
                        "  {}  {}  {}",
                        d.address,
                        d.name,
                        if d.connected { "已连接" } else { "未连接" }
                    );
                }
            }
            Err(e) => panic!("枚举已配对设备失败：{e}"),
        }
    }

    #[test]
    fn spp_guid_constant_is_16_bytes() {
        assert_eq!(SPP_UUID_BYTES.len(), 16);
    }

    #[test]
    fn phone_device_class_filters_headsets_and_keeps_phones() {
        assert!(is_phone_device_class(0x5A420C)); // Example phone (Phone)
        assert!(!is_phone_device_class(0x240418)); // HECATE G30 S (Audio/Video)
        assert!(!is_phone_device_class(0x240404)); // TG01 / DAILING S800 (Audio/Video)
        assert!(!is_phone_device_class(0x00010C)); // Computer
        assert!(!is_phone_device_class(0x000000)); // Unknown
    }
}
