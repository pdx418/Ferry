use super::*;

impl Engine {
    pub(super) fn hub(&mut self, value: Value) {
        if !self.connected {
            return;
        }
        let text = value.to_string();
        if text.len() > crypto::MAX_CONTROL || self.controls.len() >= 256 {
            self.error = "连接繁忙，正在重连".to_owned();
            self.cloud_offline("network", false);
            return;
        }
        self.controls.push_back(Message::Text(text.into()));
    }
    pub(super) fn flush_controls(&mut self) {
        if let Some(socket) = &self.socket {
            while let Some(value) = self.controls.pop_front() {
                match socket.queue.try_send(value) {
                    Ok(()) => (),
                    Err(mpsc::error::TrySendError::Full(v)) => {
                        self.controls.push_front(v);
                        break;
                    }
                    Err(_) => {
                        self.cloud_offline("network", false);
                        break;
                    }
                }
            }
        }
    }
    pub(super) fn queue_revoke(&mut self, id: &str) {
        self.store.revoke.insert(id.into());
        self.dirty = true;
        self.hub(json!({"op":"revoke","id":id}))
    }
    pub(super) fn sealed_from(&mut self, from: &str, to: &str, key: &Key, value: &Value) {
        let data = value.to_string();
        match key.seal(crypto::aad(from, to, 'c').as_bytes(), data.as_bytes()) {
            Ok(body) => self.hub(json!({"op":"send","to":to,"body":crypto::b64(body)})),
            Err(e) => self.error = e,
        }
    }
    pub(super) fn sealed(&mut self, to: &str, key: &Key, value: &Value) {
        let from = self.my_id().to_owned();
        self.sealed_from(&from, to, key, value)
    }
    pub(super) fn peer_control(&mut self, to: &str, key: &Key, value: &Value) {
        if self.on_domestic(to) {
            self.domestic_control(to, key, value)
        } else {
            self.sealed(to, key, value)
        }
    }
    pub(super) fn decode(&self, from: &str, key: &Key, cipher: &[u8]) -> Option<Value> {
        let data = key
            .open(crypto::aad(from, self.my_id(), 'c').as_bytes(), cipher)
            .ok()?;
        serde_json::from_slice(&data).ok()
    }
    pub(super) fn offline(&mut self, reason: &str, immediate: bool) {
        // A full reconnect already synchronizes pending jobs via peer_back.
        self.route_retries.clear();
        self.invalidate_idle(None);
        self.cancel_verification();
        self.restart_domestic();
        self.cloud_offline(reason, immediate);
    }
    pub(super) fn cloud_offline(&mut self, reason: &str, immediate: bool) {
        self.connect_error = None;
        self.connected = false;
        self.generation = self.generation.wrapping_add(1);
        self.socket = None;
        self.controls.clear();
        self.present.clear();
        self.admin_online.clear();
        self.visitors.clear();
        if self.domestic.online() {
            let lost: Vec<_> = self
                .contacts
                .iter()
                .filter(|(_, c)| !c.domestic)
                .map(|(id, _)| id.clone())
                .collect();
            for id in lost {
                self.drop_peer(&id)
            }
            let web: Vec<_> = self
                .active
                .iter()
                .filter(|(_, f)| f.web)
                .map(|(id, _)| id.clone())
                .collect();
            for id in web {
                self.end_web(&id)
            }
        } else {
            self.manifests.clear();
            self.offers.clear();
            self.contacts.clear();
            self.last_offer.clear();
            self.stop_all(reason);
        }
        for link in self.store.links.values_mut() {
            link.registered = false;
            link.active = false;
            link.reason.clear()
        }
        if immediate {
            self.reconnect = Instant::now();
            self.attempts = 0
        } else {
            self.attempts = (self.attempts + 1).min(6);
            self.reconnect = Instant::now() + Duration::from_millis(500 * (1 << self.attempts));
        }
        self.dirty = true;
    }
    pub(super) fn drop_peer(&mut self, id: &str) {
        self.invalidate_idle(Some(id));
        self.present.remove(id);
        self.contacts.remove(id);
        self.offers.retain(|(peer, _), _| peer != id);
        if self.store.links.contains_key(id) {
            self.end_web(id)
        }
        let affected: Vec<_> = self
            .store
            .tasks
            .iter()
            .filter(|(_, j)| j.peer == id && j.phase.pending())
            .map(|(i, _)| i.clone())
            .collect();
        for job in affected {
            self.block(&job, "peer", false)
        }
    }
    fn hello(&mut self, v: &Value) {
        if self.connected {
            return;
        }
        self.attempts = 0;
        self.error.clear();
        self.connect_error = None;
        self.connected = true;
        if !self.finish_join(v) {
            return;
        }
        self.update_meter(v);
        if self.pending_owner().is_some() {
            self.store.login = self.store.provisioning.take();
            self.store.domestic_only = false;
            self.store.settings.allow_relay = false;
            self.dirty = true;
        } else if self.store.login.is_none() && self.store.provisioning.is_some() {
            self.store.login = self.store.provisioning.take();
            self.dirty = true
        }
        let ids = v["online"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
            .filter(|s| crypto::raw_id(s).is_ok())
            .map(str::to_owned)
            .collect::<Vec<_>>();
        self.present = ids.iter().cloned().collect();
        if self.store.login.is_none() {
            self.joining_ready(field(v, "host"));
            return;
        }
        // The device might have been offline while a binding was revoked. Reconcile
        // before attempting a handshake or forwarding any queued manifests.
        if let (Some(members), Some(bound)) = (v["members"].as_array(), v["bound"].as_array()) {
            let members = members
                .iter()
                .filter_map(Value::as_str)
                .collect::<HashSet<_>>();
            let bound = bound
                .iter()
                .filter_map(Value::as_str)
                .collect::<HashSet<_>>();
            if members.contains(self.my_id()) && bound.is_subset(&members) {
                if let Some(id) = self
                    .store
                    .admission
                    .as_ref()
                    .filter(|a| !a.peer.domestic)
                    .map(|a| a.peer.id.clone())
                {
                    self.resume_admission(&id, bound.contains(id.as_str()));
                }
                if !self.owner() {
                    self.store
                        .revoke
                        .retain(|id| !members.contains(id.as_str()) || bound.contains(id.as_str()));
                }
                let retired = self
                    .store
                    .peers
                    .keys()
                    .filter(|id| !self.store.peers[*id].domestic && !bound.contains(id.as_str()))
                    .cloned()
                    .collect::<Vec<_>>();
                for id in retired {
                    self.revoked(&id)
                }
            }
        }
        if let Some(limit) = self.store.settings.pending_limit {
            self.hub(json!({"op":"limit","limit":limit}))
        }
        for id in self.store.revoke.clone() {
            self.hub(json!({"op":"revoke","id":id}))
        }
        let _ = self.grant_pair();
        self.register_links();
        for id in ids {
            self.cloud_present(&id)
        }
    }
    fn update_roster(&mut self, v: &Value) {
        if !self.owner() {
            return;
        }
        let Some(members) = v["members"].as_array().filter(|m| m.len() <= 128) else {
            return;
        };
        let Ok(ids) = members
            .iter()
            .map(|raw| {
                let id = raw.as_str().ok_or("无效设备")?;
                crypto::raw_id(id)?;
                Ok::<_, String>(id)
            })
            .collect::<Result<HashSet<_>>>()
        else {
            return;
        };
        if !ids.contains(self.my_id()) {
            return;
        }
        self.admin_online = v["online"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
            .filter(|id| ids.contains(*id))
            .map(str::to_owned)
            .collect();
        let mut known = BTreeMap::new();
        for id in ids {
            if id == self.my_id() {
                continue;
            }
            let name = self
                .store
                .peers
                .get(id)
                .map(|p| p.name.clone())
                .or_else(|| self.store.members.get(id).cloned())
                .unwrap_or_else(|| format!("设备 · {}", &id[..8]));
            known.insert(id.to_owned(), name);
        }
        if self.store.members != known {
            self.store.members = known;
            self.dirty = true;
        }
    }
    fn update_meter(&mut self, v: &Value) {
        let previous_usage = self.store.meter.usage;
        if let Some(m) = v["month"].as_str().filter(|m| m.len() == 7) {
            // A delayed service sample cannot reset the local MQTT budget.
            if m == month() {
                self.store.meter.roll(m);
            } else {
                return;
            }
        }
        if let Some(n) = v["usage"].as_u64() {
            self.store.meter.usage = n
        }
        let before = self.store.settings.limit;
        if let Some(limit) = v["limit"]
            .as_u64()
            .filter(|n| (GB..=10_000 * GB).contains(n))
        {
            let requested = self.store.settings.pending_limit;
            if requested == Some(limit) {
                self.store.settings.pending_limit = None
            }
            if requested.is_none() || requested == Some(limit) {
                self.store.settings.limit = limit
            }
        }
        self.dirty = true;
        if self.store.settings.limit != before || self.store.meter.usage < previous_usage {
            self.review_routes()
        }
    }
    pub(super) fn on_signal(
        &mut self,
        message: std::result::Result<Message, signal::ConnectError>,
    ) {
        match message {
            Ok(Message::Text(text)) => {
                if let Ok(v) = serde_json::from_str::<Value>(&text) {
                    self.receive_hub(v)
                }
            }
            Ok(Message::Binary(bytes)) if self.connected && bytes.len() >= 16 + 28 => {
                let from = crypto::b64(&bytes[..16]);
                if self.ready(&from) && !self.on_domestic(&from) {
                    self.inbound(&from, &bytes[16..], None, false)
                }
            }
            Err(failure) => {
                self.cloud_offline("network", false);
                if self.online {
                    self.connect_error = Some(failure)
                }
            }
            _ => {}
        }
    }
    fn receive_hub(&mut self, v: Value) {
        let id = field(&v, "id");
        match field(&v, "op") {
            "ready" => self.hello(&v),
            "error" => self.server_error(id, field(&v, "code")),
            _ if !self.connected => (),
            "meter" => self.update_meter(&v),
            "roster" => self.update_roster(&v),
            "presence" if crypto::raw_id(id).is_ok() => {
                if self.store.peers.get(id).is_some_and(|p| p.domestic) {
                    return;
                }
                if !self.on_domestic(id) {
                    self.drop_peer(id);
                } else {
                    self.present.remove(id);
                }
                if v["online"] == true {
                    self.present.insert(id.into());
                    self.resume_admission(id, v["permanent"] == true);
                    self.cloud_present(id);
                    if self.store.login.is_none()
                        && self.pair.as_ref().is_some_and(|p| p.login.is_some())
                    {
                        self.joining_ready(id)
                    }
                }
            }
            "recv" => {
                let from = field(&v, "from");
                if !self.present.contains(from) {
                    return;
                }
                let Ok(bytes) = crypto::unb64(field(&v, "body")) else {
                    return;
                };
                if self.pair_message(from, &bytes) {
                    return;
                }
                if self.store.links.contains_key(from) {
                    self.web_message(from, &bytes)
                } else if !self.on_domestic(from) {
                    self.receive_peer(from, &bytes)
                }
            }
            "granted" => {
                self.pair_granted(id);
                if let Some(link) = self.store.links.get_mut(id) {
                    link.registered = true
                }
            }
            "promoted" => self.promoted(id),
            "admitted" => self.resume_admission(id, true),
            "revoked" => {
                if field(&v, "reason") != "unbound" {
                    self.store.members.remove(id);
                    self.admin_online.remove(id);
                }
                self.revoked(id)
            }
            _ => (),
        }
    }
    fn server_error(&mut self, id: &str, code: &str) {
        match code {
            "auth" => {
                if self.pending_owner().is_some() {
                    self.store.provisioning = None;
                    self.cloud_offline("disabled", false);
                    self.error = "新部署未完成，原有 EMQX 绑定已保留。请核对私人服务。".into();
                    self.dirty = true;
                    return;
                }
                if self.recover_confirmation() {
                    return;
                }
                if self.store.joining.take().is_some() {
                    self.offline("network", true);
                    self.error = "对方未完成授权或邀请已失效，请重新扫码".into();
                } else if self
                    .pair
                    .as_ref()
                    .is_some_and(|p| !p.domestic && p.login.is_some())
                {
                    self.pair_problem("邀请失效或已使用，请在原设备刷新后重试");
                } else if let Some(login) = self.store.login.as_ref().filter(|s| !s.owner) {
                    self.revoked(&login.id.clone());
                } else {
                    self.offline("disabled", false);
                    self.error = "私人服务未认可此设备，可能已被移除，请重新绑定".into();
                    if self.store.login.is_some() {
                        if self.partition.is_some() {
                            self.store.settings.cloud_paused = true;
                        } else {
                            self.store.settings.enabled = false;
                        }
                    } else {
                        self.store.provisioning = None
                    }
                    self.dirty = true;
                }
            }
            "offline" if !self.on_domestic(id) => self.drop_peer(id),
            "offline" => {
                self.present.remove(id);
            }
            "limit" => {
                let flow_ids = self
                    .active
                    .iter()
                    .filter(|(_, f)| f.peer == id && f.transport == Transport::Relay)
                    .map(|(id, _)| id.clone())
                    .collect::<Vec<_>>();
                for flow in flow_ids {
                    self.block(&flow, "limit", true)
                }
            }
            _ => {
                let err = match code {
                    "capacity" => "本服务已达到设备和链接数量上限",
                    "conflict" => "此邀请已使用或失效",
                    "forbidden" => "当前设备无权执行此操作",
                    _ => "私人服务未接受本次请求",
                };
                if !id.is_empty() && self.pair.as_ref().is_some_and(|p| p.id == id) {
                    self.pair_problem(err)
                } else if self.store.links.contains_key(id) {
                    self.fail(id, err)
                } else {
                    self.error = err.into()
                }
            }
        }
    }
}

#[cfg(test)]
#[test]
fn interrupted_worker_does_not_retire_mqtt_identity() {
    let root = crate::vault::test::dir().canonicalize().unwrap();
    for accepted in [false, true] {
        let device = root.join(accepted.to_string());
        let key = Key::new();
        let open = || {
            Engine::new(
                &device,
                key.clone(),
                "local".into(),
                "fp".into(),
                Endpoint {
                    local: Some("ws://127.0.0.1:0/v1/ws".into()),
                },
            )
            .unwrap()
        };
        let mut e = open();
        let id = crypto::id();
        e.store.domestic_only = true;
        e.store.login = Some(Login {
            id: id.clone(),
            domain: "broker.example.test".into(),
            auth: Key::new(),
            owner: false,
            personal: false,
        });
        e.store.provisioning = Some(Login {
            id: id.clone(),
            domain: "worker.example.test".into(),
            auth: Key::new(),
            owner: true,
            personal: false,
        });
        e.store.settings.emqx_limit = 18_000_000;
        e.dirty = true;
        e.persist().unwrap();
        drop(e);
        let mut e = open();
        assert_eq!(e.login().unwrap().domain, "worker.example.test");
        if accepted {
            e.hello(&json!({}));
        } else {
            e.server_error("", "auth");
        }
        assert_eq!(e.owner(), accepted);
        assert_eq!(e.my_id(), id);
        assert_eq!(e.store.domestic_only, !accepted);
        assert!(e.store.provisioning.is_none());
        assert_eq!(e.store.settings.emqx_limit, 18_000_000);
        assert!(!e.store.settings.allow_relay);
        assert_eq!(
            e.login().unwrap().domain,
            if accepted {
                "worker.example.test"
            } else {
                "broker.example.test"
            }
        );
    }
    std::fs::remove_dir_all(root).unwrap();
}
