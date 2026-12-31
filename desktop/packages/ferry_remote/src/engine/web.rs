//! Ephemeral link authorization and file streaming. Links and PINs are client-side secrets.
use super::*;
use rand::{rngs::OsRng, Rng};
use subtle::ConstantTimeEq;

pub(super) struct Visitor {
    session: String,
    challenge: String,
    resume: String,
    authorized: bool,
    started: bool,
}
impl Engine {
    pub(super) fn share(&mut self, v: &Value) -> Result<Value> {
        if !self.connected || !self.store.settings.enabled {
            return Err("请先连接私人服务".into());
        }
        let ttl = integer(v, "ttl")?;
        let times = integer(v, "times")?;
        if !matches!(ttl, 900 | 3600 | 86400) || !matches!(times, 1 | 3 | 10) {
            return Err("请选择有效的分享期限和次数".into());
        }
        let file = files::entry(v, &self.vault.root)?;
        if file.name.contains('/') {
            return Err("一次临时链接只允许分享一个文件".into());
        }
        if self.store.links.values().filter(|l| l.valid()).count() >= 32 {
            return Err("请先关闭不用的临时链接".into());
        }
        let pin = if v["pin"] != false {
            format!("{:04}", OsRng.gen_range(0..10000))
        } else {
            String::new()
        };
        let id = crypto::id();
        let link = Link {
            id: id.clone(),
            client_id: field(v, "clientId").into(),
            file: file.clone(),
            key: Key::new(),
            pin,
            expires: now() + ttl * 1000,
            left: times,
            times,
            revoked: false,
            error: String::new(),
            denied: 0,
            retry_after: 0,
            resume_id: String::new(),
            resume_until: 0,
            done: 0,
            route: String::new(),
            reason: String::new(),
            registered: false,
            active: false,
            permission_scope: String::new(),
            allow_relay: false,
            allow_mobile: false,
        };
        self.store.links.insert(id.clone(), link);
        self.dirty = true;
        if let Err(e) = self.persist() {
            self.store.links.remove(&id);
            return Err(e);
        }
        self.hash_files(&id, vec![file]);
        Ok(json!(id))
    }
    pub(super) fn register_link(&mut self, id: &str) {
        if let Some(l) = self
            .store
            .links
            .get(id)
            .filter(|l| l.valid() && !l.file.sha256.is_empty())
        {
            if let Ok(auth) = l.key.guest_auth(id) {
                self.hub(json!({"op":"grant","id":id,"kind":"link","hash":auth.hash(),"expires":l.expires}))
            }
        }
    }
    pub(super) fn register_links(&mut self) {
        let ids = self.store.links.keys().cloned().collect::<Vec<_>>();
        for id in ids {
            self.register_link(&id)
        }
    }
    pub(super) fn revoke_link(&mut self, id: &str) -> Result<()> {
        let Some(link) = self.store.links.get_mut(id) else {
            return Err("分享记录不存在".into());
        };
        if link.revoked {
            return Ok(());
        }
        link.revoked = true;
        link.consent_for("");
        link.registered = false;
        link.error.clear();
        self.pending.remove(id);
        self.web_error(id, "revoked");
        self.end_web(id);
        self.queue_revoke(id);
        Ok(())
    }
    pub(super) fn expire_web(&mut self) {
        let finished = self
            .store
            .links
            .values()
            .filter(|l| l.resume_until > 0 && l.resume_until <= now() && !l.active)
            .map(|l| l.id.clone())
            .collect::<Vec<_>>();
        for id in finished {
            let link = self.store.links.get_mut(&id).unwrap();
            if link.permission_scope == link.resume_id {
                link.consent_for("");
            }
            link.resume_id.clear();
            link.resume_until = 0;
            self.dirty = true;
            if link.left == 0 {
                link.registered = false;
                self.queue_revoke(&id)
            }
        }
        let expired = self
            .store
            .links
            .values()
            .filter(|l| {
                l.expires <= now() && (l.active || l.registered || self.pending.contains_key(&l.id))
            })
            .map(|l| l.id.clone())
            .collect::<Vec<_>>();
        for id in expired {
            self.pending.remove(&id);
            self.web_error(&id, "expired");
            self.end_web(&id);
            self.store.links.get_mut(&id).unwrap().registered = false;
            self.queue_revoke(&id);
        }
    }
    pub(super) fn end_web(&mut self, id: &str) {
        self.visitors.remove(id);
        self.stop_flow(id);
        if let Some(l) = self.store.links.get_mut(id) {
            l.active = false;
            l.reason.clear();
        }
    }
    pub(super) fn tell_web(&mut self, id: &str, mut v: Value) {
        if let (Some(l), Some(browser)) = (self.store.links.get(id), self.visitors.get(id)) {
            let key = l.key.clone();
            v["session"] = json!(browser.session);
            self.sealed(id, &key, &v)
        }
    }
    pub(super) fn web_error(&mut self, id: &str, code: &str) {
        self.tell_web(id, json!({"t":"error","code":code}))
    }
    pub(super) fn block_web(&mut self, id: &str, reason: &str) {
        if let Some(link) = self.store.links.get_mut(id) {
            link.reason = reason.to_owned();
            self.web_error(
                id,
                if reason == "limit" {
                    "limit"
                } else {
                    "blocked"
                },
            );
            self.stop_flow(id);
        }
    }
    pub(super) fn wake_web(&mut self, id: &str) {
        if let Some(link) = self
            .store
            .links
            .get_mut(id)
            .filter(|l| !l.reason.is_empty())
        {
            link.reason.clear();
            self.tell_web(id, json!({"t":"available"}));
        }
    }
    // A malicious or disconnected browser may never send "done". Persist the debit before
    // releasing the last byte, after all previous bytes were acknowledged. Never bill twice
    // for the same tab retrying just that byte or the final digest confirmation.
    pub(super) fn debit_web(&mut self, id: &str) -> Result<()> {
        let visitor = self.visitors.get(id).ok_or("网页已离线")?;
        let link = self.store.links.get_mut(id).ok_or("临时链接不存在")?;
        if !link.valid() {
            return Err("临时链接已失效".into());
        }
        if !link.resumed(&visitor.resume) {
            link.left = link.left.checked_sub(1).ok_or("下载次数已用完")?;
            link.resume_id = visitor.resume.clone();
            link.resume_until = now() + 120_000;
            self.dirty = true;
            self.persist()?;
        }
        if let Some(flow) = self.active.get_mut(id) {
            flow.debited = true
        }
        Ok(())
    }
    pub(super) fn web_message(&mut self, id: &str, frame: &[u8]) {
        let Some(link) = self.store.links.get(id) else {
            return;
        };
        let Some(v) = self.decode(id, &link.key, frame) else {
            return;
        };
        let session = field(&v, "session");
        if crypto::raw_id(session).is_err() {
            return;
        }
        let tag = field(&v, "t");
        if tag == "hello" {
            let resume = field(&v, "resume");
            if crypto::raw_id(resume).is_err() {
                return;
            }
            let resumed = link.resumed(resume);
            let unavailable = if link.revoked {
                Some("revoked")
            } else if link.expires <= now() {
                Some("expired")
            } else if link.left == 0 && !resumed {
                Some("empty")
            } else if !link.valid() {
                Some("changed")
            } else {
                None
            };
            let challenge = crypto::id();
            let response = json!({"t":"challenge","pin":!link.pin.is_empty(),"expires":link.expires,"left":link.left,"resumed":resumed,"challenge":challenge});
            let busy = link.retry_after > now();
            self.end_web(id);
            self.visitors.insert(
                id.into(),
                Visitor {
                    session: session.into(),
                    challenge,
                    resume: resume.into(),
                    authorized: false,
                    started: false,
                },
            );
            if let Some(error) = unavailable {
                self.web_error(id, error);
                self.end_web(id)
            } else if busy {
                self.web_error(id, "busy")
            } else {
                self.tell_web(id, response)
            }
            return;
        }
        let Some(visitor) = self.visitors.get_mut(id).filter(|b| b.session == session) else {
            return;
        };
        if !link.valid() {
            return;
        }
        if matches!(tag, "unlock" | "start") && field(&v, "resume") != visitor.resume {
            return;
        }
        let resumed = link.resumed(&visitor.resume);
        if tag == "unlock" {
            if visitor.authorized
                || visitor.challenge.is_empty()
                || field(&v, "challenge") != visitor.challenge
            {
                return;
            }
            visitor.challenge.clear();
            if link.retry_after > now() {
                self.web_error(id, "busy");
                return;
            }
            if !bool::from(field(&v, "pin").as_bytes().ct_eq(link.pin.as_bytes())) {
                let l = self.store.links.get_mut(id).unwrap();
                l.denied = l.denied.saturating_add(1);
                if l.denied >= 5 {
                    l.retry_after = now() + 60_000;
                    l.denied = 0
                }
                self.dirty = true;
                let _ = self.persist();
                self.web_error(id, "pin");
                return;
            }
            visitor.authorized = true;
            let meta = json!({"t":"meta","sender":self.name,"resumed":resumed,"name":link.file.name,"size":link.file.size,"sha256":link.file.sha256,"left":link.left,"expires":link.expires});
            self.store.links.get_mut(id).unwrap().denied = 0;
            self.tell_web(id, meta);
            return;
        }
        if !visitor.authorized {
            return;
        }
        match tag {
            "start" if !visitor.started => {
                visitor.started = true;
                let Ok(offset) = integer(&v, "offset") else {
                    return;
                };
                if resumed && offset < link.file.size.saturating_sub(1)
                    || !resumed
                        && (link.left == 0 || link.file.size > 0 && offset == link.file.size)
                {
                    self.web_error(id, "empty");
                    return;
                }
                let Ok(source) = files::Source::new(
                    std::slice::from_ref(&link.file),
                    "",
                    &HashSet::new(),
                    offset,
                ) else {
                    self.web_error(id, "changed");
                    return;
                };
                let complete = offset == source.len;
                let mut f = Flow::sender(id, session, true, source, true);
                f.debited = resumed;
                let l = self.store.links.get_mut(id).unwrap();
                l.consent_for(&visitor.resume);
                l.active = true;
                l.done = offset;
                l.reason.clear();
                l.route.clear();
                if complete {
                    f.end_sent = true;
                    self.active.insert(id.into(), f);
                    if let Err(error) = self.debit_web(id) {
                        self.web_error(id, "network");
                        self.fail(id, error);
                        return;
                    }
                    self.tell_web(id, json!({"t":"end"}));
                } else {
                    self.start_direct(id, f)
                }
            }
            "answer" | "ack" | "fallback" => self.flow_command(id, &v),
            "pause" | "resume" => {
                if let Some(f) = self.active.get_mut(id) {
                    f.paused = tag == "pause";
                    f.updated = Instant::now();
                }
            }
            "cancel" => {
                self.store.links.get_mut(id).unwrap().consent_for("");
                self.end_web(id);
            }
            "done"
                if self
                    .active
                    .get(id)
                    .is_some_and(|f| f.debited && f.end_sent && f.acked == link.file.size) =>
            {
                let link = self.store.links.get_mut(id).unwrap();
                link.consent_for("");
                link.resume_id.clear();
                link.resume_until = 0;
                let left = link.left;
                self.dirty = true;
                if self.persist().is_ok() {
                    self.tell_web(id, json!({"t":"complete","left":left}))
                } else {
                    self.web_error(id, "network")
                }
                self.end_web(id);
                if left == 0 {
                    self.queue_revoke(id)
                }
            }
            _ => {}
        }
    }
}
