use super::*;
use crate::model::Phase::*;

const PART: usize = 48 * 1024;

// A peer's gate is informational. Never expose its raw text or offer local consent for it.
fn peer_gate(reason: &str) -> &'static str {
    match reason {
        "directOnly" => "directOnly",
        "relay" => "peerRelay",
        "mobile" => "peerMobile",
        "limit" => "peerLimit",
        "disabled" => "peerDisabled",
        "network" | "offline" => "peerNetwork",
        _ => "peerWaiting",
    }
}

impl Engine {
    pub(super) fn recover_hashing(&mut self) {
        let mut jobs = Vec::new();
        for j in self.store.tasks.values() {
            if j.send && j.phase == Hashing {
                jobs.push((j.id.clone(), j.files.clone()))
            }
        }
        for l in self.store.links.values() {
            if l.valid() && l.file.sha256.is_empty() {
                jobs.push((l.id.clone(), vec![l.file.clone()]))
            }
        }
        for (id, files) in jobs {
            self.hash_files(&id, files)
        }
    }
    fn begin_work(&mut self, id: &str) -> (String, CancellationToken) {
        let cancel = CancellationToken::new();
        let tag = crypto::id();
        self.pending.insert(
            id.into(),
            FileWork {
                tag: tag.clone(),
                cancel: cancel.clone(),
            },
        );
        (tag, cancel)
    }
    pub(super) fn hash_files(&mut self, id: &str, files: Vec<FileEntry>) {
        let (tag, cancel) = self.begin_work(id);
        let id = id.to_owned();
        let tx = self.done.clone();
        tokio::task::spawn_blocking(move || {
            let res = files::hash_sources(files, cancel);
            let _ = tx.blocking_send(Work::Hash(id, tag, res));
        });
    }
    pub(super) fn hashed(&mut self, id: String, result: Result<Vec<FileEntry>>) {
        let mut entries = match result {
            Ok(v) => v,
            Err(e) => return self.fail(&id, e),
        };
        self.dirty = true;
        if let Some(j) = self.store.tasks.get_mut(&id) {
            j.files = entries;
            j.file_set = crypto::id();
            if let Err(e) = files::validate(&j.manifest(), true) {
                return self.fail(&id, e);
            }
            j.set(Waiting);
            self.offer(&id)
        } else if let Some(link) = self.store.links.get_mut(&id) {
            if let Some(first) = entries.pop() {
                link.file = first;
                self.register_link(&id)
            }
        }
    }
    pub(super) fn prepare(&mut self, id: &str, candidates: BTreeMap<usize, String>) {
        self.stop_flow(id);
        let Some(job) = self.store.tasks.get_mut(id) else {
            return;
        };
        if job.send || !job.accepted {
            return;
        }
        job.set(Verifying);
        let job = job.clone();
        self.dirty = true;
        let (tag, cancel) = self.begin_work(id);
        let index = job
            .files
            .iter()
            .filter_map(|f| {
                self.store
                    .index
                    .get(&f.sha256)
                    .map(|path| (f.sha256.clone(), path.clone()))
            })
            .collect();
        let root = self.vault.root.clone();
        let tx = self.done.clone();
        let id = id.to_owned();
        tokio::task::spawn_blocking(move || {
            let result = files::prepare(&root, job, candidates, index, &cancel);
            let _ = tx.blocking_send(Work::Prepare(id, tag, result));
        });
    }
    pub(super) fn prepared(&mut self, id: String, result: Result<files::Prepared>) {
        let prepared = match result {
            Ok(data) => data,
            Err(e) => return self.fail(&id, e),
        };
        let Some(job) = self.store.tasks.get_mut(&id) else {
            return;
        };
        job.files = prepared.files;
        job.file_set = crypto::id();
        job.skipped = job.total - prepared.sink.len;
        job.done = job.skipped + prepared.sink.pos;
        self.dirty = true;
        let peer = job.peer.clone();
        let cloud_allowed = self.store.settings.allow_relay || job.allow_relay;
        let domestic = self.job_domestic(&id);
        let relay = !domestic && cloud_allowed;
        if prepared.sink.len == prepared.sink.pos {
            return self.finish_receiving(&id, prepared.sink, None);
        }
        if let Some(reason) = self.gate(&id, false) {
            self.block(&id, reason, true);
            return;
        }
        let session = crypto::id();
        let offset = prepared.sink.pos;
        let mut flow = Flow::receiver(&peer, &session, prepared.sink);
        self.store.tasks.get_mut(&id).unwrap().set(Connecting);
        // Bitset keeps the acceptance frame bounded, even for large directories.
        let mut bits = vec![0u8; self.store.tasks[&id].files.len().div_ceil(8)];
        for i in prepared.skip {
            bits[i / 8] |= 1 << (i % 8)
        }
        let mut accept = json!({"t":"accept","id":id,"session":session,"offset":offset,
            "skip":crypto::b64(bits),"relay":relay,"ice":1,"adaptive":1});
        if domestic {
            if self.store.settings.emqx_relay
                && self.store.meter.emqx_usage < self.store.settings.emqx_limit
            {
                accept["emqxRelay"] = json!(1);
            }
            flow.one_port = true;
            accept["onePort"] = json!(1);
        }
        self.offer_reuse(&mut flow, &mut accept);
        #[cfg(test)]
        if self.dial_test.classic {
            accept.as_object_mut().unwrap().remove("adaptive");
        }
        self.active.insert(id.clone(), flow);
        #[cfg(test)]
        if accept.get("reuse").is_some() && std::mem::take(&mut self.dial_test.lose_accept) {
            return;
        }
        self.send_peer(&peer, accept)
    }
    pub(super) fn finish_receiving(&mut self, id: &str, sink: files::Sink, flow: Option<Flow>) {
        let Some(job) = self.store.tasks.get_mut(id) else {
            return;
        };
        let peer = job.peer.clone();
        if let Err(e) = sink.finish(job) {
            self.send_peer(&peer, json!({"t":"failed","id":id}));
            return self.fail(id, e);
        }
        let skipped = job.skipped;
        self.dirty = true;
        if self.persist().is_ok() {
            let mut receipt = json!({"t":"complete","id":id,"skipped":skipped});
            if let Some(flow) = flow.filter(|f| f.adaptive && f.transport == Transport::Direct) {
                receipt["session"] = json!(flow.session);
                self.park(id, flow);
            }
            #[cfg(test)]
            if std::mem::take(&mut self.dial_test.lose_receipt) {
                return;
            }
            self.send_peer(&peer, receipt)
        }
    }
    pub(super) fn acknowledge_local(&mut self, id: &str, v: &Value) -> Result<()> {
        let paths = v["paths"].as_array().ok_or("缺少接收结果")?;
        let j = self.store.tasks.get_mut(id).ok_or("接收记录不存在")?;
        if j.phase == Done && !j.send {
            return Ok(());
        }
        if j.send || j.phase != Received || paths.len() != j.files.len() {
            return Err("保存结果与接收任务不匹配".into());
        }
        if paths
            .iter()
            .any(|s| s.as_str().is_none_or(|s| s.is_empty() || s.len() > 32768))
        {
            return Err("请先完成文件保存".into());
        }
        let old = j.clone();
        let old_index = self.store.index.clone();
        j.file_set = crypto::id();
        for (f, path) in j.files.iter_mut().zip(paths) {
            let path = path.as_str().unwrap();
            if Path::new(path).is_absolute() && !Path::new(path).starts_with(&self.vault.root) {
                self.store.index.insert(f.sha256.clone(), path.to_owned());
            }
            f.path = path.into();
        }
        while self.store.index.len() > 4096 {
            self.store.index.pop_first();
        }
        j.set(Done);
        self.dirty = true;
        if let Err(e) = self.persist() {
            self.store.tasks.insert(id.to_owned(), old);
            self.store.index = old_index;
            return Err(e);
        }
        files::cleanup_parts(&self.vault.root, id, old.files.len());
        Ok(())
    }
    pub(super) fn task_action(&mut self, id: &str, op: &str) -> Result<()> {
        let Some(j) = self.store.tasks.get(id) else {
            return Err("任务不存在".into());
        };
        let peer = j.peer.clone();
        let p = j.phase;
        let sending = j.send;
        let count = j.files.len();
        self.route_retries.cancel(id);
        if op == "dismiss" {
            if !p.terminal() && p != Failed {
                return Err("请先完成或取消任务".into());
            }
            self.stop_flow(id);
            self.pending.remove(id);
            self.last_offer.remove(id);
            self.manifests.remove(id);
            let j = self.store.tasks.remove(id).unwrap();
            self.store.receipts.insert(
                id.to_owned(),
                Receipt {
                    peer,
                    phase: if p == Failed { Cancelled } else { p },
                    when: now(),
                },
            );
            self.dirty = true;
            if !sending {
                files::cleanup_parts(&self.vault.root, id, j.files.len())
            }
            return Ok(());
        }
        if p.terminal() || p == Received {
            return Err("任务已结束".into());
        }
        if op == "resume" {
            if p != Paused && p != Failed && p != Blocked {
                return Err("该任务不需要继续".into());
            }
            let prompt = !sending && !j.accepted;
            let job = self.store.tasks.get_mut(id).unwrap();
            job.resume_pending = true;
            self.notify_resume(id);
            if prompt {
                // A pause can arrive while the receiver is still looking at the offer.
                // Resuming the offer restores the consent prompt, never silently accepts it.
                self.store.tasks.get_mut(id).unwrap().set(Incoming);
                self.dirty = true;
                return Ok(());
            }
            if sending && p == Failed {
                let job = self.store.tasks.get_mut(id).unwrap();
                job.set(Hashing);
                let files = job.files.clone();
                self.hash_files(id, files)
            } else {
                self.restart_task(id)
            }
            self.dirty = true;
            return Ok(());
        }
        let phase = match op {
            "reject" if !sending && p == Incoming => Rejected,
            "cancel" => Cancelled,
            "pause" if !matches!(p, Incoming | Hashing | Failed) => Paused,
            _ => return Err("当前状态不能执行此操作".into()),
        };
        self.stop_flow(id);
        self.pending.remove(id);
        self.manifests.remove(id);
        let job = self.store.tasks.get_mut(id).unwrap();
        job.set(phase);
        if phase == Paused {
            job.hold = crypto::id();
        }
        let hold = job.hold.clone();
        if !sending && phase.terminal() {
            files::cleanup_parts(&self.vault.root, id, count)
        }
        self.send_peer(&peer, json!({"t":op,"id":id,"hold":hold}));
        self.dirty = true;
        Ok(())
    }
    fn notify_resume(&mut self, id: &str) {
        let Some(job) = self.store.tasks.get(id).filter(|j| j.resume_pending) else {
            return;
        };
        let peer = job.peer.clone();
        self.send_peer(&peer, json!({"t":"resume","id":id,"hold":job.hold}));
    }
    pub(super) fn peer_back(&mut self, peer: &str) {
        let jobs: Vec<_> = self
            .store
            .tasks
            .values()
            .filter(|j| {
                j.peer == peer
                    && (j.resume_pending
                        || j.phase.pending()
                        || !j.send && matches!(j.phase, Incoming | Paused))
            })
            .map(|j| (j.id.clone(), j.send))
            .collect();
        for (id, sending) in jobs {
            // Resume must precede the repeated manifest/probe on the new session.
            self.notify_resume(&id);
            if sending {
                self.offer(&id)
            } else {
                self.send_peer(peer, json!({"t":"probe","id":id}))
            }
        }
    }
    pub(super) fn retry_waiting(&mut self) {
        let pending = self
            .store
            .tasks
            .values()
            .filter(|j| {
                j.send
                    && j.phase == Waiting
                    && !self.manifests.contains_key(&j.id)
                    && self
                        .last_offer
                        .get(&j.id)
                        .is_none_or(|when| when.elapsed() >= Duration::from_secs(30))
            })
            .map(|j| j.id.clone())
            .take(1)
            .collect::<Vec<_>>();
        for id in pending {
            self.offer(&id)
        }
    }
    pub(super) fn restart_task(&mut self, id: &str) {
        self.stop_flow(id);
        let Some(job) = self.store.tasks.get_mut(id) else {
            return;
        };
        if job.phase.terminal() || job.phase == Received || job.phase == Hashing {
            return;
        }
        if job.send {
            job.set(Waiting);
            self.offer(id)
        } else if job.accepted {
            self.prepare(id, BTreeMap::new())
        }
    }
    pub(super) fn offer(&mut self, id: &str) {
        if self.manifests.contains_key(id) || self.active.contains_key(id) {
            return;
        }
        if let Some(reason) = self.gate(id, false) {
            self.block(id, reason, false);
            return;
        }
        let Some(j) = self
            .store
            .tasks
            .get_mut(id)
            .filter(|j| j.send && j.phase.pending())
        else {
            return;
        };
        let Ok(bytes) = serde_json::to_vec(&j.manifest()) else {
            return;
        };
        j.set(Waiting);
        self.dirty = true;
        self.last_offer.insert(id.into(), Instant::now());
        self.manifests.insert(id.into(), (bytes, 0));
        self.send_manifests()
    }
    pub(super) fn send_manifests(&mut self) {
        for _ in 0..3 {
            if self.controls.len() > 12 {
                return;
            }
            let Some(id) = self.manifests.keys().next().cloned() else {
                return;
            };
            let Some(j) = self.store.tasks.get(&id) else {
                self.manifests.remove(&id);
                continue;
            };
            let peer = j.peer.clone();
            if !self.ready(&peer) || j.phase != Waiting {
                self.manifests.remove(&id);
                continue;
            }
            if self.job_domestic(&id) && !self.domestic.has_capacity() {
                return;
            }
            let (bytes, start) = self.manifests.get_mut(&id).unwrap();
            let end = (*start + PART).min(bytes.len());
            let last = end == bytes.len();
            let command = json!({"t":"manifest","id":id,"at":*start,"part":crypto::b64(&bytes[*start..end]),"last":last});
            *start = end;
            if last {
                self.manifests.remove(&id);
            }
            self.send_peer(&peer, command)
        }
    }
    fn manifest(&mut self, from: &str, id: &str, v: &Value) -> Result<()> {
        let at = integer(v, "at")?;
        let bytes = crypto::unb64(field(v, "part"))?;
        let key = (from.to_owned(), id.to_owned());
        if bytes.is_empty() || bytes.len() > PART || at > MAX_MANIFEST as u64 {
            return Err("分段信息长度无效".into());
        }
        if at == 0 {
            if self.offers.len() >= 8 && !self.offers.contains_key(&key) {
                return Err("请稍后重试".into());
            }
            self.offers.insert(
                key.clone(),
                Assembly {
                    bytes: vec![],
                    when: Instant::now(),
                },
            );
        }
        let entry = self.offers.get_mut(&key).ok_or("缺少文件清单")?;
        if at != entry.bytes.len() as u64 || entry.bytes.len() + bytes.len() > MAX_MANIFEST {
            self.offers.remove(&key);
            return Err("文件清单不完整".into());
        }
        entry.when = Instant::now();
        entry.bytes.extend_from_slice(&bytes);
        if v["last"] != true {
            return Ok(());
        }
        let packet = self.offers.remove(&key).unwrap();
        let m: Manifest = serde_json::from_slice(&packet.bytes).map_err(|_| "无法读取文件清单")?;
        if m.id != id {
            return Err("任务标识不一致".into());
        }
        files::validate(&m, true)?;
        if let Some(j) = self.store.tasks.get(id) {
            if j.send || j.peer != from || j.manifest() != m {
                return Err("文件清单与原请求不一致".into());
            }
            if j.phase.pending()
                && j.accepted
                && !self.pending.contains_key(id)
                && !self.active.contains_key(id)
            {
                self.prepare(id, BTreeMap::new())
            } else {
                self.echo_status(from, id, j.phase, j.skipped)
            }
        } else if let Some(old) = self.store.receipts.get(id) {
            if old.peer == from {
                self.echo_status(from, id, old.phase, 0)
            }
        } else {
            if self
                .store
                .tasks
                .values()
                .filter(|j| !j.phase.terminal())
                .count()
                >= 96
            {
                return Err("接收任务过多".into());
            }
            let p = self.store.peers.get(from).ok_or("来源设备未绑定")?;
            let mut job = Job::new(p, m, false)?;
            // Older senders can omit the route. Trust the authenticated
            // receiving service for the file and its permission scope.
            job.line = match &self.partition {
                Some(p) if p.domestic => "emqx",
                Some(_) => "cloud",
                None => field(v, "line"),
            }
            .to_owned();
            self.store.tasks.insert(id.into(), job);
            self.dirty = true;
            if let Err(error) = self.persist() {
                self.store.tasks.remove(id);
                return Err(error);
            }
            self.send_peer(from, json!({"t":"waiting","id":id}))
        }
        Ok(())
    }
    fn echo_status(&mut self, from: &str, id: &str, p: Phase, skipped: u64) {
        // As with the original receipt, a status probe cannot acknowledge
        // bytes that have only been marked received in memory.
        if matches!(p, Received | Done) && self.persist().is_err() {
            return;
        }
        let t = match p {
            Received | Done => "complete",
            Rejected => "reject",
            Cancelled => "cancel",
            Paused => "pause",
            Failed => "failed",
            _ => "waiting",
        };
        let hold = self
            .store
            .tasks
            .get(id)
            .map(|job| job.hold.clone())
            .unwrap_or_default();
        self.send_peer(from, json!({"id":id,"t":t,"skipped":skipped,"hold":hold}))
    }
    fn accepted(&mut self, id: &str, v: &Value) -> Result<()> {
        let session = field(v, "session");
        crypto::raw_id(session)?;
        let Some(job) = self
            .store
            .tasks
            .get(id)
            .filter(|j| j.send && j.phase.pending())
        else {
            return Ok(());
        };
        let bits = crypto::unb64(field(v, "skip"))?;
        if bits.len() != job.files.len().div_ceil(8) {
            return Err("接收端返回的文件列表不匹配".into());
        }
        let skip = (0..job.files.len())
            .filter(|i| bits[*i / 8] & (1 << (*i % 8)) != 0)
            .collect::<HashSet<_>>();
        let offset = integer(v, "offset")?;
        let source = files::Source::new(&job.files, &job.text, &skip, offset)?;
        let peer = job.peer.clone();
        let skipped = job.total - source.len;
        self.stop_flow(id);
        let job = self.store.tasks.get_mut(id).unwrap();
        job.done = skipped + offset;
        job.skipped = skipped;
        job.accepted = true;
        job.set(Connecting);
        self.dirty = true;
        let domestic = self.job_domestic(id);
        let consent = if domestic {
            v["emqxRelay"] == 1
        } else {
            v["relay"] == true
        };
        let mut flow = Flow::sender(&peer, session, false, source, consent);
        if v["ice"] == 1 {
            flow.round = rtc::Round::Forward;
            flow.adaptive = v["adaptive"] == 1;
            flow.one_port = flow.adaptive && v["onePort"] == 1 && domestic;
        }
        #[cfg(test)]
        if self.dial_test.classic {
            flow.adaptive = false;
        }
        // The per-job grant is offered only after ICE failed. Do not force a
        // second full ICE timeout before starting the authorized continuation.
        if domestic && consent && self.store.tasks[id].allow_emqx_once {
            self.active.insert(id.into(), flow);
            self.fallback(id);
        } else if self.probe_reuse(id, &mut flow, field(v, "reuse")) {
            self.active.insert(id.into(), flow);
        } else {
            self.start_direct(id, flow);
        }
        Ok(())
    }
    pub(super) fn peer_command(&mut self, from: &str, v: &mut Value) {
        let id = field(v, "id");
        if crypto::raw_id(id).is_err() {
            return;
        }
        let tag = field(v, "t");
        if tag == "manifest" {
            if self.manifest(from, id, v).is_err() {
                self.send_peer(from, json!({"t":"failed","id":id}))
            }
            return;
        }
        let Some(job) = self.store.tasks.get(id).filter(|j| j.peer == from) else {
            if matches!(tag, "probe" | "resume") {
                if let Some(r) = self.store.receipts.get(id).filter(|r| r.peer == from) {
                    self.echo_status(from, id, r.phase, 0)
                } else if tag == "resume" {
                    // The sender paused before its first complete manifest arrived.
                    self.send_peer(from, json!({"t":"resumed","id":id,"hold":v["hold"]}))
                }
            }
            return;
        };
        let sending = job.send;
        let phase = job.phase;
        if tag == "probe" {
            if v["routeChanged"] == true && sending && phase.pending() {
                self.try_route_job(id)
            } else if phase.pending() && sending {
                self.offer(id)
            } else if phase != Hashing {
                self.echo_status(from, id, phase, job.skipped)
            }
            return;
        }
        if phase.terminal() || phase == Received {
            if tag == "resume" {
                self.echo_status(from, id, phase, job.skipped)
            }
            return;
        }
        let hold = field(v, "hold");
        if !hold.is_empty() && crypto::raw_id(hold).is_err() {
            return;
        }
        match tag {
            "accept" if sending => {
                if let Err(e) = self.accepted(id, v) {
                    self.fail(id, e)
                }
            }
            "complete" if sending => {
                self.park_sender(id, field(v, "session"));
                self.stop_flow(id);
                self.manifests.remove(id);
                self.pending.remove(id);
                let j = self.store.tasks.get_mut(id).unwrap();
                j.set(Done);
                j.done = j.total;
                j.skipped = v["skipped"].as_u64().unwrap_or(0).min(j.total);
                self.dirty = true
            }
            "pause" if job.resume_pending && hold == job.hold => {}
            "reject" | "cancel" | "pause" if tag != "reject" || sending => {
                self.stop_flow(id);
                self.manifests.remove(id);
                self.pending.remove(id);
                let j = self.store.tasks.get_mut(id).unwrap();
                if tag == "pause" {
                    j.hold = hold.to_owned();
                }
                j.set(if tag == "cancel" {
                    Cancelled
                } else if tag == "reject" {
                    Rejected
                } else {
                    Paused
                });
                if !sending && j.phase.terminal() {
                    files::cleanup_parts(&self.vault.root, id, j.files.len())
                }
                self.dirty = true
            }
            "resumed" if job.resume_pending && hold == job.hold => {
                self.store.tasks.get_mut(id).unwrap().resume_pending = false;
                self.dirty = true;
            }
            "resume" if phase == Paused && hold != job.hold => {
                self.echo_status(from, id, phase, job.skipped)
            }
            "resume" => {
                if matches!(phase, Paused | Blocked | Failed) {
                    if sending {
                        self.restart_task(id)
                    } else {
                        let restored = if job.accepted { Waiting } else { Incoming };
                        self.store.tasks.get_mut(id).unwrap().set(restored);
                    }
                    self.dirty = true;
                    if self.persist().is_err() {
                        self.offline("network", false);
                        return;
                    }
                }
                self.send_peer(from, json!({"t":"resumed","id":id,"hold":hold}))
            }
            "needRelay" if !sending && job.accepted => {
                let reason = self.gate(id, true);
                if let Some(gate) = reason {
                    self.block(id, gate, true)
                } else {
                    self.prepare(id, BTreeMap::new())
                }
            }
            "blocked" if phase.pending() => self.block(id, peer_gate(field(v, "reason")), false),
            "failed" => self.fail(id, "对方无法完成这次传输，请检查文件和存储空间"),
            "offer" | "answer" | "ice" | "retryIce" | "redial" | "syncIce" | "reuseReady"
            | "route" | "ack" | "fallback" => self.flow_command(id, v),
            _ => {}
        }
    }
}
