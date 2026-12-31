//! Temporary Cloudflare authorization. Keep API requests separate from public
//! HTTPS probes: no default Authorization header, redirects or bearer forwarding.
use base64::{
    engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD},
    Engine,
};
use rand::{rngs::OsRng, RngCore};
use reqwest::{
    header::{HeaderValue, AUTHORIZATION},
    Client, Method, Response,
};
use serde_json::{json, Value};
use std::{
    future::Future,
    sync::{
        atomic::{AtomicBool, AtomicU8, Ordering},
        Arc,
    },
    time::Duration,
};
use time::{format_description::well_known::Rfc3339, OffsetDateTime};
use tokio::time::{sleep, Instant};
use zeroize::Zeroizing;

type Result<T> = std::result::Result<T, String>;

const API: &str = "https://api.cloudflare.com/client/v4";
const INVALID_RESPONSE: &str = "Cloudflare 返回了无法识别的数据。";
const CANCELLED: &str = "已取消部署。";
const JS: &str = "application/javascript+module";
const TEXT: &str = "text/plain";

pub fn token_url() -> String {
    template(
        "Ferry 临时部署",
        json!([
            {"key":"workers_scripts", "type":"edit"},
            {"key":"zone", "type":"read"},
            {"key":"dns", "type":"read"},
            {"key":"workers_routes", "type":"read"}
        ]),
    )
}

pub fn workers_token_url() -> String {
    // The same Workers Scripts permission covers account discovery, the account
    // subdomain and our new Worker. No zone, route or DNS permissions here.
    template(
        "Ferry 免费地址部署",
        json!([{"key":"workers_scripts","type":"edit"}]),
    )
}

fn template(name: &str, permissions: Value) -> String {
    let query = url::form_urlencoded::Serializer::new(String::new())
        .append_pair("permissionGroupKeys", &permissions.to_string())
        .append_pair("accountId", "*")
        .append_pair("zoneId", "all")
        .append_pair("name", name)
        .finish();
    format!("https://dash.cloudflare.com/profile/api-tokens?{query}")
}

#[derive(Clone, Copy)]
enum Publication {
    Migrate,
    Bind,
}

#[derive(Clone, Copy)]
pub struct Target<'a> {
    pub account: &'a str,
    // None is the explicit workers.dev flow. A missing/invalid custom zone
    // must never turn into permission to register an account subdomain.
    pub zone: Option<&'a str>,
    pub domain: &'a str,
    pub owner: &'a str,
    pub hash: &'a str,
    pub cancelled: &'a AtomicBool,
    pub progress: &'a AtomicU8,
}

impl Target<'_> {
    fn step(&self, stage: u8) -> Result<()> {
        self.check()?;
        self.progress.store(stage, Ordering::Release);
        Ok(())
    }

    // Read-only requests can be abandoned immediately. After a POST/PUT we
    // must first learn which resource was created in order to roll it back.
    async fn read<T>(&self, task: impl std::future::Future<Output = Result<T>>) -> Result<T> {
        self.check()?;
        tokio::select! {
            biased;
            _ = async {
                while !self.cancelled.load(Ordering::Acquire) {
                    sleep(Duration::from_millis(150)).await;
                }
            } => Err(CANCELLED.into()),
            result = task => { self.check()?; result }
        }
    }

    fn check(&self) -> Result<()> {
        if self.cancelled.load(Ordering::Acquire) {
            return Err(CANCELLED.into());
        }
        Ok(())
    }

    fn validate(&self) -> Result<()> {
        self.check()?;
        if !cf_id(self.account) {
            return Err("请选择已授权的 Cloudflare 账号。".into());
        }
        match self.zone {
            Some(zone) if !cf_id(zone) || !hostname(self.domain) => {
                return Err("请使用已授权账号下的有效子域名。".into());
            }
            None if !self.domain.is_empty() => return Err("免费地址由 Ferry 自动分配。".into()),
            _ => {}
        }
        if !canonical(self.owner, 16) || !canonical(self.hash, 32) {
            return Err("设备身份无效，请重新初始化。".into());
        }
        Ok(())
    }

    fn version(&self, instance: &str, publication: Publication) -> Value {
        let assets = [
            ("worker.mjs", JS, include_str!("../cloud/worker.mjs")),
            ("room.mjs", JS, include_str!("../cloud/room.mjs")),
            ("codec.mjs", JS, include_str!("../cloud/codec.mjs")),
            ("page.txt", TEXT, include_str!("../cloud/page.html")),
            ("style.txt", TEXT, include_str!("../cloud/style.css")),
            ("receiver.txt", TEXT, include_str!("../cloud/receiver.mjs")),
            ("codec.txt", TEXT, include_str!("../cloud/codec.mjs")),
            ("digest.txt", TEXT, include_str!("../cloud/digest.mjs")),
            (
                "icon.txt",
                TEXT,
                include_str!("../../../app/assets/icon/ferry_icon.svg"),
            ),
        ];
        let modules: Vec<Value> = assets.into_iter().map(|(name, ty, source)| {
            json!({"name":name, "content_type":ty, "content_base64": STANDARD.encode(source)})
        }).collect();
        let mut version = json!({
            "main_module":"worker.mjs", "modules":modules, "compatibility_date":"2026-05-01"
        });
        match publication {
            Publication::Migrate => {
                version["migrations"] =
                    json!({"new_tag":"ferry-v1", "new_sqlite_classes":["FerryRoom"]});
            }
            Publication::Bind => {
                version["bindings"] = json!([
                    {"name":"ROOM", "type":"durable_object_namespace", "class_name":"FerryRoom"},
                    {"name":"DOMAIN", "type":"plain_text", "text":self.domain},
                    {"name":"INSTANCE", "type":"plain_text", "text":instance},
                    {"name":"OWNER", "type":"plain_text", "text":self.owner},
                    {"name":"OWNER_HASH", "type":"secret_text", "text":self.hash}
                ]);
            }
        }
        version
    }
}

fn random_hex<const N: usize>() -> Result<String> {
    let mut bytes = [0u8; N];
    OsRng
        .try_fill_bytes(&mut bytes)
        .map_err(|_| "无法生成部署标识。")?;
    Ok(hex::encode(bytes))
}

fn cf_id(s: &str) -> bool {
    s.len() == 32 && s.bytes().all(|c| c.is_ascii_hexdigit())
}

fn canonical(s: &str, n: usize) -> bool {
    s.len() == (n * 4).div_ceil(3) && URL_SAFE_NO_PAD.decode(s).is_ok_and(|b| b.len() == n)
}

fn hostname(name: &str) -> bool {
    name.len() <= 253
        && name.contains('.')
        && name.split('.').all(|label| {
            (1..=63).contains(&label.len())
                && !label.starts_with('-')
                && !label.ends_with('-')
                && label
                    .bytes()
                    .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'-')
        })
        && name
            .rsplit('.')
            .next()
            .is_some_and(|last| last.bytes().any(|b| b.is_ascii_lowercase()))
}

fn route_matches(pattern: &str, domain: &str) -> bool {
    let lower = pattern.to_ascii_lowercase();
    let host = lower
        .split_once("://")
        .map_or(lower.as_str(), |(_, rest)| rest)
        .split('/')
        .next()
        .unwrap_or("");
    match host.strip_prefix('*') {
        Some(suffix) => domain.ends_with(suffix),
        None => domain == host,
    }
}

fn required<'a>(data: &'a Value, key: &str) -> Result<&'a str> {
    data[key]
        .as_str()
        .filter(|s| !s.is_empty())
        .ok_or_else(|| INVALID_RESPONSE.into())
}

fn rows(data: &Value) -> Result<&[Value]> {
    data["result"]
        .as_array()
        .map(Vec::as_slice)
        .ok_or_else(|| INVALID_RESPONSE.into())
}

fn tls() -> Result<reqwest::ClientBuilder> {
    let roots = rustls::RootCertStore::from_iter(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    let config = rustls::ClientConfig::builder_with_provider(Arc::new(
        rustls::crypto::ring::default_provider(),
    ))
    .with_safe_default_protocol_versions()
    .map_err(|_| "无法初始化 TLS。")?
    .with_root_certificates(roots)
    .with_no_client_auth();
    Ok(Client::builder()
        .user_agent(crate::USER_AGENT)
        .tls_backend_preconfigured(config)
        .https_only(true)
        .redirect(reqwest::redirect::Policy::none())
        .connect_timeout(Duration::from_secs(10))
        .timeout(Duration::from_secs(30)))
}

async fn read_json(mut response: Response, limit: usize) -> Result<Value> {
    let mut bytes = Vec::new();
    while let Some(part) = response
        .chunk()
        .await
        .map_err(|_| "连接中断，请检查网络。")?
    {
        if part.len() > limit.saturating_sub(bytes.len()) {
            return Err(INVALID_RESPONSE.into());
        }
        bytes.extend_from_slice(&part);
    }
    serde_json::from_slice(&bytes).map_err(|_| INVALID_RESPONSE.into())
}

#[cfg_attr(test, derive(Clone))]
pub(super) struct Cloud {
    http: Client,
    authorization: HeaderValue,
    #[cfg(test)]
    loopback: Option<String>,
}

impl Cloud {
    pub(super) fn new(token: &str) -> Result<Self> {
        let token = token.trim();
        if !(20..=512).contains(&token.len()) || !token.bytes().all(|b| b.is_ascii_graphic()) {
            return Err("请粘贴本次创建的 Cloudflare 用户 API Token。".into());
        }
        let bearer = Zeroizing::new(format!("Bearer {token}"));
        let mut authorization = HeaderValue::from_str(&bearer).map_err(|_| "Token 格式不正确。")?;
        authorization.set_sensitive(true);
        Ok(Self {
            http: tls()?
                .build()
                .map_err(|_| "无法初始化 Cloudflare 安全连接。")?,
            authorization,
            #[cfg(test)]
            loopback: None,
        })
    }

    async fn call(
        &self,
        method: Method,
        path: &str,
        body: Option<Value>,
        action: &str,
    ) -> Result<Value> {
        let api = API;
        #[cfg(test)]
        let api = self.loopback.as_deref().unwrap_or(api);
        let mut request = self
            .http
            .request(method.clone(), format!("{api}{path}"))
            .header(AUTHORIZATION, self.authorization.clone());
        if method == Method::PUT && path.ends_with("/workers/subdomain") {
            request = request.header(reqwest::header::IF_NONE_MATCH, "*");
        }
        if let Some(payload) = body {
            request = request.json(&payload);
        }
        let response = request
            .send()
            .await
            .map_err(|_| format!("{action}时无法连接 Cloudflare，请检查网络。"))?;
        let status = response.status();
        if method == Method::DELETE && status == 204 {
            return Ok(Value::Null);
        }
        let reply = read_json(response, 2 * 1024 * 1024).await;
        if !status.is_success() || !matches!(reply.as_ref(), Ok(v) if v["success"] == true) {
            // Cloudflare error messages can reflect request body values. Never
            // return them to logs/UI, even on a failed upload or invalid token.
            let code = reply
                .as_ref()
                .ok()
                .and_then(|r| r["errors"][0]["code"].as_u64());
            // Wrangler uses 10007 specifically for a missing account subdomain.
            // Treat a generic 404, auth error or malformed reply as a failure.
            if method == Method::GET
                && path.ends_with("/workers/subdomain")
                && matches!(status.as_u16(), 200 | 400 | 404)
                && code == Some(10007)
                && reply.as_ref().is_ok_and(|r| {
                    r["success"] == false
                        && r["result"].is_null()
                        && r["errors"].as_array().is_some_and(|e| e.len() == 1)
                })
            {
                return Ok(Value::Null);
            }
            let hint = match status.as_u16() {
                401 | 403 => "请核对 Token 的权限、授权范围和有效期。",
                409 => "资源已被占用，请更换子域名。",
                429 => "请求过于频繁，请稍后重试。",
                300..=399 => "已阻止重定向。",
                _ => "请在 Cloudflare 检查配置。",
            };
            let detail = code.map_or(String::new(), |n| format!("，代码 {n}"));
            return Err(format!(
                "{action}失败（HTTP {}{detail}）。{hint}",
                status.as_u16()
            ));
        }
        reply
    }

    async fn get(&self, path: &str, action: &str) -> Result<Value> {
        self.call(Method::GET, path, None, action).await
    }

    async fn verify(&self) -> Result<Option<String>> {
        let reply = self.get("/user/tokens/verify", "验证部署凭证").await?;
        let result = &reply["result"];
        if result["status"] != "active" {
            return Err("部署 Token 未生效或已失效，请重新创建。".into());
        }
        if result["expires_on"].is_null() {
            return Ok(None);
        }
        let expires = required(result, "expires_on")?;
        let date = OffsetDateTime::parse(expires, &Rfc3339).map_err(|_| INVALID_RESPONSE)?;
        if date <= OffsetDateTime::now_utc() {
            return Err("部署 Token 已过期。".into());
        }
        Ok(Some(expires.to_owned()))
    }

    pub(super) async fn choices(&self, workers: bool) -> Result<Value> {
        let expires = self.verify().await?;
        if workers {
            let (accounts, reachable) = tokio::join!(self.accounts(), self.workers_reachable());
            Ok(json!({"accounts":accounts?, "expiresOn":expires, "networkWarning":!reachable}))
        } else {
            Ok(json!({"zones":self.zones().await?, "expiresOn":expires}))
        }
    }

    // This host is a hint only. The generated hostname may take a different
    // route and must pass its own instance-specific health check after creation.
    // Do not use call(): no API credential or account information goes here.
    async fn workers_reachable(&self) -> bool {
        #[cfg(not(test))]
        let address = "https://workers.dev/";
        #[cfg(test)]
        let address = format!(
            "{}/entry-check",
            self.loopback.as_deref().expect("local test server")
        );
        self.http
            .get(address)
            .timeout(Duration::from_secs(5))
            .send()
            .await
            .is_ok_and(|r| r.status().is_success() || r.status().is_redirection())
    }

    async fn accounts(&self) -> Result<Value> {
        let mut found = Vec::new();
        let mut seen = std::collections::HashSet::new();
        for page in 1..=1000u64 {
            let reply = self
                .get(
                    &format!("/accounts?per_page=50&page={page}"),
                    "读取可用账号",
                )
                .await?;
            let accounts = rows(&reply)?;
            let info = &reply["result_info"];
            if info["page"].as_u64().is_some_and(|n| n != page) {
                return Err(INVALID_RESPONSE.into());
            }
            let before = found.len();
            for account in accounts {
                let id = required(account, "id")?;
                if !cf_id(id) {
                    return Err(INVALID_RESPONSE.into());
                }
                if seen.insert(id.to_owned()) {
                    let name = crate::model::label(required(account, "name")?);
                    if name.is_empty() {
                        return Err(INVALID_RESPONSE.into());
                    }
                    found.push(json!({"id":id,"name":name}));
                }
            }
            // Don't silently pick an account when the list was only partial.
            let more = if let Some(pages) = info["total_pages"].as_u64() {
                page < pages
            } else if let Some(total) = info["total_count"].as_u64() {
                (found.len() as u64) < total
            } else {
                accounts.len() as u64 >= info["per_page"].as_u64().unwrap_or(50).max(1)
            };
            if !more {
                if info["total_count"]
                    .as_u64()
                    .is_some_and(|n| n > found.len() as u64)
                {
                    return Err("未能读完授权账号，请缩小 Token 的授权范围。".into());
                }
                return Ok(Value::Array(found));
            }
            if before == found.len() {
                return Err(INVALID_RESPONSE.into());
            }
        }
        Err("账号过多，请缩小 Token 的授权范围。".into())
    }

    async fn account_subdomain(&self, account: &str) -> Result<Option<String>> {
        let path = format!("/accounts/{account}/workers/subdomain");
        let reply = self.get(&path, "读取 workers.dev 地址").await?;
        if reply.is_null() {
            return Ok(None);
        }
        let label = required(&reply["result"], "subdomain")?.to_ascii_lowercase();
        if label.contains('.') || !hostname(&format!("{label}.workers.dev")) {
            return Err("Cloudflare 返回的 workers.dev 地址无效，已停止部署。".into());
        }
        Ok(Some(label))
    }

    // This prefix is shared by all Workers on the account. Only create it
    // after the specific unregistered response. Never rename or delete it.
    async fn workers_address(&self, t: &Target<'_>) -> Result<(String, bool)> {
        if let Some(label) = t.read(self.account_subdomain(t.account)).await? {
            return Ok((label, false));
        }
        let label = format!("ferry-{}", random_hex::<6>()?);
        // Re-check concurrent first setup before claiming the account name.
        if let Some(existing) = t.read(self.account_subdomain(t.account)).await? {
            return Ok((existing, false));
        }
        t.check()?;
        let path = format!("/accounts/{}/workers/subdomain", t.account);
        let created = self
            .call(
                Method::PUT,
                &path,
                Some(json!({"subdomain":label})),
                "开通 workers.dev 地址",
            )
            .await;
        match created {
            Ok(data) if data["result"]["subdomain"] == label => Ok((label, true)),
            Ok(_) => {
                Err("账号地址与预期不符，请到 Cloudflare 的 Workers 和 Pages 核对后重试。".into())
            }
            Err(error) => Err(format!(
                "{error} 可到 Cloudflare 的 Workers 和 Pages 确认是否已开通账号地址，再重新部署。"
            )),
        }
    }

    async fn set_workers_route(
        &self,
        path: &str,
        uid: &str,
        name: &str,
        domain: &str,
        enabled: bool,
    ) -> Result<()> {
        let data = self
            .call(
                Method::PATCH,
                path,
                Some(json!({"subdomain":{"enabled":enabled,"previews_enabled":false}})),
                if enabled {
                    "开启 workers.dev 访问"
                } else {
                    "关闭本次 workers.dev 访问"
                },
            )
            .await?;
        let w = &data["result"];
        let sub = &w["subdomain"];
        if w["id"] != uid
            || w["name"] != name
            || sub["enabled"] != enabled
            || sub["previews_enabled"] == true
        {
            return Err("Cloudflare 返回的服务或访问状态不一致。".into());
        }
        if enabled {
            if let Some(url) = sub["url"].as_str() {
                if url.trim_end_matches('/') != format!("https://{domain}") {
                    return Err("实际 workers.dev 地址已变化，请重新部署。".into());
                }
            }
        }
        Ok(())
    }

    async fn zones(&self) -> Result<Value> {
        let mut found = Vec::new();
        let mut page = 1;
        loop {
            let reply = self
                .get(
                    &format!("/zones?status=active&per_page=50&page={page}"),
                    "读取可用域名",
                )
                .await?;
            for zone in rows(&reply)? {
                if zone["status"] != "active" {
                    continue;
                }
                let name = required(zone, "name")?.to_ascii_lowercase();
                let id = required(zone, "id")?;
                let account = required(&zone["account"], "id")?;
                if !hostname(&name) || !cf_id(id) || !cf_id(account) {
                    continue;
                }
                found.push(json!({"id":id, "name":name, "accountId":account,
                    "accountName":zone["account"]["name"].as_str().unwrap_or("")}));
            }
            if page >= reply["result_info"]["total_pages"].as_u64().unwrap_or(1) {
                break;
            }
            page += 1;
            if page > 1000 {
                return Err("域名范围过大，请缩小 Token 的授权范围。".into());
            }
        }
        Ok(Value::Array(found))
    }

    async fn preflight(&self, t: &Target<'_>) -> Result<()> {
        t.check()?;
        let zone_id = t.zone.ok_or(INVALID_RESPONSE)?;
        let zone_path = format!("/zones/{zone_id}");
        let info = self.get(&zone_path, "核对账号和域名").await?;
        let zone = &info["result"];
        let name = required(zone, "name")?.to_ascii_lowercase();
        if zone["id"] != zone_id
            || zone["account"]["id"] != t.account
            || zone["status"] != "active"
            || t.domain.split_once('.').map(|(_, suffix)| suffix) != Some(name.as_str())
        {
            return Err("服务地址必须是所选启用域名的一级子域名。".into());
        }
        for host in [t.domain.to_string(), format!("%2A.{name}")] {
            t.check()?;
            let records = self
                .get(
                    &format!("{zone_path}/dns_records?name={host}&per_page=5"),
                    "核对 DNS 记录",
                )
                .await?;
            if !rows(&records)?.is_empty() {
                return Err("子域名已有 DNS 或通配记录，已停止部署以保护原服务。".into());
            }
        }
        t.check()?;
        let routes = self
            .get(&format!("{zone_path}/workers/routes"), "核对 Worker 路由")
            .await?;
        for route in rows(&routes)? {
            if route_matches(required(route, "pattern")?, t.domain) {
                return Err("已有 Worker 路由覆盖此地址，请更换子域名。".into());
            }
        }
        t.check()?;
        if !rows(&self.domains(t).await?)?.is_empty() {
            return Err("此子域名已绑定其他服务，请更换地址。".into());
        }
        t.check()
    }

    async fn domains(&self, t: &Target<'_>) -> Result<Value> {
        self.get(
            &format!(
                "/accounts/{}/workers/domains?hostname={}",
                t.account, t.domain
            ),
            "核对域名绑定",
        )
        .await
    }

    async fn health(&self, t: &Target<'_>, instance: &str) -> Result<()> {
        let address = format!("https://{}/v1/health", t.domain);
        #[cfg(test)]
        let address = self
            .loopback
            .as_ref()
            .map_or(address, |base| format!("{base}/v1/health"));
        let deadline = Instant::now() + Duration::from_secs(150);
        loop {
            t.check()?;
            let probe = async {
                let response = self
                    .http
                    .get(&address)
                    .timeout(Duration::from_secs(6))
                    .send()
                    .await
                    .ok()?;
                if t.zone.is_none() && response.status() == 403 {
                    return Some(json!({"blocked":true}));
                }
                if !response.status().is_success() {
                    return None;
                }
                read_json(response, 4096).await.ok()
            };
            let reply = probe.await;
            if let Some(data) = reply {
                if data["service"] == "ferry"
                    && data["version"] == 1
                    && data["instance"] == instance
                {
                    return t.check();
                }
                if data["blocked"] == true {
                    return Err(
                        "workers.dev 拒绝了访问，请检查 Cloudflare 安全策略，或改用自有域名。"
                            .into(),
                    );
                }
                return Err("该地址返回了其他服务的应答，已停止部署。".into());
            }
            if Instant::now() >= deadline {
                if t.zone.is_none() {
                    return Err("无法访问 workers.dev，请检查网络或改用自有域名。".into());
                }
                return Err("域名或 HTTPS 证书尚未生效，稍后请重新部署。".into());
            }
            sleep(Duration::from_secs(3)).await;
        }
    }

    /// Save the resolved hostname and device credentials before creating the
    /// Worker, so a restart can recover the owner if the final reply is lost.
    pub(super) async fn deploy<F: Future<Output = Result<()>>>(
        &self,
        t: &Target<'_>,
        save: impl FnOnce(String) -> F,
    ) -> Result<()> {
        t.validate()?;
        t.step(1)?;
        t.read(self.verify()).await?;
        t.step(2)?;
        let name = format!("ferry-{}", random_hex::<8>()?);
        let instance = random_hex::<16>()?;
        let (domain, registered) = if t.zone.is_none() {
            let (label, created) = self.workers_address(t).await?;
            (format!("{name}.{label}.workers.dev"), created)
        } else {
            t.read(self.preflight(t)).await?;
            (t.domain.to_owned(), false)
        };
        let result = async {
            t.check()?;
            if !crate::model::valid_domain(&domain) {
                return Err(INVALID_RESPONSE.into());
            }
            save(domain.clone()).await?;
            let final_target = Target {
                domain: &domain,
                ..*t
            };
            self.publish(&final_target, &name, &instance).await
        }
        .await;
        if registered {
            result.map_err(|error| {
                format!("{error} 新开通的账号级 workers.dev 地址已保留，下次会直接使用。")
            })
        } else {
            result
        }
    }

    async fn publish(&self, t: &Target<'_>, name: &str, instance: &str) -> Result<()> {
        t.step(3)?;
        let base = format!("/accounts/{}/workers", t.account);
        let create = json!({
            "name": name, "tags": ["ferry", name], "tail_consumers": [],
            "subdomain": {"enabled":false, "previews_enabled":false},
            "logpush":false, "observability":{"enabled":false}
        });
        // POST is creation-only. A pre-existing Worker is never overwritten.
        let worker = self
            .call(
                Method::POST,
                &format!("{base}/workers"),
                Some(create),
                "创建独立 Worker",
            )
            .await
            .map_err(|e| format!("{e} 若请求中途断开，请核对 {name}。"))?;
        let resource = &worker["result"];
        let uid = resource["id"].as_str().unwrap_or_default();
        if !cf_id(uid) || resource["name"] != name {
            return Err(format!(
                "Worker 身份无法核实，已停止操作。请在 Cloudflare 检查 {name}。"
            ));
        }
        let worker_path = format!("{base}/workers/{uid}");
        let mut attaching = false;
        let result = async {
            // Cloudflare applies Durable Object migrations at deployment, not at
            // version creation. The namespace must exist before it can be bound.
            // Neither stage has a public route while we perform these two writes.
            for phase in [Publication::Migrate, Publication::Bind] {
                t.check()?;
                let version = self
                    .call(
                        Method::POST,
                        &format!("{worker_path}/versions"),
                        Some(t.version(instance, phase)),
                        match phase {
                            Publication::Migrate => "上传服务存储配置",
                            Publication::Bind => "上传私有服务",
                        },
                    )
                    .await?;
                let version_id = required(&version["result"], "id")?;
                t.check()?;
                let deployment = json!({
                    "strategy":"percentage",
                    "versions":[{"version_id":version_id, "percentage":100}]
                });
                self.call(
                    Method::POST,
                    &format!("{base}/scripts/{name}/deployments"),
                    Some(deployment),
                    match phase {
                        Publication::Migrate => "初始化服务存储",
                        Publication::Bind => "发布私有服务",
                    },
                )
                .await?;
            }
            t.step(4)?;
            if t.zone.is_none() {
                let account_label = t.read(self.account_subdomain(t.account)).await?;
                if account_label.is_none_or(|part| t.domain != format!("{name}.{part}.workers.dev"))
                {
                    return Err("账号的 workers.dev 地址已变化，请重新部署。".into());
                }
                t.check()?;
                attaching = true;
                self.set_workers_route(&worker_path, uid, name, t.domain, true)
                    .await?;
            } else {
                t.read(self.preflight(t)).await?;
                let (_, zone_name) = t.domain.split_once('.').ok_or(INVALID_RESPONSE)?;
                let attach = json!({
                    "hostname":t.domain, "zone_id":t.zone, "zone_name":zone_name, "service":name,
                    "enabled":true, "previews_enabled":false
                });
                attaching = true;
                let domain = self
                    .call(
                        Method::PUT,
                        &format!("{base}/domains"),
                        Some(attach),
                        "绑定域名和 HTTPS 证书",
                    )
                    .await?;
                if !owns_domain(&domain["result"], t, name) {
                    return Err("绑定结果与目标地址不一致。".to_string());
                }
            }
            t.step(5)?;
            t.read(self.health(t, instance)).await
        }
        .await;
        if let Err(error) = result {
            return match self.rollback(t, &worker_path, uid, name, attaching).await {
                Ok(()) => Err(format!("{error} 已清理本次创建的 Worker。")),
                Err(why) => Err(format!(
                    "{error} 自动清理未完成，请在 Cloudflare 核对 {name}。{why}"
                )),
            };
        }
        Ok(())
    }

    async fn rollback(
        &self,
        t: &Target<'_>,
        path: &str,
        uid: &str,
        name: &str,
        attaching: bool,
    ) -> Result<()> {
        // Cleanup only by the immutable Worker ID returned from *this* POST.
        // Do not use force, never remove an unrelated or reassigned domain.
        let worker = self.get(path, "核实新增 Worker").await?;
        let current = &worker["result"];
        if current["id"] != uid
            || current["name"] != name
            || !current["tags"]
                .as_array()
                .is_some_and(|tags| tags.iter().any(|tag| tag == name))
        {
            return Err("Worker 身份已变化，已保留。".into());
        }
        if attaching && t.zone.is_none() {
            // Also cover a lost PATCH acknowledgement. If disabling fails,
            // deletion by verified Worker ID can still clean up the route.
            if current["subdomain"]["enabled"] != false {
                let _ = self
                    .set_workers_route(path, uid, name, t.domain, false)
                    .await;
            }
        } else if attaching {
            for record in rows(&self.domains(t).await?)? {
                if !owns_domain(record, t, name) {
                    continue;
                }
                let binding = required(record, "id")?;
                if !cf_id(binding) {
                    return Err(INVALID_RESPONSE.into());
                }
                let url = format!("/accounts/{}/workers/domains/{binding}", t.account);
                self.call(Method::DELETE, &url, None, "解除本次域名绑定")
                    .await?;
            }
        }
        self.call(Method::DELETE, path, None, "清理新增 Worker")
            .await?;
        Ok(())
    }
}

fn owns_domain(record: &Value, t: &Target<'_>, name: &str) -> bool {
    record["service"] == name
        && record["hostname"] == t.domain
        && t.zone.is_some_and(|zone| record["zone_id"] == zone)
}

#[cfg(test)]
#[path = "../cloud/deploy_tests.rs"]
pub(crate) mod tests;
