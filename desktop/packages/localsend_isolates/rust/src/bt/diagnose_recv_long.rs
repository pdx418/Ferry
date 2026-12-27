//! 长时间保持连接并接收文件（手动运行的端到端测试）。
//!
//! 和 `diagnose_recv.rs` 的区别：这个**保持很久**（默认 10 分钟），
//! 留足时间让用户在手机上操作。
//!
//! # 为什么要等这么久
//!
//! 蓝牙架构是「手机当服务端、电脑当客户端」：
//!
//! ```text
//! 电脑主动 connect ──▶ 手机 accept
//!        │                  │
//!        │                  └─▶ 手机端 btLink.connected = true
//!        │                      界面才显示「用蓝牙发这批」按钮
//!        └─▶ 发 HELLO
//! ```
//!
//! 也就是说：**必须电脑先连着，手机界面才有发送入口**。
//! 所以这个测试会一直挂着连接，等用户慢慢操作。
//!
//! 仅在授权的测试设备上运行。在 desktop 目录下使用 PowerShell。
//! ```text
//! $env:FERRY_BT_MAC = Read-Host "输入已配对的测试设备地址"
//! $env:FERRY_BT_SAVE_DIR = Read-Host "输入本次测试的接收目录"
//! $env:FERRY_BT_HOLD_SECS = "600"
//! cargo test -p rust_lib_localsend_app --lib bt::diagnose_recv_long::diagnose_recv_long -- --exact --ignored --nocapture
//! ```

#![cfg(target_os = "windows")]

use std::path::PathBuf;
use std::time::{Duration, Instant};

use super::engine::BtSession;
use super::model::TransferResult;
use super::protocol::frame_type;
use super::spp;


#[test]
#[ignore = "需要手机配合，手动运行，会保持连接很久"]
fn diagnose_recv_long() {
    let mac = std::env::var("FERRY_BT_MAC").expect("请先设置已配对测试设备的 FERRY_BT_MAC");
    let hold_secs: u64 = std::env::var("FERRY_BT_HOLD_SECS")
        .ok()
        .and_then(|s| s.parse().ok())
        .unwrap_or(600);

    let save_dir = PathBuf::from(std::env::var("FERRY_BT_SAVE_DIR").expect("请先指定测试接收目录 FERRY_BT_SAVE_DIR"));
    std::fs::create_dir_all(&save_dir).expect("建保存目录失败");

    println!();
    println!("======================================================");
    println!("  Ferry 蓝牙接收（长时间保持）");
    println!("======================================================");
    println!("  目标手机: {mac}");
    println!("  保存到:   {}", save_dir.display());
    println!("  保持时长: {hold_secs} 秒（约 {} 分钟）", hold_secs / 60);
    println!("======================================================");
    println!();

    // ---- 连接
    println!("[1] 连接手机 …");
    let t_connect = Instant::now();
    let sock = match spp::spp_connect(&mac) {
        Ok(s) => {
            println!(
                "    ✓ 连接成功（{:.2}s）",
                t_connect.elapsed().as_secs_f32()
            );
            s
        }
        Err(e) => {
            println!("    ✗ 失败：{e}");
            println!();
            println!("  如果报 10049：");
            println!("    手机端 Ferry 的「蓝牙传输」开关没打开，或者没在监听");
            println!("    在手机上把它关掉再打开一次");
            panic!("连接失败");
        }
    };

    let mut session = BtSession::new(sock);

    // ---- 发 HELLO
    println!("\n[2] 发 HELLO 打招呼");
    match session.send_hello("Ferry-Windows") {
        Ok(()) => println!("    ✓ 已发送"),
        Err(e) => println!("    ✗ {e}"),
    }

    println!();
    println!("======================================================");
    println!("  连接已建立并保持中。现在去手机上：");
    println!();
    println!("  1. 滚到「蓝牙传输」卡片，应该显示「已连接」");
    println!("  2. 在下面的待发队列里选好文件");
    println!("  3. 点「用蓝牙发这批」");
    println!();
    println!("  （程序会一直等，你慢慢来）");
    println!("======================================================");
    println!();

    // ---- 主循环：等 OFFER，收完再等下一个
    let overall_deadline = Instant::now() + Duration::from_secs(hold_secs);
    let mut rounds = 0;
    let mut round = 0;

    while Instant::now() < overall_deadline {
        round += 1;
        println!(
            "\n[3.{round}] 等 OFFER …（剩余 {} 秒）",
            overall_deadline
                .saturating_duration_since(Instant::now())
                .as_secs()
        );

        // 等 OFFER，顺便把 HELLO 之类无关的帧吃掉
        let mut offer_payload = None;
        loop {
            if Instant::now() >= overall_deadline {
                break;
            }
            match session.read_frame_until(overall_deadline) {
                Ok(Some((ft, payload))) => {
                    if ft == frame_type::OFFER {
                        offer_payload = Some(payload);
                        break;
                    }
                    if ft == frame_type::HELLO {
                        println!("    收到 HELLO：{}", String::from_utf8_lossy(&payload));
                    } else if ft == frame_type::CANCEL {
                        println!("    收到 CANCEL");
                    }
                }
                Ok(None) => break,
                Err(e) => {
                    println!("    读取错误：{e}");
                    session.close();
                    return;
                }
            }
        }

        let Some(payload) = offer_payload else {
            println!("    超时没有 OFFER，结束");
            break;
        };

        let offer = match super::model::parse_offer(&payload) {
            Ok(o) => o,
            Err(e) => {
                println!("    ✗ OFFER 解析失败：{e}");
                continue;
            }
        };

        println!(
            "    ✓ 收到 OFFER：{} 个文件，共 {} 字节（来自 {}）",
            offer.file_count(),
            offer.total_bytes(),
            offer.alias
        );
        for f in &offer.files {
            println!("      - {} ({} 字节)", f.name, f.size);
        }

        println!("    → 回 ACCEPT");
        if let Err(e) = session.send_accept(true, "") {
            println!("    ✗ 回 ACCEPT 失败：{e}");
            break;
        }

        println!("    → 开始接收");
        let t0 = Instant::now();
        let mut last = Instant::now();
        let result = session.receive_files(&offer, &save_dir, |p| {
            if last.elapsed() > Duration::from_millis(400) || p.done_bytes == p.total_bytes {
                println!(
                    "      [{:.1}s] {}/{} {}  {}/{} 字节 ({:.0}%)",
                    t0.elapsed().as_secs_f32(),
                    p.current_index,
                    p.file_count,
                    p.file_name,
                    p.done_bytes,
                    p.total_bytes,
                    p.fraction() * 100.0
                );
                last = Instant::now();
            }
        });

        match result {
            Ok(TransferResult::Done { files }) => {
                println!("    ✓ 接收完成，用时 {:.2}s", t0.elapsed().as_secs_f32());
                for f in &files {
                    match std::fs::metadata(f) {
                        Ok(m) => println!("      落地：{}  {} 字节", f, m.len()),
                        Err(e) => println!("      落地：{f}  但读不到：{e}"),
                    }
                }
                rounds += 1;
                println!("    （可以继续发下一批）");
            }
            Ok(TransferResult::Failed(why)) => println!("    ✗ 接收失败：{why}"),
            Ok(TransferResult::Cancelled) => println!("    ⚠ 对端取消"),
            Err(e) => {
                println!("    ✗ 出错：{e}");
                break;
            }
        }
    }

    session.close();
    println!();
    println!("======================================================");
    println!("  结束，共完成 {rounds} 轮接收");
    println!("  文件在：{}", save_dir.display());
    println!("======================================================");
}
