//! An optional ICE path on the exact UDP socket which made both observations.
//! The first and reverse paths keep the library's native dual-stack gathering.
use super::{mapping::Measured, prediction, Candidates, MAX_CANDIDATES};
use std::{
    collections::HashSet,
    net::{IpAddr, Ipv4Addr},
    sync::Arc,
    time::Duration,
};
use tokio::{
    sync::oneshot,
    time::{timeout, Instant},
};
use webrtc::{
    api::setting_engine::SettingEngine,
    ice::{
        network_type::NetworkType,
        udp_mux::{UDPMux, UDPMuxDefault, UDPMuxParams},
        udp_network::UDPNetwork,
        util::local_interfaces,
    },
    ice_transport::{
        ice_candidate::RTCIceCandidate, ice_candidate_type::RTCIceCandidateType,
        ice_protocol::RTCIceProtocol,
    },
    util::vnet::net::Net,
};

const FRESH: Duration = Duration::from_secs(5);

pub(super) struct Path {
    observed: Instant,
    mux: Arc<UDPMuxDefault>,
    port: u16,
    candidates: Vec<String>,
    hint_at: Option<Instant>,
}

fn usable(ip: Ipv4Addr, local: bool) -> bool {
    if local {
        return ip.is_loopback();
    }
    let [a, b, c, _] = ip.octets();
    !ip.is_private()
        && !ip.is_loopback()
        && !ip.is_link_local()
        && !ip.is_documentation()
        && !matches!(a, 0 | 224..=255)
        && !matches!(
            (a, b, c),
            (100, 64..=127, _) | (192, 0, 0) | (198, 18..=19, _)
        )
}

impl Path {
    pub(super) async fn prepare(
        handoff: Option<(oneshot::Receiver<Measured>, bool)>,
        settings: &mut SettingEngine,
        net: Option<Arc<Net>>,
        excluded: &HashSet<IpAddr>,
        local: bool,
    ) -> Option<Self> {
        // An early invitation from the other end can race our second reply.
        // Never hold up the original path or wait for a slow STUN timeout.
        let (receiver, allow_hint) = handoff?;
        let measured = timeout(Duration::from_millis(250), receiver)
            .await
            .ok()?
            .ok()?;
        let [a, b] = measured.endpoints;
        if measured.observed.elapsed() > FRESH
            || a == b
            || [a, b].iter().any(|endpoint| {
                !matches!(endpoint.ip(), IpAddr::V4(ip) if usable(ip,local))
                    || endpoint.port() == 0
                    || excluded.contains(&endpoint.ip())
            })
        {
            return None;
        }
        let net = net.unwrap_or_else(|| Arc::new(Net::new(None)));
        let types = [NetworkType::Udp4];
        let hosts = local_interfaces(&net, &None, &None, &types, local).await;
        if !hosts
            .iter()
            .any(|ip| !excluded.contains(ip) && !ip.is_unspecified() && !ip.is_multicast())
        {
            return None;
        }
        let port = measured.socket.local_addr().ok()?.port();
        // webrtc-ice 0.14 skips reflexive gathering in muxed mode. Preserve
        // the two verified endpoints and prefer them over the optional
        // low-priority check. No interface address is guessed or exposed.
        let candidate = |endpoint: std::net::SocketAddr, priority| {
            RTCIceCandidate {
                component: 1,
                priority,
                protocol: RTCIceProtocol::Udp,
                typ: RTCIceCandidateType::Srflx,
                address: endpoint.ip().to_string(),
                port: endpoint.port(),
                related_address: Ipv4Addr::UNSPECIFIED.to_string(),
                ..Default::default()
            }
            .to_json()
            .ok()
            .map(|c| c.candidate)
        };
        let mut candidates = vec![candidate(a, 0)?, candidate(b, 0)?];
        let mut hint_at = None;
        if allow_hint {
            if let Some(expected) = prediction::confirm(&measured).await {
                // Lowest local preference and type preference. This is
                // only an ICE hypothesis, never evidence for the UI.
                if let Some(line) = candidate(expected, 255) {
                    candidates.push(line);
                    hint_at = Some(Instant::now());
                }
            }
        }
        if measured.observed.elapsed() > FRESH {
            return None;
        }
        settings.set_vnet(Some(net));
        settings.set_network_types(types.to_vec());
        let mux = UDPMuxDefault::new(UDPMuxParams::new(measured.socket));
        settings.set_udp_network(UDPNetwork::Muxed(mux.clone()));
        Some(Self {
            observed: measured.observed,
            mux,
            port,
            candidates,
            hint_at,
        })
    }

    // Called just before the answer, ready batch or a late host update.
    // A local end marker may already be queued, but must not be sent first.
    pub(super) fn extend(&self, gathered: &mut Candidates) -> &[String] {
        let hint_fresh = self
            .hint_at
            .is_some_and(|t| t.elapsed() <= prediction::FRESH);
        let candidates = if hint_fresh && gathered.seen.len() + 3 <= MAX_CANDIDATES {
            &self.candidates[..]
        } else {
            &self.candidates[..2]
        };
        if self.observed.elapsed() > FRESH
            || gathered.seen.len() + candidates.len() > MAX_CANDIDATES
            || candidates.iter().any(|c| gathered.seen.contains(c))
        {
            return &[];
        }
        let base = gathered.seen.iter().any(|candidate| {
            let mut fields = candidate.split_ascii_whitespace().skip(5);
            fields.next().and_then(|p| p.parse::<u16>().ok()) == Some(self.port)
                && fields.nth(1) == Some("host")
        });
        if !base {
            return &[];
        }
        gathered.seen.extend(candidates.iter().cloned());
        candidates
    }

    pub(super) fn publish(&self, sdp: &mut String, gathered: &mut Candidates) {
        // Ferry has a single data m-line. Leave end-of-candidates last.
        let at = sdp.find("a=end-of-candidates").unwrap_or(sdp.len());
        for line in self.extend(gathered).iter().rev() {
            sdp.insert_str(at, &format!("a={line}\r\n"));
        }
    }

    pub(super) async fn close(self) {
        // Closing a peer removes its ufrag, but not the mux reader.
        let _ = self.mux.close().await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::SocketAddr;
    use tokio::net::UdpSocket;
    use webrtc::util::vnet::interface::Interface;

    async fn measured() -> Measured {
        Measured {
            observed: Instant::now(),
            targets: [41003, 41004].map(|p| SocketAddr::from((Ipv4Addr::LOCALHOST, p))),
            endpoints: [41001, 41002].map(|p| SocketAddr::from((Ipv4Addr::LOCALHOST, p))),
            socket: UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap(),
        }
    }

    async fn prepare(sample: Measured, enabled: bool) -> Option<Path> {
        let (tx, rx) = oneshot::channel();
        assert!(tx.send(sample).is_ok());
        let net = Arc::new(Net::Ifs(if enabled {
            vec![Interface::new(
                "lo".to_owned(),
                vec!["127.0.0.1/8".parse().unwrap()],
            )]
        } else {
            Vec::new()
        }));
        Path::prepare(
            Some((rx, false)),
            &mut SettingEngine::default(),
            Some(net),
            &HashSet::new(),
            true,
        )
        .await
    }

    #[test]
    fn production_never_uses_local_or_special_reflections() {
        for ip in [
            "127.0.0.1",
            "0.0.0.0",
            "169.254.1.1",
            "10.1.1.1",
            "192.0.2.1",
            "100.64.0.1",
            "198.18.0.1",
            "224.0.0.1",
            "255.255.255.255",
        ] {
            assert!(!usable(ip.parse().unwrap(), false));
        }
    }

    #[tokio::test]
    async fn no_ipv4_base_or_stale_measurement_keeps_normal_gathering() {
        assert!(prepare(measured().await, false).await.is_none());
        let mut old = measured().await;
        old.observed -= FRESH + Duration::from_secs(1);
        assert!(prepare(old, true).await.is_none());
        let mut duplicate = measured().await;
        duplicate.endpoints[1] = duplicate.endpoints[0];
        assert!(prepare(duplicate, true).await.is_none());
        let mut untrusted = measured().await;
        untrusted.endpoints[1].set_ip(Ipv4Addr::UNSPECIFIED.into());
        assert!(prepare(untrusted, true).await.is_none());
    }

    #[tokio::test]
    async fn late_matching_host_releases_both_once_and_before_end() {
        let mut path = prepare(measured().await, true).await.unwrap();
        let mut announced = Candidates::from_sdp("");
        let candidate = |port| format!("candidate:1 1 udp 1234 127.0.0.1 {port} typ host");
        assert!(announced.insert(&candidate(if path.port == 1 { 2 } else { 1 })));
        assert!(path.extend(&mut announced).is_empty());
        assert!(announced.insert(&candidate(path.port)));
        assert_eq!(path.extend(&mut announced).len(), 2);
        assert!(path.extend(&mut announced).is_empty());
        assert!(announced.insert(""));
        let batch = announced.ready_batch();
        assert_eq!(batch.iter().filter(|c| c.contains("typ srflx")).count(), 2);
        assert_eq!(batch.last().unwrap(), "");
        path.observed -= FRESH + Duration::from_secs(1);
        let mut delayed = Candidates::from_sdp(&format!("a={}\r\n", candidate(path.port)));
        assert!(path.extend(&mut delayed).is_empty());
        path.close().await;
    }

    #[tokio::test]
    async fn a_stale_hint_or_full_candidate_budget_only_drops_the_hint() {
        let mut path = prepare(measured().await, true).await.unwrap();
        path.candidates
            .push("candidate:9 1 udp 255 127.0.0.1 41005 typ srflx".to_string());
        path.hint_at = Some(Instant::now() - prediction::FRESH - Duration::from_secs(1));
        let base = format!(
            "a=candidate:1 1 udp 100 127.0.0.1 {} typ host\r\n",
            path.port
        );
        let mut late = Candidates::from_sdp(&base);
        assert_eq!(path.extend(&mut late).len(), 2);
        let mut full = Candidates::from_sdp(&base);
        for i in 1..MAX_CANDIDATES - 2 {
            assert!(full.insert(&format!("candidate:2 1 udp 100 127.0.0.1 {i} typ host")));
        }
        path.hint_at = Some(Instant::now());
        assert_eq!(path.extend(&mut full).len(), 2);
        assert_eq!(full.seen.len(), MAX_CANDIDATES);
        assert!(path.extend(&mut full).is_empty());
        path.close().await;
    }

    #[tokio::test]
    async fn cancelled_coordinated_dial_releases_the_original_port() {
        use crate::rtc::{Direct, Event, Round};
        let (tx, mut rx) = tokio::sync::mpsc::channel(16);
        let mut primary = Direct::new(None, tx.clone(), true, Round::Forward, Arc::default());
        let (sender, receiver) = oneshot::channel();
        primary.reserve = Some(receiver);
        let alternate = primary.coordinate(None, tx, true, Arc::default(), false);
        assert!(primary.reserve.is_none());
        let value = measured().await;
        let endpoint = value.socket.local_addr().unwrap();
        assert!(sender.send(value).is_ok());
        timeout(Duration::from_secs(5), async {
            while let Some(notice) = rx.recv().await {
                if notice.token == alternate.token && matches!(notice.event, Event::Sdp { .. }) {
                    return;
                }
            }
            panic!("no coordinated offer");
        })
        .await
        .unwrap();
        assert!(UdpSocket::bind(endpoint).await.is_err());
        drop(alternate);
        timeout(Duration::from_secs(5), async {
            while UdpSocket::bind(endpoint).await.is_err() {
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
        })
        .await
        .unwrap();
    }
}
