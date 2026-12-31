//! A second, independent signalling connection. The Cloudflare session, roster
//! and web links never use the MQTT credentials or its publish queue.
use super::*;
use emqx::{Config, Event, Failure, Notice};

struct Verification {
    tag: u64,
    cancel: CancellationToken,
    reply: Response,
}
pub(super) struct Domestic {
    endpoint: emqx::Endpoint,
    tx: mpsc::Sender<Notice>,
    pub(super) link: Option<emqx::Link>,
    pub(super) port: u16,
    pub(super) error: String,
    generation: u64,
    retry: Instant,
    attempts: u32,
    locked: bool,
    verification: Option<Verification>,
    verify_tag: u64,
    pub(super) admission_retry: Instant,
}
impl Domestic {
    pub(super) fn new() -> (Self, mpsc::Receiver<Notice>) {
        let (tx, rx) = mpsc::channel(256);
        (
            Self {
                endpoint: Default::default(),
                tx,
                link: None,
                port: 0,
                error: String::new(),
                generation: 0,
                retry: Instant::now(),
                attempts: 0,
                locked: false,
                verification: None,
                verify_tag: 0,
                admission_retry: Instant::now(),
            },
            rx,
        )
    }
    pub(super) fn online(&self) -> bool {
        self.port != 0
    }
    pub(super) fn checking(&self) -> bool {
        self.verification.is_some()
    }
    pub(super) fn has_capacity(&self) -> bool {
        self.link.as_ref().is_some_and(|l| l.queue.capacity() >= 12)
    }
}

impl Engine {
    #[cfg(test)]
    pub(crate) fn set_emqx_port(&mut self, port: u16) {
        self.domestic.endpoint.local = Some(port);
        self.local = true;
    }
    pub(super) fn any_connected(&self) -> bool {
        self.connected || self.domestic.online()
    }
    pub(super) fn on_domestic(&self, id: &str) -> bool {
        self.contacts.get(id).is_some_and(|c| c.domestic)
    }
    fn can_configure(&self, c: &Config) -> Result<()> {
        if !self.online {
            return Err("请联网后再验证国内线路".into());
        }
        if self.deploying.is_some()
            || self.domestic.checking()
            || self.store.provisioning.is_some()
            || self.store.joining.is_some()
            || self.store.admission.is_some()
            || self.pair.is_some()
        {
            return Err("请先完成或退出当前部署、验证或配对".into());
        }
        if self
            .store
            .emqx
            .as_ref()
            .is_some_and(|old| old.host != c.host)
            && self.store.peers.values().any(|p| p.domestic)
        {
            return Err("请先解除仅通过 EMQX 绑定的设备，再更换连接地址".into());
        }
        Ok(())
    }
    pub(super) fn configure_domestic(&mut self, mut v: Value, reply: Response) {
        let c = match Config::parse(&mut v).and_then(|c| self.can_configure(&c).map(|()| c)) {
            Ok(c) => c,
            Err(e) => {
                let _ = reply.send(Err(e));
                return;
            }
        };
        let d = &mut self.domestic;
        d.verify_tag = d.verify_tag.wrapping_add(1);
        let tag = d.verify_tag;
        let cancel = CancellationToken::new();
        d.verification = Some(Verification {
            tag,
            cancel: cancel.clone(),
            reply,
        });
        let endpoint = d.endpoint.clone();
        let done = self.done.clone();
        tokio::spawn(async move {
            tokio::select! {
                _=cancel.cancelled()=>(),
                result=endpoint.verify(&c)=>{
                    let _=done.send(Work::Verified(tag,c,result.map_err(|f|f.message().to_owned()))).await;
                }
            }
        });
    }
    pub(super) fn cancel_verification(&mut self) {
        if let Some(check) = self.domestic.verification.take() {
            check.cancel.cancel();
            let _ = check
                .reply
                .send(Err("国内线路验证已取消，原设置未变".into()));
        }
    }
    pub(super) fn verified_domestic(&mut self, tag: u64, config: Config, result: Result<()>) {
        if !self
            .domestic
            .verification
            .as_ref()
            .is_some_and(|v| v.tag == tag)
        {
            return;
        }
        let check = self.domestic.verification.take().unwrap();
        let result = result
            .and_then(|()| self.can_configure(&config))
            .and_then(|()| {
                let old_login = self.store.login.clone();
                let old_only = self.store.domestic_only;
                let old_enabled = self.store.settings.enabled;
                if self.store.login.is_none() {
                    self.store.domestic_only = true;
                    self.store.login = Some(Login {
                        personal: false,
                        domain: config.host.clone(),
                        id: crypto::id(),
                        auth: Key::new(),
                        owner: false,
                    });
                } else if self.store.domestic_only {
                    if let Some(me) = &mut self.store.login {
                        me.domain.clone_from(&config.host)
                    }
                }
                let old = self.store.emqx.replace(config);
                let old_settings = self.store.settings.clone();
                let switched = old
                    .as_ref()
                    .is_none_or(|c| self.store.emqx.as_ref().is_none_or(|n| n.host != c.host));
                let previous = switched.then(|| std::mem::take(&mut self.store.emqx_bindings));
                if switched {
                    self.store.settings.emqx_relay = false;
                }
                self.store.settings.emqx_paused = false;
                if self.partition.is_none() {
                    self.store.settings.enabled = true;
                }
                self.dirty = true;
                if let Err(e) = self.persist() {
                    self.store.login = old_login;
                    self.store.domestic_only = old_only;
                    self.store.emqx = old;
                    if let Some(saved) = previous {
                        self.store.emqx_bindings = saved;
                    }
                    self.store.settings = old_settings;
                    self.store.settings.enabled = old_enabled;
                    return Err(e);
                }
                if switched {
                    self.revoke_emqx_grants();
                }
                self.error.clear();
                self.restart_domestic();
                Ok(Value::Null)
            });
        let _ = check.reply.send(result);
    }
    pub(super) fn forget_domestic(&mut self) -> Result<()> {
        if self.store.domestic_only {
            return Err("当前只使用 EMQX，请在远程互传主页选择退出服务".into());
        }
        if self.pair.as_ref().is_some_and(|p| p.domestic)
            || self
                .store
                .admission
                .as_ref()
                .is_some_and(|a| a.peer.domestic)
            || self.store.peers.values().any(|p| p.domestic)
        {
            return Err("请先结束配对并解除仅通过 EMQX 绑定的设备".into());
        }
        let old = self.store.emqx.take();
        let old_relay = self.store.settings.emqx_relay;
        let old_bindings = std::mem::take(&mut self.store.emqx_bindings);
        self.store.settings.emqx_relay = false;
        self.dirty = true;
        if let Err(e) = self.persist() {
            self.store.emqx = old;
            self.store.emqx_bindings = old_bindings;
            self.store.settings.emqx_relay = old_relay;
            return Err(e);
        }
        self.revoke_emqx_grants();
        self.restart_domestic();
        Ok(())
    }
    pub(super) fn revoke_emqx_grants(&mut self) {
        for job in self.store.tasks.values_mut() {
            job.allow_emqx_once = false;
        }
    }
    pub(super) fn restart_domestic(&mut self) {
        self.close_domestic();
        let d = &mut self.domestic;
        d.retry = Instant::now();
        d.locked = false;
        d.attempts = 0;
        d.error.clear();
    }
    fn close_domestic(&mut self) {
        let d = &mut self.domestic;
        d.generation = d.generation.wrapping_add(1);
        d.link = None;
        d.port = 0;
        for contact in self.contacts.values_mut() {
            contact.domestic_probe = None;
            contact.lane_probe = None;
            contact.lane_seen = None;
        }
        let lost: Vec<_> = self
            .contacts
            .iter()
            .filter(|(_, c)| c.domestic)
            .map(|(id, _)| id.clone())
            .collect();
        for id in lost {
            self.drop_peer(&id)
        }
    }
    fn domestic_failure(&mut self, f: Failure) {
        self.close_domestic();
        let d = &mut self.domestic;
        d.attempts = (d.attempts + 1).min(6);
        d.retry = Instant::now() + Duration::from_millis(500 * (1 << d.attempts));
        d.locked = matches!(f, Failure::Authentication | Failure::Subscription);
        d.error = f.message().into();
    }
    pub(super) fn domestic_tick(&mut self) {
        if !self.online || !self.store.settings.enabled || self.store.settings.emqx_paused {
            return;
        }
        let (Some(c), Some(me)) = (&self.store.emqx, &self.store.login) else {
            return;
        };
        let d = &mut self.domestic;
        if d.link.is_none() && !d.locked && d.retry <= Instant::now() {
            d.generation = d.generation.wrapping_add(1);
            d.link = Some(
                d.endpoint
                    .start(c.clone(), me.id.clone(), d.generation, d.tx.clone()),
            )
        }
        if !d.online() {
            return;
        }
        self.domestic_pair_tick();
        let peers = self.store.peers.keys().cloned().collect::<Vec<_>>();
        for id in peers {
            if !self.domestic.has_capacity() {
                break;
            }
            if self.cloud_route(&id) {
                self.check_lane(&id);
                self.probe_domestic(&id, None);
                continue;
            }
            if let Some(contact) = self.contacts.get(&id) {
                if !contact.domestic {
                    continue;
                }
                if self.ready(&id) {
                    if contact.seen.elapsed() >= Duration::from_secs(75) {
                        self.drop_peer(&id)
                    } else {
                        if contact.ping.elapsed() >= Duration::from_secs(25) {
                            self.contacts.get_mut(&id).unwrap().ping = Instant::now();
                            self.send_peer(&id, json!({"t":"pulse"}))
                        }
                        continue;
                    }
                } else if contact.ping.elapsed() < Duration::from_secs(12) {
                    continue;
                }
            }
            self.introduce(&id, true);
        }
    }
    fn cloud_route(&self, id: &str) -> bool {
        self.connected
            && self.present.contains(id)
            && self.store.peers.get(id).is_some_and(|p| !p.domestic)
    }
    pub(super) fn domestic_control(&mut self, to: &str, key: &Key, value: &Value) {
        let Some(link) = self
            .domestic
            .link
            .as_ref()
            .filter(|_| self.domestic.online())
        else {
            return;
        };
        let data = value.to_string();
        if data.len() > crypto::MAX_CONTROL {
            self.error = "国内线路控制消息过大".into();
            return;
        }
        let aad = crypto::aad(self.my_id(), to, 'm');
        match key.seal(aad.as_bytes(), data.as_bytes()) {
            Ok(cipher) => {
                let size = cipher.len();
                if link
                    .queue
                    .try_send(emqx::Control {
                        flow: None,
                        to: to.into(),
                        cipher,
                    })
                    .is_err()
                {
                    self.domestic_failure(Failure::Closed)
                } else {
                    self.store.meter.charge_emqx(size);
                    self.dirty = true;
                }
            }
            Err(e) => self.error = e,
        }
    }
    pub(super) fn domestic_decode(&self, from: &str, key: &Key, bytes: &[u8]) -> Option<Value> {
        let data = key
            .open(crypto::aad(from, self.my_id(), 'm').as_bytes(), bytes)
            .ok()?;
        serde_json::from_slice(&data).ok()
    }
    pub(super) fn domestic_notice(&mut self, msg: Notice) {
        if msg.generation != self.domestic.generation || self.domestic.link.is_none() {
            return;
        }
        match msg.event {
            Event::Ready(port) => {
                self.domestic.port = port;
                self.domestic.attempts = 0;
                self.domestic.error.clear();
                self.domestic_tick()
            }
            Event::Down(f) => self.domestic_failure(f),
            Event::Received(from, bytes) => {
                if !self.domestic.online() || from == self.my_id() {
                    return;
                }
                if !self.store.peers.contains_key(&from)
                    && self.domestic_pair_message(&from, &bytes)
                {
                    return;
                }
                let Some(key) = self.store.peers.get(&from).map(|p| p.key.clone()) else {
                    return;
                };
                if let Some(cipher) = bytes.strip_prefix(emqx::RELAY_PREFIX) {
                    if self.mqtt_ready(&from) && self.store.settings.emqx_relay {
                        self.inbound(&from, cipher, None, true);
                    }
                    return;
                }
                let Some(mut v) = self.domestic_decode(&from, &key, &bytes) else {
                    return;
                };
                self.store.meter.charge_emqx(bytes.len());
                self.dirty = true;
                if v["lane"] == 1 {
                    self.secondary_value(&from, &mut v);
                    return;
                }
                if self.cloud_route(&from) {
                    if !self.confirm_domestic_probe(&from, &v) {
                        return;
                    }
                } else if !self.on_domestic(&from) {
                    if field(&v, "t") != "syn" || crypto::raw_id(field(&v, "challenge")).is_err() {
                        return;
                    }
                    self.introduce(&from, true);
                }
                self.peer_value(&from, &key, &mut v)
            }
        }
    }
}
