//! Only these records are persisted, and only inside Vault. Never serialize a Store directly to FFI.
use crate::{
    crypto::{self, Key},
    Result,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{BTreeMap, BTreeSet};

pub const GB: u64 = 1_000_000_000;
pub const MAX_TEXT: usize = 65536;
pub const MAX_FILES: usize = 20000;
pub const MAX_MANIFEST: usize = 8 * 1024 * 1024;
pub const MAX_SIZE: u64 = (1u64 << 53) - 1; // also exactly representable in browser download progress

pub fn now() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}
pub fn month() -> String {
    let n = time::OffsetDateTime::now_utc();
    format!("{:04}-{:02}", n.year(), n.month() as u8)
}
pub fn field<'a>(v: &'a Value, key: &str) -> &'a str {
    v[key].as_str().unwrap_or_default()
}
pub fn integer(v: &Value, key: &str) -> Result<u64> {
    v[key].as_u64().ok_or_else(|| format!("参数 {key} 无效"))
}
pub fn label(s: &str) -> String {
    s.chars()
        .filter(|c| {
            !c.is_control() && !matches!(*c,'\u{202a}'..='\u{202e}'|'\u{2066}'..='\u{2069}')
        })
        .take(80)
        .collect::<String>()
        .trim()
        .to_owned()
}
pub fn valid_domain(s: &str) -> bool {
    s.len() <= 253
        && s.is_ascii()
        && s.split('.').count() >= 3
        && s.split('.').all(|x| {
            !x.is_empty()
                && x.len() <= 63
                && !x.starts_with('-')
                && !x.ends_with('-')
                && x.bytes()
                    .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
        })
        && s.rsplit('.')
            .next()
            .is_some_and(|x| x.len() >= 2 && x.bytes().any(|b| b.is_ascii_lowercase()))
        && url::Host::parse(s).is_ok_and(|h| matches!(h,url::Host::Domain(ref name) if name==s))
}
#[derive(Clone, Serialize, Deserialize)]
pub struct Login {
    #[serde(default)]
    pub personal: bool,
    pub domain: String,
    pub id: String,
    pub auth: Key,
    pub owner: bool,
}
#[derive(Clone, Serialize, Deserialize)]
pub struct Peer {
    /// This relationship was confirmed locally, not issued by a Cloudflare roster.
    #[serde(default)]
    pub domestic: bool,
    pub id: String,
    pub name: String,
    pub fingerprint: String,
    pub owner: bool,
    pub key: Key,
    pub binding: String,
}
#[derive(Clone, Serialize, Deserialize, Default)]
pub struct FileEntry {
    pub name: String,
    pub size: u64,
    pub mime: String,
    pub sha256: String,
    pub path: String,
    pub duplicate: bool,
    /// For incoming files, committed prefix is written only after flushing the same handle.
    pub prefix: u64,
    pub prefix_hash: String,
    pub modified: Option<u64>,
}
impl FileEntry {
    pub fn view(&self) -> Value {
        json!({"name":self.name,"size":self.size,"mime":self.mime,"sha256":self.sha256,"path":self.path,"duplicate":self.duplicate})
    }
    pub fn meta(&self) -> FileInfo {
        FileInfo {
            name: self.name.clone(),
            size: self.size,
            mime: self.mime.clone(),
            sha256: self.sha256.clone(),
        }
    }
}
#[derive(Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct FileInfo {
    pub name: String,
    pub size: u64,
    pub mime: String,
    pub sha256: String,
}
impl From<FileInfo> for FileEntry {
    fn from(m: FileInfo) -> Self {
        Self {
            name: m.name,
            size: m.size,
            mime: m.mime,
            sha256: m.sha256,
            ..Default::default()
        }
    }
}
#[derive(Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct Manifest {
    pub id: String,
    pub kind: String,
    pub text_size: u64,
    pub text_hash: String,
    pub files: Vec<FileInfo>,
}
impl Manifest {
    pub fn total(&self) -> Result<u64> {
        self.files.iter().try_fold(self.text_size, |size, f| {
            size.checked_add(f.size)
                .filter(|n| *n <= MAX_SIZE)
                .ok_or_else(|| "发送内容过大".into())
        })
    }
}
#[derive(Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Debug)]
#[serde(rename_all = "camelCase")]
pub enum Phase {
    Hashing,
    Waiting,
    Incoming,
    Verifying,
    Connecting,
    Transferring,
    Paused,
    Blocked,
    Received,
    Done,
    Rejected,
    Cancelled,
    Failed,
}
impl Phase {
    pub fn terminal(self) -> bool {
        matches!(self, Self::Done | Self::Rejected | Self::Cancelled)
    }
    pub fn pending(self) -> bool {
        !self.terminal()
            && !matches!(
                self,
                Self::Received | Self::Hashing | Self::Failed | Self::Incoming | Self::Paused
            )
    }
}
#[derive(Serialize, Deserialize, Clone)]
pub struct Job {
    pub id: String,
    pub client_id: String,
    pub peer: String,
    pub name: String,
    pub send: bool,
    pub phase: Phase,
    pub kind: String,
    pub files: Vec<FileEntry>,
    #[serde(skip, default = "crypto::id")]
    pub file_set: String,
    pub text: String,
    pub text_size: u64,
    pub text_hash: String,
    pub created: u64,
    pub total: u64,
    pub done: u64,
    pub skipped: u64,
    pub accepted: bool,
    // Identifies the specific pause which the user chose to release. A later
    // independent pause must not be undone by a delayed retry after reconnect.
    #[serde(default)]
    pub hold: String,
    #[serde(default)]
    pub resume_pending: bool,
    pub error: String,
    pub reason: String,
    #[serde(skip)]
    pub mapping: Option<crate::rtc::Mapping>,
    /// Keep the observed route on receipts across restarts. No transfer grant is persisted.
    #[serde(default)]
    pub route: String,
    /// Explicit choice is durable across restarts. Old jobs keep automatic negotiation.
    #[serde(default)]
    pub line: String,
    #[serde(skip)]
    pub allow_emqx_once: bool,
    #[serde(skip)]
    pub allow_relay: bool,
    #[serde(skip)]
    pub allow_mobile: bool,
    #[serde(skip)]
    pub speed: u64,
}
impl Job {
    pub fn new(peer: &Peer, manifest: Manifest, send: bool) -> Result<Self> {
        let total = manifest.total()?;
        Ok(Self {
            id: manifest.id,
            client_id: String::new(),
            peer: peer.id.clone(),
            name: peer.name.clone(),
            send,
            phase: if send {
                Phase::Hashing
            } else {
                Phase::Incoming
            },
            kind: manifest.kind,
            files: manifest.files.into_iter().map(FileEntry::from).collect(),
            file_set: crypto::id(),
            text: String::new(),
            text_size: manifest.text_size,
            text_hash: manifest.text_hash,
            created: now(),
            total,
            done: 0,
            skipped: 0,
            accepted: false,
            hold: String::new(),
            resume_pending: false,
            mapping: None,
            error: String::new(),
            reason: String::new(),
            route: String::new(),
            line: String::new(),
            allow_emqx_once: false,
            allow_relay: false,
            allow_mobile: false,
            speed: 0,
        })
    }
    pub fn manifest(&self) -> Manifest {
        Manifest {
            id: self.id.clone(),
            kind: self.kind.clone(),
            text_size: self.text_size,
            text_hash: self.text_hash.clone(),
            files: self.files.iter().map(FileEntry::meta).collect(),
        }
    }
    pub fn set(&mut self, p: Phase) {
        self.phase = p;
        self.mapping = None;
        if p.terminal() || matches!(p, Phase::Paused | Phase::Received | Phase::Failed) {
            self.resume_pending = false;
        }
        self.error.clear();
        self.reason.clear();
        if p != Phase::Transferring {
            self.speed = 0
        }
        if matches!(p, Phase::Waiting | Phase::Connecting | Phase::Verifying) {
            self.route.clear()
        }
    }
    pub fn block(&mut self, reason: &str) {
        self.set(Phase::Blocked);
        self.reason = reason.into()
    }
    pub fn fail(&mut self, msg: impl Into<String>) {
        self.set(Phase::Failed);
        self.error = msg.into()
    }
    pub fn view(&self, known: &Value) -> Value {
        let mut snapshot = json!({
         "id":self.id,"clientId":self.client_id,"peer":self.peer,"name":self.name,"direction":if self.send{"send"}else{"receive"},
         "kind":self.kind,"phase":self.phase,"route":self.route,"line":self.line,"text":self.text,"textSize":self.text_size,"created":self.created,
         "total":self.total,"done":self.done,"speed":self.speed,"skipped":self.skipped,"reason":self.reason,"error":self.error,
         "fileSet":self.file_set
        });
        if let Some(mapping) = self.mapping {
            snapshot["mapping"] = json!(mapping);
        }
        // The caller explicitly acknowledges a prior immutable list. A random local
        // revision also invalidates all cached paths on restart or after rehashing.
        if field(known, &self.id) != self.file_set {
            snapshot["files"] = Value::Array(self.files.iter().map(FileEntry::view).collect());
        }
        snapshot
    }
}
#[derive(Serialize, Deserialize, Clone)]
pub struct Link {
    pub id: String,
    pub client_id: String,
    pub file: FileEntry,
    pub key: Key,
    pub pin: String,
    pub expires: u64,
    pub left: u64,
    pub times: u64,
    pub revoked: bool,
    pub error: String,
    pub denied: u32,
    pub retry_after: u64,
    /// A short lease for the same browser to re-fetch the last byte if the route is lost at EOF.
    #[serde(default)]
    pub resume_id: String,
    #[serde(default)]
    pub resume_until: u64,
    #[serde(skip)]
    pub done: u64,
    #[serde(skip)]
    pub route: String,
    #[serde(skip)]
    pub reason: String,
    #[serde(skip)]
    pub registered: bool,
    #[serde(skip)]
    pub active: bool,
    #[serde(skip)]
    pub permission_scope: String,
    #[serde(skip)]
    pub allow_relay: bool,
    #[serde(skip)]
    pub allow_mobile: bool,
}
impl Link {
    // A browser creates a new resume ID for every download, but keeps it on route changes.
    pub fn consent_for(&mut self, resume: &str) {
        if resume.is_empty() || self.permission_scope != resume {
            self.allow_mobile = false;
            self.allow_relay = false;
            self.permission_scope = resume.to_owned();
        }
    }
    pub fn state(&self) -> &'static str {
        if self.revoked {
            "revoked"
        } else if self.expires <= now() {
            "expired"
        } else if self.left == 0 && !self.active {
            "empty"
        } else if !self.error.is_empty() {
            "failed"
        } else if !self.registered || self.file.sha256.is_empty() {
            "preparing"
        } else if self.active {
            "downloading"
        } else {
            "ready"
        }
    }
    pub fn valid(&self) -> bool {
        !self.revoked
            && self.expires > now()
            && (self.left > 0 || self.resume_until > now() || self.active)
            && self.error.is_empty()
    }
    pub fn resumed(&self, token: &str) -> bool {
        self.resume_until > now() && !token.is_empty() && token == self.resume_id
    }
    pub fn view(&self, domain: &str) -> Value {
        let usable = matches!(self.state(), "ready" | "downloading");
        json!({"id":self.id,"clientId":self.client_id,"url":if usable{format!("https://{domain}/s/{}#{}",self.id,self.key.encoded())}else{String::new()},
  "pin":if usable{self.pin.as_str()}else{""},"name":self.file.name,"path":self.file.path,"size":self.file.size,"expires":self.expires,
  "left":self.left,"times":self.times,"retainSource":self.valid(),"state":self.state(),"error":self.error,"reason":self.reason,"done":self.done,"route":self.route})
    }
}

#[derive(Serialize, Deserialize, Clone)]
pub struct Settings {
    #[serde(default)]
    pub emqx_relay: bool,
    #[serde(default = "default_emqx_limit")]
    pub emqx_limit: u64,
    #[serde(default)]
    pub emqx_paused: bool,
    #[serde(default)]
    pub cloud_paused: bool,
    pub enabled: bool,
    pub allow_relay: bool,
    pub allow_mobile: bool,
    pub limit: u64,
    pub pending_limit: Option<u64>,
}
fn default_emqx_limit() -> u64 {
    250_000_000
}
impl Default for Settings {
    fn default() -> Self {
        Self {
            enabled: true,
            allow_relay: false,
            allow_mobile: false,
            emqx_relay: false,
            emqx_limit: default_emqx_limit(),
            emqx_paused: false,
            cloud_paused: false,
            limit: 5 * GB,
            pending_limit: None,
        }
    }
}
#[derive(Serialize, Deserialize, Clone, Default)]
pub struct Meter {
    /// Device-local estimate for messages observed on this deployment, both broker legs.
    #[serde(default)]
    pub emqx_usage: u64,
    pub usage: u64,
    pub direct: u64,
    pub mobile: u64,
    pub month: String,
}
impl Meter {
    pub fn charge_emqx(&mut self, ciphertext: usize) {
        self.emqx_usage = self
            .emqx_usage
            .saturating_add(crate::emqx::charge(ciphertext));
    }
    pub fn roll(&mut self, month: &str) {
        if self.month != month {
            *self = Self {
                month: month.into(),
                ..Default::default()
            }
        }
    }
    pub fn count(&mut self, bytes: u64, relay: bool, mobile: bool) {
        if !relay {
            self.direct = self.direct.saturating_add(bytes)
        }
        if mobile {
            self.mobile = self.mobile.saturating_add(bytes)
        }
    }
}
#[derive(Serialize, Deserialize, Clone)]
pub struct Receipt {
    pub peer: String,
    pub phase: Phase,
    pub when: u64,
}
/// The host has approved this specific public identity. It does not become a send target
/// until the invitee actually signs in with its permanent credential.
#[derive(Serialize, Deserialize, Clone)]
pub struct Admission {
    pub peer: Peer,
    pub token: Key,
    pub hash: String,
    pub expires: u64,
}
#[derive(Serialize, Deserialize, Clone)]
pub struct Joining {
    pub login: Login,
    pub host: Peer,
    pub expires: u64,
}
#[derive(Serialize, Deserialize, Default, Clone)]
pub struct Store {
    /// A +26 Cloudflare binding that also proved ownership over MQTT. Its
    /// unsuffixed outbox and receive permissions belong to the cloud only.
    #[serde(default, skip_serializing_if = "BTreeSet::is_empty")]
    pub inherited: BTreeSet<String>,
    #[serde(default)]
    pub emqx: Option<crate::emqx::Config>,
    #[serde(default)]
    pub domestic_only: bool,
    #[serde(default)]
    pub admission: Option<Admission>,
    #[serde(default)]
    pub joining: Option<Joining>,
    pub login: Option<Login>,
    #[serde(default)]
    pub provisioning: Option<Login>,
    pub peers: BTreeMap<String, Peer>,
    #[serde(default)]
    pub emqx_bindings: BTreeMap<String, String>,
    #[serde(default)]
    pub members: BTreeMap<String, String>,
    pub settings: Settings,
    pub meter: Meter,
    pub tasks: BTreeMap<String, Job>,
    pub links: BTreeMap<String, Link>,
    pub index: BTreeMap<String, String>,
    pub receipts: BTreeMap<String, Receipt>,
    pub revoke: BTreeSet<String>,
}

#[cfg(test)]
#[test]
fn receipt_records_route_but_not_temporary_permissions() {
    let peer = Peer {
        id: crypto::id(),
        name: "device".into(),
        fingerprint: String::new(),
        key: Key::new(),
        binding: crypto::id(),
        domestic: true,
        owner: false,
    };
    let manifest = Manifest {
        id: crypto::id(),
        kind: "files".into(),
        text_hash: String::new(),
        text_size: 0,
        files: vec![],
    };
    let mut job = Job::new(&peer, manifest, true).unwrap();
    job.line = "emqx".into();
    job.route = "relay".into();
    job.allow_emqx_once = true;
    job.allow_mobile = true;
    job.allow_relay = true;
    job.set(Phase::Done);
    let mut encoded = serde_json::to_value(&job).unwrap();
    let restored: Job = serde_json::from_value(encoded.clone()).unwrap();
    assert_eq!(restored.route, "relay");
    assert_eq!(restored.line, "emqx");
    assert!(!restored.allow_emqx_once && !restored.allow_mobile && !restored.allow_relay);
    encoded.as_object_mut().unwrap().remove("route");
    let legacy: Job = serde_json::from_value(encoded).unwrap();
    assert!(legacy.route.is_empty());
}
