import { DurableObject } from 'cloudflare:workers';
import { Room, handle } from './room.mjs';
import page from './page.txt';
import css from './style.txt';
import client from './receiver.txt';
import codecs from './codec.txt';
import digest from './digest.txt';
import icon from './icon.txt';

const assets = new Map([
  ['/style.css', ['text/css', css]],
  ['/receiver.mjs', ['text/javascript', client]],
  ['/codec.mjs', ['text/javascript', codecs]],
  ['/digest.mjs', ['text/javascript', digest]],
  ['/icon.svg', ['image/svg+xml', icon]],
]);

export default {
  fetch(request, env) {
    return handle(request, env, page, assets);
  },
};

export class FerryRoom extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair('{"op":"ping"}', '{"op":"pong"}'));
    this.room = new Room(ctx, env);
  }
  fetch(request) { return this.room.fetch(request); }
  webSocketMessage(ws, data) { return this.room.message(ws, data); }
  webSocketClose(ws) { this.room.disconnect(ws); }
  webSocketError(ws) { this.room.disconnect(ws); }
  alarm() { return this.room.alarm(); }
}
