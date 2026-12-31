import { decode, encode, idOK } from './codec.mjs';
import { FileDigest } from './digest.mjs';

const utf8 = new TextEncoder();
const text = new TextDecoder('utf-8', { fatal: true });
const random = n => crypto.getRandomValues(new Uint8Array(n));
const aad = (from, to, type) => utf8.encode('ferry.v1|' + from + '|' + to + '|' + type);
export const MEMORY_LIMIT = 64 * 1024 * 1024;

export async function keysFor(id, secret) {
  const raw = decode(secret, 32);
  const material = await crypto.subtle.importKey('raw', raw, 'HKDF', false, ['deriveBits']);
  const auth = await crypto.subtle.deriveBits({
    name: 'HKDF', hash: 'SHA-256', salt: decode(id, 16), info: utf8.encode('ferry.auth.v1'),
  }, material, 256);
  const key = await crypto.subtle.importKey('raw', raw, 'AES-GCM', false, ['encrypt', 'decrypt']);
  raw.fill(0);
  return { key, auth: encode(new Uint8Array(auth)) };
}

export async function seal(key, from, to, type, bytes) {
  const iv = random(12);
  const encrypted = await crypto.subtle.encrypt({ name: 'AES-GCM', iv, additionalData: aad(from, to, type) }, key, bytes);
  const packet = new Uint8Array(12 + encrypted.byteLength);
  packet.set(iv);
  packet.set(new Uint8Array(encrypted), 12);
  return packet;
}

export async function open(key, from, to, type, packet) {
  if (packet.length < 28) throw new Error('truncated');
  const data = await crypto.subtle.decrypt({
    name: 'AES-GCM', iv: packet.subarray(0, 12), additionalData: aad(from, to, type),
  }, key, packet.subarray(12));
  return new Uint8Array(data);
}

export function safeName(name) {
  const clean = name.split(/[\\/]/).pop()
    .replace(/[\x00-\x1f\x7f-\x9f<>:"|?*\u202a-\u202e\u2066-\u2069]/g, '_')
    .replace(/[ .]+$/g, '').trim();
  const base = /^(con|prn|aux|nul|com[1-9]|lpt[1-9])(\.|$)/i.test(clean) ? '_' + clean : clean;
  return Array.from(base).slice(0, 180).join('').replace(/[ .]+$/g, '') || 'Ferry';
}

// A large file stays in the browser's temporary writable stream until its
// authenticated length and checksum match. A small file gets an explicit
// save link as a fallback if automatic downloading is disabled.
export class Output {
  digest = new FileDigest();
  offset = 0;
  committed = false;

  constructor(meta, writer) {
    if (!writer && meta.size > MEMORY_LIMIT) throw new Error('streaming required');
    this.meta = meta;
    this.writer = writer;
    this.buffer = writer ? null : new Uint8Array(meta.size);
  }

  async append(offset, bytes) {
    if (!Number.isSafeInteger(offset) || offset < 0 || offset > this.offset ||
        offset + bytes.length > this.meta.size || this.committed) throw new Error('invalid offset');
    // A duplicate tail may arrive while the sender switches routes.
    const part = bytes.subarray(this.offset - offset);
    if (!part.length) return;
    if (this.writer) await this.writer.write(part);
    else this.buffer.set(part, this.offset);
    this.digest.update(part);
    this.offset += part.length;
  }

  async finish() {
    if (this.offset !== this.meta.size || this.digest.hex() !== this.meta.sha256) {
      await this.abort();
      throw new Error('checksum');
    }
    if (this.writer) await this.writer.close();
    else this.blob = new Blob([this.buffer], { type: 'application/octet-stream' });
    this.buffer = null;
    this.committed = true;
  }

  async abort() {
    this.buffer = null;
    if (this.writer && !this.committed) {
      const writer = this.writer;
      this.writer = null;
      try { await writer.abort(); } catch { /* Already closed by the browser. */ }
    }
  }
}

const messages = {
  pin: '取件码不正确，请重新输入。',
  expired: '链接已过期，请联系发送方重新分享。',
  revoked: '分享已撤销，下载已停止。',
  empty: '此链接的下载次数已用完。',
  auth: '链接无效、已撤销或已过期，请联系发送方。',
  busy: '此分享正在使用中，请稍后重试。',
  blocked: '正在等待发送方允许使用当前网络或中转，允许后会自动继续。',
  offline: '发送设备离线，重新上线后将自动连接。',
  limit: '中转额度不足，发送方调整上限后会自动继续。也可以切换网络后重新连接。',
  changed: '源文件已变化，请联系发送方生成新链接。',
  network: '正在重新连接，请保持此页面打开。',
  checksum: '文件校验未通过，已放弃本次保存。',
  storage: '写入失败，请确认磁盘空间和文件权限后重试。',
  protocol: '无法安全读取此分享，请重新打开原始链接。',
  replaced: '此链接已在另一页面打开。',
};
const terminal = new Set(['expired', 'revoked', 'empty', 'auth', 'changed', 'protocol', 'checksum', 'storage']);

export class Receiver {
  client = encode(random(16));
  resume = encode(random(16));
  queue = Promise.resolve();
  outgoing = Promise.resolve();
  stage = 'connecting';
  route = '';
  session = '';
  notice = '';
  pin = '';
  paused = false;
  retries = 0;
  lastPing = 0;
  pendingBytes = 0;

  constructor(id, keys, ui, base = globalThis) {
    this.id = id;
    this.keys = keys;
    this.ui = ui;
    this.base = base;
  }

  show(stage, notice = '') {
    this.stage = stage;
    this.notice = notice;
    this.ui(this);
  }

  enqueue(fn) {
    this.queue = this.queue.then(fn).catch(() => this.fail('protocol'));
    return this.queue;
  }

  connect() {
    if (this.stopped || this.socket) return;
    this.show('connecting', this.retries ? messages.network : '');
    const socket = new this.base.WebSocket('wss://' + this.base.location.host + '/v1/ws');
    this.socket = socket;
    this.lastNetwork = this.lastPing = Date.now();
    socket.binaryType = 'arraybuffer';
    socket.onopen = () => {
      if (this.socket === socket) this.raw({ op: 'login', id: this.id, auth: this.keys.auth, client: this.client });
    };
    socket.onmessage = event => {
      if (this.socket !== socket) return;
      this.lastNetwork = Date.now();
      this.receive(event.data, socket);
    };
    socket.onclose = event => this.enqueue(() => {
      if (this.socket !== socket) return;
      if (this.output?.committed) return this.complete(false);
      if (event.code === 4009) return this.fail('replaced');
      if (event.code === 4001 || event.code === 4003) return this.fail('auth');
      this.reconnect();
    });
    clearInterval(this.clock);
    this.clock = setInterval(() => this.tick(), 1000);
  }

  tick() {
    if (this.stopped) return;
    const now = Date.now();
    if (this.expires && now >= this.expires) {
      this.enqueue(() => this.fail('expired'));
      return;
    }
    if (this.output?.committed && now - this.lastAction > 8000) return this.complete(false);
    if (now - this.lastNetwork > 45000 ||
        (['checking', 'starting', 'moving'].includes(this.stage) && now - this.lastAction > 40000)) {
      this.enqueue(() => this.reconnect());
      return;
    }
    if (now - this.lastPing >= 15000) {
      this.raw({ op: 'ping' });
      this.lastPing = now;
    }
    this.ui(this);
  }

  raw(data) {
    if (this.socket?.readyState === 1) this.socket.send(JSON.stringify(data));
  }

  signal(t, fields = {}) {
    const { session, socket, host } = this;
    if (!session || socket?.readyState !== 1) return Promise.resolve();
    this.outgoing = this.outgoing.then(async () => {
      const data = utf8.encode(JSON.stringify({ t, session, ...fields }));
      const body = encode(await seal(this.keys.key, this.id, host, 'c', data));
      if (this.socket === socket && this.session === session) this.raw({ op: 'send', to: host, body });
    }).catch(() => { this.enqueue(() => this.fail('protocol')); });
    return this.outgoing;
  }

  loseRoute() {
    const rtc = this.rtc;
    this.rtc = null;
    if (rtc) rtc.close();
    clearTimeout(this.rtcTimeout);
    clearTimeout(this.ackTimer);
    this.ackTimer = null;
    this.route = '';
  }

  detach() {
    this.loseRoute();
    this.session = '';
    this.active = false;
    this.authorized = false;
    this.challenge = null;
    this.ended = false;
  }

  close() {
    this.detach();
    const socket = this.socket;
    this.socket = null;
    if (socket) socket.close();
    clearInterval(this.clock);
    clearTimeout(this.retryTimer);
  }

  reconnect(immediate = false) {
    if (this.stopped) return;
    this.close();
    this.show('connecting', messages.network);
    const delay = immediate ? 0 : Math.min(15000, 800 * (2 ** Math.min(this.retries++, 5)));
    this.retryTimer = setTimeout(() => this.connect(), delay);
  }

  async fail(code) {
    if (this.output?.committed) return this.complete(false);
    if (this.stopped) return;
    this.close();
    this.stopped = true;
    if (terminal.has(code)) {
      this.pin = '';
      if (this.output) await this.output.abort();
      this.output = null;
      this.show('stopped', messages[code]);
    } else {
      this.show('retry', messages[code] || messages.network);
    }
  }

  hello(notice = '') {
    this.detach();
    this.session = encode(random(16));
    this.lastAction = Date.now();
    this.show('checking', notice);
    return this.signal('hello', { resume: this.resume });
  }

  unlock(pin) {
    if (!this.challenge || !this.session) return;
    this.pin = pin;
    this.lastAction = Date.now();
    this.show('checking');
    return this.signal('unlock', { challenge: this.challenge, pin, resume: this.resume });
  }

  receive(data, source) {
    const size = data.byteLength ?? data.length;
    if (size > 1024 * 1024 + 128 || this.pendingBytes + size > 16 * 1024 * 1024) {
      return this.enqueue(() => this.fail('protocol'));
    }
    this.pendingBytes += size;
    return this.enqueue(async () => {
      try {
        if (this.stopped || (source !== this.socket && source !== this.rtc)) return;
        if (data instanceof ArrayBuffer) {
          let packet = new Uint8Array(data);
          if (source === this.socket) {
            if (encode(packet.subarray(0, 16)) !== this.host) return;
            packet = packet.subarray(16);
          }
          return await this.binary(packet);
        }
        if (source !== this.socket || typeof data !== 'string' || data.length > 128 * 1024) throw new Error('format');
        await this.event(JSON.parse(data));
      } finally {
        this.pendingBytes -= size;
      }
    });
  }

  async event(message) {
    switch (message.op) {
      case 'ready':
        if (!idOK(message.host) || message.host === this.id) throw new Error('host');
        this.host = message.host;
        this.retries = 0;
        if (message.online.includes(this.host)) return this.hello();
        return this.show('waiting', messages.offline);
      case 'presence':
        if (message.id !== this.host) return;
        if (this.output?.committed) return this.complete(false);
        if (message.online) return this.hello();
        this.detach();
        return this.show('waiting', messages.offline);
      case 'error':
        if (message.code === 'offline') {
          this.detach();
          return this.show('waiting', messages.offline);
        }
        return this.fail(message.code);
      case 'revoked':
        if (message.id === this.id) return this.fail(message.reason === 'expired' ? 'expired' : 'revoked');
        return;
      case 'recv': {
        if (!this.session || message.from !== this.host) return;
        const bytes = await open(this.keys.key, this.host, this.id, 'c', decode(message.body));
        const cmd = JSON.parse(text.decode(bytes));
        if (cmd.session !== this.session) return;
        return this.control(cmd);
      }
    }
  }

  async control(cmd) {
    if (cmd.t === 'error') {
      if (['blocked', 'limit'].includes(cmd.code) && this.output && !this.output.committed) {
        // Keep the authenticated socket for permission updates and immediate revocation.
        this.loseRoute();
        this.active = this.authorized = false;
        this.challenge = null;
        return this.show('retry', messages[cmd.code]);
      }
      if (cmd.code === 'pin') {
        this.pin = '';
        return this.hello(messages.pin);
      }
      return this.fail(cmd.code);
    }
    if (cmd.t === 'challenge' || cmd.t === 'meta') {
      if (!Number.isSafeInteger(cmd.expires) || !Number.isSafeInteger(cmd.left)) throw new Error('terms');
      this.expires = cmd.expires;
      this.left = cmd.left;
      if (this.expires <= Date.now()) return this.fail('expired');
      if (this.left <= 0 && (!this.output || !cmd.resumed)) return this.fail('empty');
    }
    switch (cmd.t) {
      case 'available':
        if (this.stage === 'retry' && this.output && !this.stopped) return this.hello();
        return;
      case 'challenge':
        if (this.authorized || !idOK(cmd.challenge) || typeof cmd.pin !== 'boolean') throw new Error('challenge');
        this.challenge = cmd.challenge;
        if (cmd.pin && !this.pin) return this.show('pin', this.notice);
        return this.unlock(cmd.pin ? this.pin : '');
      case 'meta': {
        if (!this.challenge || this.authorized || typeof cmd.name !== 'string' || !cmd.name ||
            !Number.isSafeInteger(cmd.size) || cmd.size < 0 || !/^[0-9a-f]{64}$/.test(cmd.sha256)) throw new Error('metadata');
        if (this.meta && (this.meta.name !== cmd.name || this.meta.size !== cmd.size || this.meta.sha256 !== cmd.sha256)) {
          return this.fail('changed');
        }
        const sender = typeof cmd.sender === 'string' ? cmd.sender.replace(/[\x00-\x1f\u202a-\u202e\u2066-\u2069]/g, '').slice(0, 96) : '';
        this.meta = { name: cmd.name, size: cmd.size, sha256: cmd.sha256, sender };
        this.authorized = true;
        if (this.output) return this.paused ? this.show('paused') : this.start();
        return this.show('ready');
      }
      case 'offer':
        if (!this.active || typeof cmd.sdp !== 'string') return;
        this.answer(cmd.sdp);
        return;
      case 'route':
        if (!this.active || !['direct', 'relay'].includes(cmd.route)) return;
        if (cmd.route === 'relay') this.loseRoute();
        this.route = cmd.route;
        this.lastAction = Date.now();
        return this.show(this.paused ? 'paused' : 'moving');
      case 'end':
        if (!this.active) return;
        this.ended = true;
        if (this.output.offset === this.meta.size) return this.finish();
        return;
      case 'complete':
        if (this.output?.committed) {
          this.left = cmd.left;
          this.complete(true);
        }
    }
  }

  async choose() {
    if (this.stage !== 'ready' || !this.authorized) return;
    const session = this.session;
    this.show('choosing');
    try {
      let writer;
      if (this.meta.size > MEMORY_LIMIT) {
        const handle = await this.base.showSaveFilePicker({ suggestedName: safeName(this.meta.name) });
        writer = await handle.createWritable({ keepExistingData: false });
      }
      if (this.session !== session || this.stopped) {
        if (writer) await writer.abort();
        return;
      }
      this.output = new Output(this.meta, writer);
      await this.start();
    } catch (error) {
      if (this.session === session) this.show('ready', error.name === 'AbortError' ? '' : messages.storage);
    }
  }

  start() {
    this.active = true;
    this.ended = false;
    this.lastAction = Date.now();
    this.acked = this.output.offset;
    this.show('starting');
    return this.signal('start', { offset: this.output.offset, resume: this.resume });
  }

  async binary(packet) {
    if (!this.active || this.output.committed) return;
    const frame = await open(this.keys.key, this.host, this.id, 'd', packet);
    if (frame.length < 24 || encode(frame.subarray(0, 16)) !== this.session) return;
    const offset = Number(new DataView(frame.buffer, frame.byteOffset + 16, 8).getBigUint64(0));
    if (offset > this.output.offset) return this.route === 'direct' ? this.fallback() : this.reconnect();
    try {
      await this.output.append(offset, frame.subarray(24));
    } catch {
      return this.fail('storage');
    }
    this.lastAction = Date.now();
    const final = this.output.offset === this.meta.size;
    // The owner reserves one download before releasing the final byte.
    // Its preceding offset must not wait for a batching timer.
    if (final || this.output.offset + 1 === this.meta.size || this.output.offset - this.acked >= 128 * 1024) await this.ack();
    else if (!this.ackTimer) this.ackTimer = setTimeout(() => this.ack(), 100);
    if (final && this.ended) return this.finish();
    if (final || !this.lastDraw || Date.now() - this.lastDraw >= 100) {
      this.lastDraw = Date.now();
      this.ui(this);
    }
  }

  ack() {
    clearTimeout(this.ackTimer);
    this.ackTimer = null;
    if (!this.active || !this.output) return;
    this.acked = this.output.offset;
    return this.signal('ack', { offset: this.acked });
  }

  async finish() {
    if (!this.active) return;
    this.active = false;
    // Keep RTC alive until the sender has acknowledged done. Closing now
    // could be mistaken for a failed route before its final receipt.
    clearTimeout(this.rtcTimeout);
    clearTimeout(this.ackTimer);
    this.ackTimer = null;
    this.show('verifying');
    try {
      await this.output.finish();
    } catch (error) {
      await this.signal('cancel', { offset: this.output.offset });
      return this.fail(error.message === 'checksum' ? 'checksum' : 'storage');
    }
    this.lastAction = Date.now();
    await this.signal('done');
    if (this.output.blob) this.base.offerDownload(this.output.blob, safeName(this.meta.name));
  }

  complete(confirmed) {
    if (this.stopped) return;
    this.close();
    this.stopped = true;
    this.confirmed = confirmed;
    this.pin = '';
    this.show('done', confirmed ? '' : '文件已校验，发送端未返回下载次数确认。');
  }

  again() {
    if (this.stage !== 'done' || !this.confirmed || this.left < 1) return;
    this.resume = encode(random(16));
    this.output = this.meta = null;
    this.confirmed = this.paused = this.stopped = false;
    this.connect();
  }

  togglePause() {
    if (!this.output || this.output.committed || !this.authorized) return;
    this.paused = !this.paused;
    if (!this.paused && !this.active) return this.start();
    this.lastAction = Date.now();
    this.show(this.paused ? 'paused' : 'moving');
    return this.signal(this.paused ? 'pause' : 'resume', { offset: this.output.offset });
  }

  async cancel() {
    if (!this.output || this.output.committed) return;
    this.active = false;
    await this.signal('cancel', { offset: this.output.offset });
    this.close();
    this.stopped = true;
    await this.output.abort();
    this.output = null;
    this.paused = false;
    this.pin = '';
    this.resume = encode(random(16));
    this.show('cancelled');
  }

  async fallback() {
    if (!this.active || !this.rtc) return;
    this.loseRoute();
    this.lastAction = Date.now();
    this.show(this.paused ? 'paused' : 'starting');
    return this.signal('fallback', { offset: this.output.offset });
  }

  async answer(sdp) {
    this.loseRoute();
    let pc;
    try {
      pc = new this.base.RTCPeerConnection({ iceServers: [
        { urls: 'stun:stun.cloudflare.com:3478' },
        { urls: 'stun:stun.relay.metered.ca:80' },
      ] });
      this.rtc = pc;
      const failed = () => this.enqueue(() => this.rtc === pc && this.fallback());
      this.rtcTimeout = setTimeout(failed, 12000);
      pc.onconnectionstatechange = () => {
        if (['failed', 'disconnected'].includes(pc.connectionState)) failed();
      };
      pc.ondatachannel = ({ channel }) => {
        if (this.rtc !== pc || channel.label !== 'ferry') return channel.close();
        channel.binaryType = 'arraybuffer';
        channel.onopen = () => { if (this.rtc === pc) clearTimeout(this.rtcTimeout); };
        if (channel.readyState === 'open') clearTimeout(this.rtcTimeout);
        channel.onmessage = event => { if (this.rtc === pc) this.receive(event.data, pc); };
        channel.onerror = channel.onclose = failed;
      };
      await pc.setRemoteDescription({ type: 'offer', sdp });
      await pc.setLocalDescription(await pc.createAnswer());
      if (pc.iceGatheringState !== 'complete') {
        await new Promise(resolve => {
          const timer = setTimeout(resolve, 3500);
          pc.onicegatheringstatechange = () => {
            if (pc.iceGatheringState === 'complete') { clearTimeout(timer); resolve(); }
          };
        });
      }
      if (this.rtc === pc && this.active) await this.signal('answer', { sdp: pc.localDescription.sdp });
    } catch {
      if (pc && this.rtc === pc) await this.fallback();
      else if (!pc && this.active) await this.signal('fallback', { offset: this.output.offset });
    }
  }
}

const stages = {
  connecting: '正在连接发送设备', waiting: '等待发送设备', checking: '正在验证分享',
  pin: '收到文件分享', ready: '收到文件分享', choosing: '请选择保存位置', starting: '正在建立传输',
  moving: '正在接收文件', paused: '已暂停下载', verifying: '正在校验文件', done: '下载完成',
  retry: '下载已暂停', cancelled: '下载已取消', stopped: '无法继续下载',
};

function formatSize(bytes) {
  let unit = 0;
  while (bytes >= 1000 && unit < 5) { unit++; bytes /= 1000; }
  return bytes.toLocaleString('zh-CN', { maximumFractionDigits: 2 }) + ' ' + ['B', 'KB', 'MB', 'GB', 'TB', 'PB'][unit];
}

async function boot() {
  const el = id => document.getElementById(id);
  const show = (id, visible) => { el(id).hidden = !visible; };
  const put = (id, value) => { if (el(id).textContent !== value) el(id).textContent = value; };
  const id = location.pathname.slice(3);
  const secret = location.hash.slice(1);
  history.replaceState(null, '', location.pathname);
  if (!idOK(id) || !crypto.subtle) throw new Error('link');
  const keys = await keysFor(id, secret);
  const supportsStreaming = typeof window.showSaveFilePicker === 'function';
  let blobURL;
  const offerDownload = (file, name) => {
    blobURL = URL.createObjectURL(file);
    el('save').href = blobURL;
    el('save').download = name;
    show('save', true);
    el('save').click();
  };
  const render = r => {
    const { stage, output, meta } = r;
    const tooLarge = meta?.size > MEMORY_LIMIT && !supportsStreaming;
    const notice = tooLarge && stage === 'ready'
      ? '此浏览器无法流式保存超过 64 MiB 的文件。请改用桌面版 Chrome 或 Edge。' : r.notice;
    put('title', stages[stage]);
    put('note', stage === 'done' ? (output.blob ? '校验通过。若未自动下载，请点击下方保存。' : '文件已校验并保存到所选位置。') :
      stage === 'stopped' ? '请联系发送方获取新链接。' :
      stage === 'cancelled' ? '未保存本次下载的内容。' :
      stage === 'pin' ? '请向发送方获取 4 位取件码。' :
      stage === 'ready' ? (meta.sender ? '来自 ' + meta.sender + ' · ' : '') + '仅限下载本次分享的文件。' :
      '请保持本页打开，刷新后需重新打开原始链接。');
    show('file', !!meta);
    if (meta) { put('name', safeName(meta.name)); put('size', formatSize(meta.size)); }
    show('terms', !!r.expires && stage !== 'stopped' && stage !== 'done');
    if (r.expires) {
      const seconds = Math.max(0, Math.ceil((r.expires - Date.now()) / 1000));
      put('expiry', Math.floor(seconds / 60) + ' 分 ' + seconds % 60 + ' 秒后失效');
      put('left', '剩余 ' + r.left + ' 次');
    }
    show('error', !!notice);
    put('error', notice || '');
    show('access', stage === 'pin');
    show('download', stage === 'ready');
    el('download').disabled = tooLarge;
    show('retry', stage === 'retry' || stage === 'cancelled');
    put('retry', stage === 'cancelled' ? '重新取件' : '重新连接');
    show('again', stage === 'done' && r.confirmed && r.left > 0);
    if (stage === 'done') put('again', '再次下载 · 剩余 ' + r.left + ' 次');
    show('progress', !!output && stage !== 'done');
    show('controls', !!output && !output.committed && stage !== 'verifying');
    el('pause').disabled = !r.authorized || r.stopped;
    put('pause', r.paused ? '继续' : '暂停');
    if (output) {
      put('amount', formatSize(output.offset) + ' / ' + formatSize(meta.size));
      put('route', r.route === 'direct' ? '远程直连' : r.route === 'relay' ? '加密中转' : '加密传输');
      el('bar').value = meta.size ? output.offset / meta.size : 1;
    }
  };
  const r = new Receiver(id, keys, render, {
    location, WebSocket, RTCPeerConnection: window.RTCPeerConnection, offerDownload,
    showSaveFilePicker: options => window.showSaveFilePicker(options),
  });
  el('access').onsubmit = event => {
    event.preventDefault();
    const pin = el('pin').value;
    el('pin').value = '';
    if (r.stage === 'pin' && /^\d{4}$/.test(pin)) r.unlock(pin);
  };
  el('download').onclick = () => r.choose();
  el('pause').onclick = () => r.enqueue(() => r.togglePause());
  el('cancel').onclick = () => r.enqueue(() => r.cancel());
  el('retry').onclick = () => {
    if (r.socket?.readyState === 1) {
      return r.enqueue(() => r.stage === 'retry' ? r.hello() : undefined);
    }
    r.stopped = false;
    r.connect();
  };
  el('again').onclick = () => {
    if (blobURL) URL.revokeObjectURL(blobURL);
    blobURL = null;
    el('save').removeAttribute('href');
    show('save', false);
    r.again();
  };
  window.addEventListener('online', () => {
    if (r.stage === 'connecting' || !r.socket) r.enqueue(() => r.reconnect(true));
  });
  window.addEventListener('pagehide', () => {
    r.close();
    if (blobURL) URL.revokeObjectURL(blobURL);
    if (r.output && !r.output.committed) r.output.abort();
  });
  r.connect();
}

if (typeof document !== 'undefined') boot().catch(() => {
  document.getElementById('title').textContent = '无法打开分享';
  document.getElementById('note').textContent = '请用新版浏览器打开完整原始链接，包括 # 后的内容。';
});
