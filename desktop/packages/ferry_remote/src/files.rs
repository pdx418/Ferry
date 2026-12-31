//! Storage paths never come from the other endpoint. The wire carries only display names.
use super::{crypto, model::*, Result};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, HashSet},
    fs::{self, File, OpenOptions},
    io::{Read, Seek, SeekFrom, Write},
    path::{Path, PathBuf},
};
use tokio_util::sync::CancellationToken;

#[cfg(windows)]
mod windows_inbox;

const CHECKPOINT: u64 = 4 * 1024 * 1024;
const READ_BUFFER: usize = 256 * 1024;
fn valid_name(name: &str) -> bool {
    if name.is_empty() || name.len() > 4096 {
        return false;
    }
    name.split('/').all(|c| {
        if c.is_empty()
            || c.len() > 255
            || c.ends_with([' ', '.'])
            || c.contains(['\\', ':', '?', '*', '"', '|', '<', '>'])
            || c.chars().any(|x| {
                x.is_control() || matches!(x,'\u{202a}'..='\u{202e}'|'\u{2066}'..='\u{2069}')
            })
        {
            return false;
        }
        let upper = c
            .split('.')
            .next()
            .unwrap_or("")
            .trim_end()
            .to_ascii_uppercase();
        !matches!(
            upper.as_str(),
            "CON" | "NUL" | "PRN" | "AUX" | "CONIN$" | "CONOUT$"
        ) && !(upper.len() == 4
            && (upper.starts_with("COM") || upper.starts_with("LPT"))
            && upper.as_bytes()[3].is_ascii_digit())
    })
}
fn valid_hash(hash: &str) -> bool {
    hash.len() == 64
        && hash
            .bytes()
            .all(|b| b.is_ascii_digit() || matches!(b, b'a'..=b'f'))
}
pub fn validate(manifest: &Manifest, hashed: bool) -> Result<()> {
    crypto::raw_id(&manifest.id)?;
    if !matches!(
        manifest.kind.as_str(),
        "files"
            | "text"
            | "image"
            | "realtimeText"
            | "realtimeImage"
            | "clipboardText"
            | "clipboardImage"
    ) {
        return Err("不支持这种发送内容".into());
    }
    if manifest.text_size > MAX_TEXT as u64
        || manifest.files.len() > MAX_FILES
        || (manifest.files.is_empty() && manifest.text_size == 0)
        || !valid_hash(&manifest.text_hash)
    {
        return Err("发送内容为空或超过单次上限".into());
    }
    match manifest.kind.as_str() {
        "realtimeImage" | "clipboardImage" | "image" if manifest.files.len() != 1 => {
            return Err("请只选一张图片".into())
        }
        "realtimeText" | "clipboardText" | "text" if !manifest.files.is_empty() => {
            return Err("文字消息不能附带文件".into())
        }
        _ => {}
    }
    let mut names = HashSet::new();
    for f in &manifest.files {
        if !valid_name(&f.name) || f.mime.len() > 255 || f.mime.chars().any(char::is_control) {
            return Err("文件名或文件类型不适合跨设备传输".into());
        }
        if !names.insert(f.name.to_lowercase()) {
            return Err("同一目录存在重名文件，请改名后重试".into());
        }
        if hashed && !valid_hash(&f.sha256) {
            return Err("文件校验值无效".into());
        }
    }
    for name in &names {
        if name
            .match_indices('/')
            .any(|(at, _)| names.contains(&name[..at]))
        {
            return Err("文件和文件夹不能同名".into());
        }
    }
    manifest.total()?;
    if serde_json::to_vec(manifest)
        .map_err(|_| "文件信息不可用")?
        .len()
        > MAX_MANIFEST
    {
        return Err("文件列表过大，请拆分发送".into());
    }
    Ok(())
}
fn mtime(meta: &fs::Metadata) -> Option<u64> {
    meta.modified()
        .ok()?
        .duration_since(std::time::UNIX_EPOCH)
        .ok()?
        .as_nanos()
        .try_into()
        .ok()
}
fn regular(path: &Path) -> Result<fs::Metadata> {
    if !path.is_absolute() {
        return Err("文件路径不可用".into());
    }
    let meta = fs::symlink_metadata(path).map_err(|_| "文件已移动或没有读取权限")?;
    if !meta.is_file() || meta.len() > MAX_SIZE {
        return Err("请选择可读取的普通文件".into());
    }
    Ok(meta)
}
pub fn entry(v: &Value, root: &Path) -> Result<FileEntry> {
    let path = Path::new(field(v, "path"));
    let name = field(v, "name").replace('\\', "/");
    let meta = regular(path)?;
    if !valid_name(&name)
        || path
            .canonicalize()
            .map_err(|_| "请检查文件权限")?
            .starts_with(root)
    {
        return Err("文件名无效或文件属于远程服务的私有数据".into());
    }
    Ok(FileEntry {
        path: field(v, "path").into(),
        name,
        mime: field(v, "mime").to_owned(),
        size: meta.len(),
        modified: mtime(&meta),
        ..Default::default()
    })
}
pub fn send_job(peer: &Peer, request: &Value, root: &Path) -> Result<Job> {
    let text = field(request, "text");
    if text.len() > MAX_TEXT {
        return Err("文字超过 64 KiB，请作为文件发送".into());
    }
    let selected = request["files"]
        .as_array()
        .map(Vec::as_slice)
        .unwrap_or_default();
    if selected.len() > MAX_FILES {
        return Err("文件数量超过单次上限".into());
    }
    let files = selected
        .iter()
        .map(|v| entry(v, root))
        .collect::<Result<Vec<_>>>()?;
    let manifest = Manifest {
        id: crypto::id(),
        kind: field(request, "kind").to_owned(),
        text_size: text.len() as u64,
        text_hash: hex::encode(crypto::sha(text)),
        files: files.iter().map(FileEntry::meta).collect(),
    };
    validate(&manifest, false)?;
    let mut job = Job::new(peer, manifest, true)?;
    job.text = text.into();
    job.client_id = field(request, "clientId").into();
    job.files = files;
    Ok(job)
}
fn hash_reader(file: &mut File, len: u64, cancel: &CancellationToken) -> Result<Sha256> {
    let mut hash = Sha256::new();
    let mut left = len;
    let mut buf = vec![0; READ_BUFFER];
    while left > 0 {
        if cancel.is_cancelled() {
            return Err("已取消".into());
        }
        let n = left.min(buf.len() as u64) as usize;
        file.read_exact(&mut buf[..n])
            .map_err(|_| "文件发生变化或读取失败")?;
        hash.update(&buf[..n]);
        left -= n as u64
    }
    Ok(hash)
}
fn digest(hash: &Sha256) -> String {
    hex::encode(hash.clone().finalize())
}
fn open_source(f: &FileEntry) -> Result<File> {
    let file = File::open(&f.path).map_err(|_| "无法打开源文件")?;
    let meta = file.metadata().map_err(|_| "无法读取源文件信息")?;
    if !meta.is_file()
        || meta.len() != f.size
        || (f.modified.is_some() && mtime(&meta) != f.modified)
    {
        return Err("源文件已变化，请重新选择".into());
    }
    Ok(file)
}
pub fn hash_sources(
    mut files: Vec<FileEntry>,
    cancel: CancellationToken,
) -> Result<Vec<FileEntry>> {
    for f in &mut files {
        if cancel.is_cancelled() {
            return Err("已取消".into());
        }
        let hash = digest(&hash_reader(&mut open_source(f)?, f.size, &cancel)?);
        if !f.sha256.is_empty() && hash != f.sha256 {
            return Err("源文件内容已变化，请重新发送".into());
        }
        f.sha256 = hash;
        open_source(f)?;
    }
    Ok(files)
}

/// For each transfer the sender constructs a contiguous wire stream, omitting verified copies.
/// Text goes last, so it is subject to the same direct/relay and quota gates as file data.
pub struct Source {
    entries: Vec<(u64, FileEntry)>,
    tail: Vec<u8>,
    opened: Option<(usize, File)>,
    pub len: u64,
    pub pos: u64,
}
impl Source {
    pub fn new(
        files: &[FileEntry],
        text: &str,
        skip: &HashSet<usize>,
        offset: u64,
    ) -> Result<Self> {
        if skip.iter().any(|i| *i >= files.len()) {
            return Err("接收端复用信息不完整".into());
        }
        let mut end = 0u64;
        let mut entries = Vec::new();
        for (i, f) in files.iter().enumerate() {
            if skip.contains(&i) || f.size == 0 {
                continue;
            }
            end = end.checked_add(f.size).ok_or("文件长度不合法")?;
            entries.push((end, f.clone()))
        }
        let len = end.checked_add(text.len() as u64).ok_or("文字长度不合法")?;
        if offset > len {
            return Err("续传位置超出文件范围".into());
        }
        Ok(Self {
            entries,
            tail: text.as_bytes().to_vec(),
            opened: None,
            len,
            pos: offset,
        })
    }
    pub fn rewind(&mut self, offset: u64) -> Result<()> {
        if offset > self.len {
            return Err("续传位置不正确".into());
        }
        self.opened = None;
        self.pos = offset;
        Ok(())
    }
    pub fn read(&mut self, max: usize) -> Result<Vec<u8>> {
        let n = (self.len - self.pos).min(max as u64) as usize;
        let mut buf = vec![0; n];
        let mut at = 0;
        while at < n {
            let idx = self.entries.partition_point(|(end, _)| *end <= self.pos);
            if let Some((end, f)) = self.entries.get(idx) {
                if self.opened.as_ref().map(|x| x.0) != Some(idx) {
                    let mut input = open_source(f)?;
                    input
                        .seek(SeekFrom::Start(self.pos - (*end - f.size)))
                        .map_err(|_| "源文件无法续读")?;
                    self.opened = Some((idx, input))
                }
                let count = (*end - self.pos).min((n - at) as u64) as usize;
                self.opened
                    .as_mut()
                    .unwrap()
                    .1
                    .read_exact(&mut buf[at..at + count])
                    .map_err(|_| "源文件读取失败")?;
                at += count;
                self.pos += count as u64;
            } else {
                let start = self.tail.len() - (self.len - self.pos) as usize;
                buf[at..].copy_from_slice(&self.tail[start..start + n - at]);
                self.pos += (n - at) as u64;
                break;
            }
        }
        Ok(buf)
    }
}

pub fn part_dir(root: &Path, id: &str) -> PathBuf {
    root.join("inbox").join(id)
}
fn part_path(dir: &Path, index: usize) -> PathBuf {
    dir.join(format!("{index}.part"))
}
fn open_part(path: &Path) -> Result<File> {
    if let Ok(m) = fs::symlink_metadata(path) {
        #[cfg(windows)]
        if !windows_inbox::plain(&m) {
            return Err("临时文件路径不可用".into());
        }
        if !m.is_file() {
            return Err("临时文件路径不可用".into());
        }
    }
    OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .open(path)
        .map_err(|_| "无法写入接收目录，请检查权限和空间".into())
}
pub fn cleanup_parts(root: &Path, id: &str, count: usize) {
    if crypto::raw_id(id).is_err() {
        return;
    }
    let dir = part_dir(root, id);
    #[cfg(windows)]
    let Ok(dir) = windows_inbox::resolve(root, &dir, false) else {
        return;
    };
    for i in 0..count {
        let _ = fs::remove_file(part_path(&dir, i));
    }
    let _ = fs::remove_dir(dir);
}
fn matches_copy(path: &str, expected: &FileEntry, cancel: &CancellationToken) -> bool {
    let Ok(meta) = regular(Path::new(path)) else {
        return false;
    };
    if meta.len() != expected.size {
        return false;
    }
    let Ok(mut file) = File::open(path) else {
        return false;
    };
    hash_reader(&mut file, expected.size, cancel).is_ok_and(|h| digest(&h) == expected.sha256)
}
pub struct Prepared {
    pub files: Vec<FileEntry>,
    pub skip: Vec<usize>,
    pub sink: Sink,
}
pub struct Sink {
    pub pos: u64,
    pub len: u64,
    next: usize,
    open: Option<File>,
    hash: Sha256,
    text: Vec<u8>,
    file_pos: u64,
}
pub fn prepare(
    root: &Path,
    mut job: Job,
    candidates: BTreeMap<usize, String>,
    index: BTreeMap<String, String>,
    cancel: &CancellationToken,
) -> Result<Prepared> {
    crypto::raw_id(&job.id)?;
    let dir = part_dir(root, &job.id);
    #[cfg(windows)]
    let dir = windows_inbox::resolve(root, &dir, true)?;
    #[cfg(not(windows))]
    {
        fs::create_dir_all(&dir).map_err(|_| "无法创建接收目录")?;
        if dir.canonicalize().map_err(|_| "无法访问接收目录")? != dir {
            return Err("不能使用重定向的接收目录".into());
        }
    }
    let mut skip = Vec::new();
    let mut sink = Sink {
        pos: 0,
        len: job.total,
        next: job.files.len(),
        open: None,
        hash: Sha256::new(),
        text: Vec::new(),
        file_pos: 0,
    };
    let mut incomplete = false;
    for (i, f) in job.files.iter_mut().enumerate() {
        if cancel.is_cancelled() {
            return Err("已取消".into());
        }
        let previous = f.duplicate.then_some(f.path.clone());
        let matched = [candidates.get(&i), index.get(&f.sha256), previous.as_ref()]
            .into_iter()
            .flatten()
            .find(|path| !Path::new(path).starts_with(root) && matches_copy(path, f, cancel))
            .cloned();
        if let Some(path) = matched {
            f.path = path;
            f.duplicate = true;
            f.prefix = 0;
            f.prefix_hash.clear();
            skip.push(i);
            sink.len -= f.size;
            continue;
        }
        f.duplicate = false;
        let path = part_path(&dir, i);
        f.path = path.to_str().ok_or("接收路径无效")?.to_owned();
        let mut part = open_part(&path)?;
        let mut hash = Sha256::new();
        let mut keep = 0;
        if !incomplete
            && f.prefix > 0
            && f.prefix <= f.size
            && part.metadata().is_ok_and(|m| m.len() >= f.prefix)
        {
            hash = hash_reader(&mut part, f.prefix, cancel)?;
            if digest(&hash) == f.prefix_hash && (f.prefix != f.size || f.prefix_hash == f.sha256) {
                keep = f.prefix
            } else {
                hash = Sha256::new()
            }
        }
        if f.size == 0 && f.sha256 != digest(&hash) {
            return Err("空文件校验失败".into());
        }
        part.set_len(keep).map_err(|_| "不能修复未完成的接收文件")?;
        f.prefix = keep;
        f.prefix_hash = digest(&hash);
        sink.pos += keep;
        if !incomplete && keep < f.size {
            incomplete = true;
            sink.next = i;
            sink.hash = hash;
            sink.file_pos = keep;
            part.seek(SeekFrom::Start(keep))
                .map_err(|_| "无法恢复断点")?;
            sink.open = Some(part)
        }
    }
    Ok(Prepared {
        files: job.files,
        skip,
        sink,
    })
}
impl Sink {
    pub fn checkpoint(&mut self, job: &mut Job) -> Result<()> {
        if let Some(file) = &self.open {
            file.sync_data()
                .map_err(|_| "断点写入失败，请检查存储空间")?;
            let f = &mut job.files[self.next];
            f.prefix = self.file_pos;
            f.prefix_hash = digest(&self.hash);
        }
        Ok(())
    }
    pub fn write(&mut self, job: &mut Job, offset: u64, mut bytes: &[u8]) -> Result<()> {
        if offset != self.pos || bytes.len() as u64 > self.len - self.pos {
            return Err("分块顺序错误，等待重新连接".into());
        }
        while !bytes.is_empty() {
            while self.next < job.files.len()
                && (job.files[self.next].duplicate || job.files[self.next].size == 0)
            {
                self.next += 1
            }
            let Some(f) = job.files.get(self.next) else {
                if self.text.len() + bytes.len() > job.text_size as usize {
                    return Err("文字内容长度错误".into());
                }
                self.text.extend_from_slice(bytes);
                self.pos += bytes.len() as u64;
                break;
            };
            if self.open.is_none() {
                self.open = Some(open_part(Path::new(&f.path))?)
            }
            let n = (f.size - self.file_pos).min(bytes.len() as u64) as usize;
            self.open
                .as_mut()
                .unwrap()
                .write_all(&bytes[..n])
                .map_err(|_| "文件写入失败，请检查剩余空间")?;
            self.hash.update(&bytes[..n]);
            bytes = &bytes[n..];
            self.pos += n as u64;
            self.file_pos += n as u64;
            if self.file_pos == f.size {
                if digest(&self.hash) != f.sha256 {
                    job.files[self.next].prefix = 0;
                    self.open = None;
                    return Err("文件内容校验失败，请重新传输".into());
                }
                self.checkpoint(job)?;
                self.open = None;
                self.next += 1;
                self.file_pos = 0;
                self.hash = Sha256::new()
            } else if self.file_pos - f.prefix >= CHECKPOINT {
                self.checkpoint(job)?
            }
        }
        job.done = job.skipped + self.pos;
        Ok(())
    }
    pub fn finish(self, job: &mut Job) -> Result<()> {
        if self.pos != self.len
            || hex::encode(crypto::sha(&self.text)) != job.text_hash
            || job
                .files
                .iter()
                .any(|f| !f.duplicate && (f.prefix != f.size || f.prefix_hash != f.sha256))
        {
            return Err("接收内容不完整，请重试".into());
        }
        job.text = String::from_utf8(self.text).map_err(|_| "文字编码无效")?;
        job.done = job.total;
        job.set(Phase::Received);
        Ok(())
    }
}
