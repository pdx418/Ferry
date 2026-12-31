// Evaluate the exact service entrypoint, including its text-module imports.
// Only runtime-provided bindings are substituted in this Node process.
import test from 'node:test';
import assert from 'node:assert/strict';
import { registerHooks } from 'node:module';
import { readFileSync } from 'node:fs';
import { DatabaseSync } from 'node:sqlite';
import { randomBytes } from 'node:crypto';

const file = path => readFileSync(new URL(path, import.meta.url), 'utf8');
const resources = new Map([
  ['./page.txt', 'page.html'], ['./style.txt', 'style.css'], ['./receiver.txt', 'receiver.mjs'],
  ['./digest.txt', 'digest.mjs'], ['./codec.txt', 'codec.mjs'], ['./icon.txt', '../../../app/assets/icon/ferry_icon.svg'],
]);

test('deployed entrypoint serves its actual HTML, asset modules and a health response from the room', async t => {
  const entry = new URL('./worker.mjs', import.meta.url);
  const hooks = registerHooks({
    resolve(specifier, context, next) {
      if (context.parentURL !== entry.href) return next(specifier, context);
      let js;
      if (specifier === 'cloudflare:workers') js = 'export class DurableObject {}';
      else if (resources.has(specifier)) js = 'export default ' + JSON.stringify(file(resources.get(specifier)));
      else return next(specifier, context);
      return { url: 'data:text/javascript;base64,' + Buffer.from(js).toString('base64'), shortCircuit: true };
    },
  });
  t.after(() => hooks.deregister());
  const { default: worker, FerryRoom } = await import(entry.href);
  const database = new DatabaseSync(':memory:');
  t.after(() => database.close());
  const env = {
    DOMAIN: 'ferry.example.org', OWNER: randomBytes(16).toString('base64url'),
    OWNER_HASH: randomBytes(32).toString('base64url'), INSTANCE: 'isolated',
  };
  globalThis.WebSocketRequestResponsePair = class {
    constructor(request, response) { this.request = request; this.response = response; }
  };
  t.after(() => { delete globalThis.WebSocketRequestResponsePair; });
  const ctx = {
    storage: { sql: { exec(sql, ...values) {
      const rows = database.prepare(sql).all(...values);
      return { toArray: () => rows };
    } } },
    getWebSockets: () => [],
    setWebSocketAutoResponse(pair) {
      assert.equal(pair.request, '{"op":"ping"}');
      assert.equal(pair.response, '{"op":"pong"}');
    },
  };
  const room = new FerryRoom(ctx, env);
  env.ROOM = { idFromName: name => name, get: name => {
    assert.equal(name, 'ferry.v1');
    return room;
  } };
  const get = path => worker.fetch(new Request('https://' + env.DOMAIN + path), env);
  const health = await (await get('/v1/health')).json();
  assert.deepEqual(health, { service: 'ferry', version: 1, instance: 'isolated' });
  const page = await (await get('/s/' + randomBytes(16).toString('base64url'))).text();
  assert.equal(page, file('page.html'));
  for (const [asset, type, original] of [
    ['/style.css', 'text/css', 'style.css'],
    ['/icon.svg', 'image/svg+xml', '../../../app/assets/icon/ferry_icon.svg'],
    ['/receiver.mjs', 'text/javascript', 'receiver.mjs'],
    ['/codec.mjs', 'text/javascript', 'codec.mjs'],
    ['/digest.mjs', 'text/javascript', 'digest.mjs'],
  ]) {
    const response = await get(asset);
    assert.equal(response.status, 200);
    assert.equal(response.headers.get('Content-Type'), type + '; charset=utf-8');
    assert.equal(await response.text(), file(original));
  }
  const client = await (await get('/receiver.mjs')).text();
  assert.ok(client.includes("'wss://'"));
  assert.ok(!client.includes("'ws://'"));
  assert.equal(client.includes(env.OWNER_HASH), false);
  assert.equal((await get('/tests/server.mjs')).status, 404);
});
