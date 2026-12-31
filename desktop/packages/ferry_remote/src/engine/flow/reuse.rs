//! A short, single-use handoff between independently accepted transfers.
//! No task, file, authorization or routing decision is cached.
use super::*;

const IDLE_LIMIT: usize = 4;
const IDLE_TIME: Duration = Duration::from_secs(20);
pub(super) const PROOF_TIME: Duration = Duration::from_millis(900);

pub(in crate::engine) struct Idle {
    peer: String,
    binding: String,
    session: String,
    sending: bool,
    since: Instant,
    channel: rtc::Direct,
}

#[derive(Default)]
pub(super) enum Reuse {
    #[default]
    None,
    Waiting,
    Probing(String),
    Verified,
}

impl Reuse {
    pub(super) fn pending(&self) -> bool {
        !matches!(self, Self::None)
    }
}

// A fresh, random challenge is sealed on the old data channel, using a
// distinct domain tied to the new session. No file bytes may leave until
// the answer arrives over the authenticated signalling connection.
fn challenge_aad(from: &str, to: &str, session: &str) -> String {
    format!("{}|{session}", crypto::aad(from, to, 'w'))
}

impl Engine {
    pub(in crate::engine) fn invalidate_idle(&mut self, peer: Option<&str>) {
        self.idle.retain(|i| peer.is_some_and(|p| p != i.peer));
        for f in self
            .active
            .values_mut()
            .filter(|f| peer.is_none_or(|p| p == f.peer))
        {
            f.cacheable = false;
        }
    }

    #[cfg(test)]
    pub(in crate::engine) fn expire_idle_for_test(&mut self) {
        for i in &mut self.idle {
            i.since -= IDLE_TIME;
        }
        self.prune_idle(None);
    }

    pub(super) fn prune_idle(&mut self, closed: Option<&str>) {
        self.idle.retain(|i| {
            i.since.elapsed() < IDLE_TIME
                && !i.channel.data.is_closed()
                && closed != Some(&i.channel.token)
        });
    }

    fn can_reuse(&self) -> bool {
        // A one-file metered-network exception ends at completion. Do not
        // spend it on keepalives or on the next job.
        !self.mobile || self.store.settings.allow_mobile
    }

    pub(in crate::engine) fn park(&mut self, id: &str, mut f: Flow) {
        if !f.cacheable
            || !f.adaptive
            || f.web
            || f.transport != Transport::Direct
            || !self.can_reuse()
            || self.gate(id, false).is_some()
        {
            return;
        }
        let Some(channel) = f.rtc.take().filter(|r| !r.data.is_closed()) else {
            return;
        };
        let Some(peer) = self.store.peers.get(&f.peer) else {
            return;
        };
        let sending = f.source.is_some();
        self.idle
            .retain(|i| i.peer != f.peer || i.sending != sending);
        if self.idle.len() >= IDLE_LIMIT {
            self.idle.pop_front();
        }
        self.idle.push_back(Idle {
            peer: f.peer,
            binding: peer.binding.clone(),
            session: f.session,
            sending,
            since: Instant::now(),
            channel,
        });
    }

    pub(in crate::engine) fn park_sender(&mut self, id: &str, session: &str) {
        #[cfg(test)]
        if std::mem::take(&mut self.dial_test.close_at_eof) {
            let token = self.active[id].rtc.as_ref().unwrap().token.clone();
            self.on_rtc(rtc::Notice {
                token,
                event: rtc::Event::Closed,
            });
        }
        if self.active.get(id).is_some_and(|f| {
            f.session == session && !f.web && f.source.as_ref().is_some_and(|s| s.pos == s.len)
        }) {
            let f = self.active.remove(id).unwrap();
            self.park(id, f);
        }
    }

    fn claim(&mut self, peer: &str, sending: bool, previous: Option<&str>) -> Option<Idle> {
        if !self.can_reuse() {
            return None;
        }
        self.prune_idle(None);
        let bound = self.store.peers.get(peer)?;
        let index = self.idle.iter().position(|i| {
            i.peer == peer
                && i.binding == bound.binding
                && i.sending == sending
                && previous.is_none_or(|s| s == i.session)
        })?;
        self.idle.remove(index)
    }

    pub(in crate::engine) fn offer_reuse(&mut self, f: &mut Flow, accept: &mut Value) {
        if let Some(i) = self.claim(&f.peer, false, None) {
            accept["reuse"] = json!(i.session);
            f.rtc = Some(i.channel);
            f.reuse = Reuse::Waiting;
            f.round = Round::Forward;
            f.adaptive = true;
        }
    }

    pub(in crate::engine) fn probe_reuse(
        &mut self,
        id: &str,
        f: &mut Flow,
        previous: &str,
    ) -> bool {
        if !f.adaptive || previous.is_empty() || self.gate(id, false).is_some() {
            return false;
        }
        let Some(i) = self.claim(&f.peer, true, Some(previous)) else {
            return false;
        };
        let nonce = crypto::id();
        let aad = challenge_aad(self.my_id(), &f.peer, &f.session);
        let Ok(probe) = self.store.peers[&f.peer]
            .key
            .seal(aad.as_bytes(), nonce.as_bytes())
        else {
            return false;
        };
        if i.channel.data.try_send(probe.into()).is_err() {
            return false;
        }
        f.rtc = Some(i.channel);
        f.reuse = Reuse::Probing(nonce);
        true
    }

    pub(super) fn answer_probe(&mut self, id: &str, bytes: &[u8]) {
        let f = &self.active[id];
        let Some(peer) = self.store.peers.get(&f.peer) else {
            return;
        };
        if self.gate(id, false).is_some() || !f.cacheable {
            return;
        }
        let aad = challenge_aad(&f.peer, self.my_id(), &f.session);
        let Ok(plain) = peer.key.open(aad.as_bytes(), bytes) else {
            return;
        };
        let Ok(nonce) = std::str::from_utf8(&plain) else {
            return;
        };
        if crypto::raw_id(nonce).is_err() {
            return;
        }
        #[cfg(test)]
        {
            self.dial_test.probes += 1;
            if self.dial_test.lost_proof {
                return;
            }
        }
        self.active.get_mut(id).unwrap().reuse = Reuse::Verified;
        self.tell_flow(id, json!({"t":"reuseReady","proof":nonce}));
    }

    pub(super) fn cold_start(&mut self, id: &str) {
        let mut f = self.active.remove(id).unwrap();
        f.reuse = Reuse::None;
        f.rtc = None;
        if f.source.is_some() {
            // Keep the original deadline and file offset. A lost proof does
            // not count as a failed direct attempt or authorize a relay.
            self.start_direct(id, f);
        } else {
            f.round = Round::Legacy;
            f.adaptive = false;
            self.active.insert(id.into(), f);
        }
    }
}
