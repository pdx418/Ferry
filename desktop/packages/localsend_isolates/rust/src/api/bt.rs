//! 蓝牙模块的 frb 桥接层。
//!
//! 把 `crate::bt` 暴露给 Dart。设计原则和现有 API（`discovery.rs` / `server.rs`）一致：
//!
//! - **长生命周期对象**用 `pub struct RsXxx`，Dart 侧持有它
//! - **事件流**用 `StreamSink<T>`，Dart 侧 `Stream`
//! - **纯数据**用 `pub struct` 直接映射
//!
//! # 线程模型
//!
//! 蓝牙 socket 是阻塞式的（非阻塞 + 轮询），所以所有会话操作都放到
//! `spawn_blocking` 里跑，不占用 frb 的异步执行器。
//!
//! `BtSession` 内部保证「只有一个读者」，Dart 侧不需要关心这个。

#![cfg(target_os = "windows")]

use flutter_rust_bridge::frb;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;

use tokio::sync::Mutex;

use crate::bt::engine::BtSession;
use crate::bt::model::{Direction, IncomingOffer, LinkState, TransferProgress, TransferResult};
use crate::bt::{send as bt_send, spp};

/// 一个已配对的蓝牙设备。
pub struct RsBtDevice {
    /// 显示名。
    pub name: String,
    /// `AA:BB:CC:DD:EE:FF`。
    pub address: String,
    /// 是否当前连着。
    pub connected: bool,
}

/// 传输进度（每帧推一次）。
pub struct RsBtProgress {
    /// recv / send 为进度，saved 的 file_name 为已落盘的实际路径。
    pub direction: String,
    pub file_name: String,
    pub current_index: u32,
    pub file_count: u32,
    pub done_bytes: u64,
    pub total_bytes: u64,
    /// 0.0 - 1.0。
    pub fraction: f32,
}

impl From<TransferProgress> for RsBtProgress {
    fn from(p: TransferProgress) -> Self {
        // 先算 fraction —— 它会借用 p，必须在移走 file_name 之前
        let fraction = p.fraction();
        Self {
            direction: match p.direction {
                Direction::Recv => "recv".into(),
                Direction::Saved => "saved".into(),
                Direction::Send => "send".into(),
            },
            file_name: p.file_name,
            current_index: p.current_index as u32,
            file_count: p.file_count as u32,
            done_bytes: p.done_bytes,
            total_bytes: p.total_bytes,
            fraction,
        }
    }
}

/// 传输结果。
pub enum RsBtResult {
    /// 成功，附带落地路径（接收）或文件名（发送）。
    Done { files: Vec<String> },
    /// 失败原因。
    Failed { reason: String },
    /// 对端取消。
    Cancelled,
}

impl From<TransferResult> for RsBtResult {
    fn from(r: TransferResult) -> Self {
        match r {
            TransferResult::Done { files } => RsBtResult::Done { files },
            TransferResult::Failed(reason) => RsBtResult::Failed { reason },
            TransferResult::Cancelled => RsBtResult::Cancelled,
        }
    }
}

/// 一条已建立的蓝牙链路。
///
/// Dart 侧拿到它之后可以 `receive` / `send` / `wait_offer`，
/// 用完 `close`。同一时刻**只能有一个操作在跑**（内部用 Mutex 保护）。
pub struct RsBtLink {
    session: Arc<Mutex<Option<BtSession>>>,
    /// 底层的 socket 引用，独立于 `session` 保存一份。
    ///
    /// # 为什么需要它
    ///
    /// `close()` 要能立刻打断一条正在阻塞的操作（等 OFFER、收文件、发文件）。
    /// 那些操作都持有 `session` 的 Mutex，`close()` 如果先抢 Mutex 会死等，
    /// 用户点了「断开」界面就卡住，直到对面自己断开或超时。
    ///
    /// 有了这个独立句柄，`close()` 可以先 `socket.close()` —— 阻塞中的
    /// `recv` 会因为 `is_closed()` / socket 失效而立刻返回，Mutex 随后就 release。
    sock: Option<Arc<crate::bt::win_socket::BtSocket>>,
    /// 用户主动关闭的标志。Dart 侧调 `close` 时置位。
    closed: Arc<AtomicBool>,
    /// 对端设备名。收到 HELLO 后由后台任务同步进来。
    peer_alias: Arc<std::sync::RwLock<String>>,
}

impl RsBtLink {
    /// 对端设备名。收到 HELLO 后才有值。
    ///
    /// 保持 `async` 是为了不破坏已生成的 frb 绑定（`frb_generated.rs` 里
    /// 按 async 生成的 wire 函数）。内部用 `RwLock`，不会真正 await 等待。
    ///
    /// # 为什么以前永远是空串
    ///
    /// 老实现有个 `peer_alias: Arc<Mutex<String>>`，但**从来没有人往里写** ——
    /// `BtSession` 收到 HELLO 时只更新了自己的 `peer_alias` 字段，
    /// 桥接层这份副本一直是 `String::new()`。界面就永远显示不出手机名字。
    ///
    /// 现在 `wait_offer` / `receive` 每次拿到 session 锁之后都会把
    /// `BtSession::peer_alias()` 同步进来（见 `sync_peer_alias`）。
    pub async fn peer_alias(&self) -> String {
        self.peer_alias
            .read()
            .map(|s| s.clone())
            .unwrap_or_default()
    }

    /// 把 `BtSession` 里记下的 alias 同步到本对象。
    ///
    /// 由 `wait_offer` / `receive` 在拿到 session 锁之后调用 ——
    /// 那时候 `BtSession.peer_alias` 才是最新的。
    fn sync_peer_alias(&self, alias: &str) {
        if alias.is_empty() {
            return;
        }
        if let Ok(mut w) = self.peer_alias.write() {
            if w.is_empty() {
                *w = alias.to_string();
            }
        }
    }

    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Relaxed)
    }

    /// 给对端发一个 HELLO。
    pub async fn send_hello(&self, alias: String) -> Result<(), String> {
        let session = Arc::clone(&self.session);
        tokio::task::spawn_blocking(move || {
            let guard = session.blocking_lock();
            let Some(s) = guard.as_ref() else {
                return Err("链路已关闭".into());
            };
            s.send_hello(&alias).map_err(|e| e.to_string())
        })
        .await
        .map_err(|e| format!("发送任务失败：{e}"))?
    }

    /// 等对端发 OFFER。`timeout_ms` 是总等待时长。
    ///
    /// 返回 `None` 表示超时。
    pub async fn wait_offer(&self, timeout_ms: u64) -> Result<Option<RsBtOffer>, String> {
        let session = Arc::clone(&self.session);

        let (result, alias) = tokio::task::spawn_blocking(move || {
            let mut guard = session.blocking_lock();
            let Some(s) = guard.as_mut() else {
                return Err("链路已关闭".into());
            };
            let r = s.wait_offer(Duration::from_millis(timeout_ms));
            // 等 OFFER 的过程中可能顺带收到 HELLO，这里把 alias 带出去
            let alias = s.peer_alias().to_string();
            Ok::<_, String>((r.map(|o| o.map(RsBtOffer::from)), alias))
        })
        .await
        .map_err(|e| format!("等待任务失败：{e}"))??;

        self.sync_peer_alias(&alias);
        result.map_err(|e| e.to_string())
    }

    /// 回 ACCEPT / 拒绝。
    pub async fn send_accept(&self, accepted: bool, reason: String) -> Result<(), String> {
        let session = Arc::clone(&self.session);
        tokio::task::spawn_blocking(move || {
            let guard = session.blocking_lock();
            let Some(s) = guard.as_ref() else {
                return Err("链路已关闭".into());
            };
            s.send_accept(accepted, &reason).map_err(|e| e.to_string())
        })
        .await
        .map_err(|e| format!("发送任务失败：{e}"))?
    }

    /// 收文件。进度通过 `sink` 推给 Dart。
    ///
    /// # 失败必须走 Err，不能走 Ok(Failed)
    ///
    /// frb 2.12 把 `StreamSink<T>` 参数 + `Result<R, String>` 返回值的函数
    /// 生成成 Dart 侧的 `Stream<T>` —— **返回值被静默丢弃**。
    /// 也就是说 `Ok(RsBtResult::Failed(..))` 在 Dart 看来和成功一模一样，
    /// 界面永远显示「接收完成」。
    ///
    /// 所以这里把 Failed / Cancelled 都翻成 `Err`，让 Dart 侧的
    /// `await for` 能抛异常、界面能标红。
    pub async fn receive(
        &self,
        offer: RsBtOffer,
        save_dir: String,
        sink: StreamSink<RsBtProgress>,
    ) -> Result<RsBtResult, String> {
        let dir = PathBuf::from(save_dir);
        if let Err(e) = std::fs::create_dir_all(&dir) {
            return Err(format!("建保存目录失败：{e}"));
        }
        let inner: IncomingOffer = offer.into();

        let session = Arc::clone(&self.session);

        let (r, alias) = tokio::task::spawn_blocking(move || {
            let mut guard = session.blocking_lock();
            let Some(s) = guard.as_mut() else {
                return Err("链路已关闭".into());
            };

            let r = s.receive_files(&inner, &dir, |p| {
                let _ = sink.add(RsBtProgress::from(p));
            });

            let alias = s.peer_alias().to_string();
            Ok::<_, String>((r, alias))
        })
        .await
        .map_err(|e| format!("接收任务失败：{e}"))??;

        self.sync_peer_alias(&alias);

        match r {
            Ok(TransferResult::Done { files }) => Ok(RsBtResult::Done { files }),
            Ok(TransferResult::Failed(reason)) => Err(reason),
            Ok(TransferResult::Cancelled) => Err("传输已取消".into()),
            Err(e) => Err(e.to_string()),
        }
    }

    /// 发一批东西。进度通过 `sink` 推给 Dart。
    ///
    /// `items` 里每一项是 [RsBtSendItem]，可以是磁盘文件（`path` 有值），
    /// 也可以是内存字节（`bytes` 有值）。后者用于「文本」和「剪贴板」。
    ///
    /// 失败一律走 `Err`，理由同 [RsBtLink::receive]。
    pub async fn send(
        &self,
        items: Vec<RsBtSendItem>,
        alias: String,
        sink: StreamSink<RsBtProgress>,
    ) -> Result<RsBtResult, String> {
        let sources: Vec<crate::bt::source::SendSource> = items
            .into_iter()
            .map(|i| {
                if let Some(p) = i.path {
                    crate::bt::source::SendSource::from_selected(PathBuf::from(p), i.name)
                } else {
                    crate::bt::source::SendSource::Bytes {
                        name: i.name,
                        data: i.bytes.unwrap_or_default(),
                    }
                }
            })
            .collect();

        let session = Arc::clone(&self.session);

        let r = tokio::task::spawn_blocking(move || {
            let mut guard = session.blocking_lock();
            let Some(s) = guard.as_mut() else {
                return Err("链路已关闭".into());
            };
            Ok::<_, String>(s.send_sources(&sources, &alias, |p| {
                let _ = sink.add(RsBtProgress::from(p));
            }))
        })
        .await
        .map_err(|e| format!("发送任务失败：{e}"))??;

        match r {
            Ok(TransferResult::Done { files }) => Ok(RsBtResult::Done { files }),
            Ok(TransferResult::Failed(reason)) => Err(reason),
            Ok(TransferResult::Cancelled) => Err("传输已取消".into()),
            Err(e) => Err(e.to_string()),
        }
    }

    /// 关闭链路。可重复调。
    ///
    /// # 为什么先关 socket 再抢锁
    ///
    /// 如果有操作正在阻塞（等 OFFER / 收文件 / 发文件），它持有 `session`
    /// 的 Mutex。直接 `lock().await` 会一直等它结束 —— 而它可能正在
    /// 等一个永远不来的帧。用户点「断开」就会卡住。
    ///
    /// 先关底层 socket：阻塞中的 `recv` 会看到 `closed` 置位立刻返回，
    /// 操作结束、释放 Mutex，`close()` 随后立刻拿到锁。
    pub async fn close(&self) {
        self.closed.store(true, Ordering::SeqCst);

        // 关键：绕过 session 的锁，直接打断底层 socket
        if let Some(sock) = &self.sock {
            sock.close();
        }

        let session = Arc::clone(&self.session);
        // 用 try_lock 姿势：socket 已经关了，正在跑的操作会很快退出。
        // 放在 blocking 线程里等，避免卡住 async 执行器。
        let _ = tokio::task::spawn_blocking(move || {
            let mut guard = session.blocking_lock();
            if let Some(s) = guard.as_ref() {
                s.close();
            }
            *guard = None;
        })
        .await;
    }
}

/// 一个要发送的东西。
///
/// - 磁盘文件：`path` 有值，`bytes` 为 null
/// - 文本 / 剪贴板：`path` 为 null，`bytes` 是 UTF-8 内容，`name` 是文件名
pub struct RsBtSendItem {
    /// 对端看到的文件名。
    pub name: String,
    /// 磁盘路径（文件/文件夹来源）。
    pub path: Option<String>,
    /// 内存字节（文本/剪贴板来源）。
    pub bytes: Option<Vec<u8>>,
}

/// OFFER 里的一文件。
pub struct RsBtFile {
    pub id: String,
    pub name: String,
    pub size: u64,
}

/// 收到的 OFFER。
pub struct RsBtOffer {
    pub alias: String,
    pub files: Vec<RsBtFile>,
    pub total_bytes: u64,
    pub file_count: u32,
}

impl From<IncomingOffer> for RsBtOffer {
    fn from(o: IncomingOffer) -> Self {
        // 先取统计值 —— 它们借用 o，必须在移走字段之前
        let total_bytes = o.total_bytes();
        let file_count = o.file_count() as u32;
        Self {
            alias: o.alias,
            total_bytes,
            file_count,
            files: o
                .files
                .into_iter()
                .map(|f| RsBtFile {
                    id: f.id,
                    name: f.name,
                    size: f.size,
                })
                .collect(),
        }
    }
}

impl From<RsBtOffer> for IncomingOffer {
    fn from(o: RsBtOffer) -> Self {
        IncomingOffer {
            alias: o.alias,
            files: o
                .files
                .into_iter()
                .map(|f| crate::bt::model::OfferedFile {
                    id: f.id,
                    name: f.name,
                    size: f.size,
                })
                .collect(),
        }
    }
}

/// 本机蓝牙适配器是否可用。
#[frb(sync)]
pub fn bt_available() -> bool {
    spp::is_bluetooth_available()
}

/// 列出系统里已配对的蓝牙设备。
pub fn bt_list_paired_devices() -> Result<Vec<RsBtDevice>, String> {
    spp::list_paired_devices().map(|v| {
        v.into_iter()
            .map(|d| RsBtDevice {
                name: d.name,
                address: d.address,
                connected: d.connected,
            })
            .collect()
    })
}

/// 连到手机上 Ferry 的蓝牙服务。
///
/// `mac` 形如 `AA:BB:CC:DD:EE:FF`。返回的 link 用完要 `close`。
pub async fn bt_connect(mac: String) -> Result<RsBtLink, String> {
    // 连接是阻塞的（非阻塞 socket + 轮询），必须放到 blocking 线程池
    let result = tokio::task::spawn_blocking(move || spp::spp_connect(&mac))
        .await
        .map_err(|e| format!("连接任务失败：{e}"))?;

    match result {
        Ok(sock) => {
            let session = BtSession::new(sock);
            // 单独留一份 socket 引用，给 close() 打断阻塞用
            let sock_ref = session.socket_handle();
            Ok(RsBtLink {
                session: Arc::new(Mutex::new(Some(session))),
                sock: Some(sock_ref),
                closed: Arc::new(AtomicBool::new(false)),
                peer_alias: Arc::new(std::sync::RwLock::new(String::new())),
            })
        }
        Err(e) => Err(e.to_string()),
    }
}

/// 估算一批文件的总字节数（给界面显示用）。
#[frb(sync)]
pub fn bt_total_bytes(paths: Vec<String>) -> u64 {
    let refs: Vec<&std::path::Path> = paths.iter().map(|p| std::path::Path::new(p)).collect();
    bt_send::total_bytes_of(&refs)
}

/// 链路状态的中文标签。
#[frb(sync)]
pub fn bt_link_state_label(connected: bool, connecting: bool, error: Option<String>) -> String {
    let state = if let Some(e) = error {
        LinkState::Failed(e)
    } else if connecting {
        LinkState::Connecting
    } else if connected {
        LinkState::Connected
    } else {
        LinkState::Offline
    };
    state.label()
}

// frb 需要显式导入 StreamSink 类型
use crate::frb_generated::StreamSink;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn progress_direction_mapping() {
        let p = TransferProgress {
            direction: Direction::Recv,
            file_name: "a.txt".into(),
            current_index: 1,
            file_count: 2,
            done_bytes: 50,
            total_bytes: 100,
        };
        let r = RsBtProgress::from(p);
        assert_eq!(r.direction, "recv");
        assert!((r.fraction - 0.5).abs() < 1e-6);

        let p2 = TransferProgress {
            direction: Direction::Send,
            ..TransferProgress {
                direction: Direction::Recv,
                file_name: String::new(),
                current_index: 0,
                file_count: 0,
                done_bytes: 0,
                total_bytes: 0,
            }
        };
        assert_eq!(RsBtProgress::from(p2).direction, "send");
    }

    #[test]
    fn completed_file_event_carries_deduplicated_name() {
        let event = RsBtProgress::from(TransferProgress {
            direction: Direction::Saved,
            file_name: "folder/report(1).txt".into(),
            current_index: 1,
            file_count: 2,
            done_bytes: 20,
            total_bytes: 100,
        });
        assert_eq!(event.direction, "saved");
        assert_eq!(event.file_name, "folder/report(1).txt");
        assert_eq!(event.current_index, 1);
    }

    #[test]
    fn offer_roundtrip() {
        let o = IncomingOffer {
            alias: "tst".into(),
            files: vec![crate::bt::model::OfferedFile {
                id: "1".into(),
                name: "x.txt".into(),
                size: 42,
            }],
        };
        let rs: RsBtOffer = o.clone().into();
        assert_eq!(rs.total_bytes, 42);
        assert_eq!(rs.file_count, 1);
        let back: IncomingOffer = rs.into();
        assert_eq!(back.alias, o.alias);
        assert_eq!(back.files.len(), 1);
        assert_eq!(back.files[0].name, "x.txt");
    }

    #[test]
    fn result_mapping() {
        let done: RsBtResult = TransferResult::Done {
            files: vec!["a".into()],
        }
        .into();
        assert!(matches!(done, RsBtResult::Done { files } if files.len() == 1));

        let failed: RsBtResult = TransferResult::Failed("坏了".into()).into();
        assert!(matches!(failed, RsBtResult::Failed { reason } if reason == "坏了"));

        let cancelled: RsBtResult = TransferResult::Cancelled.into();
        assert!(matches!(cancelled, RsBtResult::Cancelled));
    }

    #[test]
    fn link_state_labels_via_api() {
        assert_eq!(bt_link_state_label(true, false, None), "已连接");
        assert_eq!(bt_link_state_label(false, true, None), "正在连接…");
        assert_eq!(bt_link_state_label(false, false, None), "未连接");
        assert!(bt_link_state_label(false, false, Some("超时".into())).contains("超时"));
    }
}
