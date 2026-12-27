//! 接收文件实测（手动运行的端到端测试）。
//!
//! 仅在授权的测试设备上运行。在 desktop 目录下使用 PowerShell。
//! ```text
//! $env:FERRY_BT_MAC = Read-Host "输入已配对的测试设备地址"
//! $env:FERRY_BT_SAVE_DIR = Read-Host "输入本次测试的接收目录"
//! cargo test -p rust_lib_localsend_app --lib bt::diagnose_recv::diagnose_receive_file -- --exact --ignored --nocapture
//! ```
//!
//! 流程：
//!   1. 连手机
//!   2. 等 OFFER（你在手机上点「发送」选文件）
//!   3. 自动 ACCEPT
//!   4. 收 DATA，落盘
//!   5. 校验 `DONE` 里的字节数
//!   6. 回 DONE_ACK
//!   7. 打印落地路径 + SHA256，方便和手机上的原文件比对
//!
//! 用 FERRY_BT_SAVE_DIR 显式指定测试接收目录。

#![cfg(target_os = "windows")]

use std::path::PathBuf;
use std::time::Duration;

use super::engine::BtSession;
use super::model::{Direction, TransferResult};
use super::spp;


/// 等 OFFER 多久。手机上选文件要点几下，给 120 秒。
const WAIT_OFFER: Duration = Duration::from_secs(120);

#[test]
#[ignore = "需要手机配合，手动运行"]
fn diagnose_receive_file() {
    let mac = std::env::var("FERRY_BT_MAC").expect("请先设置已配对测试设备的 FERRY_BT_MAC");

    let save_dir = PathBuf::from(std::env::var("FERRY_BT_SAVE_DIR").expect("请先指定测试接收目录 FERRY_BT_SAVE_DIR"));
    std::fs::create_dir_all(&save_dir).expect("建保存目录失败");

    println!("\n===== Ferry 蓝牙接收测试 =====");
    println!("目标手机: {mac}");
    println!("保存到:   {}", save_dir.display());
    println!();

    // ---- 1. 连接
    println!("[1] 连接手机 …");
    let t_connect = std::time::Instant::now();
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
            println!("如果报 10049 / 10061，在手机上把「蓝牙传输」关掉再打开一次。");
            panic!("连接失败");
        }
    };

    let mut session = BtSession::new(sock);

    // ---- 2. 打个招呼
    println!("\n[2] 发 HELLO");
    match session.send_hello("Ferry-Windows") {
        Ok(()) => println!("    ✓ 已发送"),
        Err(e) => println!("    ✗ {e}"),
    }

    // ---- 3. 等 OFFER
    println!("\n[3] 等手机发 OFFER（最多 {WAIT_OFFER:?}）");
    println!("    >>> 现在去手机上：Ferry → 发送 → 选文件 → 选这台电脑 <<<");
    println!();

    let offer = match session.wait_offer(WAIT_OFFER) {
        Ok(Some(o)) => {
            println!("    ✓ 收到 OFFER");
            println!("    发送方: {}", o.alias);
            println!("    文件 {} 个，共 {} 字节", o.file_count(), o.total_bytes());
            for f in &o.files {
                println!("      - {} ({} 字节)", f.name, f.size);
            }
            o
        }
        Ok(None) => {
            println!("    ✗ 超时没收到 OFFER");
            println!("    可能原因：手机上没点发送、或者没选这台电脑");
            session.close();
            panic!("没收到 OFFER");
        }
        Err(e) => {
            println!("    ✗ 出错：{e}");
            session.close();
            panic!("等 OFFER 出错");
        }
    };

    // ---- 4. 回 ACCEPT
    println!("\n[4] 回 ACCEPT");
    match session.send_accept(true, "") {
        Ok(()) => println!("    ✓ 已接受"),
        Err(e) => {
            println!("    ✗ {e}");
            session.close();
            panic!("回 ACCEPT 失败");
        }
    }

    // ---- 5. 收文件
    println!("\n[5] 开始接收");
    let t0 = std::time::Instant::now();
    let mut last_print = std::time::Instant::now();

    let result = session.receive_files(&offer, &save_dir, |p| {
        // 每 300ms 打一次进度，不要刷屏
        if last_print.elapsed() > Duration::from_millis(300)
            || p.done_bytes == p.total_bytes
        {
            println!(
                "    [{}] {} {}/{} {}  {}/{} 字节 ({:.1}%)",
                format!("{:.1}s", t0.elapsed().as_secs_f32()),
                p.direction.label(),
                p.current_index,
                p.file_count,
                p.file_name,
                p.done_bytes,
                p.total_bytes,
                p.fraction() * 100.0
            );
            last_print = std::time::Instant::now();
        }
    });

    let elapsed = t0.elapsed();

    // ---- 6. 结果
    println!("\n[6] 结果");
    session.close();

    match result {
        Ok(TransferResult::Done { files }) => {
            println!("    ✓ 接收完成，用时 {:.2}s", elapsed.as_secs_f32());
            println!();
            println!("    落地文件：");
            let mut ok = true;
            for path in &files {
                let p = PathBuf::from(path);
                match std::fs::metadata(&p) {
                    Ok(m) => {
                        let size = m.len();
                        // 和 OFFER 里声明的比
                        let declared = offer
                            .files
                            .iter()
                            .find(|f| p.file_name().map(|n| {
                                let n = n.to_string_lossy();
                                f.name.ends_with(n.as_ref())
                            }).unwrap_or(false))
                            .map(|f| f.size);
                        let size_ok = declared.map(|d| d == size).unwrap_or(false);
                        if !size_ok {
                            ok = false;
                        }
                        println!(
                            "      {}  {} 字节  {}",
                            p.display(),
                            size,
                            if size_ok { "✓ 大小一致" } else {
                                match declared {
                                    Some(d) => "✗ 大小不符（声明 {d}）",
                                    None => "? 找不到对应 OFFER 条目",
                                }
                            }
                        );
                        // 算 SHA256
                        match sha256_file(&p) {
                            Ok(h) => println!("        SHA256: {h}"),
                            Err(e) => println!("        算 SHA256 失败：{e}"),
                        }
                    }
                    Err(e) => {
                        ok = false;
                        println!("      {}  ✗ 读不到：{e}", p.display());
                    }
                }
            }
            println!();
            if ok {
                println!("✓ 全部文件落地且大小一致");
                println!("  现在去手机上长按原文件看它的 SHA256 / 大小，和上面比对");
            } else {
                println!("⚠ 有文件大小不符，需要排查");
            }
        }
        Ok(TransferResult::Failed(why)) => {
            println!("    ✗ 接收失败：{why}");
            panic!("接收失败：{why}");
        }
        Ok(TransferResult::Cancelled) => {
            println!("    ⚠ 对端取消了");
        }
        Err(e) => {
            println!("    ✗ 出错：{e}");
            panic!("接收出错：{e}");
        }
    }
}

/// 算文件 SHA256（十六进制小写）。
fn sha256_file(path: &PathBuf) -> std::io::Result<String> {
    use std::io::Read;
    let mut f = std::fs::File::open(path)?;
    let mut buf = Vec::new();
    f.read_to_end(&mut buf)?;
    Ok(sha256_hex(&buf))
}

/// 纯 Rust 的 SHA256，避免为了测试引入额外依赖。
fn sha256_hex(data: &[u8]) -> String {
    // 标准 SHA-256 实现（FIPS 180-4）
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
                chunk[i * 4],
                chunk[i * 4 + 1],
                chunk[i * 4 + 2],
                chunk[i * 4 + 3],
            ]);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7)
                ^ w[i - 15].rotate_right(18)
                ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17)
                ^ w[i - 2].rotate_right(19)
                ^ (w[i - 2] >> 10);
            w[i] = w[i - 16]
                .wrapping_add(s0)
                .wrapping_add(w[i - 7])
                .wrapping_add(s1);
        }

        let (mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh) =
            (h[0], h[1], h[2], h[3], h[4], h[5], h[6], h[7]);

        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let t1 = hh
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(K[i])
                .wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let t2 = s0.wrapping_add(maj);

            hh = g;
            g = f;
            f = e;
            e = d.wrapping_add(t1);
            d = c;
            c = b;
            b = a;
            a = t1.wrapping_add(t2);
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

#[cfg(test)]
mod tests {
    use super::sha256_hex;

    #[test]
    fn sha256_known_vectors() {
        // 标准测试向量
        assert_eq!(
            sha256_hex(b""),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(
            sha256_hex(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        assert_eq!(
            sha256_hex(b"hello world"),
            "b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9"
        );
    }

    #[test]
    fn sha256_handles_long_input() {
        // 1000 个 'a'，多块边界
        let data = vec![b'a'; 1000];
        let h = sha256_hex(&data);
        assert_eq!(h.len(), 64);
        assert_eq!(
            h,
            "41edece42d63e8d9bf515a9ba6932e1c20cbc9f5a5d134645adb5db1b9737ea3"
        );
    }
}
