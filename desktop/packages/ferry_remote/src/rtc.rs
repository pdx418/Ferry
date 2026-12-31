//! One ordered, reliable WebRTC data channel per active transfer. Signaling is always sealed.
mod mapped;
mod mapping;
#[cfg(test)]
mod nat_test;
mod prediction;
pub use mapping::Mapping;

use crate::crypto;
use bytes::Bytes;
use std::{collections::HashSet, net::IpAddr, sync::Arc, time::Duration};
use tokio::{
    sync::{mpsc, oneshot},
    time::{sleep, timeout},
};
use tokio_util::sync::CancellationToken;
use webrtc::{
    api::{setting_engine::SettingEngine, APIBuilder},
    data_channel::{data_channel_message::DataChannelMessage, RTCDataChannel},
    ice_transport::{
        ice_candidate::RTCIceCandidateInit, ice_connection_state::RTCIceConnectionState,
        ice_server::RTCIceServer,
    },
    peer_connection::{
        configuration::RTCConfiguration, peer_connection_state::RTCPeerConnectionState,
        sdp::session_description::RTCSessionDescription, RTCPeerConnection,
    },
};
const DATA_LABEL: &str = "ferry";
// STUN is used only to discover possible direct routes. No file or
// signalling traffic is sent to these addresses.
const STUN_URLS: [&str; 2] = [
    "stun:stun.cloudflare.com:3478",
    "stun:stun.relay.metered.ca:80",
];

fn ice_servers(local: bool) -> Vec<RTCIceServer> {
    if local {
        return Vec::new();
    }
    STUN_URLS
        .iter()
        .map(|url| RTCIceServer {
            urls: vec![url.to_string()],
            ..Default::default()
        })
        .collect()
}
pub const MAX_FRAME: usize = 16 * 1024;
// A new peer can start checking addresses immediately. A legacy peer (including
// the web receiver) gets a single description after the library's 5 s STUN wait.
const FIRST_BATCH: Duration = Duration::from_millis(180);
const LEGACY_GATHER: Duration = Duration::from_millis(5500);
pub(crate) const MAX_CANDIDATES: usize = 64;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Round {
    Legacy,
    Forward,
    Refresh,
    Coordinated,
    Reverse,
}

impl Round {
    pub fn is_forward(self) -> bool {
        matches!(self, Self::Forward | Self::Refresh | Self::Coordinated)
    }
}

pub enum Event {
    Sdp { offer: bool, sdp: String },
    Candidate(String),
    ReadyCandidates(Vec<String>),
    Mapping(Mapping),
    Coordinate { early: bool },
    RefreshNeeded,
    Open,
    Data(Bytes),
    Closed,
}
pub struct Notice {
    pub token: String,
    pub event: Event,
}
#[derive(Clone)]
struct Observer {
    tx: mpsc::Sender<Notice>,
    token: String,
}
impl Observer {
    async fn emit(&self, event: Event) {
        let _ = self
            .tx
            .send(Notice {
                token: self.token.clone(),
                event,
            })
            .await;
    }
}
pub struct Direct {
    pub token: String,
    pub data: mpsc::Sender<Bytes>,
    answer: mpsc::Sender<String>,
    candidates: mpsc::Sender<String>,
    stop: CancellationToken,
    reserve: Option<oneshot::Receiver<mapping::Measured>>,
}
impl Direct {
    pub fn new(
        incoming: Option<String>,
        tx: mpsc::Sender<Notice>,
        local: bool,
        round: Round,
        excluded: Arc<HashSet<IpAddr>>,
    ) -> Self {
        Self::with_servers(incoming, tx, local, round, ice_servers(local), excluded)
    }
    fn with_servers(
        incoming: Option<String>,
        tx: mpsc::Sender<Notice>,
        local: bool,
        round: Round,
        servers: Vec<RTCIceServer>,
        excluded: Arc<HashSet<IpAddr>>,
    ) -> Self {
        Self::with_path(incoming, tx, local, round, servers, excluded, None)
    }

    pub(super) fn coordinate(
        &mut self,
        incoming: Option<String>,
        tx: mpsc::Sender<Notice>,
        local: bool,
        excluded: Arc<HashSet<IpAddr>>,
        allow_hint: bool,
    ) -> Self {
        Self::with_path(
            incoming,
            tx,
            local,
            Round::Coordinated,
            ice_servers(local),
            excluded,
            self.reserve.take().map(|r| (r, allow_hint)),
        )
    }

    pub(super) fn release_reserve(&mut self) {
        self.reserve = None;
    }

    #[cfg(test)]
    async fn with_mapped_socket(
        incoming: Option<String>,
        tx: mpsc::Sender<Notice>,
        socket: tokio::net::UdpSocket,
        targets: [std::net::SocketAddr; 2],
        allow_hint: bool,
    ) -> Self {
        let (result, measured) = mapping::measure_on(
            socket,
            targets,
            tokio::time::Instant::now() + Duration::from_secs(3),
        )
        .await;
        assert!(matches!(
            result,
            Mapping::PortChanged | Mapping::AddressChanged
        ));
        let (handoff, reserve) = oneshot::channel();
        assert!(handoff.send(measured.unwrap()).is_ok());
        Self::with_path(
            incoming,
            tx,
            true,
            Round::Coordinated,
            Vec::new(),
            Arc::default(),
            Some((reserve, allow_hint)),
        )
    }

    fn with_path(
        incoming: Option<String>,
        tx: mpsc::Sender<Notice>,
        local: bool,
        round: Round,
        mut servers: Vec<RTCIceServer>,
        excluded: Arc<HashSet<IpAddr>>,
        prepared: Option<(oneshot::Receiver<mapping::Measured>, bool)>,
    ) -> Self {
        let (handoff, reserve) = if round == Round::Forward && !local {
            let (tx, rx) = oneshot::channel();
            (Some(tx), Some(rx))
        } else {
            (None, None)
        };
        let token = crypto::id();
        let notify = Observer {
            token: token.clone(),
            tx,
        };
        let (data, rx) = mpsc::channel(80);
        let (answer, answers) = mpsc::channel(1);
        let (candidates, remote) = mpsc::channel(MAX_CANDIDATES + 1);
        let stop = CancellationToken::new();
        let done = stop.clone();
        tokio::spawn(async move {
            let mut settings = SettingEngine::default();
            settings.set_include_loopback_candidate(local);
            let net = if local {
                use webrtc::util::vnet::{interface::Interface, net::Net};
                settings.set_network_types(vec![webrtc::ice::network_type::NetworkType::Udp4]);
                // The integration harness uses real sockets but must never probe the user's network.
                Some(Arc::new(Net::Ifs(vec![Interface::new(
                    "lo".to_owned(),
                    vec!["127.0.0.1/8".parse().unwrap()],
                )])))
            } else {
                None
            };
            settings.set_vnet(net.clone());
            let mapped = tokio::select! {
                _ = done.cancelled() => return,
                mapped = mapped::Path::prepare(prepared,&mut settings,net,&excluded,local) => mapped,
            };
            if mapped.is_some() {
                servers.clear();
            }
            // The Windows ICE backend has empty interface names. Filter
            // addresses before binding host sockets, never the STUN sockets.
            settings.set_ip_filter(Box::new(move |ip| !excluded.contains(&ip)));
            settings.set_ice_timeouts(
                Some(Duration::from_secs(5)),
                Some(Duration::from_secs(10)),
                Some(Duration::from_secs(2)),
            );
            let api = APIBuilder::new().with_setting_engine(settings).build();
            let config = RTCConfiguration {
                ice_servers: servers,
                ..Default::default()
            };
            if let Ok(pc) = api.new_peer_connection(config).await {
                tokio::select! {
                  _=done.cancelled()=>(),
                  _res=run(&pc,incoming,notify.clone(),Inputs { answers, remote, data: rx, handoff },round,mapped.as_ref())=>{
                      notify.emit(Event::Closed).await
                  },
                }
                let _ = timeout(Duration::from_secs(4), pc.close()).await;
            } else {
                notify.emit(Event::Closed).await
            }
            if let Some(path) = mapped {
                path.close().await;
            }
        });
        Self {
            token,
            data,
            answer,
            candidates,
            stop,
            reserve,
        }
    }
    pub fn answer(&self, sdp: String) {
        let _ = self.answer.try_send(sdp);
    }
    pub fn candidate(&self, candidate: &str) {
        if valid_candidate(candidate) {
            let _ = self.candidates.try_send(candidate.to_owned());
        }
    }
}

// Ferry only offers numeric UDP endpoints for the data channel. An empty
// update is the end-of-candidates marker. Never forward arbitrary SDP lines.
fn valid_candidate(line: &str) -> bool {
    if line.is_empty() {
        return true;
    }
    if line.len() > 512
        || !line.starts_with("candidate:")
        || line.bytes().any(|b| b.is_ascii_control())
    {
        return false;
    }
    let mut words = line.split_ascii_whitespace().skip(1);
    words.next() == Some("1")
        && words.next().is_some_and(|w| w.eq_ignore_ascii_case("udp"))
        && words.next().is_some_and(|w| w.parse::<u32>().is_ok())
        && words
            .next()
            .is_some_and(|w| w.parse::<std::net::IpAddr>().is_ok())
        && words
            .next()
            .is_some_and(|w| w.parse::<u16>().is_ok_and(|p| p != 0))
        && words.next() == Some("typ")
        && matches!(words.next(), Some("host" | "srflx"))
}

/// Hide callbacks for candidates already carried in the initial SDP and
/// ignore repeats, including updates after the end marker.
struct Candidates {
    seen: HashSet<String>,
    complete: bool,
}
impl Candidates {
    fn from_sdp(sdp: &str) -> Self {
        Self {
            seen: sdp
                .lines()
                .filter_map(|line| line.strip_prefix("a="))
                .filter(|line| line.starts_with("candidate:") && valid_candidate(line))
                .map(str::to_owned)
                .collect(),
            complete: sdp.lines().any(|line| line == "a=end-of-candidates"),
        }
    }
    fn ready_batch(&self) -> Vec<String> {
        let mut batch = self
            .seen
            .iter()
            .take(MAX_CANDIDATES)
            .cloned()
            .collect::<Vec<_>>();
        if self.complete {
            batch.push(String::new());
        }
        batch
    }

    fn insert(&mut self, candidate: &str) -> bool {
        if self.complete {
            return false;
        }
        if candidate.is_empty() {
            self.complete = true;
            return true;
        }
        self.seen.len() < MAX_CANDIDATES
            && valid_candidate(candidate)
            && self.seen.insert(candidate.to_owned())
    }
}
// On the optional second path, offer the credentials first. The answer
// proves the other ICE agent is ready. Until then neither side has any
// remote candidates to check. Keep the primary path completely independent.
fn credentials_only(sdp: &str) -> String {
    sdp.lines()
        .filter(|l| !l.starts_with("a=candidate:") && *l != "a=end-of-candidates")
        .map(|l| format!("{l}\r\n"))
        .collect()
}

impl Drop for Direct {
    fn drop(&mut self) {
        self.stop.cancel()
    }
}
fn listen(channel: &Arc<RTCDataChannel>, notify: Observer, receiver: bool) {
    let n = notify.clone();
    channel.on_open(Box::new(move || {
        Box::pin(async move { n.emit(Event::Open).await })
    }));
    let n = notify.clone();
    channel.on_close(Box::new(move || {
        let n = n.clone();
        Box::pin(async move { n.emit(Event::Closed).await })
    }));
    if receiver {
        channel.on_message(Box::new(move |message: DataChannelMessage| {
            let n = notify.clone();
            Box::pin(async move {
                if message.data.len() <= MAX_FRAME && !message.is_string {
                    n.emit(Event::Data(message.data)).await
                }
            })
        }));
    }
}
struct Inputs {
    answers: mpsc::Receiver<String>,
    remote: mpsc::Receiver<String>,
    data: mpsc::Receiver<Bytes>,
    handoff: Option<oneshot::Sender<mapping::Measured>>,
}
async fn run(
    pc: &RTCPeerConnection,
    incoming: Option<String>,
    notify: Observer,
    Inputs {
        mut answers,
        mut remote,
        mut data,
        mut handoff,
    }: Inputs,
    round: Round,
    mapped: Option<&mapped::Path>,
) -> webrtc::error::Result<()> {
    let n = notify.clone();
    let connected = CancellationToken::new();
    let established = connected.clone();
    pc.on_peer_connection_state_change(Box::new(move |s| {
        if s == RTCPeerConnectionState::Connected {
            established.cancel();
        }
        let n = n.clone();
        Box::pin(async move {
            if matches!(
                s,
                RTCPeerConnectionState::Failed
                    | RTCPeerConnectionState::Disconnected
                    | RTCPeerConnectionState::Closed
            ) {
                n.emit(Event::Closed).await
            }
        })
    }));
    // The second attempt swaps ICE roles, never the direction of file data.
    let offerer = incoming.is_none();
    let sending = offerer != (round == Round::Reverse);
    let mut received = incoming.as_deref().map(Candidates::from_sdp);
    let (channels, mut channels_rx) = mpsc::channel(1);
    let local = if let Some(offer) = incoming {
        let n = notify.clone();
        pc.on_data_channel(Box::new(move |channel| {
            let notify = n.clone();
            let channels = channels.clone();
            Box::pin(async move {
                if channel.label() == DATA_LABEL {
                    if let Ok(slot) = channels.try_reserve() {
                        listen(&channel, notify, !sending);
                        slot.send(channel);
                        return;
                    }
                }
                let _ = channel.close().await;
            })
        }));
        pc.set_remote_description(RTCSessionDescription::offer(offer)?)
            .await?;
        pc.create_answer(None).await?
    } else {
        let dc = pc.create_data_channel(DATA_LABEL, None).await?;
        listen(&dc, notify.clone(), !sending);
        let _ = channels.try_send(dc);
        pc.create_offer(None).await?
    };
    let (updates, mut late) = mpsc::channel(MAX_CANDIDATES + 1);
    let incremental = round != Round::Legacy;
    if incremental {
        pc.on_ice_candidate(Box::new(move |candidate| {
            let updates = updates.clone();
            Box::pin(async move {
                let line = match candidate {
                    Some(c) => match c.to_json() {
                        Ok(init) => init.candidate,
                        Err(_) => return,
                    },
                    None => String::new(),
                };
                let _ = updates.send(line).await;
            })
        }));
    }
    // Give slow STUN replies (5 s) and their checks time to finish. This
    // timer never changes the sender's original ten-second deadline.
    let refresh = sleep(Duration::from_millis(6500));
    tokio::pin!(refresh);
    let mut can_refresh = offerer && round == Round::Forward;
    let mut last_address = tokio::time::Instant::now();
    let mut gathering = pc.gathering_complete_promise().await;
    pc.set_local_description(local).await?;
    let wait = if incremental {
        FIRST_BATCH
    } else {
        LEGACY_GATHER
    };
    let _ = timeout(wait, gathering.recv()).await;
    let Some(mut description) = pc.local_description().await else {
        return Ok(());
    };
    let mut announced = Candidates::from_sdp(&description.sdp);
    let coordinated = round == Round::Coordinated && offerer;
    if let Some(path) = mapped.filter(|_| !coordinated) {
        path.publish(&mut description.sdp, &mut announced);
    }
    let sent = tokio::time::Instant::now();
    notify
        .emit(Event::Sdp {
            offer: offerer,
            sdp: if coordinated {
                credentials_only(&description.sdp)
            } else {
                description.sdp
            },
        })
        .await;
    // Poll in the same session as the first dial. Dropping or replacing
    // that dial also cancels the diagnostic, without delaying ICE.
    let mut probing = handoff.is_some();
    let probe = async {
        sleep(Duration::from_millis(1200)).await;
        if matches!(
            pc.ice_connection_state(),
            RTCIceConnectionState::New | RTCIceConnectionState::Checking
        ) {
            tokio::select! {
                _ = connected.cancelled() => None,
                result = mapping::measure() => Some(result),
            }
        } else {
            None
        }
    };
    tokio::pin!(probe);
    let mut early = round == Round::Forward;
    let mut normal = early && offerer;
    let mut channel: Option<Arc<RTCDataChannel>> = None;
    loop {
        tokio::select! {
            result = &mut probe, if probing => {
                probing = false;
                let sender = handoff.take();
                if let Some((result, measured)) = result {
                    if let (Some(tx),Some(socket)) = (sender,measured) {
                        let _ = tx.send(socket);
                    }
                    notify.emit(Event::Mapping(result)).await;
                    if result.varies() && !early && sent.elapsed() < Duration::from_millis(3500) {
                        // A slow DNS/STUN response can miss the first window.
                        // Re-evaluate readiness once without postponing checks.
                        early = true;
                    }
                }
            }
            // Never race an established ICE pair. A variable mapping can
            // request the earlier rendezvous from either end, while delayed
            // STUN replies are still eligible to win on the first path.
            _ = tokio::time::sleep_until(sent + Duration::from_millis(if early { 1800 } else { 3500 })), if early || normal => {
                let fast = early;
                if fast { early = false; } else { normal = false; }
                if !announced.seen.is_empty() && received.as_ref().is_some_and(|r| !r.seen.is_empty())
                    && last_address.elapsed() >= Duration::from_millis(500)
                    && pc.ice_connection_state() == RTCIceConnectionState::Checking
                {
                    notify.emit(Event::Coordinate { early: fast }).await;
                }
            }
            _ = &mut refresh, if can_refresh => {
                can_refresh = false;
                if announced.complete && received.as_ref().is_some_and(|r| r.complete)
                    && last_address.elapsed() >= Duration::from_millis(1500)
                    && pc.ice_connection_state() == RTCIceConnectionState::Checking
                {
                    notify.emit(Event::RefreshNeeded).await;
                }
            }
            Some(answer) = answers.recv(), if received.is_none() => {
                let initial = Candidates::from_sdp(&answer);
                let description = RTCSessionDescription::answer(answer)?;
                if coordinated {
                    // Release only what ICE actually gathered, then allow
                    // roughly one signalling hop before starting our checks.
                    // Bound the estimate because it includes gathering time.
                    let hop = (sent.elapsed() / 2).min(Duration::from_millis(180));
                    // A server-reflexive candidate may have arrived while
                    // waiting for the answer. Release the entire ready set in
                    // one control frame, including at most one end marker.
                    while let Ok(c) = late.try_recv() {
                        announced.insert(&c);
                    }
                    if let Some(path) = mapped {
                        path.extend(&mut announced);
                    }
                    let batch = announced.ready_batch();
                    if !batch.is_empty() {
                        notify.emit(Event::ReadyCandidates(batch)).await;
                    }
                    sleep(hop).await;
                }
                pc.set_remote_description(description).await?;
                last_address = tokio::time::Instant::now();
                received = Some(initial);
            }
            Some(c) = late.recv(), if incremental && !announced.complete && (!coordinated || received.is_some()) => {
                if announced.insert(&c) {
                    if !c.is_empty() {
                        last_address = tokio::time::Instant::now();
                    }
                    notify.emit(Event::Candidate(c)).await;
                    if let Some(path) = mapped.filter(|_| !announced.complete) {
                        for extra in path.extend(&mut announced) {
                            notify.emit(Event::Candidate(extra.clone())).await;
                        }
                    }
                }
            }
            // An update can arrive while the answer is being processed. Keep it
            // in the bounded queue until set_remote_description has succeeded.
            Some(c) = remote.recv(), if incremental && received.is_some() => {
                if received.as_mut().is_some_and(|list| list.insert(&c)) {
                    if !c.is_empty() {
                        last_address = tokio::time::Instant::now();
                    }
                    let _ = pc.add_ice_candidate(RTCIceCandidateInit {
                        candidate: c,
                        ..Default::default()
                    }).await;
                }
            }
            Some(dc) = channels_rx.recv(), if channel.is_none() => {
                channels_rx.close();
                channel = Some(dc);
            }
            next = data.recv(), if !sending || channel.is_some() => {
                let Some(bytes) = next else { return Ok(()) };
                if let Some(dc) = channel.as_ref().filter(|_| sending) {
                    while dc.buffered_amount().await > 512 * 1024 {
                        sleep(Duration::from_millis(4)).await
                    }
                    dc.send(&bytes).await?;
                }
            }
            else => return Ok(()),
        }
    }
}

#[test]
fn address_discovery_uses_independent_stun_services_and_never_runs_in_local_tests() {
    assert!(ice_servers(true).is_empty());
    let servers = ice_servers(false);
    assert_eq!(servers.len(), 2);
    assert_ne!(servers[0].urls, servers[1].urls);
    let web = include_str!("../cloud/receiver.mjs");
    for server in servers {
        assert!(server.urls[0].starts_with("stun:"));
        assert!(web.contains(&server.urls[0]));
    }
}

#[test]
fn candidate_updates_are_bounded_and_do_not_replay_sdp() {
    let host = "candidate:1 1 udp 42 192.0.2.1 1234 typ host";
    let public = "candidate:2 1 udp 31 2001:db8::1 1234 typ srflx raddr :: rport 4567";
    let mut batch = Candidates::from_sdp(&format!("a={host}\r\n"));
    assert!(!batch.insert(host));
    assert!(batch.insert(public));
    assert!(!batch.insert(public));
    assert!(!batch.insert(&format!("{host}\r\na={public}")));
    assert!(!batch.insert("candidate:3 1 UDP 1 192.0.2.2 1111 typ relay"));
    assert!(!batch.insert("candidate:4 1 UDP 1 invalid 1111 typ host"));
    assert!(batch.insert(""));
    assert!(!batch.insert(""));
    assert!(!batch.insert("candidate:5 1 UDP 1 192.0.2.3 1111 typ host"));
    let mut batch = Candidates::from_sdp("");
    for i in 0..=MAX_CANDIDATES {
        assert_eq!(
            batch.insert(&format!(
                "candidate:1 1 udp 1 192.0.2.1 {} typ host",
                1000 + i
            )),
            i < MAX_CANDIDATES
        );
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn delayed_stun_reply_after_old_cutoff_is_signalled_once() {
    use tokio::net::UdpSocket;
    use webrtc::stun::{
        message::{Message, BINDING_SUCCESS},
        xoraddr::XorMappedAddress,
    };

    let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let server = RTCIceServer {
        urls: vec![format!("stun:{}", socket.local_addr().unwrap())],
        ..Default::default()
    };
    let (tx, mut events) = mpsc::channel(16);
    let _client =
        Direct::with_servers(None, tx, true, Round::Forward, vec![server], Arc::default());
    timeout(Duration::from_secs(9), async {
        let mut buf = [0u8; 2048];
        let (n, remote) = socket.recv_from(&mut buf).await.unwrap();
        let mut request = Message::new();
        request.unmarshal_binary(&buf[..n]).unwrap();
        let mut reply = Message::new();
        reply.build(&[Box::new(request), Box::new(BINDING_SUCCESS),
            Box::new(XorMappedAddress {ip:remote.ip(), port:remote.port()})]).unwrap();
        let send_at = tokio::time::Instant::now() + Duration::from_millis(4200);
        let first = timeout(Duration::from_secs(2), events.recv()).await.unwrap().unwrap();
        assert!(matches!(first.event, Event::Sdp{offer:true,sdp} if sdp.contains("typ host") && !sdp.contains("typ srflx")));
        tokio::time::sleep_until(send_at).await;
        socket.send_to(&reply.raw, remote).await.unwrap();
        let update = events.recv().await.unwrap();
        assert!(matches!(update.event, Event::Candidate(s) if s.contains("typ srflx")));
        assert!(matches!(events.recv().await.unwrap().event, Event::Candidate(s) if s.is_empty()));
    }).await.expect("delayed loopback STUN binding");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn excluded_host_never_enters_sdp_or_trickle_but_reflexive_still_works() {
    use tokio::net::UdpSocket;
    use webrtc::stun::{
        message::{Message, BINDING_SUCCESS},
        xoraddr::XorMappedAddress,
    };
    let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let server = RTCIceServer {
        urls: vec![format!("stun:{}", socket.local_addr().unwrap())],
        ..Default::default()
    };
    let (tx, mut events) = mpsc::channel(16);
    let exclude = Arc::new(HashSet::from(["127.0.0.1".parse().unwrap()]));
    let _client = Direct::with_servers(None, tx, true, Round::Forward, vec![server], exclude);
    timeout(Duration::from_secs(6), async {
        let mut buf = [0u8; 2048];
        let (n, remote) = socket.recv_from(&mut buf).await.unwrap();
        let mut request = Message::new();
        request.unmarshal_binary(&buf[..n]).unwrap();
        let mut reply = Message::new();
        reply
            .build(&[
                Box::new(request),
                Box::new(BINDING_SUCCESS),
                Box::new(XorMappedAddress {
                    ip: "192.0.2.50".parse().unwrap(),
                    port: 40001,
                }),
            ])
            .unwrap();
        socket.send_to(&reply.raw, remote).await.unwrap();
        let mut reflexive = false;
        loop {
            let candidate = match events.recv().await.unwrap().event {
                Event::Sdp { sdp, .. } => sdp,
                Event::Candidate(candidate) if candidate.is_empty() => break,
                Event::Candidate(candidate) => candidate,
                _ => panic!("unexpected event while gathering"),
            };
            assert!(!candidate.contains("typ host"));
            reflexive |= candidate.contains("192.0.2.50 40001 typ srflx");
            if candidate.contains("a=end-of-candidates") {
                break;
            }
        }
        assert!(reflexive);
    })
    .await
    .unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn coordinated_dial_holds_even_late_stun_until_peer_is_ready() {
    use tokio::net::UdpSocket;
    use webrtc::stun::{
        message::{Message, BINDING_SUCCESS},
        xoraddr::XorMappedAddress,
    };
    let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let server = RTCIceServer {
        urls: vec![format!("stun:{}", socket.local_addr().unwrap())],
        ..Default::default()
    };
    let (tx, mut rx) = mpsc::channel(64);
    let offerer = Direct::with_servers(
        None,
        tx.clone(),
        true,
        Round::Coordinated,
        vec![server],
        Arc::default(),
    );
    timeout(Duration::from_secs(8), async {
        let mut buf = [0u8; 2048];
        let (n, remote) = socket.recv_from(&mut buf).await.unwrap();
        let mut request = Message::new();
        request.unmarshal_binary(&buf[..n]).unwrap();
        let Event::Sdp { offer: true, sdp } = rx.recv().await.unwrap().event else {
            panic!("missing offer")
        };
        assert!(
            sdp.contains("a=ice-ufrag:")
                && !sdp.contains("a=candidate:")
                && !sdp.contains("a=end-of-candidates")
        );
        assert!(sdp.ends_with("\r\n") && !sdp.replace("\r\n", "").contains('\n'));
        let mut reply = Message::new();
        reply
            .build(&[
                Box::new(request),
                Box::new(BINDING_SUCCESS),
                Box::new(XorMappedAddress {
                    ip: remote.ip(),
                    port: remote.port(),
                }),
            ])
            .unwrap();
        socket.send_to(&reply.raw, remote).await.unwrap();
        assert!(timeout(Duration::from_millis(250), rx.recv())
            .await
            .is_err());
        let answerer = Direct::new(Some(sdp), tx, true, Round::Coordinated, Arc::default());
        let mut released = false;
        while let Some(n) = rx.recv().await {
            match n.event {
                Event::Sdp { offer: false, sdp } => offerer.answer(sdp),
                Event::ReadyCandidates(batch) => {
                    assert_eq!(n.token, offerer.token);
                    assert!(!released);
                    released = true;
                    assert!(batch.iter().any(|c| c.contains("typ host")));
                    assert!(batch.iter().any(|c| c.contains("typ srflx")));
                    assert_eq!(batch.last().unwrap(), "");
                    assert_eq!(batch.iter().collect::<HashSet<_>>().len(), batch.len());
                    for c in batch {
                        answerer.candidate(&c);
                    }
                }
                Event::Candidate(c) if n.token == answerer.token => offerer.candidate(&c),
                Event::Open if n.token == offerer.token => {
                    assert!(released);
                    offerer
                        .data
                        .send(Bytes::from_static(b"proof"))
                        .await
                        .unwrap();
                }
                Event::Data(bytes) => {
                    assert_eq!(n.token, answerer.token);
                    assert_eq!(bytes, b"proof"[..]);
                    return;
                }
                Event::Open => {}
                _ => panic!("unexpected extra candidate or closed path"),
            }
        }
        panic!("no delivery")
    })
    .await
    .unwrap();
}
