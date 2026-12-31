import test from 'node:test';
import assert from 'node:assert/strict';
import { createCipheriv, createDecipheriv, createHash, hkdfSync, randomBytes } from 'node:crypto';
import { FileDigest } from './digest.mjs';
import { decode, encode } from './codec.mjs';
import { Receiver, Output, MEMORY_LIMIT, keysFor, open, seal, safeName } from './receiver.mjs';

const id = () => randomBytes(16).toString('base64url');
const sha = data => createHash('sha256').update(data).digest('hex');
const wire = (a, b, type) => Buffer.from('ferry.v1|' + a + '|' + b + '|' + type);
const bytes = packet => new Uint8Array(packet).buffer;

function encrypt(key, from, to, kind, data) {
  const iv = randomBytes(12);
  const cipher = createCipheriv('aes-256-gcm', key, iv);
  cipher.setAAD(wire(from, to, kind));
  return Buffer.concat([iv, cipher.update(data), cipher.final(), cipher.getAuthTag()]);
}

function decrypt(key, from, to, kind, packet) {
  const cipher = createDecipheriv('aes-256-gcm', key, packet.subarray(0, 12));
  cipher.setAAD(wire(from, to, kind));
  cipher.setAuthTag(packet.subarray(-16));
  return Buffer.concat([cipher.update(packet.subarray(12, -16)), cipher.final()]);
}

test('incremental SHA-256 agrees with OpenSSL across padding, nonzero offsets and irregular chunk boundaries', () => {
  for (const n of [0, 1, 32, 55, 56, 57, 63, 64, 65, 119, 120, 127, 128, 129, 4097, 888889, 4 * 1024 * 1024]) {
    const sample = randomBytes(n + 9).subarray(9);
    const digest = new FileDigest();
    let pos = 0;
    for (let step = 1; pos < n; step = (step * 3 + 1) % 8192 || 31) {
      digest.update(sample.subarray(pos, pos + step));
      pos += step;
    }
    assert.equal(digest.hex(), sha(sample));
    assert.equal(digest.hex(), sha(sample));
  }
});

test('web HKDF and encrypted control match independent native operations and authenticate channel, sender and recipient', async () => {
  const from = id(), to = id(), secret = randomBytes(32);
  const { auth, key } = await keysFor(from, encode(secret));
  const derived = Buffer.from(hkdfSync('sha256', secret, decode(from, 16), 'ferry.auth.v1', 32));
  assert.equal(auth, derived.toString('base64url'));
  assert.equal(key.extractable, false);
  const plain = Buffer.from('中文 🌊');
  const packet = await seal(key, from, to, 'c', plain);
  assert.deepEqual(decrypt(secret, from, to, 'c', packet), plain);
  assert.deepEqual(Buffer.from(await open(key, from, to, 'c', packet)), plain);
  await assert.rejects(open(key, to, from, 'c', packet));
  await assert.rejects(open(key, from, to, 'd', packet));
  packet[15] ^= 1;
  await assert.rejects(open(key, from, to, 'c', packet));
});

test('disk streaming writes are awaited before offset changes and commit follows checksum verification', async () => {
  const source = randomBytes(65537);
  const meta = { name: 'document', size: source.length, sha256: sha(source) };
  let release, closed = false, aborted = false;
  const writer = {
    write: () => new Promise(resolve => { release = resolve; }),
    close: () => { closed = true; },
    abort: () => { aborted = true; },
  };
  const sink = new Output(meta, writer);
  const writing = sink.append(0, source);
  assert.equal(sink.offset, 0);
  release();
  await writing;
  assert.equal(sink.offset, source.length);
  await sink.finish();
  assert.ok(closed && !aborted && sink.committed && !sink.blob);
  assert.equal(sink.buffer, null);
  closed = false;
  const bad = new Output({ ...meta, sha256: 'f'.repeat(64) }, { ...writer, write: async () => {} });
  await bad.append(0, source);
  await assert.rejects(bad.finish(), /checksum/);
  assert.ok(aborted && !closed);
  assert.throws(() => new Output({ size: MEMORY_LIMIT + 1 }), /streaming/);
});

test('sanitizes file suggestions and rejects an out-of-bounds or missing range', async () => {
  assert.equal(safeName('..\\path/..\\CON.txt'), '_CON.txt');
  assert.equal(safeName('<script>?.pdf'), '_script__.pdf');
  assert.equal(safeName('../../..'), 'Ferry');
  assert.equal(safeName('abc\u202efile'), 'abc_file');
  const sink = new Output({ size: 10, sha256: sha(new Uint8Array(10)) });
  await assert.rejects(sink.append(2, new Uint8Array(3)));
  await assert.rejects(sink.append(0, new Uint8Array(11)));
  await sink.append(0, new Uint8Array(8));
  await sink.append(3, new Uint8Array(7));
  await sink.finish();
  assert.equal(sink.blob.size, 10);
});

async function fixture(t, size = 196611) {
  const secret = randomBytes(32), guest = id(), owner = id(), source = randomBytes(size);
  const keys = await keysFor(guest, encode(secret));
  const client = { sent: [], saved: null };
  class Socket {
    constructor(url) {
      assert.equal(url, 'wss://ferry.example.org/v1/ws');
      this.readyState = 1;
      client.socket = this;
    }
    send(data) {
      const command = JSON.parse(data);
      if (command.op === 'login') {
        assert.deepEqual(command, { op: 'login', id: guest, auth: keys.auth, client: r.client });
      } else if (command.op === 'send') {
        assert.equal(command.to, owner);
        const json = decrypt(secret, guest, owner, 'c', decode(command.body));
        client.sent.push(JSON.parse(json));
      }
    }
    close() { this.readyState = 3; }
  }
  const r = new Receiver(guest, keys, () => {}, {
    WebSocket: Socket, location: { host: 'ferry.example.org' },
    offerDownload(blob, name) { client.saved = { blob, name }; },
  });
  t.after(() => r.close());
  const terms = { left: 3, expires: Date.now() + 120000 };
  const meta = { ...terms, name: '文件.bin', size, sha256: sha(source) };
  const control = (type, fields = {}) => {
    const packet = encrypt(secret, owner, guest, 'c', Buffer.from(JSON.stringify({ t: type, session: r.session, ...fields })));
    return r.receive(JSON.stringify({ op: 'recv', from: owner, body: encode(packet) }), r.socket);
  };
  const data = (start, end, session = r.session, direct = false) => {
    const position = Buffer.alloc(8);
    position.writeBigUInt64BE(BigInt(start));
    const block = Buffer.concat([decode(session, 16), position, source.subarray(start, end)]);
    const packet = encrypt(secret, owner, guest, 'd', block);
    return direct ? r.receive(bytes(packet), r.rtc) : r.receive(bytes(Buffer.concat([decode(owner, 16), packet])), r.socket);
  };
  const login = async (pin = false, fields = {}) => {
    r.connect();
    client.socket.onopen();
    await r.receive(JSON.stringify({ op: 'ready', host: owner, online: [owner] }), r.socket);
    assert.equal(client.sent.at(-1).t, 'hello');
    await control('challenge', { ...terms, challenge: id(), pin, ...fields });
  };
  return { r, client, meta, terms, control, data, login, source, owner };
}

test('PIN retry, pause, resume, failover, end and ack use authenticated sessions and save only the full file', async t => {
  const { r, client, meta, terms, control, data, login, source } = await fixture(t);
  await login(true);
  assert.equal(r.stage, 'pin');
  await r.unlock('1111');
  const old = r.session;
  await control('error', { code: 'pin' });
  assert.notEqual(r.session, old);
  assert.equal(r.pin, '');
  await control('challenge', { ...terms, challenge: id(), pin: true });
  await r.unlock('0389');
  assert.equal(client.sent.at(-1).pin, '0389');
  await control('meta', meta);
  await r.choose();
  assert.equal(client.sent.at(-1).offset, 0);
  await control('route', { route: 'direct' });
  r.rtc = { close() {} };
  await data(0, 8192, old, true);
  assert.equal(r.output.offset, 0);
  await data(0, 8192, r.session, true);
  await r.togglePause();
  assert.equal(client.sent.at(-1).t, 'pause');
  await r.togglePause();
  assert.equal(client.sent.at(-1).offset, 8192);
  await r.fallback();
  assert.equal(client.sent.at(-1).t, 'fallback');
  await control('route', { route: 'relay' });
  await data(8192, 180000);
  assert.equal(client.sent.at(-1).t, 'ack');
  await control('end');
  assert.equal(client.saved, null);
  await data(180000, source.length);
  assert.equal(client.sent.at(-2).t, 'ack');
  assert.equal(client.sent.at(-2).offset, source.length);
  assert.equal(client.sent.at(-1).t, 'done');
  assert.equal(client.saved.name, meta.name);
  assert.deepEqual(Buffer.from(await client.saved.blob.arrayBuffer()), source);
  await control('complete', { left: 2 });
  assert.equal(r.stage, 'done');
  assert.equal(r.left, 2);
  const resume = r.resume;
  r.again();
  assert.notEqual(r.resume, resume);
  assert.equal(r.output, null);
});

test('reconnect reauthenticates the same page, resumes at the committed offset and refuses changed metadata', async t => {
  const { r, client, meta, control, data, login } = await fixture(t);
  await login(true);
  await r.unlock('5030');
  await control('meta', meta);
  await r.choose();
  await data(0, 77000);
  const old = r.session;
  const resume = r.resume;
  r.close();
  await login(true);
  assert.notEqual(r.session, old);
  assert.equal(client.sent.at(-1).pin, '5030');
  assert.equal(client.sent.at(-1).resume, resume);
  await control('meta', meta);
  assert.equal(client.sent.at(-1).t, 'start');
  assert.equal(client.sent.at(-1).offset, 77000);
  assert.equal(client.sent.at(-1).resume, resume);
  r.close();
  await login(true);
  await control('meta', { ...meta, sha256: '0'.repeat(64) });
  assert.equal(r.stage, 'stopped');
  assert.equal(client.saved, null);
});

test('zero-byte files, cancellation, and immediate revocation are safe', async t => {
  const empty = await fixture(t, 0);
  await empty.login();
  await empty.control('meta', empty.meta);
  await empty.r.choose();
  await empty.control('end');
  assert.equal(empty.client.saved.blob.size, 0);
  for (const mode of ['cancel', 'revoke', 'limit']) {
    const { r, client, meta, control, data, login } = await fixture(t);
    await login();
    await control('meta', meta);
    await r.choose();
    await data(0, 10);
    if (mode === 'cancel') await r.cancel();
    if (mode === 'revoke') await r.event({ op: 'revoked', id: r.id });
    if (mode === 'limit') await control('error', { code: 'limit' });
    assert.equal(client.saved, null);
    if (mode === 'limit') assert.equal(r.output.offset, 10);
    else assert.equal(r.output, null);
  }
});

test('the final direct channel stays open until the sender acknowledges the download', async t => {
  const { r, client, meta, control, data, login } = await fixture(t, 115);
  let closed = false;
  await login();
  await control('meta', meta);
  await r.choose();
  await control('route', { route: 'direct' });
  r.rtc = { close() { closed = true; } };
  await data(0, meta.size, r.session, true);
  await control('end');
  assert.equal(client.sent.at(-1).t, 'done');
  assert.equal(closed, false);
  await control('complete', { left: 0 });
  assert.equal(closed, true);
  assert.equal(r.stage, 'done');
  r.again();
  assert.equal(r.stage, 'done');
});

test('final byte reservation immediately acknowledges the prefix and survives same-page reauthentication with no remaining uses', async t => {
  const { r, client, meta, control, data, login, source } = await fixture(t, 317);
  await login(true);
  await r.unlock('0027');
  await control('meta', { ...meta, left: 1 });
  await r.choose();
  await control('route', { route: 'relay' });
  const { session, resume, client: page } = r;
  const prefix = meta.size - 1;
  await data(0, prefix);
  assert.deepEqual(client.sent.at(-1), { t: 'ack', session, offset: prefix });
  assert.equal(r.ackTimer, null);
  assert.equal(client.saved, null);
  r.close();
  await login(true, { left: 0, resumed: true });
  assert.equal(client.sent.at(-1).t, 'unlock');
  assert.equal(client.sent.at(-1).resume, resume);
  assert.equal(r.client, page);
  assert.notEqual(r.client, resume);
  assert.notEqual(r.session, session);
  await control('meta', { ...meta, left: 0, resumed: true });
  assert.deepEqual(client.sent.at(-1), { t: 'start', session: r.session, offset: prefix, resume });
  await data(prefix, meta.size, session);
  assert.equal(r.output.offset, prefix);
  await data(prefix, meta.size);
  assert.deepEqual(client.sent.at(-1), { t: 'ack', session: r.session, offset: meta.size });
  assert.equal(client.saved, null);
  await control('end');
  await control('complete', { left: 0 });
  assert.deepEqual(Buffer.from(await client.saved.blob.arrayBuffer()), source);
  assert.equal(r.stage, 'done');
});

test('a fresh page cannot start a consumed link and stale authorizations cannot resume a cancelled transfer', async t => {
  for (const resumed of [true, false]) {
    const { r, client, login } = await fixture(t);
    await login(false, { left: 0, resumed });
    assert.equal(r.stage, 'stopped');
    assert.equal(client.sent.at(-1).t, 'hello');
    assert.equal(client.saved, null);
  }
  const { r, client, meta, control, data, login } = await fixture(t);
  await login();
  await control('meta', meta);
  await r.choose();
  await data(0, 122);
  const token = r.resume;
  await r.cancel();
  assert.equal(client.sent.at(-1).t, 'cancel');
  assert.equal(client.sent.at(-1).offset, 122);
  assert.notEqual(r.resume, token);
  assert.equal(r.output, null);
  assert.equal(r.stage, 'cancelled');
  r.stopped = false;
  await login(false, { left: 0, resumed: true });
  assert.equal(r.stage, 'stopped');
});

test('wrong PIN clears the attempted value, prompts again and cannot start before authorization', async t => {
  const { r, client, terms, control, login } = await fixture(t);
  await login(true);
  const wrongSession = r.session;
  await r.unlock('9876');
  await control('error', { code: 'pin' });
  await control('challenge', { ...terms, challenge: id(), pin: true });
  assert.notEqual(r.session, wrongSession);
  assert.equal(r.pin, '');
  assert.equal(r.stage, 'pin');
  assert.match(r.notice, /取件码不正确/);
  await r.choose();
  assert.ok(client.sent.every(command => command.t !== 'start'));
  await r.unlock('7890');
  await control('error', { code: 'busy' });
  assert.equal(r.stage, 'retry');
  assert.equal(r.socket, null);
  assert.equal(client.saved, null);
});

test('a busy room offers a retry, a quota block keeps partial progress, revocation aborts it', async t => {
  const occupied = await fixture(t);
  occupied.r.connect();
  await occupied.r.event({ op: 'error', code: 'busy' });
  assert.equal(occupied.r.stage, 'retry');
  assert.match(occupied.r.notice, /使用中/);
  const { r, meta, client, control, data, login, terms } = await fixture(t);
  await login();
  await control('meta', meta);
  await r.choose();
  await data(0, 40000);
  const token = r.resume;
  const session = r.session;
  await control('error', { code: 'limit' });
  assert.equal(r.stage, 'retry');
  assert.match(r.notice, /额度/);
  assert.equal(r.output.offset, 40000);
  assert.equal(r.socket.readyState, 1);
  await data(40000, 50000);
  assert.equal(r.output.offset, 40000);
  await control('available', { session: id() });
  assert.equal(r.stage, 'retry');
  await control('available');
  assert.equal(client.sent.at(-1).t, 'hello');
  assert.notEqual(r.session, session);
  await control('challenge', { ...terms, challenge: id(), pin: false });
  await control('meta', meta);
  assert.equal(client.sent.at(-1).offset, 40000);
  assert.equal(client.sent.at(-1).resume, token);
  await control('error', { code: 'blocked' });
  assert.equal(r.stage, 'retry');
  const sink = r.output;
  await r.event({ op: 'revoked', id: r.id, reason: 'revoked' });
  assert.equal(sink.buffer, null);
  assert.equal(r.output, null);
  assert.equal(r.stage, 'stopped');
  assert.equal(client.saved, null);
});
