//! Winsock 蓝牙 socket 的薄封装。
//!
//! 这里直接使用 AF_BTH / RFCOMM 套接字，并通过 Winsock 控制非阻塞连接、
//! 读写超时与关闭。底层句柄由本模块负责释放。
//!
//! # 为什么用非阻塞 + 轮询
//!
//! Winsock 在蓝牙上的阻塞语义很难控制（没法像 TCP 那样用 `SO_RCVTIMEO`
//! 得到可靠的行为）。改成非阻塞后，超时由我们自己按 deadline 管理。

#![cfg(target_os = "windows")]

use std::sync::atomic::{AtomicBool, Ordering};

use windows_sys::Win32::Networking::WinSock::{
    closesocket, ioctlsocket, recv, send, WSAGetLastError, FIONBIO, INVALID_SOCKET, SOCKET,
    WSAEWOULDBLOCK,
};

/// 轮询间隔。源码实测：从 5 ms 降到 0.5 ms 后吞吐明显改善。
///
/// 接收端每个 DATA 帧都要轮询一次，睡太久会直接压低吞吐。
const POLL_INTERVAL: std::time::Duration = std::time::Duration::from_micros(500);

/// 一次 `recv` 最多读多少字节。
const RECV_BUF: usize = 65536;

/// 蓝牙 socket 的错误。
///
/// 超时允许继续等待，对端关闭和其他错误需要分别结束或中止会话。
#[derive(Debug)]
pub enum SocketError {
    /// 对端正常关闭（`recv` 返回 0 且无错误码）。
    ///
    /// 必须和「超时」严格区分：混在一起会让长连接在自己的空闲期被误判为断开。
    PeerClosed,
    /// 本端已关闭。
    Closed,
    /// 操作超时。
    Timeout(String),
    /// Winsock 真错误。
    Wsa(i32, String),
    /// 其它。
    Other(String),
}

impl std::fmt::Display for SocketError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            SocketError::PeerClosed => write!(f, "对端关闭了连接"),
            SocketError::Closed => write!(f, "socket 已关闭"),
            SocketError::Timeout(what) => write!(f, "{what}"),
            SocketError::Wsa(code, text) => write!(f, "WSA {code} · {text}"),
            SocketError::Other(s) => write!(f, "{s}"),
        }
    }
}

impl std::error::Error for SocketError {}

/// 常见 Winsock 错误码的中文说明。
pub fn wsa_reason(code: i32) -> &'static str {
    match code {
        10013 => "权限被拒",
        10038 => "句柄不是 socket（用了错误的 API 包装方式）",
        10047 => "地址族不支持（这台机器没有可用蓝牙）",
        10048 => "本地蓝牙端点已被绑定（可能别的程序占着同一个服务记录）",
        10049 => "地址不可用（蓝牙未打开或未配对）",
        10050 => "网络不可用（蓝牙关着？）",
        10051 => "网络不可达（设备不在范围内？）",
        10060 => "连接超时（手机没在监听，或距离太远）",
        10061 => "对方拒绝连接（手机上蓝牙传输开关没打开？）",
        10064 => "设备离线",
        10065 => "主机不可达",
        _ => "",
    }
}

fn describe(code: i32) -> String {
    let reason = wsa_reason(code);
    if reason.is_empty() {
        format!("WSA {code}")
    } else {
        format!("WSA {code} · {reason}")
    }
}

/// 对 Winsock `SOCKET` 的封装，提供带超时的 `send_all` / `recv_some`。
pub struct BtSocket {
    handle: SOCKET,
    closed: AtomicBool,
}

// SOCKET 是个句柄值，跨线程传递是安全的（Winsock 本身支持）。
// 但同一时刻只能有一个读者 —— 这是调用方的责任（单读者 + 队列设计）。
unsafe impl Send for BtSocket {}
unsafe impl Sync for BtSocket {}

impl BtSocket {
    /// 接管一个已经连上的 `SOCKET`，并置为非阻塞。
    pub fn new(handle: SOCKET) -> Result<Self, SocketError> {
        if handle == INVALID_SOCKET {
            return Err(SocketError::Other("无效的 socket 句柄".into()));
        }
        let sock = Self {
            handle,
            closed: AtomicBool::new(false),
        };
        sock.set_nonblocking()?;
        Ok(sock)
    }

    fn set_nonblocking(&self) -> Result<(), SocketError> {
        let mut mode: u32 = 1;
        // SAFETY: handle 由构造时校验过，mode 是有效的 u32 指针。
        let r = unsafe { ioctlsocket(self.handle, FIONBIO, &mut mode) };
        if r != 0 {
            let code = unsafe { WSAGetLastError() };
            return Err(SocketError::Wsa(
                code,
                format!("设置非阻塞失败 · {}", describe(code)),
            ));
        }
        Ok(())
    }

    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Relaxed)
    }

    /// 把整块数据全部发出去，带超时。
    ///
    /// 非阻塞下要处理 `WSAEWOULDBLOCK`：那不是错误，只是「暂时发不进去」。
    pub fn send_all(&self, data: &[u8], timeout: std::time::Duration) -> Result<(), SocketError> {
        let deadline = std::time::Instant::now() + timeout;
        let mut sent_total = 0usize;

        while sent_total < data.len() {
            if self.is_closed() {
                return Err(SocketError::Closed);
            }
            let rest = &data[sent_total..];
            // SAFETY: rest 是有效切片，长度正确；handle 有效。
            let n = unsafe {
                send(
                    self.handle,
                    rest.as_ptr(),
                    rest.len() as i32,
                    0,
                )
            };

            if n > 0 {
                sent_total += n as usize;
                continue;
            }

            // ★ n == 0 就是「对端关了写端」，必须当场判定。
            //
            // 曾经的 bug：这里直接去看 WSAGetLastError()。但 Winsock 只在
            // **调用失败**（返回 SOCKET_ERROR = -1）时才更新线程的 last-error。
            // n == 0 是成功调用但发了 0 字节，此时 WSAGetLastError() 返回的是
            // **上一次别处留下的旧值**，很可能是 WSAEWOULDBLOCK(10035)，
            // 于是被当成「暂时发不进去」继续等，一直等到超时才报错 ——
            // 用户看到的是「发送超时」，实际链路早断了。
            if n == 0 {
                return Err(SocketError::PeerClosed);
            }

            // 走到这里 n < 0，才是真的 SOCKET_ERROR，此时错误码可信。
            let code = unsafe { WSAGetLastError() };
            if code == WSAEWOULDBLOCK as i32 {
                if std::time::Instant::now() > deadline {
                    return Err(SocketError::Timeout(
                        "发送超时（对端没在收数据？）".into(),
                    ));
                }
                std::thread::sleep(POLL_INTERVAL);
                continue;
            }
            return Err(SocketError::Wsa(
                code,
                format!("发送失败 · {}", describe(code)),
            ));
        }
        Ok(())
    }

    /// 最多读 `max` 字节。
    ///
    /// 返回值区分三种情况，调用方必须分开处理：
    ///   - 读到数据 -> Ok(非空)
    ///   - 等待超时 -> Ok(空)，连接仍然活着
    ///   - 对端关闭 -> Err(PeerClosed)
    pub fn recv_some(
        &self,
        max: usize,
        timeout: std::time::Duration,
    ) -> Result<Vec<u8>, SocketError> {
        let deadline = std::time::Instant::now() + timeout;
        let mut buf = vec![0u8; max.min(RECV_BUF)];

        loop {
            if self.is_closed() {
                return Err(SocketError::Closed);
            }
            // SAFETY: buf 长度正确；handle 有效。
            let got = unsafe {
                recv(
                    self.handle,
                    buf.as_mut_ptr(),
                    buf.len() as i32,
                    0,
                )
            };

            if got > 0 {
                buf.truncate(got as usize);
                return Ok(buf);
            }

            // ★ got == 0 就是「对端正常关闭」，必须当场判定。
            //
            // 曾经的 bug：这里直接去看 WSAGetLastError()。但 Winsock 只在
            // **调用失败**（返回 SOCKET_ERROR = -1）时才更新线程的 last-error。
            // recv 返回 0 是一次成功的调用（读到 EOF），此时
            // WSAGetLastError() 返回的是上一次留下的**旧值**，很可能是
            // WSAEWOULDBLOCK(10035)，于是被当成「暂时没数据」继续等，
            // 一直等到超时才返回空 —— 上层把空当超时，链路断了却报「超时」。
            if got == 0 {
                return Err(SocketError::PeerClosed);
            }

            // 走到这里 got < 0，才是真的 SOCKET_ERROR，此时错误码可信。
            let code = unsafe { WSAGetLastError() };
            if code == WSAEWOULDBLOCK as i32 {
                // 暂时没数据 —— 正常等待，不是断开
                if std::time::Instant::now() > deadline {
                    return Ok(Vec::new());
                }
                std::thread::sleep(POLL_INTERVAL);
                continue;
            }
            return Err(SocketError::Wsa(
                code,
                format!("接收失败 · {}", describe(code)),
            ));
        }
    }

    /// 关闭 socket。可重复调用。
    pub fn close(&self) {
        if !self.closed.swap(true, Ordering::SeqCst) {
            // SAFETY: handle 有效且只关一次（由 swap 保证）。
            unsafe {
                closesocket(self.handle);
            }
        }
    }
}

impl Drop for BtSocket {
    fn drop(&mut self) {
        self.close();
    }
}

/// 确保 Winsock 已初始化。
///
/// **这是踩过的坑**：Python 版能用是因为 `import socket` 时解释器已经替它调过
/// `WSAStartup`。Rust 里没人替我们调，不调的话 `WSASocketW` 会返回
/// `INVALID_SOCKET` 且 `WSAGetLastError()` 返回 0 —— 看起来像「没有返回值」，
/// 极难查。
///
/// 用 `OnceLock` 保证只初始化一次；进程存活期间不 `WSACleanup`
/// （每次 cleanup 都会让之前所有 socket 句柄失效）。
fn ensure_winsock() -> Result<(), SocketError> {
    use std::sync::OnceLock;
    use windows_sys::Win32::Networking::WinSock::{WSAStartup, WSADATA};

    static INIT: OnceLock<Result<(), i32>> = OnceLock::new();

    let result = INIT.get_or_init(|| {
        // 0x0202 = Winsock 2.2
        let mut data: WSADATA = unsafe { std::mem::zeroed() };
        let rc = unsafe { WSAStartup(0x0202, &mut data) };
        if rc != 0 { Err(rc) } else { Ok(()) }
    });

    match result {
        Ok(()) => Ok(()),
        Err(rc) => Err(SocketError::Wsa(
            *rc,
            format!("WSAStartup 失败 · 返回值 {rc}"),
        )),
    }
}

/// 把一个刚创建的 socket 立刻置为非阻塞。
///
/// **必须在 `connect` 之前调用。**
///
/// 踩过的坑：原实现是先 `connect` 再在 `BtSocket::new` 里设非阻塞。
/// 结果是 `connect` 在阻塞模式下**没有任何超时** —— 手机不在范围、
/// 或者手机上 Ferry 没在监听时，整个测试进程会无限挂住
/// （实测跑了 10 分钟没退出，只能手动 kill）。
///
/// Python 版没踩这个坑，是因为它的 socket 一创建完就 `_set_nonblocking()`。
pub fn set_nonblocking(handle: SOCKET) -> Result<(), SocketError> {
    let mut mode: u32 = 1;
    // SAFETY: handle 由调用方保证有效；mode 是有效的 u32 指针。
    let r = unsafe { ioctlsocket(handle, FIONBIO, &mut mode) };
    if r != 0 {
        let code = unsafe { WSAGetLastError() };
        return Err(SocketError::Wsa(
            code,
            format!("设置非阻塞失败 · {}", describe(code)),
        ));
    }
    Ok(())
}

/// 等一个非阻塞 socket 上的连接完成，带超时。
///
/// 配合 [`set_nonblocking`] + `connect` 使用：`connect` 在非阻塞下会立刻返回
/// `SOCKET_ERROR` 且 `WSAGetLastError() == WSAEWOULDBLOCK`，表示连接正在建立。
/// 然后调这个函数等它完成。
///
/// 用 `WSAPoll` 而不是 `select`，因为 `WSAPoll` 没有 fd 数量上限、语义更清晰。
pub fn wait_connected(handle: SOCKET, timeout: std::time::Duration) -> Result<(), SocketError> {
    use windows_sys::Win32::Networking::WinSock::{
        WSAPoll, WSAPOLLFD, FD_CONNECT, POLLWRNORM, WSAEWOULDBLOCK,
    };

    let mut fd = WSAPOLLFD {
        fd: handle,
        events: POLLWRNORM,
        revents: 0,
    };

    // WSAPoll 的超时单位是毫秒，i32。超过 i32 上限就分段等。
    let deadline = std::time::Instant::now() + timeout;
    loop {
        let left = deadline.saturating_duration_since(std::time::Instant::now());
        if left.is_zero() {
            return Err(SocketError::Timeout("连接超时".into()));
        }
        let ms = left.as_millis().min(i32::MAX as u128) as i32;
        // SAFETY: fd 是有效结构体，数量 1。
        let r = unsafe { WSAPoll(&mut fd, 1, ms) };

        if r > 0 {
            if fd.revents & POLLWRNORM != 0 {
                // 可写 = 连接完成或失败，要用 getsockopt 查真实结果
                return check_connect_result(handle);
            }
            if fd.revents & (FD_CONNECT as i16) != 0 {
                return check_connect_result(handle);
            }
            // 其它事件当作失败
            return Err(SocketError::Other(format!(
                "连接失败（WSAPoll 返回事件 0x{:X}）",
                fd.revents
            )));
        }
        if r == 0 {
            // 超时，再循环一次检查 deadline
            continue;
        }
        let code = unsafe { WSAGetLastError() };
        if code == WSAEWOULDBLOCK as i32 {
            continue;
        }
        return Err(SocketError::Wsa(
            code,
            format!("等待连接时出错 · {}", describe(code)),
        ));
    }
}

/// 非阻塞 `connect` 完成后，用 `getsockopt(SO_ERROR)` 查真实结果。
fn check_connect_result(handle: SOCKET) -> Result<(), SocketError> {
    use windows_sys::Win32::Networking::WinSock::{getsockopt, SOL_SOCKET, SO_ERROR};

    let mut err: i32 = 0;
    let mut len: i32 = std::mem::size_of::<i32>() as i32;
    // SAFETY: err / len 都是有效变量。
    let r = unsafe {
        getsockopt(
            handle,
            SOL_SOCKET,
            SO_ERROR,
            &mut err as *mut i32 as *mut u8,
            &mut len,
        )
    };
    if r != 0 {
        let code = unsafe { WSAGetLastError() };
        return Err(SocketError::Wsa(
            code,
            format!("查询连接结果失败 · {}", describe(code)),
        ));
    }
    if err != 0 {
        return Err(SocketError::Wsa(
            err,
            format!("连接失败 · {}", describe(err)),
        ));
    }
    Ok(())
}

/// 建一个 AF_BTH socket（还没连接）。
///
/// 对应 Python 的 `ws2_32.socket(AF_BTH, SOCK_STREAM, BTHPROTO_RFCOMM)`。
pub fn create_bluetooth_socket() -> Result<SOCKET, SocketError> {
    use windows_sys::Win32::Devices::Bluetooth::AF_BTH;
    use windows_sys::Win32::Networking::WinSock::{WSASocketW, SOCK_STREAM, WSA_FLAG_OVERLAPPED};

    /// RFCOMM 协议号。
    const BTHPROTO_RFCOMM: i32 = 3;

    // 必须先初始化 Winsock，否则下面必然返回 INVALID_SOCKET 且错误码是 0。
    ensure_winsock()?;

    // SAFETY: 参数都是常量；最后一次参数为 null 表示不使用协议信息结构。
    let handle = unsafe {
        WSASocketW(
            AF_BTH as i32,
            SOCK_STREAM,
            BTHPROTO_RFCOMM,
            std::ptr::null(),
            0,
            WSA_FLAG_OVERLAPPED,
        )
    };

    if handle == INVALID_SOCKET {
        let code = unsafe { WSAGetLastError() };
        return Err(SocketError::Wsa(
            code,
            format!("创建蓝牙 socket 失败 · {}", describe(code)),
        ));
    }
    Ok(handle)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wsa_reasons_are_mapped() {
        assert!(wsa_reason(10048).contains("端点"));
        assert!(wsa_reason(10060).contains("超时"));
        assert_eq!(wsa_reason(99999), "");
    }

    #[test]
    fn describe_includes_reason_when_known() {
        let s = describe(10048);
        assert!(s.contains("10048"));
        assert!(s.contains("端点"));
    }

    #[test]
    fn describe_handles_unknown_code() {
        let s = describe(424242);
        assert_eq!(s, "WSA 424242");
    }

    /// 这个测试需要本机有可用的蓝牙栈。没有蓝牙的机器上会失败，
    /// 但那说明「这台机器做不了蓝牙」—— 正是我们要知道的信息。
    #[test]
    fn can_create_bluetooth_socket() {
        match create_bluetooth_socket() {
            Ok(h) => {
                assert_ne!(h, INVALID_SOCKET);
                // SAFETY: 刚创建的句柄，只关一次。
                unsafe { closesocket(h) };
            }
            Err(e) => panic!("无法创建 AF_BTH socket：{e}"),
        }
    }

    #[test]
    fn invalid_handle_is_rejected() {
        assert!(BtSocket::new(INVALID_SOCKET).is_err());
    }
}
