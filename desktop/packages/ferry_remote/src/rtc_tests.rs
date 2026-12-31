use crate::rtc::*;
use bytes::Bytes;
use tokio::{
    sync::mpsc,
    time::{timeout, Duration},
};

#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn real_data_channel_round_trip() {
    round_trip(Round::Legacy).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn data_channel_connects_with_only_trickled_candidates_in_either_direction() {
    round_trip(Round::Forward).await;
    round_trip(Round::Reverse).await;
}

fn split_sdp(sdp: String, round: Round) -> (String, Vec<String>) {
    assert!(sdp.contains("a=candidate:"), "no gathered candidates");
    if round == Round::Legacy {
        return (sdp, vec![]);
    }
    let mut initial = String::new();
    let mut later = vec![];
    for line in sdp.lines() {
        if line.starts_with("a=candidate:") {
            if line.split_ascii_whitespace().nth(1) == Some("1") {
                later.push(line[2..].to_owned());
            }
        } else if line != "a=end-of-candidates" {
            initial.push_str(line);
            initial.push_str("\r\n");
        }
    }
    assert!(!later.is_empty());
    (initial, later)
}

async fn round_trip(round: Round) {
    timeout(Duration::from_secs(25), async {
        let (tx, mut rx) = mpsc::channel(64);
        let offerer = Direct::new(None, tx.clone(), true, round, Default::default());
        let mut answerer = None;
        let mut pending = Vec::new();
        let expected = Bytes::from(vec![0xa5; MAX_FRAME - 100]);
        while let Some(n) = rx.recv().await {
            match n.event {
                Event::Sdp { offer: true, sdp } => {
                    let (initial, later) = split_sdp(sdp, round);
                    pending = later;
                    answerer = Some(Direct::new(
                        Some(initial),
                        tx.clone(),
                        true,
                        round,
                        Default::default(),
                    ))
                }
                Event::Sdp { offer: false, sdp } => {
                    let (initial, later) = split_sdp(sdp, round);
                    // Exercise both pre-answer buffering and updates after SDP.
                    for c in later {
                        offerer.candidate(&c);
                        offerer.candidate(&c);
                    }
                    tokio::task::yield_now().await;
                    offerer.answer(initial);
                    for c in pending.drain(..) {
                        answerer.as_ref().unwrap().candidate(&c);
                    }
                }
                Event::Open => {
                    let sender = if round == Round::Reverse {
                        answerer.as_ref().unwrap()
                    } else {
                        &offerer
                    };
                    if n.token == sender.token {
                        sender.data.send(expected.clone()).await.unwrap();
                    }
                }
                Event::Data(data) => {
                    assert_eq!(n.token == offerer.token, round == Round::Reverse);
                    assert_eq!(expected, data);
                    return;
                }
                Event::Closed => panic!("WebRTC closed before delivery"),
                _ => {}
            }
        }
        panic!("channel disappeared before delivery")
    })
    .await
    .expect("local WebRTC negotiation timeout");
}

#[tokio::test]
#[ignore = "requires a non-loopback interface; does not use STUN or send an offer"]
async fn host_candidates_are_gathered_without_external_services() {
    use webrtc::{api::APIBuilder, peer_connection::configuration::RTCConfiguration};
    let pc = APIBuilder::new()
        .build()
        .new_peer_connection(RTCConfiguration::default())
        .await
        .unwrap();
    let _channel = pc.create_data_channel("test", None).await.unwrap();
    let mut ready = pc.gathering_complete_promise().await;
    pc.set_local_description(pc.create_offer(None).await.unwrap())
        .await
        .unwrap();
    timeout(Duration::from_secs(6), ready.recv())
        .await
        .expect("ICE gathering timeout");
    let description = pc.local_description().await.unwrap();
    let usable = description
        .sdp
        .lines()
        .filter(|l| l.starts_with("a=candidate:") && l.contains("typ host"))
        .count();
    pc.close().await.unwrap();
    assert!(
        usable > 0,
        "No host ICE candidate was found on this machine"
    );
}
