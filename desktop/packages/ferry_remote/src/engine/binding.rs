use super::*;
use crate::crypto::{raw_id, Ephemeral};
use subtle::ConstantTimeEq;

mod domestic_pair;

const CLOUD_HEAD_START: Duration = Duration::from_secs(3);
const PROBE_LIFETIME: Duration = Duration::from_secs(12);

pub(super) struct Contact {
    pub(super) domestic: bool,
    pub(super) seen: Instant,
    pub(super) ping: Instant,
    local: String,
    remote: String,
    sent: u64,
    received: u64,
    pub(super) domestic_probe: Option<(String, Instant)>,
    pub(super) lane_probe: Option<(String, Instant)>,
    pub(super) lane_seen: Option<Instant>,
    lane_received: u64,
}
impl Contact {
    fn new(domestic: bool, local: String) -> Self {
        Self {
            domestic,
            seen: Instant::now(),
            ping: Instant::now(),
            local,
            remote: String::new(),
            sent: 0,
            received: 0,
            domestic_probe: None,
            lane_probe: None,
            lane_seen: None,
            lane_received: 0,
        }
    }
}
pub(super) struct Pair {
    pub(super) domestic: bool,
    pub(super) guest: String,
    pub(super) retry: Instant,
    pub(super) id: String,
    pub(super) login: Option<Login>,
    host: String,
    token: Key,
    expires: u64,
    code: String,
    phase: String,
    private: Option<Ephemeral>,
    public: String,
    permanent: Option<Key>,
    other: Option<Peer>,
    new_hash: String,
    digits: String,
    proof: String,
    response: String,
    error: String,
    registered: bool,
}
impl Pair {
    pub(super) fn view(&self) -> Value {
        json!({"role":if self.login.is_some(){"join"}else{"host"},"phase":self.phase,"expires":self.expires,"emqx":self.domestic,
   "digits":self.digits,"code":if self.phase=="waiting"{&self.code}else{""},
   "name":self.other.as_ref().map(|p|&p.name),"error":self.error})
    }
    fn new(
        host: String,
        id: String,
        token: Key,
        expires: u64,
        login: Option<Login>,
        code: String,
    ) -> Result<Self> {
        let (private, public) = Ephemeral::generate()?;
        Ok(Self {
            domestic: false,
            guest: String::new(),
            retry: Instant::now(),
            id,
            permanent: login.as_ref().map(|_| Key::new()),
            login,
            host,
            token,
            expires,
            code,
            phase: "waiting".into(),
            private: Some(private),
            public,
            other: None,
            new_hash: String::new(),
            digits: String::new(),
            proof: String::new(),
            response: String::new(),
            error: String::new(),
            registered: false,
        })
    }
    pub(super) fn failed(&self) -> bool {
        matches!(self.phase.as_str(), "expired" | "error")
    }
    fn derive(&mut self, v: &Value) -> Result<()> {
        let pk = field(v, "pk");
        let join = self.login.is_some();
        let (hp, jp) = if join {
            (pk, self.public.as_str())
        } else {
            (self.public.as_str(), pk)
        };
        let auth_hash = if let Some(auth) = &self.permanent {
            auth.hash()
        } else {
            field(v, "hash").to_owned()
        };
        Key::parse(&auth_hash)?;
        let name = label(field(v, "name"));
        let fingerprint = field(v, "fingerprint").to_owned();
        if name.is_empty() || fingerprint.len() > 256 {
            return Err("新设备的名称或身份无效".into());
        }
        let mut transcript = serde_json::to_vec(&(
            "ferry.bind.v1",
            &self.id,
            &self.host,
            hp,
            jp,
            &auth_hash,
            self.token.hash(),
        ))
        .map_err(|_| "配对数据无效")?;
        if self.domestic {
            transcript.extend_from_slice(b"ferry.emqx.pair.v1");
            transcript.extend_from_slice(&raw_id(&self.guest)?);
        }
        let private = self.private.take().ok_or("配对码已经使用")?;
        let material = private.agree(pk, &transcript)?;
        let number = material.derive(&[], b"ferry.sas.v1");
        self.digits = format!(
            "{:06}",
            u64::from_be_bytes(number.0[..8].try_into().unwrap()) % 1_000_000
        );
        self.new_hash = auth_hash;
        self.proof = material.derive(&[], b"ferry.host.proof.v1").hash();
        self.response = material.derive(&[], b"ferry.guest.proof.v1").hash();
        self.other = Some(Peer {
            domestic: self.domestic,
            id: if join {
                self.host.clone()
            } else if self.domestic {
                self.guest.clone()
            } else {
                self.id.clone()
            },
            name,
            fingerprint,
            owner: join && v["owner"] == true,
            key: material.derive(&[], b"ferry.peer.v1"),
            binding: self.id.clone(),
        });
        Ok(())
    }
}

impl Engine {
    pub(super) fn invite(&mut self) -> Result<Value> {
        if !self.connected || self.store.login.is_none() {
            return Err("请先连接私人服务".into());
        }
        if self.pair.is_some() || self.store.admission.is_some() {
            self.deny()
        }
        let me = self.store.login.as_ref().ok_or("服务未绑定")?;
        let id = crypto::id();
        let token = Key::new();
        let expires = now() + 120_000;
        let code = format!(
            "ferry://join/{}/{}/{}/{}/{}",
            me.domain,
            me.id,
            id,
            token.encoded(),
            expires
        );
        let p = Pair::new(me.id.clone(), id, token, expires, None, code.clone())?;
        self.pair = Some(p);
        self.grant_pair()?;
        Ok(json!({"code":code,"expires":expires}))
    }
    pub(super) fn grant_pair(&mut self) -> Result<()> {
        if let Some(p) = self
            .pair
            .as_ref()
            .filter(|p| !p.domestic && p.login.is_none() && !p.failed())
        {
            let hash = p.token.guest_auth(&p.id)?.hash();
            self.hub(json!({"op":"grant","id":p.id,"kind":"pair","hash":hash,"expires":p.expires}));
        }
        Ok(())
    }
    pub(super) fn join(&mut self, code: &str, private_host: Option<&str>) -> Result<()> {
        if self.partition.is_some() && !self.store.settings.enabled {
            return Err("请先在「设置 → 远程互传」开启总开关".into());
        }
        if self.store.login.is_some() || self.deploying.is_some() {
            return Err("本机已有私人服务，请先退出原绑定".into());
        }
        let parts = code
            .trim()
            .strip_prefix("ferry://join/")
            .ok_or("请使用 Ferry 配对码")?
            .split('/')
            .collect::<Vec<_>>();
        let [domain, host, id, key, ts] = parts.as_slice() else {
            return Err("配对码格式不正确".into());
        };
        if !valid_domain(domain) || id == host {
            return Err("配对码中的地址或设备无效".into());
        }
        if let Some(expected) = private_host {
            let expected = expected.trim().to_ascii_lowercase();
            let host = expected
                .strip_prefix("https://")
                .or_else(|| expected.strip_prefix("wss://"))
                .unwrap_or(&expected);
            let host = host.strip_suffix('/').unwrap_or(host);
            if !valid_domain(host) || host != *domain {
                return Err("自建地址须为配对码中的完整域名，不含端口、路径或账户信息".into());
            }
        }
        raw_id(host)?;
        raw_id(id)?;
        let expires = ts.parse::<u64>().map_err(|_| "配对时间无效")?;
        if expires <= now() || expires > now() + 150_000 {
            return Err("配对码已失效，或设备时间不同步".into());
        }
        let token = Key::parse(key)?;
        let login = Login {
            personal: private_host.is_some(),
            domain: (*domain).into(),
            owner: false,
            id: (*id).into(),
            auth: token.guest_auth(id)?,
        };
        self.deny();
        if self.partition.is_none() {
            self.store.settings.enabled = true;
        }
        // A pause on a previous service must not keep a new, explicit invitation offline.
        self.store.settings.cloud_paused = false;
        self.store.provisioning = None;
        self.offline("network", true);
        self.pair = Some(Pair::new(
            (*host).into(),
            (*id).into(),
            token,
            expires,
            Some(login),
            String::new(),
        )?);
        self.error.clear();
        self.dirty = true;
        Ok(())
    }
    pub(super) fn pair_view(&self) -> Option<Value> {
        if let Some(a) = &self.store.admission {
            return Some(
                json!({"role":"host","phase":"activating","emqx":a.peer.domestic,"name":a.peer.name,"digits":"","code":"","expires":a.expires,"error":""}),
            );
        }
        if let Some(a) = &self.store.joining {
            return Some(
                json!({"role":"join","phase":"activating","name":a.host.name,"digits":"","code":"","expires":a.expires,"error":""}),
            );
        }
        self.pair.as_ref().map(Pair::view)
    }
    pub(super) fn deny(&mut self) {
        if let Some(a) = self.store.admission.take() {
            self.dirty = true;
            if a.peer.domestic {
                self.domestic_control(&a.peer.id, &a.token, &json!({"t":"denied"}));
            } else {
                self.queue_revoke(&a.peer.id);
            }
        }
        if self.store.joining.take().is_some() {
            self.dirty = true;
            self.offline("network", true);
        }
        if let Some(p) = self.pair.take() {
            if p.domestic {
                let to = if p.login.is_some() { &p.host } else { &p.guest };
                if !p.failed() && !to.is_empty() {
                    self.domestic_control(to, &p.token, &json!({"t":"denied"}));
                }
                return;
            }
            if p.login.is_some() {
                self.offline("network", true);
            } else {
                self.queue_revoke(&p.id)
            }
        }
    }
    pub(super) fn pair_problem(&mut self, error: &str) {
        let mut join = false;
        if let Some(p) = &mut self.pair {
            p.phase = if p.expires <= now() {
                "expired"
            } else {
                "error"
            }
            .into();
            p.error = error.into();
            p.code.clear();
            p.digits.clear();
            join = p.login.is_some() && !p.domestic
        }
        if join {
            self.socket = None;
            self.connected = false;
            self.generation += 1;
        }
    }
    pub(super) fn expire_pair(&mut self) {
        if (self.connected
            || self
                .store
                .admission
                .as_ref()
                .is_some_and(|a| a.peer.domestic))
            && self
                .store
                .admission
                .as_ref()
                .is_some_and(|a| a.expires <= now())
        {
            self.deny();
            self.error = "配对已过期，请重新生成邀请码".into();
        }
        if self
            .pair
            .as_ref()
            .is_some_and(|p| !p.failed() && p.expires <= now())
        {
            self.pair_problem("配对码已过期，请重新生成")
        }
    }
    pub(super) fn pair_granted(&mut self, id: &str) {
        if let Some(p) = self.pair.as_mut().filter(|p| p.id == id) {
            p.registered = true
        }
    }
    pub(super) fn joining_ready(&mut self, host: &str) {
        let Some(p) = self
            .pair
            .as_ref()
            .filter(|p| !p.domestic && p.login.is_some() && !p.failed())
        else {
            return;
        };
        if p.host != host || p.expires <= now() {
            self.pair_problem("配对码失效或对端身份不匹配");
            return;
        }
        if let Some(key) = p.permanent.as_ref() {
            let req = json!({"t":"join","name":self.name,"fingerprint":self.fingerprint,"hash":key.hash(),"pk":p.public});
            let token = p.token.clone();
            self.sealed(host, &token, &req);
        }
    }
    pub(super) fn pair_message(&mut self, from: &str, cipher: &[u8]) -> bool {
        let Some(p) = self.pair.as_ref().filter(|p| !p.domestic) else {
            return false;
        };
        let expected = if p.login.is_some() { &p.host } else { &p.id };
        if from != expected {
            return false;
        }
        if p.failed() || p.expires <= now() {
            return true;
        }
        let Some(value) = self.decode(from, &p.token, cipher) else {
            return true;
        };
        self.pair_step(from, value)
    }
    fn send_pair(&mut self, p: &Pair, from: &str, v: &Value) {
        if p.domestic {
            self.domestic_control(from, &p.token, v)
        } else if p.login.is_some() {
            self.sealed_from(&p.id, from, &p.token, v)
        } else {
            self.sealed(from, &p.token, v)
        }
    }
    fn pair_step(&mut self, from: &str, value: Value) -> bool {
        let mut p = self.pair.take().unwrap();
        let join = p.login.is_some();
        let result = (|| -> Result<bool> {
            match (join, field(&value, "t")) {
                (_, "denied") if p.domestic => {
                    return Err("对方已取消配对，请重新生成邀请码".into())
                }
                (false, "join") => {
                    if p.other.is_none() {
                        p.derive(&value)?
                    }
                    if p.new_hash != field(&value, "hash") {
                        return Err("配对码已由另一台设备使用".into());
                    }
                    let v = json!({"t":"proof","pk":p.public,"name":self.name,"fingerprint":self.fingerprint,
       "owner":!p.domestic && self.owner(),"proof":p.proof});
                    self.send_pair(&p, from, &v)
                }
                (true, "proof") => {
                    if p.other.is_none() {
                        p.derive(&value)?
                    }
                    if !verified(&p.proof, field(&value, "proof")) {
                        return Err("配对身份验证失败".into());
                    }
                    p.phase = "confirm".into();
                    self.send_pair(&p, from, &json!({"t":"checked","proof":p.response}))
                }
                (false, "checked") => {
                    if !verified(&p.response, field(&value, "proof")) {
                        return Err("配对身份验证失败".into());
                    }
                    p.phase = "confirm".into();
                }
                (true, "approved") if p.phase == "confirm" => {
                    let peer = p.other.as_ref().ok_or("对端不可用")?;
                    let expected = peer.key.derive(&[], b"ferry.accept.v1").hash();
                    if !verified(&expected, field(&value, "proof")) {
                        return Err("原设备未完成授权".into());
                    }
                    if p.domestic {
                        self.save_domestic_peer(peer.clone())?;
                        self.introduce(from, true)
                    } else {
                        self.try_permanent(&p)?;
                    }
                    return Ok(true);
                }
                _ => {}
            }
            Ok(false)
        })();
        if !matches!(result, Ok(true)) {
            self.pair = Some(p);
            if let Err(e) = result {
                self.pair_problem(&e)
            }
        }
        true
    }
    pub(super) fn approve(&mut self) -> Result<()> {
        let p = self.pair.as_ref().ok_or("请先扫码")?;
        if !(if p.domestic {
            self.domestic.online()
        } else {
            self.connected && self.present.contains(&p.id)
        }) || p.login.is_some()
            || p.phase != "confirm"
            || p.expires <= now()
        {
            return Err("请确认对方在线且配对码尚未过期".into());
        }
        let id = p.id.clone();
        let domestic = p.domestic;
        self.store.admission = Some(Admission {
            peer: p.other.clone().ok_or("待绑定设备不可用")?,
            token: p.token.clone(),
            hash: p.new_hash.clone(),
            expires: p.expires,
        });
        self.dirty = true;
        if let Err(e) = self.persist() {
            self.store.admission = None;
            return Err(e);
        }
        self.pair = None;
        if domestic {
            self.domestic.admission_retry = Instant::now();
            self.domestic_pair_tick()
        } else {
            self.resume_admission(&id, false)
        }
        Ok(())
    }
    fn try_permanent(&mut self, p: &Pair) -> Result<()> {
        let mut login = p.login.clone().ok_or("配对凭据不可用")?;
        login.auth = p.permanent.as_ref().ok_or("配对凭据不可用")?.clone();
        self.store.joining = Some(Joining {
            login,
            host: p.other.clone().ok_or("对方身份不可用")?,
            expires: p.expires,
        });
        self.dirty = true;
        if let Err(e) = self.persist() {
            self.store.joining = None;
            return Err(e);
        }
        self.offline("network", true);
        self.error.clear();
        Ok(())
    }
    // A network change can lose the final confirmation. The device already owns
    // the independently generated credential, so a single permanent login can
    // finish the handoff. A revoked or denied invitation still fails closed.
    pub(super) fn recover_confirmation(&mut self) -> bool {
        let Some(p) = self.pair.take() else {
            return false;
        };
        if !p.domestic
            && p.login.is_some()
            && p.phase == "confirm"
            && p.expires > now()
            && self.try_permanent(&p).is_ok()
        {
            return true;
        }
        self.pair = Some(p);
        false
    }
    pub(super) fn finish_join(&mut self, v: &Value) -> bool {
        let Some(join) = self.store.joining.take() else {
            return true;
        };
        if !v["bound"]
            .as_array()
            .is_some_and(|members| members.iter().any(|id| id == &join.host.id))
        {
            self.error = "此邀请码已失效，请重新绑定".into();
            self.offline("network", true);
            return false;
        }
        let id = join.host.id.clone();
        self.store.login = Some(join.login.clone());
        self.store.peers.insert(id.clone(), join.host.clone());
        self.dirty = true;
        if self.persist().is_err() {
            self.store.peers.remove(&id);
            self.store.login = None;
            self.store.joining = Some(join);
            self.offline("network", false);
            return false;
        }
        true
    }
    pub(super) fn resume_admission(&mut self, id: &str, permanent: bool) {
        let Some(a) = self
            .store
            .admission
            .as_ref()
            .filter(|a| !a.peer.domestic && a.peer.id == id)
        else {
            return;
        };
        if !permanent {
            if a.expires > now() && self.present.contains(id) {
                self.hub(json!({"op":"promote","id":id,"hash":a.hash}));
            }
            return;
        }
        let admission = self.store.admission.take().unwrap();
        self.store
            .peers
            .insert(id.to_owned(), admission.peer.clone());
        self.dirty = true;
        if self.persist().is_err() {
            self.store.peers.remove(id);
            self.store.admission = Some(admission);
            self.offline("network", false);
        }
    }
    pub(super) fn promoted(&mut self, id: &str) {
        let Some(a) = self
            .store
            .admission
            .as_ref()
            .filter(|a| !a.peer.domestic && a.peer.id == id && a.expires > now())
        else {
            return;
        };
        #[cfg(test)]
        if std::mem::take(&mut self.interrupt_confirmation) {
            self.online = false;
            self.offline("offline", true);
            return;
        }
        let token = a.token.clone();
        let approval =
            json!({"t":"approved","proof":a.peer.key.derive(&[],b"ferry.accept.v1").hash()});
        self.sealed(id, &token, &approval);
    }
    pub(super) fn ready(&self, id: &str) -> bool {
        self.contacts.get(id).is_some_and(|p| {
            !p.remote.is_empty()
                && if p.domestic {
                    self.domestic.online()
                } else {
                    self.connected
                }
        })
    }
    /// A contact verified by the Worker may also be reachable on the user's
    /// broker. Prove this independently, without replacing the live contact.
    pub(super) fn mqtt_ready(&self, id: &str) -> bool {
        self.domestic.online()
            && self.ready(id)
            && self.contacts.get(id).is_some_and(|c| {
                c.domestic
                    || c.lane_seen
                        .is_some_and(|t| t.elapsed() < Duration::from_secs(75))
            })
    }
    pub(super) fn job_domestic(&self, id: &str) -> bool {
        self.store
            .tasks
            .get(id)
            .is_some_and(|job| match job.line.as_str() {
                "emqx" => true,
                "cloud" => false,
                _ => {
                    self.on_domestic(&job.peer)
                        || self.store.peers.get(&job.peer).is_some_and(|p| p.domestic)
                }
            })
    }
    pub(super) fn check_lane(&mut self, id: &str) {
        let Some(c) = self.contacts.get_mut(id) else {
            return;
        };
        if c.domestic
            || c.remote.is_empty()
            || c.lane_probe.as_ref().is_some_and(|(_, then)| {
                let interval =
                    if c.lane_seen.is_none() && c.seen.elapsed() < Duration::from_secs(15) {
                        4
                    } else {
                        30
                    };
                then.elapsed() < Duration::from_secs(interval)
            })
        {
            return;
        }
        let challenge = crypto::id();
        c.lane_probe = Some((challenge.clone(), Instant::now()));
        self.secondary(id, json!({"t":"laneCheck","challenge":challenge}));
    }
    fn secondary(&mut self, id: &str, mut v: Value) {
        let Some(c) = self.contacts.get_mut(id) else {
            return;
        };
        let Some(peer) = self.store.peers.get(id) else {
            return;
        };
        let key = peer.key.clone();
        c.sent += 1;
        v["sender"] = json!(c.local);
        v["receiver"] = json!(c.remote);
        v["seq"] = json!(c.sent);
        v["lane"] = json!(1);
        self.domestic_control(id, &key, &v);
    }
    pub(super) fn secondary_value(&mut self, id: &str, v: &mut Value) {
        let Some(c) = self.contacts.get_mut(id) else {
            return;
        };
        let seq = v["seq"].as_u64().unwrap_or(0);
        if c.domestic
            || c.remote.is_empty()
            || field(v, "sender") != c.remote
            || field(v, "receiver") != c.local
            || seq <= c.lane_received
        {
            return;
        }
        c.lane_received = seq;
        match field(v, "t") {
            "laneCheck" if raw_id(field(v, "challenge")).is_ok() => {
                self.secondary(id, json!({"t":"laneProof","echo":field(v,"challenge")}));
                self.check_lane(id);
            }
            "laneProof" => {
                if c.lane_probe.as_ref().is_some_and(|(token, t)| {
                    t.elapsed() < PROBE_LIFETIME && field(v, "echo") == token
                }) {
                    let was_offline = c
                        .lane_seen
                        .is_none_or(|t| t.elapsed() >= Duration::from_secs(75));
                    c.lane_seen = Some(Instant::now());
                    if let Some(peer) = self.store.peers.get(id) {
                        self.store
                            .emqx_bindings
                            .insert(id.into(), peer.binding.clone());
                        self.dirty = true;
                    }
                    if was_offline {
                        let pending: Vec<_> = self
                            .store
                            .tasks
                            .values()
                            .filter(|j| {
                                j.peer == id
                                    && j.line == "emqx"
                                    && j.send
                                    && j.phase == Phase::Blocked
                                    && j.reason == "peer"
                            })
                            .map(|j| j.id.clone())
                            .collect();
                        for job in pending {
                            self.restart_task(&job);
                        }
                    }
                }
            }
            _ if field(v, "line") == "emqx" => {
                // The authenticated message itself proves reachability for the reply.
                c.lane_seen = Some(Instant::now());
                self.line_command(id, v, true);
            }
            _ => {}
        }
    }
    fn line_command(&mut self, from: &str, v: &mut Value, domestic: bool) {
        let route = if domestic { "emqx" } else { "cloud" };
        let line = field(v, "line");
        if (!line.is_empty() && line != route)
            || self
                .store
                .tasks
                .get(field(v, "id"))
                .is_some_and(|j| !j.line.is_empty() && j.line != route)
        {
            return;
        }
        self.peer_command(from, v);
    }
    pub(super) fn cloud_present(&mut self, id: &str) {
        if self.store.peers.get(id).is_some_and(|p| !p.domestic) {
            if self.on_domestic(id) {
                self.drop_peer(id);
                self.present.insert(id.into());
            }
            self.introduce(id, false)
        }
    }
    pub(super) fn introduce(&mut self, id: &str, domestic: bool) {
        let Some(peer) = self.store.peers.get(id) else {
            return;
        };
        let key = peer.key.clone();
        let local = crypto::id();
        self.contacts
            .insert(id.to_string(), Contact::new(domestic, local.clone()));
        self.peer_control(id, &key, &json!({"t":"syn","challenge":local}))
    }
    // A Worker can still see the socket from the previous network. Give
    // Cloudflare priority, but do not let presence alone veto an MQTT proof.
    pub(super) fn probe_domestic(&mut self, id: &str, incoming: Option<&str>) {
        let Some(c) = self.contacts.get_mut(id) else {
            return;
        };
        let verified = !c.remote.is_empty();
        if c.domestic || c.seen.elapsed() < CLOUD_HEAD_START || (verified && incoming.is_none()) {
            return;
        }
        let fresh = c
            .domestic_probe
            .as_ref()
            .is_none_or(|(_, sent)| sent.elapsed() >= PROBE_LIFETIME);
        if !fresh && (incoming.is_none() || verified) {
            return;
        }
        let Some(peer) = self.store.peers.get(id) else {
            return;
        };
        let key = peer.key.clone();
        if fresh {
            c.domestic_probe = Some((crypto::id(), Instant::now()));
        }
        let local = c.domestic_probe.as_ref().unwrap().0.clone();
        // A delayed syn must never tear down an established route. Ask for a
        // fresh proof instead. Two healthy cloud peers never answer with proof.
        if fresh {
            self.domestic_control(id, &key, &json!({"t":"syn","challenge":local}));
        }
        if let Some(remote) = incoming.filter(|_| !verified) {
            self.domestic_control(
                id,
                &key,
                &json!({"t":"proof","echo":remote,"challenge":local}),
            );
        }
    }
    pub(super) fn confirm_domestic_probe(&mut self, id: &str, v: &Value) -> bool {
        let challenge = field(v, "challenge");
        if raw_id(challenge).is_err() {
            return false;
        }
        match field(v, "t") {
            "syn" => {
                self.probe_domestic(id, Some(challenge));
                return false;
            }
            "proof" | "connected" => {}
            _ => return false,
        }
        let Some((local, sent)) = self
            .contacts
            .get(id)
            .and_then(|c| c.domestic_probe.as_ref())
        else {
            return false;
        };
        if sent.elapsed() >= PROBE_LIFETIME || field(v, "echo") != local {
            return false;
        }
        let local = local.clone();
        self.drop_peer(id);
        self.contacts
            .insert(id.to_owned(), Contact::new(true, local));
        true
    }
    pub(super) fn receive_peer(&mut self, from: &str, cipher: &[u8]) {
        let Some(key) = self.store.peers.get(from).map(|p| p.key.clone()) else {
            return;
        };
        let Some(mut v) = self.decode(from, &key, cipher) else {
            return;
        };
        self.peer_value(from, &key, &mut v)
    }
    pub(super) fn peer_value(&mut self, from: &str, key: &Key, v: &mut Value) {
        let tag = field(v, "t");
        if tag == "syn"
            && self.contacts.get(from).is_some_and(|c| {
                c.domestic && !c.remote.is_empty() && c.remote != field(v, "challenge")
            })
            && raw_id(field(v, "challenge")).is_ok()
        {
            self.drop_peer(from);
            self.introduce(from, true)
        }
        let Some(c) = self.contacts.get_mut(from) else {
            return;
        };
        if matches!(tag, "syn" | "proof" | "connected") {
            let challenge = field(v, "challenge");
            if raw_id(challenge).is_err() {
                return;
            }
            let local = c.local.clone();
            if tag == "syn" {
                self.peer_control(
                    from,
                    key,
                    &json!({"t":"proof","echo":challenge,"challenge":local}),
                );
                return;
            }
            if field(v, "echo") != local {
                return;
            }
            let new = c.remote.is_empty();
            if !new && c.remote != challenge {
                return;
            }
            c.remote = challenge.into();
            if new {
                c.domestic_probe = None;
                c.seen = Instant::now()
            }
            if tag == "proof" {
                self.peer_control(
                    from,
                    key,
                    &json!({"t":"connected","echo":challenge,"challenge":local}),
                );
            }
            if new {
                if self.on_domestic(from) {
                    if let Some(peer) = self.store.peers.get(from) {
                        self.store
                            .emqx_bindings
                            .insert(from.into(), peer.binding.clone());
                        self.dirty = true;
                    }
                }
                self.send_peer(
                    from,
                    json!({"t":"identity","name":self.name,"fingerprint":self.fingerprint}),
                );
                self.peer_back(from)
            }
            return;
        }
        let seq = v["seq"].as_u64().unwrap_or(0);
        if c.remote.is_empty()
            || field(v, "sender") != c.remote
            || field(v, "receiver") != c.local
            || seq <= c.received
        {
            return;
        }
        c.received = seq;
        c.domestic_probe = None;
        c.seen = Instant::now();
        if tag == "pulse" {
            return;
        }
        if tag == "unbound" && c.domestic && self.store.peers.get(from).is_some_and(|p| p.domestic)
        {
            let _ = self.remove_peer(from, false);
            return;
        }
        if tag == "identity" {
            if let Some(p) = self.store.peers.get_mut(from) {
                let name = label(field(v, "name"));
                if !name.is_empty() {
                    p.name = name
                }
                p.fingerprint = field(v, "fingerprint").chars().take(256).collect();
                self.dirty = true;
            }
        } else {
            self.line_command(from, v, self.on_domestic(from))
        }
    }
    pub(super) fn send_peer(&mut self, id: &str, mut v: Value) {
        if let Some(job) = self
            .store
            .tasks
            .get(field(&v, "id"))
            .filter(|j| j.peer == id && !j.line.is_empty())
        {
            v["line"] = json!(job.line);
            if job.line == "emqx" && !self.on_domestic(id) {
                if self.mqtt_ready(id) {
                    self.secondary(id, v);
                }
                return;
            }
            if job.line == "cloud" && self.on_domestic(id) {
                return;
            }
        }
        let Some(c) = self.contacts.get_mut(id).filter(|c| !c.remote.is_empty()) else {
            return;
        };
        let Some(peer) = self.store.peers.get(id) else {
            return;
        };
        let key = peer.key.clone();
        c.sent += 1;
        v["sender"] = json!(c.local);
        v["receiver"] = json!(c.remote);
        v["seq"] = json!(c.sent);
        self.peer_control(id, &key, &v)
    }
}
fn verified(expected: &str, value: &str) -> bool {
    !expected.is_empty() && bool::from(expected.as_bytes().ct_eq(value.as_bytes()))
}

#[test]
fn domestic_probe_needs_a_fresh_reply_and_does_not_interrupt_live_cloud_contacts() {
    let root = crate::vault::test::dir();
    let mut engine = Engine::new(
        &root,
        Key::new(),
        "local".into(),
        "local".into(),
        Endpoint::default(),
    )
    .unwrap();
    let id = crypto::id();
    let key = Key::new();
    engine.store.peers.insert(
        id.clone(),
        Peer {
            domestic: false,
            id: id.clone(),
            owner: false,
            name: "peer".into(),
            fingerprint: String::new(),
            binding: crypto::id(),
            key: key.clone(),
        },
    );
    engine.connected = true;
    engine.present.insert(id.clone());
    let local = crypto::id();
    let remote = crypto::id();
    engine
        .contacts
        .insert(id.clone(), Contact::new(false, local.clone()));
    engine.probe_domestic(&id, None);
    assert!(engine.contacts[&id].domestic_probe.is_none());
    engine.contacts.get_mut(&id).unwrap().seen -= CLOUD_HEAD_START;
    engine.probe_domestic(&id, None);
    let old = engine.contacts[&id]
        .domestic_probe
        .as_ref()
        .unwrap()
        .0
        .clone();
    let proof = json!({"t":"proof","echo":old,"challenge":remote});
    engine
        .contacts
        .get_mut(&id)
        .unwrap()
        .domestic_probe
        .as_mut()
        .unwrap()
        .1 -= PROBE_LIFETIME;
    assert!(!engine.confirm_domestic_probe(&id, &proof));
    engine.probe_domestic(&id, None);
    assert!(!engine.confirm_domestic_probe(&id, &proof));
    let current = engine.contacts[&id]
        .domestic_probe
        .as_ref()
        .unwrap()
        .0
        .clone();
    engine.peer_value(
        &id,
        &key,
        &mut json!({"t":"proof","echo":local,"challenge":remote}),
    );
    assert!(engine.ready(&id));
    assert!(!engine
        .confirm_domestic_probe(&id, &json!({"t":"proof","echo":current,"challenge":remote})));
    engine.contacts.get_mut(&id).unwrap().seen -= CLOUD_HEAD_START;
    engine.probe_domestic(&id, None);
    assert!(engine.contacts[&id].domestic_probe.is_none());
    assert!(!engine.confirm_domestic_probe(&id, &json!({"t":"syn","challenge":crypto::id()})));
    assert!(engine.ready(&id) && !engine.on_domestic(&id));
    assert!(engine.contacts[&id].domestic_probe.is_some());
    engine.peer_value(
        &id,
        &key,
        &mut json!({"t":"pulse","sender":remote,"receiver":local,"seq":1}),
    );
    assert!(engine.contacts[&id].domestic_probe.is_none());
    assert!(engine.ready(&id) && !engine.on_domestic(&id));
    drop(engine);
    std::fs::remove_dir_all(root).unwrap();
}
