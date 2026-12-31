// Test-only Durable Object host using the actual production Room and SQLite.
import { spawn } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { createInterface } from 'node:readline';
import { DatabaseSync } from 'node:sqlite';
import { fileURLToPath } from 'node:url';
import { once } from 'node:events';
import { Room, handle } from '../room.mjs';
import { idOK, isKey } from '../codec.mjs';

const [OWNER, OWNER_HASH] = process.argv.slice(2);
if (!idOK(OWNER) || !isKey(OWNER_HASH, 32)) throw new Error('Expected test owner id and hash');
const asset = path => readFileSync(new URL(path, import.meta.url), 'utf8');
const localReceiver = asset('../receiver.mjs')
  .replace("'wss://'", "'ws://'")
  .replace(/iceServers: \[[^\]]*\]/, 'iceServers: []');
if (localReceiver.includes('stun:')) throw new Error('Loopback test must not contact STUN services');
const assets = new Map([
  ['/style.css', ['text/css', asset('../style.css')]],
  ['/codec.mjs', ['text/javascript', asset('../codec.mjs')]],
  ['/digest.mjs', ['text/javascript', asset('../digest.mjs')]],
  ['/icon.svg', ['image/svg+xml', asset('../../../../app/assets/icon/ferry_icon.svg')]],
  ['/receiver.mjs', ['text/javascript', localReceiver]],
]);
const page = asset('../page.html');
const env = { OWNER, OWNER_HASH, INSTANCE: 'local', ROOM: { idFromName: () => 0, get: () => room } };
const sockets = new Map();
const db = new DatabaseSync(':memory:');
let alarm;
const ctx = {
  acceptWebSocket() {},
  getWebSockets: () => [...sockets.values()],
  storage: {
    sql: { exec: (query, ...params) => {
      const rows = db.prepare(query).all(...params);
      return { toArray: () => rows };
    } },
    setAlarm(at) {
      clearTimeout(alarm);
      // Node's relative timer cannot represent every UTC month in one call.
      alarm = setTimeout(() => room.alarm(), Math.min(0x7fffffff, Math.max(0, at - Date.now())));
    },
  },
};
const room = new Room(ctx, env);
const bridge = spawn('python', ['-B', '-u', fileURLToPath(new URL('transport.py', import.meta.url))], {
  stdio: ['pipe', 'pipe', 'inherit'], windowsHide: true,
});
let stopping = false;
function stop() {
  if (stopping) return;
  stopping = true;
  clearTimeout(alarm);
  bridge.stdin.end();
  process.stdin.pause();
}
// Local test driver only. No network message can change the clock or test meter.
createInterface({ input: process.stdin, crlfDelay: Infinity }).on('line', value => {
  if (value === 'stop') stop();
  if (value === 'exhaust') {
    room.meter.usage = room.meter.limit;
    room.persistMeter();
    room.notifyMeter();
  }
  if (value === 'rollover') {
    room.meter.month = '2000-01';
    void room.alarm();
  }
}).on('close', stop);
process.on('SIGINT', stop);
process.on('SIGTERM', stop);
bridge.on('error', stop);
bridge.stdin.on('error', stop);
const write = cmd => {
  if (!stopping) bridge.stdin.write(JSON.stringify(cmd) + '\n');
};
class Peer {
  readyState = 1;
  constructor(id) { this.id = id; }
  serializeAttachment(value) { this.state = structuredClone(value); }
  deserializeAttachment() { return this.state; }
  send(data) {
    const binary = data instanceof ArrayBuffer;
    write({ op: binary ? 'binary' : 'text', id: this.id, data: binary ? Buffer.from(data).toString('base64') : data });
  }
  close(code = 1000) {
    if (this.readyState === 1) write({ op: 'close', id: this.id, code });
    this.readyState = 3;
  }
}
const exited = once(bridge, 'exit');
try {
  for await (const line of createInterface({ input: bridge.stdout, crlfDelay: Infinity })) {
    if (stopping) continue;
    const { op, id, port, path, data } = JSON.parse(line);
    switch (op) {
      case 'ready':
        env.DOMAIN = '127.0.0.1:' + port;
        console.log(port);
        break;
      case 'http': {
        const result = await handle(new Request('https://' + env.DOMAIN + path), env, page, assets);
        const headers = Object.fromEntries(result.headers.entries());
        if (headers['content-security-policy']) {
          headers['content-security-policy'] = headers['content-security-policy'].replace('wss://', 'ws://');
        }
        write({ op, id, status: result.status, headers, body: await result.text() });
        break;
      }
      case 'open': {
        const peer = new Peer(id);
        sockets.set(id, peer);
        await room.accept(peer);
        break;
      }
      case 'closed': {
        const peer = sockets.get(id);
        if (peer) { peer.readyState = 3; room.disconnect(peer); sockets.delete(id); }
        break;
      }
      case 'text':
      case 'binary':
        if (sockets.has(id)) await room.message(sockets.get(id), op === 'binary' ? Uint8Array.from(Buffer.from(data, 'base64')).buffer : data);
        break;
    }
    if (bridge.stdin.writableNeedDrain) await once(bridge.stdin, 'drain');
  }
} finally {
  stop();
  db.close();
  const [code] = await exited;
  if (code !== 0) process.exitCode = 1;
}
