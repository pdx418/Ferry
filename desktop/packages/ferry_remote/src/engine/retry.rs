//! Soft changes of the default route do not necessarily break the signal
//! connection. Re-offer only previously accepted direct jobs, without
//! impersonating a user's resume action or replacing a live flow.
use super::*;
use crate::model::Phase::{Blocked, Connecting};

const SETTLE: Duration = Duration::from_millis(1500);
// A later user switch just after the 23 s dial must still be observed.
const COOLDOWN: Duration = Duration::from_secs(12);
const MAX_WAIT: Duration = Duration::from_secs(30);

#[derive(Default)]
pub(super) struct RouteRetries {
    pending: HashMap<String, Instant>,
    attempted: HashMap<String, Instant>,
}

impl RouteRetries {
    pub(super) fn clear(&mut self) {
        self.pending.clear();
        self.attempted.clear();
    }

    fn schedule(&mut self, id: &str, now: Instant) {
        if self
            .attempted
            .get(id)
            .is_none_or(|t| now.duration_since(*t) >= COOLDOWN)
        {
            self.pending.insert(id.to_owned(), now);
        }
    }

    pub(super) fn dial_ended(&mut self, id: &str) {
        // A late network event during a dial must not be consumed by a
        // previous session's final blocked notification from the peer.
        if let Some(seen) = self.pending.get_mut(id) {
            *seen = Instant::now();
        }
    }

    pub(super) fn cancel(&mut self, id: &str) {
        self.pending.remove(id);
    }

    fn claim(&mut self, id: &str, now: Instant) -> bool {
        if self
            .attempted
            .get(id)
            .is_some_and(|t| now.duration_since(*t) < COOLDOWN)
        {
            return false;
        }
        self.attempted.insert(id.to_owned(), now);
        true
    }
}

impl Engine {
    fn route_job(&self, j: &Job) -> bool {
        j.accepted
            && self.job_domestic(&j.id)
            && self.gate(&j.id, false).is_none()
            && !self.pending.contains_key(&j.id)
            && !self.manifests.contains_key(&j.id)
    }

    pub(super) fn note_route_change(&mut self) {
        let now = Instant::now();
        for j in self.store.tasks.values() {
            if ((j.phase == Blocked && j.reason == "directOnly")
                || (j.phase == Connecting
                    && self
                        .active
                        .get(&j.id)
                        .is_some_and(|f| f.transport == Transport::Dial)))
                && self.route_job(j)
            {
                self.route_retries.schedule(&j.id, now);
            }
        }
    }

    pub(super) fn retry_changed_route(&mut self) {
        let now = Instant::now();
        let queue = &mut self.route_retries;
        queue
            .attempted
            .retain(|_, t| now.duration_since(*t) < COOLDOWN);
        queue.pending.retain(|id, t| {
            now.duration_since(*t) < MAX_WAIT
                && self.store.tasks.get(id).is_some_and(|j| {
                    (j.phase == Blocked && j.reason == "directOnly")
                        || (j.phase == Connecting
                            && self
                                .active
                                .get(id)
                                .is_some_and(|f| f.transport == Transport::Dial))
                })
        });
        // Stagger large queues. If a dial was in flight when the route
        // changed, let it finish, and act only if it actually failed.
        let next = queue
            .pending
            .iter()
            .filter(|(id, t)| now.duration_since(**t) >= SETTLE && !self.active.contains_key(*id))
            .min_by_key(|(_, t)| **t)
            .map(|(id, _)| id.clone());
        if let Some(id) = next {
            self.try_route_job(&id);
        }
    }

    pub(super) fn try_route_job(&mut self, id: &str) {
        self.route_retries.pending.remove(id);
        let Some(j) = self.store.tasks.get(id) else {
            return;
        };
        if j.phase != Blocked
            || j.reason != "directOnly"
            || !self.route_job(j)
            || self.active.contains_key(id)
            || !self.route_retries.claim(id, Instant::now())
        {
            return;
        }
        if j.send {
            self.offer(id);
        } else {
            // Old senders already understand a status probe. Let the sender
            // present the original manifest for verification, never force
            // the other device to resume a paused or cancelled job.
            let peer = j.peer.clone();
            self.send_peer(&peer, json!({"t":"probe","id":id,"routeChanged":true}));
        }
    }
}
