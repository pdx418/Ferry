//! Single owner for device state. Network callbacks and blocking file I/O never mutate it directly.
mod binding;
mod commands;
mod domestic;
mod flow;
mod hub;
mod profiles;
pub(crate) use profiles::Profiles;
mod retry;
mod transfers;
mod web;
use crate::{
    crypto::{self, Key},
    deploy, emqx, files,
    model::*,
    rtc,
    signal::{self, Endpoint, Socket},
    vault::Vault,
    Result,
};
use binding::{Contact, Pair};
use bytes::Bytes;
use flow::{Flow, Transport};
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, HashMap, HashSet, VecDeque},
    path::Path,
    sync::{
        atomic::{AtomicBool, AtomicU8, Ordering},
        Arc,
    },
    time::{Duration, Instant},
};
use tokio::sync::{mpsc, oneshot};
use tokio_tungstenite::tungstenite::Message;
use tokio_util::sync::CancellationToken;
use web::Visitor;
use zeroize::Zeroizing;

#[cfg(test)]
#[derive(Default)]
struct DialTest {
    classic: bool,
    variable: bool,
    lost_proof: bool,
    lose_accept: bool,
    lose_receipt: bool,
    no_hint: bool,
    hint_grants: usize,
    close_at_eof: bool,
    offers: usize,
    probes: usize,
}

pub type Response = oneshot::Sender<Result<Value>>;
pub struct Command {
    pub request: Value,
    pub reply: Response,
}
enum Work {
    Verified(u64, emqx::Config, Result<()>),
    Hash(String, String, Result<Vec<FileEntry>>),
    Prepare(String, String, Result<files::Prepared>),
    Provision(Login, oneshot::Sender<Result<()>>),
    Deploy(Result<()>),
}
struct Deploy {
    workers: bool,
    progress: Arc<AtomicU8>,
    cancel: Arc<AtomicBool>,
    relay: bool,
    reply: Response,
}
impl Deploy {
    fn step(&self) -> &'static str {
        if self.cancel.load(Ordering::Relaxed) {
            return "正在取消部署，核对已创建的资源";
        }
        match self.progress.load(Ordering::Relaxed) {
            1 => "核验部署凭证",
            2 if self.workers => "准备 workers.dev 免费地址",
            2 => "检查域名占用",
            3 => "发布私人服务",
            4 if self.workers => "启用 workers.dev 免费地址",
            4 => "绑定域名和证书",
            5 => "验证私人服务",
            _ => "准备部署",
        }
    }
}

struct FileWork {
    tag: String,
    cancel: CancellationToken,
}
impl Drop for FileWork {
    fn drop(&mut self) {
        self.cancel.cancel()
    }
}
struct Assembly {
    bytes: Vec<u8>,
    when: Instant,
}
struct Pipes {
    domestic: mpsc::Receiver<emqx::Notice>,
    signal: mpsc::Receiver<signal::Signal>,
    rtc: mpsc::Receiver<rtc::Notice>,
    done: mpsc::Receiver<Work>,
}
pub struct Engine {
    domestic: domestic::Domestic,
    vault: Arc<Vault>,
    partition: Option<profiles::Partition>,
    store: Store,
    endpoint: Endpoint,
    local: bool,
    name: String,
    fingerprint: String,
    online: bool,
    mobile: bool,
    excluded_ips: Arc<HashSet<std::net::IpAddr>>,
    route_retries: retry::RouteRetries,
    connected: bool,
    error: String,
    connect_error: Option<signal::ConnectError>,
    socket: Option<Socket>,
    generation: u64,
    reconnect: Instant,
    attempts: u32,
    present: HashSet<String>,
    admin_online: HashSet<String>,
    signal: mpsc::Sender<signal::Signal>,
    rtc: mpsc::Sender<rtc::Notice>,
    done: mpsc::Sender<Work>,
    pipes: Option<Pipes>,
    contacts: HashMap<String, Contact>,
    pair: Option<Pair>,
    visitors: HashMap<String, Visitor>,
    active: HashMap<String, Flow>,
    idle: VecDeque<flow::Idle>,
    pending: HashMap<String, FileWork>,
    deploying: Option<Deploy>,
    controls: VecDeque<Message>,
    manifests: BTreeMap<String, (Vec<u8>, usize)>,
    offers: HashMap<(String, String), Assembly>,
    last_offer: HashMap<String, Instant>,
    dirty: bool,
    saved: Instant,
    roll_at: Instant,
    #[cfg(test)]
    pub(crate) test_cloud: Option<deploy::Cloud>,
    #[cfg(test)]
    force_relay: bool,
    #[cfg(test)]
    drop_ice_offer: bool,
    #[cfg(test)]
    stale_port: Option<u16>,
    #[cfg(test)]
    dial_test: DialTest,
    #[cfg(test)]
    stale_all: bool,
    #[cfg(test)]
    hide_refresh: bool,
    #[cfg(test)]
    interrupt_link: bool,
    #[cfg(test)]
    interrupt_confirmation: bool,
}
impl Engine {
    #[cfg(test)]
    pub fn new(
        root: &Path,
        key: Key,
        name: String,
        fingerprint: String,
        endpoint: Endpoint,
    ) -> Result<Self> {
        let vault = Vault::new(root, key)?;
        let store: Store = vault.load()?;
        Self::restore(Arc::new(vault), None, store, name, fingerprint, endpoint)
    }
    fn restore(
        vault: Arc<Vault>,
        partition: Option<profiles::Partition>,
        mut store: Store,
        name: String,
        fingerprint: String,
        endpoint: Endpoint,
    ) -> Result<Self> {
        store.meter.roll(&month());
        for job in store.tasks.values_mut() {
            if job.phase.pending() {
                job.block("offline")
            } else if job.phase == Phase::Hashing {
                job.set(Phase::Hashing)
            }
        }
        let (tx, rx) = mpsc::channel(256);
        let (tx2, rx2) = mpsc::channel(512);
        let (tx3, rx3) = mpsc::channel(32);
        let (domestic, mailbox) = domestic::Domestic::new();
        #[cfg(test)]
        let local = endpoint.local.is_some();
        #[cfg(not(test))]
        let local = false;
        let mut engine = Self {
            domestic,
            vault,
            partition,
            store,
            endpoint,
            local,
            name,
            fingerprint,
            online: false,
            mobile: false,
            excluded_ips: Arc::default(),
            route_retries: retry::RouteRetries::default(),
            connected: false,
            error: String::new(),
            connect_error: None,
            socket: None,
            generation: 0,
            reconnect: Instant::now(),
            attempts: 0,
            present: HashSet::new(),
            admin_online: HashSet::new(),
            signal: tx,
            rtc: tx2,
            done: tx3,
            pipes: Some(Pipes {
                domestic: mailbox,
                signal: rx,
                rtc: rx2,
                done: rx3,
            }),
            contacts: HashMap::new(),
            pair: None,
            visitors: HashMap::new(),
            active: HashMap::new(),
            idle: VecDeque::new(),
            pending: HashMap::new(),
            deploying: None,
            controls: VecDeque::new(),
            manifests: BTreeMap::new(),
            offers: HashMap::new(),
            last_offer: HashMap::new(),
            dirty: true,
            saved: Instant::now(),
            roll_at: Instant::now(),
            #[cfg(test)]
            test_cloud: None,
            #[cfg(test)]
            force_relay: false,
            #[cfg(test)]
            drop_ice_offer: false,
            #[cfg(test)]
            stale_port: None,
            #[cfg(test)]
            dial_test: Default::default(),
            #[cfg(test)]
            stale_all: false,
            #[cfg(test)]
            hide_refresh: false,
            #[cfg(test)]
            interrupt_link: false,
            #[cfg(test)]
            interrupt_confirmation: false,
        };
        if engine.partition.is_none() {
            engine.persist()?;
        }
        Ok(engine)
    }
    #[cfg(test)]
    pub(crate) fn seed(&mut self, login: Login) {
        self.store.login = Some(login);
        self.dirty = true
    }
    pub fn spawn(self) -> mpsc::Sender<Command> {
        let (tx, rx) = mpsc::channel(32);
        tokio::spawn(self.run(rx));
        tx
    }
    fn persist(&mut self) -> Result<()> {
        if !self.dirty {
            return Ok(());
        }
        match &self.partition {
            Some(p) => p.save(&self.vault, &self.store),
            None => self.vault.save(&self.store),
        }
        .inspect_err(|e| self.error = e.clone())?;
        self.saved = Instant::now();
        self.dirty = false;
        Ok(())
    }
    // A deployment may have reached the Worker before the final local save.
    // Authenticate with the pending service first. MQTT keeps its bound identity
    // until the service has actually acknowledged these credentials.
    fn pending_owner(&self) -> Option<&Login> {
        if self.deploying.is_some() || !self.store.domestic_only {
            return None;
        }
        let current = self.store.login.as_ref()?;
        self.store
            .provisioning
            .as_ref()
            .filter(|p| p.owner && p.id == current.id)
    }
    fn login(&self) -> Option<&Login> {
        self.pair
            .as_ref()
            .filter(|p| !p.failed() && !p.domestic)
            .and_then(|p| p.login.as_ref())
            .or(self.store.joining.as_ref().map(|j| &j.login))
            .or_else(|| self.pending_owner())
            .or(self.store.login.as_ref())
            .or_else(|| {
                self.deploying
                    .is_none()
                    .then_some(self.store.provisioning.as_ref())
                    .flatten()
            })
    }
    fn my_id(&self) -> &str {
        self.login().map(|l| l.id.as_str()).unwrap_or("")
    }
    fn owner(&self) -> bool {
        !self.store.domestic_only && self.store.login.as_ref().is_some_and(|l| l.owner)
    }
    fn view(&self, known_files: &Value) -> Value {
        let state = &self.store;
        let config = &state.settings;
        let domain = state
            .login
            .as_ref()
            .map(|l| l.domain.as_str())
            .unwrap_or("");
        let peers=state.peers.values().map(|p|json!({"id":p.id,"inherited":state.inherited.contains(&p.id),"binding":p.binding,"fingerprint":p.fingerprint,"name":p.name,"owner":p.owner,"online":self.ready(&p.id),"emqx":self.on_domestic(&p.id),"emqxOnly":p.domestic,"cloudOnline":self.ready(&p.id) && !self.on_domestic(&p.id),"emqxOnline":self.mqtt_ready(&p.id),"emqxPaired":state.emqx.is_some() && state.emqx_bindings.get(&p.id)==Some(&p.binding)})).collect::<Vec<_>>();
        let other_members = state
            .members
            .iter()
            .filter(|(id, _)| {
                self.owner() && !state.peers.contains_key(*id) && !state.revoke.contains(*id)
            })
            .map(|(id, name)| json!({"id":id,"name":name,"online":self.admin_online.contains(id)}))
            .collect::<Vec<_>>();
        let error = if !self.error.is_empty() {
            self.error.as_str()
        } else if !self.any_connected() && state.emqx.is_some() && !self.domestic.error.is_empty() {
            self.domestic.error.as_str()
        } else if !self.any_connected() {
            self.connect_error.map_or("", signal::ConnectError::message)
        } else {
            ""
        };
        let mut jobs = state.tasks.values().collect::<Vec<_>>();
        jobs.sort_by_key(|j| std::cmp::Reverse(j.created));
        let links = state
            .links
            .values()
            .map(|l| l.view(domain))
            .collect::<Vec<_>>();
        let mut snapshot = json!({
         "deployed":state.login.is_some(),"enabled":config.enabled,"online":self.online,"mobile":self.mobile,
         "domain":domain,"personal":state.login.as_ref().is_some_and(|l|l.personal),"id":self.my_id(),"owner":self.owner(),"connected":self.any_connected(),
         "cloudConnected":self.connected,"emqxOnly":state.domestic_only,"emqxHost":state.emqx.as_ref().map(|c|c.host.as_str()).unwrap_or(""),
         "emqxConnected":self.domestic.online(),"emqxPort":self.domestic.port,"emqxError":self.domestic.error,
         "emqxChecking":self.domestic.checking(),"emqxRelay":config.emqx_relay,"emqxUsage":state.meter.emqx_usage,
         "emqxLimit":config.emqx_limit,"emqxPaused":config.emqx_paused,"cloudPaused":config.cloud_paused,
         "cloudError":self.connect_error.map_or("",signal::ConnectError::message),
         "allowRelay":config.allow_relay,"allowMobile":config.allow_mobile,"usage":state.meter.usage,"limit":config.limit,
         "directBytes":state.meter.direct,"mobileBytes":state.meter.mobile,"month":state.meter.month,"error":error,
         "deployStep":self.deploying.as_ref().map(Deploy::step).unwrap_or(""),
         "tokenUrl":deploy::token_url(),"workersTokenUrl":deploy::workers_token_url(),"peers":peers,"otherMembers":other_members,"pair":self.pair_view(),
         "links":links
        });
        snapshot["tasks"] = Value::Array(
            jobs.iter()
                .map(|j| {
                    let mut view = j.view(known_files);
                    if j.line.is_empty() {
                        view["line"] = json!(if self.job_domestic(&j.id) {
                            "emqx"
                        } else {
                            "cloud"
                        });
                    }
                    if view["line"] == "cloud" && state.login.as_ref().is_some_and(|l| l.personal) {
                        view["personal"] = json!(true);
                    }
                    view
                })
                .collect(),
        );
        snapshot
    }
    async fn run(mut self, mut commands: mpsc::Receiver<Command>) {
        let mut pipes = self.pipes.take().expect("actor owns its receivers");
        self.recover_hashing();
        let mut idle = tokio::time::interval(Duration::from_millis(250));
        idle.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        let mut stopping = None;
        loop {
            let busy = self.active.values().any(|f| f.wants_send()) || !self.controls.is_empty();
            tokio::select! {
             command=commands.recv(),if stopping.is_none()=>{
              let Some(Command{request,reply})=command else{break};
              let op=field(&request,"op").to_owned();
              if op=="shutdown"{
               if let Some(deploy)=&self.deploying{deploy.cancel.store(true,Ordering::SeqCst)}
               self.cancel_verification();
               stopping=Some(reply);
              }else if op=="configureEmqx"{self.configure_domestic(request,reply)}
              else if op=="deploy"{self.deploy(request,reply)}
              else{
               let result=self.command(request);
               let result=if op!="state"&&result.is_ok(){self.persist().and(result)}else{result};
               let _=reply.send(result);
              }
             },
             Some(msg)=pipes.signal.recv()=>{if msg.generation==self.generation{self.on_signal(msg.message)}},
             Some(msg)=pipes.domestic.recv()=>self.domestic_notice(msg),
             Some(notice)=pipes.rtc.recv()=>self.on_rtc(notice),
             Some(done)=pipes.done.recv()=>self.on_work(done),
             _=idle.tick()=>self.tick(),
             _=tokio::time::sleep(Duration::from_millis(2)),if busy=>{}
            }
            if stopping.is_some() && self.deploying.is_none() {
                break;
            }
            self.flush_controls();
            if self.any_connected() {
                self.pump()
            }
        }
        self.offline("offline", false);
        self.pending.clear();
        self.dirty = true;
        let flushed = self.persist().map(|_| Value::Null);
        drop(self);
        if let Some(response) = stopping {
            let _ = response.send(flushed);
        }
    }
    fn tick(&mut self) {
        if self.roll_at <= Instant::now() {
            let current_month = month();
            if self.store.meter.month != current_month {
                self.store.meter.roll(&current_month);
                self.dirty = true;
                if self.any_connected() {
                    self.review_routes()
                }
            }
            self.roll_at = Instant::now() + Duration::from_secs(20);
            self.store
                .receipts
                .retain(|_, r| now().saturating_sub(r.when) < 90 * 86400000);
            self.offers
                .retain(|_, a| a.when.elapsed() < Duration::from_secs(40));
        }
        self.expire_pair();
        self.expire_web();
        self.domestic_tick();
        if self.online
            && self.store.settings.enabled
            && !self.store.settings.cloud_paused
            && (!self.store.domestic_only || self.pending_owner().is_some())
            && self.socket.is_none()
            && self.reconnect <= Instant::now()
        {
            if let Some(login) = self.login().cloned() {
                self.generation = self.generation.wrapping_add(1);
                self.socket = Some(self.endpoint.connect(
                    login,
                    self.generation,
                    self.signal.clone(),
                ))
            }
        }
        if self.any_connected() {
            self.retry_changed_route();
            self.retry_waiting();
            self.send_manifests();
            self.check_flows();
        }
        if self.dirty && self.saved.elapsed() >= Duration::from_secs(2) {
            let _ = self.persist();
        }
    }
    fn on_work(&mut self, work: Work) {
        match work {
            Work::Verified(tag, config, result) => self.verified_domestic(tag, config, result),
            Work::Provision(login, ack) => {
                let _ = ack.send(self.save_provisioning(login));
            }
            Work::Deploy(result) => self.deployed(result),
            Work::Hash(id, tag, result) => {
                if self.pending.get(&id).is_some_and(|w| w.tag == tag) {
                    self.pending.remove(&id);
                    self.hashed(id, result)
                }
            }
            Work::Prepare(id, tag, result) => {
                if self.pending.get(&id).is_some_and(|w| w.tag == tag) {
                    self.pending.remove(&id);
                    self.prepared(id, result)
                }
            }
        }
    }
    fn fail(&mut self, id: &str, msg: impl Into<String>) {
        let msg = msg.into();
        self.stop_flow(id);
        self.pending.remove(id);
        if let Some(j) = self.store.tasks.get_mut(id) {
            j.fail(msg)
        } else if let Some(l) = self.store.links.get_mut(id) {
            l.error = msg;
            l.active = false
        }
        self.dirty = true
    }
}
