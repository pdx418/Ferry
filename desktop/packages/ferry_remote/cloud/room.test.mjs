import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash, randomBytes } from 'node:crypto';
import { DatabaseSync } from 'node:sqlite';
import { Room, handle } from './room.mjs';
import { decode, encode } from './codec.mjs';

const id = () => randomBytes(16).toString('base64url');
const credentials = (name = id()) => {
  const secret = randomBytes(32);
  return { id: name, auth: secret.toString('base64url'), hash: createHash('sha256').update(secret).digest('base64url') };
};

class Socket {
  readyState = 1;
  received = [];
  send(data) { this.received.push(typeof data === 'string' ? JSON.parse(data) : structuredClone(data)); }
  serializeAttachment(a) { this.a = structuredClone(a); }
  deserializeAttachment() { return structuredClone(this.a); }
  close(code) { this.readyState = 3; this.code = code; }
  last(op) { return this.received.findLast(m => m.op === op); }
}

function service(t) {
  const database = new DatabaseSync(':memory:');
  t.after(() => database.close());
  const sockets = new Set();
  const ctx = {
    getWebSockets: () => [...sockets].filter(ws => ws.readyState === 1),
    acceptWebSocket: s => sockets.add(s),
    storage: {
      sql: { exec: (query, ...values) => {
        const rows = database.prepare(query).all(...values);
        return { toArray: () => rows };
      } },
      setAlarm(ms) { ctx.next = ms; },
    },
  };
  const owner = credentials();
  const env = { OWNER: owner.id, OWNER_HASH: owner.hash, DOMAIN: 'ferry.example.com', INSTANCE: 'local' };
  let room = new Room(ctx, env);
  const restart = () => { room = new Room(ctx, env); };
  const pending = async () => {
    const socket = new Socket();
    await room.accept(socket);
    socket.command = data => room.message(socket, JSON.stringify(data));
    socket.binary = data => room.message(socket, data);
    return socket;
  };
  const login = async ({ id, auth, client } = owner) => {
    const socket = await pending();
    await socket.command({ op: 'login', id, auth, client });
    return socket;
  };
  const add = async (host, kind = 'pair', expires = Date.now() + 60000) => {
    const visitor = credentials();
    if (kind === 'link') visitor.client = id();
    await host.command({ op: 'grant', id: visitor.id, hash: visitor.hash, kind, expires });
    assert.deepEqual(host.last('granted'), { op: 'granted', id: visitor.id });
    const socket = await login(visitor);
    assert.ok(socket.last('ready'));
    return { socket, visitor };
  };
  const bind = async host => {
    const { visitor } = await add(host);
    const member = credentials(visitor.id);
    host.command({ op: 'promote', id: member.id, hash: member.hash });
    assert.equal(host.last('promoted').id, member.id);
    return { ...member, socket: await login(member) };
  };
  return { env, ctx, owner, login, pending, add, bind, restart, get room() { return room; } };
}

function frame(peer, length = 500) {
  const buffer = new Uint8Array(length + 16);
  buffer.set(decode(peer, 16));
  buffer.fill(55, 16);
  return buffer.buffer;
}

test('HTTP gates host, origin, query strings, route and HTTPS without exposing owner material', async t => {
  const s = service(t);
  const env = { ...s.env, ROOM: { get: () => s.room, idFromName: () => 1 } };
  const page = '网页';
  const get = (path, init, origin = 'https://ferry.example.com') => handle(new Request(origin + path, init), env, page, new Map());
  assert.equal((await get('/s/' + id(), {}, 'http://ferry.example.com')).status, 404);
  assert.equal((await get('/s/' + id(), {}, 'https://public.example.com')).status, 404);
  assert.equal((await get('/s/' + id() + '?auth=x')).status, 404);
  assert.equal((await get('/s/not-an-id')).status, 404);
  assert.equal((await get('/v1/ws', { method: 'POST' })).status, 405);
  assert.equal((await get('/v1/ws')).status, 426);
  assert.equal((await get('/v1/ws', { headers: { Upgrade: 'websocket', Origin: 'https://other.example.com' } })).status, 403);
  const result = await get('/s/' + id());
  assert.match(result.headers.get('content-security-policy'), /frame-ancestors 'none'/);
  assert.equal(result.headers.get('referrer-policy'), 'no-referrer');
  assert.equal(await result.text(), page);
  assert.deepEqual(await (await get('/v1/health')).json(), { service: 'ferry', instance: 'local', version: 1 });
});

test('rejects unknown, wrong, padded, malformed and delayed authentication, including revocation race', async t => {
  t.mock.timers.enable({ apis: ['Date'], now: Date.UTC(2026, 10, 1) });
  const s = service(t);
  const host = await s.login();
  for (const credential of [credentials(), credentials(s.owner.id), { ...s.owner, auth: s.owner.auth + '=' }]) {
    const victim = await s.login(credential);
    assert.equal(victim.code, 4001);
    assert.equal(victim.last('error').code, 'auth');
  }
  const malformed = await s.pending();
  await s.room.message(malformed, 'bad JSON');
  assert.equal(malformed.code, 4001);
  const late = await s.pending();
  t.mock.timers.tick(15001);
  await s.room.alarm();
  assert.equal(late.code, 4001);
  const { visitor } = await s.add(host);
  const racing = await s.pending();
  const check = racing.command({ op: 'login', id: visitor.id, auth: visitor.auth });
  host.command({ op: 'revoke', id: visitor.id });
  await check;
  assert.equal(racing.code, 4001);
  assert.equal(racing.last('ready'), undefined);
  assert.equal(host.readyState, 1);
});

test('pair promotion requires the creator, leaves the old socket restricted, and needs the new credential', async t => {
  const s = service(t);
  const host = await s.login();
  const { visitor, socket } = await s.add(host);
  assert.deepEqual(socket.last('ready').online, [s.owner.id]);
  assert.equal(socket.last('ready').host, s.owner.id);
  assert.equal(socket.last('ready').members, undefined);
  assert.equal(socket.last('ready').bound, undefined);
  assert.equal(host.last('presence').online, true);
  const device = credentials(visitor.id);
  const confirm = { op: 'promote', id: visitor.id, hash: device.hash };
  socket.command(confirm);
  assert.equal(socket.last('error').code, 'forbidden');
  host.command(confirm);
  assert.equal(host.last('promoted').id, visitor.id);
  s.restart();
  socket.command({ op: 'limit', limit: 1e9 });
  assert.equal(socket.last('error').code, 'forbidden');
  assert.equal((await s.login(visitor)).code, 4001);
  const peer = await s.login(device);
  assert.equal(socket.code, 4009);
  assert.equal(peer.last('ready').host, undefined);
  s.room.disconnect(socket);
  assert.equal(host.last('presence').online, true);
  peer.command({ op: 'revoke', id: s.owner.id });
  assert.deepEqual(peer.last('revoked'), { op: 'revoked', id: s.owner.id, reason: 'unbound' });
  assert.deepEqual(host.last('revoked'), { op: 'revoked', id: device.id, reason: 'unbound' });
  assert.equal(host.readyState, 1);
  assert.equal(peer.readyState, 1);
  peer.command({ op: 'revoke', id: s.owner.id });
  assert.equal(peer.last('error').code, 'forbidden');
  peer.command({ op: 'revoke', id: peer.a.id });
  assert.equal(peer.last('revoked').id, device.id);
  assert.equal(peer.code, 4003);
  s.restart();
  assert.equal((await s.login(device)).code, 4001);
});

test('permanent roster survives offline unbinding, hiding guest IDs and preserving unrelated edges', async t => {
  const s = service(t);
  const owner = await s.login();
  const a = await s.bind(owner), b = await s.bind(a.socket), c = await s.bind(b.socket);
  const guest = await s.add(b.socket, 'link');
  assert.equal(guest.socket.last('ready').members, undefined);
  assert.equal(guest.socket.last('ready').usage, undefined);
  assert.equal(guest.socket.last('ready').limit, undefined);
  assert.equal(guest.socket.last('ready').bound, undefined);
  assert.deepEqual(new Set(b.socket.last('ready').members), new Set([a.id, b.id]));
  assert.equal(b.socket.last('roster'), undefined);
  assert.deepEqual(new Set(owner.last('roster').members), new Set([s.owner.id, a.id, b.id, c.id]));
  assert.equal(owner.last('roster').online.includes(c.id), true);
  b.socket.command({op: 'limit', limit: 999e9});
  assert.equal(b.socket.last('error').code, 'forbidden');
  assert.equal(s.room.meter.limit, 5e9);
  assert.deepEqual(b.socket.last('ready').bound, [a.id]);
  s.room.disconnect(a.socket);
  s.restart();
  const active = await s.login(b);
  const roster = active.last('ready');
  assert.deepEqual(new Set(roster.members), new Set([a.id, b.id, c.id]));
  assert.equal(owner.last('roster').online.includes(a.id), false);
  assert.deepEqual(new Set(roster.bound), new Set([a.id, c.id]));
  assert.equal(roster.online.includes(a.id), false);
  assert.equal(roster.online.includes(s.owner.id), false);
  active.binary(frame(s.owner.id, 500));
  assert.equal(active.last('error').code, 'offline');
  assert.equal(s.room.meter.usage, 0);
  active.command({ op: 'revoke', id: a.id });
  assert.deepEqual(active.last('revoked'), { op: 'revoked', id: a.id, reason: 'unbound' });
  assert.equal(active.a.host, '');
  owner.command({ op: 'send', to: b.id, body: 'x'.repeat(40) });
  assert.equal(owner.last('error').code, 'offline');
  assert.equal(guest.socket.readyState, 1);
  s.restart();
  const parent = await s.login(a);
  assert.deepEqual(parent.last('ready').bound, [s.owner.id]);
  assert.deepEqual((await s.login(b)).last('ready').bound, [c.id]);
  assert.deepEqual((await s.login(c)).last('ready').bound, [b.id]);
  for (const id of [b.id, c.id, guest.visitor.id]) {
    parent.command({ op: 'revoke', id });
    assert.deepEqual(parent.last('error'), { op: 'error', code: 'forbidden', id });
  }
  assert.equal(guest.socket.readyState, 1);
  owner.command({ op: 'revoke', id: b.id });
  assert.equal(guest.socket.code, 4003);
  s.restart();
  assert.equal((await s.login(b)).code, 4001);
  const child = (await s.login(c)).last('ready');
  assert.deepEqual(new Set(child.members), new Set([c.id]));
  assert.deepEqual(new Set(owner.last('roster').members), new Set([s.owner.id, a.id, c.id]));
  assert.deepEqual(child.bound, []);
});

test('only direct invitations, self and owner permit removal of a permanent device', async t => {
  const s = service(t);
  const owner = await s.login();
  const a = await s.bind(owner), b = await s.bind(a.socket), c = await s.bind(b.socket);
  const sibling = await s.bind(owner);
  for (const target of [sibling.id, c.id]) {
    a.socket.command({ op: 'revoke', id: target });
    assert.equal(a.socket.last('error').code, 'forbidden');
  }
  a.socket.command({ op: 'revoke', id: b.id });
  assert.equal(b.socket.code, 4003);
  assert.equal(c.socket.readyState, 1);
  assert.equal(c.socket.a.host, '');
  assert.equal(sibling.socket.readyState, 1);
  s.restart();
  assert.equal((await s.login(b)).code, 4001);
  const child = await s.login(c);
  assert.deepEqual(child.last('ready').bound, []);
  assert.equal(child.last('ready').members.includes(b.id), false);
  const link = await s.add(child, 'link');
  child.command({ op: 'revoke', id: link.visitor.id });
  assert.equal(link.socket.code, 4003);
});

test('browser guests are restricted to their hosts and revoked together with their creators', async t => {
  const s = service(t);
  const host = await s.login();
  const pair = await s.add(host);
  const member = credentials(pair.visitor.id);
  host.command({ op: 'promote', id: member.id, hash: member.hash });
  const controller = await s.login(member);
  const { socket, visitor } = await s.add(controller, 'link');
  assert.deepEqual(socket.last('ready').online, [member.id]);
  assert.equal(host.last('presence').id, member.id);
  socket.command({ op: 'send', to: s.owner.id, body: encode(randomBytes(32)) });
  assert.equal(socket.last('error').code, 'offline');
  const body = encode(randomBytes(128));
  socket.command({ op: 'send', to: member.id, body });
  assert.deepEqual(controller.last('recv'), { op: 'recv', from: visitor.id, body });
  socket.binary(frame(member.id));
  assert.equal(socket.last('error').code, 'forbidden');
  controller.command({ op: 'promote', id: visitor.id, hash: credentials().hash });
  assert.equal(controller.last('error').code, 'forbidden');
  host.command({ op: 'revoke', id: visitor.id });
  assert.equal(host.last('error').code, 'forbidden');
  host.command({ op: 'revoke', id: member.id });
  assert.equal(socket.last('revoked').id, visitor.id);
  s.restart();
  assert.equal((await s.login(visitor)).code, 4001);
});

test('guest expiry is enforced both before and after alarms, including after hibernation', async t => {
  t.mock.timers.enable({ apis: ['Date'], now: Date.UTC(2026, 11, 1) });
  const s = service(t);
  const host = await s.login();
  const { socket, visitor } = await s.add(host, 'link', Date.now() + 3000);
  assert.equal(s.ctx.next, Date.now() + 3000);
  s.restart();
  t.mock.timers.tick(3001);
  host.binary(frame(visitor.id));
  assert.equal(host.last('error').code, 'offline');
  await s.room.alarm();
  assert.equal(socket.last('revoked').reason, 'expired');
  assert.equal(socket.code, 4003);
  assert.equal((await s.login(visitor)).code, 4001);
  const temp = credentials();
  await host.command({ op: 'grant', kind: 'pair', id: temp.id, hash: temp.hash, expires: Date.now() + 86400000 });
  assert.equal(host.last('error').code, 'invalid');
});

test('same guest reconnect preserves owner presence, discards stale socket, routes only ciphertext', async t => {
  const s = service(t);
  const host = await s.login();
  const { socket, visitor } = await s.add(host, 'link');
  s.restart();
  for (const client of [undefined, id()]) {
    const competing = await s.login({ ...visitor, client });
    assert.equal(competing.last('error').code, 'busy');
    assert.equal(competing.code, 4009);
    assert.equal(socket.readyState, 1);
  }
  const replacement = await s.login(visitor);
  assert.equal(socket.code, 4009);
  s.room.disconnect(socket);
  assert.deepEqual(host.received.filter(x => x.op === 'presence').map(x => x.online), [true, true]);
  host.binary(frame(visitor.id));
  const bytes = new Uint8Array(replacement.received.find(m => m instanceof ArrayBuffer));
  assert.equal(encode(bytes.subarray(0, 16)), s.owner.id);
  assert.equal(bytes.length, 516);
  assert.ok(bytes.subarray(16).every(v => v === 55));
  assert.equal(host.last('meter').usage, 500);
  s.room.disconnect(replacement);
  assert.equal(host.last('presence').online, false);
  host.binary(frame(visitor.id));
  assert.equal(host.last('error').code, 'offline');
  assert.equal(s.room.meter.usage, 500);
  assert.ok((await s.login({ ...visitor, client: id() })).last('ready'));
});

test('an exhausted room wakes connected devices at the UTC boundary without a new frame', async t => {
  const midnight = Date.UTC(2027, 0, 1);
  t.mock.timers.enable({ apis: ['Date'], now: midnight - 40000 });
  const s = service(t);
  const host = await s.login();
  const member = await s.bind(host);
  host.command({ op: 'limit', limit: 1e9 });
  s.room.sql.exec('UPDATE meter SET usage = 1000000000');
  s.restart();
  t.mock.timers.tick(15000);
  await s.room.alarm();
  assert.equal(s.ctx.next, midnight);
  assert.equal(s.room.meter.usage, 1e9);
  t.mock.timers.tick(25000);
  s.restart();
  await s.room.alarm();
  for (const client of [host, member.socket]) {
    assert.deepEqual(client.last('meter'), { op: 'meter', month: '2027-01', usage: 0, limit: 1e9 });
  }
  assert.equal(s.ctx.next, Date.UTC(2027, 1, 1));
  s.restart();
  assert.equal(s.room.meter.usage, 0);
  s.room.disconnect(host);
  s.room.disconnect(member.socket);
  await s.room.alarm();
  assert.equal(s.room.nextAlarm, Infinity);
});

test('UTC month rollover, exact persisted quota, frame rejection and hibernation', async t => {
  t.mock.timers.enable({ apis: ['Date'], now: Date.UTC(2026, 11, 31, 23, 59, 48) });
  const s = service(t);
  const host = await s.login();
  const { visitor, socket } = await s.add(host, 'link');
  host.command({ op: 'limit', limit: 1e9 - 1 });
  assert.equal(host.last('error').code, 'invalid');
  host.command({ op: 'limit', limit: 1e9 });
  s.room.sql.exec('UPDATE meter SET usage = 999999000');
  s.restart();
  host.binary(frame(visitor.id, 1001));
  assert.equal(host.last('error').code, 'limit');
  assert.equal(socket.received.filter(x => x instanceof ArrayBuffer).length, 0);
  host.binary(frame(visitor.id, 1000));
  s.restart();
  assert.equal(s.room.meter.usage, 1e9);
  t.mock.timers.tick(15000);
  host.binary(frame(visitor.id, 83));
  s.restart();
  assert.deepEqual(s.room.meter, { month: '2027-01', usage: 83, limit: 1e9 });
  host.binary(frame(visitor.id, 2 * 1024 * 1024));
  assert.equal(host.code, 4008);
});

test('close after hibernation is delivered once, revocation retry is idempotent, and failed sends do not debit quota', async t => {
  const s = service(t);
  const host = await s.login();
  const { visitor, socket } = await s.add(host, 'link');
  socket.send = () => { throw new Error('transport closed'); };
  host.binary(frame(visitor.id));
  assert.equal(host.last('error').code, 'offline');
  socket.close();
  s.restart();
  assert.equal(s.room.meter.usage, 0);
  s.room.disconnect(socket);
  s.room.disconnect(socket);
  assert.deepEqual(host.received.filter(m => m.op === 'presence').map(m => m.online), [true, false]);
  host.command({ op: 'revoke', id: visitor.id });
  s.restart();
  host.command({ op: 'revoke', id: visitor.id });
  assert.deepEqual(host.last('revoked'), { op: 'revoked', id: visitor.id, reason: 'absent' });
  host.command({ op: 'send', to: visitor.id, body: 'a'.repeat(128 * 1024) });
  assert.equal(host.code, 4008);
});

test('unredeemed approvals expire without leaving a permanent service member', async t => {
  t.mock.timers.enable({ apis: ['Date'], now: Date.UTC(2026, 11, 1) });
  const s = service(t);
  const host = await s.login();
  const { visitor, socket } = await s.add(host, 'pair', Date.now() + 3000);
  const device = credentials(visitor.id);
  host.command({ op: 'promote', id: device.id, hash: device.hash });
  assert.equal(host.last('roster').members.includes(device.id), false);
  assert.equal((await s.login(visitor)).code, 4001);
  s.restart();
  t.mock.timers.tick(3001);
  await s.room.alarm();
  assert.equal(socket.code, 4003);
  assert.equal((await s.login(device)).code, 4001);
  assert.equal(s.room.members.has(device.id), false);
  assert.equal(host.readyState, 1);
});
