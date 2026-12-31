//! A loopback MQTT 3.1.1 broker for the real Engine. No Internet, cloud account,
//! real credentials or production TLS override are needed.
use super::*;
use bytes::BytesMut;
use mqttbytes::{
    v4::{self, Packet},
    QoS,
};
use std::sync::{
    atomic::{AtomicUsize, Ordering},
    Arc,
};
use tokio::{
    io::AsyncReadExt,
    net::{TcpListener, TcpStream},
    sync::broadcast,
    task::JoinHandle,
};

const HOST: &str = "demo.ala.cn-hangzhou.emqxsl.cn";
const USER: &str = "sample-device-user";
const PASS: &str = "loopback-fixture-only";
fn configure() -> Value {
    json!({"op":"configureEmqx","host":HOST,"user":USER,"password":PASS})
}

struct Broker {
    port: u16,
    published: Arc<AtomicUsize>,
    accept: JoinHandle<()>,
    root: PathBuf,
}
impl Drop for Broker {
    fn drop(&mut self) {
        self.accept.abort();
        let _ = fs::remove_dir_all(&self.root);
    }
}
impl Broker {
    async fn start() -> Self {
        let listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let published = Arc::new(AtomicUsize::new(0));
        let total = published.clone();
        let accept = tokio::spawn(async move {
            let (tx, _) = broadcast::channel(128);
            while let Ok((stream, _)) = listener.accept().await {
                tokio::spawn(serve(stream, tx.clone(), total.clone()));
            }
        });
        Self {
            port,
            published,
            accept,
            root: dir().canonicalize().unwrap(),
        }
    }
    async fn client_at(&self, root: &Path, name: &str, key: &Key, cloud: u16) -> Client {
        let mut e = Engine::new(
            &root.join(name),
            key.clone(),
            name.into(),
            format!("fp-{name}"),
            Endpoint {
                local: Some(format!("ws://127.0.0.1:{cloud}/v1/ws")),
            },
        )
        .unwrap();
        e.set_emqx_port(self.port);
        let c = Client(e.spawn());
        c.net(true, false).await;
        c
    }
    async fn client(&self, name: &str, key: &Key) -> Client {
        self.client_at(&self.root, name, key, 0).await
    }
    async fn pair(&self) -> (Client, Client, Key, Key) {
        let a_key = Key::new();
        let b_key = Key::new();
        let a = self.client("Windows", &a_key).await;
        let b = self.client("Android", &b_key).await;
        a.configure().await;
        b.configure().await;
        let code = a.call(json!({"op":"inviteEmqx"})).await;
        assert!(field(&code, "code").starts_with("ferry://join/emqx/"));
        for v in [code.clone(), a.state().await, b.state().await] {
            assert!(!v.to_string().contains(USER) && !v.to_string().contains(PASS))
        }
        assert!(request(&a.0, json!({"op":"confirm"})).await.is_err());
        b.call(json!({"op":"join","code":code["code"]})).await;
        let h = a
            .wait("confirm host", |s| s["pair"]["phase"] == "confirm")
            .await;
        let g = b
            .wait("confirm guest", |s| s["pair"]["phase"] == "confirm")
            .await;
        assert_eq!(field(&h["pair"], "digits").len(), 6);
        assert!(h["pair"]["digits"] == g["pair"]["digits"]);
        assert!(h["peers"].as_array().unwrap().is_empty());
        a.call(json!({"op":"confirm"})).await;
        let h = a.ready_mqtt().await;
        let g = b.ready_mqtt().await;
        assert_eq!(h["peers"][0]["id"], g["id"]);
        assert_eq!(g["peers"][0]["id"], h["id"]);
        assert_eq!(h["peers"][0]["binding"], g["peers"][0]["binding"]);
        assert_eq!(h["peers"][0]["emqxOnly"], true);
        assert_eq!(g["peers"][0]["emqxOnly"], true);
        assert_eq!(g["peers"][0]["fingerprint"], "fp-Windows");
        (a, b, a_key, b_key)
    }
}
async fn serve(
    mut socket: TcpStream,
    tx: broadcast::Sender<v4::Publish>,
    total: Arc<AtomicUsize>,
) -> std::io::Result<()> {
    let mut read = BytesMut::new();
    let mut rx = tx.subscribe();
    let mut filter = String::new();
    let mut user = String::new();
    loop {
        let mut out = BytesMut::new();
        let packet = match v4::read(&mut read, 1024 * 1024) {
            Ok(p) => p,
            Err(mqttbytes::Error::InsufficientBytes(_)) => {
                tokio::select! {
                    n=socket.read_buf(&mut read)=>if n?==0{return Ok(())},
                    msg=rx.recv()=>{
                        let Ok(p)=msg else{return Ok(())};
                        if p.topic==filter && user!="no-echo"{
                            p.write(&mut out).unwrap();
                            socket.write_all(&out).await?;
                        }
                    }
                }
                continue;
            }
            Err(_) => return Ok(()),
        };
        match packet {
            Packet::Connect(c) => {
                assert!(c.clean_session);
                let credentials = c.login.unwrap();
                user = credentials.username;
                let code = if credentials.password == PASS {
                    v4::ConnectReturnCode::Success
                } else {
                    v4::ConnectReturnCode::BadUserNamePassword
                };
                v4::ConnAck::new(code, false).write(&mut out).unwrap();
            }
            Packet::Subscribe(s) => {
                assert_eq!(s.filters.len(), 1);
                filter = s.filters[0].path.clone();
                assert!(filter.starts_with("ferry/v1/") && !filter.contains(['+', '#']));
                let result = if user == "no-sub" {
                    v4::SubscribeReasonCode::Failure
                } else {
                    v4::SubscribeReasonCode::Success(QoS::AtMostOnce)
                };
                v4::SubAck::new(s.pkid, vec![result])
                    .write(&mut out)
                    .unwrap();
            }
            Packet::Publish(p) => {
                assert!(!p.retain && p.qos == QoS::AtMostOnce);
                assert!(!String::from_utf8_lossy(&p.payload).contains("fp-Windows"));
                total.fetch_add(p.payload.len(), Ordering::SeqCst);
                let _ = tx.send(p);
            }
            Packet::PingReq => out.extend_from_slice(b"\xd0\x00"),
            Packet::Disconnect => return Ok(()),
            _ => panic!("unexpected MQTT packet"),
        }
        if !out.is_empty() {
            socket.write_all(&out).await?
        }
    }
}
impl Client {
    async fn configure(&self) {
        self.call(configure()).await;
        self.wait("echo", |s| {
            s["emqxConnected"] == true && s["emqxPort"] == 8883
        })
        .await;
    }
    async fn ready_mqtt(&self) -> Value {
        self.wait("MQTT contact", |s| {
            s["peers"][0]["online"] == true && s["peers"][0]["emqx"] == true && s["pair"].is_null()
        })
        .await
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn mqtt_pair_only_and_transfer_real_file_direct() {
    let broker = Broker::start().await;
    let (a, b, ka, kb) = broker.pair().await;
    let guest = b.state().await["id"].clone();
    assert_eq!(a.state().await["emqxOnly"], true);
    assert_eq!(a.state().await["cloudConnected"], false);
    assert!(request(&a.0, json!({"op":"share"}))
        .await
        .unwrap_err()
        .contains("Cloudflare"));
    let path = disk(&broker.root, 5 * 1024 * 1024 + 153);
    let id=a.call(json!({"op":"send","peer":guest,"kind":"files","text":"校验远程直连","files":[{"path":path,"name":"demo.txt"}]})).await;
    b.accept(&id).await;
    let received = b.task(&id, "received").await;
    assert_eq!(received["route"], "direct");
    assert_eq!(received["text"], "校验远程直连");
    assert!(fs::read(field(&received["files"][0], "path")).unwrap() == fs::read(path).unwrap());
    let saved = broker.root.join("received.txt");
    fs::copy(field(&received["files"][0], "path"), &saved).unwrap();
    b.call(json!({"op":"saved","id":id,"paths":[saved]})).await;
    a.task(&id, "done").await;
    assert_eq!(a.state().await["usage"], 0);
    assert!(broker.published.load(Ordering::SeqCst) < 128 * 1024);
    a.shutdown().await;
    b.shutdown().await;
    for device in ["Windows", "Android"] {
        let raw = fs::read(broker.root.join(device).join("state.v1")).unwrap();
        let data = String::from_utf8_lossy(&raw);
        assert!(!data.contains(PASS) && !data.contains(USER) && !data.contains(HOST));
    }
    let a = broker.client("Windows", &ka).await;
    let b = broker.client("Android", &kb).await;
    a.ready_mqtt().await;
    b.ready_mqtt().await;
    a.call(json!({"op":"remove","peer":guest})).await;
    b.wait("authenticated unbind", |s| {
        s["peers"].as_array().unwrap().is_empty()
    })
    .await;
    assert!(a.state().await["peers"].as_array().unwrap().is_empty());
    a.shutdown().await;
    b.shutdown().await;
}

#[path = "independent.rs"]
mod independent;

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn stale_mappings_recover_inside_forward_budget() {
    let dead = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let broker = Broker::start().await;
    let (pc, phone, _, _) = broker.pair().await;
    for client in [&pc, &phone] {
        client
            .call(json!({"op":"testStalePort","value":dead.local_addr().unwrap().port()}))
            .await;
    }
    let path = disk(&broker.root, 512 * 1024 + 17);
    let id = phone
        .call(
            json!({"op":"send","peer":pc.state().await["id"],"kind":"files",
        "files":[{"path":path,"name":"refresh.bin"}]}),
        )
        .await;
    let start = Instant::now();
    pc.accept(&id).await;
    let mut buf = [0; 2048];
    timeout(Duration::from_secs(3), dead.recv(&mut buf))
        .await
        .unwrap()
        .unwrap();
    let received = pc.task(&id, "received").await;
    eprintln!("fresh sockets delivered after {:?}", start.elapsed());
    assert_eq!(received["route"], "direct");
    assert!(start.elapsed() < Duration::from_secs(10));
    assert!(fs::read(field(&received["files"][0], "path")).unwrap() == fs::read(path).unwrap());
    assert_eq!(phone.task(&id, "done").await["route"], "direct");
    for client in [pc, phone] {
        assert_eq!(client.state().await["usage"], 0);
        client.shutdown().await;
    }
    assert!(broker.published.load(Ordering::SeqCst) < 64 * 1024);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "waits for the original forward deadline and observes both socket generations"]
async fn refresh_failure_still_reverses_at_original_deadline() {
    reverse_after_stale_ports(false).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "checks that a peer without refresh support keeps the original two rounds"]
async fn older_peer_skips_refresh_and_reverses() {
    reverse_after_stale_ports(true).await;
}

async fn reverse_after_stale_ports(old: bool) {
    let dead = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let broker = Broker::start().await;
    let (pc, phone, _, _) = broker.pair().await;
    for client in [&pc, &phone] {
        client
            .call(
                json!({"op":"testStalePort","value":dead.local_addr().unwrap().port(),"all":true,"old":old}),
            )
            .await;
    }
    let id = phone
        .call(
            json!({"op":"send","peer":pc.state().await["id"],"kind":"text",
        "text":"reverse after refresh","files":[]}),
        )
        .await;
    let start = Instant::now();
    pc.accept(&id).await;
    // Observe actual probes before allowing a usable reverse offer.
    let mut ports = std::collections::HashSet::new();
    let _ = timeout(Duration::from_secs(8), async {
        let mut buf = [0; 2048];
        loop {
            let (_, addr) = dead.recv_from(&mut buf).await.unwrap();
            ports.insert(addr.port());
        }
    })
    .await;
    assert_eq!(ports.len(), if old { 2 } else { 4 });
    for client in [&pc, &phone] {
        client
            .call(json!({"op":"testStalePort","value":null}))
            .await;
    }
    let received = pc.task(&id, "received").await;
    assert_eq!(received["route"], "direct");
    assert_eq!(received["text"], "reverse after refresh");
    assert!((10..14).contains(&start.elapsed().as_secs()));
    assert_eq!(phone.task(&id, "done").await["route"], "direct");
    pc.shutdown().await;
    phone.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn lost_first_offer_recovers_by_reverse_dial_without_emqx_file_traffic() {
    let broker = Broker::start().await;
    let (pc, phone, _, _) = broker.pair().await;
    phone
        .call(json!({"op":"testDropIceOffer","value":true}))
        .await;
    let path = disk(&broker.root, 2 * 1024 * 1024 + 11);
    let id = phone
        .call(
            json!({"op":"send","peer":pc.state().await["id"],"kind":"files",
        "files":[{"path":path,"name":"reverse.bin"}]}),
        )
        .await;
    pc.accept(&id).await;
    let received = pc.task(&id, "received").await;
    assert_eq!(received["route"], "direct");
    assert!(fs::read(field(&received["files"][0], "path")).unwrap() == fs::read(path).unwrap());
    assert_eq!(phone.task(&id, "done").await["route"], "direct");
    assert_eq!(phone.state().await["usage"], 0);
    assert_eq!(pc.state().await["usage"], 0);
    assert!(broker.published.load(Ordering::SeqCst) < 64 * 1024);
    pc.shutdown().await;
    phone.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "waits for both real ICE deadlines with a loopback MQTT broker"]
async fn loss_in_both_directions_stops_once_and_never_relays() {
    check_direct_failure(false).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "keeps both directions online but blocks every negotiated UDP path"]
async fn adaptive_failure_retains_local_results_and_manual_retry() {
    check_direct_failure(true).await;
}

async fn check_direct_failure(variable: bool) {
    let dead = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let broker = Broker::start().await;
    let (a, b, _, _) = broker.pair().await;
    for client in [&a, &b] {
        client
            .call(json!({"op":"settings","allowRelay":true}))
            .await;
        if variable {
            client.call(json!({"op":"testDial","variable":true})).await;
            client.call(json!({"op":"testStalePort","all":true,"value":dead.local_addr().unwrap().port()})).await;
        } else {
            client
                .call(json!({"op":"testDropIceOffer","value":true}))
                .await;
        }
    }
    let id = a
        .call(
            json!({"op":"send","peer":b.state().await["id"],"kind":"text",
        "text":"x".repeat(60_000),"files":[]}),
        )
        .await;
    let start = Instant::now();
    b.accept(&id).await;
    a.task(&id, "connecting").await;
    sleep(Duration::from_secs(11)).await;
    for (client, local, offers) in [(&a, "portChanged", 2), (&b, "addressChanged", 1)] {
        let job = client.task(&id, "blocked").await;
        assert_eq!(job["reason"], "directOnly");
        assert_eq!(
            job["mapping"],
            if variable { local } else { "insufficient" }
        );
        if variable {
            assert_eq!(
                client.call(json!({"op":"testDial"})).await["offers"],
                offers
            );
        }
        assert_eq!(job["done"], 0);
        assert_eq!(client.state().await["usage"], 0);
    }
    assert!(broker.published.load(Ordering::SeqCst) < 32 * 1024);
    if variable {
        eprintln!("adaptive blocked both paths after {:?}", start.elapsed());
        assert!((23..26).contains(&start.elapsed().as_secs()));
    }
    for client in [&a, &b] {
        client
            .call(json!({"op":"testStalePort","value":null}))
            .await;
        client.call(json!({"op":"testDial","variable":false})).await;
        client
            .call(json!({"op":"testDropIceOffer","value":false}))
            .await;
    }
    a.call(json!({"op":"resume","id":id})).await;
    let received = b.task(&id, "received").await;
    assert_eq!(received["route"], "direct");
    assert_eq!(received["text"], "x".repeat(60_000));
    assert!(received.get("mapping").is_none());
    let done = a.task(&id, "done").await;
    assert_eq!(done["route"], "direct");
    assert!(done.get("mapping").is_none());
    a.shutdown().await;
    b.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn accepted_direct_only_job_reconnects_without_a_second_send() {
    let broker = Broker::start().await;
    let (pc, phone, _, _) = broker.pair().await;
    phone
        .call(json!({"op":"settings","allowMobile":true}))
        .await;
    phone.net(true, true).await;
    phone.ready_mqtt().await;
    // Force the same direct-only block as an exhausted ICE attempt.
    phone.call(json!({"op":"testRelay","value":true})).await;
    let path = disk(&broker.root, 512 * 1024 + 17);
    let id = phone
        .call(
            json!({"op":"send","peer":pc.state().await["id"],"kind":"files",
        "files":[{"path":path,"name":"reconnect.bin"}]}),
        )
        .await;
    pc.accept(&id).await;
    for client in [&pc, &phone] {
        let blocked = client.task(&id, "blocked").await;
        assert_eq!(blocked["reason"], "directOnly");
        assert_eq!(blocked["done"], 0);
    }
    phone.call(json!({"op":"testRelay","value":false})).await;
    // A change in reachability alone must not spin on the blocked job.
    sleep(Duration::from_millis(750)).await;
    assert_eq!(phone.state().await["tasks"][0]["reason"], "directOnly");
    phone.net(false, false).await;
    phone.net(true, true).await;
    // No send, resume or second accept. Only the original approved job can finish.
    let received = pc.task(&id, "received").await;
    assert_eq!(received["route"], "direct");
    assert_eq!(received["skipped"], 0);
    assert!(fs::read(field(&received["files"][0], "path")).unwrap() == fs::read(path).unwrap());
    assert_eq!(phone.task(&id, "done").await["route"], "direct");
    for client in [pc, phone] {
        let state = client.state().await;
        assert_eq!(state["tasks"].as_array().unwrap().len(), 1);
        assert_eq!(state["usage"], 0);
        client.shutdown().await;
    }
    assert!(broker.published.load(Ordering::SeqCst) < 64 * 1024);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn forced_failure_never_relays_even_with_unlimited_consent() {
    let broker = Broker::start().await;
    let (a, b, _, _) = broker.pair().await;
    for client in [&a, &b] {
        client
            .call(json!({"op":"settings","allowRelay":true}))
            .await;
    }
    a.call(json!({"op":"testRelay","value":true})).await;
    let id=a.call(json!({"op":"send","peer":b.state().await["id"],"kind":"text","text":"X".repeat(60000),"files":[]})).await;
    b.accept(&id).await;
    for client in [&a, &b] {
        let t = client.task(&id, "blocked").await;
        assert_eq!(t["reason"], "directOnly");
        assert_eq!(t["done"], 0);
        assert_eq!(client.state().await["usage"], 0);
        assert!(
            request(&client.0, json!({"op":"permit","id":id,"relay":true}))
                .await
                .is_err()
        );
    }
    assert!(broker.published.load(Ordering::SeqCst) < 32 * 1024);
    a.call(json!({"op":"testRelay","value":false})).await;
    a.call(json!({"op":"resume","id":id})).await;
    let received = b.task(&id, "received").await;
    assert_eq!(received["route"], "direct");
    assert_eq!(field(&received, "text").len(), 60000);
    a.shutdown().await;
    b.shutdown().await;
}

#[tokio::test]
async fn verify_first_and_never_replace_a_working_profile_on_failure() {
    let broker = Broker::start().await;
    let a = broker.client("check", &Key::new()).await;
    let mut wrong = configure();
    wrong["password"] = json!("fixture-invalid");
    let err = request(&a.0, wrong.clone()).await.unwrap_err();
    assert!(err.contains("拒绝登录") && !err.contains("fixture-invalid"));
    assert_eq!(a.state().await["deployed"], false);
    a.configure().await;
    let s = a.state().await;
    wrong["host"] = json!("other.ala.cn-hangzhou.emqxsl.cn");
    assert!(request(&a.0, wrong).await.is_err());
    let mut denied = configure();
    denied["user"] = json!("no-sub");
    assert!(request(&a.0, denied).await.unwrap_err().contains("订阅"));
    let mut wait = configure();
    wait["user"] = json!("no-echo");
    let tx = a.0.clone();
    let future = tokio::spawn(async move { request(&tx, wait).await });
    a.wait("verify pending", |s| s["emqxChecking"] == true)
        .await;
    a.call(json!({"op":"cancelEmqx"})).await;
    assert!(future.await.unwrap().unwrap_err().contains("取消"));
    let after = a.state().await;
    assert_eq!(s["id"], after["id"]);
    assert_eq!(after["emqxHost"], HOST);
    assert_eq!(after["emqxConnected"], true);
    assert_eq!(after["emqxChecking"], false);
    a.shutdown().await;
}

#[tokio::test]
async fn reject_self_expired_and_mismatched_invites_and_cancel_before_consent() {
    let broker = Broker::start().await;
    let a = broker.client("host", &Key::new()).await;
    let b = broker.client("guest", &Key::new()).await;
    a.configure().await;
    let invite = a.call(json!({"op":"inviteEmqx"})).await;
    let code = field(&invite, "code");
    for client in [&a, &b] {
        assert!(request(&client.0, json!({"op":"join","code":code}))
            .await
            .is_err())
    }
    b.configure().await;
    for bad in [
        code.replace(HOST, "other.ala.cn-hangzhou.emqxsl.cn"),
        format!("{}/1", code.rsplit_once('/').unwrap().0),
    ] {
        assert!(request(&b.0, json!({"op":"join","code":bad}))
            .await
            .is_err())
    }
    b.call(json!({"op":"join","code":code})).await;
    a.wait("host consent", |s| s["pair"]["phase"] == "confirm")
        .await;
    a.call(json!({"op":"deny"})).await;
    b.wait("denied", |s| s["pair"]["phase"] == "error").await;
    assert!(request(&a.0, json!({"op":"confirm"})).await.is_err());
    assert!(a.state().await["peers"].as_array().unwrap().is_empty());
    assert!(b.state().await["peers"].as_array().unwrap().is_empty());
    a.shutdown().await;
    b.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "local MQTT, WebRTC and a large file crossing a simulated mobile switch"]
async fn partial_direct_retry_then_switch_to_mobile() {
    let broker = Broker::start().await;
    let (a, b, _, _) = broker.pair().await;
    let guest = b.state().await["id"].clone();
    b.call(json!({"op":"settings","allowMobile":false})).await;
    let path = disk(&broker.root, 26_345_678);
    let id = a
        .call(json!({
            "op":"send","kind":"files","peer":guest,"text":"network changes",
            "files":[{"path":path,"name":"sample/nested.txt"}]
        }))
        .await;
    b.accept(&id).await;
    let progress = |s: &Value| s["tasks"][0]["done"].as_u64().unwrap_or_default();
    b.wait("first direct bytes", |s| {
        s["tasks"][0]["route"] == "direct" && progress(s) > 0
    })
    .await;
    a.call(json!({"op":"testFallback","id":id})).await;
    let blocked = b.task(&id, "blocked").await;
    assert!(blocked.get("mapping").is_none());
    let first = blocked["done"].as_u64().unwrap();
    assert_eq!(blocked["reason"], "directOnly");
    assert_eq!(a.task(&id, "blocked").await["reason"], "directOnly");
    b.call(json!({"op":"resume","id":id})).await;
    b.wait("direct retry", |s| {
        s["tasks"][0]["route"] == "direct" && progress(s) > first
    })
    .await;
    b.net(false, false).await;
    let saved = b.task(&id, "blocked").await["done"].as_u64().unwrap();
    assert!(saved > first);
    b.net(true, true).await;
    b.wait("mobile approval", |s| s["tasks"][0]["reason"] == "mobile")
        .await;
    a.wait("peer approval", |s| s["tasks"][0]["reason"] == "peerMobile")
        .await;
    assert!(progress(&b.state().await) >= saved);
    b.call(json!({"op":"permit","id":id,"mobile":true})).await;

    // Slow debug builds can transfer for more than a normal command timeout.
    // Fail on a stalled transfer even if both endpoints still report online.
    let start = Instant::now();
    let mut changed = start;
    let mut last = saved;
    let received = loop {
        let s = b.state().await;
        let job = &s["tasks"][0];
        assert_eq!(job["id"], id);
        assert_ne!(job["route"], "relay");
        assert_eq!(s["usage"], 0);
        if job["phase"] == "received" {
            break job.clone();
        }
        let done = progress(&s);
        if done > last {
            last = done;
            changed = Instant::now();
        }
        assert!(
            changed.elapsed() < Duration::from_secs(25),
            "stalled at {last}"
        );
        assert!(
            start.elapsed() < Duration::from_secs(100),
            "timed out at {last}"
        );
        sleep(Duration::from_millis(50)).await;
    };
    assert_eq!(received["route"], "direct");
    assert_eq!(received["text"], "network changes");
    let file = field(&received["files"][0], "path");
    assert!(fs::read(file).unwrap() == fs::read(path).unwrap());
    let out = broker.root.join("recovered.txt");
    fs::copy(file, &out).unwrap();
    b.call(json!({"op":"saved","id":id,"paths":[out]})).await;
    assert_eq!(a.task(&id, "done").await["route"], "direct");
    assert_eq!(b.state().await["allowMobile"], false);
    assert_eq!(a.state().await["usage"], 0);
    assert_eq!(b.state().await["usage"], 0);
    assert!(broker.published.load(Ordering::SeqCst) < 192 * 1024);
    a.shutdown().await;
    b.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "local Worker, a silent WebSocket, and two real MQTT clients"]
async fn silent_cloud_socket_does_not_hide_a_reachable_domestic_peer() {
    let cloud = Fixture::new().await;
    let broker = Broker::start().await;
    let (a, b, _, guest) = cloud.pair().await;
    let binding = b.state().await["peers"][0]["binding"].clone();
    a.shutdown().await;
    b.shutdown().await;

    // A cellular handover can leave the previous WebSocket listed as
    // online, although the device can now reach only the domestic service.
    let (tx, mut incoming) = mpsc::channel(16);
    let stale = Endpoint {
        local: Some(format!("ws://127.0.0.1:{}/v1/ws", cloud.port)),
    }
    .connect(cloud.owner.clone(), 1, tx);
    let ready = timeout(Duration::from_secs(5), incoming.recv())
        .await
        .unwrap()
        .unwrap();
    assert!(
        matches!(ready.message, Ok(tokio_tungstenite::tungstenite::Message::Text(ref s)) if s.contains("\"ready\""))
    );
    let b = broker
        .client_at(&cloud.root, "Android", &cloud.second, cloud.port)
        .await;
    b.wait("working cloud", |s| s["cloudConnected"] == true)
        .await;
    b.configure().await;
    let a = broker
        .client_at(&cloud.root, "Windows", &cloud.first, 0)
        .await;
    a.configure().await;
    let online = b.ready_mqtt().await;
    assert_eq!(online["peers"][0]["binding"], binding);
    assert_eq!(online["cloudConnected"], true);
    assert_eq!(a.ready_mqtt().await["cloudConnected"], false);
    let id = a
        .call(json!({"op":"send","peer":guest,"kind":"text","text":"handover","files":[]}))
        .await;
    b.accept(&id).await;
    let delivered = b.task(&id, "received").await;
    assert_eq!(delivered["route"], "direct");
    assert_eq!(delivered["text"], "handover");
    assert_eq!(b.state().await["usage"], 0);
    drop(stale);
    a.shutdown().await;
    b.shutdown().await;
    cloud.close().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "local Cloudflare Worker plus MQTT and WebRTC"]
async fn preserve_cloud_bindings_fallback_and_return_without_rescanning() {
    let cloud = Fixture::new().await;
    let broker = Broker::start().await;
    let (a, b, host, guest) = cloud.pair().await;
    let before = a.state().await;
    let binding = before["peers"][0]["binding"].clone();
    a.shutdown().await;
    b.shutdown().await;
    let open = |name, key, port| broker.client_at(&cloud.root, name, key, port);
    let a = open("Windows", &cloud.first, cloud.port).await;
    let b = open("Android", &cloud.second, cloud.port).await;
    a.configure().await;
    b.configure().await;
    let h = a
        .wait("Cloudflare priority", |s| {
            s["peers"][0]["online"] == true && s["peers"][0]["emqx"] == false
        })
        .await;
    assert_eq!(h["domain"], before["domain"]);
    assert_eq!(h["id"], before["id"]);
    assert_eq!(h["owner"], true);
    for c in [&a, &b] {
        c.wait("joint proof", |s| {
            s["peers"][0]["cloudOnline"] == true && s["peers"][0]["emqxOnline"] == true
        })
        .await;
    }
    for line in ["emqx", "cloud"] {
        let task = a.call(json!({"op":"send","peer":guest,"line":line,"kind":"text","text":"bound","files":[]})).await;
        b.accept(&task).await;
        let t = b.task(&task, "received").await;
        assert_eq!(t["line"], line);
        assert_eq!(t["text"], "bound");
        assert_eq!(t["route"], "direct");
        b.call(json!({"op":"saved","id":task,"paths":[]})).await;
        a.task(&task, "done").await;
    }
    b.shutdown().await;
    let b = open("Android", &cloud.second, 0).await;
    let h = a.ready_mqtt().await;
    let g = b.ready_mqtt().await;
    assert_eq!(h["cloudConnected"], true);
    assert_eq!(g["cloudConnected"], false);
    assert_eq!(h["peers"][0]["binding"], binding);
    for c in [&a, &b] {
        c.call(json!({"op":"settings","allowRelay":true})).await;
    }
    a.call(json!({"op":"testRelay","value":true})).await;
    let id = a
        .call(json!({"op":"send","peer":guest,"kind":"text","text":"hello via p2p","files":[]}))
        .await;
    b.accept(&id).await;
    for c in [&a, &b] {
        assert_eq!(c.task(&id, "blocked").await["reason"], "directOnly");
        assert!(request(&c.0, json!({"op":"permit","id":id,"relay":true}))
            .await
            .is_err());
        assert_eq!(c.state().await["usage"], 0);
    }
    a.call(json!({"op":"testRelay","value":false})).await;
    a.call(json!({"op":"resume","id":id})).await;
    assert_eq!(b.task(&id, "received").await["route"], "direct");
    let back = b
        .call(json!({"op":"send","peer":host,"kind":"text","text":"reverse","files":[]}))
        .await;
    a.accept(&back).await;
    let arrived = a.task(&back, "received").await;
    assert_eq!(arrived["route"], "direct");
    assert_eq!(arrived["text"], "reverse");
    assert_eq!(a.state().await["usage"], 0);
    assert_eq!(b.state().await["usage"], 0);
    b.shutdown().await;
    let b = open("Android", &cloud.second, cloud.port).await;
    let h = a
        .wait("return to Cloudflare", |s| {
            s["peers"][0]["online"] == true && s["peers"][0]["emqx"] == false
        })
        .await;
    assert_eq!(h["peers"][0]["binding"], binding);
    a.call(json!({"op":"forgetEmqx"})).await;
    let h = a.state().await;
    assert_eq!(h["emqxHost"], "");
    assert_eq!(h["peers"][0]["online"], true);
    a.shutdown().await;
    b.shutdown().await;
    cloud.close().await;
}

async fn send_checked_text(sender: &Client, receiver: &Client, text: &str) -> Duration {
    let id = sender
        .call(json!({"op":"send","peer":receiver.state().await["id"],
        "kind":"text","text":text,"files":[]}))
        .await;
    let pending = receiver.task(&id, "incoming").await;
    assert_eq!(pending["done"], 0);
    let start = Instant::now();
    receiver.accept(&id).await;
    let received = receiver.task(&id, "received").await;
    assert_eq!(received["text"], text);
    assert_eq!(received["route"], "direct");
    assert_eq!(sender.task(&id, "done").await["route"], "direct");
    start.elapsed()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn accepted_successor_proves_a_warm_channel_before_sending() {
    let broker = Broker::start().await;
    let (pc, phone, _, _) = broker.pair().await;
    let first = send_checked_text(&phone, &pc, "first").await;
    for client in [&pc, &phone] {
        assert_eq!(client.call(json!({"op":"testDial"})).await["idle"], 1);
        client
            .call(json!({"op":"testDropIceOffer","value":true}))
            .await;
    }
    // No possible cold dial, a fresh user acceptance and fresh session.
    let warm = send_checked_text(&phone, &pc, &"x".repeat(60000)).await;
    eprintln!("warm direct first={first:?}, next={warm:?}");
    assert_eq!(pc.call(json!({"op":"testDial"})).await["probes"], 1);
    assert_eq!(phone.call(json!({"op":"testDial"})).await["offers"], 1);
    assert!(broker.published.load(Ordering::SeqCst) < 40 * 1024);
    for client in [pc, phone] {
        assert_eq!(client.state().await["usage"], 0);
        assert_eq!(
            client.call(json!({"op":"testDial","expire":true})).await["idle"],
            0
        );
        client.shutdown().await;
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn lost_proof_falls_back_to_fresh_ice_and_network_change_discards_idle() {
    let broker = Broker::start().await;
    let (pc, phone, _, _) = broker.pair().await;
    send_checked_text(&phone, &pc, "first").await;
    pc.call(json!({"op":"testDial","lostProof":true})).await;
    let recovered = send_checked_text(&phone, &pc, "lost proof").await;
    assert!(recovered < Duration::from_secs(5));
    eprintln!("warm direct lost proof recovered after {recovered:?}");
    assert_eq!(
        pc.call(json!({"op":"testDial","lostProof":false})).await["probes"],
        1
    );
    assert_eq!(phone.call(json!({"op":"testDial"})).await["offers"], 2);
    phone
        .call(json!({"op":"network","online":true,"mobile":false,"excludedIps":["192.0.2.1"]}))
        .await;
    assert_eq!(phone.call(json!({"op":"testDial"})).await["idle"], 0);
    send_checked_text(&phone, &pc, "new path").await;
    assert_eq!(phone.call(json!({"op":"testDial"})).await["offers"], 3);
    assert_eq!(pc.call(json!({"op":"testDial"})).await["probes"], 1);
    send_checked_text(&pc, &phone, "other direction").await;
    assert_eq!(pc.call(json!({"op":"testDial"})).await["offers"], 1);
    pc.net(false, false).await;
    assert_eq!(pc.call(json!({"op":"testDial"})).await["idle"], 0);
    pc.shutdown().await;
    phone.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "compares changing mappings at either end with a serial-only peer"]
async fn adaptive_timing_from_either_end_preserves_classic_refresh() {
    for mode in [
        "sender",
        "receiver",
        "both",
        "old_sender",
        "old_receiver",
        "classic",
        "classic_sender",
    ] {
        let dead = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let broker = Broker::start().await;
        let (pc, phone, _, _) = broker.pair().await;
        for (client, side) in [(&pc, "receiver"), (&phone, "sender")] {
            client
                .call(json!({"op":"testStalePort","value":dead.local_addr().unwrap().port()}))
                .await;
            client
                .call(json!({"op":"testDial","variable":mode == side || mode == "both" || (mode.starts_with("old_") && side == "sender"),
                "noHint":mode == format!("old_{side}"),
                "classic": (mode=="classic" && side=="receiver") ||
                    (mode=="classic_sender" && side=="sender")}))
                .await;
        }
        let elapsed = send_checked_text(&phone, &pc, mode).await;
        eprintln!("adaptive {mode} recovered after {elapsed:?}");
        if mode.starts_with("classic") {
            assert!(elapsed >= Duration::from_millis(6500));
            assert_eq!(phone.call(json!({"op":"testDial"})).await["idle"], 0);
        } else {
            assert!(elapsed < Duration::from_millis(3500));
        }
        assert_eq!(phone.call(json!({"op":"testDial"})).await["offers"], 2);
        assert!(elapsed < Duration::from_secs(10));
        let a = pc.call(json!({"op":"testDial"})).await["hintGrants"]
            .as_u64()
            .unwrap();
        let b = phone.call(json!({"op":"testDial"})).await["hintGrants"]
            .as_u64()
            .unwrap();
        assert_eq!(
            (a, b),
            match mode {
                "receiver" => (1, 0),
                "sender" | "both" => (0, 1),
                _ => (0, 0),
            },
            "{mode}"
        );
        pc.shutdown().await;
        phone.shutdown().await;
    }
}

// A loopback NAT fixture delays inbound packets until after the old refresh
// time. Only the original two sockets can get through, from a new source
// port. No fabricated ICE credentials and no access to real interfaces.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "opens only the first UDP mapping after a seven-second delay"]
async fn late_primary_can_still_win() {
    use tokio::net::UdpSocket;
    let blocked = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let port = blocked.local_addr().unwrap().port();
    let broker = Broker::start().await;
    let (pc, phone, _, _) = broker.pair().await;
    for client in [&pc, &phone] {
        client
            .call(json!({"op":"testStalePort","value":port,"all":true}))
            .await;
    }
    let id = phone
        .call(
            json!({"op":"send","peer":pc.state().await["id"],"kind":"text",
        "text":"delayed first path","files":[]}),
        )
        .await;
    let start = Instant::now();
    pc.accept(&id).await;
    let mut senders = Vec::new();
    let mut buf = [0u8; 2048];
    let _ = timeout(Duration::from_millis(7200), async {
        loop {
            let (n, addr) = blocked.recv_from(&mut buf).await.unwrap();
            assert!(addr.ip().is_loopback());
            if !senders.iter().any(|(p, _)| *p == addr) {
                senders.push((addr, buf[..n].to_vec()));
            }
        }
    })
    .await;
    assert_eq!(senders.len(), 4);
    let late = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let tunnel = tokio::spawn(async move {
        let (a, first) = &senders[0];
        let (b, second) = &senders[1];
        late.send_to(first, b).await.unwrap();
        late.send_to(second, a).await.unwrap();
        loop {
            // Windows can report ICMP for a now-closed old socket.
            let (n, addr) = match late.recv_from(&mut buf).await {
                Ok(packet) => packet,
                Err(e)
                    if matches!(
                        e.kind(),
                        std::io::ErrorKind::ConnectionReset | std::io::ErrorKind::ConnectionRefused
                    ) =>
                {
                    continue
                }
                Err(e) => panic!("loopback fixture: {e}"),
            };
            let dst = if addr == *a {
                b
            } else if addr == *b {
                a
            } else {
                continue;
            };
            late.send_to(&buf[..n], dst).await.unwrap();
        }
    });
    let result = timeout(Duration::from_millis(2500), pc.task(&id, "received")).await;
    tunnel.abort();
    assert!(tunnel.await.is_err_and(|e| e.is_cancelled()));
    eprintln!(
        "late primary delivered={} after {:?}",
        result.is_ok(),
        start.elapsed()
    );
    let received = result.expect("only the original sockets have a route");
    assert_eq!(received["text"], "delayed first path");
    assert_eq!(received["route"], "direct");
    assert_eq!(phone.task(&id, "done").await["route"], "direct");
    assert!(start.elapsed() < Duration::from_secs(10));
    pc.shutdown().await;
    phone.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn one_off_mobile_consent_never_parks_a_channel_or_applies_to_next_file() {
    let broker = Broker::start().await;
    let (pc, phone, _, _) = broker.pair().await;
    phone
        .call(json!({"op":"settings","allowMobile":false}))
        .await;
    phone.net(true, true).await;
    phone.ready_mqtt().await;
    pc.ready_mqtt().await;
    for text in ["one", "two"] {
        let id = pc
            .call(json!({"op":"send","peer":phone.state().await["id"],
            "kind":"text","text":text,"files":[]}))
            .await;
        phone.accept(&id).await;
        let gated = phone.task(&id, "blocked").await;
        assert_eq!(gated["reason"], "mobile");
        assert_eq!(gated["done"], 0);
        assert_eq!(pc.task(&id, "blocked").await["reason"], "peerMobile");
        assert_eq!(phone.call(json!({"op":"testDial"})).await["idle"], 0);
        phone
            .call(json!({"op":"permit","id":id,"mobile":true}))
            .await;
        assert_eq!(phone.task(&id, "received").await["text"], text);
        assert_eq!(pc.task(&id, "done").await["route"], "direct");
        let stats = phone.call(json!({"op":"testDial"})).await;
        assert_eq!(stats["idle"], 0);
        assert_eq!(stats["probes"], 0);
    }
    assert_eq!(pc.call(json!({"op":"testDial"})).await["offers"], 2);
    pc.shutdown().await;
    phone.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "loses the second acceptance, waits for the normal receiver watchdog"]
async fn handoff_loss_of_acceptance_restarts_the_same_task() {
    let broker = Broker::start().await;
    let (pc, phone, _, _) = broker.pair().await;
    send_checked_text(&phone, &pc, "previous").await;
    assert_eq!(
        pc.call(json!({"op":"testDial","loseAccept":true})).await["idle"],
        1
    );
    let elapsed = send_checked_text(&phone, &pc, "acceptance was lost").await;
    eprintln!("handoff lost acceptance recovered after {elapsed:?}");
    assert!((13..18).contains(&elapsed.as_secs()));
    assert_eq!(phone.call(json!({"op":"testDial"})).await["offers"], 2);
    assert_eq!(phone.state().await["usage"], 0);
    pc.shutdown().await;
    phone.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn handoff_closed_channel_is_not_parked_while_waiting_for_receipt() {
    let broker = Broker::start().await;
    let (pc, phone, _, _) = broker.pair().await;
    phone.call(json!({"op":"testDial","closeAtEof":true})).await;
    send_checked_text(&phone, &pc, "closed before receipt").await;
    assert_eq!(phone.call(json!({"op":"testDial"})).await["idle"], 0);
    pc.shutdown().await;
    phone.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "drops exactly one durable completion receipt on an otherwise healthy connection"]
async fn handoff_lost_receipt_is_confirmed_without_resending_or_relaying() {
    let broker = Broker::start().await;
    let (pc, phone, _, _) = broker.pair().await;
    pc.call(json!({"op":"testDial","loseReceipt":true})).await;
    let elapsed = send_checked_text(&phone, &pc, &"r".repeat(60000)).await;
    eprintln!("handoff lost receipt recovered after {elapsed:?}");
    assert!(elapsed < Duration::from_secs(10));
    assert_eq!(phone.call(json!({"op":"testDial"})).await["offers"], 1);
    assert_eq!(phone.state().await["usage"], 0);
    assert!(broker.published.load(Ordering::SeqCst) < 32 * 1024);
    pc.shutdown().await;
    phone.shutdown().await;
}

#[path = "route_change.rs"]
mod route_change;

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn consent_is_per_job_and_emqx_budget_is_independent() {
    let broker = Broker::start().await;
    let (a, b, _, _) = broker.pair().await;
    let peer = b.state().await["id"].clone();
    for device in [&a, &b] {
        let s = device.state().await;
        assert_eq!(s["emqxLimit"], 250_000_000);
        assert_eq!(s["emqxRelay"], false);
        assert_eq!(s["limit"], 5 * crate::model::GB);
        assert_eq!(s["peers"][0]["cloudOnline"], false);
        assert_eq!(s["peers"][0]["emqxOnline"], true);
        device
            .call(json!({"op":"settings","emqxRelay":true,"allowRelay":true}))
            .await;
    }
    assert!(request(&a.0, json!({"op":"settings","emqxLimit":999_999}))
        .await
        .is_err());
    a.call(json!({"op":"testRelay","value":true})).await;
    let path = disk(&broker.root, 1_123_456);
    let task = json!({"op":"send","line":"emqx","peer":peer,"kind":"files","files":[{"path":path,"name":"mock.dat"}]});
    let id = a.call(task.clone()).await;
    assert!(
        request(&a.0, json!({"op":"permitEmqx","id":id,"relay":true}))
            .await
            .is_err()
    );
    b.accept(&id).await;
    assert_eq!(a.task(&id, "blocked").await["reason"], "relay");
    assert!(request(&a.0, json!({"op":"permit","id":id,"relay":true}))
        .await
        .is_err());
    assert!(broker.published.load(Ordering::SeqCst) < 32 * 1024);
    a.call(json!({"op":"permitEmqx","id":id,"relay":true}))
        .await;
    let received = b.task(&id, "received").await;
    assert_eq!(received["line"], "emqx");
    assert_eq!(received["route"], "relay");
    assert!(fs::read(field(&received["files"][0], "path")).unwrap() == fs::read(&path).unwrap());
    let saved = broker.root.join("saved.dat");
    fs::copy(field(&received["files"][0], "path"), &saved).unwrap();
    b.call(json!({"op":"saved","id":id,"paths":[saved]})).await;
    a.task(&id, "done").await;
    for device in [&a, &b] {
        let s = device.state().await;
        assert_eq!(s["usage"], 0);
        assert!(s["emqxUsage"].as_u64().unwrap() > 2 * 1_123_456);
    }
    let next=a.call(json!({"op":"send","line":"emqx","peer":peer,"kind":"text","text":"FERRY_FIXTURE_25","files":[]})).await;
    b.accept(&next).await;
    assert_eq!(a.task(&next, "blocked").await["reason"], "relay");
    a.call(json!({"op":"settings","emqxRelay":false})).await;
    assert!(
        request(&a.0, json!({"op":"permitEmqx","id":next,"relay":true}))
            .await
            .is_err()
    );
    a.shutdown().await;
    b.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn emqx_limit_pauses_without_losing_verified_bytes() {
    let broker = Broker::start().await;
    let (a, b, _, _) = broker.pair().await;
    b.call(json!({"op":"settings","emqxRelay":true})).await;
    a.call(json!({"op":"settings","emqxRelay":true,"emqxLimit":1_000_000}))
        .await;
    a.call(json!({"op":"testRelay","value":true})).await;
    let path = disk(&broker.root, 1_814_009);
    let id=a.call(json!({"op":"send","peer":b.state().await["id"],"line":"emqx","kind":"files","files":[{"path":path,"name":"sample.bin"}]})).await;
    b.accept(&id).await;
    assert_eq!(a.task(&id, "blocked").await["reason"], "relay");
    a.call(json!({"op":"permitEmqx","id":id,"relay":true}))
        .await;
    a.wait("paused at budget", |s| s["tasks"][0]["reason"] == "limit")
        .await;
    let blocked = b.task(&id, "blocked").await;
    assert!(blocked["done"].as_u64().unwrap() > 0 && blocked["done"].as_u64().unwrap() < 500_000);
    let persisted = blocked["done"].as_u64().unwrap();
    a.call(json!({"op":"settings","emqxLimit":5_000_000})).await;
    let received = b.task(&id, "received").await;
    assert!(fs::read(field(&received["files"][0], "path")).unwrap() == fs::read(&path).unwrap());
    assert!(broker.published.load(Ordering::SeqCst) < 1_814_009 + 96 * 1024);
    assert!(persisted > 0);
    a.shutdown().await;
    b.shutdown().await;
}
