//! 发送文件的状态机。
//!
//! # 流程
//!
//! ```text
//! 1. 构造 entries: [{id: uuid, name, size}, ...]
//! 2. 发 OFFER，等 ACCEPT（最多 120 秒）
//! 3. 对每个文件：
//!      while 有数据:
//!          chunk = read(3960)
//!          if peer_cancelled: 中止
//!          send(DATA, chunk)
//!      send(DONE, {id, bytes})
//!      等 DONE_ACK（最多 30 秒）   ← 关键
//! ```
//!
//! # 为什么必须等 DONE_ACK
//!
//! 本地写入成功时，数据可能仍在 RFCOMM 缓冲区内。提前关闭会截断文件。
//! 等待接收端确认完成后再结束会话。

//! # `sending` 标志
//!
//! 发送期间接收线程不许从队列抢帧，否则会把 ACCEPT 抢走导致永远等不到。
//! Rust 版里因为发送和接收都在同一个 `BtSession` 上串行调用，
//! 天然不会有这个问题 —— 但**不要**在多线程里同时调 send 和 receive。

#![cfg(target_os = "windows")]

use std::io::Read;
use std::path::Path;
use std::time::{Duration, Instant};

use super::engine::BtSession;
use super::model::{
    build_offer_json, parse_accept, Direction, OfferedFile, TransferProgress, TransferResult,
};
use super::protocol::{encode_frame_text, frame_type, CHUNK_SIZE};
use super::source::SendSource;
use super::win_socket::SocketError;

/// 等 ACCEPT 多久。对方要人工点确认，给足时间。
const WAIT_ACCEPT: Duration = Duration::from_secs(120);

/// 等 DONE_ACK 多久。
///
/// 按 78 KB/s 传 1 MB 约 13 秒，留足余量。太短会导致大文件的
/// 最终确认被误判成失败。
const WAIT_DONE_ACK: Duration = Duration::from_secs(30);

/// 发送时每块的超时。
const SEND_CHUNK_TIMEOUT: Duration = Duration::from_secs(30);

impl BtSession {
    /// 发一批东西给对端。
    ///
    /// `sources` 里每一项可以是磁盘文件，也可以是内存字节（文本 / 剪贴板）。
    /// 返回 `Ok(Done { files })` 时 `files` 里是文件名（不含路径）。
    pub fn send_sources(
        &mut self,
        sources: &[SendSource],
        alias: &str,
        mut on_progress: impl FnMut(TransferProgress),
    ) -> Result<TransferResult, SocketError> {
        self.begin_transfer();
        if sources.is_empty() {
            return Ok(TransferResult::Failed("没有要发的东西".into()));
        }

        // ---- 1. 构造清单
        let mut entries: Vec<(OfferedFile, SendSource)> = Vec::with_capacity(sources.len());
        for src in sources {
            if let Err(e) = src.validate() {
                return Ok(TransferResult::Failed(e));
            }
            entries.push((
                OfferedFile {
                    id: uuid_v4(),
                    name: src.name(),
                    size: src.size(),
                },
                src.clone(),
            ));
        }

        let total: u64 = entries.iter().map(|(e, _)| e.size).sum();
        let files: Vec<OfferedFile> = entries.iter().map(|(e, _)| e.clone()).collect();

        // ---- 2. 发 OFFER
        let offer_json = build_offer_json(alias, &files);
        let frame = encode_frame_text(frame_type::OFFER, &offer_json).map_err(SocketError::Other)?;
        self.raw_send(&frame, SEND_CHUNK_TIMEOUT)?;

        // ---- 3. 等 ACCEPT
        let deadline = Instant::now() + WAIT_ACCEPT;
        let mut accepted: Option<(bool, String)> = None;
        while Instant::now() < deadline {
            match self.read_frame_until(deadline)? {
                Some((ft, payload)) => {
                    if ft == frame_type::ACCEPT {
                        accepted = Some(parse_accept(&payload));
                        break;
                    }
                    if ft == frame_type::ERROR {
                        let msg = String::from_utf8_lossy(&payload).to_string();
                        return Ok(TransferResult::Failed(msg));
                    }
                    if ft == frame_type::CANCEL {
                        return Ok(TransferResult::Cancelled);
                    }
                    // HELLO 之类，忽略继续等
                }
                None => break,
            }
        }

        match accepted {
            Some((true, _)) => {}
            Some((false, reason)) => {
                return Ok(TransferResult::Failed(if reason.is_empty() {
                    "对方拒绝了".into()
                } else {
                    reason
                }));
            }
            None => return Ok(TransferResult::Failed("等对方接受超时".into())),
        }

        // ---- 4. 逐文件发送
        let mut sent_total: u64 = 0;
        let mut sent_names: Vec<String> = Vec::new();

        for (idx, (entry, source)) in entries.iter().enumerate() {
            if self.is_cancelled() {
                return Ok(TransferResult::Cancelled);
            }

            on_progress(TransferProgress {
                direction: Direction::Send,
                file_name: entry.name.clone(),
                current_index: idx + 1,
                file_count: entries.len(),
                done_bytes: sent_total,
                total_bytes: total,
            });

            let mut sent_this: u64 = 0;
            let mut buf = vec![0u8; CHUNK_SIZE];

            // 按来源类型分别读。
            // 文件走 File::read，内存字节直接切片。
            let mut file_handle = match source {
                SendSource::File(p) | SendSource::NamedFile { path: p, .. } => match std::fs::File::open(p) {
                    Ok(f) => Some(f),
                    Err(e) => {
                        let _ = self.send_error(&format!("打开文件失败：{e}"));
                        return Ok(TransferResult::Failed(format!("打开文件失败：{e}")));
                    }
                },
                SendSource::Bytes { .. } => None,
            };
            let mut byte_offset = 0usize;

            loop {
                if self.is_cancelled() {
                    return Ok(TransferResult::Cancelled);
                }

                let n = match source {
                    SendSource::File(_) | SendSource::NamedFile { .. } => {
                        let fh = file_handle.as_mut().expect("文件源必须有句柄");
                        match fh.read(&mut buf) {
                            Ok(0) => break,
                            Ok(n) => n,
                            Err(e) => {
                                let _ = self.send_error(&format!("读文件失败：{e}"));
                                return Ok(TransferResult::Failed(format!(
                                    "读文件失败：{e}"
                                )));
                            }
                        }
                    }
                    SendSource::Bytes { data, .. } => {
                        if byte_offset >= data.len() {
                            break;
                        }
                        let end = (byte_offset + CHUNK_SIZE).min(data.len());
                        let n = end - byte_offset;
                        buf[..n].copy_from_slice(&data[byte_offset..end]);
                        byte_offset = end;
                        n
                    }
                };

                let data_frame = super::protocol::encode_frame(frame_type::DATA, &buf[..n])
                    .map_err(SocketError::Other)?;
                self.raw_send(&data_frame, SEND_CHUNK_TIMEOUT)?;

                sent_this += n as u64;
                sent_total += n as u64;

                on_progress(TransferProgress {
                    direction: Direction::Send,
                    file_name: entry.name.clone(),
                    current_index: idx + 1,
                    file_count: entries.len(),
                    done_bytes: sent_total,
                    total_bytes: total,
                });
            }

            // 发 DONE
            self.send_done(&entry.id, sent_this)?;

            // ★ 等 DONE_ACK。不等就关连接会丢数据（实测丢过 46%）。
            match self.wait_done_ack(WAIT_DONE_ACK) {
                Ok(true) => {}
                Ok(false) => {
                    // 没等到 ACK：可能是对端崩了、或者超时。
                    // 这种情况下文件可能不完整 —— 要明确告诉调用方。
                    return Ok(TransferResult::Failed(format!(
                        "{} 发完了但没收到对方确认（可能不完整）",
                        entry.name
                    )));
                }
                Err(e) => {
                    return Ok(TransferResult::Failed(format!(
                        "等 {} 的确认时出错：{e}",
                        entry.name
                    )));
                }
            }

            sent_names.push(entry.name.clone());
        }

        Ok(TransferResult::Done {
            files: sent_names,
        })
    }
}

/// 直接发原始字节（不走 `send_data`，因为已经编好帧了）。
///
/// `BtSession` 里的 `raw_send` 需要访问私有字段，所以用个 trait 扩展。
trait RawSend {
    fn raw_send(&self, data: &[u8], timeout: Duration) -> Result<(), SocketError>;
}

impl RawSend for BtSession {
    fn raw_send(&self, data: &[u8], timeout: Duration) -> Result<(), SocketError> {
        self.socket_ref().send_all(data, timeout)
    }
}

/// 生成一个 uuid。
///
/// # 为什么直接用 `uuid` crate
///
/// 老实现是自己拼的：拿纳秒时间戳 + **栈变量的地址** 凑 16 字节。
/// 那个地址在同一次循环里几乎总是一模一样（复用同一个栈槽），
/// 所以真正的熵只有时间戳。
///
/// 后果：连续发多个文件时，如果循环跑得比时间戳精度快，就会生成相同的 id。
/// 而 id 是用来对账的 —— 两个文件 id 相同，对端的 DONE 就分不清是哪个，
/// 会出现「A 显示完成、B 永远等不到确认」。
///
/// `uuid` crate 已经在 `Cargo.toml` 里（features 含 `v4`），直接用它的
/// `Uuid::new_v4()`：内部用操作系统 CSPRNG，每次都是真随机。
fn uuid_v4() -> String {
    uuid::Uuid::new_v4().to_string()
}

/// 从路径列表里算出总字节数（给界面显示用）。
pub fn total_bytes_of(paths: &[&Path]) -> u64 {
    paths
        .iter()
        .filter_map(|p| std::fs::metadata(p).ok())
        .filter(|m| m.is_file())
        .map(|m| m.len())
        .sum()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn uuid_looks_like_v4() {
        let u = uuid_v4();
        assert_eq!(u.len(), 36, "uuid 长度应是 36，实际 {}", u.len());
        assert_eq!(u.chars().filter(|c| *c == '-').count(), 4);
        // version 位是 4
        let bytes: Vec<&str> = u.split('-').collect();
        assert!(bytes[2].starts_with('4'), "version 位不是 4：{}", bytes[2]);
        // variant 位
        let variant = bytes[3].chars().next().unwrap();
        assert!(
            matches!(variant, '8' | '9' | 'a' | 'b'),
            "variant 位不对：{variant}"
        );
    }

    #[test]
    fn uuid_is_unique_across_calls() {
        let a = uuid_v4();
        let b = uuid_v4();
        assert_ne!(a, b, "两次生成的 uuid 不该相同");
    }

    #[test]
    fn uuid_uniqueOver100Calls() {
        // 老实现用「纳秒 + 栈地址」，连续调用容易撞。
        // 这里连生 100 个，必须一个不重。
        use std::collections::HashSet;
        let mut seen = HashSet::new();
        for i in 0..100 {
            let u = uuid_v4();
            assert!(seen.insert(u.clone()), "第 {i} 个 uuid 重复了：{u}");
        }
        assert_eq!(seen.len(), 100);
    }

    #[test]
    fn uuid_is_valid_format() {
        // 每个都必须是标准 36 位、带 version/variant 位的格式
        for _ in 0..20 {
            let u = uuid_v4();
            assert_eq!(u.len(), 36, "长度不对：{u}");
            assert_eq!(u.chars().filter(|c| *c == '-').count(), 4, "连字符不对：{u}");
            let parsed = uuid::Uuid::parse_str(&u);
            assert!(parsed.is_ok(), "不是合法 uuid：{u}");
            let p = parsed.unwrap();
            assert_eq!(p.get_version_num(), 4, "version 不是 4：{u}");
            assert_eq!(p.get_variant(), uuid::Variant::RFC4122, "variant 不对：{u}");
        }
    }

    #[test]
    fn total_bytes_skips_missing() {
        // 不存在的路径不该 panic
        let missing = Path::new("C:\\definitely-not-exist-12345.txt");
        assert_eq!(total_bytes_of(&[missing]), 0);
    }

    #[test]
    fn total_bytes_sums_files() {
        let dir = std::env::temp_dir().join("ferry-bt-total-test");
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let a = dir.join("a.bin");
        let b = dir.join("b.bin");
        std::fs::write(&a, vec![0u8; 100]).unwrap();
        std::fs::write(&b, vec![0u8; 250]).unwrap();
        assert_eq!(total_bytes_of(&[a.as_path(), b.as_path()]), 350);
        let _ = std::fs::remove_dir_all(&dir);
    }
}
