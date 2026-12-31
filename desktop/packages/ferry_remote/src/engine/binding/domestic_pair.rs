use super::*;

impl Engine {
    fn domestic_host(&self) -> Result<&str> {
        let c = self
            .store
            .emqx
            .as_ref()
            .ok_or("请先在本机配置与原设备相同的 EMQX 地址和客户端认证")?;
        if !self.domestic.online() || self.store.login.is_none() {
            return Err("请先连接国内线路".into());
        }
        if self.store.joining.is_some() || self.store.admission.is_some() {
            return Err("请先完成或取消上一次配对".into());
        }
        Ok(&c.host)
    }
    pub(in crate::engine) fn invite_domestic(&mut self) -> Result<Value> {
        let domain = self.domestic_host()?;
        let me = self.my_id().to_owned();
        let id = crypto::id();
        let token = Key::new();
        let expires = now() + 120_000;
        let code = format!(
            "ferry://join/emqx/{domain}/{me}/{id}/{}/{expires}",
            token.encoded()
        );
        let mut p = Pair::new(me, id, token, expires, None, code.clone())?;
        p.domestic = true;
        self.deny();
        self.pair = Some(p);
        Ok(json!({"code":code,"expires":expires}))
    }
    pub(in crate::engine) fn join_domestic(&mut self, code: &str) -> Result<()> {
        let domain = self.domestic_host()?;
        let parts = code
            .trim()
            .strip_prefix("ferry://join/emqx/")
            .ok_or("请使用国内线路配对码")?
            .split('/')
            .collect::<Vec<_>>();
        let [address, host, id, key, ts] = parts.as_slice() else {
            return Err("配对码格式不正确".into());
        };
        if *address != domain {
            return Err("两台设备的 EMQX 地址不同，请检查国内线路设置".into());
        }
        raw_id(host)?;
        raw_id(id)?;
        if *host == self.my_id() || *id == self.my_id() || host == id {
            return Err("请扫描另一台设备的配对码".into());
        }
        if self.store.peers.contains_key(*host) {
            return Err("这台设备已绑定，无需重复扫码".into());
        }
        let expires = ts.parse::<u64>().map_err(|_| "配对时间无效")?;
        if expires <= now() || expires > now() + 150_000 {
            return Err("配对码已失效，或设备时间不同步".into());
        }
        let mut p = Pair::new(
            (*host).into(),
            (*id).into(),
            Key::parse(key)?,
            expires,
            self.store.login.clone(),
            String::new(),
        )?;
        p.domestic = true;
        p.guest = self.my_id().into();
        self.deny();
        self.pair = Some(p);
        self.domestic_pair_tick();
        Ok(())
    }
    pub(in crate::engine) fn domestic_pair_tick(&mut self) {
        if let Some(a) = self
            .store
            .admission
            .as_ref()
            .filter(|a| a.peer.domestic && a.expires > now())
        {
            if self.domestic.admission_retry <= Instant::now() {
                self.domestic.admission_retry = Instant::now() + Duration::from_secs(3);
                let proof = a.peer.key.derive(&[], b"ferry.accept.v1").hash();
                self.domestic_control(
                    &a.peer.id.clone(),
                    &a.token.clone(),
                    &json!({"t":"approved","proof":proof}),
                );
            }
            return;
        }
        let Some(p) = self.pair.as_mut().filter(|p| {
            p.domestic
                && p.login.is_some()
                && !p.failed()
                && p.retry <= Instant::now()
                && p.expires > now()
        }) else {
            return;
        };
        p.retry = Instant::now() + Duration::from_secs(3);
        let Some(key) = &p.permanent else { return };
        let req = json!({"t":"join","name":self.name,"fingerprint":self.fingerprint,"hash":key.hash(),"pk":p.public});
        let host = p.host.clone();
        let token = p.token.clone();
        self.domestic_control(&host, &token, &req)
    }
    // The host only promotes the device after receiving a challenge sealed
    // with the agreed key. Repeated instructions are safe after a lost packet.
    pub(in crate::engine) fn domestic_pair_message(&mut self, from: &str, bytes: &[u8]) -> bool {
        if let Some(a) = self
            .store
            .admission
            .as_ref()
            .filter(|a| a.peer.domestic && a.peer.id == from && a.expires > now())
        {
            let Some(v) = self.domestic_decode(from, &a.peer.key, bytes) else {
                if self
                    .domestic_decode(from, &a.token, bytes)
                    .is_some_and(|v| field(&v, "t") == "denied")
                {
                    self.store.admission = None;
                    self.dirty = true;
                    self.error = "对方已取消配对，请重新生成邀请码".into();
                }
                return true;
            };
            if field(&v, "t") != "syn" || raw_id(field(&v, "challenge")).is_err() {
                return true;
            }
            let a = self.store.admission.take().unwrap();
            if self.save_domestic_peer(a.peer.clone()).is_err() {
                self.store.admission = Some(a);
                return true;
            }
            return false;
        }
        let Some(p) = self
            .pair
            .as_ref()
            .filter(|p| p.domestic && !p.failed() && p.expires > now())
        else {
            return false;
        };
        let join = p.login.is_some();
        if (join && p.host != from) || (!join && !p.guest.is_empty() && p.guest != from) {
            return false;
        }
        let Some(v) = self.domestic_decode(from, &p.token, bytes) else {
            return false;
        };
        if !join && p.guest.is_empty() {
            if field(&v, "t") != "join" {
                return true;
            }
            self.pair.as_mut().unwrap().guest = from.into();
        }
        self.pair_step(from, v)
    }
    pub(super) fn save_domestic_peer(&mut self, peer: Peer) -> Result<()> {
        if self.store.peers.contains_key(&peer.id) || self.my_id() == peer.id {
            return Err("这台设备已绑定".into());
        }
        let id = peer.id.clone();
        self.store.peers.insert(id.clone(), peer);
        self.dirty = true;
        if let Err(e) = self.persist() {
            self.store.peers.remove(&id);
            return Err(e);
        }
        Ok(())
    }
}
