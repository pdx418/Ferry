//! Windows may virtualize only newly created AppData entries. In that case the
//! existing engine directory and its new children have different final paths.
use super::Result;
use std::{
    fs,
    io::ErrorKind,
    os::windows::fs::MetadataExt,
    path::{Component, Path, PathBuf},
};

const REDIRECTED: &str = "不能使用重定向的接收目录";
const REPARSE_POINT: u32 = 0x400;

pub(super) fn plain(meta: &fs::Metadata) -> bool {
    meta.file_attributes() & REPARSE_POINT == 0
}

fn directory(path: &Path, create: bool) -> Result<()> {
    if create {
        match fs::create_dir(path) {
            Ok(()) => (),
            Err(e) if e.kind() == ErrorKind::AlreadyExists => (),
            Err(_) => return Err("无法创建接收目录".into()),
        }
    }
    let meta = fs::symlink_metadata(path).map_err(|_| "无法访问接收目录")?;
    if !meta.is_dir() || !plain(&meta) {
        return Err(REDIRECTED.into());
    }
    Ok(())
}

// Never trust a matching suffix alone. Both the current vault's lock and its
// persisted state must resolve into this same package's private LocalCache.
fn matches_vault(
    local: &Path,
    root: &Path,
    expected: &Path,
    actual: &Path,
    anchor: impl Fn(&str) -> Option<PathBuf>,
) -> bool {
    let Ok(relative) = root.strip_prefix(local) else {
        return false;
    };
    let Ok(tail) = expected.strip_prefix(root) else {
        return false;
    };
    let Ok(cache) = actual.strip_prefix(local.join("Packages")) else {
        return false;
    };
    let Some(Component::Normal(family)) = cache.components().next() else {
        return false;
    };
    let physical = local
        .join("Packages")
        .join(family)
        .join(r"LocalCache\Local")
        .join(relative);
    actual == physical.join(tail)
        && ["ferry.lock", "state.v1"]
            .iter()
            .all(|name| anchor(name).is_some_and(|p| p == physical.join(name)))
}

pub(super) fn resolve(root: &Path, expected: &Path, create: bool) -> Result<PathBuf> {
    // Validate the parent before creating a task directory. Never descend into
    // a junction, including when removing partial files after cancellation.
    directory(root, false)?;
    if root.canonicalize().map_err(|_| "无法访问接收目录")? != root {
        return Err(REDIRECTED.into());
    }
    directory(expected.parent().ok_or(REDIRECTED)?, create)?;
    directory(expected, create)?;
    let actual = expected.canonicalize().map_err(|_| "无法访问接收目录")?;
    if actual == expected {
        return Ok(actual);
    }
    let local = std::env::var_os("LOCALAPPDATA")
        .and_then(|p| fs::canonicalize(p).ok())
        .ok_or(REDIRECTED)?;
    let anchor = |name: &str| {
        let path = root.join(name);
        let meta = fs::symlink_metadata(&path).ok()?;
        if !meta.is_file() || !plain(&meta) {
            return None;
        }
        path.canonicalize().ok()
    };
    if !matches_vault(&local, root, expected, &actual, anchor) {
        return Err(REDIRECTED.into());
    }
    Ok(actual)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mixed_appdata_tree_requires_both_anchors_and_the_exact_task() {
        let local = Path::new(r"\\?\C:\Profile\Local");
        let root = local.join(r"App\remote\engine");
        let expected = root.join(r"inbox\fixture");
        let physical = local.join(r"Packages\example\LocalCache\Local\App\remote\engine");
        let actual = physical.join(r"inbox\fixture");
        let anchors = |name: &str| Some(physical.join(name));
        assert!(matches_vault(local, &root, &expected, &actual, anchors));
        for other in [
            physical.join(r"inbox\other"),
            local.join(r"Packages\other\LocalCache\Local\App\remote\engine\inbox\fixture"),
            local.join(r"Packages\example\LocalCache\Local\Other\remote\engine\inbox\fixture"),
            local.join(r"elsewhere\App\remote\engine\inbox\fixture"),
        ] {
            assert!(!matches_vault(local, &root, &expected, &other, anchors));
        }
        for missing in ["ferry.lock", "state.v1"] {
            assert!(!matches_vault(local, &root, &expected, &actual, |name| {
                (name != missing).then(|| physical.join(name))
            }));
            assert!(!matches_vault(local, &root, &expected, &actual, |name| {
                Some(if name == missing {
                    root.join(name)
                } else {
                    physical.join(name)
                })
            }));
        }
    }

    #[test]
    fn cleanup_never_creates_an_inbox_and_non_directories_are_rejected() {
        let root = crate::vault::test::dir().canonicalize().unwrap();
        let id = crate::crypto::id();
        let task = super::super::part_dir(&root, &id);
        super::super::cleanup_parts(&root, &id, 1);
        let inbox = root.join("inbox");
        assert!(!inbox.exists());
        fs::write(&inbox, b"keep").unwrap();
        assert!(resolve(&root, &task, true).is_err());
        assert_eq!(fs::read(&inbox).unwrap(), b"keep");
        fs::remove_file(&inbox).unwrap();
        assert_eq!(resolve(&root, &task, true).unwrap(), task);
        fs::write(task.join("0.part"), b"partial").unwrap();
        super::super::cleanup_parts(&root, &id, 1);
        assert!(!task.exists());
        fs::remove_dir_all(root).unwrap();
    }
}
