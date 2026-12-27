//! 蓝牙连通性探测（手动运行的诊断工具，不是单测）。
//!
//! 仅在授权的测试设备上运行。在 desktop 目录下使用 PowerShell。
//! ```text
//! $env:FERRY_BT_MAC = Read-Host "输入已配对的测试设备地址"
//! cargo test -p rust_lib_localsend_app --lib bt::diagnose::diagnose_connect_and_receive_hello -- --exact --ignored --nocapture
//! ```
//! 它做的事：
//!   1. 列出已配对设备
//!   2. 连到目标设备
//!   3. 等一帧（期望 HELLO）
//!   4. 发一个 HELLO 回去
//!   5. 再等几秒看有没有回应
//!
//! # 循环写法上的坑
//!
//! 第一版这里写成 `while now < deadline { read_one_frame() }`，
//! 而 `read_one_frame` 内部又是「读不到就 continue 继续读」。
//! 结果外层 deadline 永远轮不到检查 —— `recv_some` 每次等 5 秒、
//! 超时返回空、内层 continue，外层的 15 秒上限形同虚设。
//! 实测测试进程跑了 350 秒才被 Tauri/PowerShell 的超时掐掉。
//!
//! 现在改成分层超时：外层的 deadline 传给内层的 `recv_some`，
//! 内层超时就把它当成「本轮没数据」返回 `Ok(None)`，外层再判 deadline。

#![cfg(target_os = "windows")]

use super::protocol::{encode_frame_text, frame_type, parse_header, type_name, HEADER_SIZE};
use super::spp;
use super::win_socket::{BtSocket, SocketError};
use std::time::{Duration, Instant};

/// 默认目标：用户手机上 Ferry 的地址。

/// 单次 `recv` 最多等多久。不能太大，否则外层 deadline 反应迟钝。
const POLL_SLICE: Duration = Duration::from_millis(300);

/// 读一帧。到 `deadline` 还没凑齐就返回 `Ok(None)`。
///
/// 返回：
///   - `Ok(Some((type, payload)))` 读到完整帧
///   - `Ok(None)`                  到点了还没读全
///   - `Err(PeerClosed)`           对端关了
fn read_one_frame_until(
    sock: &BtSocket,
    buf: &mut Vec<u8>,
    deadline: Instant,
) -> Result<Option<(u8, Vec<u8>)>, SocketError> {
    loop {
        // 缓冲区里已经有完整的帧了吗？
        if buf.len() >= HEADER_SIZE {
            match parse_header(buf) {
                Some(h) => {
                    let total = HEADER_SIZE + h.payload_len as usize;
                    if buf.len() >= total {
                        let payload = buf[HEADER_SIZE..total].to_vec();
                        let ftype = h.frame_type;
                        buf.drain(..total);
                        return Ok(Some((ftype, payload)));
                    }
                }
                None => {
                    return Err(SocketError::Other(format!(
                        "帧头 magic 不对，流已经错位（缓冲区前 8 字节：{:02X?}）",
                        &buf[..buf.len().min(8)]
                    )));
                }
            }
        }

        // 到点就交回去，让调用方决定
        let now = Instant::now();
        if now >= deadline {
            return Ok(None);
        }

        // 单次只等一个小区间，保证 deadline 反应及时
        let wait = POLL_SLICE.min(deadline - now);
        match sock.recv_some(65536, wait) {
            Ok(chunk) => {
                if chunk.is_empty() {
                    // 这一轮没数据，回到循环顶部检查 deadline
                    continue;
                }
                buf.extend_from_slice(&chunk);
            }
            Err(e) => return Err(e),
        }
    }
}

/// 在 `total` 时长内收帧，把收到的都打印出来。返回是否收到过 HELLO。
fn pump_frames(
    sock: &BtSocket,
    buf: &mut Vec<u8>,
    total: Duration,
    label: &str,
) -> (bool, usize) {
    let deadline = Instant::now() + total;
    let mut got_hello = false;
    let mut count = 0usize;

    loop {
        match read_one_frame_until(sock, buf, deadline) {
            Ok(Some((ftype, payload))) => {
                count += 1;
                println!(
                    "    [{label}] 收到帧 {} (0x{:02X})，payload {} 字节",
                    type_name(ftype),
                    ftype,
                    payload.len()
                );
                let text = String::from_utf8_lossy(&payload);
                if payload.len() <= 300 {
                    println!("    [{label}] 内容：{text}");
                } else {
                    println!("    [{label}] 内容（前 300 字节）：{}", &text[..text.len().min(300)]);
                }
                if ftype == frame_type::HELLO {
                    got_hello = true;
                }
            }
            Ok(None) => {
                println!("    [{label}] {total:?} 内没有更多帧了");
                break;
            }
            Err(SocketError::PeerClosed) => {
                println!("    [{label}] 对端关闭了连接");
                break;
            }
            Err(e) => {
                println!("    [{label}] 读取出错：{e}");
                break;
            }
        }
    }
    (got_hello, count)
}

#[test]
#[ignore = "需要手机配合，手动运行"]
fn diagnose_connect_and_receive_hello() {
    let mac = std::env::var("FERRY_BT_MAC").expect("请先设置已配对测试设备的 FERRY_BT_MAC");

    println!("\n===== Ferry 蓝牙连通性探测 =====");
    println!("目标设备: {mac}\n");

    // ---- 1. 配对设备
    println!("[1] 已配对设备");
    match spp::list_paired_devices() {
        Ok(devices) => {
            if devices.is_empty() {
                println!("    （空）");
            }
            for d in &devices {
                let mark = if d.address.eq_ignore_ascii_case(&mac) {
                    "  <== 目标"
                } else {
                    ""
                };
                println!(
                    "    {}  {:<24} {}{}",
                    d.address,
                    d.name,
                    if d.connected { "已连接" } else { "未连接" },
                    mark
                );
            }
        }
        Err(e) => println!("    枚举失败：{e}"),
    }

    // ---- 2. 本机蓝牙
    println!("\n[2] 本机蓝牙适配器");
    println!("    可用：{}", spp::is_bluetooth_available());

    // ---- 3. 连接
    println!("\n[3] 连接 {mac}");
    let sock = match spp::spp_connect(&mac) {
        Ok(s) => {
            println!("    ✓ 连接成功");
            s
        }
        Err(e) => {
            println!("    ✗ 连接失败：{e}");
            panic!("连接失败，后续步骤无法进行：{e}");
        }
    };

    // ---- 4. 收 HELLO
    println!("\n[4] 等手机发来的帧（最多 8 秒）");
    let mut buf: Vec<u8> = Vec::new();
    let (got_hello, n1) = pump_frames(&sock, &mut buf, Duration::from_secs(8), "收");

    // ---- 5. 主动发 HELLO
    println!("\n[5] 发 HELLO 给手机");
    let hello = encode_frame_text(
        frame_type::HELLO,
        r#"{"alias":"Ferry-Windows","version":1}"#,
    )
    .expect("编码 HELLO 失败");
    match sock.send_all(&hello, Duration::from_secs(10)) {
        Ok(()) => println!("    ✓ 已发送 {} 字节", hello.len()),
        Err(e) => println!("    ✗ 发送失败：{e}"),
    }

    // ---- 6. 再收几秒
    println!("\n[6] 再收 5 秒看回应");
    let (_, n2) = pump_frames(&sock, &mut buf, Duration::from_secs(5), "回");

    sock.close();

    // ---- 结果
    println!("\n===== 结果 =====");
    println!("收到的帧数：{n1}（第 4 步）+ {n2}（第 6 步）");
    if got_hello {
        println!("✓ 完整跑通：能连上手机、能收到手机发的 HELLO");
    } else {
        println!("⚠ 连上了但没收到 HELLO");
        println!("  检查手机上 Ferry 的「蓝牙传输」开关是否真的打开了");
    }
}
