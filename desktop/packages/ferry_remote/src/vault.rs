use crate::{
    crypto::{self, Key},
    Result,
};
use serde::{de::DeserializeOwned, Serialize};
use std::{
    fs::{self, File, OpenOptions},
    io::{self, Write},
    path::{Path, PathBuf},
};
use zeroize::Zeroizing;

const HEADER: &[u8] = b"FERRY-REMOTE-1\n";

// Rust 1.97 returns Unsupported from File::try_lock on Android. Bionic provides
// flock, whose exclusive lock lives until the last copy of this file is closed.
#[cfg(target_os = "android")]
fn try_lock_file(file: &File) -> io::Result<()> {
    use nix::fcntl::{flock, FlockArg};
    use std::os::fd::AsRawFd;

    flock(file.as_raw_fd(), FlockArg::LockExclusiveNonblock).map_err(io::Error::from)
}

#[cfg(not(target_os = "android"))]
fn try_lock_file(file: &File) -> io::Result<()> {
    file.try_lock().map_err(io::Error::from)
}

fn lock_error(kind: io::ErrorKind) -> &'static str {
    match kind {
        io::ErrorKind::WouldBlock => "远程数据正在使用，请稍后重试",
        io::ErrorKind::Unsupported => "当前系统不支持远程数据文件锁",
        _ => "无法锁定本机远程数据，请稍后重试",
    }
}

pub struct Vault {
    pub root: PathBuf,
    key: Key,
    _lock: File,
}

impl Vault {
    pub fn new(path: &Path, master: Key) -> Result<Self> {
        if !path.is_absolute() {
            return Err("远程数据目录必须为绝对路径".into());
        }
        fs::create_dir_all(path).map_err(|_| "不能建立远程数据目录")?;
        let root = path.canonicalize().map_err(|_| "远程数据目录不可用")?;
        let lock = OpenOptions::new()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(root.join("ferry.lock"))
            .map_err(|_| "无法打开远程数据目录")?;
        loop {
            match try_lock_file(&lock) {
                Ok(()) => break,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(lock_error(e.kind()).into()),
            }
        }
        Ok(Self {
            root,
            key: master.derive(HEADER, b"ferry.local.v1"),
            _lock: lock,
        })
    }
    pub fn load<T: DeserializeOwned + Default>(&self) -> Result<T> {
        let f = self.root.join("state.v1");
        let raw = match fs::read(f) {
            Ok(bytes) => bytes,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(T::default()),
            Err(_) => return Err("无法读取远程数据".into()),
        };
        let data = raw.strip_prefix(HEADER).ok_or("远程数据格式不受支持")?;
        let plain = Zeroizing::new(
            self.key
                .open(HEADER, data)
                .map_err(|_| "无法解锁本机远程配置，原文件已保留")?,
        );
        serde_json::from_slice(&plain).map_err(|_| "远程数据格式不受支持，原文件已保留".into())
    }
    pub fn save<T: Serialize>(&self, state: &T) -> Result<()> {
        let plain = Zeroizing::new(serde_json::to_vec(state).map_err(|_| "序列化远程状态失败")?);
        let data = self.key.seal(HEADER, &plain)?;
        let tmp = self.root.join(format!("{}.pending", crypto::id()));
        let mut f = OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(&tmp)
            .map_err(|_| "不能创建远程状态文件")?;
        let result = (|| -> std::io::Result<()> {
            f.write_all(HEADER)?;
            f.write_all(&data)?;
            f.sync_all()?;
            drop(f);
            fs::rename(&tmp, self.root.join("state.v1"))?;
            #[cfg(unix)]
            File::open(&self.root)?.sync_all()?;
            Ok(())
        })();
        if result.is_err() {
            let _ = fs::remove_file(tmp);
            return Err("无法保存远程状态，请检查剩余空间和目录权限".into());
        }
        Ok(())
    }
}
#[cfg(test)]
pub mod test {
    use super::*;
    pub fn dir() -> PathBuf {
        let root = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("../../target/ferry-test")
            .join(crypto::id());
        fs::create_dir_all(&root).unwrap();
        root
    }
    #[test]
    fn vault_survives_restart_and_fails_closed() {
        let dir = dir();
        let key = Key::new();
        let token = crypto::id();
        let storage = Vault::new(&dir, key.clone()).unwrap();
        storage.save(&token).unwrap();
        storage.save(&token).unwrap();
        assert!(
            !String::from_utf8_lossy(&fs::read(dir.join("state.v1")).unwrap()).contains(&token)
        );
        assert_eq!(
            Vault::new(&dir, key.clone()).err().as_deref(),
            Some("远程数据正在使用，请稍后重试")
        );
        drop(storage);
        assert_eq!(
            Vault::new(&dir, key).unwrap().load::<String>().unwrap(),
            token
        );
        assert!(Vault::new(&dir, Key::new())
            .unwrap()
            .load::<String>()
            .is_err());
        fs::remove_dir_all(dir).unwrap()
    }

    #[test]
    fn lock_failures_do_not_blame_another_process() {
        assert_eq!(
            lock_error(io::ErrorKind::Unsupported),
            "当前系统不支持远程数据文件锁"
        );
        assert_eq!(
            lock_error(io::ErrorKind::PermissionDenied),
            "无法锁定本机远程数据，请稍后重试"
        );
    }
}
