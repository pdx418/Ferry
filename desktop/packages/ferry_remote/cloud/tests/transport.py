"""IPv4-only HTTP/WebSocket transport for tests. Never bundled into the Worker."""
import asyncio
import base64
import itertools
import json
import sys

from aiohttp import web


def emit(message):
    sys.stdout.buffer.write(json.dumps(message, separators=(",", ":")).encode("ascii") + b"\n")
    sys.stdout.buffer.flush()


async def main():
    sockets = {}
    requests = {}
    serial = itertools.count(1)
    address = None

    async def dispatch(request):
        if request.host != address or request.method != "GET" or request.query_string:
            raise web.HTTPForbidden()
        ident = next(serial)
        if request.path == "/v1/ws":
            if request.headers.get("Origin") not in (None, "http://" + address):
                raise web.HTTPForbidden()
            socket = web.WebSocketResponse(compress=False, max_msg_size=1024 * 1024 + 128, timeout=1)
            await socket.prepare(request)
            sockets[ident] = socket
            emit({"op": "open", "id": ident})
            try:
                async for event in socket:
                    if event.type == web.WSMsgType.TEXT:
                        emit({"op": "text", "id": ident, "data": event.data})
                    elif event.type == web.WSMsgType.BINARY:
                        emit({"op": "binary", "id": ident, "data": base64.b64encode(event.data).decode("ascii")})
                    else:
                        break
            finally:
                sockets.pop(ident, None)
                emit({"op": "closed", "id": ident})
            return socket
        if len(request.raw_path) > 200 or not request.raw_path.startswith("/"):
            raise web.HTTPNotFound()
        requests[ident] = asyncio.get_running_loop().create_future()
        try:
            emit({"op": "http", "id": ident, "path": request.raw_path})
            reply = await asyncio.wait_for(requests[ident], 8)
            return web.Response(status=reply["status"], headers=reply["headers"], body=reply["body"].encode("utf-8"))
        finally:
            requests.pop(ident, None)

    app = web.Application()
    app.router.add_get("/{path:.*}", dispatch)
    runner = web.AppRunner(app, access_log=None, shutdown_timeout=1)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    port = runner.addresses[0][1]
    address = f"127.0.0.1:{port}"
    emit({"op": "ready", "port": port})
    try:
        while raw := await asyncio.to_thread(sys.stdin.buffer.readline):
            command = json.loads(raw)
            ident = command["id"]
            if ident in requests:
                requests[ident].set_result(command)
                continue
            socket = sockets.get(ident)
            if not socket or socket.closed:
                continue
            try:
                if command["op"] == "close":
                    await socket.close(code=command["code"])
                elif command["op"] == "text":
                    await socket.send_str(command["data"])
                else:
                    await socket.send_bytes(base64.b64decode(command["data"]))
            except (ConnectionError, RuntimeError):
                await socket.close()
    finally:
        await asyncio.gather(*(socket.close() for socket in list(sockets.values())), return_exceptions=True)
        await runner.cleanup()


if __name__ == "__main__":
    asyncio.run(main())
