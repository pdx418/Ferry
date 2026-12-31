//! All addresses advertised to ICE are owned by this loopback fixture.
//! A's first distinct destination gets p1. In the limited-reuse model its
//! second and later destinations share p2. In the strict model each gets
//! its own port. B has one stable port and admits only sources it contacted.
use super::{credentials_only, Direct, Event, Notice, Round, MAX_FRAME};
use bytes::Bytes;
use std::{
    collections::HashSet,
    net::{Ipv4Addr, SocketAddr},
    time::Duration,
};
use tokio::{
    net::UdpSocket,
    sync::mpsc,
    time::{sleep, timeout, Instant},
};
use webrtc::{
    ice_transport::ice_server::RTCIceServer,
    stun::{
        message::{Message, BINDING_REQUEST, BINDING_SUCCESS},
        xoraddr::XorMappedAddress,
    },
};

async fn socket() -> UdpSocket {
    UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap()
}

fn addr(socket: &UdpSocket) -> SocketAddr {
    socket.local_addr().unwrap()
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Case {
    SeparateSockets,
    SharedSocket,
    SharedAnswer,
    TwoAddresses,
    StrictMapping,
    SequenceBaseline,
    SequenceInitiator,
    SequenceResponder,
    SequenceMiss,
    SequenceReuse,
    SequenceNoise,
}

impl Case {
    fn sequence(self) -> bool {
        matches!(
            self,
            Self::SequenceBaseline
                | Self::SequenceInitiator
                | Self::SequenceResponder
                | Self::SequenceMiss
                | Self::SequenceReuse
                | Self::SequenceNoise
        )
    }

    fn permits_hint(self) -> bool {
        self.sequence() && self != Self::SequenceBaseline
    }

    fn predicts(self) -> bool {
        self.permits_hint() && self != Self::SequenceNoise
    }
}

// Reserve all six consecutive local sockets before publishing any candidate.
// The missed prediction is a dead end owned by this test, never some service.
async fn consecutive() -> [UdpSocket; 6] {
    for _ in 0..64 {
        let first = socket().await;
        let start = addr(&first).port();
        if start > u16::MAX - 5 {
            continue;
        }
        let mut sockets = vec![first];
        for n in 1..=5 {
            match UdpSocket::bind((Ipv4Addr::LOCALHOST, start + n)).await {
                Ok(s) => sockets.push(s),
                Err(_) => break,
            }
        }
        if let Ok(all) = sockets.try_into() {
            return all;
        }
    }
    panic!("fixture cannot reserve consecutive loopback sockets")
}

struct Binding {
    client: Option<SocketAddr>,
    destinations: Vec<SocketAddr>,
    ports: [UdpSocket; 3],
    attempts: usize,
}

impl Binding {
    async fn new() -> Self {
        Self {
            client: None,
            destinations: Vec::new(),
            ports: [socket().await, socket().await, socket().await],
            attempts: 0,
        }
    }

    fn port(&mut self, target: SocketAddr, case: Case) -> usize {
        if !self.destinations.contains(&target) {
            self.destinations.push(target);
        }
        let index = self.destinations.iter().position(|d| *d == target).unwrap();
        if case == Case::StrictMapping || (case.sequence() && case != Case::SequenceReuse) {
            index
        } else {
            index.min(1)
        }
    }
}

struct Nat {
    case: Case,
    stun: [UdpSocket; 2],
    bindings: [Binding; 2],
    stable: UdpSocket,
    stable_client: Option<SocketAddr>,
    observed: HashSet<SocketAddr>,
    contacted: HashSet<SocketAddr>,
    forwarded: [usize; 2],
    checks: usize,
    predicted: Option<SocketAddr>,
}

enum Target {
    Stun(usize),
    ToStable,
    ToVariable(usize, usize),
}

impl Nat {
    async fn new(case: Case) -> Self {
        let stun = [socket().await, socket().await];
        let mut bindings = [Binding::new().await, Binding::new().await];
        let mut predicted = None;
        if case == Case::TwoAddresses {
            bindings[0].ports[1] = UdpSocket::bind((Ipv4Addr::new(127, 0, 0, 2), 0))
                .await
                .unwrap();
        }
        if case.sequence() {
            let [p1, p2, p3, p4, p5, p6] = consecutive().await;
            predicted = case.predicts().then(|| addr(&p5));
            let (actual, unused) = if case == Case::SequenceMiss {
                (p6, p5)
            } else {
                (p5, p6)
            };
            // Use send order, independent of select! ordering on the two servers.
            for binding in &mut bindings {
                binding.destinations = stun.iter().map(addr).collect();
            }
            bindings[0].ports = [p1, p2, actual];
            bindings[1].ports = [p3, p4, unused];
        }
        Self {
            case,
            stun,
            bindings,
            predicted,
            checks: 0,
            stable: socket().await,
            stable_client: None,
            observed: HashSet::new(),
            contacted: HashSet::new(),
            forwarded: [0; 2],
        }
    }

    fn targets(&self) -> [SocketAddr; 2] {
        self.stun.each_ref().map(addr)
    }

    fn servers(&self) -> Vec<RTCIceServer> {
        self.targets()
            .into_iter()
            .map(|target| RTCIceServer {
                urls: vec![format!("stun:{target}")],
                ..Default::default()
            })
            .collect()
    }

    async fn mapped_peer(&mut self, incoming: Option<String>, tx: mpsc::Sender<Notice>) -> Direct {
        let local = socket().await;
        self.bindings[0].client = Some(addr(&local));
        let path = Direct::with_mapped_socket(
            incoming,
            tx,
            local,
            self.targets(),
            self.case.permits_hint() || self.case == Case::TwoAddresses,
        );
        tokio::select! {
            direct = path => direct,
            _ = self.pump() => unreachable!(),
        }
    }

    // B's private socket is reachable only through its fixed public mapping.
    fn expose_stable(&mut self, peer: &Direct, candidate: &str) {
        if !candidate.contains("typ host") {
            return;
        }
        let local = endpoint(candidate);
        if let Some(previous) = self.stable_client.replace(local) {
            assert_eq!(previous, local);
            return;
        }
        peer.candidate(&format!(
            "candidate:1 1 udp 1694498815 127.0.0.1 {} typ srflx raddr 127.0.0.1 rport {}",
            addr(&self.stable).port(),
            local.port()
        ));
        peer.candidate("");
    }

    async fn reflect(&mut self, index: usize, source: SocketAddr, data: &[u8]) {
        let verification = self.case.permits_hint() && self.bindings[0].client != Some(source);
        if verification {
            self.checks += 1;
            assert!(self.checks <= 4);
        } else if self.case != Case::SeparateSockets {
            assert_eq!(self.bindings[0].client, Some(source));
        }
        assert_eq!(
            data.len(),
            20,
            "the STUN service accepts only bare requests"
        );
        let mut request = Message::new();
        request.unmarshal_binary(data).unwrap();
        assert_eq!(request.typ, BINDING_REQUEST);
        let binding = self
            .bindings
            .iter_mut()
            .find(|b| b.client.is_none() || b.client == Some(source))
            .expect("only two ICE sockets may query the fixture");
        binding.client = Some(source);
        let server = &self.stun[index];
        let port = binding.port(addr(server), self.case);
        let mut mapped = addr(&binding.ports[port]);
        if !verification {
            self.observed.insert(mapped);
        } else if self.case == Case::SequenceNoise && self.checks == 4 {
            // A changed re-check must invalidate the observation.
            mapped = addr(&binding.ports[2]);
        }
        let mut response = Message::new();
        response
            .build(&[
                Box::new(request),
                Box::new(BINDING_SUCCESS),
                Box::new(XorMappedAddress {
                    ip: mapped.ip(),
                    port: mapped.port(),
                }),
            ])
            .unwrap();
        server.send_to(&response.raw, source).await.unwrap();
    }

    async fn pump(&mut self) {
        async fn read(socket: &UdpSocket) -> (SocketAddr, Vec<u8>) {
            let mut buf = [0; 4096];
            let (n, source) = socket.recv_from(&mut buf).await.unwrap();
            assert_eq!(source.ip(), Ipv4Addr::LOCALHOST);
            (source, buf[..n].to_vec())
        }
        loop {
            // All endpoints belong to this test. No arbitrary destinations
            // are obtained from packet contents, and no payload is changed.
            let [a, b] = &self.bindings;
            let (target, (source, data)) = tokio::select! {
                p = read(&self.stun[0]) => (Target::Stun(0), p),
                p = read(&self.stun[1]) => (Target::Stun(1), p),
                p = read(&self.stable) => (Target::ToStable, p),
                p = read(&a.ports[0]) => (Target::ToVariable(0, 0), p),
                p = read(&a.ports[1]) => (Target::ToVariable(0, 1), p),
                p = read(&a.ports[2]) => (Target::ToVariable(0, 2), p),
                p = read(&b.ports[2]) => (Target::ToVariable(1, 2), p),
                p = read(&b.ports[0]) => (Target::ToVariable(1, 0), p),
                p = read(&b.ports[1]) => (Target::ToVariable(1, 1), p),
            };
            match target {
                Target::Stun(index) => self.reflect(index, source, &data).await,
                Target::ToStable => {
                    let Some(binding) = self.bindings.iter_mut().find(|b| b.client == Some(source))
                    else {
                        continue; // Unmapped host sockets are private.
                    };
                    binding.attempts += 1;
                    let port = binding.port(addr(&self.stable), self.case);
                    let mapped = &binding.ports[port];
                    if self.contacted.contains(&addr(mapped)) {
                        mapped
                            .send_to(&data, self.stable_client.unwrap())
                            .await
                            .unwrap();
                        self.forwarded[0] += 1;
                    }
                }
                Target::ToVariable(index, port) => {
                    // The peer can start checking before its host candidate arrives.
                    if self.stable_client != Some(source) {
                        continue;
                    }
                    let binding = &mut self.bindings[index];
                    self.contacted.insert(addr(&binding.ports[port]));
                    if self.case.sequence() && index == 1 {
                        assert_eq!(self.case, Case::SequenceMiss);
                        let mut request = Message::new();
                        request.unmarshal_binary(&data).unwrap();
                        assert_eq!(request.typ, BINDING_REQUEST, "no data to a missed port");
                    }
                    if binding.attempts > 0 && port == binding.port(addr(&self.stable), self.case) {
                        self.stable
                            .send_to(&data, binding.client.unwrap())
                            .await
                            .unwrap();
                        self.forwarded[1] += 1;
                    }
                }
            }
        }
    }
}

fn endpoint(candidate: &str) -> SocketAddr {
    let mut words = candidate.split_ascii_whitespace().skip(4);
    let ip = words.next().unwrap().parse::<Ipv4Addr>().unwrap();
    assert!(ip.is_loopback());
    SocketAddr::from((ip, words.next().unwrap().parse::<u16>().unwrap()))
}

// Preserve the real answer's candidate order. Remove only the private
// host addresses that would let ICE bypass the loopback NAT.
fn mapped_answer(sdp: &str, signalled: &mut HashSet<SocketAddr>, expected: usize) -> String {
    let mut answer = String::new();
    let mut end = false;
    for line in sdp.lines() {
        if line.starts_with("a=candidate:") {
            assert!(!end, "candidate after the end marker");
            if line.contains("typ host") {
                continue;
            }
            assert!(line.contains("typ srflx"));
            assert!(signalled.insert(endpoint(line)));
        } else if line == "a=end-of-candidates" {
            assert!(!end, "duplicate end marker");
            assert_eq!(signalled.len(), expected);
            end = true;
        }
        answer.push_str(line);
        answer.push_str("\r\n");
    }
    assert!(end, "missing end marker in mapped answer");
    answer
}

async fn exercise(case: Case) {
    let mut nat = Nat::new(case).await;
    let (tx, mut rx) = mpsc::channel(64);
    let start = Instant::now();
    let mapped_answerer = matches!(case, Case::SharedAnswer | Case::SequenceResponder);
    let should_connect = matches!(
        case,
        Case::SharedSocket
            | Case::SharedAnswer
            | Case::TwoAddresses
            | Case::SequenceInitiator
            | Case::SequenceResponder
            | Case::SequenceReuse
    );
    let sender = if mapped_answerer {
        Direct::new(
            None,
            tx.clone(),
            true,
            Round::Coordinated,
            Default::default(),
        )
    } else if case == Case::SeparateSockets {
        Direct::with_servers(
            None,
            tx.clone(),
            true,
            Round::Coordinated,
            nat.servers(),
            Default::default(),
        )
    } else {
        nat.mapped_peer(None, tx.clone()).await
    };
    let mut receiver = None;
    let mut signalled = HashSet::new();
    let mut opened = false;
    let mut delivered = false;
    let expected = Bytes::from(
        (0..MAX_FRAME - 17)
            .map(|i| (i % 251) as u8)
            .collect::<Vec<_>>(),
    );
    let window = sleep(Duration::from_secs(if should_connect { 7 } else { 3 }));
    tokio::pin!(window);
    loop {
        let notice = tokio::select! {
            n = rx.recv() => n.unwrap(),
            _ = nat.pump() => unreachable!(),
            _ = &mut window => break,
        };
        match notice.event {
            Event::Sdp { offer: true, sdp } => {
                assert!(!sdp.contains("a=candidate:"));
                receiver = Some(if mapped_answerer {
                    nat.mapped_peer(Some(sdp), tx.clone()).await
                } else {
                    Direct::new(
                        Some(sdp),
                        tx.clone(),
                        true,
                        Round::Coordinated,
                        Default::default(),
                    )
                });
            }
            Event::Sdp { offer: false, sdp } if mapped_answerer => {
                let answer = mapped_answer(&sdp, &mut signalled, 2 + usize::from(case.predicts()));
                assert!(nat.observed.is_subset(&signalled));
                if let Some(port) = nat.predicted {
                    assert!(signalled.contains(&port));
                }
                sender.answer(answer);
            }
            Event::Sdp { offer: false, sdp } => {
                sender.answer(credentials_only(&sdp));
                if let Some(host) = sdp
                    .lines()
                    .find(|l| l.starts_with("a=candidate:") && l.contains("typ host"))
                {
                    nat.expose_stable(&sender, host);
                }
            }
            Event::Candidate(c) if notice.token != sender.token => {
                assert!(!mapped_answerer, "trickle after the answer's end marker");
                nat.expose_stable(&sender, &c);
            }
            Event::Candidate(_) | Event::ReadyCandidates(_) => {
                assert_eq!(notice.token, sender.token);
                let batch = match notice.event {
                    Event::Candidate(c) => vec![c],
                    Event::ReadyCandidates(batch) => batch,
                    _ => unreachable!(),
                };
                for c in batch {
                    if mapped_answerer {
                        nat.expose_stable(receiver.as_ref().unwrap(), &c);
                        continue;
                    }
                    if c.contains("typ srflx") {
                        let mapped = endpoint(&c);
                        if !nat.observed.contains(&mapped) {
                            assert_eq!(Some(mapped), nat.predicted);
                            assert_eq!(c.split_ascii_whitespace().nth(3), Some("255"));
                        }
                        signalled.insert(mapped);
                    } else if !c.is_empty() {
                        continue;
                    }
                    receiver.as_ref().unwrap().candidate(&c);
                }
            }
            Event::Open => {
                opened = true;
                if notice.token == sender.token {
                    sender.data.send(expected.clone()).await.unwrap();
                }
            }
            Event::Data(data) => {
                assert_eq!(notice.token, receiver.as_ref().unwrap().token);
                assert!(
                    data == expected,
                    "data channel changed the generated payload"
                );
                delivered = true;
                break;
            }
            _ => panic!("unexpected event before the end of the simulated dial"),
        }
    }
    eprintln!(
        "{case:?} delivered={delivered} elapsed={:?}",
        start.elapsed()
    );
    assert_eq!(nat.observed.len(), 2);
    let mut expected_endpoints = nat.observed.clone();
    expected_endpoints.extend(nat.predicted);
    assert_eq!(signalled, expected_endpoints);
    assert_eq!(nat.contacted, signalled);
    assert_eq!(nat.checks, if case.permits_hint() { 4 } else { 0 });
    let active: Vec<_> = nat
        .bindings
        .iter()
        .take(if case.sequence() { 1 } else { 2 })
        .filter(|b| b.client.is_some())
        .collect();
    for target in nat.targets() {
        assert!(active.iter().any(|b| b.destinations.contains(&target)));
    }
    assert_eq!(
        active.len(),
        if case == Case::SeparateSockets { 2 } else { 1 }
    );
    assert!(active.iter().all(|b| b.attempts > 0));
    assert_eq!(opened, should_connect);
    assert_eq!(delivered, opened);
    if delivered {
        assert!(nat.forwarded.iter().all(|&n| n > 0));
    } else {
        assert_eq!(nat.forwarded, [0, 0]);
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn separate_stun_sockets_miss_the_second_mapping() {
    timeout(Duration::from_secs(10), exercise(Case::SeparateSockets))
        .await
        .unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn same_socket_second_mapping_reaches_a_port_filtered_peer() {
    timeout(Duration::from_secs(12), exercise(Case::SharedSocket))
        .await
        .unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn shared_socket_answer_advertises_both_mappings_before_end_and_delivers() {
    timeout(Duration::from_secs(12), exercise(Case::SharedAnswer))
        .await
        .unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn strict_per_destination_mapping_remains_unreachable() {
    timeout(Duration::from_secs(10), exercise(Case::StrictMapping))
        .await
        .unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn sequential_control_without_negotiation_stays_blocked() {
    exercise(Case::SequenceBaseline).await;
}
#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn sequential_allocation_with_a_strict_peer_works_in_either_role() {
    exercise(Case::SequenceInitiator).await;
    exercise(Case::SequenceResponder).await;
}
#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn changed_observation_or_unexpected_destination_cannot_deliver() {
    exercise(Case::SequenceNoise).await;
    exercise(Case::SequenceMiss).await;
}
#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn low_priority_hint_preserves_the_two_measured_paths() {
    exercise(Case::SequenceReuse).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn two_repeatable_egresses_reuse_the_actual_socket_without_prediction() {
    exercise(Case::TwoAddresses).await;
}
