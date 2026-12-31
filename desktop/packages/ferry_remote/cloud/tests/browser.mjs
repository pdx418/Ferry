// Headless browser for synthetic links only, with a new profile and a private
// download directory for each invocation. No existing browser sessions are used.
import { spawn } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { createReadStream } from 'node:fs';
import { mkdir, mkdtemp, readFile, readdir, realpath, rm, rmdir, stat, writeFile } from 'node:fs/promises';
import { basename, dirname, join, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { setTimeout as sleep } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { idOK, isKey } from '../codec.mjs';

const port = Number(process.argv[2]);
const chrome = 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe';
const target = fileURLToPath(new URL('../../../../target/', import.meta.url));
const work = join(target, 'ferry-web-qa');
const host = '127.0.0.1:' + port;
class QAError extends Error {}

async function input() {
  const reader = createInterface({ input: process.stdin, crlfDelay: Infinity });
  let first;
  for await (const line of reader) { first = line; break; }
  const options = JSON.parse(first);
  const link = new URL(options.url);
  if (!Number.isInteger(port) || port < 1 || port > 65535 ||
      !(link.origin === 'https://ferry.example.org' || link.origin === 'http://' + host) ||
      !link.pathname.startsWith('/s/') || !idOK(link.pathname.slice(3)) || !isKey(link.hash.slice(1), 32) ||
      !/^[a-f0-9]{64}$/.test(options.sha256) || (options.pin && !/^\d{4}$/.test(options.pin)) ||
      (options.route && !['relay', 'direct'].includes(options.route))) {
    throw new QAError('Invalid local test inputs');
  }
  options.url = 'http://' + host + link.pathname + link.hash;
  return options;
}

function devtools(ws) {
  let id = 0;
  const pending = new Map();
  ws.onmessage = ({ data }) => {
    const reply = JSON.parse(data);
    if (!pending.has(reply.id)) return;
    const receive = pending.get(reply.id);
    pending.delete(reply.id);
    receive(reply);
  };
  return (method, params = {}, sessionId) => new Promise((res, rej) => {
    const seq = ++id;
    const timer = setTimeout(() => {
      pending.delete(seq);
      rej(new QAError('Timed out during ' + method));
    }, 8000);
    pending.set(seq, reply => {
      clearTimeout(timer);
      if (reply.error) rej(new QAError('Chrome rejected ' + method));
      else res(reply.result);
    });
    ws.send(JSON.stringify({ id: seq, sessionId, method, params }));
  });
}

function installProbe(streaming) {
  if (streaming) {
    // Use the isolated profile's private file system instead of a native picker.
    // Chrome still supplies the real writable stream and commits the file.
    window.showSaveFilePicker = async ({ suggestedName }) => {
      const root = await navigator.storage.getDirectory();
      const file = await root.getFileHandle(suggestedName, { create: true });
      window.savedHandle = file;
      return file;
    };
  }
  const onlyLocal = sdp => sdp.split('\r\n').filter(line =>
    !line.startsWith('a=candidate:') || line.split(' ')[4] === '127.0.0.1').join('\r\n');
  window.RTCPeerConnection = class extends RTCPeerConnection {
    setRemoteDescription(description) {
      return super.setRemoteDescription({ type: description.type, sdp: onlyLocal(description.sdp) });
    }
    get localDescription() {
      const d = super.localDescription;
      return d && { type: d.type, sdp: onlyLocal(d.sdp) };
    }
  };
  window.transferRoute = '';
  window.addEventListener('DOMContentLoaded', () => {
    const route = document.getElementById('route');
    if (!route) return;
    new MutationObserver(() => {
      if (route.textContent === '远程直连') window.transferRoute = 'direct';
      if (route.textContent === '加密中转') window.transferRoute = 'relay';
    }).observe(route, { childList: true, subtree: true });
  });
}

async function inspect(browser, downloads, input, shots) {
  let address;
  const end = Date.now() + 12000;
  for await (const line of createInterface({ input: browser.stderr })) {
    const match = /DevTools listening on (ws:\/\/127\.0\.0\.1:\d+\/devtools\/browser\/[\w-]+)/.exec(line);
    if (match) { address = match[1]; break; }
    if (Date.now() > end) break;
  }
  browser.stderr.resume();
  if (!address) throw new QAError('Headless Chrome did not start');
  const ws = new WebSocket(address);
  await once(ws, 'open');
  const send = devtools(ws);
  try {
    const { targetInfos } = await send('Target.getTargets');
    const page = targetInfos.find(t => t.type === 'page');
    const { sessionId } = await send('Target.attachToTarget', { targetId: page.targetId, flatten: true });
    const call = (method, args) => send(method, args, sessionId);
    const evaluate = async expression => {
      const reply = await call('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true, userGesture: true });
      if (reply.exceptionDetails) throw new QAError('Browser test expression failed');
      return reply.result.value;
    };
    await send('Browser.setDownloadBehavior', { behavior: 'allow', downloadPath: downloads });
    await call('Page.enable');
    await call('Page.addScriptToEvaluateOnNewDocument', { source: '(' + installProbe.toString() + ')(' + (input.streaming === true) + ')' });
    const size = (width, height) => call('Emulation.setDeviceMetricsOverride', { width, height, deviceScaleFactor: 1, mobile: false });
    await size(375, 740);
    await call('Page.navigate', { url: input.url });
    let unlocked = false, started = false;
    let stage, route;
    const deadline = Date.now() + (input.streaming ? 115000 : 48000);
    while (Date.now() < deadline) {
      await sleep(60);
      const state = await evaluate("(()=>{const $=id=>document.getElementById(id);return $('title')&&{title:$('title').textContent,pin:!$('access').hidden,download:!$('download').hidden,route:window.transferRoute,overflow:document.documentElement.scrollWidth>innerWidth,clean:!location.hash,warning:$('error').textContent}})()");
      if (!state) continue;
      stage = state.title;
      route = state.route;
      if (state.overflow) throw new QAError('Narrow screen horizontal overflow');
      if (['无法继续下载', '无法打开分享'].includes(stage) ||
          (stage === '下载已暂停' && !input.waitForPermission)) throw new QAError(stage + ' ' + state.warning);
      if (state.pin && !unlocked) {
        if (!input.pin) throw new QAError('Test receiver needs a PIN');
        await evaluate("document.getElementById('pin').value=" + JSON.stringify(input.pin) + ";document.getElementById('access').requestSubmit()");
        unlocked = true;
      } else if (state.download && !started) {
        if (!state.clean) throw new QAError('Key remained in history');
        if (input.screenshots) {
          for (const [width, height, value] of [[320, 670, 'light'], [1080, 820, 'dark']]) {
            await size(width, height);
            await call('Emulation.setEmulatedMedia', { features: [{ name: 'prefers-color-scheme', value }] });
            await sleep(85);
            if (await evaluate('document.documentElement.scrollWidth > innerWidth')) throw new QAError('Horizontal overflow');
            const shot = await call('Page.captureScreenshot', { format: 'png' });
            const file = join(work, 'capture-' + value + '-' + randomUUID() + '.png');
            await writeFile(file, Buffer.from(shot.data, 'base64'), { flag: 'wx' });
            shots.push(file);
          }
        }
        await evaluate("document.getElementById('download').click()");
        started = true;
      }
      if (stage === '下载完成') {
        if (state.warning) throw new QAError('Sender did not confirm download');
        break;
      }
    }
    if (stage !== '下载完成') throw new QAError('Timed out waiting for a completed browser download');
    if (input.route && input.route !== route) throw new QAError('Unexpected route ' + route);
    if (input.streaming) {
      const saved = await evaluate(`(async () => {
        const file = await window.savedHandle.getFile();
        const digest = await crypto.subtle.digest('SHA-256', await file.arrayBuffer());
        const sha256 = Array.from(new Uint8Array(digest), n => n.toString(16).padStart(2, '0')).join('');
        return { size: file.size, sha256 };
      })()`);
      if (saved.size <= 64 * 1024 * 1024 || saved.sha256 !== input.sha256) {
        throw new QAError('Committed streaming download differs from source');
      }
      return { ok: true, route, ...saved };
    }
    for (let i = 0; i < 80; i++) {
      const files = await readdir(downloads);
      if (files.length === 1 && !files[0].endsWith('.crdownload') && !files[0].startsWith('.')) {
        const path = join(downloads, files[0]);
        const hash = createHash('sha256');
        for await (const piece of createReadStream(path)) hash.update(piece);
        const sha256 = hash.digest('hex');
        if (sha256 !== input.sha256) throw new QAError('Saved file SHA-256 differs');
        return { ok: true, route, size: (await stat(path)).size, sha256, ...(shots.length ? { screenshots: shots } : {}) };
      }
      await sleep(80);
    }
    throw new QAError('No completed download in isolated directory');
  } finally {
    await send('Browser.close').catch(() => {});
    ws.close();
  }
}

async function run(options) {
  const root = await realpath(target);
  const created = await mkdir(work, { recursive: true });
  if (dirname(await realpath(work)) !== root) throw new QAError('Unexpected test directory');
  const directory = await mkdtemp(join(work, 'session-'));
  const marker = randomUUID();
  const markerPath = join(directory, '.session');
  await writeFile(markerPath, marker, { flag: 'wx' });
  const downloads = join(directory, 'downloads');
  const shots = [];
  await mkdir(downloads);
  const browser = spawn(chrome, [
    '--headless=new', '--no-first-run', '--no-default-browser-check', '--disable-background-networking',
    '--disable-component-update', '--disable-extensions', '--disable-default-apps', '--disable-sync',
    '--disable-features=WebRtcHideLocalIpsWithMdns', '--allow-loopback-in-peer-connection',
    '--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1',
    '--user-data-dir=' + join(directory, 'profile'), '--disk-cache-dir=' + join(directory, 'cache'),
    '--remote-debugging-port=0', 'about:blank',
  ], { windowsHide: true, stdio: ['ignore', 'ignore', 'pipe'] });
  const done = once(browser, 'exit');
  const timer = setTimeout(() => browser.kill(), options.streaming ? 135000 : 65000);
  try {
    return await inspect(browser, downloads, options, shots);
  } finally {
    clearTimeout(timer);
    if (browser.exitCode === null) {
      const kill = setTimeout(() => browser.kill(), 3000);
      await done;
      clearTimeout(kill);
    }
    if (dirname(resolve(directory)) !== resolve(work) || dirname(await realpath(directory)) !== await realpath(work) ||
        !basename(directory).startsWith('session-') || (await readFile(markerPath, 'utf8')) !== marker) {
      throw new QAError('Refusing to remove an unrecognized test profile');
    }
    await rm(directory, { recursive: true, maxRetries: 8, retryDelay: 250 });
    if (created && !shots.length) await rmdir(work).catch(error => { if (error.code !== 'ENOTEMPTY') throw error; });
  }
}

try {
  console.log(JSON.stringify(await run(await input())));
} catch (error) {
  console.log(JSON.stringify({ ok: false, error: error instanceof QAError ? error.message : (error.code || error.name) }));
  process.exitCode = 1;
}
