mod reuse;
use super::*;
use crate::model::Phase::*;
use crate::rtc::Round;
pub(super) use reuse::Idle;
use reuse::Reuse;

const RELAY_CHUNK: usize = 256 * 1024;
const DIRECT_CHUNK: usize = rtc::MAX_FRAME - 96;
const WINDOW: u64 = 4 * 1024 * 1024;
const ACK_STEP: u64 = 256 * 1024;
const FIRST_DIAL: Duration = Duration::from_secs(10);
const DIAL_TIMEOUT: Duration = Duration::from_secs(13);

fn ice_message(tag: &str) -> bool {
    matches!(tag, "offer" | "answer" | "ice" | "retryIce" | "redial")
}

#[derive(PartialEq, Eq, Clone, Copy)]
pub(super) enum Transport {
    Dial,
    Direct,
    Relay,
}
impl Transport {
    fn name(self) -> &'static str {
        match self {
            Self::Dial => "",
            Self::Direct => "direct",
            Self::Relay => "relay",
        }
    }
}
pub(super) struct Flow {
    pub(super) peer: String,
    pub(super) session: String,
    pub(super) web: bool,
    pub(super) transport: Transport,
    pub(super) source: Option<files::Source>,
    pub(super) sink: Option<files::Sink>,
    pub(super) acked: u64,
    pub(super) paused: bool,
    pub(super) updated: Instant,
    pub(super) end_sent: bool,
    receipt_probed: bool,
    pub(super) debited: bool,
    accepts_relay: bool,
    queued_mqtt: Arc<()>,
    pub(super) round: Round,
    rtc: Option<rtc::Direct>,
    peer_refresh: bool,
    pub(super) adaptive: bool,
    pub(super) one_port: bool,
    alternate: Option<rtc::Direct>,
    tried_alternate: bool,
    reuse: Reuse,
    cacheable: bool,
    mapping: Option<rtc::Mapping>,
    last_ack: Instant,
    measured: (Instant, u64),
}
impl Flow {
    pub(super) fn sender(
        peer: &str,
        session: &str,
        web: bool,
        source: files::Source,
        accepts_relay: bool,
    ) -> Self {
        let mut f = Self::new(peer, session, source.pos);
        f.web = web;
        f.accepts_relay = accepts_relay;
        f.source = Some(source);
        f
    }
    pub(super) fn receiver(peer: &str, session: &str, sink: files::Sink) -> Self {
        let mut f = Self::new(peer, session, sink.pos);
        f.sink = Some(sink);
        f
    }
    fn new(peer: &str, session: &str, offset: u64) -> Self {
        Self {
            peer: peer.into(),
            session: session.into(),
            transport: Transport::Dial,
            rtc: None,
            peer_refresh: false,
            adaptive: false,
            one_port: false,
            alternate: None,
            tried_alternate: false,
            reuse: Reuse::None,
            cacheable: true,
            mapping: None,
            round: Round::Legacy,
            source: None,
            sink: None,
            acked: offset,
            web: false,
            paused: false,
            updated: Instant::now(),
            accepts_relay: false,
            queued_mqtt: Arc::new(()),
            last_ack: Instant::now(),
            measured: (Instant::now(), offset),
            end_sent: false,
            receipt_probed: false,
            debited: false,
        }
    }
    fn path(&self, token: &str) -> Option<Round> {
        if self.rtc.as_ref().is_some_and(|r| r.token == token) {
            Some(self.round)
        } else if self.alternate.as_ref().is_some_and(|r| r.token == token) {
            Some(Round::Coordinated)
        } else {
            None
        }
    }

    // Only the sender chooses. The receiver must see its sealed route or
    // authenticate a frame for this exact session before dropping a path.
    fn choose(&mut self, round: Round) -> bool {
        if self.transport != Transport::Dial
            || matches!(self.reuse, Reuse::Waiting | Reuse::Probing(_))
        {
            return false;
        }
        if round == Round::Coordinated && self.round == Round::Forward {
            let Some(winner) = self.alternate.take() else {
                return false;
            };
            self.rtc = Some(winner);
            self.round = round;
        } else if round != self.round || self.rtc.is_none() {
            return false;
        } else {
            self.alternate = None;
        }
        true
    }

    pub(super) fn wants_send(&self) -> bool {
        !self.paused
            && self.transport != Transport::Dial
            && self.source.as_ref().is_some_and(|s| {
                s.pos < s.len
                    && s.pos < self.acked + WINDOW
                    && (!self.web || self.debited || s.len - s.pos > 1 || self.acked == s.pos)
            })
    }
    fn speed(&mut self, pos: u64) -> Option<u64> {
        let elapsed = self.measured.0.elapsed();
        if elapsed < Duration::from_millis(400) {
            return None;
        }
        let bps = (pos.saturating_sub(self.measured.1) as f64 / elapsed.as_secs_f64()) as u64;
        self.measured = (Instant::now(), pos);
        Some(bps)
    }
}
impl Engine {
    pub(super) fn gate(&self, id: &str, relay: bool) -> Option<&'static str> {
        let config = &self.store.settings;
        let (consent, cell, ready) = if let Some(link) = self.store.links.get(id) {
            (
                link.allow_relay,
                link.allow_mobile,
                link.valid() && self.present.contains(id),
            )
        } else if let Some(job) = self.store.tasks.get(id) {
            let domestic = self.job_domestic(id);
            if relay && domestic && !config.emqx_relay {
                return Some("directOnly");
            }
            let ready = if domestic {
                self.mqtt_ready(&job.peer)
            } else {
                self.ready(&job.peer) && !self.on_domestic(&job.peer)
            };
            (job.allow_relay, job.allow_mobile, ready)
        } else {
            return Some("peer");
        };
        if !config.enabled {
            return Some("disabled");
        }
        if !self.online {
            return Some("offline");
        }
        if !self.any_connected() || (!self.connected && self.store.links.contains_key(id)) {
            return Some("network");
        }
        if !ready {
            return Some("peer");
        }
        if self.mobile && !config.allow_mobile && !cell {
            return Some("mobile");
        }
        if relay && self.job_domestic(id) {
            if self.store.meter.emqx_usage >= config.emqx_limit {
                return Some("limit");
            }
            let job = &self.store.tasks[id];
            if job.send && !job.allow_emqx_once {
                return Some("relay");
            }
        } else if relay {
            if !config.allow_relay && !consent {
                return Some("relay");
            }
            if self.store.meter.usage >= config.limit {
                return Some("limit");
            }
        }
        None
    }
    pub(super) fn stop_flow(&mut self, id: &str) {
        if let Some(mut flow) = self.active.remove(id) {
            if let (Some(sink), Some(j)) = (&mut flow.sink, self.store.tasks.get_mut(id)) {
                if let Err(e) = sink.checkpoint(j) {
                    j.fail(e)
                }
            }
            if let Some(l) = self.store.links.get_mut(id) {
                l.active = false
            }
            self.dirty = true
        }
    }
    pub(super) fn stop_all(&mut self, reason: &str) {
        self.invalidate_idle(None);
        let ids = self.active.keys().cloned().collect::<Vec<_>>();
        for id in ids {
            self.stop_flow(&id)
        }
        for j in self.store.tasks.values_mut() {
            if j.phase.pending() && j.phase != Verifying {
                j.block(reason)
            }
        }
    }
    pub(super) fn block(&mut self, id: &str, why: &str, notify: bool) {
        if self.store.links.contains_key(id) {
            self.block_web(id, why);
            return;
        }
        let mapping = self
            .active
            .get(id)
            .filter(|f| f.transport == Transport::Dial && f.round != Round::Legacy)
            .filter(|_| matches!(why, "directOnly" | "relay" | "peerRelay"))
            .map(|f| f.mapping.unwrap_or(rtc::Mapping::Insufficient));
        self.stop_flow(id);
        self.manifests.remove(id);
        if let Some(j) = self.store.tasks.get_mut(id).filter(|j| j.phase.pending()) {
            // Both ends can report failure at once. A duplicate peer
            // notification must not erase this device's own observation.
            if j.phase == Connecting && why == "directOnly" {
                self.route_retries.dial_ended(id);
            }
            let previous = j.mapping.filter(|_| j.phase == Blocked && j.reason == why);
            j.block(why);
            j.mapping = mapping.or(previous);
            self.dirty = true;
            let peer = j.peer.clone();
            if notify {
                self.send_peer(&peer, json!({"id":id,"t":"blocked","reason":why}))
            }
        }
    }
    pub(super) fn review_routes(&mut self) {
        let ids = self.active.keys().cloned().collect::<Vec<_>>();
        for id in ids {
            // A queued notification for an earlier job can reconnect the socket,
            // clearing the rest of this snapshot.
            let Some(flow) = self.active.get(&id) else {
                continue;
            };
            let relay = flow.transport == Transport::Relay;
            if let Some(reason) = self.gate(&id, relay) {
                self.block(&id, reason, true)
            }
        }
        let tasks = self
            .store
            .tasks
            .values()
            .filter(|j| {
                j.phase == Blocked
                    // Only the other device can release a peer gate.
                    && !j.reason.starts_with("peer")
                    && j.reason!="directOnly"
                    && self
                        .gate(&j.id, matches!(j.reason.as_str(), "limit" | "relay"))
                        .is_none()
            })
            .map(|j| j.id.clone())
            .collect::<Vec<_>>();
        for id in tasks {
            self.restart_task(&id)
        }
        let links = self
            .store
            .links
            .values()
            .filter(|l| {
                !l.reason.is_empty()
                    && self
                        .gate(&l.id, matches!(l.reason.as_str(), "limit" | "relay"))
                        .is_none()
            })
            .map(|l| l.id.clone())
            .collect::<Vec<_>>();
        for id in links {
            self.wake_web(&id)
        }
    }
    pub(super) fn start_direct(&mut self, id: &str, mut f: Flow) {
        if let Some(reason) = self.gate(id, false) {
            self.active.insert(id.into(), f);
            self.block(id, reason, true);
            return;
        }
        let local = self.local;
        #[cfg(test)]
        if self.force_relay {
            self.active.insert(id.into(), f);
            self.fallback(id);
            return;
        }
        f.rtc = Some(rtc::Direct::new(
            None,
            self.rtc.clone(),
            local,
            f.round,
            self.excluded_ips.clone(),
        ));
        self.active.insert(id.into(), f);
    }
    fn coordinate(&mut self, id: &str) {
        let Some(f) = self.active.get(id) else { return };
        if !f.adaptive
            || f.round != Round::Forward
            || !f.peer_refresh
            || f.tried_alternate
            || f.paused
            || f.source.is_none()
            || f.transport != Transport::Dial
            || f.rtc.is_none()
            || f.updated.elapsed() + Duration::from_secs(3) > FIRST_DIAL
        {
            return;
        }
        if let Some(reason) = self.gate(id, false) {
            self.block(id, reason, true);
            return;
        }
        let f = self.active.get_mut(id).unwrap();
        f.tried_alternate = true;
        // One attempt for the whole exchange. The sender either consumes
        // the permission here or delegates it in the coordinated offer.
        let local_hint = f.one_port && f.mapping == Some(rtc::Mapping::PortChanged);
        f.one_port &= !local_hint;
        #[cfg(test)]
        if local_hint {
            self.dial_test.hint_grants += 1;
        }
        f.alternate = f.rtc.as_mut().map(|primary| {
            primary.coordinate(
                None,
                self.rtc.clone(),
                self.local,
                self.excluded_ips.clone(),
                local_hint,
            )
        });
    }

    // Only the file sender can request a reverse dial. It replaces the ICE
    // credentials and sockets without reopening the file or changing consent.
    fn dial_failed(&mut self, id: &str) {
        let Some(f) = self.active.get(id) else { return };
        if !f.round.is_forward()
            || f.transport != Transport::Dial
            || (f.rtc.is_none() && f.alternate.is_none())
        {
            self.fallback(id);
            return;
        }
        if let Some(reason) = self.gate(id, false) {
            self.block(id, reason, true);
            return;
        }
        let f = self.active.get_mut(id).unwrap();
        f.rtc = None;
        f.alternate = None;
        f.updated = Instant::now();
        if f.source.is_some() {
            f.round = Round::Reverse;
            self.tell_flow(id, json!({"t":"redial"}));
        } else {
            self.tell_flow(id, json!({"t":"retryIce"}));
        }
    }
    fn tell_flow(&mut self, id: &str, mut v: Value) {
        let Some(f) = self.active.get(id) else { return };
        v["session"] = json!(f.session);
        let selected = f.adaptive && field(&v, "t") == "route" && field(&v, "route") == "direct";
        if (ice_message(field(&v, "t")) || selected) && v.get("ice").is_none() {
            match f.round {
                Round::Legacy => {}
                Round::Forward => v["ice"] = json!(1),
                Round::Reverse => v["ice"] = json!(2),
                Round::Refresh => v["ice"] = json!(3),
                Round::Coordinated => v["ice"] = json!(4),
            }
        }
        if f.web {
            self.tell_web(id, v)
        } else {
            let peer = f.peer.clone();
            v["id"] = json!(id);
            self.send_peer(&peer, v)
        }
    }
    fn route(&mut self, id: &str, transport: Transport) {
        if let Some(reason) = self.gate(id, transport == Transport::Relay) {
            self.block(id, reason, true);
            return;
        }
        let Some(f) = self.active.get_mut(id) else {
            return;
        };
        if transport == Transport::Direct && f.transport == Transport::Relay {
            return;
        }
        f.transport = transport;
        f.reuse = Reuse::None;
        f.alternate = None;
        f.updated = Instant::now();
        if transport == Transport::Relay {
            f.rtc = None
        } else if let Some(rtc) = &mut f.rtc {
            rtc.release_reserve();
        }
        if let Some(j) = self.store.tasks.get_mut(id) {
            j.set(Transferring);
            j.route = transport.name().into()
        }
        if let Some(l) = self.store.links.get_mut(id) {
            l.active = true;
            l.route = transport.name().into();
            l.reason.clear()
        }
        self.dirty = true;
        if f.source.is_some() {
            self.tell_flow(id, json!({"t":"route","route":transport.name()}))
        }
    }
    pub(super) fn fallback(&mut self, id: &str) {
        if self.job_domestic(id)
            && (!self.store.settings.emqx_relay
                || self
                    .active
                    .get(id)
                    .is_some_and(|f| f.source.is_some() && !f.accepts_relay))
        {
            self.block(id, "directOnly", true);
            return;
        }
        let Some(f) = self.active.get_mut(id) else {
            return;
        };
        if f.transport == Transport::Relay {
            return;
        }
        f.rtc = None;
        f.alternate = None;
        if let Some(sink) = &f.sink {
            // The sender is the only side that can change the route and spend relay quota.
            f.transport = Transport::Dial;
            f.updated = Instant::now();
            let offset = sink.pos;
            self.tell_flow(id, json!({"t":"fallback","offset":offset}));
            return;
        }
        if let Some(source) = f.source.as_mut() {
            let _ = source.rewind(f.acked);
        }
        let peer = f.peer.clone();
        let remote_ok = f.accepts_relay;
        if let Some(reason) = self.gate(id, true) {
            self.block(id, reason, true);
            return;
        }
        if !remote_ok {
            self.block(id, "peerRelay", false);
            self.send_peer(&peer, json!({"t":"needRelay","id":id}));
            return;
        }
        self.route(id, Transport::Relay)
    }
    pub(super) fn flow_command(&mut self, id: &str, v: &Value) {
        let Some(f) = self
            .active
            .get_mut(id)
            .filter(|f| f.session == field(v, "session"))
        else {
            return;
        };
        let tag = field(v, "t");
        let round = match v.get("ice") {
            None => Round::Legacy,
            Some(n) if n == 1 => Round::Forward,
            Some(n) if n == 2 => Round::Reverse,
            Some(n) if n == 3 => Round::Refresh,
            Some(n) if n == 4 && f.adaptive => Round::Coordinated,
            _ => return,
        };
        let dialing = f.transport == Transport::Dial && !f.paused;
        let waiting = dialing
            && f.sink.is_some()
            && ((f.rtc.is_none() && f.round == Round::Legacy) || f.reuse.pending());
        if tag == "reuseReady"
            && dialing
            && matches!(&f.reuse, Reuse::Probing(n) if n == field(v, "proof"))
        {
            if !f.cacheable {
                self.cold_start(id);
            } else {
                self.route(id, Transport::Direct);
            }
            return;
        }
        if f.reuse.pending() && !matches!(tag, "offer" | "redial" | "route") {
            return;
        }
        if tag == "syncIce" && round == Round::Forward {
            self.coordinate(id);
            return;
        }
        if tag == "redial"
            && round == Round::Reverse
            && dialing
            && f.sink.is_some()
            && (f.round.is_forward() || waiting)
        {
            f.round = Round::Reverse;
            f.reuse = Reuse::None;
            f.alternate = None;
            f.updated = Instant::now();
            f.rtc = Some(rtc::Direct::new(
                None,
                self.rtc.clone(),
                self.local,
                round,
                self.excluded_ips.clone(),
            ));
            return;
        }
        // A second negotiated agent competes in the original budget. Never
        // forward its SDP or trickle updates to the other ICE generation.
        if round == Round::Coordinated && ice_message(tag) {
            if !dialing || f.round != Round::Forward {
                return;
            }
            let sdp = field(v, "sdp");
            let valid = !sdp.is_empty() && sdp.len() <= 65536;
            match tag {
                "offer" if f.sink.is_some() && !f.tried_alternate && f.rtc.is_some() && valid => {
                    f.tried_alternate = true;
                    let local_hint = f.one_port && v["onePort"] == 1;
                    #[cfg(test)]
                    if local_hint {
                        self.dial_test.hint_grants += 1;
                    }
                    f.alternate = f.rtc.as_mut().map(|primary| {
                        primary.coordinate(
                            Some(sdp.to_owned()),
                            self.rtc.clone(),
                            self.local,
                            self.excluded_ips.clone(),
                            local_hint,
                        )
                    });
                }
                "answer" if f.source.is_some() && valid => {
                    if let Some(rtc) = &f.alternate {
                        rtc.answer(sdp.to_owned());
                    }
                }
                "ice" => {
                    if let Some(rtc) = &f.alternate {
                        if let Some(batch) = v["batch"]
                            .as_array()
                            .filter(|b| b.len() <= rtc::MAX_CANDIDATES + 1)
                        {
                            for c in batch.iter().filter_map(Value::as_str) {
                                rtc.candidate(c);
                            }
                        } else if let Some(c) = v["candidate"].as_str() {
                            rtc.candidate(c);
                        }
                    }
                }
                _ => {}
            }
            return;
        }
        // A fresh offer supersedes the first only while the receiver is
        // still dialing. Late events from the old socket fail the token check.
        let refresh = tag == "offer"
            && round == Round::Refresh
            && !f.adaptive
            && dialing
            && f.sink.is_some()
            && f.round == Round::Forward
            && f.rtc.is_some();
        // Old clients have no round field. Only the first offer can negotiate
        // incremental candidates; a late answer/update must never change rounds.
        if ice_message(tag)
            && round != f.round
            && !refresh
            && !(tag == "offer" && waiting && round == Round::Forward)
        {
            return;
        }
        let offerer = f.source.is_some() != (round == Round::Reverse);
        match tag {
            "retryIce" if dialing && round.is_forward() && f.source.is_some() => {
                self.dial_failed(id);
            }
            "offer"
                if !offerer
                    && dialing
                    && (refresh || waiting || (round == Round::Reverse && f.rtc.is_none())) =>
            {
                let sdp = field(v, "sdp");
                if sdp.len() > 65536 || sdp.is_empty() {
                    return;
                }
                if waiting {
                    f.reuse = Reuse::None;
                    f.adaptive = round == Round::Forward && v["adaptive"] == 1;
                    f.one_port &= f.adaptive && v["onePort"] == 1;
                }
                f.round = round;
                f.rtc = Some(rtc::Direct::new(
                    Some(sdp.to_owned()),
                    self.rtc.clone(),
                    self.local,
                    round,
                    self.excluded_ips.clone(),
                ));
                if !refresh {
                    f.updated = Instant::now();
                }
            }
            "answer" if offerer && dialing => {
                let sdp = field(v, "sdp");
                if sdp.len() > 65536 || sdp.is_empty() {
                    return;
                }
                if let Some(rtc) = &f.rtc {
                    f.peer_refresh = round == Round::Forward && v["refresh"] == true;
                    if round == Round::Forward {
                        f.adaptive &= v["adaptive"] == 1 && f.peer_refresh;
                        f.one_port &= f.adaptive && v["onePort"] == 1;
                    }
                    rtc.answer(sdp.to_owned())
                }
            }
            "ice" if round != Round::Legacy && dialing => {
                if let (Some(rtc), Some(candidate)) = (&f.rtc, v["candidate"].as_str()) {
                    rtc.candidate(candidate);
                }
            }
            "route" if f.sink.is_some() => match field(v, "route") {
                "relay" => self.route(id, Transport::Relay),
                "direct"
                    if f.choose(if round == Round::Legacy {
                        f.round
                    } else {
                        round
                    }) =>
                {
                    self.route(id, Transport::Direct)
                }
                _ => {}
            },
            "ack" | "fallback" if f.source.is_some() => {
                let Ok(n) = integer(v, "offset") else { return };
                let s = f.source.as_ref().unwrap();
                if n > s.pos || n < f.acked {
                    return;
                }
                let done = n == s.len;
                f.acked = n;
                f.updated = Instant::now();
                if let Some(job) = self.store.tasks.get_mut(id) {
                    job.done = n + job.skipped;
                    if let Some(bps) = f.speed(n) {
                        job.speed = bps
                    }
                }
                if let Some(link) = self.store.links.get_mut(id) {
                    link.done = n
                }
                if tag == "fallback" && !done {
                    self.fallback(id);
                    return;
                }
                if f.web && done && !f.end_sent {
                    f.end_sent = true;
                    self.tell_flow(id, json!({"t":"end"}))
                }
            }
            _ => {}
        }
    }
    pub(super) fn on_rtc(&mut self, notice: rtc::Notice) {
        if matches!(notice.event, rtc::Event::Closed) {
            self.prune_idle(Some(&notice.token));
        }
        let Some((id, flow, round)) = self
            .active
            .iter()
            .find_map(|(id, f)| f.path(&notice.token).map(|r| (id, f, r)))
        else {
            return;
        };
        let id = id.clone();
        match notice.event {
            rtc::Event::Data(bytes) if matches!(flow.reuse, Reuse::Waiting) => {
                self.answer_probe(&id, &bytes)
            }
            rtc::Event::Closed if flow.reuse.pending() => self.cold_start(&id),
            rtc::Event::Data(_) if matches!(flow.reuse, Reuse::Probing(_)) => {}
            ref event if flow.reuse.pending() && !matches!(event, rtc::Event::Data(_)) => {}
            rtc::Event::Sdp { offer, sdp } => {
                #[cfg(test)]
                if offer {
                    self.dial_test.offers += 1;
                }
                #[cfg(test)]
                if offer && self.drop_ice_offer {
                    return;
                }
                #[cfg(test)]
                let sdp = match self.stale_port {
                    Some(port)
                        if (!matches!(round, Round::Refresh | Round::Coordinated)
                            || self.stale_all)
                            && !(offer && round == Round::Coordinated) =>
                    {
                        format!("{}a=candidate:1 1 udp 1234 127.0.0.1 {port} typ host\r\na=end-of-candidates\r\n",
                            sdp.lines().filter(|l| !l.starts_with("a=candidate:") && *l != "a=end-of-candidates")
                               .map(|l| format!("{l}\r\n")).collect::<String>())
                    }
                    _ => sdp,
                };
                let mut message = json!({"t":if offer{"offer"}else{"answer"},"sdp":sdp});
                if round == Round::Coordinated {
                    message["ice"] = json!(4);
                }
                if round == Round::Forward && flow.adaptive {
                    message["adaptive"] = json!(1);
                }
                if flow.one_port
                    && flow.adaptive
                    && (round == Round::Forward || (round == Round::Coordinated && offer))
                {
                    message["onePort"] = json!(1);
                }
                if !offer && round == Round::Forward {
                    message["refresh"] = json!(true);
                }
                #[cfg(test)]
                if self.hide_refresh {
                    message.as_object_mut().unwrap().remove("refresh");
                    message.as_object_mut().unwrap().remove("adaptive");
                }
                #[cfg(test)]
                if self.dial_test.no_hint {
                    message.as_object_mut().unwrap().remove("onePort");
                }
                self.tell_flow(&id, message)
            }
            rtc::Event::Coordinate { early } => {
                #[cfg(test)]
                let flow = {
                    let f = self.active.get_mut(&id).unwrap();
                    if self.dial_test.variable {
                        f.mapping = Some(if f.source.is_some() {
                            rtc::Mapping::PortChanged
                        } else {
                            rtc::Mapping::AddressChanged
                        });
                    }
                    f
                };
                let variable = flow.mapping.is_some_and(rtc::Mapping::varies);
                if !flow.adaptive
                    || flow.transport != Transport::Dial
                    || flow.tried_alternate
                    || round != Round::Forward
                    || flow.paused
                    || (early && !variable)
                {
                    return;
                }
                if flow.source.is_some() {
                    self.coordinate(&id);
                } else if early {
                    self.tell_flow(&id, json!({"t":"syncIce","ice":1}));
                }
            }
            rtc::Event::RefreshNeeded if flow.adaptive => self.coordinate(&id),
            rtc::Event::RefreshNeeded => {
                if !flow.peer_refresh
                    || flow.round != Round::Forward
                    || flow.paused
                    || flow.source.is_none()
                    || flow.transport != Transport::Dial
                    || flow.updated.elapsed() + Duration::from_secs(3) > FIRST_DIAL
                {
                    return;
                }
                if let Some(reason) = self.gate(&id, false) {
                    self.block(&id, reason, true);
                    return;
                }
                let f = self.active.get_mut(&id).unwrap();
                f.round = Round::Refresh;
                f.rtc = Some(rtc::Direct::new(
                    None,
                    self.rtc.clone(),
                    self.local,
                    f.round,
                    self.excluded_ips.clone(),
                ));
            }
            rtc::Event::Mapping(result) => {
                if flow.transport == Transport::Dial && flow.round == Round::Forward {
                    self.active.get_mut(&id).unwrap().mapping = Some(result);
                }
            }
            rtc::Event::ReadyCandidates(batch) => {
                if round == Round::Coordinated
                    && flow.source.is_some()
                    && flow.transport == Transport::Dial
                {
                    #[cfg(test)]
                    let batch = match self.stale_port {
                        Some(port) if self.stale_all => vec![
                            format!("candidate:1 1 udp 1234 127.0.0.1 {port} typ host"),
                            String::new(),
                        ],
                        _ => batch,
                    };
                    self.tell_flow(&id, json!({"t":"ice","ice":4,"batch":batch}));
                }
            }
            rtc::Event::Candidate(candidate) => {
                if flow.transport == Transport::Dial && flow.round != Round::Legacy {
                    #[cfg(test)]
                    let candidate = match self.stale_port {
                        Some(port) if self.stale_all && !candidate.is_empty() => {
                            format!("candidate:1 1 udp 1234 127.0.0.1 {port} typ host")
                        }
                        _ => candidate,
                    };
                    let mut message = json!({"t":"ice","candidate":candidate});
                    if round == Round::Coordinated {
                        message["ice"] = json!(4);
                    }
                    self.tell_flow(&id, message);
                }
            }
            // A local open can race the sender's retry deadline. Keep accepting
            // a redial until the sender confirms the route or sends data.
            rtc::Event::Open if flow.sink.is_some() && flow.round.is_forward() => {}
            rtc::Event::Open => {
                if self.active.get_mut(&id).unwrap().choose(round) {
                    self.route(&id, Transport::Direct);
                }
            }
            rtc::Event::Data(bytes) => {
                let peer = flow.peer.clone();
                self.inbound(&peer, &bytes, Some((&id, round)), false)
            }
            rtc::Event::Closed
                if flow.transport == Transport::Dial
                    && flow.alternate.is_some()
                    && flow.rtc.is_some() =>
            {
                let f = self.active.get_mut(&id).unwrap();
                if round == Round::Coordinated {
                    f.alternate = None;
                } else {
                    f.rtc = None;
                }
            }
            // EOF may close SCTP before the durable receipt arrives via WSS. Give the receipt time
            // to arrive instead of switching a successful direct job to a chargeable route.
            rtc::Event::Closed
                if flow.end_sent || flow.source.as_ref().is_some_and(|s| s.pos == s.len) =>
            {
                // A close callback may arrive while the outbound queue
                // is still open. Never park that channel on receipt.
                self.active.get_mut(&id).unwrap().cacheable = false;
            }
            rtc::Event::Closed => self.dial_failed(&id),
        }
    }
    pub(super) fn inbound(
        &mut self,
        from: &str,
        bytes: &[u8],
        direct_id: Option<(&str, Round)>,
        mqtt: bool,
    ) {
        let Some(peer) = self.store.peers.get(from) else {
            return;
        };
        let Ok(payload) = peer.key.open(
            crypto::aad(from, self.my_id(), if mqtt { 'e' } else { 'd' }).as_bytes(),
            bytes,
        ) else {
            return;
        };
        if payload.len() <= 24 || payload.len() > 24 + RELAY_CHUNK {
            return;
        }
        let session = crypto::b64(&payload[..16]);
        let offset = u64::from_be_bytes(payload[16..24].try_into().unwrap());
        let chunk = &payload[24..];
        let Some((id, f)) = self
            .active
            .iter()
            .find(|(_, f)| f.sink.is_some() && f.peer == from && f.session == session)
        else {
            return;
        };
        if direct_id.is_some_and(|(i, _)| i != id) || f.paused {
            return;
        }
        let relay = direct_id.is_none();
        let domestic = self.job_domestic(id);
        if relay && mqtt != domestic {
            return;
        }
        let ack_step = if domestic && !relay { WINDOW } else { ACK_STEP };
        if relay != (f.transport == Transport::Relay) {
            return;
        }
        let confirm_direct = direct_id.filter(|_| f.transport == Transport::Dial);
        let id = id.clone();
        if let Some(reason) = self.gate(&id, relay) {
            self.block(&id, reason, true);
            return;
        }
        if mqtt {
            self.store
                .meter
                .charge_emqx(bytes.len() + emqx::RELAY_PREFIX.len());
            self.dirty = true;
            if self.store.meter.emqx_usage > self.store.settings.emqx_limit {
                self.block(&id, "limit", true);
                return;
            }
        }
        if let Some((_, round)) = confirm_direct {
            if !self.active.get_mut(&id).unwrap().choose(round) {
                return;
            }
            self.route(&id, Transport::Direct);
        }
        let Some(job) = self.store.tasks.get_mut(&id) else {
            return;
        };
        let f = self.active.get_mut(&id).unwrap();
        let sink = f.sink.as_mut().unwrap();
        // A fallback begins at the last confirmed boundary. Direct frames already written
        // since that ACK can overlap the first relay frame, which is usually much larger.
        let Some((offset, chunk)) = unwritten(sink.pos, offset, chunk) else {
            return;
        };
        if let Err(e) = sink.write(job, offset, chunk) {
            self.tell_flow(&id, json!({"t":"failed"}));
            self.fail(&id, e);
            return;
        }
        f.updated = Instant::now();
        let pos = sink.pos;
        let finished = pos == sink.len;
        self.store
            .meter
            .count(chunk.len() as u64, relay, self.mobile);
        if let Some(bps) = f.speed(pos) {
            job.speed = bps
        }
        self.dirty = true;
        if finished {
            let mut f = self.active.remove(&id).unwrap();
            let sink = f.sink.take().unwrap();
            self.finish_receiving(&id, sink, Some(f))
        } else if mqtt
            || pos - f.acked >= ack_step
            || f.last_ack.elapsed() >= Duration::from_millis(100)
        {
            f.acked = pos;
            f.last_ack = Instant::now();
            self.tell_flow(&id, json!({"t":"ack","offset":pos}))
        }
    }
    pub(super) fn check_flows(&mut self) {
        self.prune_idle(None);
        let ids = self.active.keys().cloned().collect::<Vec<_>>();
        for id in ids {
            let Some(f) = self.active.get(&id) else {
                continue;
            };
            if f.paused {
                continue;
            }
            let elapsed = f.updated.elapsed();
            if matches!(f.reuse, Reuse::Probing(_)) && elapsed >= reuse::PROOF_TIME {
                self.cold_start(&id);
                continue;
            }
            if f.web && f.end_sent {
                if elapsed > Duration::from_secs(90) {
                    self.end_web(&id)
                }
                continue;
            }
            let deadline = if f.round.is_forward() && f.source.is_some() {
                FIRST_DIAL
            } else {
                DIAL_TIMEOUT
            };
            if f.transport == Transport::Dial && elapsed > deadline {
                if f.sink.is_some()
                    && (f.reuse.pending() || (f.rtc.is_none() && f.round == Round::Legacy))
                {
                    // No offer, data or route followed the acceptance. An
                    // unconfirmed old channel is not a failed ICE attempt.
                    self.restart_task(&id)
                } else {
                    self.dial_failed(&id)
                }
            } else if f.transport == Transport::Direct
                && !f.web
                && !f.receipt_probed
                && elapsed >= Duration::from_secs(4)
                && f.source.as_ref().is_some_and(|s| s.pos == s.len)
            {
                // A direct transfer may be durable even when its completion
                // notice was lost. Ask once within the existing deadline.
                self.active.get_mut(&id).unwrap().receipt_probed = true;
                self.tell_flow(&id, json!({"t":"probe"}));
            } else if f.transport == Transport::Direct && elapsed > Duration::from_secs(18) {
                self.fallback(&id)
            } else if elapsed > Duration::from_secs(38) {
                if f.web {
                    self.web_error(&id, "network");
                    self.end_web(&id)
                } else {
                    self.restart_task(&id)
                }
            }
        }
    }
    pub(super) fn pump(&mut self) {
        if !self.controls.is_empty() {
            return;
        }
        let ids = self
            .active
            .iter()
            .filter(|(_, f)| f.wants_send())
            .map(|(id, _)| id.clone())
            .collect::<Vec<_>>();
        if ids.is_empty() {
            return;
        }
        let sender = self.my_id().to_owned();
        for id in ids {
            // A queued notification for an earlier job can reconnect the socket,
            // clearing the rest of this snapshot.
            let Some(flow) = self.active.get(&id) else {
                continue;
            };
            let relay = flow.transport == Transport::Relay;
            if let Some(reason) = self.gate(&id, relay) {
                if reason == "limit"
                    && self.job_domestic(&id)
                    && flow.source.as_ref().is_some_and(|s| s.pos > flow.acked)
                {
                    // Let packets already reserved against this budget settle.
                    continue;
                }
                self.block(&id, reason, true);
                continue;
            }
            if flow.web
                && !flow.debited
                && flow
                    .source
                    .as_ref()
                    .is_some_and(|s| s.len - s.pos == 1 && s.pos == flow.acked)
            {
                if let Err(error) = self.debit_web(&id) {
                    self.web_error(&id, "network");
                    self.fail(&id, error);
                    continue;
                }
                #[cfg(test)]
                if std::mem::take(&mut self.interrupt_link) {
                    self.online = false;
                    self.offline("offline", true);
                    return;
                }
            }
            let mqtt = relay && self.job_domestic(&id);
            let Some(flow) = self.active.get_mut(&id) else {
                continue;
            };
            let peer = flow.peer.clone();
            let key = if let Some(link) = self.store.links.get(&id) {
                link.key.clone()
            } else if let Some(p) = self.store.peers.get(&peer) {
                p.key.clone()
            } else {
                continue;
            };
            let aad = crypto::aad(&sender, &peer, if mqtt { 'e' } else { 'd' });
            let path = if mqtt {
                let Some(link) = self.domestic.link.as_ref() else {
                    continue;
                };
                RelayPath::Mqtt(
                    &link.queue,
                    &mut self.store.meter,
                    self.store.settings.emqx_limit,
                )
            } else {
                RelayPath::Cloud(
                    self.socket.as_ref().map(|s| &s.queue),
                    self.store
                        .settings
                        .limit
                        .saturating_sub(self.store.meter.usage),
                )
            };
            let result = pump_data(flow, path, &key, aad.as_bytes());
            match result {
                Ok(sent) => {
                    if sent > 0 {
                        self.store.meter.count(sent, relay, self.mobile);
                        self.dirty = true
                    }
                }
                Err(e) if e == "limit" => self.block(&id, "limit", true),
                Err(e) => {
                    if flow.web {
                        self.web_error(&id, "changed")
                    } else {
                        self.tell_flow(&id, json!({"t":"failed"}))
                    }
                    self.fail(&id, e)
                }
            }
        }
    }
}
fn unwritten(pos: u64, offset: u64, data: &[u8]) -> Option<(u64, &[u8])> {
    let skip = usize::try_from(pos.saturating_sub(offset)).ok()?;
    (skip < data.len()).then(|| (offset.max(pos), &data[skip..]))
}
enum RelayPath<'a> {
    Cloud(Option<&'a mpsc::Sender<Message>>, u64),
    Mqtt(&'a mpsc::Sender<emqx::Control>, &'a mut Meter, u64),
}
fn pump_data(f: &mut Flow, mut path: RelayPath<'_>, key: &Key, aad: &[u8]) -> Result<u64> {
    let mut sent = 0;
    let peer = crypto::raw_id(&f.peer)?;
    let session = crypto::raw_id(&f.session)?;
    let relay = f.transport == Transport::Relay;
    let source = f.source.as_mut().ok_or("无效的发送通道")?;
    for _ in 0..if relay { 3 } else { 24 } {
        if source.pos == source.len || source.pos >= f.acked + WINDOW {
            break;
        }
        let max = if relay {
            let available = match &path {
                RelayPath::Cloud(queue, budget) => {
                    if queue.is_none_or(|q| q.capacity() < 8) {
                        break;
                    }
                    budget.saturating_sub(52).min(RELAY_CHUNK as u64)
                }
                RelayPath::Mqtt(queue, meter, limit) => {
                    // Reserve space for cancellation and signalling. Only a few payloads
                    // may be in flight, even if the socket stalls or the user pauses.
                    if queue.capacity() < 59 {
                        break;
                    }
                    let overhead = emqx::charge(52 + emqx::RELAY_PREFIX.len());
                    (limit
                        .saturating_sub(meter.emqx_usage)
                        .saturating_sub(overhead)
                        / 2)
                    .min(emqx::RELAY_CHUNK as u64)
                }
            };
            if available == 0 {
                if sent > 0 || (matches!(path, RelayPath::Mqtt(..)) && source.pos > f.acked) {
                    break;
                }
                return Err("limit".into());
            }
            available as usize
        } else {
            if f.rtc.as_ref().is_none_or(|r| r.data.capacity() == 0) {
                break;
            }
            DIRECT_CHUNK
        };
        let position = source.pos;
        let max = if f.web && !f.debited {
            let left = source.len - position;
            if left <= 1 {
                break;
            }
            (left - 1).min(max as u64) as usize
        } else {
            max
        };
        let data = source.read(max)?;
        let mut plain = Vec::with_capacity(24 + data.len());
        plain.extend_from_slice(&session);
        plain.extend_from_slice(&position.to_be_bytes());
        plain.extend_from_slice(&data);
        let cipher = key.seal(aad, &plain)?;
        let success = if relay {
            match &mut path {
                RelayPath::Cloud(queue, budget) => {
                    let mut frame = Vec::with_capacity(cipher.len() + 16);
                    frame.extend_from_slice(&peer);
                    frame.extend_from_slice(&cipher);
                    *budget -= cipher.len() as u64;
                    queue.is_some_and(|q| q.try_send(Message::Binary(frame.into())).is_ok())
                }
                RelayPath::Mqtt(queue, meter, _) => {
                    let cipher = [emqx::RELAY_PREFIX, cipher.as_slice()].concat();
                    let size = cipher.len();
                    let queued = queue
                        .try_send(emqx::Control {
                            flow: Some(Arc::downgrade(&f.queued_mqtt)),
                            to: f.peer.clone(),
                            cipher,
                        })
                        .is_ok();
                    if queued {
                        meter.charge_emqx(size);
                    }
                    queued
                }
            }
        } else {
            f.rtc
                .as_ref()
                .unwrap()
                .data
                .try_send(Bytes::from(cipher))
                .is_ok()
        };
        if !success {
            source.rewind(position)?;
            break;
        }
        sent += data.len() as u64;
    }
    Ok(sent)
}

#[tokio::test]
async fn only_the_first_ready_channel_can_be_selected() {
    // The engine serializes callbacks. Exercise both possible orders and
    // make sure a queued open/close for the loser no longer maps to this job.
    for (winner, loser) in [
        (Round::Forward, Round::Coordinated),
        (Round::Coordinated, Round::Forward),
    ] {
        let (tx, _rx) = mpsc::channel(16);
        let mut f = Flow::new("peer", "session", 0);
        f.round = Round::Forward;
        f.rtc = Some(rtc::Direct::new(
            None,
            tx.clone(),
            true,
            Round::Forward,
            Arc::default(),
        ));
        f.alternate = Some(rtc::Direct::new(
            None,
            tx,
            true,
            Round::Coordinated,
            Arc::default(),
        ));
        let tokens = [
            f.rtc.as_ref().unwrap().token.clone(),
            f.alternate.as_ref().unwrap().token.clone(),
        ];
        assert_eq!(f.path(&tokens[0]), Some(Round::Forward));
        assert_eq!(f.path(&tokens[1]), Some(Round::Coordinated));
        assert!(f.choose(winner));
        assert!(!f.choose(loser));
        let i = usize::from(winner == Round::Coordinated);
        assert_eq!(f.path(&tokens[i]), Some(winner));
        assert_eq!(f.path(&tokens[1 - i]), None);
        assert!(f.alternate.is_none());
    }
}

#[tokio::test]
async fn mapping_is_local_to_one_dial_and_survives_only_its_retries() {
    let root = crate::vault::test::dir();
    let mut engine = Engine::new(
        &root,
        Key::new(),
        "test".into(),
        "test".into(),
        Endpoint {
            local: Some("ws://127.0.0.1:1".into()),
        },
    )
    .unwrap();
    let peer = Peer {
        domestic: true,
        id: "peer".into(),
        name: "test".into(),
        fingerprint: String::new(),
        owner: false,
        key: Key::new(),
        binding: crypto::id(),
    };
    let manifest = Manifest {
        id: "job".into(),
        kind: "text".into(),
        text_size: 1,
        text_hash: String::new(),
        files: Vec::new(),
    };
    let mut job = Job::new(&peer, manifest, true).unwrap();
    job.set(Connecting);
    engine.store.tasks.insert(job.id.clone(), job);
    engine
        .command(json!({"op":"network","online":true,"mobile":false}))
        .unwrap();
    let mut flow = Flow::new(&peer.id, "session", 0);
    flow.round = Round::Forward;
    let rtc = rtc::Direct::new(None, engine.rtc.clone(), true, flow.round, Arc::default());
    let token = rtc.token.clone();
    flow.rtc = Some(rtc);
    engine.active.insert("job".into(), flow);
    engine
        .command(json!({"op":"network","online":true,"mobile":false,
        "excludedIps":["bad","192.0.2.1","2001:db8::2","192.0.2.1"]}))
        .unwrap();
    assert_eq!(engine.excluded_ips.len(), 2);
    assert!(engine.active.contains_key("job"));
    engine.on_rtc(rtc::Notice {
        token,
        event: rtc::Event::Mapping(rtc::Mapping::PortChanged),
    });
    engine.on_rtc(rtc::Notice {
        token: "stale".into(),
        event: rtc::Event::Mapping(rtc::Mapping::Same),
    });
    engine.active.get_mut("job").unwrap().round = Round::Reverse;
    engine.block("job", "directOnly", false);
    engine.block("job", "directOnly", false);
    let job = engine.store.tasks.get_mut("job").unwrap();
    assert_eq!(job.view(&Value::Null)["mapping"], "portChanged");
    assert!(serde_json::to_value(&*job)
        .unwrap()
        .get("mapping")
        .is_none());
    job.set(Connecting);
    assert!(job.view(&Value::Null).get("mapping").is_none());
    drop(engine);
    std::fs::remove_dir_all(root).unwrap();
}
