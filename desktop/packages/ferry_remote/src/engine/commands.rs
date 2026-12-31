use super::*;

impl Engine {
    pub(super) fn command(&mut self, v: Value) -> Result<Value> {
        let id = field(&v, "id");
        let op = field(&v, "op");
        if self.domestic.checking()
            && matches!(
                op,
                "join" | "invite" | "inviteEmqx" | "forgetEmqx" | "disconnect"
            )
        {
            return Err("正在验证国内线路，请稍后再试".into());
        }
        match op {
            "state" => return Ok(self.view(&v["knownFiles"])),
            "identity" => {
                self.name = label(field(&v, "name"));
                self.fingerprint = field(&v, "fingerprint").chars().take(256).collect();
                if self.any_connected() {
                    self.offline("network", true)
                }
            }
            "network" => {
                let online = v["online"].as_bool().ok_or("缺少网络状态")?;
                let mobile = v["mobile"].as_bool().ok_or("缺少流量状态")?;
                // Local host candidates only. An inventory refresh must not tear
                // down an active transfer or change the system's route.
                if let Some(ips) = v["excludedIps"].as_array() {
                    let excluded = ips
                        .iter()
                        .filter_map(|ip| ip.as_str()?.parse().ok())
                        .collect::<HashSet<_>>();
                    if *self.excluded_ips != excluded {
                        self.invalidate_idle(None);
                        self.excluded_ips = Arc::new(excluded);
                    }
                }
                if online != self.online || mobile != self.mobile || v["changed"] == true {
                    self.mobile = mobile;
                    self.online = online;
                    self.offline(if !online { "offline" } else { "network" }, true);
                } else if online && v["routeChanged"] == true {
                    // The default route can move while the LAN address and
                    // control sessions stay up. Leave live transfers alone.
                    self.invalidate_idle(None);
                    self.note_route_change();
                }
            }
            "settings" => self.settings(&v)?,
            "cancelEmqx" => self.cancel_verification(),
            "retryEmqx" => self.restart_domestic(),
            "forgetEmqx" => self.forget_domestic()?,
            "inviteEmqx" => return self.invite_domestic(),
            "cancelDeploy" => {
                if let Some(work) = &self.deploying {
                    work.cancel.store(true, Ordering::SeqCst)
                }
            }
            "invite" => return self.invite(),
            "join" if v.get("privateHost").is_some() => {
                self.join(field(&v, "code"), Some(field(&v, "privateHost")))?
            }
            "join" if field(&v, "code").trim().starts_with("ferry://join/emqx/") => {
                self.join_domestic(field(&v, "code"))?
            }
            "join" => self.join(field(&v, "code"), None)?,
            "confirm" => self.approve()?,
            "deny" => self.deny(),
            "remove" => {
                let peer = field(&v, "peer");
                if let Some(scope) = &self.partition {
                    match self.store.peers.get(peer) {
                        Some(p) if v["member"] != true && p.binding == field(&v, "binding") => (),
                        None if !scope.domestic
                            && v["member"] == true
                            && field(&v, "binding").is_empty() => {}
                        _ => return Err("设备绑定已变化，请重新确认".into()),
                    }
                }
                self.remove_peer(peer, true)?
            }
            "disconnect" => {
                if self.partition.is_some() {
                    if id.is_empty() || self.store.login.as_ref().is_none_or(|l| l.id != id) {
                        return Err("线路身份已变化，请重新确认".into());
                    }
                    if self.pair_view().is_some()
                        || self.store.tasks.values().any(|j| !j.phase.terminal())
                        || self.store.links.values().any(|l| l.active || l.valid())
                    {
                        return Err("请先完成或取消此线路的配对、传输和分享".into());
                    }
                }
                self.disconnect()?
            }
            "send" | "share" => {
                let client_id = field(&v, "clientId");
                if client_id.len() > 100 {
                    return Err("发送标识过长".into());
                }
                if self.store.login.is_none() {
                    return Err("请先完成私人部署或扫码绑定".into());
                }
                if op == "send" {
                    let peer = self
                        .store
                        .peers
                        .get(field(&v, "peer"))
                        .ok_or("设备已解绑，请重新选择目标")?;
                    if !field(&v, "binding").is_empty() && peer.binding != field(&v, "binding") {
                        return Err("原设备已解绑，请重新确认发送目标".into());
                    }
                    if !client_id.is_empty() {
                        if let Some(job) = self
                            .store
                            .tasks
                            .values()
                            .find(|j| j.send && j.client_id == client_id)
                        {
                            if job.peer != peer.id
                                || (!field(&v, "line").is_empty() && job.line != field(&v, "line"))
                            {
                                return Err("此任务已绑定另一个设备".into());
                            }
                            return Ok(json!(job.id));
                        }
                    }
                    if self
                        .store
                        .tasks
                        .values()
                        .filter(|j| !j.phase.terminal())
                        .count()
                        >= 96
                    {
                        return Err("未完成任务过多，请先处理部分任务".into());
                    }
                    let mut job = files::send_job(peer, &v, &self.vault.root)?;
                    job.line = match field(&v, "line") {
                        "" => String::new(),
                        "cloud" if !peer.domestic && !self.store.domestic_only => "cloud".into(),
                        "emqx" if self.store.emqx.is_some() => "emqx".into(),
                        _ => return Err("该设备未绑定所选线路".into()),
                    };
                    let id = job.id.clone();
                    let files = job.files.clone();
                    self.store.tasks.insert(id.clone(), job);
                    self.dirty = true;
                    if let Err(e) = self.persist() {
                        self.store.tasks.remove(&id);
                        return Err(e);
                    }
                    self.hash_files(&id, files);
                    return Ok(json!(id));
                }
                if self.store.domestic_only {
                    return Err(
                        "网页临时链接需要 Cloudflare 或兼容的私人服务，EMQX 仅用于已配对设备互传"
                            .into(),
                    );
                }
                if !client_id.is_empty() {
                    if let Some(link) = self.store.links.values().find(|l| l.client_id == client_id)
                    {
                        return Ok(json!(link.id));
                    }
                }
                return self.share(&v);
            }
            "revoke" => self.revoke_link(id)?,
            "permitEmqx" => {
                if !self.job_domestic(id)
                    || !self.store.settings.emqx_relay
                    || self.gate(id, true) != Some("relay")
                {
                    return Err("国内中转条件已变化，请重新确认".into());
                }
                let job = self.store.tasks.get_mut(id).ok_or("任务已结束")?;
                if !job.send
                    || job.phase != Phase::Blocked
                    || job.reason != "relay"
                    || v["relay"] != true
                {
                    return Err("仅可授权本次等待中转的发送任务".into());
                }
                job.allow_emqx_once = true;
                self.restart_task(id);
            }
            "permit" => {
                let relay = v["relay"] == true;
                let mobile = v["mobile"] == true;
                if let Some(link) = self.store.links.get_mut(id) {
                    if !link.valid() || link.permission_scope.is_empty() {
                        return Err("这次下载已结束".into());
                    }
                    match link.reason.as_str() {
                        "relay" if relay => link.allow_relay = true,
                        "mobile" if mobile => link.allow_mobile = true,
                        _ => return Err("下载状态已变化，请重新确认".into()),
                    }
                    self.wake_web(id)
                } else {
                    if relay && self.job_domestic(id) {
                        return Err("请单独确认本次 EMQX 加密中转".into());
                    }
                    let job = self.store.tasks.get_mut(id).ok_or("任务已结束")?;
                    job.allow_relay |= relay;
                    job.allow_mobile |= mobile;
                    if job.phase == Phase::Blocked {
                        self.restart_task(id)
                    }
                }
            }
            "accept" => {
                let mut candidates = BTreeMap::new();
                if let Some(items) = v["existing"].as_array() {
                    for x in items {
                        let i = integer(x, "index")?;
                        if i < MAX_FILES as u64 {
                            candidates.insert(i as usize, field(x, "path").to_owned());
                        }
                    }
                }
                let job = self.store.tasks.get_mut(id).ok_or("接收任务不存在")?;
                if job.phase == Phase::Received || job.accepted {
                    return Ok(Value::Null);
                }
                if job.send || job.phase != Phase::Incoming {
                    return Err("接收请求已失效".into());
                }
                job.accepted = true;
                self.prepare(id, candidates)
            }
            "pause" | "resume" | "cancel" | "reject" | "dismiss" => self.task_action(id, op)?,
            "saved" => self.acknowledge_local(id, &v)?,
            #[cfg(test)]
            "testRelay" => {
                self.force_relay = v["value"] == true;
            }
            #[cfg(test)]
            "testDropIceOffer" => self.drop_ice_offer = v["value"] == true,
            #[cfg(test)]
            "testDial" => {
                for (key, flag) in [
                    ("classic", &mut self.dial_test.classic),
                    ("noHint", &mut self.dial_test.no_hint),
                    ("variable", &mut self.dial_test.variable),
                    ("lostProof", &mut self.dial_test.lost_proof),
                    ("loseAccept", &mut self.dial_test.lose_accept),
                    ("loseReceipt", &mut self.dial_test.lose_receipt),
                    ("closeAtEof", &mut self.dial_test.close_at_eof),
                ] {
                    if let Some(value) = v[key].as_bool() {
                        *flag = value;
                    }
                }
                if v["expire"] == true {
                    self.expire_idle_for_test();
                }
                return Ok(
                    json!({"idle":self.idle.len(),"offers":self.dial_test.offers,
                    "probes":self.dial_test.probes,"hintGrants":self.dial_test.hint_grants}),
                );
            }
            #[cfg(test)]
            "testStalePort" => {
                self.stale_port = v["value"].as_u64().and_then(|n| u16::try_from(n).ok());
                self.stale_all = v["all"] == true;
                self.hide_refresh = v["old"] == true;
            }
            #[cfg(test)]
            "testFallback" => self.fallback(id),
            #[cfg(test)]
            "testCutLink" => self.interrupt_link = true,
            #[cfg(test)]
            "testCutApproval" => self.interrupt_confirmation = true,
            _ => return Err("未知的远程操作".into()),
        }
        Ok(Value::Null)
    }
    fn settings(&mut self, v: &Value) -> Result<()> {
        let new_emqx_limit = v
            .get("emqxLimit")
            .map(|n| {
                n.as_u64()
                    .filter(|n| (1_000_000..=10_000 * GB).contains(n))
                    .ok_or("国内线路月限额应在 1 MB 到 10000 GB 之间")
            })
            .transpose()?;
        if let Some(limit) = v.get("limit") {
            if !self.owner() {
                return Err("只有部署设备能调整本服务的月度上限".into());
            }
            let n = limit
                .as_u64()
                .filter(|n| (GB..=10_000 * GB).contains(n))
                .ok_or("月度中转上限应在 1 到 10000 GB 之间")?;
            self.store.settings.limit = n;
            self.store.settings.pending_limit = Some(n);
            if self.connected {
                self.hub(json!({"op":"limit","limit":n}))
            }
        }
        if let Some(n) = new_emqx_limit {
            self.store.settings.emqx_limit = n;
        }
        if let Some(value) = v["emqxRelay"].as_bool() {
            self.store.settings.emqx_relay = value;
            if !value {
                self.revoke_emqx_grants();
            }
        }
        if let Some(paused) = v["cloudPaused"].as_bool() {
            if paused != self.store.settings.cloud_paused {
                self.store.settings.cloud_paused = paused;
                self.cloud_offline("network", true);
            }
        }
        if let Some(paused) = v["emqxPaused"].as_bool() {
            if paused != self.store.settings.emqx_paused {
                self.store.settings.emqx_paused = paused;
                self.restart_domestic();
            }
        }
        let old = self.store.settings.enabled;
        if let Some(enabled) = v["enabled"].as_bool() {
            self.store.settings.enabled = enabled
        }
        if let Some(relay) = v["allowRelay"].as_bool() {
            self.store.settings.allow_relay = relay;
            if !relay {
                for job in self.store.tasks.values_mut() {
                    job.allow_relay = false
                }
                for link in self.store.links.values_mut() {
                    link.allow_relay = false
                }
            }
        }
        if let Some(mobile) = v["allowMobile"].as_bool() {
            self.store.settings.allow_mobile = mobile;
            if !mobile {
                self.invalidate_idle(None);
                for job in self.store.tasks.values_mut() {
                    job.allow_mobile = false
                }
                for link in self.store.links.values_mut() {
                    link.allow_mobile = false
                }
            }
        }
        self.dirty = true;
        if old != self.store.settings.enabled {
            self.offline(if old { "disabled" } else { "network" }, true);
        } else {
            self.review_routes()
        }
        Ok(())
    }
    fn disconnect(&mut self) -> Result<()> {
        if self.deploying.is_some() {
            return Err("请先取消部署".into());
        }
        if self
            .store
            .tasks
            .values()
            .any(|j| j.phase == Phase::Received)
        {
            return Err("请先保存已经收到的文件".into());
        }
        self.offline("disabled", true);
        self.pair = None;
        self.pending.clear();
        let old = std::mem::take(&mut self.store);
        // These two preferences apply to the application, including future bindings.
        self.store.settings.enabled = old.settings.enabled;
        self.store.settings.allow_mobile = old.settings.allow_mobile;
        self.store.meter.roll(&month());
        self.dirty = true;
        if let Err(e) = self.persist() {
            self.store = old;
            return Err(e);
        }
        for (id, j) in old.tasks {
            if !j.send {
                files::cleanup_parts(&self.vault.root, &id, j.files.len())
            }
        }
        self.error.clear();
        Ok(())
    }
    pub(super) fn remove_peer(&mut self, id: &str, explicit: bool) -> Result<()> {
        if !self.store.peers.contains_key(id) {
            if explicit && self.owner() && self.store.members.contains_key(id) && id != self.my_id()
            {
                self.queue_revoke(id);
                return Ok(());
            }
            return Err("该设备已不在绑定列表".into());
        }
        if explicit {
            if self.store.peers[id].domestic {
                self.send_peer(id, json!({"t":"unbound"}));
            } else {
                self.queue_revoke(id)
            }
        }
        self.drop_peer(id);
        self.store.peers.remove(id);
        self.store.inherited.remove(id);
        self.store.emqx_bindings.remove(id);
        let jobs: Vec<_> = self
            .store
            .tasks
            .iter()
            .filter(|(_, j)| j.peer == id && !j.phase.terminal() && j.phase != Phase::Received)
            .map(|(i, _)| i.clone())
            .collect();
        for task in jobs {
            self.pending.remove(&task);
            self.stop_flow(&task);
            let job = self.store.tasks.get_mut(&task).unwrap();
            job.set(Phase::Cancelled);
            if !job.send {
                files::cleanup_parts(&self.vault.root, &task, job.files.len())
            }
        }
        self.dirty = true;
        Ok(())
    }
    pub(super) fn revoked(&mut self, id: &str) {
        self.store.revoke.remove(id);
        if self
            .store
            .admission
            .as_ref()
            .is_some_and(|a| a.peer.id == id)
        {
            self.store.admission = None;
            self.error = "配对请求已失效，请刷新邀请码".into();
        }
        if self.store.login.as_ref().is_some_and(|l| l.id == id) {
            self.offline("disabled", false);
            let peers: Vec<_> = self.store.peers.keys().cloned().collect();
            for peer in peers {
                let _ = self.remove_peer(&peer, false);
            }
            for link in self.store.links.values_mut() {
                link.revoked = true
            }
            self.store.login = None;
            self.store.emqx = None;
            self.store.emqx_bindings.clear();
            self.store.domestic_only = false;
            self.store.admission = None;
            self.store.joining = None;
            self.store.members.clear();
            self.store.provisioning = None;
            self.store.revoke.clear();
            self.store.settings = Settings {
                enabled: self.store.settings.enabled,
                allow_mobile: self.store.settings.allow_mobile,
                ..Settings::default()
            };
            self.store.meter = Meter::default();
            self.store.meter.roll(&month());
            self.pair = None;
            self.error = "此设备已被移除，请重新扫码绑定".into()
        } else if self.store.peers.contains_key(id) {
            let _ = self.remove_peer(id, false);
        } else if let Some(link) = self.store.links.get_mut(id) {
            if link.left > 0 && link.expires > now() {
                link.revoked = true
            }
            self.end_web(id);
        } else if self.pair.as_ref().is_some_and(|p| p.id == id) {
            self.pair_problem("配对请求已失效，请刷新邀请码")
        }
        self.dirty = true
    }
    pub(super) fn deploy(&mut self, mut v: Value, reply: Response) {
        let token = Zeroizing::new(match v["token"].take() {
            Value::String(s) => s,
            _ => String::new(),
        });
        let domain = field(&v, "domain").trim().to_ascii_lowercase();
        let mode = field(&v, "mode");
        let workers = mode == "workers";
        let zone = field(&v, "zoneId").to_owned();
        let account = field(&v, "accountId").to_owned();
        let fail = if self.deploying.is_some()
            || self.domestic.checking()
            || self.pair.is_some()
            || self.pending_owner().is_some()
            || (self.store.login.is_some() && !self.store.domestic_only)
            || self.store.admission.is_some()
            || self.store.joining.is_some()
            || self.store.tasks.values().any(|job| !job.phase.terminal())
        {
            Some("请先完成或退出已有的远程配置")
        } else if !matches!(mode, "" | "workers" | "custom")
            || workers && (!domain.is_empty() || !zone.is_empty())
        {
            Some("地址类型已变化，请重新确认部署方式")
        } else if !workers && (!valid_domain(&domain) || zone.is_empty()) {
            Some("请选择域名并填写有效的子域名")
        } else if token.trim().is_empty() {
            Some("请先提供短期部署 Token")
        } else if !self.online {
            Some("请先连接网络")
        } else {
            None
        };
        if let Some(msg) = fail {
            let _ = reply.send(Err(msg.to_owned()));
            return;
        }
        let cloud = deploy::Cloud::new(token.trim());
        drop(token);
        #[cfg(test)]
        let cloud = self.test_cloud.take().map(Ok).unwrap_or(cloud);
        let cloud = match cloud {
            Ok(client) => client,
            Err(e) => {
                let _ = reply.send(Err(e));
                return;
            }
        };
        self.offline("network", true);
        let cancel = Arc::new(AtomicBool::new(false));
        let progress = Arc::new(AtomicU8::new(0));
        self.deploying = Some(Deploy {
            workers,
            progress: progress.clone(),
            relay: v["allowRelay"] == true,
            reply,
            cancel: cancel.clone(),
        });
        self.error.clear();
        let done = self.done.clone();
        // New profiles never borrow an ID from the domestic service.
        let owner = self
            .store
            .login
            .as_ref()
            .map(|l| l.id.clone())
            .unwrap_or_else(crypto::id);
        tokio::spawn(async move {
            let auth = Key::new();
            let hash = auth.hash();
            let target = deploy::Target {
                account: &account,
                zone: (!workers).then_some(zone.as_str()),
                domain: &domain,
                owner: &owner,
                hash: &hash,
                cancelled: &cancel,
                progress: &progress,
            };
            let result = cloud
                .deploy(&target, |resolved| async {
                    let login = Login {
                        personal: false,
                        domain: resolved,
                        id: owner.clone(),
                        auth,
                        owner: true,
                    };
                    let (ack, done_saving) = oneshot::channel();
                    done.send(Work::Provision(login, ack))
                        .await
                        .map_err(|_| "远程服务已停止")?;
                    done_saving.await.map_err(|_| "未能保存部署信息")?
                })
                .await;
            drop(cloud);
            let _ = done.send(Work::Deploy(result)).await;
        });
    }
    pub(super) fn save_provisioning(&mut self, login: Login) -> Result<()> {
        if self
            .deploying
            .as_ref()
            .is_none_or(|d| d.cancel.load(Ordering::Acquire))
        {
            return Err("已取消部署。".into());
        }
        self.store.provisioning = Some(login);
        self.dirty = true;
        if let Err(e) = self.persist() {
            self.store.provisioning = None;
            return Err(e);
        }
        Ok(())
    }

    pub(super) fn deployed(&mut self, result: Result<()>) {
        let Some(deployment) = self.deploying.take() else {
            return;
        };
        let result = result.and_then(|_| {
            self.store
                .provisioning
                .take()
                .ok_or_else(|| "部署信息缺失，请重新部署。".to_string())
        });
        let result = result.map(|login| {
            self.store.login = Some(login);
            self.store.domestic_only = false;
            if self.partition.is_none() {
                self.store.settings.enabled = true;
            }
            self.store.settings.cloud_paused = false;
            self.store.settings.allow_relay = deployment.relay;
            self.reconnect = Instant::now();
            self.error.clear()
        });
        if let Err(e) = &result {
            self.store.provisioning = None;
            self.error = e.clone()
        }
        self.dirty = true;
        let save = self.persist();
        let _ = deployment.reply.send(result.and(save).map(|_| Value::Null));
    }
}
