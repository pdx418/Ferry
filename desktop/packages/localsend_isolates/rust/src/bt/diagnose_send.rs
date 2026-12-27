//! 发送文件实测（手动运行的端到端测试）。
//!
//! 仅在授权的测试设备上运行。在 desktop 目录下使用 PowerShell。
//! ```text
//! $env:FERRY_BT_MAC = Read-Host "输入已配对的测试设备地址"
//! $env:FERRY_BT_SEND_FILE = Read-Host "输入要发给该设备的测试文件路径"
//! cargo test -p rust_lib_localsend_app --lib bt::diagnose_send::diagnose_send_file -- --exact --ignored --nocapture
//! ```
//!
//! 等手机确认 DONE_ACK 后，再将接收文件的 SHA-256 与测试文件比对。

#![cfg(target_os = "windows")]

use std::path::PathBuf;
use std::time::Instant;

use super::model::{Direction, TransferResult};
use super::send::total_bytes_of;
use super::spp;
use super::engine::BtSession;


#[test]
#[ignore = "需要手机配合，手动运行"]
fn diagnose_send_file() {
    let mac = std::env::var("FERRY_BT_MAC").expect("请先设置已配对测试设备的 FERRY_BT_MAC");

    // 要发的文件：环境变量指定，否则自动造一个测试文件
    let file: PathBuf = match std::env::var("FERRY_BT_SEND_FILE") {
        Ok(p) => PathBuf::from(p),
        Err(_) => {
            // 造一个 256 KB 的伪随机文件（够验证传输，又不会太慢）
            let dir = std::env::temp_dir().join("ferry-bt-send-test");
            std::fs::create_dir_all(&dir).expect("建临时目录失败");
            let p = dir.join("ferry-bt-test-256k.bin");
            let data: Vec<u8> = (0..256 * 1024)
                .map(|i| ((i * 31 + 17) % 251) as u8)
                .collect();
            std::fs::write(&p, &data).expect("写测试文件失败");
            println!("（没指定 FERRY_BT_SEND_FILE，自动造了 {}", p.display());
            println!("  大小 {} 字节）", data.len());
            p
        }
    };

    if !file.exists() {
        panic!("文件不存在：{}", file.display());
    }

    let meta = std::fs::metadata(&file).unwrap();
    let expected_size = meta.len();

    println!();
    println!("======================================================");
    println!("  Ferry 蓝牙发送测试");
    println!("======================================================");
    println!("  目标手机: {mac}");
    println!("  要发的文件: {}", file.display());
    println!("  大小: {} 字节", expected_size);
    println!("======================================================");
    println!();

    // ---- 连接
    println!("[1] 连接手机 …");
    let t = Instant::now();
    let sock = match spp::spp_connect(&mac) {
        Ok(s) => {
            println!("    ✓ 连接成功（{:.2}s）", t.elapsed().as_secs_f32());
            s
        }
        Err(e) => {
            println!("    ✗ 失败：{e}");
            panic!("连接失败");
        }
    };

    let mut session = BtSession::new(sock);

    println!("\n[2] 发 HELLO");
    match session.send_hello("Ferry-Windows") {
        Ok(()) => println!("    ✓ 已发送"),
        Err(e) => println!("    ✗ {e}"),
    }

    println!();
    println!("======================================================");
    println!("  现在看手机：应该弹出「电脑想发 N 个文件给你」，点接受");
    println!("======================================================");
    println!();

    // ---- 发文件
    println!("[3] 开始发送（等对方接受最多 120 秒）");
    let t0 = Instant::now();
    let mut last = Instant::now();

    let sources = vec![super::source::SendSource::File(file.clone())];
    let result = session.send_sources(&sources, "Ferry-Windows", |p| {
        if last.elapsed() > std::time::Duration::from_millis(400)
            || p.done_bytes == p.total_bytes
        {
            println!(
                "      [{:.1}s] {} {}/{} {}  {}/{} 字节 ({:.0}%)",
                t0.elapsed().as_secs_f32(),
                p.direction.label(),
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

    let elapsed = t0.elapsed();

    println!("\n[4] 结果");
    session.close();

    match result {
        Ok(TransferResult::Done { files }) => {
            println!("    ✓ 发送完成，用时 {:.2}s", elapsed.as_secs_f32());
            println!("    速度：{:.0} KB/s", expected_size as f64 / 1024.0 / elapsed.as_secs_f64());
            println!("    已发文件：{files:?}");
            println!();
            println!("    电脑端文件的 SHA256 是：");
            match sha256_of(&file) {
                Ok(h) => println!("      {h}"),
                Err(e) => println!("      算失败：{e}"),
            }
            println!();
            println!("    现在去手机上找收到的这个文件，比对 SHA256。");
            println!("    如果一致 → DONE_ACK 逻辑正确，传输无损。");
            println!("    如果手机上文件偏小 → 说明 DONE_ACK 没生效（丢了尾部数据）。");
        }
        Ok(TransferResult::Failed(why)) => {
            println!("    ✗ 发送失败：{why}");
            panic!("发送失败");
        }
        Ok(TransferResult::Cancelled) => println!("    ⚠ 对方取消"),
        Err(e) => {
            println!("    ✗ 出错：{e}");
            panic!("发送出错");
        }
    }
}

/// 算 SHA256 十六进制。用系统自带 PowerShell 更省事，但这里要纯 Rust。
fn sha256_of(p: &PathBuf) -> std::io::Result<String> {
    use std::io::Read;
    let mut f = std::fs::File::open(p)?;
    let mut buf = Vec::new();
    f.read_to_end(&mut buf)?;
    Ok(sha256_hex(&buf))
}

fn sha256_hex(data: &[u8]) -> String {
    const K: [u32; 64] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4,
        0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe,
        0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f,
        0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7,
        0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc,
        0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
        0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116,
        0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7,
        0xc67178f2,
    ];
    let mut h: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab,
        0x5be0cd19,
    ];
    let bit_len = (data.len() as u64).wrapping_mul(8);
    let mut msg = data.to_vec();
    msg.push(0x80);
    while msg.len() % 64 != 56 {
        msg.push(0);
    }
    msg.extend_from_slice(&bit_len.to_be_bytes());

    for chunk in msg.chunks(64) {
        let mut w = [0u32; 64];
        for i in 0..16 {
            w[i] = u32::from_be_bytes([
                chunk[i * 4], chunk[i * 4 + 1], chunk[i * 4 + 2], chunk[i * 4 + 3],
            ]);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16].wrapping_add(s0).wrapping_add(w[i - 7]).wrapping_add(s1);
        }
        let (mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh) =
            (h[0], h[1], h[2], h[3], h[4], h[5], h[6], h[7]);
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let t1 = hh.wrapping_add(s1).wrapping_add(ch).wrapping_add(K[i]).wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let t2 = s0.wrapping_add(maj);
            hh = g; g = f; f = e; e = d.wrapping_add(t1);
            d = c; c = b; b = a; a = t1.wrapping_add(t2);
        }
        h[0] = h[0].wrapping_add(a);
        h[1] = h[1].wrapping_add(b);
        h[2] = h[2].wrapping_add(c);
        h[3] = h[3].wrapping_add(d);
        h[4] = h[4].wrapping_add(e);
        h[5] = h[5].wrapping_add(f);
        h[6] = h[6].wrapping_add(g);
        h[7] = h[7].wrapping_add(hh);
    }
    h.iter().map(|x| format!("{x:08x}")).collect()
}

#[allow(dead_code)]
fn unused_marker() {
    // Unused imports 的占位，避免 warn
    let _ = total_bytes_of(&[]);
    let _ = Direction::Send;
}
