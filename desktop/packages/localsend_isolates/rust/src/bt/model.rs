//! 蓝牙会话的数据模型。
//!
//! 对应 Python 版的几个状态结构，以及安卓端 `BtEngine` 里的 `BtLinkState` /
//! `BtTransfer` / `BtIncoming`。
//!
//! 这里只放纯数据，不放行为 —— 行为在 `engine.rs`。

/// 链路状态。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LinkState {
    /// 没连，也没有在连。
    Offline,
    /// 正在连。
    Connecting,
    /// 已连接，可以收发。
    Connected,
    /// 连接断了，带原因。
    Failed(String),
}

impl LinkState {
    pub fn is_connected(&self) -> bool {
        matches!(self, LinkState::Connected)
    }

    /// 给界面显示的一句话。
    pub fn label(&self) -> String {
        match self {
            LinkState::Offline => "未连接".into(),
            LinkState::Connecting => "正在连接…".into(),
            LinkState::Connected => "已连接".into(),
            LinkState::Failed(why) => format!("连接失败：{why}"),
        }
    }
}

/// 一个文件在 OFFER 里的条目。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OfferedFile {
    /// 发送方生成的 uuid。
    pub id: String,
    /// 相对路径（可能带子目录，用 `/` 分隔）。
    pub name: String,
    /// 字节数。
    pub size: u64,
}

/// 收到的 OFFER（对端想发文件过来）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IncomingOffer {
    /// 对端设备名。
    pub alias: String,
    /// 文件清单。
    pub files: Vec<OfferedFile>,
}

impl IncomingOffer {
    pub fn total_bytes(&self) -> u64 {
        self.files.iter().map(|f| f.size).sum()
    }

    pub fn file_count(&self) -> usize {
        self.files.len()
    }
}

/// 传输进度。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TransferProgress {
    /// `recv` 或 `send`。
    pub direction: Direction,
    /// 当前文件名（显示用）。
    pub file_name: String,
    /// 第几个 / 共几个。
    pub current_index: usize,
    pub file_count: usize,
    /// 已传字节（所有文件累计）。
    pub done_bytes: u64,
    /// 总字节。
    pub total_bytes: u64,
}

impl TransferProgress {
    /// 0.0 - 1.0。总字节为 0 时返回 0。
    pub fn fraction(&self) -> f32 {
        if self.total_bytes == 0 {
            0.0
        } else {
            (self.done_bytes as f64 / self.total_bytes as f64).clamp(0.0, 1.0) as f32
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Direction {
    Recv,
    Saved,
    Send,
}

impl Direction {
    pub fn label(&self) -> &'static str {
        match self {
            Direction::Recv => "接收",
            Direction::Saved => "已保存",
            Direction::Send => "发送",
        }
    }
}

/// 一次传输的最终结果。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TransferResult {
    /// 全部成功。
    Done {
        /// 落盘的文件路径（接收）或发出的文件名（发送）。
        files: Vec<String>,
    },
    /// 失败，或对端取消。
    Failed(String),
    /// 对端主动取消。
    Cancelled,
}

/// 从 OFFER 的 JSON 解析出来。
///
/// 格式（和安卓端 / Python 端一致）：
/// ```json
/// {"alias":"tst","files":[{"id":"uuid","name":"a.txt","size":123}]}
/// ```
pub fn parse_offer(payload: &[u8]) -> Result<IncomingOffer, String> {
    let text = std::str::from_utf8(payload).map_err(|e| format!("OFFER 不是合法 UTF-8：{e}"))?;

    let alias = extract_json_string(text, "alias").unwrap_or_else(|| "对方".to_string());

    // 手工解析 files 数组 —— 不想为了这个把 serde_json 拉进来做完整建模，
    // 而且字段极少、格式由我们自己控制。
    let files = parse_files_array(text)?;

    Ok(IncomingOffer { alias, files })
}

/// 从 `name":"..."` 里抠出一个字符串值。
fn extract_json_string(text: &str, key: &str) -> Option<String> {
    let needle = format!("\"{key}\"");
    let pos = text.find(&needle)?;
    let after = &text[pos + needle.len()..];
    let colon = after.find(':')?;
    let rest = after[colon + 1..].trim_start();
    let rest = rest.strip_prefix('"')?;
    // 找到未被转义的结束引号
    let mut out = String::new();
    let mut chars = rest.chars();
    loop {
        match chars.next()? {
            '\\' => match chars.next()? {
                'n' => out.push('\n'),
                't' => out.push('\t'),
                'r' => out.push('\r'),
                '"' => out.push('"'),
                '\\' => out.push('\\'),
                'u' => {
                    // \uXXXX，只处理 BMP
                    let hex: String = (0..4).filter_map(|_| chars.next()).collect();
                    if let Ok(code) = u32::from_str_radix(&hex, 16) {
                        if let Some(c) = char::from_u32(code) {
                            out.push(c);
                        }
                    }
                }
                other => out.push(other),
            },
            '"' => break,
            c => out.push(c),
        }
    }
    Some(out)
}

/// 解析 `"files":[{...},{...}]`。
///
/// # 为什么要手动跟踪字符串状态
///
/// 文件名完全由对端控制，可能包含 `{` `}` `]` 这些在本格式里有意义的字符。
/// 比如文件名 `报告{2026}.txt` 或 `a]b.txt`。
///
/// 如果不区分「这个括号在字符串里还是结构里」，就会被文件名里的括号带偏：
///
/// ```text
/// {"files":[{"name":"报告{2026}.txt","size":1}]}
///                               ^ 这个 } 在字符串里，不是对象结束
/// ```
///
/// 老实现只数 `{` 和 `}` 的深度，遇到上面这种会在文件名里的 `}` 处
/// 以为对象结束了，解析出的 name 被截断成 `报告{2026`，size 也丢失。
///
/// 所以要跟踪 `in_string`：字符串里的 `{` `}` `]` 一律不计入结构。
fn parse_files_array(text: &str) -> Result<Vec<OfferedFile>, String> {
    let Some(pos) = text.find("\"files\"") else {
        return Err("OFFER 里没有 files 字段".into());
    };
    let after = &text[pos..];
    let Some(start) = after.find('[') else {
        return Err("files 字段不是数组".into());
    };
    let Some(end) = after.rfind(']') else {
        return Err("files 数组没有闭合".into());
    };
    if end <= start {
        return Err("files 数组的 [ ] 顺序不对".into());
    }
    let arr = &after[start + 1..end];

    let mut out = Vec::new();
    let mut depth = 0i32;
    let mut obj_start: Option<usize> = None;

    // 字符串状态机
    let mut in_string = false;
    let mut escaped = false;

    for (i, ch) in arr.char_indices() {
        if in_string {
            if escaped {
                // 上一个字符是反斜杠：当前字符是转义目标，一律跳过
                escaped = false;
            } else if ch == '\\' {
                escaped = true;
            } else if ch == '"' {
                in_string = false;
            }
            // 字符串内部出现的 { } ] 都不能影响结构判断
            continue;
        }

        match ch {
            '"' => in_string = true,
            '{' => {
                if depth == 0 {
                    obj_start = Some(i);
                }
                depth += 1;
            }
            '}' => {
                if depth == 0 {
                    // 多出来的 } ，说明格式不对；跳过，不 panic
                    continue;
                }
                depth -= 1;
                if depth == 0 {
                    if let Some(s) = obj_start {
                        let obj = &arr[s..=i];
                        let id = extract_json_string(obj, "id").unwrap_or_default();
                        let name = extract_json_string(obj, "name")
                            .ok_or_else(|| "file 条目缺 name".to_string())?;
                        let size = extract_json_number(obj, "size").unwrap_or(0);
                        out.push(OfferedFile {
                            id,
                            name,
                            size: size.max(0) as u64,
                        });
                    }
                    obj_start = None;
                }
            }
            _ => {}
        }
    }

    if out.is_empty() {
        return Err("files 数组是空的".into());
    }
    Ok(out)
}

/// 从 `"key":123` 里抠一个整数。
fn extract_json_number(text: &str, key: &str) -> Option<i64> {
    let needle = format!("\"{key}\"");
    let pos = text.find(&needle)?;
    let after = &text[pos + needle.len()..];
    let colon = after.find(':')?;
    let rest = after[colon + 1..].trim_start();
    let num: String = rest
        .chars()
        .take_while(|c| c.is_ascii_digit() || *c == '-')
        .collect();
    num.parse().ok()
}

/// 把字符串转义成合法的 JSON 字符串内容（不含两端引号）。
///
/// # 为什么要手写
///
/// 这个模块承诺不引入 `serde_json`（离线编译，少一个依赖少一份风险），
/// 所以转义得自己做全。
///
/// # 必须转义的字符
///
/// | 字符 | 转义 |
/// |---|---|
/// | `\` | `\\` |
/// | `"` | `\"` |
/// | 换行 `\n` | `\n` |
/// | 回车 `\r` | `\r` |
/// | 制表 `\t` | `\t` |
/// | 退格 `\b` | `\b` |
/// | 换页 `\f` | `\f` |
/// | 其它 `< 0x20` | `\u00XX` |
///
/// 控制字符不转义的话，对端按 JSON 解析会直接报错 —— 而文件名是
/// 对端给的，完全可能带这些字符（比如从某些系统复制来的名字）。
///
/// **注意**：老实现只处理了 `\` 和 `"`，`build_offer_json` 甚至漏了
/// id 字段的 `\\` 转义，文件名里带换行就会让整条 OFFER 解析失败。
fn json_escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 8);
    for c in s.chars() {
        match c {
            '\\' => out.push_str("\\\\"),
            '"' => out.push_str("\\\""),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\u{8}' => out.push_str("\\b"),
            '\u{c}' => out.push_str("\\f"),
            c if (c as u32) < 0x20 => {
                out.push_str(&format!("\\u{:04x}", c as u32));
            }
            c => out.push(c),
        }
    }
    out
}

/// 构造 ACCEPT 的 JSON。
pub fn build_accept_json(accepted: bool, reason: &str) -> String {
    if accepted {
        r#"{"accepted":true,"ids":[]}"#.to_string()
    } else {
        // reason 里可能有引号、换行、控制字符
        format!(
            r#"{{"accepted":false,"ids":[],"reason":"{}"}}"#,
            json_escape(reason)
        )
    }
}

/// 构造 DONE 的 JSON。
pub fn build_done_json(id: &str, bytes: u64) -> String {
    format!(
        r#"{{"id":"{}","bytes":{}}}"#,
        json_escape(id),
        bytes
    )
}

/// 构造 OFFER 的 JSON。
pub fn build_offer_json(alias: &str, files: &[OfferedFile]) -> String {
    let items: Vec<String> = files
        .iter()
        .map(|f| {
            format!(
                r#"{{"id":"{}","name":"{}","size":{}}}"#,
                json_escape(&f.id),
                json_escape(&f.name),
                f.size
            )
        })
        .collect();
    format!(
        r#"{{"alias":"{}","files":[{}]}}"#,
        json_escape(alias),
        items.join(",")
    )
}

/// 构造 HELLO 的 JSON。
pub fn build_hello_json(alias: &str) -> String {
    format!(
        r#"{{"alias":"{}","version":1}}"#,
        json_escape(alias)
    )
}

/// 从 DONE 的 JSON 里读 `bytes`。
pub fn parse_done_bytes(payload: &[u8]) -> Option<u64> {
    let text = std::str::from_utf8(payload).ok()?;
    let n = extract_json_number(text, "bytes")?;
    if n < 0 { None } else { Some(n as u64) }
}

/// 从 ACCEPT 的 JSON 里读 `accepted` 和 `reason`。
pub fn parse_accept(payload: &[u8]) -> (bool, String) {
    let Ok(text) = std::str::from_utf8(payload) else {
        return (false, "ACCEPT 不是合法 UTF-8".into());
    };
    let accepted = text.contains("\"accepted\":true")
        || text.contains("\"accepted\": true");
    let reason = extract_json_string(text, "reason").unwrap_or_default();
    (accepted, reason)
}

/// 从 HELLO 的 JSON 里读设备名。
///
/// HELLO 格式：`{"alias":"tst","version":1}`
pub fn extract_alias_from_hello(text: &str) -> Option<String> {
    extract_json_string(text, "alias")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_python_style_offer() {
        // Python 的 json.dumps(ensure_ascii=False) 产出这种格式（无空格）
        let payload = br#"{"alias":"tst","files":[{"id":"a1","name":"photo.jpg","size":1234}]}"#;
        let offer = parse_offer(payload).unwrap();
        assert_eq!(offer.alias, "tst");
        assert_eq!(offer.files.len(), 1);
        assert_eq!(offer.files[0].id, "a1");
        assert_eq!(offer.files[0].name, "photo.jpg");
        assert_eq!(offer.files[0].size, 1234);
        assert_eq!(offer.total_bytes(), 1234);
    }

    #[test]
    fn parses_multiple_files() {
        let payload = br#"{"alias":"x","files":[{"id":"1","name":"a.txt","size":10},{"id":"2","name":"b/c.txt","size":20}]}"#;
        let offer = parse_offer(payload).unwrap();
        assert_eq!(offer.files.len(), 2);
        assert_eq!(offer.files[1].name, "b/c.txt");
        assert_eq!(offer.total_bytes(), 30);
    }

    #[test]
    fn handles_chinese_names_and_escapes() {
        let payload = r#"{"alias":"手机","files":[{"id":"1","name":"测试 文件.txt","size":5}]}"#;
        let offer = parse_offer(payload.as_bytes()).unwrap();
        assert_eq!(offer.alias, "手机");
        assert_eq!(offer.files[0].name, "测试 文件.txt");
    }

    #[test]
    fn rejects_missing_files() {
        assert!(parse_offer(br#"{"alias":"x"}"#).is_err());
        assert!(parse_offer(br#"{"alias":"x","files":[]}"#).is_err());
        assert!(parse_offer(b"not json").is_err());
    }

    #[test]
    fn accept_json_roundtrip() {
        let yes = build_accept_json(true, "");
        let (ok, _) = parse_accept(yes.as_bytes());
        assert!(ok);

        let no = build_accept_json(false, "已拒绝");
        let (ok2, reason) = parse_accept(no.as_bytes());
        assert!(!ok2);
        assert_eq!(reason, "已拒绝");
    }

    #[test]
    fn accept_reason_quotes_are_escaped() {
        let no = build_accept_json(false, r#"含有"引号"的原因"#);
        let (ok, reason) = parse_accept(no.as_bytes());
        assert!(!ok);
        // 转义后再解析要能还原
        assert!(reason.contains("引号"), "实际：{reason}");
    }

    #[test]
    fn done_json_roundtrip() {
        let j = build_done_json("file-1", 4096);
        assert_eq!(parse_done_bytes(j.as_bytes()), Some(4096));
    }

    #[test]
    fn offer_json_roundtrip() {
        let files = vec![
            OfferedFile { id: "a".into(), name: "x.txt".into(), size: 1 },
            OfferedFile { id: "b".into(), name: "目录/y.txt".into(), size: 2 },
        ];
        let j = build_offer_json("Ferry-Windows", &files);
        let parsed = parse_offer(j.as_bytes()).unwrap();
        assert_eq!(parsed.alias, "Ferry-Windows");
        assert_eq!(parsed.files, files);
    }

    #[test]
    fn progress_fraction() {
        let p = TransferProgress {
            direction: Direction::Recv,
            file_name: "a".into(),
            current_index: 1,
            file_count: 1,
            done_bytes: 50,
            total_bytes: 200,
        };
        assert!((p.fraction() - 0.25).abs() < 1e-6);

        // 总字节为 0 不能除零
        let z = TransferProgress { total_bytes: 0, ..p };
        assert_eq!(z.fraction(), 0.0);
    }

    #[test]
    fn link_state_labels() {
        assert_eq!(LinkState::Offline.label(), "未连接");
        assert_eq!(LinkState::Connecting.label(), "正在连接…");
        assert!(LinkState::Connected.is_connected());
        assert!(!LinkState::Offline.is_connected());
        assert!(LinkState::Failed("超时".into()).label().contains("超时"));
    }

    // ───────────────────────── 文件名里带 JSON 特殊字符 ─────────────────────────

    #[test]
    fn parses_filename_with_braces() {
        // 文件名里有 { } —— 老实现会被这里的 } 骗到，把 name 截断
        let payload = r#"{"alias":"x","files":[{"id":"1","name":"报告{2026}.txt","size":7}]}"#;
        let offer = parse_offer(payload.as_bytes()).unwrap();
        assert_eq!(offer.files.len(), 1);
        assert_eq!(offer.files[0].name, "报告{2026}.txt");
        assert_eq!(offer.files[0].size, 7, "size 不能因为括号错位而丢失");
        assert_eq!(offer.files[0].id, "1");
    }

    #[test]
    fn parses_filename_with_bracket() {
        // 文件名里有 ] —— 老实现用 rfind(']') 会定位错
        let payload = r#"{"alias":"x","files":[{"id":"1","name":"a]b.txt","size":3}]}"#;
        let offer = parse_offer(payload.as_bytes()).unwrap();
        assert_eq!(offer.files[0].name, "a]b.txt");
    }

    #[test]
    fn parses_filename_with_escaped_quote() {
        // 文件名里有转义的双引号
        let payload = r#"{"alias":"x","files":[{"id":"1","name":"say\"hi\".txt","size":4}]}"#;
        let offer = parse_offer(payload.as_bytes()).unwrap();
        assert_eq!(offer.files[0].name, r#"say"hi".txt"#);
    }

    #[test]
    fn parses_filename_with_escaped_backslash() {
        // 文件名里有转义的反斜杠 —— 后面的引号不能被误判成字符串结束
        let payload = r#"{"alias":"x","files":[{"id":"1","name":"a\\b.txt","size":5}]}"#;
        let offer = parse_offer(payload.as_bytes()).unwrap();
        assert_eq!(offer.files[0].name, r"a\b.txt");
    }

    #[test]
    fn parses_multiple_files_with_special_chars() {
        // 多文件 + 特殊字符混在一起，结构判断不能乱
        let files = vec![
            OfferedFile { id: "1".into(), name: "报告{2026}.txt".into(), size: 10 },
            OfferedFile { id: "2".into(), name: r#"带"引号".txt"#.into(), size: 20 },
            OfferedFile { id: "3".into(), name: "方括号].txt".into(), size: 30 },
        ];
        let j = build_offer_json("手机", &files);
        let parsed = parse_offer(j.as_bytes()).unwrap();
        assert_eq!(parsed.files.len(), 3);
        assert_eq!(parsed.files, files);
        assert_eq!(parsed.total_bytes(), 60);
    }

    #[test]
    fn offer_json_escapes_control_chars() {
        // 文件名里带换行 / 制表符 —— 不转义的话对端按 JSON 解析会直接报错
        let files = vec![OfferedFile {
            id: "1".into(),
            name: "a\nb\tc.txt".into(),
            size: 1,
        }];
        let j = build_offer_json("x", &files);

        // 原始 JSON 里不能出现裸的换行（会被当格式错误）
        assert!(!j.contains("a\nb"), "不该有裸换行：{j}");
        assert!(j.contains(r"a\nb\tc.txt"), "应当是转义后的形式：{j}");

        // 解析回来要能还原
        let parsed = parse_offer(j.as_bytes()).unwrap();
        assert_eq!(parsed.files[0].name, "a\nb\tc.txt");
    }

    #[test]
    fn offer_json_escapes_all_control_chars() {
        // 0x01 这类不可见控制字符要变成 \u0001
        let files = vec![OfferedFile {
            id: "1".into(),
            name: "a\u{1}b.txt".into(),
            size: 1,
        }];
        let j = build_offer_json("x", &files);
        assert!(j.contains(r"\u0001"), "应当转成 \\u0001：{j}");
        // 不能有裸的控制字符
        assert!(!j.chars().any(|c| (c as u32) < 0x20), "不该有裸控制字符：{j}");
    }

    #[test]
    fn hello_json_escapes_control_chars() {
        let j = build_hello_json("a\nb");
        assert!(j.contains(r"a\nb"), "实际：{j}");
        assert!(!j.contains('\n'), "不该有裸换行：{j}");
    }

    #[test]
    fn accept_reason_escapes_newline() {
        let j = build_accept_json(false, "第一行\n第二行");
        assert!(!j.contains('\n'), "不该有裸换行：{j}");
        let (ok, reason) = parse_accept(j.as_bytes());
        assert!(!ok);
        assert_eq!(reason, "第一行\n第二行");
    }

    #[test]
    fn json_escape_handles_all_specials() {
        assert_eq!(json_escape(r#"a"b"#), r#"a\"b"#);
        assert_eq!(json_escape(r"a\b"), r"a\\b");
        assert_eq!(json_escape("a\nb"), r"a\nb");
        assert_eq!(json_escape("a\rb"), r"a\rb");
        assert_eq!(json_escape("a\tb"), r"a\tb");
        assert_eq!(json_escape("a\u{8}b"), r"a\bb");
        assert_eq!(json_escape("a\u{c}b"), r"a\fb");
        assert_eq!(json_escape("a\u{1}b"), r"a\u0001b");
        // 普通字符原样保留
        assert_eq!(json_escape("中文-_. []{}"), "中文-_. []{}");
    }

    #[test]
    fn malformed_extra_closing_brace_does_not_panic() {
        // 多出来的 } 不能让解析 panic
        let payload = br#"{"alias":"x","files":[{"id":"1","name":"a.txt","size":1}}]}"#;
        let r = parse_offer(payload);
        // 能解析出来就算过（多一个 } 被忽略），不能 panic
        assert!(r.is_ok() || r.is_err());
    }
}
