// Standalone encrypted relay check: a local sender, the real Room, and Chrome.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import { decode, encode } from '../codec.mjs';
import { keysFor, seal, open } from '../receiver.mjs';

const script = name => fileURLToPath(new URL(name, import.meta.url));
const id = () => encode(randomBytes(16));
const sha = bytes => createHash('sha256').update(bytes).digest();
const owner = id(), auth = randomBytes(32), link = id(), secret = encode(randomBytes(32));
const keys = await keysFor(link, secret);
const content = Buffer.from('Ferry，端到端文件校验。\n'.repeat(16000));
const sha256 = sha(content).toString('hex');
const pin = '0931';
const expires = Date.now() + 240000;
const server = spawn(process.execPath, [script('server.mjs'), owner, encode(sha(auth))],
  { stdio: ['pipe', 'pipe', 'inherit'], windowsHide: true });
const closed = once(server, 'exit');
const lines = createInterface({ input: server.stdout });
const [port] = await once(lines, 'line');
const testResume = process.argv.includes('--resume');
const url = 'ws://127.0.0.1:' + port + '/v1/ws';
let ws = new WebSocket(url);
const send = cmd => ws.send(JSON.stringify(cmd));
const login = () => send({ op: 'login', id: owner, auth: encode(auth) });
let session, resume, challenge, browser, saved = false, sentEnd = false, handover = false, resumed = false;
const left = () => handover ? 0 : testResume ? 1 : 3;
const control = async (t, fields = {}) => {
  const body = await seal(keys.key, owner, link, 'c', Buffer.from(JSON.stringify({ t, session, ...fields })));
  send({ op: 'send', to: link, body: encode(body) });
};

async function command(msg) {
  if (msg.op === 'ready') {
    if (handover) {
      assert.ok(msg.online.includes(link));
      return;
    }
    send({ op: 'grant', id: link, hash: encode(sha(decode(keys.auth))), kind: 'link', expires });
  } else if (msg.op === 'granted') {
    browser = spawn(process.execPath, [script('browser.mjs'), port], { windowsHide: true, stdio: ['pipe', 'inherit', 'inherit'] });
    const args = { url: 'https://ferry.example.org/s/' + link + '#' + secret, pin, sha256,
      route: 'relay', screenshots: process.argv.includes('--screenshots') };
    browser.stdin.end(JSON.stringify(args) + '\n');
  } else if (msg.op === 'recv') {
    assert.equal(msg.from, link);
    const cmd = JSON.parse(new TextDecoder().decode(await open(keys.key, link, owner, 'c', decode(msg.body))));
    if (cmd.t === 'hello') {
      if (handover) {
        assert.notEqual(cmd.session, session);
        assert.equal(cmd.resume, resume);
      }
      resume = cmd.resume;
      session = cmd.session;
      challenge = id();
      return control('challenge', { challenge, pin: true, left: left(), resumed: handover, expires });
    }
    assert.equal(cmd.session, session);
    if (cmd.t === 'unlock') {
      assert.equal(cmd.challenge, challenge);
      assert.equal(cmd.pin, pin);
      assert.equal(cmd.resume, resume);
      return control('meta', { left: left(), resumed: handover, expires, sha256, size: content.length,
        name: '远程互传验收 · 旅行记录与照片清单-2026年12月-原件-完整校验.txt' });
    }
    if (cmd.t === 'start') {
      assert.equal(cmd.resume, resume);
      assert.equal(cmd.offset, handover ? content.length - 1 : 0);
      resumed = handover;
      await control('route', { route: 'relay' });
      const end = testResume && !handover ? content.length - 1 : content.length;
      for (let offset = cmd.offset; offset < end; offset += 65536) {
        const length = Buffer.alloc(8);
        length.writeBigUInt64BE(BigInt(offset));
        const bytes = Buffer.concat([decode(session, 16), length, content.subarray(offset, Math.min(offset + 65536, end))]);
        const frame = await seal(keys.key, owner, link, 'd', bytes);
        ws.send(Buffer.concat([decode(link, 16), frame]));
      }
    }
    if (testResume && !handover && cmd.t === 'ack' && cmd.offset === content.length - 1) {
      // Replace the sender transport exactly after reservation. The still-open
      // browser must reauthenticate, then request only the outstanding byte.
      handover = true;
      const previous = ws;
      ws = new WebSocket(url);
      ws.onmessage = previous.onmessage;
      await once(ws, 'open');
      login();
      return;
    }
    if (cmd.t === 'ack' && cmd.offset === content.length && !sentEnd) {
      sentEnd = true;
      return control('end');
    }
    if (cmd.t === 'done') {
      assert.ok(sentEnd);
      saved = true;
      return control('complete', { left: testResume ? 0 : 2 });
    }
  } else if (msg.op === 'error') {
    throw new Error('Room rejected test action: ' + msg.code);
  }
}

try {
  await once(ws, 'open');
  let queue = Promise.resolve();
  login();
  const browserCode = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('No visitor registered')), 10000);
    let started = false;
    ws.onmessage = event => {
      queue = queue.then(async () => {
        await command(JSON.parse(event.data));
        if (!started && browser) {
          started = true;
          clearTimeout(timer);
          browser.on('error', reject).on('exit', resolve);
        }
      }).catch(reject);
    };
  });
  await queue;
  assert.equal(browserCode, 0);
  assert.equal(saved, true);
  assert.equal(resumed, testResume);
} finally {
  ws.close();
  server.stdin.end('stop\n');
  await closed;
}
