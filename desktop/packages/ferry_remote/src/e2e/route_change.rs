use super::*;

async fn route_change(c: &Client, mobile: bool) {
    c.call(json!({"op":"network","online":true,"mobile":mobile,
        "changed":false,"routeChanged":true}))
        .await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn changed_route_retries_one_accepted_job_from_either_side() {
    for source in ["receiver", "sender", "both"] {
        let broker = Broker::start().await;
        let (pc, phone, _, _) = broker.pair().await;
        phone
            .call(json!({"op":"settings","allowMobile":true}))
            .await;
        phone.net(true, true).await;
        phone.ready_mqtt().await;
        phone.call(json!({"op":"testRelay","value":true})).await;
        let path = disk(&broker.root, 512 * 1024 + 17);
        let id = phone
            .call(
                json!({"op":"send","peer":pc.state().await["id"],"kind":"files",
            "files":[{"path":path,"name":"path-change.bin"}]}),
            )
            .await;
        pc.accept(&id).await;
        for c in [&pc, &phone] {
            assert_eq!(c.task(&id, "blocked").await["reason"], "directOnly");
        }
        phone.call(json!({"op":"testRelay","value":false})).await;
        for _ in 0..3 {
            if source != "sender" {
                route_change(&pc, false).await;
            }
            if source != "receiver" {
                route_change(&phone, true).await;
            }
            sleep(Duration::from_millis(50)).await;
        }
        assert_eq!(phone.state().await["tasks"][0]["phase"], "blocked");
        let received = pc.task(&id, "received").await;
        assert_eq!(received["route"], "direct");
        assert_eq!(received["skipped"], 0);
        assert!(fs::read(field(&received["files"][0], "path")).unwrap() == fs::read(path).unwrap());
        assert_eq!(phone.task(&id, "done").await["route"], "direct");
        assert_eq!(phone.call(json!({"op":"testDial"})).await["offers"], 1);
        for c in [pc, phone] {
            let snapshot = c.state().await;
            assert_eq!(snapshot["tasks"].as_array().unwrap().len(), 1);
            assert_eq!(snapshot["usage"], 0);
            c.shutdown().await;
        }
        assert!(broker.published.load(Ordering::SeqCst) < 64 * 1024);
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn route_hint_cannot_resume_a_pause_or_override_metered_consent() {
    for mode in ["pause", "cancel", "mobile", "repeated"] {
        let broker = Broker::start().await;
        let (pc, phone, _, _) = broker.pair().await;
        phone
            .call(json!({"op":"settings","allowMobile":true}))
            .await;
        phone.net(true, true).await;
        phone.ready_mqtt().await;
        phone.call(json!({"op":"testRelay","value":true})).await;
        let id = phone
            .call(json!({"op":"send","peer":pc.state().await["id"],
            "kind":"text","text":"pending","files":[]}))
            .await;
        pc.accept(&id).await;
        for c in [&pc, &phone] {
            assert_eq!(c.task(&id, "blocked").await["reason"], "directOnly");
        }
        route_change(&pc, false).await;
        route_change(&phone, true).await;
        match mode {
            "mobile" => {
                phone
                    .call(json!({"op":"settings","allowMobile":false}))
                    .await;
            }
            "repeated" => {
                sleep(Duration::from_millis(2600)).await;
                assert_eq!(phone.task(&id, "blocked").await["reason"], "directOnly");
                route_change(&pc, false).await;
                route_change(&phone, true).await;
            }
            _ => {
                phone.call(json!({"op":mode,"id":id})).await;
            }
        }
        phone.call(json!({"op":"testRelay","value":false})).await;
        sleep(Duration::from_millis(2250)).await;
        let s = phone.state().await;
        let phase = match mode {
            "pause" => "paused",
            "cancel" => "cancelled",
            _ => "blocked",
        };
        assert_eq!(s["tasks"][0]["phase"], phase, "{mode}");
        assert_eq!(s["tasks"][0]["done"], 0);
        assert_eq!(phone.call(json!({"op":"testDial"})).await["offers"], 0);
        pc.shutdown().await;
        phone.shutdown().await;
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "full 23-second failed dial followed by only an OS route change"]
async fn changed_route_after_exhausted_ice_needs_no_manual_retry() {
    let dead = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let broker = Broker::start().await;
    let (pc, phone, _, _) = broker.pair().await;
    for c in [&pc, &phone] {
        c.call(json!({"op":"testDial","variable":true})).await;
        c.call(json!({"op":"testStalePort","all":true,"value":dead.local_addr().unwrap().port()}))
            .await;
    }
    let path = disk(&broker.root, 524_305);
    let id = phone
        .call(
            json!({"op":"send","peer":pc.state().await["id"],"kind":"files",
        "files":[{"path":path,"name":"isolated.bin"}]}),
        )
        .await;
    let begin = Instant::now();
    pc.accept(&id).await;
    phone.task(&id, "connecting").await;
    sleep(Duration::from_secs(11)).await;
    for c in [&pc, &phone] {
        let status = c.task(&id, "blocked").await;
        assert_eq!(status["reason"], "directOnly");
        assert_eq!(status["done"], 0);
    }
    eprintln!("blocked after {:?}", begin.elapsed());
    for c in [&pc, &phone] {
        c.call(json!({"op":"testStalePort","value":null})).await;
        c.call(json!({"op":"testDial","variable":false})).await;
    }
    pc.call(
        json!({"op":"network","online":true,"mobile":false,"changed":false,
        "excludedIps":["192.0.2.1"]}),
    )
    .await;
    sleep(Duration::from_secs(2)).await;
    assert_eq!(phone.state().await["tasks"][0]["phase"], "blocked");
    let retry = Instant::now();
    route_change(&pc, false).await;
    let received = pc.task(&id, "received").await;
    assert_eq!(received["route"], "direct");
    assert_eq!(received["skipped"], 0);
    assert!(fs::read(field(&received["files"][0], "path")).unwrap() == fs::read(&path).unwrap());
    assert_eq!(phone.task(&id, "done").await["route"], "direct");
    eprintln!(
        "route change to verified receipt {:?}, MQTT control bytes {}",
        retry.elapsed(),
        broker.published.load(Ordering::SeqCst)
    );
    assert!(broker.published.load(Ordering::SeqCst) < 64 * 1024);
    for c in [pc, phone] {
        let s = c.state().await;
        assert_eq!(s["tasks"].as_array().unwrap().len(), 1);
        assert_eq!(s["usage"], 0);
        c.shutdown().await;
    }
}
