//! Exercise the exact two-profile router used by JNI and FFI, not just each transport.
use super::*;
use crate::engine::Profiles;

fn device(f: &Fixture, broker: &Broker, windows: bool, seed: bool) -> Client {
    let (name, key) = if windows {
        ("Windows", &f.first)
    } else {
        ("Android", &f.second)
    };
    let mut p = Profiles::open(
        &f.root.join(name),
        key.clone(),
        name.into(),
        format!("fp-{name}"),
        Endpoint {
            local: Some(format!("ws://127.0.0.1:{}/v1/ws", f.port)),
        },
    )
    .unwrap();
    if seed {
        p.cloud.seed(f.owner.clone());
    }
    p.emqx.set_emqx_port(broker.port);
    Client(p.spawn())
}
fn bound<'a>(s: &'a Value, line: &str) -> Option<&'a Value> {
    s["peers"].as_array()?.iter().find(|p| p["line"] == line)
}
async fn ready(c: &Client, line: &str) -> Value {
    let s = c
        .wait("scoped online", |s| {
            bound(s, line).is_some_and(|p| p["online"] == true)
        })
        .await;
    bound(&s, line).unwrap().clone()
}
async fn pair(a: &Client, b: &Client, line: &str) {
    let emqx = line == "emqx";
    let pair = if emqx { "emqxPair" } else { "cloudPair" };
    let code = a
        .call(json!({"op":if emqx {"inviteEmqx"} else {"invite"},"line":line}))
        .await;
    assert!(request(
        &b.0,
        json!({"op":"join","code":code["code"],"line":if emqx{"cloud"}else{"emqx"}})
    )
    .await
    .is_err());
    b.call(json!({"op":"join","code":code["code"],"line":line}))
        .await;
    let av = a
        .wait("host confirm", |s| s[pair]["phase"] == "confirm")
        .await;
    let bv = b
        .wait("guest confirm", |s| s[pair]["phase"] == "confirm")
        .await;
    assert_eq!(av[pair]["digits"], bv[pair]["digits"]);
    assert!(request(
        &a.0,
        json!({"op":"confirm","line":if emqx{"cloud"}else{"emqx"}})
    )
    .await
    .is_err());
    a.call(json!({"op":"confirm","line":line})).await;
    let ap = ready(a, line).await;
    let bp = ready(b, line).await;
    assert_eq!(ap["binding"], bp["binding"]);
}
async fn offer(a: &Client, b: &Client, line: &str, payload: &str) -> Value {
    let peer = ready(a, line).await;
    let id = a
        .call(
            json!({"op":"send","peer":peer["id"],"binding":peer["binding"],"line":line,
        "kind":"text","text":payload,"files":[]}),
        )
        .await;
    assert_eq!(b.task(&id, "incoming").await["line"], line);
    id
}
async fn finish(a: &Client, b: &Client, line: &str, id: &Value, payload: &str) {
    b.accept(id).await;
    let job = b.task(id, "received").await;
    assert_eq!(job["text"], payload);
    assert_eq!(job["route"], "direct");
    assert_eq!(job["line"], line);
    b.call(json!({"op":"saved","id":id,"paths":[]})).await;
    assert_eq!(a.task(id, "done").await["line"], line);
}
async fn scenario(first: &str) {
    let f = Fixture::new().await;
    let broker = Broker::start().await;
    let a = device(&f, &broker, true, true);
    let b = device(&f, &broker, false, false);
    a.net(true, false).await;
    b.net(true, false).await;
    a.wait("worker", |s| s["cloudConnected"] == true).await;
    if first == "cloud" {
        pair(&a, &b, "cloud").await;
    }
    a.configure().await;
    b.configure().await;
    // Merely configuring the same broker grants no domestic file or device permissions.
    assert!(bound(&a.state().await, "emqx").is_none());
    pair(&a, &b, "emqx").await;
    if first == "emqx" {
        pair(&a, &b, "cloud").await;
    }
    let ap = ready(&a, "cloud").await;
    let am = ready(&a, "emqx").await;
    assert_ne!(ap["id"], am["id"]);
    assert_ne!(ap["binding"], am["binding"]);
    for c in [&a, &b] {
        let s = c.state().await;
        assert!(s["emqxConnected"] == true && s["cloudConnected"] == true);
        assert_ne!(s["emqxId"], s["cloudId"]);
        assert_eq!(s["peers"].as_array().unwrap().len(), 2);
        assert!(!s.to_string().contains(PASS));
        assert!(!s.to_string().contains(USER));
        assert!(request(&c.0, json!({"op":"disconnect"})).await.is_err());
    }
    assert!(request(
        &a.0,
        json!({"op":"remove","peer":ap["id"],"line":"emqx","binding":ap["binding"]})
    )
    .await
    .is_err());
    assert!(request(&a.0,json!({"op":"send","peer":ap["id"],"line":"emqx","binding":ap["binding"],"kind":"text","text":"wrong"})).await.is_err());
    // Pause one actor. The other must stay authenticated and continue accepting traffic.
    a.call(json!({"op":"settings","emqxLimit":270_000_000,"emqxPaused":true}))
        .await;
    let paused = a.state().await;
    assert_eq!(paused["emqxConnected"], false);
    assert_eq!(bound(&paused, "cloud").unwrap()["online"], true);
    a.call(json!({"op":"settings","emqxPaused":false})).await;
    ready(&a, "emqx").await;
    a.call(json!({"op":"settings","cloudPaused":true})).await;
    let paused = a.state().await;
    assert_eq!(paused["cloudConnected"], false);
    assert_eq!(bound(&paused, "emqx").unwrap()["online"], true);
    a.call(json!({"op":"settings","cloudPaused":false})).await;
    ready(&a, "cloud").await;
    // Restart with an incoming request, then unbind only the other line.
    let other = if first == "cloud" { "emqx" } else { "cloud" };
    let id = offer(&a, &b, other, "preserve incoming").await;
    a.shutdown().await;
    b.shutdown().await;
    let a = device(&f, &broker, true, false);
    let b = device(&f, &broker, false, false);
    a.net(true, false).await;
    b.net(true, false).await;
    assert_eq!(ready(&a, "cloud").await["binding"], ap["binding"]);
    assert_eq!(ready(&a, "emqx").await["binding"], am["binding"]);
    ready(&b, first).await;
    ready(&b, other).await;
    assert_eq!(a.state().await["emqxLimit"], 270_000_000);
    let current = ready(&a, first).await;
    a.call(json!({"op":"remove","peer":current["id"],"binding":current["binding"],"line":first}))
        .await;
    assert!(bound(&a.state().await, first).is_none());
    b.wait("other service unaffected by revocation", |s| {
        bound(s, first).is_none()
    })
    .await;
    finish(&a, &b, other, &id, "preserve incoming").await;
    let state = a.state().await;
    let self_id = &state[if first == "cloud" {
        "cloudId"
    } else {
        "emqxId"
    }];
    a.call(json!({"op":"disconnect","line":first,"id":self_id}))
        .await;
    assert_eq!(ready(&a, other).await["online"], true);
    let id = offer(&b, &a, other, "reverse after leaving").await;
    finish(&b, &a, other, &id, "reverse after leaving").await;
    a.shutdown().await;
    b.shutdown().await;
    f.close().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "local Worker, MQTT and real WebRTC"]
async fn domestic_then_cloud() {
    scenario("emqx").await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "local Worker, MQTT and real WebRTC"]
async fn cloud_then_domestic() {
    scenario("cloud").await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "upgrade encrypted +26 store from a local Worker and MQTT"]
async fn upgrade_shared_binding_keeps_both_proofs_and_scoped_revocation() {
    let f = Fixture::new().await;
    let broker = Broker::start().await;
    // The legacy actor writes the stock v1 encrypted file, including the MQTT proof.
    let (a, b, _, _) = f.pair().await;
    a.shutdown().await;
    b.shutdown().await;
    let a = broker.client_at(&f.root, "Windows", &f.first, f.port).await;
    let b = broker
        .client_at(&f.root, "Android", &f.second, f.port)
        .await;
    a.configure().await;
    b.configure().await;
    for c in [&a, &b] {
        c.wait("old joint proof", |s| {
            s["peers"][0]["emqxPaired"] == true && s["peers"][0]["cloudOnline"] == true
        })
        .await;
    }
    let old = a.state().await;
    a.call(json!({"op":"settings","emqxLimit":314_000_000,"emqxRelay":true,"allowRelay":false}))
        .await;
    let id=a.call(json!({"op":"send","peer":old["peers"][0]["id"],"line":"emqx","kind":"text","text":"before upgrade","files":[]})).await;
    b.task(&id, "incoming").await;
    a.shutdown().await;
    b.shutdown().await;
    let a = device(&f, &broker, true, false);
    let b = device(&f, &broker, false, false);
    a.net(true, false).await;
    b.net(true, false).await;
    let am = ready(&a, "emqx").await;
    let ac = ready(&a, "cloud").await;
    assert_eq!(am["binding"], old["peers"][0]["binding"]);
    assert_eq!(ac["binding"], am["binding"]);
    assert_eq!(am["id"], ac["id"]);
    assert_eq!(am["inherited"], true);
    assert_eq!(ac["inherited"], false);
    let status = a.state().await;
    assert_eq!(status["emqxLimit"], 314_000_000);
    assert_eq!(status["emqxRelay"], true);
    assert_eq!(status["allowRelay"], false);
    finish(&a, &b, "emqx", &id, "before upgrade").await;
    a.call(json!({"op":"remove","peer":ac["id"],"binding":ac["binding"],"line":"cloud"}))
        .await;
    b.wait("legacy guest loses cloud only", |s| s["emqxOnly"] == true)
        .await;
    assert!(request(&a.0,json!({"op":"send","peer":ac["id"],"binding":ac["binding"],"kind":"text","text":"unscoped","files":[]})).await.is_err());
    let id = offer(&b, &a, "emqx", "retained").await;
    finish(&b, &a, "emqx", &id, "retained").await;
    a.shutdown().await;
    b.shutdown().await;
    f.close().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "upgrade MQTT-only v1 to two independent local services"]
async fn upgrade_domestic_only_preserves_unpublished_file_and_adds_worker() {
    let broker = Broker::start().await;
    let (a, b, ka, kb) = broker.pair().await;
    b.call(json!({"op":"settings","cloudPaused":true})).await;
    let before = b.state().await;
    let src = disk(&broker.root, 100_157);
    let id=a.call(json!({"op":"send","peer":before["id"],"kind":"files","files":[{"name":"mock.txt","path":src}]})).await;
    b.accept(&id).await;
    let file = b.task(&id, "received").await["files"][0]["path"].clone();
    a.shutdown().await;
    b.shutdown().await;
    let f = Fixture::new().await;
    let a = device(&f, &broker, true, true);
    a.net(true, false).await;
    a.wait("worker online", |s| s["cloudConnected"] == true)
        .await;
    let make = |name: &str, key: &Key| {
        let mut p = Profiles::open(
            &broker.root.join(name),
            key.clone(),
            name.into(),
            format!("fp-{name}"),
            Endpoint {
                local: Some(format!("ws://127.0.0.1:{}/v1/ws", f.port)),
            },
        )
        .unwrap();
        p.emqx.set_emqx_port(broker.port);
        Client(p.spawn())
    };
    let home = make("Windows", &ka);
    let b = make("Android", &kb);
    home.net(true, false).await;
    b.net(true, false).await;
    ready(&b, "emqx").await;
    assert_eq!(b.state().await["cloudPaused"], true);
    pair(&a, &b, "cloud").await;
    assert_eq!(b.state().await["cloudPaused"], false);
    assert_eq!(b.state().await["emqxId"], before["id"]);
    assert_eq!(
        ready(&b, "emqx").await["binding"],
        before["peers"][0]["binding"]
    );
    let after = b.task(&id, "received").await;
    assert_eq!(after["files"][0]["path"], file);
    assert!(fs::read(file.as_str().unwrap()).unwrap() == fs::read(src).unwrap());
    // Leaving Cloudflare cannot discard a domestic inbox that is still waiting to publish.
    let cloud_id = b.state().await["cloudId"].clone();
    b.call(json!({"op":"disconnect","id":cloud_id,"line":"cloud"}))
        .await;
    assert_eq!(b.state().await["emqxOnly"], true);
    assert!(request(
        &b.0,
        json!({"op":"disconnect","id":before["id"],"line":"emqx"})
    )
    .await
    .is_err());
    let saved = broker.root.join("saved.txt");
    fs::copy(file.as_str().unwrap(), &saved).unwrap();
    b.call(json!({"op":"saved","id":id,"paths":[saved]})).await;
    home.task(&id, "done").await;
    home.shutdown().await;
    b.shutdown().await;
    a.shutdown().await;
    f.close().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "simultaneous independent pairing, direct traffic and fixture-only relay"]
async fn concurrent_pairing_and_route_consent() {
    let f = Fixture::new().await;
    let broker = Broker::start().await;
    let a = device(&f, &broker, true, true);
    let b = device(&f, &broker, false, false);
    a.net(true, false).await;
    b.net(true, false).await;
    a.wait("worker", |s| s["cloudConnected"] == true).await;
    a.configure().await;
    b.configure().await;
    let cloud = a.call(json!({"op":"invite","line":"cloud"})).await;
    let mqtt = a.call(json!({"op":"inviteEmqx","line":"emqx"})).await;
    b.call(json!({"op":"join","line":"cloud","code":cloud["code"]}))
        .await;
    b.call(json!({"op":"join","line":"emqx","code":mqtt["code"]}))
        .await;
    let both =
        |s: &Value| s["cloudPair"]["phase"] == "confirm" && s["emqxPair"]["phase"] == "confirm";
    let host = a.wait("both host confirmations", both).await;
    let guest = b.wait("both guest confirmations", both).await;
    for k in ["cloudPair", "emqxPair"] {
        assert_eq!(host[k]["digits"], guest[k]["digits"]);
    }
    a.call(json!({"op":"confirm","line":"emqx"})).await;
    ready(&b, "emqx").await;
    assert_eq!(
        a.state().await["cloudPair"]["digits"],
        host["cloudPair"]["digits"]
    );
    a.call(json!({"op":"confirm","line":"cloud"})).await;
    ready(&a, "cloud").await;
    ready(&b, "cloud").await;
    let (first, second) = tokio::join!(
        offer(&a, &b, "emqx", "domestic direct"),
        offer(&b, &a, "cloud", "overseas direct")
    );
    assert!(
        request(&a.0, json!({"op":"cancel","id":first,"line":"cloud"}))
            .await
            .is_err()
    );
    let me = a.state().await["emqxId"].clone();
    assert!(
        request(&a.0, json!({"op":"disconnect","id":me,"line":"emqx"}))
            .await
            .is_err()
    );
    tokio::join!(
        finish(&a, &b, "emqx", &first, "domestic direct"),
        finish(&b, &a, "cloud", &second, "overseas direct")
    );
    for c in [&a, &b] {
        // A warm channel can deliver before the test-only new-dial failure is reached.
        c.call(json!({"op":"network","online":true,"mobile":false,"routeChanged":true}))
            .await;
        assert_eq!(c.state().await["emqxRelay"], false);
        c.call(json!({"op":"settings","emqxRelay":true,"allowRelay":false}))
            .await;
    }
    // The test-only switch is sent to the MQTT actor alone. Cloudflare remains direct.
    a.call(json!({"op":"testRelay","line":"emqx","value":true}))
        .await;
    let id = offer(&a, &b, "emqx", "explicit consent").await;
    b.accept(&id).await;
    assert_eq!(a.task(&id, "blocked").await["reason"], "relay");
    assert!(request(&a.0, json!({"op":"permit","id":id,"relay":true}))
        .await
        .is_err());
    let direct = offer(&a, &b, "cloud", "other profile still direct").await;
    finish(&a, &b, "cloud", &direct, "other profile still direct").await;
    assert!(
        request(&a.0, json!({"op":"permitEmqx","id":direct,"relay":true}))
            .await
            .is_err()
    );
    a.call(json!({"op":"permitEmqx","id":id,"relay":true}))
        .await;
    let received = b.task(&id, "received").await;
    assert_eq!(received["text"], "explicit consent");
    assert_eq!(received["route"], "relay");
    b.call(json!({"op":"saved","id":id,"paths":[]})).await;
    a.task(&id, "done").await;
    let next = offer(&a, &b, "emqx", "requires a fresh permission").await;
    b.accept(&next).await;
    assert_eq!(a.task(&next, "blocked").await["reason"], "relay");
    for c in [&a, &b] {
        let s = c.state().await;
        assert_eq!(s["allowRelay"], false);
        assert_eq!(s["usage"], 0);
        assert!(s["emqxUsage"].as_u64().unwrap() > 0);
    }
    a.shutdown().await;
    b.shutdown().await;
    f.close().await;
}
