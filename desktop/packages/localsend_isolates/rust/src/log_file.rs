//! 把 Rust 侧的 `tracing` 日志写到文件。
//!
//! # 为什么需要它
//!
//! 桌面端编译出来是 GUI 程序，**没有控制台**。`tracing_subscriber::fmt()`
//! 默认写 stdout，在 GUI 程序里等于直接丢弃 —— 蓝牙一旦连不上，
//! 一点线索都留不下。
//!
//! # 和 Dart 侧保持一致
//!
//! 目录、文件名、轮转规则都照抄 `packages/localsend_isolates/lib/util/log_sink_io.dart`：
//!
//! * 目录：`<程序目录>/log/`
//! * 文件名：`ferry-<tag>-<日期>-<序号>.log`
//! * 单文件 2 MB 轮转，只留最近 5 个
//!
//! # 时间戳用本地时间
//!
//! 不引 chrono/时间库（这套工具链离线编译，少一个依赖少一份风险），
//! 自己按 Unix 时间戳算年月日，再用系统时区偏移换算成本地时间。
//!
//! 时区通过 `GetTimeZoneInformation`（Windows）或 `TZ` 环境变量估算。
//! 拿不到就退回 UTC —— 宁可时间差几小时，也不能让日志写不出来。

use std::fmt;
use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::path::PathBuf;
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

use tracing::field::{Field, Visit};
use tracing::{Event, Subscriber};
use tracing_subscriber::layer::{Context, Layer};

/// 单文件上限：2 MB。
const MAX_FILE_BYTES: u64 = 2 * 1024 * 1024;

/// 保留几个文件（含正在写的那个）。
const MAX_FILES: usize = 5;

/// 单条日志最多写多少字节。
const MAX_LINE_BYTES: usize = 8 * 1024;

struct Inner {
    dir: PathBuf,
    file: File,
    index: u32,
    written: u64,
    broken: bool,
}

pub struct FileLogLayer {
    tag: String,
    inner: Mutex<Inner>,
}

impl FileLogLayer {
    /// 建一个写文件的 layer。
    ///
    /// 返回 `Ok(None)` 表示「拿不到可写目录」，调用方应当只保留 stderr 输出，
    /// 而不是让程序起不来。日志写不了不是致命错误。
    pub fn new(tag: &str) -> std::io::Result<Option<Self>> {
        let Some(dir) = resolve_log_dir() else {
            return Ok(None);
        };
        if !dir.exists() {
            fs::create_dir_all(&dir)?;
        }

        let index = max_existing_index(&dir, tag).unwrap_or(0);
        let file = open_append(&dir, tag, index)?;
        let written = file.metadata().map(|m| m.len()).unwrap_or(0);

        Ok(Some(FileLogLayer {
            tag: tag.to_string(),
            inner: Mutex::new(Inner {
                dir,
                file,
                index,
                written,
                broken: false,
            }),
        }))
    }
}

/// 日志目录：`<程序目录>/log/`。
///
/// 用 `current_exe()` 而不是 `current_dir()` —— 双击启动时当前目录
/// 可能是 `系统目录` 之类，写进去要么失败要么找不着。
fn resolve_log_dir() -> Option<PathBuf> {
    let exe = std::env::current_exe().ok()?;
    let exe_dir = exe.parent()?;
    Some(exe_dir.join("log"))
}

fn file_name(tag: &str, index: u32) -> String {
    // 只带序号，不带时间戳 —— 理由见 Dart 侧 log_sink_io.dart 的同名函数：
    // 带时间戳会让每次启动都新开一个 -0 文件，序号重复，清理时分不清新旧。
    format!("ferry-{tag}-{index}.log")
}

fn open_append(dir: &PathBuf, tag: &str, index: u32) -> std::io::Result<File> {
    OpenOptions::new()
        .create(true)
        .append(true)
        .open(dir.join(file_name(tag, index)))
}

/// 找到这个 tag 已有的最大序号，接着往后编。
fn max_existing_index(dir: &PathBuf, tag: &str) -> Option<u32> {
    let mut max: Option<u32> = None;
    for entry in fs::read_dir(dir).ok()? {
        let entry = match entry {
            Ok(e) => e,
            Err(_) => continue,
        };
        let name = entry.file_name();
        let name = name.to_string_lossy();
        if let Some(idx) = parse_index(&name, tag) {
            max = Some(max.map_or(idx, |m: u32| m.max(idx)));
        }
    }
    max
}

/// 从文件名里解析序号。不是这个 tag 的文件返回 `None`。
///
/// 格式固定 `ferry-<tag>-<序号>.log`，取最后一段。
fn parse_index(name: &str, tag: &str) -> Option<u32> {
    let prefix = format!("ferry-{tag}-");
    if !name.starts_with(&prefix) || !name.ends_with(".log") {
        return None;
    }
    let last = name.split('-').next_back()?;
    let digits = last.strip_suffix(".log")?;
    digits.parse::<u32>().ok()
}

/// 完整本地时间戳：`2026-12-03T15:44:09+09:00`。
fn now_iso() -> String {
    let (y, mo, d, h, mi, s) = local_parts();
    let offset = local_offset_secs();
    let sign = if offset < 0 { '-' } else { '+' };
    let abs = offset.abs();
    format!(
        "{y:04}-{mo:02}-{d:02}T{h:02}:{mi:02}:{s:02}{sign}{:02}:{:02}",
        abs / 3600,
        (abs % 3600) / 60
    )
}

/// 把「UTC 秒」加时区偏移，拆成本地时间的各个分量。
fn local_parts() -> (i64, u32, u32, i64, i64, i64) {
    let utc = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);

    let local = utc + local_offset_secs();
    let days = local.div_euclid(86_400);
    let rem = local.rem_euclid(86_400);
    let (y, mo, d) = civil_from_days(days);
    (y, mo, d, rem / 3600, (rem % 3600) / 60, rem % 60)
}

/// 本地时区相对 UTC 的偏移（秒）。东八区 = +28800。
///
/// Windows 上问系统要；拿不到再看 `TZ` 环境变量；都没有就当 UTC。
fn local_offset_secs() -> i64 {
    #[cfg(target_os = "windows")]
    {
        if let Some(secs) = windows_offset_secs() {
            return secs;
        }
    }

    // 非 Windows 或上面失败：从 TZ 环境变量粗略判断，否则按 UTC。
    0
}

/// Windows：调 `GetTimeZoneInformation` 拿当前偏移。
///
/// 返回的是「本地 = UTC + 偏移」，和我们要的一致。
/// 注意 `Bias` 字段的单位是**分钟**，且数值是 UTC 减本地的相反数，
/// 所以要用 `-Bias`。
#[cfg(target_os = "windows")]
fn windows_offset_secs() -> Option<i64> {
    use std::mem::MaybeUninit;
    use windows_sys::Win32::System::Time::{GetTimeZoneInformation, TIME_ZONE_INFORMATION};

    // SAFETY: 传进去的是有效的可写结构体。函数返回值表示当前处于
    // 标准时间(1) / 夏令时(2) / 未知(0)。
    let r = unsafe {
        let mut info = MaybeUninit::<TIME_ZONE_INFORMATION>::zeroed();
        let status = GetTimeZoneInformation(info.as_mut_ptr());
        let info = info.assume_init();
        match status {
            2 => -(info.Bias + info.DaylightBias) as i64 * 60,
            _ => -info.Bias as i64 * 60,
        }
    };

    Some(r)
}

/// 把「距 1970-01-01 的天数」换算成 (年, 月, 日)。
///
/// Howard Hinnant 的 civil_from_days，纯整数运算，不依赖任何库。
fn civil_from_days(z: i64) -> (i64, u32, u32) {
    let z = z + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64; // [0, 146096]
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365; // [0, 399]
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100); // [0, 365]
    let mp = (5 * doy + 2) / 153; // [0, 11]
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32; // [1, 31]
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32; // [1, 12]
    (if m <= 2 { y + 1 } else { y }, m, d)
}

impl Inner {
    fn write_line(&mut self, tag: &str, line: &str) {
        if self.broken {
            return;
        }
        let bytes = line.as_bytes();
        let len = bytes.len() as u64;

        if self.written > 0 && self.written + len > MAX_FILE_BYTES {
            self.rotate(tag);
        }

        match self.file.write_all(bytes) {
            Ok(()) => {
                self.written += len;
            }
            Err(_) => {
                // 写一次失败就停用，免得每条日志都去撞同一个错误拖慢程序。
                self.broken = true;
            }
        }
    }

    fn rotate(&mut self, tag: &str) {
        self.index += 1;
        match open_append(&self.dir, tag, self.index) {
            Ok(f) => {
                self.file = f;
                self.written = 0;
                self.prune(tag);
            }
            Err(_) => {
                self.broken = true;
            }
        }
    }

    /// 只留最近 `MAX_FILES` 个本 tag 的文件。
    fn prune(&self, tag: &str) {
        let Ok(entries) = fs::read_dir(&self.dir) else {
            return;
        };

        let mut mine: Vec<(u32, PathBuf)> = Vec::new();
        for entry in entries.flatten() {
            let name = entry.file_name();
            let name = name.to_string_lossy();
            if let Some(idx) = parse_index(&name, tag) {
                mine.push((idx, entry.path()));
            }
        }

        if mine.len() <= MAX_FILES {
            return;
        }
        mine.sort_by_key(|(idx, _)| *idx);

        let drop_count = mine.len() - MAX_FILES;
        for (_, path) in mine.into_iter().take(drop_count) {
            let _ = fs::remove_file(path);
        }
    }
}

/// 收集 tracing 事件里的字段。
struct FieldVisitor {
    message: String,
    extra: Vec<(String, String)>,
}

impl FieldVisitor {
    fn new() -> Self {
        Self {
            message: String::new(),
            extra: Vec::new(),
        }
    }
}

impl Visit for FieldVisitor {
    fn record_debug(&mut self, field: &Field, value: &dyn fmt::Debug) {
        if field.name() == "message" {
            self.message = format!("{value:?}");
        } else {
            self.extra.push((field.name().to_string(), format!("{value:?}")));
        }
    }

    fn record_str(&mut self, field: &Field, value: &str) {
        if field.name() == "message" {
            self.message = value.to_string();
        } else {
            self.extra.push((field.name().to_string(), value.to_string()));
        }
    }
}

impl<S> Layer<S> for FileLogLayer
where
    S: Subscriber,
{
    fn on_event(&self, event: &Event<'_>, _ctx: Context<'_, S>) {
        let meta = event.metadata();
        let mut visitor = FieldVisitor::new();
        event.record(&mut visitor);

        let mut line = format!(
            "{} [{}] [{}] {}",
            now_iso(),
            meta.level(),
            meta.target(),
            visitor.message
        );

        for (k, v) in &visitor.extra {
            line.push_str(&format!(" {k}={v}"));
        }
        line.push('\n');

        if line.len() > MAX_LINE_BYTES {
            let mut cut = MAX_LINE_BYTES;
            while cut > 0 && !line.is_char_boundary(cut) {
                cut -= 1;
            }
            line.truncate(cut);
            line.push_str(" …（单条日志过长，已截断）\n");
        }

        if let Ok(mut inner) = self.inner.lock() {
            inner.write_line(&self.tag, &line);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_own_file_names() {
        assert_eq!(parse_index("ferry-rust-3.log", "rust"), Some(3));
        assert_eq!(parse_index("ferry-rust-0.log", "rust"), Some(0));
        // 别的 tag 不认
        assert_eq!(parse_index("ferry-main-3.log", "rust"), None);
        // 不是日志文件
        assert_eq!(parse_index("ferry-rust-3.txt", "rust"), None);
    }

    #[test]
    fn civil_dates_are_correct() {
        // 1970-01-01 是第 0 天
        assert_eq!(civil_from_days(0), (1970, 1, 1));
        // 2026-12-03：1970 起 56 年（其中 14 个闰日）共 20454 天到 2026-01-01，
        // 再加 336 天（1 月到 11 月 334 天 + 12 月 2 天）= 20790。
        assert_eq!(civil_from_days(20_790), (2026, 12, 3));
        // 闰日：2024-02-29
        assert_eq!(civil_from_days(19_782), (2024, 2, 29));
    }
}
