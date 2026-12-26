// D57 step 3: confirm ws-scrcpy-web sees the device at the relay tunnel endpoint.
// The app gets its device list over the WebSocket multiplexer: connect
//   <WS_URL>/?action=multiplex
// with the instance token and the signed-in session cookies, then create channel code
// `GTRC` (CreateChannel frame: type 4, channel id uint32 LE, 4 code bytes). The server
// answers on that channel with RawStringData frames (type 32) carrying JSON:
//   {"id":-1,"type":"devicelist","data":{"list":[{"udid":...},...]}}
// Uses the ws-scrcpy-web checkout's own `ws` package (WSSW_DIR).
//
// Env: WSSW_DIR, WS_URL (ws://127.0.0.1:8123 or wss://127.0.0.1:8444), ORIGIN,
//      COOKIE ("ws_scrcpy_token=...; wsscrcpy_sid=..."), DEVICE (serial), TIMEOUT_MS.
import { createRequire } from 'node:module';
import path from 'node:path';

const wsswDir = process.env.WSSW_DIR;
const require = createRequire(path.join(wsswDir, 'package.json'));
const WebSocket = require('ws');

const wsUrl = `${process.env.WS_URL}/?action=multiplex`;
const origin = process.env.ORIGIN;
const cookie = process.env.COOKIE;
const device = process.env.DEVICE;
const timeoutMs = Number(process.env.TIMEOUT_MS || 30000);

const ws = new WebSocket(wsUrl, {
    headers: { Cookie: cookie, Origin: origin },
    rejectUnauthorized: false,
});

let done = false;
let listed = [];
const finish = (ok, detail) => {
    if (done) return;
    done = true;
    console.log(`LDAH_SCRCPY_DEVLIST ${JSON.stringify({ ok, device, listed, detail })}`);
    try {
        ws.terminate();
    } catch {
        // already closed
    }
    process.exit(ok ? 0 : 1);
};

const timer = setTimeout(() => finish(false, 'timeout waiting for devicelist'), timeoutMs);

function parseFrame(buf) {
    if (!Buffer.isBuffer(buf) || buf.length < 5) return null;
    const type = buf.readUInt8(0);
    const channelId = buf.readUInt32LE(1);
    const data = buf.subarray(5);
    return { type, channelId, data };
}

ws.on('open', () => {
    // CreateChannel (4) on channel 1 with the 4-byte channel code GTRC.
    const frame = Buffer.alloc(9);
    frame.writeUInt8(4, 0);
    frame.writeUInt32LE(1, 1);
    frame.write('GTRC', 5, 'ascii');
    ws.send(frame, { binary: true });
    console.log('multiplex websocket open; GTRC channel requested');
});
ws.on('unexpected-response', (_req, res) => {
    clearTimeout(timer);
    finish(false, `websocket rejected: HTTP ${res.statusCode}`);
});
ws.on('error', (err) => {
    clearTimeout(timer);
    finish(false, `websocket error: ${err.message}`);
});
ws.on('message', (buf) => {
    const frame = parseFrame(buf);
    if (!frame) return;
    // RawStringData (32) or Data (64): the channel payload is JSON text.
    if (frame.type !== 32 && frame.type !== 64) return;
    let msg;
    try {
        msg = JSON.parse(frame.data.toString('utf8'));
    } catch {
        return;
    }
    if (msg.type === 'devicelist' && msg.data && Array.isArray(msg.data.list)) {
        listed = msg.data.list.map((d) => ({ udid: d.udid, state: d.state }));
        const hit = listed.find((d) => d.udid === device);
        if (hit) {
            clearTimeout(timer);
            finish(true, `devicelist has ${device} state=${hit.state}`);
            return;
        }
        console.log(`devicelist without ${device} yet: ${JSON.stringify(listed)}`);
    } else if (msg.type === 'device' && msg.data && msg.data.device && msg.data.device.udid === device) {
        clearTimeout(timer);
        listed = [{ udid: device, state: msg.data.device.state }];
        finish(true, `device event has ${device} state=${msg.data.device.state}`);
    }
});
ws.on('close', (code, reason) => {
    if (!done) {
        clearTimeout(timer);
        finish(false, `websocket closed code=${code} reason=${reason.toString()}`);
    }
});
