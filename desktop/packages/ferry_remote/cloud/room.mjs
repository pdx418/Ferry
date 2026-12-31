import { decode, encode, idOK, isKey } from './codec.mjs';

const CONTROL = 128 * 1024;
const FRAME = 1024 * 1024 + 128;
const GB = 1_000_000_000;
const MAX_PEERS = 128;
const month = () => new Date().toISOString().slice(0, 7);
function nextMonth() {
  const now = new Date();
  return Date.UTC(now.getUTCFullYear(), now.getUTCMonth() + 1, 1);
}
const guest = peer => peer.kind === 'pair' || peer.kind === 'link' || peer.kind === 'admission';
const expired = peer => peer.expires > 0 && peer.expires <= Date.now();

function respond(host, body, type = 'text/plain', status = 200) {
  return new Response(body, {
    status,
    headers: {
      'Content-Type': type + '; charset=utf-8',
      'Cache-Control': 'private, no-store, no-transform',
      'Content-Security-Policy': "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; " +
        "connect-src 'self' wss://" + host + "; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
      'Referrer-Policy': 'no-referrer',
      'Cross-Origin-Opener-Policy': 'same-origin',
      'Cross-Origin-Resource-Policy': 'same-origin',
      'Permissions-Policy': 'camera=(), microphone=(), geolocation=(), payment=()',
      'X-Content-Type-Options': 'nosniff',
      'X-Frame-Options': 'DENY',
      'X-Robots-Tag': 'noindex, nofollow, noarchive',
      'Strict-Transport-Security': 'max-age=31536000',
    },
  });
}

export function handle(request, env, page, assets) {
  const { protocol, host, pathname, search } = new URL(request.url);
  const fail = status => respond(env.DOMAIN, '', 'text/plain', status);
  if (protocol !== 'https:' || host !== env.DOMAIN || search) return fail(404);
  if (request.method !== 'GET') return fail(405);
  if (pathname === '/v1/ws' || pathname === '/v1/health') {
    if (pathname === '/v1/ws') {
      const origin = request.headers.get('Origin');
      if (origin !== null && origin !== 'https://' + host) return fail(403);
      if (request.headers.get('Upgrade')?.toLowerCase() !== 'websocket') return fail(426);
    }
    return env.ROOM.get(env.ROOM.idFromName('ferry.v1')).fetch(request);
  }
  if (pathname.startsWith('/s/') && idOK(pathname.slice(3))) return respond(host, page, 'text/html');
  if (assets.has(pathname)) {
    const [type, content] = assets.get(pathname);
    return respond(host, content, type);
  }
  return fail(404);
}

function transmit(ws, value) {
  if (ws?.readyState !== 1) return false;
  try {
    ws.send(value instanceof ArrayBuffer ? value : JSON.stringify(value));
    return true;
  } catch {
    return false;
  }
}

function fail(ws, code, id) {
  transmit(ws, { op: 'error', code, id });
}

function close(ws, code = 1000) {
  try { ws.close(code); } catch { /* The browser may have closed first. */ }
}

function visible(a, b) {
  if (a.id === b.id || expired(a) || expired(b)) return false;
  // Membership in a private service does not imply a pairwise binding. Only the
  // invitation edge may exchange online status, controls or metered binary frames.
  return (a.host === b.id && !guest(b)) || (b.host === a.id && !guest(a));
}

function parse(text, max) {
  if (typeof text !== 'string' || text.length > max) return null;
  try {
    const value = JSON.parse(text);
    if (value && typeof value.op === 'string') return value;
  } catch { /* Malformed commands receive a generic error only. */ }
  return null;
}

// All mutation after credential validation is synchronous. The Durable Object's
// input/output gates group adjacent SQLite writes and delay responses until commit.
export class Room {
  constructor(ctx, env) {
    if (!idOK(env.OWNER) || !isKey(env.OWNER_HASH, 32)) throw new Error('invalid owner binding');
    this.ctx = ctx;
    this.env = env;
    this.sql = ctx.storage.sql;
    this.sql.exec('CREATE TABLE IF NOT EXISTS members (id TEXT PRIMARY KEY, hash TEXT NOT NULL, kind TEXT NOT NULL, host TEXT NOT NULL, expires INTEGER NOT NULL)');
    this.sql.exec('CREATE TABLE IF NOT EXISTS meter (slot INTEGER PRIMARY KEY, month TEXT NOT NULL, usage INTEGER NOT NULL, ceiling INTEGER NOT NULL)');
    this.members = new Map(this.sql.exec('SELECT * FROM members').toArray().map(row => [row.id, row]));
    this.members.set(env.OWNER, { id: env.OWNER, hash: env.OWNER_HASH, kind: 'owner', host: '', expires: 0 });
    const [stored] = this.sql.exec('SELECT * FROM meter WHERE slot = 1').toArray();
    this.meter = { month: stored?.month ?? month(), usage: stored?.usage ?? 0, limit: stored?.ceiling ?? 5 * GB };
    this.lastMeter = 0;
    this.meterTimer = null;
    this.pending = new Map();
    this.clients = new Map();
    this.online = new Map();
    this.disconnected = new WeakSet();
    this.rates = new WeakMap();
    this.opens = { start: 0, count: 0 };
    for (const ws of ctx.getWebSockets()) {
      if (ws.readyState !== 1) continue;
      const a = ws.deserializeAttachment();
      if (a?.pending) {
        this.pending.set(ws, { expires: a.pending });
      } else if (a && this.members.has(a.id) && !this.online.has(a.id)) {
        this.clients.set(ws, a);
        this.online.set(a.id, ws);
      } else {
        close(ws, 4001);
      }
    }
    this.nextAlarm = this.deadline();
  }

  async fetch(request) {
    if (new URL(request.url).pathname === '/v1/health') {
      return respond(this.env.DOMAIN, JSON.stringify({ service: 'ferry', version: 1, instance: this.env.INSTANCE }), 'application/json');
    }
    if (Date.now() - this.opens.start >= 10000) this.opens = { start: Date.now(), count: 0 };
    if (this.pending.size >= 24 || ++this.opens.count > 60) return respond(this.env.DOMAIN, '', 'text/plain', 429);
    const [client, server] = Object.values(new WebSocketPair());
    await this.accept(server);
    return new Response(null, { status: 101, webSocket: client });
  }

  async accept(ws) {
    this.ctx.acceptWebSocket(ws);
    const expires = Date.now() + 15000;
    ws.serializeAttachment({ pending: expires });
    this.pending.set(ws, { expires });
    await this.arm(expires);
  }

  deadline() {
    // A device at the limit sends no more data. Its auto-response pings do
    // not wake a hibernated room, so the server must push the new allowance.
    let next = [...this.clients.values()].some(p => !guest(p)) ? nextMonth() : Infinity;
    for (const set of [this.pending, this.members, this.clients]) {
      for (const p of set.values()) if (p.expires) next = Math.min(next, p.expires);
    }
    return next;
  }

  arm(time) {
    if (time < this.nextAlarm) {
      this.nextAlarm = time;
      return this.ctx.storage.setAlarm(time);
    }
  }

  async alarm() {
    this.nextAlarm = Infinity;
    for (const [ws, p] of this.pending) if (expired(p)) this.disconnect(ws, 4001);
    for (const p of this.members.values()) if (expired(p)) this.remove(p, 'expired');
    // A promoted pair socket keeps guest scope until the device logs in again.
    for (const [ws, p] of this.clients) if (expired(p)) this.disconnect(ws, 4001);
    this.rollover();
    await this.arm(this.deadline());
  }

  disconnect(ws, code) {
    if (this.disconnected.has(ws)) return;
    this.disconnected.add(ws);
    this.pending.delete(ws);
    // Closed sockets can already have disappeared from getWebSockets() when
    // webSocketClose wakes a hibernated instance. Recover their identity if
    // the runtime still has the attachment, without evicting a replacement.
    let peer = this.clients.get(ws);
    if (!peer) {
      try { peer = ws.deserializeAttachment(); } catch { /* Fully closed. */ }
    }
    this.clients.delete(ws);
    if (peer?.id && (!this.online.has(peer.id) || this.online.get(peer.id) === ws)) {
      this.online.delete(peer.id);
      this.presence(peer, false);
      if (peer.kind === 'device') this.notifyOwner();
    }
    close(ws, code);
  }

  notifyOwner() {
    // Admin management is separate from pairing. Do not disclose device labels
    // or open transmission paths to an administrator who is not a direct peer.
    const owner = this.online.get(this.env.OWNER);
    if (!owner) return;
    const members = [], online = [];
    for (const p of this.members.values()) {
      if (guest(p)) continue;
      members.push(p.id);
      const ws = this.online.get(p.id);
      if (ws?.readyState === 1 && !guest(this.clients.get(ws))) online.push(p.id);
    }
    transmit(owner, { op: 'roster', members, online });
  }

  presence(peer, online) {
    for (const [ws, p] of this.clients) {
      if (visible(p, peer)) transmit(ws, { op: 'presence', id: peer.id, online, permanent: !guest(peer) });
    }
  }

  async login(ws, message, pending) {
    const deny = () => {
      fail(ws, 'auth');
      this.disconnect(ws, 4001);
    };
    const cmd = parse(message, 512);
    if (pending.busy || expired(pending) || cmd?.op !== 'login' || !idOK(cmd.id) || !isKey(cmd.auth, 32)) return deny();
    pending.busy = true;
    const proof = new Uint8Array(await crypto.subtle.digest('SHA-256', decode(cmd.auth, 32)));
    // Read the current credential *after* the async step (revocation / promotion).
    let peer = this.members.get(cmd.id);
    if (this.pending.get(ws) !== pending || expired(pending) || !peer || expired(peer)) return deny();
    const expected = decode(peer.hash, 32);
    let mismatch = 0;
    for (let i = 0; i < 32; i++) mismatch |= proof[i] ^ expected[i];
    if (mismatch) return deny();
    this.pending.delete(ws);
    // Promote authorizes exactly one credential. It is still time-limited until
    // the joining device demonstrates possession by logging in with that key.
    if (peer.kind === 'admission') {
      peer = { ...peer, kind: 'device', expires: 0 };
      this.save(peer);
    }
    const { id, kind, host, expires } = peer;
    const saved = { id, kind, host, expires };
    const prior = this.online.get(id);
    if (kind === 'link') {
      // A per-page marker allows network handover while keeping a second tab
      // from evicting an active receiver. It is not a download credential.
      if (idOK(cmd.client)) saved.client = cmd.client;
      if (prior?.readyState === 1 && (!saved.client || saved.client !== this.clients.get(prior)?.client)) {
        fail(ws, 'busy');
        this.disconnect(ws, 4009);
        return;
      }
    }
    this.online.set(id, ws);
    if (prior) this.disconnect(prior, 4009);
    this.clients.set(ws, saved);
    ws.serializeAttachment(saved);
    this.rollover();
    const online = [...this.clients.values()].filter(p => visible(p, saved)).map(p => p.id);
    if (guest(saved)) {
      transmit(ws, { op: 'ready', online, owner: false, host });
    } else {
      const members = [], bound = [];
      for (const peer of this.members.values()) {
        if (guest(peer)) continue;
        const paired = peer.host === id || host === peer.id;
        if (kind === 'owner' || paired || peer.id === id) members.push(peer.id);
        if (paired) bound.push(peer.id);
      }
      transmit(ws, { op: 'ready', online, ...this.meter, owner: kind === 'owner', members, bound });
    }
    this.presence(saved, true);
    if (!guest(saved)) {
      this.notifyOwner();
      await this.arm(nextMonth());
    }
  }

  persistMeter() {
    const m = this.meter;
    this.sql.exec('INSERT INTO meter (slot, month, usage, ceiling) VALUES (1, ?, ?, ?) ON CONFLICT(slot) DO UPDATE SET month = excluded.month, usage = excluded.usage, ceiling = excluded.ceiling', m.month, m.usage, m.limit);
  }

  notifyMeter() {
    clearTimeout(this.meterTimer);
    this.meterTimer = null;
    this.lastMeter = Date.now();
    for (const [ws, peer] of this.clients) if (!guest(peer)) transmit(ws, { op: 'meter', ...this.meter });
  }

  rollover() {
    if (this.meter.month !== month()) {
      this.meter = { month: month(), usage: 0, limit: this.meter.limit };
      this.persistMeter();
      this.notifyMeter();
    }
  }

  save(peer) {
    this.sql.exec('INSERT OR REPLACE INTO members (id, hash, kind, host, expires) VALUES (?, ?, ?, ?, ?)',
      peer.id, peer.hash, peer.kind, peer.host, peer.expires);
    this.members.set(peer.id, peer);
  }

  async grant(ws, actor, { id, hash, kind, expires }) {
    const ttl = expires - Date.now();
    if (!idOK(id) || !isKey(hash, 32) || !['pair', 'link'].includes(kind) ||
        !Number.isSafeInteger(expires) || ttl <= 0 || ttl > (kind === 'pair' ? 120000 : 86400000) + 30000) {
      return fail(ws, 'invalid');
    }
    const old = this.members.get(id);
    if (old && (old.host !== actor.id || old.kind !== kind || old.hash !== hash || old.expires !== expires)) {
      return fail(ws, 'conflict', id);
    }
    if (!old && this.members.size >= MAX_PEERS) return fail(ws, 'capacity', id);
    if (!old) this.save({ id, hash, kind, host: actor.id, expires });
    await this.arm(expires);
    if (this.members.get(id)?.hash === hash) transmit(ws, { op: 'granted', id });
  }

  promote(ws, actor, { id, hash }) {
    const p = this.members.get(id);
    if (!p || p.host !== actor.id || !isKey(hash, 32)) return fail(ws, 'forbidden');
    if (p.kind === 'admission' && p.hash === hash && !expired(p)) return transmit(ws, { op: 'promoted', id });
    if (p.kind === 'device' && p.hash === hash) return transmit(ws, { op: 'admitted', id });
    if (p.kind !== 'pair' || expired(p) || hash === p.hash) return fail(ws, 'forbidden', id);
    if (!this.online.has(id)) return fail(ws, 'offline', id);
    this.save({ ...p, kind: 'admission', hash });
    transmit(ws, { op: 'promoted', id });
    this.notifyOwner();
  }

  detach(peer) {
    this.save({ ...peer, host: '' });
    const ws = this.online.get(peer.id);
    const active = this.clients.get(ws);
    if (!active) return;
    // The old pair socket may still be alive before the first permanent login.
    // Its guest credential must not inherit authority from the new identity.
    if (guest(active)) return this.disconnect(ws, 4009);
    active.host = '';
    ws.serializeAttachment(active);
  }

  revoke(ws, actor, id) {
    if (!idOK(id)) return fail(ws, 'invalid');
    const target = this.members.get(id);
    if (!target) return transmit(ws, { op: 'revoked', id, reason: 'absent' });
    const me = this.members.get(actor.id);
    if (me.host === id && !guest(target)) {
      this.detach(me);
      transmit(ws, { op: 'revoked', id, reason: 'unbound' });
      transmit(this.online.get(id), { op: 'revoked', id: me.id, reason: 'unbound' });
      this.notifyOwner();
      return;
    }
    if (target.kind === 'owner' || (target.host !== me.id && target.id !== me.id &&
        (me.kind !== 'owner' || guest(target)))) return fail(ws, 'forbidden', id);
    return this.remove(target, 'revoked');
  }

  remove(peer, reason) {
    if (!guest(peer)) {
      for (const p of this.members.values()) {
        if (p.host !== peer.id) continue;
        if (guest(p)) this.remove(p, 'revoked');
        else this.detach(p);
      }
    }
    this.sql.exec('DELETE FROM members WHERE id = ?', peer.id);
    this.members.delete(peer.id);
    const active = this.online.get(peer.id);
    for (const [ws, p] of this.clients) {
      if (ws === active || (!guest(p) && (!guest(peer) || peer.host === p.id))) {
        transmit(ws, { op: 'revoked', id: peer.id, reason });
      }
    }
    if (active) this.disconnect(active, 4003);
    else if (!guest(peer)) this.notifyOwner();
  }

  relay(ws, sender, id, body) {
    const target = this.online.get(id);
    const peer = this.clients.get(target);
    if (!peer || !visible(sender, peer) || target.readyState !== 1) return fail(ws, 'offline', id);
    if (typeof body === 'string') {
      if (body.length < 38 || !/^[\w-]+$/.test(body)) return fail(ws, 'invalid', id);
      if (!transmit(target, { op: 'recv', from: sender.id, body })) fail(ws, 'offline', id);
      return;
    }
    this.rollover();
    const before = this.meter.usage;
    const bytes = body.byteLength - 16;
    if (before + bytes > this.meter.limit) {
      fail(ws, 'limit', id);
      if (Date.now() - this.lastMeter >= 500) this.notifyMeter();
      return;
    }
    new Uint8Array(body, 0, 16).set(decode(sender.id, 16));
    this.meter.usage += bytes;
    this.persistMeter();
    if (!transmit(target, body)) {
      this.meter.usage = before;
      this.persistMeter();
      return fail(ws, 'offline', id);
    }
    const { usage, limit } = this.meter;
    const elapsed = Date.now() - this.lastMeter;
    if (elapsed >= 500 || usage === limit || (before < limit * 0.8 && usage >= limit * 0.8)) {
      this.notifyMeter();
    } else if (!this.meterTimer) {
      // Only a trailing UI notification. Usage itself was durably recorded above.
      this.meterTimer = setTimeout(() => this.notifyMeter(), 500 - elapsed);
    }
  }

  message(ws, data) {
    const pending = this.pending.get(ws);
    if (pending) return this.login(ws, data, pending);
    const p = this.clients.get(ws);
    if (!p || expired(p) || this.online.get(p.id) !== ws) return this.disconnect(ws, 4001);
    if (data instanceof ArrayBuffer) {
      if (guest(p)) return fail(ws, 'forbidden');
      if (data.byteLength < 44 || data.byteLength > FRAME) return this.disconnect(ws, 4008);
      return this.relay(ws, p, encode(new Uint8Array(data, 0, 16)), data);
    }
    if (typeof data !== 'string' || data.length > CONTROL) return this.disconnect(ws, 4008);
    const rate = this.rates.get(ws) || { start: 0 };
    if (Date.now() - rate.start >= 1000) {
      rate.start = Date.now();
      rate.n = rate.bytes = 0;
      this.rates.set(ws, rate);
    }
    if (++rate.n > 1024 || (rate.bytes += data.length) > (guest(p) ? 512 : 2048) * 1024) return this.disconnect(ws, 4008);
    const cmd = parse(data, CONTROL);
    if (!cmd) return fail(ws, 'invalid');
    if (cmd.op === 'ping') return transmit(ws, { op: 'pong' });
    if (cmd.op === 'send') {
      if (!idOK(cmd.to) || typeof cmd.body !== 'string') return fail(ws, 'invalid');
      return this.relay(ws, p, cmd.to, cmd.body);
    }
    if (guest(p)) return fail(ws, 'forbidden');
    switch (cmd.op) {
      case 'grant': return this.grant(ws, p, cmd);
      case 'promote': return this.promote(ws, p, cmd);
      case 'revoke': return this.revoke(ws, p, cmd.id);
      case 'limit':
        if (p.kind !== 'owner') return fail(ws, 'forbidden');
        if (!Number.isSafeInteger(cmd.limit) || cmd.limit < GB || cmd.limit > 10000 * GB) return fail(ws, 'invalid');
        this.rollover();
        this.meter.limit = cmd.limit;
        this.persistMeter();
        return this.notifyMeter();
      default: return fail(ws, 'invalid');
    }
  }
}
