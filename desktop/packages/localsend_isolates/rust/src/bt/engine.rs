//! 蓝牙会话引擎：单读者 + 队列 + 接收/发送状态机。
//!
//! 同一条 RFCOMM 字节流只由一个读循环获取完整帧，再通过队列分发。
//! 若多个工作线程同时读取，帧头和内容可能被不同线程取走。
//! 文件发送流程见同目录的 send.rs。

#![cfg(target_os = "windows")]

use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use super::model::{
    build_accept_json, build_done_json, parse_done_bytes, parse_offer, Direction, IncomingOffer,
    TransferProgress, TransferResult,
};
use super::protocol::{
    encode_frame, encode_frame_text, frame_type, parse_header, HEADER_SIZE,
};
use super::win_socket::{BtSocket, SocketError};

/// 接收单个文件时，单个 DATA 帧之间最长容忍多久没有数据。
///
/// 取 300 秒而不是更短：大文件传到一半用户可能切走一会儿，
/// 但蓝牙链路本身只要不断就会一直有数据。
const RECV_IDLE_TIMEOUT: Duration = Duration::from_secs(300);

/// 单次 `recv` 的轮询切片。不能太大，否则 `peer_cancelled` 反应迟钝。
const POLL_SLICE: Duration = Duration::from_millis(300);

/// 一条蓝牙会话。
///
/// 生命周期：`connect` 建立 → 收发 → `close`。
pub struct BtSession {
    sock: Arc<BtSocket>,
    /// 对端取消了传输。发送循环每块都检查它。
    peer_cancelled: Arc<AtomicBool>,
    /// 读到但还没被消费的字节。
    buf: Vec<u8>,
    /// 本次对端设备名（收到 HELLO 后填）。
    peer_alias: String,
}

impl BtSession {
    /// 包一个已连接的 socket。
    pub fn new(sock: BtSocket) -> Self {
        Self {
            sock: Arc::new(sock),
            peer_cancelled: Arc::new(AtomicBool::new(false)),
            buf: Vec::new(),
            peer_alias: String::new(),
        }
    }

    pub fn peer_alias(&self) -> &str {
        &self.peer_alias
    }

    // 取消只作用于当前传输。同一条蓝牙连接还会被后续任务复用。
    pub(super) fn begin_transfer(&mut self) {
        self.peer_cancelled.store(false, Ordering::Relaxed);
    }

    pub fn is_cancelled(&self) -> bool {
        self.peer_cancelled.load(Ordering::Relaxed)
    }

    /// 拿到内部 socket 的引用。
    ///
    /// 只给 `send.rs` 这类同模块扩展用 —— 外面直接调 socket 会绕过
    /// 「只有一个读者」的约束，容易把帧拆坏。
    pub(super) fn socket_ref(&self) -> &BtSocket {
        &self.sock
    }

    /// 拿到 socket 的 `Arc` 副本，给桥接层在 `close()` 时打断阻塞用。
    ///
    /// 拿到的人**只能调 `close()`**（关闭是幂等的、线程安全的）。
    /// 绝对不能拿去读写数据 —— 那会破坏「只有一个读者」的约束。
    pub fn socket_handle(&self) -> Arc<BtSocket> {
        Arc::clone(&self.sock)
    }

    /// 发一个 HELLO 打招呼。
    pub fn send_hello(&self, alias: &str) -> Result<(), SocketError> {
        let json = super::model::build_hello_json(alias);
        let frame = encode_frame_text(frame_type::HELLO, &json)
            .map_err(SocketError::Other)?;
        self.sock.send_all(&frame, Duration::from_secs(10))
    }

    /// 读一帧。`deadline` 到了还没凑齐就返回 `Ok(None)`。
    ///
    /// **这是唯一允许碰 socket 读端的地方。**
    ///
    /// 公开是为了让上层（和诊断程序）能在「等 OFFER / 等 ACCEPT」之间
    /// 自己控制循环，而不必为每种等待都加一个专门的方法。
    /// 不管谁调，都必须串行 —— 两个地方同时读会把帧拆坏。
    pub fn read_frame_until(
        &mut self,
        deadline: Instant,
    ) -> Result<Option<(u8, Vec<u8>)>, SocketError> {
        loop {
            // 缓冲区里已经有一整帧了吗？
            if self.buf.len() >= HEADER_SIZE {
                match parse_header(&self.buf) {
                    Some(h) => {
                        let total = HEADER_SIZE + h.payload_len as usize;
                        if self.buf.len() >= total {
                            let payload = self.buf[HEADER_SIZE..total].to_vec();
                            let ft = h.frame_type;
                            self.buf.drain(..total);
                            return Ok(Some((ft, payload)));
                        }
                    }
                    None => {
                        return Err(SocketError::Other(format!(
                            "帧头 magic 不对，流已错位（前 8 字节：{:02X?}）",
                            &self.buf[..self.buf.len().min(8)]
                        )));
                    }
                }
            }

            let now = Instant::now();
            if now >= deadline {
                return Ok(None);
            }
            let wait = POLL_SLICE.min(deadline - now);
            match self.sock.recv_some(65536, wait) {
                Ok(chunk) => {
                    if chunk.is_empty() {
                        continue;
                    }
                    self.buf.extend_from_slice(&chunk);
                }
                Err(e) => return Err(e),
            }
        }
    }

    /// 等一个特定类型的帧。期间收到 CANCEL 就记下来。
    ///
    /// 返回 `Ok(None)` 表示超时。
    fn wait_for(&mut self, want: u8, timeout: Duration) -> Result<Option<Vec<u8>>, SocketError> {
        let deadline = Instant::now() + timeout;
        loop {
            match self.read_frame_until(deadline)? {
                Some((ft, payload)) => {
                    if ft == want {
                        return Ok(Some(payload));
                    }
                    if ft == frame_type::CANCEL {
                        self.peer_cancelled.store(true, Ordering::Relaxed);
                        return Ok(None);
                    }
                    if ft == frame_type::HELLO {
                        // 打个招呼，继续等目标帧
                        if let Ok(text) = std::str::from_utf8(&payload) {
                            if let Some(alias) = extract_alias(text) {
                                self.peer_alias = alias;
                            }
                        }
                        continue;
                    }
                    // 其它帧（DATA/DONE/ERROR）不该在这个阶段出现，
                    // 但不该因此中断 —— 只是跳过。
                }
                None => return Ok(None),
            }
        }
    }

    /// 接收阶段：等对端的 OFFER。
    ///
    /// `auto_accept` 为真时立刻回 ACCEPT，否则由调用方决定。
    /// 返回 `Ok(None)` 表示超时没等到。
    pub fn wait_offer(
        &mut self,
        timeout: Duration,
    ) -> Result<Option<IncomingOffer>, SocketError> {
        match self.wait_for(frame_type::OFFER, timeout)? {
            Some(payload) => {
                let offer = parse_offer(&payload).map_err(SocketError::Other)?;
                Ok(Some(offer))
            }
            None => Ok(None),
        }
    }

    /// 回 ACCEPT。
    pub fn send_accept(&self, accepted: bool, reason: &str) -> Result<(), SocketError> {
        let json = build_accept_json(accepted, reason);
        let frame =
            encode_frame_text(frame_type::ACCEPT, &json).map_err(SocketError::Other)?;
        self.sock.send_all(&frame, Duration::from_secs(10))
    }

    /// 收文件。一次调用收完 OFFER 里的**全部**文件。
    ///
    /// 移植自 `_receive_worker`（744-813）。关键点：
    ///
    /// 1. **`DONE` 里的 `bytes` 要校验**。不一致就报错 —— 这一条能挡住
    ///    「静默接受截断文件」，用户拿到坏文件还以为传成功了。
    /// 2. **失败要删掉半截文件**。否则会留下 0 字节的空文件占着文件名，
    ///    下次重传只能叫 `xxx(1).png`。源码里实测踩到过。
    /// 3. **每个文件收完要回 DONE_ACK**。不发的话对端会一直等，
    ///    而且它那边的缓冲数据可能还没落地。
    pub fn receive_files(
        &mut self,
        offer: &IncomingOffer,
        save_dir: &Path,
        mut on_progress: impl FnMut(TransferProgress),
    ) -> Result<TransferResult, SocketError> {
        self.begin_transfer();
        let total = offer.total_bytes();
        let mut done_bytes: u64 = 0;
        let mut saved: Vec<String> = Vec::new();

        for (idx, entry) in offer.files.iter().enumerate() {
            // 安全边界：name 完全由对端控制
            let safe_name = sanitize(&entry.name);
            if safe_name.is_empty() {
                let _ = self.send_error("文件名非法");
                return Ok(TransferResult::Failed(format!(
                    "文件名非法：{:?}",
                    entry.name
                )));
            }

            let target = dedupe(save_dir.join(&safe_name));
            if let Some(parent) = target.parent() {
                if let Err(e) = std::fs::create_dir_all(parent) {
                    let _ = self.send_error(&format!("建目录失败：{e}"));
                    return Ok(TransferResult::Failed(format!("建目录失败：{e}")));
                }
            }

            on_progress(TransferProgress {
                direction: Direction::Recv,
                file_name: safe_name.clone(),
                current_index: idx + 1,
                file_count: offer.file_count(),
                done_bytes,
                total_bytes: total,
            });

            let mut file = match std::fs::File::create(&target) {
                Ok(f) => f,
                Err(e) => {
                    let _ = self.send_error(&format!("创建文件失败：{e}"));
                    return Ok(TransferResult::Failed(format!("创建文件失败：{e}")));
                }
            };

            let mut written: u64 = 0;
            let mut file_ok = false;

            // 收这个文件的 DATA，直到 DONE。
            //
            // ★ `deadline` 必须是可变的，且每写完一个 DATA 帧就重置。
            //
            // 曾经的 bug：deadline 在进循环前算死。RECV_IDLE_TIMEOUT 是 300 秒，
            // 按实测量到的 60-80 KB/s，超过约 20 MB 就必然超时 —— 传大文件
            // 一定会在中途报「等待数据超时」，但链路其实完全正常。
            //
            // 这里要表达的是「空闲超时」而不是「总时长超时」：只要还在持续
            // 收到数据，就不该中断。
            let mut deadline = Instant::now() + RECV_IDLE_TIMEOUT;
            loop {
                if self.is_cancelled() {
                    break;
                }
                match self.read_frame_until(deadline) {
                    Ok(Some((ft, payload))) => match ft {
                        frame_type::DATA => {
                            if let Err(e) = file.write_all(&payload) {
                                let _ = self.send_error(&format!("写入失败：{e}"));
                                // 写失败也要清掉半截文件
                                drop(file);
                                let _ = std::fs::remove_file(&target);
                                return Ok(TransferResult::Failed(format!("写入失败：{e}")));
                            }
                            written += payload.len() as u64;
                            done_bytes += payload.len() as u64;
                            // 收到有效数据 → 顺延空闲计时
                            deadline = Instant::now() + RECV_IDLE_TIMEOUT;
                            on_progress(TransferProgress {
                                direction: Direction::Recv,
                                file_name: safe_name.clone(),
                                current_index: idx + 1,
                                file_count: offer.file_count(),
                                done_bytes,
                                total_bytes: total,
                            });
                        }
                        frame_type::DONE => {
                            // ★ 校验字节数。不一致说明数据被截断。
                            //
                            // parse_done_bytes 返回 None 表示对端发的 DONE 里
                            // 没有可解析的 bytes —— 同样不能放行，否则就是
                            // 「静默接受一个来路不明的文件」。
                            match parse_done_bytes(&payload) {
                                Some(declared) => {
                                    if declared != written {
                                        let msg = format!(
                                            "字节数不符：声明 {declared}，实收 {written}"
                                        );
                                        let _ = self.send_error(&msg);
                                        drop(file);
                                        let _ = std::fs::remove_file(&target);
                                        return Ok(TransferResult::Failed(msg));
                                    }
                                }
                                None => {
                                    let msg = format!(
                                        "DONE 里没有合法字节数，无法校验（已收 {written} 字节）"
                                    );
                                    let _ = self.send_error(&msg);
                                    drop(file);
                                    let _ = std::fs::remove_file(&target);
                                    return Ok(TransferResult::Failed(msg));
                                }
                            }
                            file_ok = true;
                            break;
                        }
                        frame_type::CANCEL => {
                            self.peer_cancelled.store(true, Ordering::Relaxed);
                            break;
                        }
                        frame_type::ERROR => {
                            let msg = String::from_utf8_lossy(&payload).to_string();
                            drop(file);
                            let _ = std::fs::remove_file(&target);
                            return Ok(TransferResult::Failed(msg));
                        }
                        other => {
                            // 不认识的帧，跳过但不中断
                            let _ = other;
                        }
                    },
                    Ok(None) => {
                        // 空闲超时
                        drop(file);
                        let _ = std::fs::remove_file(&target);
                        return Ok(TransferResult::Failed(format!(
                            "等待数据超时（已收 {written} 字节）"
                        )));
                    }
                    Err(SocketError::PeerClosed) => {
                        drop(file);
                        let _ = std::fs::remove_file(&target);
                        return Ok(TransferResult::Failed("对端断开了连接".into()));
                    }
                    Err(e) => {
                        drop(file);
                        let _ = std::fs::remove_file(&target);
                        return Err(e);
                    }
                }
            }

            if !file_ok {
                // 被取消，或中途出错 —— 删掉半截文件
                drop(file);
                let _ = std::fs::remove_file(&target);
                if self.is_cancelled() {
                    return Ok(TransferResult::Cancelled);
                }
                return Ok(TransferResult::Failed("传输中断".into()));
            }

            // ★ 回 DONE_ACK 之前必须先把数据真正落盘。
            //
            // 对端收到 ACK 就认为「这个文件已收到」，如果这时候我们的
            // 缓冲里还有没写下去的字节（或 write_all 之外的内核缓冲没刷），
            // 一旦后续崩溃就是「对方以为传完了，我们这没有」。
            if let Err(e) = file.flush() {
                let _ = self.send_error(&format!("落盘失败：{e}"));
                drop(file);
                let _ = std::fs::remove_file(&target);
                return Ok(TransferResult::Failed(format!("落盘失败：{e}")));
            }
            // 句柄要显式放掉，Windows 上句柄没关时 remove_file 会失败
            drop(file);

            let saved_path = target.to_string_lossy().into_owned();
            on_progress(TransferProgress {
                direction: Direction::Saved,
                file_name: saved_path.clone(),
                current_index: idx + 1,
                file_count: offer.file_count(),
                done_bytes,
                total_bytes: total,
            });

            // ★ 收全了才打 DONE_ACK。
            // 对端在等到它之前不会关连接 —— 蓝牙没有优雅关闭，
            // 直接 close 会丢掉 RFCOMM 缓冲里没发完的数据。
            let ack = encode_frame_text(frame_type::DONE_ACK, "")
                .map_err(SocketError::Other)?;
            if let Err(e) = self.sock.send_all(&ack, Duration::from_secs(10)) {
                return Ok(TransferResult::Failed(format!("回 DONE_ACK 失败：{e}")));
            }

            saved.push(saved_path);
        }

        on_progress(TransferProgress {
            direction: Direction::Recv,
            file_name: String::new(),
            current_index: offer.file_count(),
            file_count: offer.file_count(),
            done_bytes,
            total_bytes: total,
        });

        Ok(TransferResult::Done { files: saved })
    }

    /// 发一个 ERROR 帧告诉对端出什么事了。失败就算了。
    pub fn send_error(&self, msg: &str) -> Result<(), SocketError> {
        let frame = encode_frame_text(frame_type::ERROR, msg).map_err(SocketError::Other)?;
        self.sock.send_all(&frame, Duration::from_secs(5))
    }

    /// 发一个 DONE 帧。
    pub fn send_done(&self, file_id: &str, bytes: u64) -> Result<(), SocketError> {
        let json = build_done_json(file_id, bytes);
        let frame = encode_frame_text(frame_type::DONE, &json).map_err(SocketError::Other)?;
        self.sock.send_all(&frame, Duration::from_secs(10))
    }

    /// 等对端的 DONE_ACK。
    ///
    /// 源码注释（`_send_worker` 里）：
    ///
    /// > 蓝牙没有 TCP 的优雅关闭。`write()` 成功只表示数据进了本地 RFCOMM 缓冲，
    /// > 不代表对端收到了。这时候如果直接 `closesocket`，缓冲里没发完的数据
    /// > 会被就地丢弃。实测丢过 46%：电脑显示「传完 1100000」，
    /// > 手机只收到 638096。
    pub fn wait_done_ack(&mut self, timeout: Duration) -> Result<bool, SocketError> {
        let deadline = Instant::now() + timeout;
        loop {
            match self.read_frame_until(deadline)? {
                Some((ft, _)) => {
                    if ft == frame_type::DONE_ACK {
                        return Ok(true);
                    }
                    if ft == frame_type::CANCEL {
                        self.peer_cancelled.store(true, Ordering::Relaxed);
                        return Ok(false);
                    }
                    if ft == frame_type::ERROR {
                        return Ok(false);
                    }
                    // 其它帧无视，继续等
                }
                None => return Ok(false),
            }
        }
    }

    /// 把一段原始字节写进发送端（发文件时用）。
    pub fn send_data(&self, chunk: &[u8]) -> Result<(), SocketError> {
        let frame = encode_frame(frame_type::DATA, chunk).map_err(SocketError::Other)?;
        self.sock.send_all(&frame, Duration::from_secs(30))
    }

    pub fn close(&self) {
        self.sock.close();
    }
}

/// 从 HELLO 的 JSON 里读 alias。
fn extract_alias(text: &str) -> Option<String> {
    super::model::extract_alias_from_hello(text)
}

/// 文件名安全化。
///
/// `fileName` 完全由对端控制。`"../../databases/x"` 拼进真实路径就是任意文件写入。
///
/// 规则（照抄 Android `ReceiveServer.sanitize` 和 Python `sanitize`，并补上
/// Windows 特有的非法字符）：
///   - 去掉根
///   - 去掉 `.` / `..` / 空段
///   - 冒号、NUL、Windows 非法字符（`< > " | ? *`）、ASCII 控制字符换成下划线
///   - 每段末尾的 `.` 和空格去掉
///   - Windows 保留名（CON / PRN / AUX / NUL / COM1..9 / LPT1..9）加前缀
///
/// 两端的规则必须一致，否则同名文件在两端处理结果不同。
pub fn sanitize(name: &str) -> String {
    let unified = name.replace('\\', "/");
    let mut parts: Vec<String> = Vec::new();
    for seg in unified.split('/') {
        let seg = seg.trim();
        if seg.is_empty() {
            continue;
        }

        // ★ 先清理字符，再判断是不是 "." / ".."。
        //
        // 顺序不能反：`".. "` 和 `"..."` 这类，清理之后才会暴露成
        // `".."` / `""`。如果先判断再清理，`".. "` 会被当成普通目录名
        // 通过检查，最后拼成 `save_dir/..` —— 直接跳出保存目录。
        let cleaned = sanitize_segment(seg);

        // 清理后可能变空（比如全是点或全是非法字符），扔掉；
        // 变回 "." / ".." 的必须当成穿越拦住。
        if cleaned.is_empty() || cleaned == "." || cleaned == ".." {
            continue;
        }

        parts.push(cleaned);
    }
    parts
        .iter()
        .map(|s| fix_reserved(s))
        .collect::<Vec<_>>()
        .join("/")
}

/// 清理单个路径段里的非法字符。
///
/// # 为什么要管这些
///
/// 下面两种字符在某些情况下会让 `File::create` 直接失败，或者被 Windows
/// 当成别的东西解释：
///
/// | 字符 | 问题 |
/// |---|---|
/// | `< > " \| ? *` | Windows 文件名保留字符，建文件直接报错 |
/// | `< 0x20` | 控制字符，Windows 上多数不允许 |
/// | `:` | 盘符 / NTFS 备用数据流（ADS），能绕过普通文件语义 |
/// | 末尾的 `.` 或空格 | Windows 会自动裁掉，导致实际文件名和预期不符；
///   `"CON .txt"` 这类还能绕过保留名检查 |
fn sanitize_segment(seg: &str) -> String {
    let mapped: String = seg
        .chars()
        .map(|c| match c {
            ':' | '\0' => '_',
            '<' | '>' | '"' | '|' | '?' | '*' => '_',
            c if (c as u32) < 0x20 => '_',
            c => c,
        })
        .collect();

    // 去掉末尾的 '.' 和空格。
    //
    // 必须在上面替换之后做：Windows 建文件时会静默裁掉末尾的这些字符，
    // 于是「我以为什么名字」和「实际存成什么名字」对不上；
    // 而且 `"CON .txt"` 去掉空格后是 `"CON.txt"`，能绕过保留名检查。
    mapped.trim_end_matches([' ', '.']).to_string()
}

/// Windows 设备名不是合法文件名，加个前缀。
///
/// # 为什么要先 trim 再判断
///
/// Windows 创建设备名时对大小写和首尾空白都不敏感。`"CON .txt"` 这种
/// 中间带空格的形式，系统会把它当成设备 `CON` 打开，而不是普通文件。
///
/// 所以判断保留名前要把 stem 两端的空格和点去掉，否则
/// `"CON "`、`" CON"`、`"CON."` 都能绕过检查。
fn fix_reserved(seg: &str) -> String {
    let upper = seg.to_ascii_uppercase();
    // stem 取第一个 '.' 之前的部分，再去掉首尾的空白和点
    let stem = upper
        .split('.')
        .next()
        .unwrap_or("")
        .trim_matches([' ', '.'])
        .to_string();

    let reserved = matches!(stem.as_str(), "CON" | "PRN" | "AUX" | "NUL")
        || (stem.len() == 4
            && (stem.starts_with("COM") || stem.starts_with("LPT"))
            && stem.as_bytes()[3].is_ascii_digit());
    if reserved {
        format!("_{seg}")
    } else {
        seg.to_string()
    }
}

/// 重名文件自动改名：`a.txt` → `a(1).txt` → `a(2).txt`。
///
/// 照抄 Python `dedupe` 的行为。
pub fn dedupe(target: PathBuf) -> PathBuf {
    if !target.exists() {
        return target;
    }
    let parent = target.parent().map(|p| p.to_path_buf()).unwrap_or_default();
    let stem = target
        .file_stem()
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_else(|| "file".into());
    let ext = target
        .extension()
        .map(|s| format!(".{}", s.to_string_lossy()))
        .unwrap_or_default();

    for n in 1..10_000 {
        let candidate = parent.join(format!("{stem}({n}){ext}"));
        if !candidate.exists() {
            return candidate;
        }
    }
    // 一万个重名，认了
    target
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cancel_then_receive_and_send_on_one_link() {
        use super::super::model::OfferedFile;
        use super::super::source::SendSource;
        use std::net::{TcpListener, TcpStream};
        use std::os::windows::io::IntoRawSocket;

        // 两端使用真实的帧编解码和 Winsock 读写，回环连接无需占用已配对设备。
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let mut peer = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let (incoming, _) = listener.accept().unwrap();
        let mut session = BtSession::new(BtSocket::new(incoming.into_raw_socket() as _).unwrap());
        let offer = IncomingOffer {
            alias: "phone".into(),
            files: vec![OfferedFile {
                id: "a".into(),
                name: "sample.txt".into(),
                size: 3,
            }],
        };
        let dir = std::env::current_dir().unwrap().join(format!("ferry-bt-retry-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let target = dir.join("sample.txt");

        peer.write_all(&encode_frame(frame_type::DATA, b"x").unwrap()).unwrap();
        peer.write_all(&encode_frame(frame_type::CANCEL, &[]).unwrap()).unwrap();
        let result = session.receive_files(&offer, &dir, |_| {}).unwrap();
        assert!(matches!(result, TransferResult::Cancelled));
        assert!(!target.exists());

        peer.write_all(&encode_frame(frame_type::DATA, b"new").unwrap()).unwrap();
        peer.write_all(&encode_frame_text(frame_type::DONE, &build_done_json("a", 3)).unwrap()).unwrap();
        let mut saved = Vec::new();
        let result = session.receive_files(&offer, &dir, |p| {
            if matches!(p.direction, Direction::Saved) {
                saved.push(PathBuf::from(p.file_name));
            }
        }).unwrap();
        assert!(matches!(result, TransferResult::Done { .. }));
        assert_eq!(saved, [target.clone()]);
        assert_eq!(std::fs::read(&target).unwrap(), b"new");
        std::fs::remove_file(target).unwrap();
        std::fs::remove_dir(dir).unwrap();

        let files = [SendSource::Bytes { name: "other.txt".into(), data: b"test".to_vec() }];
        for cancel in [true, false] {
            peer.write_all(&encode_frame_text(frame_type::ACCEPT, &build_accept_json(true, "")).unwrap()).unwrap();
            let answer = if cancel { frame_type::CANCEL } else { frame_type::DONE_ACK };
            peer.write_all(&encode_frame(answer, &[]).unwrap()).unwrap();
            let result = session.send_sources(&files, "pc", |_| {}).unwrap();
            assert_eq!(session.is_cancelled(), cancel);
            assert_eq!(matches!(result, TransferResult::Done { .. }), !cancel);
        }
    }

    #[test]
    fn sanitize_strips_path_traversal() {
        assert_eq!(sanitize("../../etc/passwd"), "etc/passwd");
        assert_eq!(sanitize("a/../../../b.txt"), "a/b.txt");
        assert_eq!(sanitize("/absolute/path.txt"), "absolute/path.txt");
        assert_eq!(sanitize("./x.txt"), "x.txt");
        assert_eq!(sanitize("a//b.txt"), "a/b.txt");
    }

    #[test]
    fn sanitize_rejects_empty_after_cleanup() {
        assert_eq!(sanitize(""), "");
        assert_eq!(sanitize(".."), "");
        assert_eq!(sanitize("."), "");
        assert_eq!(sanitize("///"), "");
    }

    #[test]
    fn sanitize_replaces_colon_and_nul() {
        assert_eq!(sanitize("C:file.txt"), "C_file.txt");
        assert_eq!(sanitize("a\0b.txt"), "a_b.txt");
    }

    #[test]
    fn sanitize_backslash_becomes_separator() {
        // Windows 风格路径也要按目录处理
        assert_eq!(sanitize(r"照片\2026\a.jpg"), "照片/2026/a.jpg");
    }

    #[test]
    fn sanitize_prefixes_reserved_names() {
        assert_eq!(sanitize("CON"), "_CON");
        assert_eq!(sanitize("COM1.txt"), "_COM1.txt");
        // 不是保留名
        assert_eq!(sanitize("CONSOLE.txt"), "CONSOLE.txt");
        assert_eq!(sanitize("COM10.txt"), "COM10.txt");
    }

    #[test]
    fn sanitize_keeps_chinese() {
        assert_eq!(sanitize("测试文件.txt"), "测试文件.txt");
    }

    #[test]
    fn sanitize_replaces_windows_illegal_chars() {
        // Windows 文件名保留字符
        assert_eq!(sanitize(r#"a<b>c"d|e?f*g.txt"#), "a_b_c_d_e_f_g.txt");
        assert_eq!(sanitize("问号?.txt"), "问号_.txt");
        assert_eq!(sanitize("星号*.txt"), "星号_.txt");
        assert_eq!(sanitize("管道|.txt"), "管道_.txt");
    }

    #[test]
    fn sanitize_replaces_control_chars() {
        // ASCII 控制字符（0x00 - 0x1F）全部换成下划线
        assert_eq!(sanitize("a\u{1}b.txt"), "a_b.txt");
        assert_eq!(sanitize("a\tb.txt"), "a_b.txt");
        assert_eq!(sanitize("a\nb.txt"), "a_b.txt");
        assert_eq!(sanitize("a\rb.txt"), "a_b.txt");
        assert_eq!(sanitize("a\u{1F}b.txt"), "a_b.txt");
        // 0x20（空格）是合法字符，不能替换
        assert_eq!(sanitize("a b.txt"), "a b.txt");
    }

    #[test]
    fn sanitize_strips_trailing_dots_and_spaces() {
        // Windows 会自动裁掉末尾的点和空格，必须自己先处理，
        // 否则「以为的文件名」和「实际存成的」对不上
        assert_eq!(sanitize("a.txt."), "a.txt");
        assert_eq!(sanitize("a.txt   "), "a.txt");
        assert_eq!(sanitize("a.txt. . ."), "a.txt");
        assert_eq!(sanitize("dir. /b.txt"), "dir/b.txt");
    }

    #[test]
    fn sanitize_blocks_reserved_name_with_space_bypass() {
        // Windows 会把 "CON .txt" 当成设备 CON 打开。判断保留名前
        // 必须先去掉 stem 两端的空格和点。
        assert_eq!(sanitize("CON .txt"), "_CON .txt");
        // 直接写 CON.TXT 也要挡
        assert_eq!(sanitize("con.txt"), "_con.txt");
        // 前导空格会被前面的 trim 去掉，结果仍是 CON
        assert_eq!(sanitize(" CON.txt"), "_CON.txt");
        // 末尾的点
        assert_eq!(sanitize("CON..txt"), "_CON..txt");
        // 正常名字不能被误伤
        assert_eq!(sanitize("CONSOLE.txt"), "CONSOLE.txt");
        assert_eq!(sanitize("CONTENT.txt"), "CONTENT.txt");
    }

    #[test]
    fn sanitize_replaces_all_illegal_segment_chars() {
        // 整段都是非法字符 → 每个字符变成下划线（不是丢掉整段）
        assert_eq!(sanitize("a/???/b.txt"), "a/___/b.txt");
        // 控制字符同理
        assert_eq!(sanitize("\u{1}\u{2}/b.txt"), "__/b.txt");
        // 只有末尾的点会被去掉，整段变空才丢
        assert_eq!(sanitize("a/.../b.txt"), "a/b.txt");
    }

    #[test]
    fn sanitize_still_strips_traversal_with_illegal_chars() {
        // 加了字符过滤之后，路径穿越仍然要挡住。
        // 规则是「丢掉 . / .. 段」，不是「回退一层」：
        //   ../a/../../b.txt → 丢 .. → 留 a → 丢 .. → 丢 .. → 留 b.txt
        assert_eq!(sanitize("../a/../../b.txt"), "a/b.txt");
        assert_eq!(sanitize("../../etc/passwd"), "etc/passwd");
        assert_eq!(sanitize(r"..\..\windows\system32\evil.dll"), "windows/system32/evil.dll");
        // ".. " 去掉末尾空格后是 ".."，必须当穿越处理（丢掉这段）
        assert_eq!(sanitize("a/.. /b.txt"), "a/b.txt");
        // "..." 去掉末尾点后变空，整段丢掉
        assert_eq!(sanitize("a/.../b.txt"), "a/b.txt");
    }

    #[test]
    fn dedupe_adds_counter() {
        let dir = std::env::temp_dir().join("ferry-bt-dedupe-test");
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let a = dir.join("a.txt");
        assert_eq!(dedupe(a.clone()), a);

        std::fs::write(&a, b"x").unwrap();
        let second = dedupe(a.clone());
        assert_eq!(second.file_name().unwrap(), "a(1).txt");

        std::fs::write(&second, b"x").unwrap();
        let third = dedupe(a.clone());
        assert_eq!(third.file_name().unwrap(), "a(2).txt");

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn dedupe_handles_no_extension() {
        let dir = std::env::temp_dir().join("ferry-bt-dedupe-test2");
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let f = dir.join("README");
        std::fs::write(&f, b"x").unwrap();
        let second = dedupe(f.clone());
        assert_eq!(second.file_name().unwrap(), "README(1)");

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn type_names_used_in_errors() {
        // 只是确保这个函数能被调用到，日志里会用到
        assert_eq!(
            crate::bt::protocol::type_name(frame_type::OFFER),
            "OFFER"
        );
    }
}
