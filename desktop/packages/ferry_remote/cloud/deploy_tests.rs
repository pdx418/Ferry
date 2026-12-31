use super::*;
use std::sync::Mutex;
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    net::TcpListener,
};

const ACCOUNT: &str = "abaabaabaabaabaabaabaabaabaabaab";
const ZONE: &str = "33333333333333333333333333333333";
const WORKER: &str = "44444444444444444444444444444444";
const BINDING: &str = "55555555555555555555555555555555";
const DOMAIN: &str = "ferry.example.org";
const TOKEN: &str = "this-is-an-inert-test-marker-0001";
const OWNER: &str = "AAAAAAAAAAAAAAAAAAAAAA";
const HASH: &str = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";

fn target<'a>(cancelled: &'a AtomicBool, progress: &'a AtomicU8) -> Target<'a> {
    Target {
        account: ACCOUNT,
        zone: Some(ZONE),
        domain: DOMAIN,
        owner: OWNER,
        hash: HASH,
        cancelled,
        progress,
    }
}

#[test]
fn token_template_uses_read_scope_except_worker_creation() {
    let url = url::Url::parse(&token_url()).unwrap();
    assert_eq!(
        url.origin().ascii_serialization(),
        "https://dash.cloudflare.com"
    );
    assert_eq!(url.path(), "/profile/api-tokens");
    let query: std::collections::HashMap<_, _> = url.query_pairs().collect();
    assert_eq!(query["accountId"], "*");
    assert_eq!(query["zoneId"], "all");
    let permissions: Value = serde_json::from_str(&query["permissionGroupKeys"]).unwrap();
    assert_eq!(
        permissions,
        json!([
            {"key":"workers_scripts","type":"edit"}, {"key":"zone","type":"read"},
            {"key":"dns","type":"read"}, {"key":"workers_routes","type":"read"}
        ])
    );
    assert!(Cloud::new("an-invalid-value\r\nAuthorization: abc").is_err());
}

#[test]
fn validation_rejects_malformed_hosts_and_recognizes_wildcard_routes() {
    for bad in [
        "",
        "example",
        "*.example.org",
        "-a.example.org",
        "ok-.example.org",
        "u@example.org",
        "a.example.org:8080",
        "a.example.org/other",
        "127.0.0.1",
        "a..org",
        "a.example.org.",
        "a.Example.org",
    ] {
        assert!(!hostname(bad), "{bad}");
    }
    assert!(hostname("xn--abc.example.org"));
    for pattern in [
        "https://ferry.example.org/private/*",
        "*.example.org/*",
        "*example.org/*",
        "FERRY.example.org/*",
    ] {
        assert!(route_matches(pattern, DOMAIN));
    }
    for pattern in [
        "example.org/*",
        "*.foo.example.org/*",
        "ferry.example.org.test/*",
    ] {
        assert!(!route_matches(pattern, DOMAIN));
    }
    let stop = AtomicBool::new(false);
    let progress = AtomicU8::new(0);
    let mut t = target(&stop, &progress);
    assert!(t.validate().is_ok());
    t.account = "../other";
    assert!(t.validate().is_err());
    assert!(!canonical("AAAAAAAAAAAAAAAAAAAAAB", 16));
}

#[test]
fn embedded_worker_contains_the_whole_receiver_and_sqlite_migration() {
    let cancelled = AtomicBool::new(false);
    let progress = AtomicU8::new(0);
    let target = target(&cancelled, &progress);
    let initial = target.version("unique", Publication::Migrate);
    let v = target.version("unique", Publication::Bind);
    assert_eq!(
        initial["migrations"]["new_sqlite_classes"],
        json!(["FerryRoom"])
    );
    assert!(initial.get("bindings").is_none());
    assert_eq!(initial["modules"], v["modules"]);
    assert!(v.get("migrations").is_none());
    assert_eq!(v["bindings"][0]["class_name"], "FerryRoom");
    assert_eq!(v["bindings"][4]["type"], "secret_text");
    let modules: std::collections::HashMap<_, _> = v["modules"]
        .as_array()
        .unwrap()
        .iter()
        .map(|m| {
            let name = m["name"].as_str().unwrap();
            let decoded = STANDARD
                .decode(m["content_base64"].as_str().unwrap())
                .unwrap();
            (name, String::from_utf8(decoded).unwrap())
        })
        .collect();
    assert_eq!(modules.len(), 9);
    assert!(modules["worker.mjs"].contains("export class FerryRoom"));
    assert!(modules["page.txt"].contains("/receiver.mjs"));
    assert!(modules["receiver.txt"].contains("AES-GCM"));
    assert_eq!(modules["codec.mjs"], modules["codec.txt"]);
    assert!(modules["digest.txt"].contains("FileDigest"));
    assert!(modules["icon.txt"].contains("<svg"));
    assert!(!v.to_string().contains(TOKEN));
}

#[derive(Clone, Copy, PartialEq)]
enum Case {
    Normal,
    Dns,
    Route,
    TakenOnSecondCheck,
    NameConflict,
    CancelCreated,
    CancelMigrated,
    BindRefused,
    DeploymentRefused,
    CancelBound,
    Redirect,
    Refuse,
    NoExpiry,
    Expired,
    WorkerEdited,
    Reassigned,
    WrongService,
    DomainOccupied,
    CancelHealth,
    BadToken,
    NoRights,
    EmptyAccounts,
    PagedAccounts,
    BadAccount,
    IncompletePage,
    FirstUse,
    ConcurrentSetup,
    SetupRejected,
    NoSubdomainRights,
    UnrelatedNotFound,
    InvalidLabel,
    Renamed,
    CancelRegistered,
    RouteMismatch,
    RouteRejected,
    CancelEnabled,
    HealthForbidden,
    EntryUnavailable,
    Engine,
}

#[derive(Default)]
struct History {
    paths: Vec<String>,
    steps: Vec<u8>,
    worker_name: String,
    instance: String,
    migrations: usize,
    deployments: usize,
    attached: bool,
    owner_id: String,
    owner_hash: String,
    address: String,
    prefix: String,
    lookups: usize,
    activated: bool,
    workers: bool,
    checks: usize,
}

fn ok(value: Value) -> (u16, Value) {
    (200, json!({"success":true, "result":value}))
}

// Only the localhost HTTP transport is simulated. The production request code,
// payload serialization, credential scoping, status checks and cleanup run unchanged.
fn route(
    case: Case,
    key: &str,
    body: Value,
    history: &mut History,
    cancel: &AtomicBool,
) -> (u16, Value) {
    let zone = json!({"id":ZONE, "name":"example.org","status":"active","account":{"id":ACCOUNT,"name":"测试账号"}});
    let workers = format!("/accounts/{ACCOUNT}/workers");
    let worker = format!("{workers}/workers/{WORKER}");
    let managed =
        json!({"name":history.worker_name,"id":WORKER,"tags":["ferry",history.worker_name]});
    let binding =
        json!({"id":BINDING,"zone_id":ZONE,"hostname":DOMAIN,"service":history.worker_name});
    if key == "GET /entry-check" {
        return (
            if case == Case::EntryUnavailable {
                503
            } else {
                301
            },
            Value::Null,
        );
    }
    if key == "GET /user/tokens/verify" {
        return match case {
            Case::Redirect => (302, json!({"success":false})),
            Case::BadToken => (
                401,
                json!({"success":false,"errors":[{"code":1000,"message":TOKEN}]}),
            ),
            Case::Refuse => (
                403,
                json!({"success":false,"errors":[{"code":10000,"message":TOKEN}]}),
            ),
            Case::NoExpiry => ok(json!({"status":"active"})),
            Case::Expired => ok(json!({"status":"active","expires_on":"1999-12-31T23:59:59Z"})),
            _ => ok(json!({"status":"active","expires_on":"2099-12-31T23:59:59Z"})),
        };
    }
    if key.starts_with("GET /accounts?") {
        let first = json!({"id":ACCOUNT,"name":"我的账号"});
        let other = json!({"id":ZONE,"name":"第二个账号"});
        return match case {
            Case::EmptyAccounts => ok(json!([])),
            Case::PagedAccounts if key.ends_with("page=1") => (
                200,
                json!({"success":true,"result":[first],"result_info":{"page":1,"total_pages":2}}),
            ),
            Case::PagedAccounts if key.ends_with("page=2") => (
                200,
                json!({"success":true,"result":[first, other],"result_info":{"page":2,"total_count":2}}),
            ),
            Case::BadAccount => ok(json!([first,{"id":"!","name":"不可用"}])),
            Case::IncompletePage => (
                200,
                json!({"success":true,"result":[first],"result_info":{"total_pages":1,"total_count":2}}),
            ),
            Case::NoRights => (
                403,
                json!({"success":false,"errors":[{"code":10000,"message":TOKEN}]}),
            ),
            _ => ok(json!([first])),
        };
    }
    if key == format!("GET {workers}/subdomain") {
        history.workers = true;
        history.lookups += 1;
        let unregistered =
            json!({"success":false,"result":null,"errors":[{"code":10007,"message":TOKEN}]});
        if history.prefix.is_empty() {
            match case {
                Case::FirstUse | Case::Engine | Case::CancelRegistered | Case::SetupRejected => {
                    return (404, unregistered)
                }
                Case::ConcurrentSetup if history.lookups == 1 => return (200, unregistered),
                Case::UnrelatedNotFound => {
                    return (404, json!({"success":false,"errors":[{"code":10008}]}))
                }
                Case::NoSubdomainRights => return (403, unregistered),
                Case::InvalidLabel => return ok(json!({"subdomain":"a.example.org"})),
                _ => history.prefix = "my-space".to_owned(),
            }
        }
        if case == Case::Renamed && history.lookups > 1 {
            return ok(json!({"subdomain":"other-account"}));
        }
        return ok(json!({"subdomain":history.prefix}));
    }
    if key == format!("PUT {workers}/subdomain") {
        assert!(history.prefix.is_empty());
        assert_eq!(history.lookups, 2);
        assert_eq!(body.as_object().unwrap().len(), 1);
        let label = body["subdomain"].as_str().unwrap();
        assert!(label.starts_with("ferry-") && !label.contains('.') && label.len() <= 32);
        if case == Case::SetupRejected {
            return (
                409,
                json!({"success":false,"errors":[{"code":10020,"message":TOKEN}]}),
            );
        }
        history.prefix = label.to_string();
        if case == Case::CancelRegistered {
            cancel.store(true, Ordering::Release);
        }
        return ok(json!({"subdomain":history.prefix}));
    }
    if key == format!("PATCH {worker}") {
        assert!(history.workers);
        assert_eq!(history.deployments, 2);
        let on = body["subdomain"]["enabled"].as_bool().unwrap();
        assert_eq!(
            body,
            json!({"subdomain":{"enabled":on,"previews_enabled":false}})
        );
        if on && case == Case::RouteRejected {
            return (
                403,
                json!({"success":false,"errors":[{"code":10000,"message":TOKEN}]}),
            );
        }
        history.activated = on;
        if on && case == Case::CancelEnabled {
            cancel.store(true, Ordering::Release);
        }
        let host = if on && case == Case::RouteMismatch {
            "different.example.org"
        } else {
            &history.address
        };
        return ok(
            json!({"id":WORKER, "name":history.worker_name, "subdomain":{"enabled":on,"previews_enabled":false,"url":format!("https://{host}")}}),
        );
    }
    if key.starts_with("GET /zones?") {
        return (
            200,
            json!({"success":true, "result": if key.ends_with("page=2") {json!([zone])} else {json!([])},
            "result_info":{"total_pages":2}}),
        );
    }
    if key == format!("GET /zones/{ZONE}") {
        return ok(zone);
    }
    if key.starts_with(&format!("GET /zones/{ZONE}/dns_records?")) {
        if case == Case::Dns && key.contains("%2A.") {
            return ok(json!([{"type":"CNAME"}]));
        }
        return ok(json!([]));
    }
    if key == format!("GET /zones/{ZONE}/workers/routes") {
        if case == Case::Route {
            return ok(json!([{"pattern":"*.example.org/*"}]));
        }
        return ok(json!([]));
    }
    if key == format!("GET {workers}/domains?hostname={DOMAIN}") {
        history.checks += 1;
        if case == Case::DomainOccupied {
            return ok(json!([{"hostname": DOMAIN,"service":"already-deployed"}]));
        }
        if history.attached && case != Case::Reassigned {
            return ok(json!([binding]));
        }
        if (case == Case::TakenOnSecondCheck && history.checks >= 2)
            || (history.attached && case == Case::Reassigned)
        {
            return ok(
                json!([{"id":BINDING,"hostname":DOMAIN,"zone_id":ZONE,"service":"someone-else"}]),
            );
        }
        return ok(json!([]));
    }
    if key == format!("POST {workers}/workers") {
        if case == Case::NoRights {
            return (403, json!({"success":false}));
        }
        if case == Case::NameConflict {
            return (409, json!({"success":false}));
        }
        assert_eq!(body["subdomain"]["enabled"], false);
        assert_eq!(body["tail_consumers"], json!([]));
        history.worker_name = body["name"].as_str().unwrap().into();
        if case == Case::Engine && history.workers {
            history.address = format!("{}.{}.workers.dev", history.worker_name, history.prefix);
        }
        if history.workers {
            assert_eq!(
                history.address,
                format!("{}.{}.workers.dev", history.worker_name, history.prefix)
            );
        }
        if case == Case::CancelCreated {
            cancel.store(true, Ordering::Release);
        }
        return ok(json!({"id":WORKER,"name":history.worker_name}));
    }
    if key == format!("POST {worker}/versions") {
        if history.deployments == 0 {
            assert_eq!(history.migrations, 0);
            assert!(body.get("bindings").is_none());
            assert_eq!(
                body["migrations"]["new_sqlite_classes"],
                json!(["FerryRoom"])
            );
            history.migrations += 1;
            return ok(json!({"id":"initialize"}));
        }
        assert_eq!(history.deployments, 1);
        assert!(body.get("migrations").is_none());
        assert_eq!(body["bindings"][0]["class_name"], "FerryRoom");
        if history.workers {
            assert_eq!(body["bindings"][1]["text"], history.address);
        } else {
            assert_eq!(body["bindings"][1]["text"], DOMAIN);
        }
        history.instance = body["bindings"][2]["text"].as_str().unwrap().into();
        assert!(!history.instance.is_empty());
        if case == Case::Engine {
            history.owner_id = body["bindings"][3]["text"].as_str().unwrap().to_owned();
            history.owner_hash = body["bindings"][4]["text"].as_str().unwrap().to_owned();
            assert!(canonical(&history.owner_id, 16));
            assert!(canonical(&history.owner_hash, 32));
        } else {
            assert_eq!(body["bindings"][4]["text"], HASH);
        }
        if case == Case::BindRefused {
            return (403, json!({"success":false}));
        }
        return ok(json!({"id":"new-version"}));
    }
    if key == format!("POST {workers}/scripts/{}/deployments", history.worker_name) {
        assert_eq!(history.migrations, 1);
        assert_eq!(body["versions"][0]["percentage"], 100);
        if history.deployments == 0 {
            assert_eq!(body["versions"][0]["version_id"], "initialize");
            if case == Case::CancelMigrated {
                cancel.store(true, Ordering::Release);
            }
        } else {
            assert_eq!(body["versions"][0]["version_id"], "new-version");
            if case == Case::DeploymentRefused {
                return (400, json!({"success":false}));
            }
        }
        history.deployments += 1;
        return ok(json!({"id":"deployment"}));
    }
    if key == format!("PUT {workers}/domains") {
        assert_eq!(history.deployments, 2);
        assert_eq!(body["enabled"], true);
        assert_eq!(body["previews_enabled"], false);
        assert_eq!(body.as_object().unwrap().len(), 6);
        assert_eq!(body["hostname"], DOMAIN);
        assert_eq!(body["zone_id"], ZONE);
        assert_eq!(body["zone_name"], "example.org");
        assert_eq!(body["service"], history.worker_name);
        history.attached = true;
        if matches!(
            case,
            Case::CancelBound | Case::WorkerEdited | Case::Reassigned
        ) {
            cancel.store(true, Ordering::Release);
        }
        return ok(binding);
    }
    if key == "GET /v1/health" {
        if history.workers {
            assert!(history.activated);
        }
        if case == Case::HealthForbidden {
            return (403, json!({"error":"forbidden"}));
        }
        if case == Case::CancelHealth {
            cancel.store(true, Ordering::Release);
            return (503, json!({"error":"certificate pending"}));
        }
        let instance = if case == Case::WrongService {
            "other"
        } else {
            &history.instance
        };
        return (
            200,
            json!({"service":"ferry","version":1,"instance":instance}),
        );
    }
    if key == format!("GET {worker}") {
        if case == Case::WorkerEdited {
            return ok(json!({"id":WORKER,"name":"unrelated"}));
        }
        if history.workers {
            let mut status = managed;
            status["subdomain"] = json!({"enabled":history.activated});
            return ok(status);
        }
        return ok(managed);
    }
    if key == format!("DELETE {workers}/domains/{BINDING}") {
        assert!(history.attached && case != Case::Reassigned);
        history.attached = false;
        return ok(binding);
    }
    if key == format!("DELETE {worker}") {
        assert!(!history.attached || case == Case::Reassigned);
        assert!(!history.activated);
        return ok(managed);
    }
    panic!("unexpected path {key}");
}

struct Server {
    cloud: Cloud,
    history: Arc<Mutex<History>>,
    cancel: Arc<AtomicBool>,
    progress: Arc<AtomicU8>,
    task: tokio::task::JoinHandle<()>,
}
impl Drop for Server {
    fn drop(&mut self) {
        self.task.abort();
    }
}

impl Server {
    async fn new(case: Case) -> Self {
        let listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let mut cloud = Cloud::new(TOKEN).unwrap();
        cloud.http = tls()
            .unwrap()
            .https_only(false)
            .no_proxy()
            .timeout(Duration::from_secs(2))
            .build()
            .unwrap();
        cloud.loopback = Some(format!("http://{}", listener.local_addr().unwrap()));
        let log = Arc::new(Mutex::new(History::default()));
        let history = log.clone();
        let flag = Arc::new(AtomicBool::new(false));
        let cancel = flag.clone();
        let progress = Arc::new(AtomicU8::new(0));
        let status = progress.clone();
        let task = tokio::spawn(async move {
            while let Ok((socket, _)) = listener.accept().await {
                let mut io = BufReader::new(socket);
                let mut line = String::new();
                io.read_line(&mut line).await.unwrap();
                let key = line
                    .split_whitespace()
                    .take(2)
                    .collect::<Vec<_>>()
                    .join(" ");
                let mut authenticated = false;
                let mut user_agent = false;
                let mut conditional = false;
                let mut length = 0;
                loop {
                    line.clear();
                    let read = io.read_line(&mut line).await.unwrap();
                    if read == 0 || line.trim().is_empty() {
                        break;
                    }
                    let (header, value) = line.split_once(':').unwrap();
                    if header.eq_ignore_ascii_case("Content-Length") {
                        length = value.trim().parse().unwrap();
                    }
                    if header.eq_ignore_ascii_case("User-Agent") {
                        user_agent = value.trim() == crate::USER_AGENT;
                    }
                    if header.eq_ignore_ascii_case("If-None-Match") {
                        conditional = value.trim() == "*";
                    }
                    if header.eq_ignore_ascii_case("Authorization") {
                        assert_eq!(value.trim(), format!("Bearer {TOKEN}"));
                        authenticated = true;
                    }
                }
                assert_eq!(
                    authenticated,
                    !matches!(key.as_str(), "GET /v1/health" | "GET /entry-check")
                );
                assert!(user_agent);
                assert_eq!(
                    conditional,
                    key.starts_with("PUT ") && key.ends_with("/workers/subdomain")
                );
                let mut bytes = vec![0; length];
                io.read_exact(&mut bytes).await.unwrap();
                assert!(!String::from_utf8_lossy(&bytes).contains(TOKEN));
                let body = if length == 0 {
                    Value::Null
                } else {
                    serde_json::from_slice(&bytes).unwrap()
                };
                let (status, reply) = {
                    let mut h = log.lock().unwrap();
                    h.paths.push(key.clone());
                    h.steps.push(status.load(Ordering::Acquire));
                    route(case, &key, body, &mut h, &flag)
                };
                let data = reply.to_string();
                let message = format!("HTTP/1.1 {status} Response\r\nContent-Length: {}\r\nConnection: close\r\nLocation: /unexpected\r\nContent-Type: application/json\r\n\r\n{data}", data.len());
                io.write_all(message.as_bytes()).await.unwrap();
            }
        });
        Self {
            cloud,
            history,
            cancel,
            progress,
            task,
        }
    }

    async fn deploy(&self) -> Result<()> {
        let t = target(&self.cancel, &self.progress);
        tokio::time::timeout(
            Duration::from_secs(8),
            self.cloud.deploy(&t, |_| async { Ok(()) }),
        )
        .await
        .unwrap()
    }
    async fn quick(&self) -> Result<()> {
        let mut t = target(&self.cancel, &self.progress);
        t.zone = None;
        t.domain = "";
        tokio::time::timeout(
            Duration::from_secs(8),
            self.cloud.deploy(&t, |address| async {
                let mut log = self.history.lock().unwrap();
                assert!(log.worker_name.is_empty());
                assert!(crate::model::valid_domain(&address));
                log.address = address;
                Ok(())
            }),
        )
        .await
        .unwrap()
    }

    fn deletes(&self) -> Vec<String> {
        self.history
            .lock()
            .unwrap()
            .paths
            .iter()
            .filter(|p| p.starts_with("DELETE"))
            .cloned()
            .collect()
    }
}

#[tokio::test]
async fn entry_check_is_anonymous_read_only_and_only_for_free_addresses() {
    for (case, warning) in [(Case::Normal, false), (Case::EntryUnavailable, true)] {
        let s = Server::new(case).await;
        let result = s.cloud.choices(true).await.unwrap();
        assert_eq!(result["networkWarning"], warning);
        assert!(result["accounts"].as_array().is_some_and(|v| !v.is_empty()));
        let log = s.history.lock().unwrap();
        assert_eq!(
            log.paths
                .iter()
                .filter(|p| *p == "GET /entry-check")
                .count(),
            1
        );
        assert!(log
            .paths
            .iter()
            .all(|p| p.starts_with("GET ") && !p.contains("unexpected")));
    }
    let s = Server::new(Case::Normal).await;
    assert!(s
        .cloud
        .choices(false)
        .await
        .unwrap()
        .get("networkWarning")
        .is_none());
    assert!(!s
        .history
        .lock()
        .unwrap()
        .paths
        .iter()
        .any(|p| p.contains("entry-check")));
    let denied = Server::new(Case::BadToken).await;
    assert!(denied.cloud.choices(true).await.is_err());
    assert_eq!(denied.history.lock().unwrap().paths.len(), 1);
}

#[tokio::test]
async fn verification_handles_short_lived_missing_and_expired_expiry_and_paging() {
    let normal = Server::new(Case::Normal).await;
    assert_eq!(
        normal.cloud.verify().await.unwrap().as_deref(),
        Some("2099-12-31T23:59:59Z")
    );
    let result = normal.cloud.zones().await.unwrap();
    assert_eq!(
        result,
        json!([{"id":ZONE,"accountId":ACCOUNT,"name":"example.org","accountName":"测试账号"}])
    );
    let no_expiry = Server::new(Case::NoExpiry).await;
    assert!(no_expiry.cloud.verify().await.unwrap().is_none());
    let old = Server::new(Case::Expired).await;
    assert!(old.cloud.verify().await.is_err());
}

#[tokio::test]
async fn success_scopes_bearer_to_api_and_new_worker_only() {
    let s = Server::new(Case::Normal).await;
    s.deploy().await.unwrap();
    assert!(s.deletes().is_empty());
    let h = s.history.lock().unwrap();
    assert!(h.attached && h.checks == 2);
    assert_eq!(h.paths.last().unwrap(), "GET /v1/health");
    let mut steps = h.steps.clone();
    steps.dedup();
    assert_eq!(steps, [1, 2, 3, 4, 5]);
}

#[tokio::test]
async fn api_never_follows_redirects_or_echoes_secrets() {
    for case in [Case::Redirect, Case::Refuse] {
        let s = Server::new(case).await;
        let error = s.cloud.verify().await.unwrap_err();
        assert!(!error.contains(TOKEN));
        assert_eq!(s.history.lock().unwrap().paths.len(), 1);
    }
}

#[tokio::test]
async fn invalid_and_expired_credentials_stop_before_creating_any_resources() {
    for bad in ["", " ", "Bearer this-is-an-inert-test-marker-0001", "abc"] {
        assert!(Cloud::new(bad).is_err());
    }
    for case in [Case::BadToken, Case::Expired, Case::Refuse, Case::NoRights] {
        let server = Server::new(case).await;
        let error = server.deploy().await.unwrap_err();
        assert!(!error.contains(TOKEN));
        let h = server.history.lock().unwrap();
        if case == Case::NoRights {
            assert!(error.contains("权限"));
            assert_eq!(h.steps.last(), Some(&3));
        } else {
            assert_eq!(h.paths.len(), 1);
            assert_eq!(h.steps.last(), Some(&1));
        }
        assert!(h.worker_name.is_empty() && !h.attached);
    }
}

#[tokio::test]
async fn cancel_while_reading_does_not_wait_for_connection_timeout() {
    let stop = AtomicBool::new(false);
    let progress = AtomicU8::new(0);
    let target = target(&stop, &progress);
    let wait = target.read(std::future::pending::<Result<()>>());
    let cancel = async {
        sleep(Duration::from_millis(10)).await;
        stop.store(true, Ordering::Release);
    };
    let (result, _) =
        tokio::time::timeout(Duration::from_secs(2), async { tokio::join!(wait, cancel) })
            .await
            .unwrap();
    assert_eq!(result.unwrap_err(), CANCELLED);
}

#[tokio::test]
async fn conflicts_never_overwrite_and_late_conflict_rolls_back_only_created_worker() {
    for case in [
        Case::Dns,
        Case::Route,
        Case::NameConflict,
        Case::DomainOccupied,
    ] {
        let s = Server::new(case).await;
        assert!(s.deploy().await.is_err());
        assert!(s.deletes().is_empty());
        let h = s.history.lock().unwrap();
        assert!(!h.attached && h.worker_name.is_empty());
    }
    let s = Server::new(Case::TakenOnSecondCheck).await;
    assert!(s.deploy().await.unwrap_err().contains("已绑定"));
    assert_eq!(
        s.deletes(),
        vec![format!(
            "DELETE /accounts/{ACCOUNT}/workers/workers/{WORKER}"
        )]
    );
}

#[tokio::test]
async fn incomplete_second_publication_rolls_back_without_a_public_route() {
    for case in [
        Case::CancelMigrated,
        Case::BindRefused,
        Case::DeploymentRefused,
    ] {
        let s = Server::new(case).await;
        let error = s.deploy().await.unwrap_err();
        assert!(error.contains("已清理"));
        assert_eq!(
            s.deletes(),
            vec![format!(
                "DELETE /accounts/{ACCOUNT}/workers/workers/{WORKER}"
            )]
        );
        let h = s.history.lock().unwrap();
        assert_eq!(h.deployments, 1);
        assert_eq!(h.checks, 1);
        assert!(!h.paths.iter().any(|p| p.starts_with("PUT ")));
        assert_eq!(h.instance.is_empty(), case == Case::CancelMigrated);
    }
}

#[tokio::test]
async fn cancellation_refuses_foreign_resources_and_rolls_back_in_reverse_order() {
    let early = Server::new(Case::CancelCreated).await;
    assert!(early.deploy().await.unwrap_err().contains(CANCELLED));
    assert_eq!(early.deletes().len(), 1);
    for case in [Case::CancelBound, Case::WrongService, Case::CancelHealth] {
        let s = Server::new(case).await;
        assert!(s.deploy().await.is_err());
        assert_eq!(
            s.deletes(),
            vec![
                format!("DELETE /accounts/{ACCOUNT}/workers/domains/{BINDING}"),
                format!("DELETE /accounts/{ACCOUNT}/workers/workers/{WORKER}"),
            ]
        );
    }
    let changed = Server::new(Case::WorkerEdited).await;
    assert!(changed.deploy().await.unwrap_err().contains("已保留"));
    assert!(changed.deletes().is_empty());
    let reassigned = Server::new(Case::Reassigned).await;
    assert!(reassigned.deploy().await.is_err());
    assert_eq!(
        reassigned.deletes(),
        vec![format!(
            "DELETE /accounts/{ACCOUNT}/workers/workers/{WORKER}"
        )]
    );
}

#[test]
fn workers_template_requests_scripts_only_and_rejects_mixed_targets() {
    let url = url::Url::parse(&workers_token_url()).unwrap();
    assert_eq!(
        url.origin().ascii_serialization(),
        "https://dash.cloudflare.com"
    );
    assert_eq!(url.path(), "/profile/api-tokens");
    let query: std::collections::HashMap<_, _> = url.query_pairs().collect();
    let permissions: Value = serde_json::from_str(&query["permissionGroupKeys"]).unwrap();
    assert_eq!(
        permissions,
        json!([{"key":"workers_scripts","type":"edit"}])
    );
    let cancel = AtomicBool::new(false);
    let step = AtomicU8::new(0);
    let mut t = target(&cancel, &step);
    t.zone = None;
    assert!(t.validate().is_err());
    t.domain = "";
    assert!(t.validate().is_ok());
    t.zone = Some("");
    assert!(t.validate().is_err());
}

#[tokio::test]
async fn accounts_need_no_zones_and_never_collapse_partial_lists_to_one() {
    for (case, expected) in [
        (Case::Normal, 1),
        (Case::EmptyAccounts, 0),
        (Case::PagedAccounts, 2),
    ] {
        let server = Server::new(case).await;
        let result = server.cloud.accounts().await.unwrap();
        assert_eq!(result.as_array().unwrap().len(), expected);
        if expected > 0 {
            assert_eq!(result[0], json!({"name":"我的账号","id":ACCOUNT}));
        }
        if expected > 1 {
            assert_eq!(result[1]["id"], ZONE);
        }
        let log = server.history.lock().unwrap();
        assert!(log.paths.iter().all(|p| p.starts_with("GET /accounts?")));
    }
    for case in [Case::BadAccount, Case::IncompletePage, Case::NoRights] {
        let server = Server::new(case).await;
        let problem = server.cloud.accounts().await.unwrap_err();
        assert!(!problem.contains(TOKEN));
    }
}

#[tokio::test]
async fn free_address_never_uses_dns_or_replaces_an_existing_account_prefix() {
    for case in [Case::Normal, Case::FirstUse, Case::ConcurrentSetup] {
        let server = Server::new(case).await;
        server.quick().await.unwrap();
        let h = server.history.lock().unwrap();
        assert_eq!(h.deployments, 2);
        assert!(h.activated);
        assert_eq!(
            h.paths.iter().filter(|p| p.starts_with("PUT ")).count(),
            usize::from(case == Case::FirstUse)
        );
        assert!(!h
            .paths
            .iter()
            .any(|p| p.contains("/zones") || p.contains("/domains") || p.starts_with("DELETE")));
        if case != Case::FirstUse {
            assert_eq!(h.prefix, "my-space");
        }
        assert_eq!(h.paths.last().unwrap(), "GET /v1/health");
        let mut steps = h.steps.clone();
        steps.dedup();
        assert_eq!(steps, [1, 2, 3, 4, 5]);
    }
}

#[tokio::test]
async fn only_explicitly_unregistered_accounts_can_create_a_workers_dev_address() {
    for case in [
        Case::InvalidLabel,
        Case::NoSubdomainRights,
        Case::UnrelatedNotFound,
        Case::BadToken,
    ] {
        let s = Server::new(case).await;
        let error = s.quick().await.unwrap_err();
        assert!(!error.contains(TOKEN));
        assert!(s
            .history
            .lock()
            .unwrap()
            .paths
            .iter()
            .all(|p| p.starts_with("GET ")));
    }
    for case in [Case::SetupRejected, Case::CancelRegistered] {
        let s = Server::new(case).await;
        let error = s.quick().await.unwrap_err();
        assert!(!error.contains(TOKEN));
        if case == Case::CancelRegistered {
            assert!(error.contains("已保留"));
        }
        let h = s.history.lock().unwrap();
        assert!(h.worker_name.is_empty());
        assert!(h.paths.last().unwrap().starts_with("PUT "));
        assert_eq!(h.paths.iter().filter(|p| p.starts_with("PUT ")).count(), 1);
    }
}

#[tokio::test]
async fn free_address_failures_close_only_our_route_and_delete_only_the_new_worker() {
    for case in [
        Case::WrongService,
        Case::RouteMismatch,
        Case::RouteRejected,
        Case::Renamed,
        Case::CancelEnabled,
        Case::BindRefused,
        Case::HealthForbidden,
    ] {
        let s = Server::new(case).await;
        let error = s.quick().await.unwrap_err();
        assert!(!error.contains(TOKEN));
        assert!(error.contains("已清理"));
        assert_eq!(
            s.deletes(),
            vec![format!(
                "DELETE /accounts/{ACCOUNT}/workers/workers/{WORKER}"
            )]
        );
        let h = s.history.lock().unwrap();
        assert!(!h.activated);
        assert!(!h
            .paths
            .iter()
            .any(|p| p.contains("/domains") || p.starts_with("PUT ")));
        if matches!(case, Case::Renamed | Case::BindRefused) {
            assert!(!h.paths.iter().any(|p| p.starts_with("PATCH ")));
        }
        if case == Case::HealthForbidden {
            assert!(error.contains("自有域名"));
        }
    }
}

#[tokio::test]
async fn no_worker_creation_when_saving_resolved_credentials_failed() {
    for workers in [true, false] {
        let s = Server::new(Case::Normal).await;
        let mut t = target(&s.cancel, &s.progress);
        if workers {
            t.zone = None;
            t.domain = "";
        }
        let result = s
            .cloud
            .deploy(&t, |address| async move {
                assert_eq!(address.ends_with(".workers.dev"), workers);
                Err("本地保存失败".into())
            })
            .await;
        assert_eq!(result.unwrap_err(), "本地保存失败");
        assert!(s
            .history
            .lock()
            .unwrap()
            .paths
            .iter()
            .all(|p| p.starts_with("GET ")));
    }
}

// Drive the actual JSON deployment command and load the installed identity
// from the encrypted state. Only the HTTP and WebSocket destinations are local.
pub(crate) async fn provision_offline(
    root: &std::path::Path,
    key: &crate::crypto::Key,
    workers: bool,
) -> crate::model::Login {
    use crate::{bridge::request, engine::Engine, model::Store, signal::Endpoint, vault::Vault};
    let s = Server::new(Case::Engine).await;
    let options = s.cloud.choices(workers).await.unwrap();
    assert!(!options.to_string().contains(TOKEN));
    let mut engine = Engine::new(
        root,
        key.clone(),
        "Windows".into(),
        "fp-Windows".into(),
        Endpoint {
            local: Some("ws://127.0.0.1:0/v1/ws".into()),
        },
    )
    .unwrap();
    engine.test_cloud = Some(s.cloud.clone());
    let tx = engine.spawn();
    request(&tx, json!({"op":"network","online":true,"mobile":false}))
        .await
        .unwrap();
    let cmd = if workers {
        assert!(options.get("zones").is_none());
        json!({"op":"deploy","mode":"workers","token":TOKEN,"accountId":options["accounts"][0]["id"],"allowRelay":false})
    } else {
        assert!(options.get("accounts").is_none());
        let zone = &options["zones"][0];
        json!({"op":"deploy","token":TOKEN,"accountId":zone["accountId"],"zoneId":zone["id"],"domain":DOMAIN,"allowRelay":true})
    };
    let mut mixed = cmd.clone();
    mixed["mode"] = json!("workers");
    mixed["domain"] = json!(DOMAIN);
    assert!(request(&tx, mixed).await.unwrap_err().contains("地址类型"));
    tokio::time::timeout(Duration::from_secs(8), request(&tx, cmd))
        .await
        .unwrap()
        .unwrap();
    let state = request(&tx, json!({"op":"state"})).await.unwrap();
    assert!(state["deployed"] == true && state["owner"] == true);
    assert_eq!(state["allowRelay"], !workers);
    assert_ne!(state["tokenUrl"], state["workersTokenUrl"]);
    assert!(!state.to_string().contains(TOKEN));
    request(&tx, json!({"op":"shutdown"})).await.unwrap();
    let saved: Store = Vault::new(root, key.clone()).unwrap().load().unwrap();
    assert!(saved.provisioning.is_none());
    let login = saved.login.unwrap();
    let h = s.history.lock().unwrap();
    assert_eq!(state["domain"], login.domain);
    assert_eq!(login.id, h.owner_id);
    assert_eq!(login.auth.hash(), h.owner_hash);
    if workers {
        assert_eq!(login.domain, h.address);
        assert!(login.domain.ends_with(".workers.dev"));
        assert!(h.activated);
        assert!(!h
            .paths
            .iter()
            .any(|p| p.contains("/zones") || p.contains("/domains")));
    } else {
        assert_eq!(login.domain, DOMAIN);
        assert!(h.attached);
        assert!(!h.paths.iter().any(|p| p.contains("/workers/subdomain")));
    }
    login
}

#[tokio::test]
async fn both_deployment_commands_store_the_actual_bound_address_and_identity() {
    let root = crate::vault::test::dir().canonicalize().unwrap();
    for workers in [true, false] {
        let device = root.join(if workers { "workers" } else { "custom" });
        let _login = provision_offline(&device, &crate::crypto::Key::new(), workers).await;
    }
    std::fs::remove_dir_all(root).unwrap();
}

#[tokio::test]
async fn adding_workers_to_domestic_identity_keeps_bindings_and_preferences() {
    use crate::{
        crypto::{self, Key},
        model::{Login, Peer, Store},
        vault::Vault,
    };
    let root = crate::vault::test::dir().canonicalize().unwrap();
    let key = Key::new();
    let me = crypto::id();
    let other = crypto::id();
    let binding = crypto::id();
    let mut prior = Store::default();
    prior.domestic_only = true;
    prior.settings.emqx_limit = 135_000_000;
    prior.settings.allow_mobile = true;
    prior.login = Some(Login {
        personal: false,
        id: me.clone(),
        domain: "broker.example.test".into(),
        auth: Key::new(),
        owner: false,
    });
    prior.peers.insert(
        other.clone(),
        Peer {
            id: other.clone(),
            domestic: true,
            binding: binding.clone(),
            name: "Sample".into(),
            fingerprint: String::new(),
            key: Key::new(),
            owner: false,
        },
    );
    prior.emqx_bindings.insert(other.clone(), binding.clone());
    Vault::new(&root, key.clone())
        .unwrap()
        .save(&prior)
        .unwrap();
    let installed = provision_offline(&root, &key, true).await;
    let saved: Store = Vault::new(&root, key).unwrap().load().unwrap();
    assert_eq!(installed.id, me);
    assert!(!saved.domestic_only && installed.owner);
    assert_eq!(saved.peers[&other].binding, binding);
    assert_eq!(saved.emqx_bindings[&other], binding);
    assert_eq!(saved.settings.emqx_limit, 135_000_000);
    assert!(saved.settings.allow_mobile);
    assert!(!saved.settings.emqx_relay);
    std::fs::remove_dir_all(root).unwrap();
}
