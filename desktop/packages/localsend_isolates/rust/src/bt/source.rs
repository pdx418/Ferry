//! 发送源：既能是磁盘文件，也能是内存里的字节。
//!
//! # 为什么需要这个
//!
//! 「发送」页的四个按钮产出的 `CrossFile` 有两种形态：
//!
//! | 按钮 | CrossFile 里的字段 |
//! |---|---|
//! | 文件 / 文件夹 | `path` 有值，`bytes` 为 null |
//! | 文本 | `path` 为 null，`bytes` 是 UTF-8 内容 |
//! | 剪贴板 | 视情况，可能两者之一 |
//!
//! 蓝牙发送必须两种都能处理，否则「文本」和「剪贴板」发不出去。

use std::path::PathBuf;

/// 一个要发送的东西。
#[derive(Debug, Clone)]
pub enum SendSource {
    /// 磁盘上的文件。
    File(PathBuf),
    /// 本地绝对路径只用于读文件，清单保留用户选中的相对目录。
    NamedFile { path: PathBuf, name: String },
    /// 内存里的字节（文本 / 剪贴板）。
    ///
    /// `name` 是对端看到的文件名，要带扩展名（比如 `xxx.txt`）。
    Bytes { name: String, data: Vec<u8> },
}

impl SendSource {
    /// 优先保留选择文件夹时指定的相对路径，绝对路径只在本机使用。
    pub fn from_selected(path: PathBuf, name: String) -> Self {
        let relative = name.replace('\\', "/");
        if relative.trim().is_empty()
            || relative.starts_with('/')
            || relative.contains(':')
            || relative.split('/').any(|part| part == "..")
        {
            return Self::File(path);
        }
        Self::NamedFile { path, name: relative }
    }

    /// 对端看到的文件名。
    pub fn name(&self) -> String {
        match self {
            SendSource::File(p) => p
                .file_name()
                .map(|n| n.to_string_lossy().to_string())
                .unwrap_or_else(|| "unnamed".into()),
            SendSource::NamedFile { name, .. } | SendSource::Bytes { name, .. } => name.clone(),
        }
    }

    /// 字节数。
    pub fn size(&self) -> u64 {
        match self {
            SendSource::File(p) | SendSource::NamedFile { path: p, .. } => {
                std::fs::metadata(p).map(|m| m.len()).unwrap_or(0)
            }
            SendSource::Bytes { data, .. } => data.len() as u64,
        }
    }

    /// 校验能不能发（文件存在、不是目录）。
    pub fn validate(&self) -> Result<(), String> {
        match self {
            SendSource::File(p) | SendSource::NamedFile { path: p, .. } => {
                let meta = std::fs::metadata(p)
                    .map_err(|e| format!("读不到文件 {}：{e}", p.display()))?;
                if meta.is_dir() {
                    return Err(format!("{} 是目录（要先展开成文件）", p.display()));
                }
                if meta.len() == 0 && !p.exists() {
                    return Err(format!("{} 不存在", p.display()));
                }
                Ok(())
            }
            SendSource::Bytes { name, .. } => {
                if name.trim().is_empty() {
                    return Err("字节内容的文件名不能为空".into());
                }
                Ok(())
            }
        }
    }
}

/// 从路径列表构造（给老接口兼容用）。
pub fn from_paths(paths: Vec<String>) -> Vec<SendSource> {
    paths.into_iter().map(|p| SendSource::File(PathBuf::from(p))).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn file_name_extraction() {
        let s = SendSource::File(PathBuf::from(r"C:\Example\Images\x.jpg"));
        assert_eq!(s.name(), "x.jpg");

        let b = SendSource::Bytes {
            name: "note.txt".into(),
            data: b"hello".to_vec(),
        };
        assert_eq!(b.name(), "note.txt");
        assert_eq!(b.size(), 5);
    }

    #[test]
    fn selected_folder_preserves_subdirectories_and_hides_absolute_paths() {
        let path = PathBuf::from("C:/Documents/photos/春天/a.jpg");
        let file = SendSource::from_selected(path.clone(), r"photos\春天\a.jpg".into());
        assert_eq!(file.name(), "photos/春天/a.jpg");
        let fallback = SendSource::from_selected(path.clone(), path.display().to_string());
        assert_eq!(fallback.name(), "a.jpg");
        let image = SendSource::from_selected(path, "__ferry_clip_img__.jpg".into());
        assert_eq!(image.name(), "__ferry_clip_img__.jpg");
    }

    #[test]
    fn bytes_validates_name() {
        let ok = SendSource::Bytes {
            name: "a.txt".into(),
            data: vec![1],
        };
        assert!(ok.validate().is_ok());

        let bad = SendSource::Bytes {
            name: "  ".into(),
            data: vec![],
        };
        assert!(bad.validate().is_err());
    }

    #[test]
    fn missing_file_fails_validation() {
        let s = SendSource::File(PathBuf::from(r"C:\definitely-not-exist-98765.txt"));
        assert!(s.validate().is_err());
    }

    #[test]
    fn directory_fails_validation() {
        let s = SendSource::File(std::env::temp_dir());
        let err = s.validate().unwrap_err();
        assert!(err.contains("目录"), "实际错误：{err}");
    }

    #[test]
    fn from_paths_preserves_count() {
        let v = from_paths(vec!["a".into(), "b".into()]);
        assert_eq!(v.len(), 2);
    }
}
