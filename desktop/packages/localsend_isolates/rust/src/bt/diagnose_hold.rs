//! 长时间保持的蓝牙会话探测。
//!
//! 和 `diagnose.rs` 的区别：这个**只连一次、保持不动**，用来排除
//! 「反复连接把手机端的 connected 标志搞乱」这个干扰。
//!
//! 安卓端 `BtServer` 有这段逻辑（`BtServer.kt` 里原注释）：
//!
//! > 同一时间只服务一条连接。已经有活着的连接就先拒掉新的，
//! > 否则两条连接同时读写同一个引擎状态会互相踩。
//!
//! 所以每断开一次，都要等手机端 `cleanupConnection()` 把 `connected`
//! 置回 false，才可能接下一次。测试里连续 connect/close 会撞上这个窗口期，
//! 表现就是「连上了但收不到任何帧」。
//!
//! 仅在授权的测试设备上运行。在 desktop 目录下使用 PowerShell。
//! ```text
//! $env:FERRY_BT_MAC = Read-Host "输入已配对的测试设备地址"
//! cargo test -p rust_lib_localsend_app --lib bt::diagnose_hold::diagnose_hold_connection -- --exact --ignored --nocapture
//! ```
//!
//! 它会保持连接 60 秒，期间手机如果在 Ferry 里点「发送」，就能看到 OFFER。

#![cfg(target_os = "windows")]

use super::protocol::{encode_frame_text, frame_type, parse_header, type_name, HEADER_SIZE};
use super::spp;
use super::win_socket::{BtSocket, SocketError};
use std::time::{Duration, Instant};

const POLL_SLICE: Duration = Duration::from_millis(300);

/// 读一帧，到 deadline 没凑齐返回 Ok(None)。
fn read_frame_until(
    sock: &BtSocket,
    buf: &mut Vec<u8>,
    deadline: Instant,
) -> Result<Option<(u8, Vec<u8>)>, SocketError> {
    loop {
        if buf.len() >= HEADER_SIZE {
            match parse_header(buf) {
                Some(h) => {
                    let total = HEADER_SIZE + h.payload_len as usize;
                    if buf.len() >= total {
                        let payload = buf[HEADER_SIZE..total].to_vec();
                        let ft = h.frame_type;
                        buf.drain(..total);
                        return Ok(Some((ft, payload)));
                    }
                }
                None => {
                    return Err(SocketError::Other(format!(
                        "magic 错位，缓冲区前 8 字节：{:02X?}",
                        &buf[..buf.len().min(8)]
                    )));
                }
            }
        }
        let now = Instant::now();
        if now >= deadline {
            return Ok(None);
        }
        let wait = POLL_SLICE.min(deadline - now);
        match sock.recv_some(65536, wait) {
            Ok(c) => {
                if c.is_empty() {
                    continue;
                }
                buf.extend_from_slice(&c);
            }
            Err(e) => return Err(e),
        }
    }
}

#[test]
#[ignore = "需要手机配合，手动运行，会保持连接 60 秒"]
fn diagnose_hold_connection() {
    let mac = std::env::var("FERRY_BT_MAC").expect("请先设置已配对测试设备的 FERRY_BT_MAC");
    let hold_secs: u64 = std::env::var("FERRY_BT_HOLD_SECS")
        .ok()
        .and_then(|s| s.parse().ok())
        .unwrap_or(60);

    println!("\n===== Ferry 蓝牙保持连接测试 =====");
    println!("目标: {mac}");
    println!("保持: {hold_secs} 秒\n");

    println!("[1] 连接");
    let t0 = Instant::now();
    let sock = match spp::spp_connect(&mac) {
        Ok(s) => {
            println!("    ✓ 连接成功，耗时 {:.2}s", t0.elapsed().as_secs_f32());
            s
        }
        Err(e) => {
            println!("    ✗ 失败：{e}");
            println!("\n如果报 10049 / 10061：手机端可能还在收拾上一次连接。");
            println!("等 30 秒再试，或者在手机上把「蓝牙传输」关掉重开一次。");
            panic!("连接失败");
        }
    };

    println!("\n[2] 保持 {hold_secs} 秒，期间收到的帧都会打印");
    println!("    （现在去手机上 Ferry 里点「发送」，选一个文件发给电脑）");

    let mut buf: Vec<u8> = Vec::new();
    let deadline = Instant::now() + Duration::from_secs(hold_secs);
    let mut total = 0usize;

    while Instant::now() < deadline {
        match read_frame_until(&sock, &mut buf, deadline) {
            Ok(Some((ft, payload))) => {
                total += 1;
                let text = String::from_utf8_lossy(&payload);
                let preview: String = text.chars().take(200).collect();
                println!(
                    "    [{:.1}s] 帧 {} (0x{ft:02X})，{} 字节",
                    t0.elapsed().as_secs_f32(),
                    type_name(ft),
                    payload.len()
                );
                println!("            内容：{preview}");
            }
            Ok(None) => break,
            Err(SocketError::PeerClosed) => {
                println!("    [{:.1}s] 对端关闭", t0.elapsed().as_secs_f32());
                break;
            }
            Err(e) => {
                println!("    [{:.1}s] 读取错误：{e}", t0.elapsed().as_secs_f32());
                break;
            }
        }
    }

    println!("\n[3] 主动发 HELLO");
    let hello = encode_frame_text(frame_type::HELLO, r#"{"alias":"Ferry-Windows","version":1}"#)
        .expect("编码失败");
    match sock.send_all(&hello, Duration::from_secs(10)) {
        Ok(()) => println!("    ✓ 已发送 {} 字节", hello.len()),
        Err(e) => println!("    ✗ {e}"),
    }

    sock.close();
    println!("\n===== 结束 =====");
    println!("总共收到 {total} 帧");
    if total == 0 {
        println!("一帧都没收到。可能原因：");
        println!("  1. 手机上「蓝牙传输」开关没真的打开（界面显示开着不代表服务在跑）");
        println!("  2. 手机端还挂着上一次的会话，没接受这一次");
        println!("  3. 手机端 accept 循环出了问题，需要在手机上关掉重开");
    }
}
