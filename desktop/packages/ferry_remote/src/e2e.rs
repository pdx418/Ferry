//! Run explicitly with cargo test -p ferry_remote --lib e2e:: -- --ignored --test-threads=1
//! All network fixtures are local; production builds have no server override.
mod domestic;
use crate::{
    bridge::request,
    crypto::{self, Key},
    engine::{Command, Engine},
    model::{field, Login},
    signal::Endpoint,
    vault::test::dir,
};
use serde_json::{json, Value};
use std::{
    fs,
    path::{Path, PathBuf},
    process::Stdio,
    time::{Duration, Instant},
};
use tokio::{
    io::{AsyncBufReadExt, AsyncWriteExt, BufReader},
    process::{Child, Command as Process},
    sync::mpsc,
    time::{sleep, timeout},
};

fn launch(file: &str) -> Process {
    let mut cmd = Process::new("node");
    cmd.current_dir(env!("CARGO_MANIFEST_DIR"))
        .arg(format!("cloud/tests/{file}.mjs"))
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .kill_on_drop(true);
    #[cfg(windows)]
    cmd.creation_flags(0x08000000);
    cmd
}
struct Fixture {
    root: PathBuf,
    server: Child,
    owner: Login,
    port: u16,
    first: Key,
    second: Key,
}
impl Drop for Fixture {
    fn drop(&mut self) {
        // A failed assertion should only discard this run's randomly named test tree.
        if self.root.exists() {
            let _ = fs::remove_dir_all(&self.root);
        }
    }
}
impl Fixture {
    async fn new() -> Self {
        let login = Login {
            personal: false,
            id: crypto::id(),
            domain: "ferry.example.org".into(),
            auth: Key::new(),
            owner: true,
        };
        Self::start(dir().canonicalize().unwrap(), Key::new(), login).await
    }
    async fn start(root: PathBuf, first: Key, login: Login) -> Self {
        let mut server = launch("server")
            .arg(&login.id)
            .arg(login.auth.hash())
            .spawn()
            .unwrap();
        let mut stdout = BufReader::new(server.stdout.take().unwrap());
        let mut line = String::new();
        timeout(Duration::from_secs(10), stdout.read_line(&mut line))
            .await
            .unwrap()
            .unwrap();
        Self {
            root,
            server,
            port: line.trim().parse().unwrap(),
            owner: login,
            first,
            second: Key::new(),
        }
    }
    async fn open(&self, first: bool, seed: bool) -> Client {
        let name = if first { "Windows" } else { "Android" };
        let mut engine = Engine::new(
            &self.root.join(name),
            if first {
                self.first.clone()
            } else {
                self.second.clone()
            },
            name.into(),
            format!("fp-{name}"),
            Endpoint {
                local: Some(format!("ws://127.0.0.1:{}/v1/ws", self.port)),
            },
        )
        .unwrap();
        if seed {
            engine.seed(self.owner.clone())
        }
        let c = Client(engine.spawn());
        c.net(true, false).await;
        if first || c.state().await["deployed"] == true {
            c.wait("login", |s| s["connected"] == true).await;
        }
        c
    }
    async fn pair(&self) -> (Client, Client, String, String) {
        let host = self.open(true, true).await;
        self.bind(host).await
    }
    async fn bind(&self, host: Client) -> (Client, Client, String, String) {
        let join = self.open(false, false).await;
        let invite = host.call(json!({"op":"invite"})).await;
        join.call(json!({"op":"join","code":invite["code"]})).await;
        let host_view = host
            .wait("host confirm", |s| s["pair"]["phase"] == "confirm")
            .await;
        let join_view = join
            .wait("guest confirm", |s| s["pair"]["phase"] == "confirm")
            .await;
        assert_eq!(host_view["pair"]["digits"], join_view["pair"]["digits"]);
        host.call(json!({"op":"confirm"})).await;
        let s = host
            .wait("owner pairing", |s| s["peers"][0]["online"] == true)
            .await;
        let j = join
            .wait("device pairing", |s| s["peers"][0]["online"] == true)
            .await;
        assert_eq!(s["peers"][0]["binding"], j["peers"][0]["binding"]);
        assert_eq!(j["peers"][0]["fingerprint"], "fp-Windows");
        assert_eq!(s["peers"][0]["fingerprint"], "fp-Android");
        let guest = field(&s["peers"][0], "id").to_string();
        assert_eq!(j["id"], guest);
        (host, join, self.owner.id.clone(), guest)
    }
    async fn close(mut self) {
        let _ = self.server.stdin.take().unwrap().write_all(b"stop\n").await;
        let _ = timeout(Duration::from_secs(4), self.server.wait()).await;
        fs::remove_dir_all(&self.root).unwrap();
    }
}
struct Client(mpsc::Sender<Command>);
impl Client {
    async fn call(&self, v: Value) -> Value {
        request(&self.0, v).await.unwrap()
    }
    async fn state(&self) -> Value {
        self.call(json!({"op":"state"})).await
    }
    async fn net(&self, online: bool, mobile: bool) {
        self.call(json!({"op":"network","online":online,"mobile":mobile,"changed":true}))
            .await;
    }
    async fn shutdown(self) {
        self.call(json!({"op":"shutdown"})).await;
    }
    async fn wait(&self, desc: &str, condition: impl Fn(&Value) -> bool) -> Value {
        let begin = Instant::now();
        loop {
            let s = self.state().await;
            if condition(&s) {
                return s;
            }
            if begin.elapsed() > Duration::from_secs(20) {
                panic!("timeout during {desc}, connected={} error={} pair={}/{} peers={} tasks={} links={}",
    s["connected"],s["error"],s["pair"]["phase"],s["pair"]["error"],s["peers"].as_array().unwrap().len(),
    Value::Array(s["tasks"].as_array().unwrap().iter().map(|j|json!([j["phase"],j["route"],j["reason"],j["error"],j["done"]])).collect()),
    Value::Array(s["links"].as_array().unwrap().iter().map(|l|json!([l["state"],l["route"],l["reason"],l["error"],l["done"]])).collect()))
            }
            sleep(Duration::from_millis(25)).await
        }
    }
    async fn task(&self, id: &Value, phase: &str) -> Value {
        let result = self
            .wait(phase, |s| {
                s["tasks"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .any(|t| t["id"] == *id && t["phase"] == phase)
            })
            .await;
        result["tasks"]
            .as_array()
            .unwrap()
            .iter()
            .find(|t| t["id"] == *id)
            .unwrap()
            .clone()
    }
    async fn accept(&self, id: &Value) {
        self.task(id, "incoming").await;
        self.call(json!({"op":"accept","id":id})).await;
    }
}
fn disk(root: &Path, len: usize) -> PathBuf {
    let path = root.join("data.txt");
    let bytes = (0..len).map(|i| b'A' + (i % 26) as u8).collect::<Vec<_>>();
    fs::write(&path, bytes).unwrap();
    path
}
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "local compatible service and two clients"]
async fn private_endpoint_is_matched_before_pairing_and_survives_restart() {
    let env = Fixture::new().await;
    let a = env.open(true, true).await;
    let b = env.open(false, false).await;
    let invite = a.call(json!({"op":"invite"})).await;
    for wrong in [
        "",
        "other.example.org",
        "http://ferry.example.org",
        "ferry.example.org/query",
        "name@ferry.example.org",
    ] {
        assert!(request(
            &b.0,
            json!({"op":"join","code":invite["code"],"privateHost":wrong})
        )
        .await
        .is_err());
        assert!(b.state().await["pair"].is_null());
    }
    b.call(json!({"op":"join","code":invite["code"],"privateHost":"https://FERRY.example.org/"}))
        .await;
    let av = a
        .wait("personal confirm", |s| s["pair"]["phase"] == "confirm")
        .await;
    let bv = b
        .wait("guest confirm", |s| s["pair"]["phase"] == "confirm")
        .await;
    assert_eq!(av["pair"]["digits"], bv["pair"]["digits"]);
    a.call(json!({"op":"confirm"})).await;
    let bv = b
        .wait("bound", |s| s["peers"][0]["cloudOnline"] == true)
        .await;
    assert_eq!(bv["personal"], true);
    b.shutdown().await;
    let b = env.open(false, false).await;
    let bv = b
        .wait("verified self-hosted peer", |s| {
            s["peers"][0]["cloudOnline"] == true
        })
        .await;
    assert_eq!(bv["personal"], true);
    let id=b.call(json!({"op":"send","line":"cloud","peer":bv["peers"][0]["id"],"kind":"text","text":"fixture private","files":[]})).await;
    a.accept(&id).await;
    assert_eq!(a.task(&id, "received").await["text"], "fixture private");
    b.shutdown().await;
    a.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "real local SQLite Durable Object and two WebRTC devices"]
async fn native_pair_transfer_repeat_and_revoke() {
    let env = Fixture::new().await;
    let (a, b, host, guest) = env.pair().await;
    let src = disk(&env.root, 1_237_581);
    let req = json!({"op":"send","peer":guest,"clientId":"attempt-1","kind":"files","text":"周六出发","files":[{"name":"海岸/视频.txt","path":src}]});
    let id = a.call(req.clone()).await;
    assert_eq!(a.call(req.clone()).await, id);
    let pending = b.task(&id, "incoming").await;
    assert_eq!(pending["text"], "");
    b.call(json!({"op":"accept","id":id})).await;
    let received = b.task(&id, "received").await;
    assert_eq!(received["text"], "周六出发");
    assert_eq!(received["route"], "direct");
    let saved = env.root.join("received.txt");
    fs::copy(field(&received["files"][0], "path"), &saved).unwrap();
    assert_eq!(fs::read(&saved).unwrap(), fs::read(&src).unwrap());
    b.call(json!({"op":"saved","id":id,"paths":[saved]})).await;
    let first = a.task(&id, "done").await;
    assert_eq!(first["skipped"], 0);
    let mut again = req.clone();
    again["clientId"] = json!("attempt-2");
    again["text"] = json!("");
    let duplicate = a.call(again).await;
    b.accept(&duplicate).await;
    let received = b.task(&duplicate, "received").await;
    assert_eq!(received["files"][0]["duplicate"], true);
    assert_eq!(received["files"][0]["path"], json!(saved));
    assert_eq!(a.task(&duplicate, "done").await["skipped"], 1_237_581);
    b.call(json!({"op":"saved","id":duplicate,"paths":[saved]}))
        .await;
    let message = b
        .call(
            json!({"op":"send","kind":"realtimeText","peer":host,"text":"回程消息 🧳","files":[]}),
        )
        .await;
    a.accept(&message).await;
    assert_eq!(a.task(&message, "received").await["text"], "回程消息 🧳");
    a.call(json!({"op":"saved","id":message,"paths":[]})).await;
    b.task(&message, "done").await;
    a.call(json!({"op":"remove","peer":guest})).await;
    b.wait("removed", |s| s["deployed"] == false).await;
    assert!(request(&a.0, req).await.is_err());
    a.shutdown().await;
    b.shutdown().await;
    env.close().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "UTC quota reset with two connected native clients and a real local room"]
async fn exhausted_relay_resumes_on_service_month_change() {
    let mut env = Fixture::new().await;
    let (a, b, _, guest) = env.pair().await;
    for client in [&a, &b] {
        client
            .call(json!({"op":"settings","allowRelay":true}))
            .await;
    }
    a.call(json!({"op":"testRelay","value":true})).await;
    env.server
        .stdin
        .as_mut()
        .unwrap()
        .write_all(b"exhaust\n")
        .await
        .unwrap();
    for client in [&a, &b] {
        client
            .wait("no quota", |s| {
                s["usage"] == s["limit"] && s["connected"] == true
            })
            .await;
    }
    let src = disk(&env.root, 477_391);
    let id = a.call(json!({"op":"send","kind":"files","peer":guest,"files":[{"name":"quota.txt","path":src}]})).await;
    b.accept(&id).await;
    let stalled = a.task(&id, "blocked").await;
    assert_eq!(stalled["reason"], "limit");
    assert_eq!(stalled["done"], 0);
    env.server
        .stdin
        .as_mut()
        .unwrap()
        .write_all(b"rollover\n")
        .await
        .unwrap();
    let saved = b.task(&id, "received").await;
    assert_eq!(saved["route"], "relay");
    assert_eq!(
        fs::read(field(&saved["files"][0], "path")).unwrap(),
        fs::read(&src).unwrap()
    );
    assert_eq!(a.task(&id, "done").await["done"], 477_391);
    for client in [&a, &b] {
        client
            .wait("new month", |s| {
                s["usage"]
                    .as_u64()
                    .is_some_and(|n| (477_391..500_000).contains(&n))
                    && s["connected"] == true
            })
            .await;
    }
    b.shutdown().await;
    a.shutdown().await;
    env.close().await
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "real local encrypted relay, network switch, restart and consent"]
async fn relay_restart_and_meter() {
    let env = Fixture::new().await;
    let (a, b, _, guest) = env.pair().await;
    a.call(json!({"op":"testRelay","value":true})).await;
    let src = disk(&env.root, 12_345_678);
    let id=a.call(json!({"op":"send","kind":"files","peer":guest,"files":[{"name":"ocean.txt","path":src}]})).await;
    b.accept(&id).await;
    assert_eq!(a.task(&id, "blocked").await["reason"], "relay");
    assert_eq!(b.task(&id, "blocked").await["reason"], "peerRelay");
    b.call(json!({"op":"settings","allowMobile":true})).await;
    assert_eq!(b.task(&id, "blocked").await["reason"], "peerRelay");
    b.call(json!({"op":"settings","allowMobile":false})).await;
    a.call(json!({"op":"permit","id":id,"relay":true})).await;
    b.wait("relay confirmation", |s| s["tasks"][0]["reason"] == "relay")
        .await;
    a.wait("peer relay confirmation", |s| {
        s["tasks"][0]["reason"] == "peerRelay"
    })
    .await;
    b.call(json!({"op":"settings","allowRelay":true})).await;
    b.wait("partial transfer", |s| {
        s["tasks"][0]["done"].as_u64().unwrap_or(0) > 0
    })
    .await;
    b.net(false, false).await;
    let offset = b.task(&id, "blocked").await["done"].as_u64().unwrap();
    assert!(offset > 0 && offset < 12_345_678);
    b.shutdown().await;
    let b = env.open(false, false).await;
    b.net(true, true).await;
    b.wait("mobile permission", |s| s["tasks"][0]["reason"] == "mobile")
        .await;
    a.wait("peer mobile permission", |s| {
        s["tasks"][0]["reason"] == "peerMobile"
    })
    .await;
    assert!(b.state().await["tasks"][0]["done"].as_u64().unwrap() >= offset);
    b.call(json!({"op":"permit","id":id,"mobile":true})).await;
    let saved = b.task(&id, "received").await;
    assert_eq!(
        fs::read(field(&saved["files"][0], "path")).unwrap(),
        fs::read(&src).unwrap()
    );
    assert_eq!(saved["route"], "relay");
    assert_eq!(a.task(&id, "done").await["done"], 12_345_678);
    let s = b
        .wait("relay meter", |s| {
            s["usage"].as_u64().unwrap_or(0) >= 12_345_678
        })
        .await;
    assert!(s["mobileBytes"].as_u64().unwrap() > 0);
    b.shutdown().await;
    a.shutdown().await;
    env.close().await
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "local native sender and isolated headless Chrome receiver"]
async fn web_direct_and_relay() {
    web_transfer(1_198_010, &[(false, false), (true, false), (true, true)]).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "headless Chrome with a real writable file and a transfer above the memory threshold"]
async fn web_large_file_to_disk() {
    web_transfer(64 * 1024 * 1024 + 317, &[(true, false)]).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "real Chrome waits for fresh sender consent on both downloads"]
async fn web_permit_covers_only_one_download() {
    let env = Fixture::new().await;
    let a = env.open(true, true).await;
    a.net(true, true).await;
    a.wait("metered login", |s| s["connected"] == true).await;
    a.call(json!({"op":"testRelay","value":true})).await;
    let src = disk(&env.root, 400_317);
    let hash = hex::encode(crypto::sha(fs::read(&src).unwrap()));
    let id = a
        .call(
            json!({"op":"share","name":"Ferry-test.txt","path":src,"pin":true,"times":3,"ttl":900}),
        )
        .await;
    let s = a
        .wait("published", |s| s["links"][0]["state"] == "ready")
        .await;
    let l = &s["links"][0];
    let input = json!({"url":l["url"],"pin":l["pin"],"sha256":hash,"route":"relay","waitForPermission":true});
    for left in [3, 2] {
        assert!(request(&a.0, json!({"op":"permit","id":id,"relay":true}))
            .await
            .is_err());
        let mut child = launch("browser").arg(env.port.to_string()).spawn().unwrap();
        child
            .stdin
            .take()
            .unwrap()
            .write_all(format!("{}\n", input).as_bytes())
            .await
            .unwrap();
        for reason in ["mobile", "relay"] {
            let s = a.wait(reason, |s| s["links"][0]["reason"] == reason).await;
            assert_eq!(s["links"][0]["left"], left);
            assert_eq!(s["links"][0]["done"], 0);
            a.call(json!({"op":"permit","id":id,(reason):true})).await;
        }
        let out = timeout(Duration::from_secs(75), child.wait_with_output())
            .await
            .unwrap()
            .unwrap();
        let answer = String::from_utf8_lossy(&out.stdout);
        assert!(out.status.success(), "download: {answer}");
        let result: Value = serde_json::from_str(&answer).unwrap();
        assert_eq!(result["sha256"], hash);
        assert_eq!(result["size"], 400_317);
        a.wait("permission closed", |s| {
            s["links"][0]["left"] == left - 1 && s["links"][0]["state"] == "ready"
        })
        .await;
    }
    a.call(json!({"op":"revoke","id":id})).await;
    a.shutdown().await;
    env.close().await;
}

async fn web_transfer(size: usize, cases: &[(bool, bool)]) {
    let env = Fixture::new().await;
    let a = env.open(true, true).await;
    let src = disk(&env.root, size);
    let streaming = size > 64 * 1024 * 1024;
    let hash = hex::encode(crypto::sha(fs::read(&src).unwrap()));
    for &(relay, switch) in cases {
        if switch {
            a.call(json!({"op":"testCutLink"})).await;
        }
        a.call(json!({"op":"settings","allowRelay":relay})).await;
        a.call(json!({"op":"testRelay","value":relay})).await;
        let id=a.call(json!({"op":"share","name":"Ferry-test.txt","path":src,"pin":true,"times":1,"ttl":900})).await;
        let s = a
            .wait("link published", |s| {
                s["links"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .any(|l| l["id"] == id && l["state"] == "ready")
            })
            .await;
        let l = s["links"]
            .as_array()
            .unwrap()
            .iter()
            .find(|l| l["id"] == id)
            .unwrap();
        assert_eq!(l["retainSource"], true);
        let mut child = launch("browser").arg(env.port.to_string()).spawn().unwrap();
        let input = json!({"url":l["url"],"pin":l["pin"],"sha256":hash,"streaming":streaming,"route":if relay{"relay"}else{"direct"}});
        child
            .stdin
            .take()
            .unwrap()
            .write_all(format!("{}\n", input).as_bytes())
            .await
            .unwrap();
        if switch {
            let paused = a
                .wait("link suspended at final byte", |s| s["online"] == false)
                .await;
            let pending = paused["links"]
                .as_array()
                .unwrap()
                .iter()
                .find(|item| item["id"] == id)
                .unwrap();
            assert_eq!(pending["left"], 0);
            assert_eq!(pending["retainSource"], true);
            assert_eq!(pending["done"], size - 1);
            a.net(true, false).await;
        }
        let out = timeout(
            Duration::from_secs(if streaming { 150 } else { 75 }),
            child.wait_with_output(),
        )
        .await
        .unwrap()
        .unwrap();
        let answer = String::from_utf8_lossy(&out.stdout);
        assert!(out.status.success(), "download: {answer}");
        let result: Value = serde_json::from_str(&answer).unwrap();
        assert_eq!(result["sha256"], hash);
        assert_eq!(result["size"], size);
        a.wait("download count", |s| {
            s["links"]
                .as_array()
                .unwrap()
                .iter()
                .any(|l| l["id"] == id && l["state"] == "empty" && l["retainSource"] == false)
        })
        .await;
    }
    a.shutdown().await;
    env.close().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "consent and lifecycle with real local Worker"]
async fn consent_pause_reject_offline_cancel_and_revoke() {
    let env = Fixture::new().await;
    let (a, b, host, guest) = env.pair().await;
    let req =
        json!({"op":"send","peer":guest,"kind":"clipboardText","text":"需要本人确认","files":[]});
    let id = a.call(req.clone()).await;
    b.task(&id, "incoming").await;
    a.call(json!({"op":"pause","id":id})).await;
    b.task(&id, "paused").await;
    a.call(json!({"op":"resume","id":id})).await;
    assert_eq!(b.task(&id, "incoming").await["text"], "");
    b.call(json!({"op":"reject","id":id})).await;
    a.task(&id, "rejected").await;
    assert!(request(&a.0, json!({"op":"resume","id":id})).await.is_err());
    let second = a.call(req.clone()).await;
    b.task(&second, "incoming").await;
    b.net(false, false).await;
    a.wait("peer offline", |v| v["peers"][0]["online"] == false)
        .await;
    a.call(json!({"op":"cancel","id":second})).await;
    a.call(json!({"op":"dismiss","id":second})).await;
    b.net(true, false).await;
    b.task(&second, "cancelled").await;
    b.net(false, false).await;
    let queued = a.call(req.clone()).await;
    a.task(&queued, "blocked").await;
    a.call(json!({"op":"remove","peer":guest})).await;
    a.task(&queued, "cancelled").await;
    a.wait("no peers", |v| v["peers"].as_array().unwrap().is_empty())
        .await;
    b.net(true, false).await;
    let after = b.wait("revoked offline", |v| v["deployed"] == false).await;
    assert!(after["peers"].as_array().unwrap().is_empty());
    assert!(request(
        &b.0,
        json!({"op":"send","peer":host,"kind":"text","text":"offline","files":[]})
    )
    .await
    .is_err());
    b.shutdown().await;
    a.shutdown().await;
    env.close().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "offline resume survives a restart, preserves consent and respects a later pause"]
async fn offline_resume_then_new_pause() {
    let env = Fixture::new().await;
    let (a, b, _, guest) = env.pair().await;
    let id = a
        .call(json!({"op":"send","peer":guest,"kind":"text","text":"仅在接收后可见","files":[]}))
        .await;
    b.task(&id, "incoming").await;
    a.call(json!({"op":"pause","id":id})).await;
    b.task(&id, "paused").await;
    a.net(false, false).await;
    a.call(json!({"op":"resume","id":id})).await;
    a.task(&id, "blocked").await;
    a.shutdown().await;
    let a = env.open(true, false).await;
    assert_eq!(b.task(&id, "incoming").await["text"], "");
    a.task(&id, "waiting").await;
    a.call(json!({"op":"pause","id":id})).await;
    b.task(&id, "paused").await;
    b.net(false, false).await;
    a.wait("offline", |s| s["peers"][0]["online"] == false)
        .await;
    b.call(json!({"op":"resume","id":id})).await;
    // An earlier offline intent cannot release a newer hold from the other side.
    a.call(json!({"op":"resume","id":id})).await;
    a.call(json!({"op":"pause","id":id})).await;
    b.net(true, false).await;
    b.task(&id, "paused").await;
    a.task(&id, "paused").await;
    b.net(false, false).await;
    b.call(json!({"op":"resume","id":id})).await;
    b.net(true, false).await;
    a.task(&id, "waiting").await;
    assert_eq!(b.task(&id, "incoming").await["text"], "");
    b.call(json!({"op":"accept","id":id})).await;
    assert_eq!(b.task(&id, "received").await["text"], "仅在接收后可见");
    a.task(&id, "done").await;
    b.shutdown().await;
    a.shutdown().await;
    env.close().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "late removal of the inviting device without affecting service credentials"]
async fn unbind_parent_while_it_is_offline() {
    let env = Fixture::new().await;
    let (a, b, host, guest) = env.pair().await;
    a.net(false, false).await;
    b.wait("parent offline", |s| s["peers"][0]["online"] == false)
        .await;
    b.call(json!({"op":"remove","peer":host})).await;
    assert_eq!(b.state().await["deployed"], true);
    assert!(b.state().await["peers"].as_array().unwrap().is_empty());
    a.net(true, false).await;
    a.wait("parent observes removal", |s| {
        s["connected"] == true && s["peers"].as_array().unwrap().is_empty()
    })
    .await;
    assert!(request(
        &a.0,
        json!({"op":"send","peer":guest,"kind":"text","text":"detached","files":[]})
    )
    .await
    .is_err());
    assert!(b.call(json!({"op":"invite"})).await["code"].is_string());
    b.call(json!({"op":"deny"})).await;
    let owner = a
        .wait("owner manages indirectly connected devices", |s| {
            s["otherMembers"][0]["id"] == guest && s["otherMembers"][0]["online"] == true
        })
        .await;
    assert_eq!(owner["peers"].as_array().unwrap().len(), 0);
    assert_eq!(b.state().await["otherMembers"].as_array().unwrap().len(), 0);
    assert!(
        request(&b.0, json!({"op":"settings","limit":15_000_000_000u64}))
            .await
            .is_err()
    );
    a.call(json!({"op":"settings","limit":12_000_000_000u64}))
        .await;
    b.wait("shared cap", |s| s["limit"] == 12_000_000_000u64)
        .await;
    a.call(json!({"op":"remove","peer":guest})).await;
    b.wait("owner cancels membership", |s| s["deployed"] == false)
        .await;
    a.wait("owner sees revoked membership", |s| {
        s["otherMembers"].as_array().unwrap().is_empty()
    })
    .await;
    b.shutdown().await;
    a.shutdown().await;
    env.close().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "WebRTC pause plus route failure in flight, re-use only matching content"]
async fn partial_direct_pause_then_relay() {
    let env = Fixture::new().await;
    let (a, b, _, guest) = env.pair().await;
    a.call(json!({"op":"settings","allowRelay":true})).await;
    b.call(json!({"op":"settings","allowRelay":true})).await;
    let src = disk(&env.root, 8_555_103);
    let id=a.call(json!({"op":"send","kind":"files","peer":guest,"files":[{"name":"路径/附录.Ferry","path":src}]})).await;
    b.accept(&id).await;
    b.wait("direct prefix", |s| {
        s["tasks"][0]["route"] == "direct" && s["tasks"][0]["done"].as_u64().unwrap_or(0) > 0
    })
    .await;
    b.call(json!({"op":"pause","id":id})).await;
    a.task(&id, "paused").await;
    let offset = b.task(&id, "paused").await["done"].as_u64().unwrap();
    assert!(offset > 0 && offset < 8_555_103);
    b.call(json!({"op":"resume","id":id})).await;
    b.wait("resumed prefix", |s| {
        s["tasks"][0]["route"] == "direct" && s["tasks"][0]["done"].as_u64().unwrap_or(0) > offset
    })
    .await;
    a.call(json!({"op":"testFallback","id":id})).await;
    let done = b.task(&id, "received").await;
    assert_eq!(done["route"], "relay");
    assert_eq!(
        fs::read(field(&done["files"][0], "path")).unwrap(),
        fs::read(src).unwrap()
    );
    a.task(&id, "done").await;
    b.shutdown().await;
    a.shutdown().await;
    env.close().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "lose the final approval on WSS and restart both network paths"]
async fn confirmation_lost_during_switch() {
    let env = Fixture::new().await;
    let a = env.open(true, true).await;
    let b = env.open(false, false).await;
    let invite = a.call(json!({"op":"invite"})).await;
    b.call(json!({"op":"join","code":invite["code"]})).await;
    let confirm = a
        .wait("matching codes", |s| s["pair"]["phase"] == "confirm")
        .await;
    assert_eq!(confirm["pair"]["digits"], b.state().await["pair"]["digits"]);
    a.call(json!({"op":"testCutApproval"})).await;
    a.call(json!({"op":"confirm"})).await;
    let waiting = a.wait("approval dropped", |s| s["online"] == false).await;
    assert_eq!(waiting["pair"]["phase"], "activating");
    assert!(waiting["peers"].as_array().unwrap().is_empty());
    a.shutdown().await;
    b.net(false, false).await;
    b.net(true, false).await;
    b.wait("permanent login retry", |s| {
        s["deployed"] == true && s["connected"] == true
    })
    .await;
    let a = env.open(true, false).await;
    a.wait("approved host restart", |s| {
        s["pair"].is_null() && s["peers"][0]["online"] == true
    })
    .await;
    b.wait("recover signed session", |s| {
        s["peers"][0]["online"] == true
    })
    .await;
    a.shutdown().await;
    b.shutdown().await;
    env.close().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "local API, encrypted owner state, SQLite room and second device"]
async fn workers_dev_deploy_restart_pair_and_transfer_without_token() {
    let root = dir().canonicalize().unwrap();
    let key = Key::new();
    let login = crate::deploy::tests::provision_offline(&root.join("Windows"), &key, true).await;
    let env = Fixture::start(root, key, login).await;
    // Neither client is seeded. The original Token and the mock API are gone.
    let owner = env.open(true, false).await;
    let (a, b, _, guest) = env.bind(owner).await;
    for client in [&a, &b] {
        assert_eq!(client.state().await["domain"], env.owner.domain);
        client
            .call(json!({"op":"settings","allowRelay":true}))
            .await;
    }
    a.call(json!({"op":"testRelay","value":true})).await;
    let src = disk(&env.root, 529_711);
    let id = a
        .call(json!({"op":"send","kind":"files","peer":guest,
        "files":[{"name":"地址验收.txt","path":src}]}))
        .await;
    b.accept(&id).await;
    let saved = b.task(&id, "received").await;
    assert_eq!(saved["route"], "relay");
    assert_eq!(
        fs::read(field(&saved["files"][0], "path")).unwrap(),
        fs::read(src).unwrap()
    );
    assert_eq!(a.task(&id, "done").await["done"], 529_711);
    b.shutdown().await;
    a.shutdown().await;
    env.close().await;
}
