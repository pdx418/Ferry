use super::*;
use serde_json::json;

#[tokio::test]
async fn websocket_requires_mqtt_and_accepts_split_packets() {
    use tokio_tungstenite::{
        accept_hdr_async,
        tungstenite::handshake::server::{Request, Response},
    };
    for negotiated in [false, true] {
        let listener = tokio::net::TcpListener::bind(("127.0.0.1", 0))
            .await
            .unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = tokio::spawn(async move {
            let (socket, _) = listener.accept().await.unwrap();
            #[allow(clippy::result_large_err)]
            let callback = move |req: &Request, mut response: Response| {
                assert_eq!(req.uri().path(), "/mqtt");
                assert_eq!(req.headers()["sec-websocket-protocol"], "mqtt");
                if negotiated {
                    response
                        .headers_mut()
                        .insert("sec-websocket-protocol", "mqtt".parse().unwrap());
                }
                Ok(response)
            };
            let mut ws = accept_hdr_async(socket, callback).await.unwrap();
            if !negotiated {
                return;
            }
            for n in 0..3 {
                let data = ws.next().await.unwrap().unwrap().into_data();
                let packet = v4::read(&mut BytesMut::from(data.as_ref()), 1024 * 1024).unwrap();
                let reply = match (n, packet) {
                    (0, Packet::Connect(_)) => vec![0x20, 2, 0, 0],
                    (1, Packet::Subscribe(_)) => vec![0x90, 3, 0, 1, 0],
                    (2, Packet::Publish(_)) => data.to_vec(),
                    _ => panic!("unexpected message"),
                };
                for b in [&reply[..1], &reply[1..]] {
                    ws.send(Message::Binary(Bytes::copy_from_slice(b)))
                        .await
                        .unwrap();
                }
            }
        });
        let socket = signal::websocket(&format!("ws://127.0.0.1:{port}/mqtt"), true).await;
        if negotiated {
            let mut wire = Wire {
                pipe: Pipe::Web(Box::new(socket.unwrap())),
                buffer: BytesMut::new(),
                topic: mailbox(&crypto::id()),
            };
            let cfg=Config::parse(&mut json!({"host":"demo.ala.cn-hangzhou.emqxsl.cn","user":"sample","password":"fixture"})).unwrap();
            timeout(Duration::from_secs(4), wire.authenticate(&cfg))
                .await
                .unwrap()
                .unwrap();
        } else {
            assert!(socket.is_err());
        }
        server.await.unwrap();
    }
}

#[test]
fn china_serverless_is_the_only_credential_destination() {
    assert!(valid_host("demo.ala.cn-hangzhou.emqxsl.cn"));
    for host in [
        "example.org",
        "demo.ala.cn-hangzhou.emqxsl.cn.example.org",
        "demo.ala.cn-hangzhou.emqxsl.cn:8084",
        "*.ala.cn-hangzhou.emqxsl.cn",
        "https://demo.ala.cn-hangzhou.emqxsl.cn",
        "example.org@a.ala.cn-hangzhou.emqxsl.cn",
        "localhost",
        "a.ala.cn-hangzhou.emqxsl.cn/mqtt",
        "a.ala.cn-hangzhou.emqxsl.cn#",
        "a.ala.cn-hangzhou.emqxsl.cn.",
        "a.ala.us-east.emqxsl.cn",
    ] {
        assert!(!valid_host(host))
    }
    let mut v = json!({"host":"  Demo.ala.cn-hangzhou.emqxsl.cn  ","user":" sample ","password":"  fixture "});
    let c = Config::parse(&mut v).unwrap();
    assert!(v["password"].is_null());
    assert_eq!(c.host, "demo.ala.cn-hangzhou.emqxsl.cn");
    assert_eq!(c.user, "sample");
    assert_eq!(c.password, "  fixture ");
    for bad in ["", "   ", "a\0x", "abc\n"] {
        let mut v = json!({"host":c.host,"user":"sample","password":bad});
        assert!(Config::parse(&mut v).is_err());
        assert!(v["password"].is_null());
    }
}

#[test]
fn batches_preserve_mailbox_order_and_reject_incomplete_frames() {
    let from = crypto::random::<16>();
    let to = crypto::id();
    let other = crypto::id();
    let controls = [(&to, 72), (&to, 235), (&other, 88), (&to, 92)];
    let mut q = controls
        .into_iter()
        .map(|(to, n)| Control {
            flow: None,
            to: to.clone(),
            cipher: vec![1; n],
        })
        .collect();
    let (topic, payload) = batch(&from, &mut q).unwrap();
    assert_eq!(topic, mailbox(&to));
    let (sender, items) = unpack(&payload).unwrap();
    assert_eq!(sender, crypto::b64(from));
    assert_eq!(items.iter().map(|p| p.len()).collect::<Vec<_>>(), [72, 235]);
    assert_eq!(batch(&from, &mut q).unwrap().0, mailbox(&other));
    assert_eq!(batch(&from, &mut q).unwrap().0, mailbox(&to));
    assert!(q.is_empty());
    for n in [0, 1, 17, 18, 19, 20, 21, payload.len() - 1] {
        assert!(unpack(&payload[..n]).is_none())
    }
    let mut data = payload.to_vec();
    data[17..21].fill(255);
    assert!(unpack(&data).is_none());
    assert!(unpack(&vec![1; MAX_BATCH + 1]).is_none())
}

#[test]
fn missing_emqx_fields_in_old_vault_keep_cloud_bindings() {
    let peer = json!({"id":crypto::id(),"name":"demo","fingerprint":"sample","owner":false,
        "key":crypto::Key::new(),"binding":crypto::id()});
    let mut vault = serde_json::to_value(model::Store::default()).unwrap();
    let fields = vault.as_object_mut().unwrap();
    fields.remove("emqx");
    fields.remove("domestic_only");
    vault["peers"][model::field(&peer, "id")] = peer.clone();
    let store: model::Store = serde_json::from_value(vault).unwrap();
    assert!(store.emqx.is_none() && !store.domestic_only);
    assert!(!store.peers[model::field(&peer, "id")].domestic)
}
