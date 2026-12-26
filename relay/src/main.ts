// LDAH relay (D55 Slice 8).
//
// - wss server with the relay's Ed25519 command signing key (generated per process).
// - Harness registers with device_id, asset tag, class and campaign.
// - Relay opens one local TCP listener per registered device on 127.0.0.1:<ephemeral>.
// - A TCP client on that listener becomes a tunnel: relay sends a signed tunnel.open
//   command; the harness dials 127.0.0.1:<device_port> on the device and pipes bytes
//   both ways as WebSocket binary frames until either side closes.
// - Relay-side tunnel log (adb_tunnel_opened / adb_tunnel_closed with session_id and
//   options_hash) is appended to the JSONL file passed with --log.
import * as crypto from "node:crypto";
import * as fs from "node:fs";
import * as https from "node:https";
import type { IncomingMessage, ServerResponse } from "node:http";
import * as net from "node:net";
import type { Duplex } from "node:stream";
import { canonical, type Json } from "./jcs";
import {
  buildEnvelope,
  commandMessage,
  spkiBase64,
  spkiSha256,
  tunnelOptionsHash,
} from "./protocol";
import { INPUT_FAMILY_WIRE, inputOptionsHash, validateInputCommand } from "./commands";
import { WsConnection } from "./ws";

interface Args {
  host: string;
  port: number;
  cert: string;
  key: string;
  log: string;
  keyId: string;
  devicePort: number;
  heartbeatTimeoutMs: number;
  operatorToken: string;
  commandTimeoutMs: number;
}

function parseArgs(argv: string[]): Args {
  const args: Args = {
    host: "127.0.0.1",
    port: 8443,
    cert: "",
    key: "",
    log: "relay-log.jsonl",
    keyId: "relay-1",
    devicePort: 5555,
    heartbeatTimeoutMs: 15_000,
    operatorToken: "",
    commandTimeoutMs: 15_000,
  };
  for (let i = 0; i < argv.length; i++) {
    const name = argv[i];
    const value = argv[i + 1];
    switch (name) {
      case "--host":
        args.host = value;
        i++;
        break;
      case "--port":
        args.port = Number(value);
        i++;
        break;
      case "--cert":
        args.cert = value;
        i++;
        break;
      case "--key":
        args.key = value;
        i++;
        break;
      case "--log":
        args.log = value;
        i++;
        break;
      case "--key-id":
        args.keyId = value;
        i++;
        break;
      case "--device-port":
        args.devicePort = Number(value);
        i++;
        break;
      case "--heartbeat-timeout-ms":
        args.heartbeatTimeoutMs = Number(value);
        i++;
        break;
      case "--operator-token":
        args.operatorToken = value;
        i++;
        break;
      case "--command-timeout-ms":
        args.commandTimeoutMs = Number(value);
        i++;
        break;
      default:
        throw new Error(`unknown argument: ${name}`);
    }
  }
  if (!args.cert || !args.key) throw new Error("--cert and --key are required");
  return args;
}

const args = parseArgs(process.argv.slice(2));
const certPem = fs.readFileSync(args.cert);
const keyPem = fs.readFileSync(args.key);
const relayKeyPair = crypto.generateKeyPairSync("ed25519");
const relayPublicKey = relayKeyPair.publicKey;
const relayPrivateKey = relayKeyPair.privateKey;

// Cert SPKI pin: the harness pins SHA-256 of the server certificate's SubjectPublicKeyInfo
// in its debug config (D55 B). The certificate itself is self-signed per CI run.
const certSpkiPin = spkiSha256(relayPublicKeyFromCert(certPem));

function relayPublicKeyFromCert(pem: Buffer): crypto.KeyObject {
  const x509 = new crypto.X509Certificate(pem);
  return x509.publicKey;
}

interface PendingOpen {
  sessionId: string;
  socket: net.Socket;
  buffered: Buffer[];
  bufferedBytes: number;
}

interface ActiveTunnel {
  sessionId: string;
  socket: net.Socket;
  optionsHash: string;
}

class Device {
  ws: WsConnection | null = null;
  listener: net.Server | null = null;
  lastSeen = Date.now();
  pending: PendingOpen | null = null;
  active: ActiveTunnel | null = null;

  constructor(
    readonly deviceId: string,
    readonly assetTag: string,
    readonly deviceClass: string,
    readonly campaignId: string,
  ) {}
}

const devices = new Map<string, Device>();

// D59: operator commands sent over the HTTPS API and still waiting for the harness result.
interface CommandResult {
  status: string;
  error_code: string | null;
  duration_ms: number | null;
  implementation: string | null;
}

interface PendingCommand {
  resolve: (result: CommandResult) => void;
  timer: NodeJS.Timeout;
}

const pendingCommands = new Map<string, PendingCommand>();

function logLine(line: string): void {
  console.log(line);
}

function logRow(row: Record<string, Json>): void {
  try {
    fs.appendFileSync(args.log, canonical(row) + "\n");
  } catch (e) {
    logLine(`RELAY_LOG_ERROR ${(e as Error).message}`);
  }
  logLine(`RELAY_LEDGER ${canonical(row)}`);
}

function nowIso(): string {
  return new Date().toISOString();
}

function sendJson(ws: WsConnection | null, value: Record<string, Json>): void {
  if (!ws || ws.isClosed) return;
  ws.sendText(canonical(value));
}

function sendCommand(
  device: Device,
  command: string,
  sessionId: string,
  params: Record<string, Json>,
  optionsHash: string,
): void {
  if (!device.ws) return;
  const envelope = buildEnvelope({
    command,
    commandFamily: "session",
    deviceId: device.deviceId,
    campaignId: device.campaignId,
    sessionId,
    params,
    optionsHash,
    signingKeyId: args.keyId,
  });
  device.ws.sendText(commandMessage(envelope, relayPrivateKey));
  logLine(`RELAY_COMMAND_SENT device_id=${device.deviceId} command=${command} session_id=${sessionId}`);
}

function closeTunnelRow(device: Device, sessionId: string, optionsHash: string, reason: string): void {
  logRow({
    event_type: "adb_tunnel_closed",
    device_id: device.deviceId,
    campaign_id: device.campaignId,
    session_id: sessionId,
    options_hash: optionsHash,
    reason,
    signing_key_id: args.keyId,
    timestamp: nowIso(),
  });
  logLine(`RELAY_TUNNEL_CLOSED device_id=${device.deviceId} session_id=${sessionId} reason=${reason}`);
}

function createTunnelListener(device: Device): void {
  const listener = net.createServer((socket) => onTcpClient(device, socket));
  listener.on("error", (e) => logLine(`RELAY_LISTENER_ERROR device_id=${device.deviceId} error=${e.message}`));
  listener.listen(0, "127.0.0.1", () => {
    const address = listener.address() as net.AddressInfo;
    device.listener = listener;
    logLine(`RELAY_TUNNEL_PORT device_id=${device.deviceId} port=${address.port}`);
  });
}

function onTcpClient(device: Device, socket: net.Socket): void {
  logLine(`RELAY_TCP_CLIENT device_id=${device.deviceId} remote=${socket.remoteAddress ?? "?"}:${socket.remotePort ?? 0}`);
  // D56 D: one concurrent tunnel per device. The second client is refused and the refusal
  // is a ledger row (relay log, command_rejected) as well as a log line.
  if (device.active || device.pending) {
    logLine(`RELAY_TUNNEL_BUSY device_id=${device.deviceId}`);
    logRow({
      event_type: "command_rejected",
      action: "relay.tunnel_open",
      command_family: "session",
      device_id: device.deviceId,
      campaign_id: device.campaignId,
      result: {
        status: "denied",
        error_code: "tunnel_already_open",
        summary: "a tunnel is already open or pending for this device",
      },
      signing_key_id: args.keyId,
      timestamp: nowIso(),
    });
    socket.destroy();
    return;
  }
  if (!device.ws || device.ws.isClosed) {
    logLine(`RELAY_TUNNEL_NO_CHANNEL device_id=${device.deviceId}`);
    socket.destroy();
    return;
  }
  const sessionId = crypto.randomUUID();
  const optionsHash = tunnelOptionsHash(args.devicePort);
  const pending: PendingOpen = { sessionId, socket, buffered: [], bufferedBytes: 0 };
  device.pending = pending;
  socket.setNoDelay(true);
  socket.on("data", (chunk: Buffer) => {
    if (device.active && device.active.sessionId === sessionId) {
      device.ws?.sendBinary(chunk);
    } else if (device.pending && device.pending.sessionId === sessionId) {
      // adb sends its banner request immediately; buffer until the harness confirms open.
      pending.buffered.push(chunk);
      pending.bufferedBytes += chunk.length;
      if (pending.bufferedBytes > 1024 * 1024) {
        logLine(`RELAY_TUNNEL_OVERFLOW device_id=${device.deviceId} session_id=${sessionId}`);
        socket.destroy();
      }
    }
  });
  socket.on("error", () => {
    // close handler does the cleanup
  });
  socket.on("close", () => onTcpClose(device, sessionId));

  logLine(`RELAY_TUNNEL_OPEN_SENT device_id=${device.deviceId} session_id=${sessionId}`);
  sendCommand(device, "tunnel.open", sessionId, { device_port: args.devicePort }, optionsHash);
}

function onTcpClose(device: Device, sessionId: string): void {
  const pending = device.pending;
  if (pending && pending.sessionId === sessionId) {
    device.pending = null;
    sendCommand(device, "tunnel.close", sessionId, { reason: "adb_disconnect_before_open" }, tunnelOptionsHash(args.devicePort));
    logLine(`RELAY_TUNNEL_CANCELLED device_id=${device.deviceId} session_id=${sessionId}`);
  }
  const active = device.active;
  if (active && active.sessionId === sessionId) {
    device.active = null;
    closeTunnelRow(device, sessionId, active.optionsHash, "adb_disconnect");
    sendCommand(device, "tunnel.close", sessionId, { reason: "adb_disconnect" }, active.optionsHash);
  }
}

function onDeviceText(device: Device, text: string): void {
  device.lastSeen = Date.now();
  let msg: Record<string, Json>;
  try {
    const parsed = JSON.parse(text) as Json;
    if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) throw new Error("not an object");
    msg = parsed as Record<string, Json>;
  } catch {
    logLine(`RELAY_BAD_MESSAGE device_id=${device.deviceId}`);
    return;
  }
  const type = msg["type"];
  if (type === "heartbeat") {
    sendJson(device.ws, { type: "heartbeat_ack" });
    return;
  }
  if (type === "command_result") {
    const commandId = typeof msg["command_id"] === "string" ? (msg["command_id"] as string) : "";
    const sessionId = typeof msg["session_id"] === "string" ? (msg["session_id"] as string) : "";
    const status = typeof msg["status"] === "string" ? (msg["status"] as string) : "";
    const errorCode = typeof msg["error_code"] === "string" ? (msg["error_code"] as string) : "";
    const durationMs = typeof msg["duration_ms"] === "number" ? (msg["duration_ms"] as number) : null;
    const implementation = typeof msg["implementation"] === "string" ? (msg["implementation"] as string) : null;
    logLine(
      `RELAY_COMMAND_RESULT device_id=${device.deviceId} command_id=${commandId} session_id=${sessionId} ` +
        `status=${status} error_code=${errorCode} duration_ms=${durationMs ?? ""} implementation=${implementation ?? ""}`,
    );
    const waiting = pendingCommands.get(commandId);
    if (waiting) {
      clearTimeout(waiting.timer);
      pendingCommands.delete(commandId);
      waiting.resolve({
        status,
        error_code: errorCode || null,
        duration_ms: durationMs,
        implementation,
      });
    }
    const pending = device.pending;
    if (pending && pending.sessionId === sessionId) {
      if (status === "ok") {
        device.pending = null;
        device.active = { sessionId, socket: pending.socket, optionsHash: tunnelOptionsHash(args.devicePort) };
        logRow({
          event_type: "adb_tunnel_opened",
          device_id: device.deviceId,
          campaign_id: device.campaignId,
          session_id: sessionId,
          options_hash: device.active.optionsHash,
          signing_key_id: args.keyId,
          timestamp: nowIso(),
        });
        logLine(`RELAY_TUNNEL_OPENED device_id=${device.deviceId} session_id=${sessionId}`);
        for (const chunk of pending.buffered) device.ws?.sendBinary(chunk);
        pending.buffered = [];
        pending.bufferedBytes = 0;
      } else {
        device.pending = null;
        pending.socket.destroy();
        logLine(
          `RELAY_TUNNEL_DENIED device_id=${device.deviceId} session_id=${sessionId} ` +
            `status=${status} error_code=${errorCode}`,
        );
      }
    }
    return;
  }
  if (type === "tunnel_closed") {
    const sessionId = typeof msg["session_id"] === "string" ? (msg["session_id"] as string) : "";
    const reason = typeof msg["reason"] === "string" ? (msg["reason"] as string) : "harness_closed";
    const active = device.active;
    if (active && active.sessionId === sessionId) {
      device.active = null;
      active.socket.destroy();
      closeTunnelRow(device, sessionId, active.optionsHash, reason);
    }
    return;
  }
  logLine(`RELAY_UNKNOWN_MESSAGE device_id=${device.deviceId} type=${String(type)}`);
}

function onDeviceBinary(device: Device, data: Buffer): void {
  device.lastSeen = Date.now();
  // Accept bytes while the tunnel is active; also while the open is pending (the harness
  // only sends binary frames after it dialled the device port and wrote the open row).
  const socket = device.active?.socket ?? device.pending?.socket;
  if (!socket || socket.destroyed) return;
  try {
    socket.write(data);
  } catch {
    socket.destroy();
  }
}

function registerDevice(
  ws: WsConnection,
  msg: Record<string, Json>,
  conn: { device: Device | null },
): void {
  const field = (k: string): string => (typeof msg[k] === "string" ? (msg[k] as string) : "");
  const deviceId = field("device_id");
  const assetTag = field("asset_tag");
  const deviceClass = field("device_class");
  const campaignId = field("campaign_id");
  if ((msg["protocol"] as number) !== 1) {
    sendJson(ws, { type: "register_rejected", error_code: "unsupported_protocol" });
    logLine(`RELAY_REGISTER_REJECTED error=unsupported_protocol device_id=${deviceId}`);
    ws.close(1002);
    return;
  }
  // D59: UNENROLLED is accepted so a device without a valid enrollment record still gets
  // operator commands, which the harness scope gate then denies and audits (scope_denied).
  if (
    !deviceId ||
    !assetTag ||
    !campaignId ||
    (deviceClass !== "LAB_INFRA" && deviceClass !== "TEST_TARGET" && deviceClass !== "UNENROLLED")
  ) {
    sendJson(ws, { type: "register_rejected", error_code: "invalid_register" });
    logLine(`RELAY_REGISTER_REJECTED error=invalid_register device_id=${deviceId}`);
    ws.close(1002);
    return;
  }
  const previous = devices.get(deviceId);
  if (previous) {
    // One channel per device: a new registration replaces the old channel.
    disconnectDevice(previous, "replaced_by_new_registration");
  }
  const device = new Device(deviceId, assetTag, deviceClass, campaignId);
  device.ws = ws;
  devices.set(deviceId, device);
  conn.device = device;
  logLine(
    `RELAY_DEVICE_REGISTERED device_id=${deviceId} asset_tag=${assetTag} device_class=${deviceClass} campaign_id=${campaignId}`,
  );
  sendJson(ws, { type: "registered", device_id: deviceId, campaign_id: campaignId, signing_key_id: args.keyId });
  createTunnelListener(device);
}

function disconnectDevice(device: Device, reason: string): void {
  if (devices.get(device.deviceId) === device) devices.delete(device.deviceId);
  device.listener?.close();
  device.listener = null;
  const pending = device.pending;
  if (pending) {
    device.pending = null;
    pending.socket.destroy();
  }
  const active = device.active;
  if (active) {
    device.active = null;
    active.socket.destroy();
    closeTunnelRow(device, active.sessionId, active.optionsHash, reason);
  }
  device.ws?.close(1000);
  device.ws = null;
  logLine(`RELAY_DEVICE_DISCONNECTED device_id=${device.deviceId} reason=${reason}`);
}

const server = https.createServer({ cert: certPem, key: keyPem });

// D59 A: operator API on the same HTTPS server and certificate.
// POST /v1/devices/{device_id}/commands  {"family":"input","action":"tap|swipe|key","args":{...}}
// CI authenticates with the static operator token (--operator-token); seat identity later.
function sendResponse(res: ServerResponse, status: number, body: Record<string, Json>): void {
  const text = canonical(body);
  res.writeHead(status, {
    "Content-Type": "application/json",
    "Content-Length": String(Buffer.byteLength(text, "utf8")),
  });
  res.end(text);
}

function operatorAuthorized(req: IncomingMessage): boolean {
  if (!args.operatorToken) return false;
  const header = req.headers["authorization"];
  if (typeof header !== "string" || !header.startsWith("Bearer ")) return false;
  const given = header.slice("Bearer ".length);
  const a = crypto.createHash("sha256").update(given, "utf8").digest();
  const b = crypto.createHash("sha256").update(args.operatorToken, "utf8").digest();
  return crypto.timingSafeEqual(a, b);
}

function readBody(req: IncomingMessage, limit = 65536): Promise<string> {
  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = [];
    let size = 0;
    req.on("data", (chunk: Buffer) => {
      size += chunk.length;
      if (size > limit) {
        reject(new Error("body_too_large"));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
    req.on("error", (e) => reject(e));
  });
}

async function handleOperatorRequest(req: IncomingMessage, res: ServerResponse): Promise<void> {
  const path = (req.url ?? "/").split("?")[0];
  const route = /^\/v1\/devices\/([^/]+)\/commands$/.exec(path);
  if (path.startsWith("/v1/")) {
    if (!operatorAuthorized(req)) {
      logLine(`RELAY_OPERATOR_AUTH_REJECTED path=${path}`);
      sendResponse(res, 401, { error: "unauthorized" });
      return;
    }
    if (!route) {
      sendResponse(res, 404, { error: "not_found" });
      return;
    }
    if (req.method !== "POST") {
      sendResponse(res, 405, { error: "method_not_allowed" });
      return;
    }
  } else {
    sendResponse(res, 404, { error: "not_found" });
    return;
  }

  let parsed: Json;
  try {
    const text = await readBody(req);
    parsed = JSON.parse(text) as Json;
  } catch (e) {
    sendResponse(res, 400, { error: "invalid_json", detail: (e as Error).message });
    return;
  }
  const validation = validateInputCommand(parsed);
  if (!validation.ok) {
    logLine(`RELAY_OPERATOR_COMMAND_REJECTED error=invalid_request`);
    sendResponse(res, 400, { error: "invalid_request", detail: validation.error });
    return;
  }
  const deviceId = decodeURIComponent(route[1]);
  const device = devices.get(deviceId);
  if (!device || !device.ws || device.ws.isClosed) {
    logLine(`RELAY_OPERATOR_COMMAND_REJECTED device_id=${deviceId} error=device_not_registered`);
    sendResponse(res, 409, { error: "device_not_registered" });
    return;
  }
  const commandId = crypto.randomUUID();
  const sessionId = crypto.randomUUID();
  const commandName = `input.${validation.action}`;
  const envelope = buildEnvelope({
    command: commandName,
    commandFamily: INPUT_FAMILY_WIRE,
    deviceId: device.deviceId,
    campaignId: device.campaignId,
    sessionId,
    params: validation.args,
    optionsHash: inputOptionsHash(validation.args),
    signingKeyId: args.keyId,
    commandId,
  });
  const result = new Promise<CommandResult>((resolve) => {
    const timer = setTimeout(() => {
      pendingCommands.delete(commandId);
      resolve({ status: "timeout", error_code: "result_timeout", duration_ms: null, implementation: null });
    }, args.commandTimeoutMs);
    pendingCommands.set(commandId, { resolve, timer });
  });
  device.ws.sendText(commandMessage(envelope, relayPrivateKey));
  logLine(
    `RELAY_OPERATOR_COMMAND device_id=${deviceId} command_id=${commandId} session_id=${sessionId} command=${commandName}`,
  );
  const outcome = await result;
  logLine(
    `RELAY_OPERATOR_RESULT device_id=${deviceId} command_id=${commandId} status=${outcome.status} ` +
      `error_code=${outcome.error_code ?? ""} duration_ms=${outcome.duration_ms ?? ""} ` +
      `implementation=${outcome.implementation ?? ""}`,
  );
  const statusCode = outcome.status === "timeout" ? 504 : 200;
  sendResponse(res, statusCode, {
    command_id: commandId,
    status: outcome.status,
    error_code: outcome.error_code,
    duration_ms: outcome.duration_ms,
    implementation: outcome.implementation,
  });
}
server.on("request", (req: IncomingMessage, res: ServerResponse) => {
  handleOperatorRequest(req, res).catch((e) => {
    logLine(`RELAY_OPERATOR_ERROR ${(e as Error).message}`);
    try {
      sendResponse(res, 500, { error: "internal_error" });
    } catch {
      // response already sent
    }
  });
});
server.on("upgrade", (req, socket: Duplex) => {
  const conn: { device: Device | null } = { device: null };
  let registered = false;
  const ws: WsConnection | null = WsConnection.accept(req, socket, {
    onText(text: string) {
      if (conn.device) {
        onDeviceText(conn.device, text);
        return;
      }
      let msg: Record<string, Json>;
      try {
        const parsed = JSON.parse(text) as Json;
        if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) throw new Error("not an object");
        msg = parsed as Record<string, Json>;
      } catch {
        logLine("RELAY_BAD_MESSAGE device_id=");
        return;
      }
      if (msg["type"] !== "register") {
        sendJson(ws, { type: "register_rejected", error_code: "register_required" });
        logLine("RELAY_REGISTER_REJECTED error=register_required");
        ws?.close(1002);
        return;
      }
      registerDevice(ws as WsConnection, msg, conn);
      registered = conn.device !== null;
    },
    onBinary(data: Buffer) {
      if (conn.device) onDeviceBinary(conn.device, data);
    },
    onClose() {
      const device = conn.device;
      if (device && device.ws === ws) {
        disconnectDevice(device, "channel_closed");
      } else if (!registered) {
        logLine("RELAY_DEVICE_DISCONNECTED device_id= reason=closed_before_register");
      }
    },
  });
  if (!ws) return;
  socket.on("error", () => {
    // close handler does the cleanup
  });
});
server.on("error", (e) => {
  logLine(`RELAY_SERVER_ERROR ${e.message}`);
  process.exitCode = 1;
});

const heartbeatTimer = setInterval(() => {
  const now = Date.now();
  for (const device of Array.from(devices.values())) {
    if (now - device.lastSeen > args.heartbeatTimeoutMs) {
      logLine(`RELAY_HEARTBEAT_TIMEOUT device_id=${device.deviceId}`);
      disconnectDevice(device, "heartbeat_timeout");
    }
  }
}, 1000);

let stopping = false;
function shutdown(signal: string): void {
  if (stopping) return;
  stopping = true;
  clearInterval(heartbeatTimer);
  logLine(`RELAY_STOPPING signal=${signal}`);
  for (const device of Array.from(devices.values())) {
    disconnectDevice(device, "relay_stopped");
  }
  server.close(() => {
    logLine("RELAY_STOPPED");
    process.exit(0);
  });
  setTimeout(() => {
    logLine("RELAY_STOPPED");
    process.exit(0);
  }, 1500).unref();
}
process.on("SIGTERM", () => shutdown("SIGTERM"));
process.on("SIGINT", () => shutdown("SIGINT"));

server.listen(args.port, args.host, () => {
  const address = server.address() as net.AddressInfo;
  logLine(`RELAY_SPKI_PIN ${certSpkiPin}`);
  logLine(`RELAY_PUBKEY ${spkiBase64(relayPublicKey)}`);
  logLine(`RELAY_READY host=${args.host} port=${address.port} key_id=${args.keyId} device_port=${args.devicePort}`);
});
