//! The two services have independent identities, contacts, signalling and jobs.
//! Keep one lock and one atomic encrypted commit at the existing data path.
//! A crash during the first upgrade can never install just one half of a binding.
use super::*;
use crate::bridge::request;
use serde::{Deserialize, Serialize};
use std::sync::Mutex;

#[derive(Serialize, Deserialize, Default)]
struct Book {
    cloud: Store,
    emqx: Store,
}

#[derive(Deserialize)]
#[serde(untagged)]
enum Disk {
    Separate(Box<Book>),
    Legacy(Box<Store>),
}
impl Default for Disk {
    fn default() -> Self {
        Self::Separate(Box::default())
    }
}

impl Book {
    fn upgrade(mut cloud: Store) -> Result<Self> {
        let mut emqx = Store::default();
        let old_only = cloud.domestic_only;
        let config = cloud.emqx.take();
        if let Some(c) = &config {
            let old = cloud
                .login
                .as_ref()
                .ok_or("国内线路身份不完整，已保留原配置")?;
            // Keep the old wire ID for existing contacts, never copy a Worker credential.
            emqx.login = Some(if old_only {
                cloud.login.take().unwrap()
            } else {
                Login {
                    domain: c.host.clone(),
                    id: old.id.clone(),
                    auth: Key::new(),
                    owner: false,
                    personal: false,
                }
            });
            emqx.domestic_only = true;
            emqx.emqx = config;
        } else if old_only || cloud.peers.values().any(|p| p.domestic) {
            return Err("国内线路配置不完整，已保留原绑定".into());
        }
        cloud.domestic_only = false;
        emqx.settings = Settings {
            enabled: cloud.settings.enabled,
            allow_mobile: cloud.settings.allow_mobile,
            emqx_paused: cloud.settings.emqx_paused,
            emqx_limit: cloud.settings.emqx_limit,
            emqx_relay: cloud.settings.emqx_relay,
            ..Settings::default()
        };
        cloud.settings.emqx_relay = false;
        cloud.settings.emqx_paused = false;
        emqx.meter.month.clone_from(&cloud.meter.month);
        emqx.meter.emqx_usage = std::mem::take(&mut cloud.meter.emqx_usage);
        if old_only {
            emqx.meter.direct = std::mem::take(&mut cloud.meter.direct);
            emqx.meter.mobile = std::mem::take(&mut cloud.meter.mobile);
        }
        if cloud.admission.as_ref().is_some_and(|a| a.peer.domestic) {
            emqx.admission = cloud.admission.take();
        }
        let proved = std::mem::take(&mut cloud.emqx_bindings);
        for (id, peer) in &cloud.peers {
            if peer.domestic || (emqx.emqx.is_some() && proved.get(id) == Some(&peer.binding)) {
                let mut domestic = peer.clone();
                if !peer.domestic {
                    emqx.inherited.insert(id.clone());
                }
                domestic.domestic = true;
                domestic.owner = false;
                emqx.emqx_bindings.insert(id.clone(), peer.binding.clone());
                emqx.peers.insert(id.clone(), domestic);
            }
        }
        cloud.peers.retain(|_, p| !p.domestic);
        // The native inbox and published-receipt keys stay exactly where +26 left them.
        let was_domestic = |peer: &str| {
            old_only || (emqx.peers.contains_key(peer) && !cloud.peers.contains_key(peer))
        };
        for (id, mut job) in std::mem::take(&mut cloud.tasks) {
            if job.line == "emqx" || (job.line.is_empty() && was_domestic(&job.peer)) {
                job.line = "emqx".into();
                emqx.tasks.insert(id, job);
            } else {
                job.line = "cloud".into();
                cloud.tasks.insert(id, job);
            }
        }
        for (id, receipt) in std::mem::take(&mut cloud.receipts) {
            if was_domestic(&receipt.peer) || emqx.tasks.contains_key(&id) {
                emqx.receipts.insert(id, receipt);
            } else {
                cloud.receipts.insert(id, receipt);
            }
        }
        emqx.index.clone_from(&cloud.index);
        Ok(Self { cloud, emqx })
    }
    fn validate(&self) -> Result<()> {
        let a = &self.cloud;
        let b = &self.emqx;
        if a.emqx.is_some()
            || a.domestic_only
            || a.peers.values().any(|p| p.domestic)
            || !a.inherited.is_empty()
            || !b.links.is_empty()
            || b.inherited.iter().any(|id| !b.peers.contains_key(id))
            || a.tasks.values().any(|job| job.line != "cloud")
            || b.tasks.values().any(|job| job.line != "emqx")
            || b.login.is_some() != b.domestic_only
            || b.emqx.is_some() != b.domestic_only
            || b.peers.values().any(|p| !p.domestic)
            || b.joining.is_some()
            || b.provisioning.is_some()
            || b.login.as_ref().is_some_and(|l| l.owner || l.personal)
        {
            return Err("线路身份与服务不匹配，已保留原配置".into());
        }
        // The transfer ID addresses inbox parts, receipts and client-side save jobs.
        if b.tasks.keys().chain(b.receipts.keys()).any(|id| {
            a.tasks.contains_key(id) || a.links.contains_key(id) || a.receipts.contains_key(id)
        }) {
            return Err("任务标识已被另一线路使用".into());
        }
        Ok(())
    }
}

type Journal = Arc<Mutex<Box<Book>>>;
pub(super) struct Partition {
    journal: Journal,
    pub(super) domestic: bool,
}
impl Partition {
    // Each actor publishes only its own checkpoint. Never write a stale copy of
    // the other actor, or expose an unsuccessful save to the request router.
    pub(super) fn save(&self, vault: &Vault, state: &Store) -> Result<()> {
        let mut book = self.journal.lock().map_err(|_| "远程状态暂时不可用")?;
        fn slot(b: &mut Book, domestic: bool) -> &mut Store {
            if domestic {
                &mut b.emqx
            } else {
                &mut b.cloud
            }
        }
        let previous = std::mem::replace(slot(&mut book, self.domestic), state.clone());
        if let Err(e) = book.validate().and_then(|_| vault.save(&*book)) {
            *slot(&mut book, self.domestic) = previous;
            return Err(e);
        }
        Ok(())
    }
}

pub(crate) struct Profiles {
    pub(crate) cloud: Engine,
    pub(crate) emqx: Engine,
    journal: Journal,
}
impl Profiles {
    pub(crate) fn open(
        root: &Path,
        key: Key,
        name: String,
        fingerprint: String,
        endpoint: Endpoint,
    ) -> Result<Self> {
        let vault = Arc::new(Vault::new(root, key)?);
        let mut book = match vault.load::<Disk>()? {
            Disk::Separate(b) => b,
            Disk::Legacy(old) => Box::new(Book::upgrade(*old)?),
        };
        book.validate()?;
        // If a process stopped between the two global preference updates, recover
        // the more restrictive choice. Route-specific switches never propagate.
        let enabled = book.cloud.settings.enabled && book.emqx.settings.enabled;
        let mobile = book.cloud.settings.allow_mobile && book.emqx.settings.allow_mobile;
        book.cloud.settings.enabled = enabled;
        book.emqx.settings.enabled = enabled;
        book.cloud.settings.allow_mobile = mobile;
        book.emqx.settings.allow_mobile = mobile;
        let journal = Arc::new(Mutex::new(Box::default()));
        let restore = |store, domestic| {
            Engine::restore(
                vault.clone(),
                Some(Partition {
                    journal: journal.clone(),
                    domestic,
                }),
                store,
                name.clone(),
                fingerprint.clone(),
                endpoint.clone(),
            )
        };
        let mut cloud = restore(std::mem::take(&mut book.cloud), false)?;
        let mut emqx = restore(std::mem::take(&mut book.emqx), true)?;
        book.cloud = cloud.store.clone();
        book.emqx = emqx.store.clone();
        vault.save(&*book)?;
        *journal.lock().map_err(|_| "远程状态暂时不可用")? = book;
        cloud.dirty = false;
        emqx.dirty = false;
        Ok(Self {
            cloud,
            emqx,
            journal,
        })
    }
    pub(crate) fn spawn(self) -> mpsc::Sender<Command> {
        let router = Router {
            cloud: self.cloud.spawn(),
            emqx: self.emqx.spawn(),
            journal: self.journal,
        };
        let (tx, mut rx) = mpsc::channel::<Command>(32);
        tokio::spawn(async move {
            while let Some(Command { request: v, reply }) = rx.recv().await {
                let op = field(&v, "op");
                // Network provisioning must not stall state polls, cancellation or the other line.
                if matches!(op, "configureEmqx" | "deploy") {
                    let actor = if op == "configureEmqx" {
                        &router.emqx
                    } else {
                        &router.cloud
                    };
                    if let Err(e) = actor.send(Command { request: v, reply }).await {
                        let _ = e.0.reply.send(Err("线路已停止".into()));
                    }
                    continue;
                }
                let shutdown = op == "shutdown";
                let _ = reply.send(router.route(v).await);
                if shutdown {
                    break;
                }
            }
        });
        tx
    }
}

struct Router {
    cloud: mpsc::Sender<Command>,
    emqx: mpsc::Sender<Command>,
    journal: Journal,
}
impl Router {
    fn target(&self, v: &mut Value) -> Result<bool> {
        let op = field(v, "op");
        let line = field(v, "line");
        let id = field(v, "id");
        let peer = field(v, "peer");
        if !matches!(line, "" | "cloud" | "emqx") {
            return Err("未知线路".into());
        }
        let book = self.journal.lock().map_err(|_| "远程状态暂时不可用")?;
        let domestic = match op {
            "inviteEmqx" | "retryEmqx" | "cancelEmqx" | "permitEmqx" => true,
            "invite" | "cancelDeploy" | "share" | "revoke" => false,
            "join" => {
                let mqtt = field(v, "code").trim().starts_with("ferry://join/emqx/");
                if mqtt && v.get("privateHost").is_some() {
                    return Err("请使用自建服务配对码".into());
                }
                mqtt
            }
            "confirm" | "deny" | "disconnect" | "remove" => {
                if line.is_empty() {
                    return Err("请指定要管理的线路".into());
                }
                // The target actor re-checks the identity and binding at execution time.
                line == "emqx"
            }
            "send" => {
                let domestic = match line {
                    "emqx" => true,
                    "cloud" => false,
                    _ if book.cloud.peers.contains_key(peer) => false,
                    _ if !book.emqx.inherited.contains(peer)
                        && book.emqx.peers.contains_key(peer) =>
                    {
                        true
                    }
                    _ => return Err("请重新选择对应线路的设备".into()),
                };
                let other = if domestic { &book.cloud } else { &book.emqx };
                let client = field(v, "clientId");
                if !client.is_empty()
                    && other
                        .tasks
                        .values()
                        .any(|j| j.send && j.client_id == client)
                {
                    return Err("此任务已绑定另一条线路".into());
                }
                domestic
            }
            "permit" | "accept" | "pause" | "resume" | "cancel" | "reject" | "dismiss"
            | "saved" => book.emqx.tasks.contains_key(id),
            #[cfg(test)]
            "testRelay" | "testDial" | "testFallback" | "testCutLink" => line == "emqx",
            _ => return Err("未知的远程操作".into()),
        };
        if !line.is_empty() && (line == "emqx") != domestic {
            return Err("操作与所选线路不匹配".into());
        }
        if op == "send" && line.is_empty() {
            v["line"] = json!(if domestic { "emqx" } else { "cloud" });
        }
        Ok(domestic)
    }

    async fn route(&self, mut v: Value) -> Result<Value> {
        match field(&v, "op") {
            "state" => {
                let (a, b) = tokio::join!(request(&self.cloud, v.clone()), request(&self.emqx, v));
                Ok(merge(a?, b?))
            }
            "identity" | "network" | "shutdown" => {
                let (a, b) = tokio::join!(request(&self.cloud, v.clone()), request(&self.emqx, v));
                a.and(b)
            }
            "settings" => {
                let mut mqtt = json!({"op":"settings"});
                for key in [
                    "enabled",
                    "allowMobile",
                    "emqxPaused",
                    "emqxRelay",
                    "emqxLimit",
                ] {
                    if let Some(value) = v.get(key) {
                        mqtt[key] = value.clone();
                        if key.starts_with("emqx") {
                            v.as_object_mut().unwrap().remove(key);
                        }
                    }
                }
                if v.as_object().is_some_and(|m| m.len() > 1) {
                    request(&self.cloud, v).await?;
                }
                if mqtt.as_object().is_some_and(|m| m.len() > 1) {
                    request(&self.emqx, mqtt).await?;
                }
                Ok(Value::Null)
            }
            _ => {
                let target = if self.target(&mut v)? {
                    &self.emqx
                } else {
                    &self.cloud
                };
                request(target, v).await
            }
        }
    }
}

fn merge(mut cloud: Value, mut mqtt: Value) -> Value {
    let only = cloud["deployed"] != true && mqtt["deployed"] == true;
    cloud["emqxOnly"] = json!(only);
    cloud["cloudId"] = cloud["id"].clone();
    cloud["emqxId"] = mqtt["id"].clone();
    cloud["cloudPair"] = cloud["pair"].clone();
    cloud["emqxPair"] = mqtt["pair"].take();
    if cloud["pair"].is_null() {
        cloud["pair"] = cloud["emqxPair"].clone();
    }
    cloud["connected"] = json!(cloud["cloudConnected"] == true || mqtt["emqxConnected"] == true);
    if only {
        cloud["deployed"] = json!(true);
        cloud["id"] = mqtt["id"].take();
        cloud["domain"] = mqtt["domain"].take();
        cloud["enabled"] = mqtt["enabled"].take();
    }
    for key in [
        "emqxConnected",
        "emqxHost",
        "emqxPort",
        "emqxError",
        "emqxChecking",
        "emqxRelay",
        "emqxUsage",
        "emqxLimit",
        "emqxPaused",
    ] {
        cloud[key] = mqtt[key].take();
    }
    for key in ["directBytes", "mobileBytes"] {
        cloud[key] = json!(cloud[key]
            .as_u64()
            .unwrap_or(0)
            .saturating_add(mqtt[key].as_u64().unwrap_or(0)));
    }
    if cloud["connected"] == true && cloud["error"] == cloud["cloudError"] {
        cloud["error"] = json!("");
    }
    if cloud["error"] == "" && (cloud["connected"] != true || mqtt["error"] != cloud["emqxError"]) {
        cloud["error"] = mqtt["error"].take();
    }
    for key in ["peers", "tasks"] {
        let personal = cloud["personal"] == true;
        let a = cloud[key].as_array_mut().expect("engine list");
        let b = mqtt[key].as_array_mut().expect("engine list");
        if key == "peers" {
            for p in a.iter_mut() {
                p["line"] = json!("cloud");
                p["personal"] = json!(personal);
            }
            for p in b.iter_mut() {
                p["line"] = json!("emqx");
            }
        }
        a.append(b);
        if key == "tasks" {
            a.sort_by_key(|job| std::cmp::Reverse(job["created"].as_u64().unwrap_or(0)));
        }
    }
    cloud
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::vault::test::dir;
    use std::fs;

    #[test]
    fn only_current_proofs_move_to_the_domestic_service() {
        let mut old = Store {
            login: Some(Login {
                domain: "example.invalid".into(),
                id: crypto::id(),
                auth: Key::new(),
                owner: true,
                personal: false,
            }),
            emqx: Some(
                crate::emqx::Config::parse(&mut json!({
                    "host":"demo.ala.cn-hangzhou.emqxsl.cn","user":"fixture","password":"local-only"
                }))
                .unwrap(),
            ),
            ..Store::default()
        };
        for id in ["no_proof", "stale", "both", "mqtt"] {
            let p = Peer {
                id: id.into(),
                binding: crypto::id(),
                name: "sample".into(),
                fingerprint: String::new(),
                owner: false,
                domestic: id == "mqtt",
                key: Key::new(),
            };
            if id == "both" || id == "stale" {
                old.emqx_bindings.insert(
                    id.into(),
                    if id == "stale" {
                        crypto::id()
                    } else {
                        p.binding.clone()
                    },
                );
            }
            old.peers.insert(id.into(), p);
        }
        old.settings.enabled = false;
        old.settings.emqx_paused = true;
        old.settings.emqx_limit = 251_000_000;
        old.meter.emqx_usage = 1002;
        old.meter.usage = 3900;
        let book = Book::upgrade(old).unwrap();
        book.validate().unwrap();
        assert_eq!(book.emqx.peers.len(), 2);
        assert_eq!(book.cloud.peers.len(), 3);
        assert!(!book.cloud.peers.contains_key("mqtt"));
        assert!(book.emqx.peers.contains_key("mqtt") && book.emqx.inherited.contains("both"));
        assert!(!book.emqx.peers.contains_key("stale"));
        assert!(!book.emqx.login.unwrap().owner && book.cloud.login.unwrap().owner);
        assert!(!book.emqx.settings.enabled && book.emqx.settings.emqx_paused);
        assert_eq!(book.emqx.settings.emqx_limit, 251_000_000);
        assert_eq!(book.emqx.meter.emqx_usage, 1002);
        assert_eq!(book.cloud.meter.usage, 3900);
    }

    #[test]
    fn incomplete_legacy_state_is_not_overwritten() {
        let root = dir();
        let key = Key::new();
        let vault = Vault::new(&root, key.clone()).unwrap();
        let broken = Store {
            domestic_only: true,
            ..Store::default()
        };
        vault.save(&broken).unwrap();
        drop(vault);
        let file = root.join("state.v1");
        let old = fs::read(&file).unwrap();
        assert!(Profiles::open(
            &root,
            key,
            "test".into(),
            String::new(),
            Endpoint::default()
        )
        .is_err());
        assert!(fs::read(file).unwrap() == old);
        fs::remove_dir_all(root).unwrap();
    }
}
