use super::{
    crypto::{id, Key},
    files::*,
    model::*,
    vault::test::dir,
};
use serde_json::json;
use std::{
    collections::{BTreeMap, HashSet},
    fs,
};
use tokio_util::sync::CancellationToken;
fn pair() -> Peer {
    Peer {
        domestic: false,
        id: id(),
        name: "测试".into(),
        fingerprint: "f".into(),
        owner: true,
        key: Key::new(),
        binding: id(),
    }
}
fn cancel() -> CancellationToken {
    CancellationToken::new()
}
#[test]
fn resume_real_folder_text_and_changed_content() {
    let dir = dir().canonicalize().unwrap();
    let root = dir.join("data");
    fs::create_dir(&root).unwrap();
    let bytes = (0..700000usize)
        .map(|v| (v % 251) as u8)
        .collect::<Vec<_>>();
    let src = dir.join("source");
    let alt = dir.join("same-size");
    let empty = dir.join("zero");
    fs::write(&src, &bytes).unwrap();
    fs::write(&alt, vec![8; bytes.len()]).unwrap();
    fs::write(&empty, []).unwrap();
    let req = json!({"kind":"files","text":"附文","files":[{"path":src,"name":"资料/视频"},{"path":empty,"name":"空文件"},{"path":alt,"name":"尾部"}]});
    let mut out = send_job(&pair(), &req, &root).unwrap();
    out.files = hash_sources(out.files, cancel()).unwrap();
    assert!(!serde_json::to_string(&out.manifest())
        .unwrap()
        .contains("source"));
    let mut job = Job::new(&pair(), out.manifest(), false).unwrap();
    let index = BTreeMap::from([(
        out.files[0].sha256.clone(),
        alt.to_str().unwrap().to_owned(),
    )]);
    let mut p = prepare(&root, job.clone(), BTreeMap::new(), index, &cancel()).unwrap();
    assert!(p.skip.is_empty());
    job.files = p.files;
    let mut stream = Source::new(&out.files, &out.text, &HashSet::new(), 0).unwrap();
    let chunk = stream.read(199999).unwrap();
    p.sink.write(&mut job, 0, &chunk).unwrap();
    p.sink.checkpoint(&mut job).unwrap();
    p.sink
        .write(&mut job, 199999, &stream.read(210).unwrap())
        .unwrap();
    drop(p.sink);
    let resume = prepare(
        &root,
        job.clone(),
        BTreeMap::new(),
        BTreeMap::new(),
        &cancel(),
    )
    .unwrap();
    assert_eq!(resume.sink.pos, 199999);
    assert_eq!(fs::metadata(&resume.files[0].path).unwrap().len(), 199999);
    drop(resume);
    // Overwriting a durable checkpoint with equally long but different content must restart it.
    fs::write(&job.files[0].path, vec![5; 199999]).unwrap();
    let mut clean = prepare(
        &root,
        job.clone(),
        BTreeMap::new(),
        BTreeMap::new(),
        &cancel(),
    )
    .unwrap();
    assert_eq!(clean.sink.pos, 0);
    job.files = clean.files;
    stream.rewind(0).unwrap();
    while stream.pos < stream.len {
        let offset = stream.pos;
        let data = stream.read(65536).unwrap();
        clean.sink.write(&mut job, offset, &data).unwrap();
    }
    clean.sink.finish(&mut job).unwrap();
    assert_eq!(job.text, "附文");
    assert_eq!(job.done, out.total);
    assert_eq!(fs::read(&job.files[0].path).unwrap(), bytes);
    assert!(fs::read(&job.files[1].path).unwrap().is_empty());
    assert_eq!(fs::read(&job.files[2].path).unwrap(), vec![8; bytes.len()]);
    drop(stream);
    fs::remove_dir_all(dir).unwrap()
}
#[test]
fn duplicate_is_rechecked_and_not_copied() {
    let dir = dir().canonicalize().unwrap();
    let root = dir.join("data");
    fs::create_dir(&root).unwrap();
    let src = dir.join("source");
    fs::write(&src, b"same contents").unwrap();
    let req = json!({"kind":"files","files":[{"path":src,"name":"renamed.jpg"}]});
    let mut out = send_job(&pair(), &req, &root).unwrap();
    out.files = hash_sources(out.files, cancel()).unwrap();
    let mut job = Job::new(&pair(), out.manifest(), false).unwrap();
    let p = prepare(
        &root,
        job.clone(),
        BTreeMap::from([(0, src.to_str().unwrap().to_owned())]),
        BTreeMap::new(),
        &cancel(),
    )
    .unwrap();
    assert_eq!(&p.skip, &[0]);
    assert_eq!(p.sink.len, 0);
    job.files = p.files;
    p.sink.finish(&mut job).unwrap();
    assert!(job.files[0].duplicate);
    cleanup_parts(&root, &job.id, 1);
    assert!(src.is_file());
    fs::remove_dir_all(dir).unwrap()
}
#[test]
fn large_folder_refresh_uses_only_acknowledged_lists() {
    let hash = hex::encode(super::crypto::sha([]));
    let m = Manifest {
        id: id(),
        kind: "files".into(),
        text_size: 0,
        text_hash: hash.clone(),
        files: (0..MAX_FILES)
            .map(|i| FileInfo {
                name: format!("目录/{i}.bin"),
                size: 0,
                mime: "application/octet-stream".into(),
                sha256: hash.clone(),
            })
            .collect(),
    };
    validate(&m, true).unwrap();
    let job = Job::new(&pair(), m, false).unwrap();
    let known = json!({(job.id.clone()):job.file_set.clone()});
    assert_eq!(
        job.view(&json!(null))["files"].as_array().unwrap().len(),
        MAX_FILES
    );
    let delta = job.view(&known);
    assert!(delta.get("files").is_none());
    assert_eq!(delta["fileSet"], job.file_set);
    assert!(delta.to_string().len() < 1024);
    let reloaded: Job = serde_json::from_slice(&serde_json::to_vec(&job).unwrap()).unwrap();
    assert_ne!(job.file_set, reloaded.file_set);
    assert_eq!(
        reloaded.view(&known)["files"].as_array().unwrap().len(),
        MAX_FILES
    );
}
#[test]
fn unsafe_paths_and_changed_sources_stop() {
    let dir = dir().canonicalize().unwrap();
    let src = dir.join("source");
    fs::write(&src, b"a").unwrap();
    for n in [
        "../a",
        "D:/file",
        "//host",
        "a//b",
        ".",
        "nul.txt",
        "x .",
        "a:b",
        "a/aux",
        "a\u{202e}b",
    ] {
        assert!(
            send_job(
                &pair(),
                &json!({"kind":"files","files":[{"path":src,"name":n}]}),
                &dir.join("data")
            )
            .is_err(),
            "{n}"
        );
    }
    let f = entry(&json!({"path":src,"name":"aa"}), &dir.join("data")).unwrap();
    fs::write(&src, b"new").unwrap();
    assert!(hash_sources(vec![f], cancel()).is_err());
    fs::remove_dir_all(dir).unwrap()
}
