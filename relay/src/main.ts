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
import { execFile } from "node:child_process";
import * as crypto from "node:crypto";
import * as fs from "node:fs";
import * as https from "node:https";
import type { IncomingMessage, ServerResponse } from "node:http";
import * as net from "node:net";
import * as path from "node:path";
import type { Duplex } from "node:stream";
import { canonical, type Json } from "./jcs";
import {
  buildEnvelope,
  commandMessage,
  spkiBase64,
  spkiSha256,
  tunnelOptionsHash,
} from "./protocol";
import { inputOptionsHash, validateOperatorCommand } from "./commands";
import { CommandQueue, type QueuedCommand } from "./queue";
import { authenticateSeat, loadSeats, type SeatRecord } from "./seats";
import {
  approvalView,
  createApprovalRequest,
  decideApproval,
  issueReleaseCode,
  type ApprovalActor,
  type ApprovalRequest,
} from "./approvals";
import {
  parseDisplay,
  parseScrcpyPs,
  scrcpyOptionsHash,
  scrcpyParams,
  scrcpyStoppedParams,
  sessionOptionsHash,
  type ScrcpyObservation,
} from "./scrcpy";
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
  // D66: seat registry file (per-seat tokens replace the D59 static token).
  seats: string;
  // D66/D67: CI-only test hook routes (unapproved destructive envelope for the harness negative check).
  // Off unless the explicit --test-hooks flag is given; a production relay rejects the /_test/ routes
  // with 404 before authentication.
  testHooks: boolean;
  // D68 A: campaign ends_at (relay time, ISO-8601). 0 means no deadline.
  campaignEndsAt: number;
  commandTimeoutMs: number;
  // D61: ws-scrcpy-web origin for the controller embed and the frame-src CSP entry.
  wsswOrigin: string;
  // D61: ADB binary (ws-scrcpy-web's bundled adb) used to observe scrcpy-server on the device.
  adbBin: string;
  adbServerPort: number;
  // D70 A: APK storage (bounded size), relay public URL as seen by devices, install timeout.
  apkDir: string;
  apkMaxBytes: number;
  publicUrl: string;
  installTimeoutMs: number;
  // D70 B: offline command queue TTL.
  queueTtlMs: number;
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
    seats: "seats.json",
    testHooks: false,
    campaignEndsAt: 0,
    commandTimeoutMs: 15_000,
    wsswOrigin: "",
    adbBin: "",
    adbServerPort: 0,
    apkDir: "apks",
    apkMaxBytes: 64 * 1024 * 1024,
    publicUrl: "",
    installTimeoutMs: 90_000,
    queueTtlMs: 300_000,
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
      case "--seats":
        args.seats = value;
        i++;
        break;
      case "--test-hooks":
        // D67: plain boolean flag, no value. Never on unless this exact flag is passed.
        args.testHooks = true;
        break;
      case "--campaign-ends-at": {
        if (typeof value !== "string" || value.startsWith("--")) throw new Error("--campaign-ends-at needs an ISO-8601 date-time");
        const parsed = Date.parse(value);
        if (!Number.isFinite(parsed)) throw new Error(`--campaign-ends-at is not a date-time: ${value}`);
        args.campaignEndsAt = parsed;
        i++;
        break;
      }
      case "--command-timeout-ms":
        args.commandTimeoutMs = Number(value);
        i++;
        break;
      case "--wssw-origin":
        args.wsswOrigin = value;
        i++;
        break;
      case "--adb-bin":
        args.adbBin = value;
        i++;
        break;
      case "--adb-server-port":
        args.adbServerPort = Number(value);
        i++;
        break;
      case "--apk-dir":
        if (typeof value !== "string" || value.startsWith("--")) throw new Error("--apk-dir needs a directory path");
        args.apkDir = value;
        i++;
        break;
      case "--apk-max-bytes": {
        const n = Number(value);
        if (!Number.isInteger(n) || n <= 0) throw new Error("--apk-max-bytes must be a positive integer");
        args.apkMaxBytes = n;
        i++;
        break;
      }
      case "--public-url":
        if (typeof value !== "string" || !value.startsWith("https://")) throw new Error("--public-url must be an https:// URL");
        args.publicUrl = value;
        i++;
        break;
      case "--install-timeout-ms": {
        const n = Number(value);
        if (!Number.isFinite(n) || n <= 0) throw new Error("--install-timeout-ms must be a positive number of ms");
        args.installTimeoutMs = n;
        i++;
        break;
      }
      case "--queue-ttl-ms": {
        const n = Number(value);
        if (!Number.isFinite(n) || n <= 0) throw new Error("--queue-ttl-ms must be a positive number of ms");
        args.queueTtlMs = n;
        i++;
        break;
      }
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

interface ControllerSession {
  sessionId: string;
  startedAt: number;
}

class Device {
  ws: WsConnection | null = null;
  listener: net.Server | null = null;
  lastSeen = Date.now();
  pending: PendingOpen | null = null;
  active: ActiveTunnel | null = null;
  // D61: registry fields shown on the controller page.
  online = false;
  display: { w: number; h: number } | null = null;
  tunnelPort: number | null = null;
  session: ControllerSession | null = null;

  constructor(
    readonly deviceId: string,
    readonly assetTag: string,
    readonly deviceClass: string,
    readonly campaignId: string,
  ) {}
}

const devices = new Map<string, Device>();

// D66: seat registry (reloaded when the seat file's mtime changes, so revocation is immediate).
let seatsCache: { mtimeMs: number; seats: SeatRecord[] } = { mtimeMs: -1, seats: [] };
function currentSeats(): SeatRecord[] {
  try {
    const mtimeMs = fs.statSync(args.seats).mtimeMs;
    if (mtimeMs !== seatsCache.mtimeMs) {
      seatsCache = { mtimeMs, seats: loadSeats(args.seats) };
      logLine(`RELAY_SEATS_LOADED path=${args.seats} count=${seatsCache.seats.length}`);
    }
  } catch {
    if (seatsCache.mtimeMs !== -2) {
      seatsCache = { mtimeMs: -2, seats: [] };
      logLine(`RELAY_SEATS_MISSING path=${args.seats}`);
    }
  }
  return seatsCache.seats;
}

// D66: pending and closed approval requests (in memory; events are written to the relay log).
const approvalRequests = new Map<string, ApprovalRequest>();

// D70 A: uploaded APKs stored on disk (bounded size) with sha256 and a one-time download token.
interface ApkRecord {
  apk_id: string;
  device_id: string;
  sha256: string;
  size: number;
  download_token: string;
  uploaded_at: string;
  uploaded_by: string;
}
const apkStore = new Map<string, ApkRecord>();

// D70 B: per-device offline command queue and command status records (queued -> delivered -> result).
const commandQueue = new CommandQueue(args.queueTtlMs);
const flushingDevices = new Set<string>();

interface CommandStatusRecord {
  command_id: string;
  device_id: string;
  command: string;
  seat_id: string;
  operator_id: string;
  status: string;
  error_code: string | null;
  queued: boolean;
  queued_at: string | null;
  delivered_at: string | null;
  completed_at: string | null;
  expires_at: string | null;
  duration_ms: number | null;
  implementation: string | null;
}
const commandStatuses = new Map<string, CommandStatusRecord>();

function statusJson(rec: CommandStatusRecord): Record<string, Json> {
  return {
    command_id: rec.command_id,
    device_id: rec.device_id,
    command: rec.command,
    seat_id: rec.seat_id,
    operator_id: rec.operator_id,
    status: rec.status,
    error_code: rec.error_code,
    queued: rec.queued,
    queued_at: rec.queued_at,
    delivered_at: rec.delivered_at,
    completed_at: rec.completed_at,
    expires_at: rec.expires_at,
    duration_ms: rec.duration_ms,
    implementation: rec.implementation,
  };
}

function markDelivered(commandId: string, atMs = Date.now()): void {
  const rec = commandStatuses.get(commandId);
  if (!rec) return;
  rec.status = "delivered";
  rec.delivered_at = new Date(atMs).toISOString();
}

function markResult(commandId: string, outcome: CommandResult, queued: boolean): void {
  const rec = commandStatuses.get(commandId);
  if (!rec) return;
  rec.status = outcome.status;
  rec.error_code = outcome.error_code;
  rec.completed_at = nowIso();
  rec.duration_ms = outcome.duration_ms;
  rec.implementation = outcome.implementation;
  rec.queued = queued;
}

function timeoutForCommand(command: string): number {
  return command === "app.install" ? args.installTimeoutMs : args.commandTimeoutMs;
}

function timingSafeEqualStr(a: string, b: string): boolean {
  const da = crypto.createHash("sha256").update(a, "utf8").digest();
  const db = crypto.createHash("sha256").update(b, "utf8").digest();
  return crypto.timingSafeEqual(da, db);
}

// D59: operator commands sent over the HTTPS API and still waiting for the harness result.
interface CommandResult {
  status: string;
  error_code: string | null;
  duration_ms: number | null;
  implementation: string | null;
  // D63: command payload from the harness (state fields, app list); null for input commands.
  data: Json;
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

// D61: controller sessions and relay-observed scrcpy-server rows.
const SCRCPY_POLL_MS = 750;

interface ScrcpyWatch {
  timer: NodeJS.Timeout;
  sessionId: string;
  polling: boolean;
  polls: number;
  seen: ScrcpyObservation | null;
  lastError: string | null;
}

const scrcpyWatches = new Map<string, ScrcpyWatch>();

interface EnvelopeExtra {
  commandId?: string;
  operatorId?: string | null;
  seatId?: string | null;
  approvalRefs?: string[];
}

function sendSignedCommand(
  device: Device,
  command: string,
  family: string,
  sessionId: string,
  params: Record<string, Json>,
  optionsHash: string,
  extra: EnvelopeExtra = {},
): string {
  if (!device.ws || device.ws.isClosed) return "";
  const commandId = extra.commandId ?? crypto.randomUUID();
  const envelope = buildEnvelope({
    command,
    commandFamily: family,
    deviceId: device.deviceId,
    campaignId: device.campaignId,
    sessionId,
    params,
    optionsHash,
    signingKeyId: args.keyId,
    commandId,
    operatorId: extra.operatorId ?? null,
    seatId: extra.seatId ?? null,
    approvalRefs: extra.approvalRefs ?? [],
  });
  device.ws.sendText(commandMessage(envelope, relayPrivateKey));
  logLine(
    `RELAY_COMMAND_SENT device_id=${device.deviceId} command=${command} session_id=${sessionId} command_id=${commandId}`,
  );
  return commandId;
}

function waitForResult(commandId: string, timeoutMs: number = args.commandTimeoutMs): Promise<CommandResult> {
  return new Promise<CommandResult>((resolve) => {
    const timer = setTimeout(() => {
      pendingCommands.delete(commandId);
      resolve({ status: "timeout", error_code: "result_timeout", duration_ms: null, implementation: null, data: null });
    }, timeoutMs);
    pendingCommands.set(commandId, { resolve, timer });
  });
}

function sendScrcpyStopped(device: Device, sessionId: string, seen: ScrcpyObservation, reason: string): void {
  const optionsHash = scrcpyOptionsHash(seen.args, seen.version);
  sendSignedCommand(device, "scrcpy.server.stopped", "screen", sessionId, scrcpyStoppedParams(seen, reason), optionsHash);
  logRow({
    event_type: "scrcpy_server_stopped",
    action: "scrcpy.server.stop",
    device_id: device.deviceId,
    campaign_id: device.campaignId,
    session_id: sessionId,
    options_hash: optionsHash,
    reason,
    initiator: "controller",
    indicator_location: "controller",
    signing_key_id: args.keyId,
    after_state: {
      pid: Number(seen.pid),
      user: seen.user ?? "",
      comm: seen.comm ?? "",
      scrcpy_server_version: seen.version,
      source: "relay_adb",
    },
    timestamp: nowIso(),
  });
  logLine(`RELAY_SCRCPY_SERVER_STOPPED device_id=${device.deviceId} session_id=${sessionId} reason=${reason}`);
}

function pollScrcpy(device: Device, watch: ScrcpyWatch, serial: string): void {
  if (watch.polling) return;
  watch.polling = true;
  const env = { ...process.env };
  if (args.adbServerPort > 0) env["ANDROID_ADB_SERVER_PORT"] = String(args.adbServerPort);
  execFile(
    args.adbBin,
    ["-s", serial, "shell", "ps -A -o USER,PID,NAME,ARGS"],
    { env, timeout: 5000 },
    (error, stdout) => {
      watch.polling = false;
      watch.polls += 1;
      if (scrcpyWatches.get(device.deviceId) !== watch) return;
      if (error) {
        const message = error.message.replace(/\s+/g, " ").slice(0, 160);
        if (watch.lastError !== message) {
          watch.lastError = message;
          logLine(`RELAY_SCRCPY_POLL_ERROR device_id=${device.deviceId} error=${message}`);
        }
        return;
      }
      const observation = parseScrcpyPs(String(stdout));
      if (observation && !watch.seen) {
        watch.seen = observation;
        const optionsHash = scrcpyOptionsHash(observation.args, observation.version);
        sendSignedCommand(
          device,
          "scrcpy.server.started",
          "screen",
          watch.sessionId,
          scrcpyParams(observation),
          optionsHash,
        );
        logRow({
          event_type: "scrcpy_server_started",
          action: "scrcpy.server.start",
          device_id: device.deviceId,
          campaign_id: device.campaignId,
          session_id: watch.sessionId,
          options_hash: optionsHash,
          initiator: "controller",
          indicator_location: "controller",
          signing_key_id: args.keyId,
          after_state: {
            pid: Number(observation.pid),
            user: observation.user ?? "",
            comm: observation.comm ?? "",
            scrcpy_server_version: observation.version,
            source: "relay_adb",
          },
          timestamp: nowIso(),
        });
        logLine(
          `RELAY_SCRCPY_SERVER_STARTED device_id=${device.deviceId} session_id=${watch.sessionId} ` +
            `pid=${observation.pid} user=${observation.user ?? ""} version=${observation.version}`,
        );
      } else if (!observation && watch.seen) {
        const seen = watch.seen;
        watch.seen = null;
        sendScrcpyStopped(device, watch.sessionId, seen, "process_gone");
      }
    },
  );
}

function startScrcpyWatch(device: Device, sessionId: string): void {
  stopScrcpyWatch(device, "session_ended");
  if (!args.adbBin) {
    logLine(`RELAY_SCRCPY_POLL_SKIPPED device_id=${device.deviceId} reason=no_adb_bin`);
    return;
  }
  if (!device.tunnelPort) {
    logLine(`RELAY_SCRCPY_POLL_SKIPPED device_id=${device.deviceId} reason=no_tunnel_port`);
    return;
  }
  const serial = `127.0.0.1:${device.tunnelPort}`;
  const watch: ScrcpyWatch = {
    sessionId,
    polling: false,
    polls: 0,
    seen: null,
    lastError: null,
    timer: setInterval(() => pollScrcpy(device, watch, serial), SCRCPY_POLL_MS),
  };
  scrcpyWatches.set(device.deviceId, watch);
  logLine(`RELAY_SCRCPY_POLL_START device_id=${device.deviceId} session_id=${sessionId} serial=${serial}`);
}

function stopScrcpyWatch(device: Device, reason: string): void {
  const watch = scrcpyWatches.get(device.deviceId);
  if (!watch) return;
  scrcpyWatches.delete(device.deviceId);
  clearInterval(watch.timer);
  const hadSeen = watch.seen !== null;
  if (watch.seen) {
    const seen = watch.seen;
    watch.seen = null;
    sendScrcpyStopped(device, watch.sessionId, seen, reason);
  }
  logLine(
    `RELAY_SCRCPY_POLL_STOP device_id=${device.deviceId} session_id=${watch.sessionId} ` +
      `polls=${watch.polls} scrcpy_seen=${hadSeen ? "yes" : "no"} reason=${reason}`,
  );
}

function closeSessionRelay(device: Device, reason: string): void {
  const session = device.session;
  if (!session) return;
  device.session = null;
  stopScrcpyWatch(device, "session_ended");
  logRow({
    event_type: "session_ended",
    action: "session.end",
    device_id: device.deviceId,
    campaign_id: device.campaignId,
    session_id: session.sessionId,
    session_type: "mirror",
    initiator: "controller",
    indicator_location: "controller",
    reason,
    duration_ms: Date.now() - session.startedAt,
    signing_key_id: args.keyId,
    timestamp: nowIso(),
  });
  logLine(`RELAY_SESSION_ENDED device_id=${device.deviceId} session_id=${session.sessionId} reason=${reason}`);
}

/**
 * D62: the device (or its tunnel) is gone while a controller session is open. The relay
 * signs `session.end` with reason `device_disconnected` so the harness writes the
 * `session_ended` row, then closes the session and the scrcpy watch on the relay side.
 */
function endSessionOnDisconnect(device: Device): void {
  const session = device.session;
  if (!session) return;
  const params: Record<string, Json> = { reason: "device_disconnected" };
  const commandId = sendSignedCommand(
    device,
    "session.end",
    "session",
    session.sessionId,
    params,
    sessionOptionsHash(params),
  );
  if (commandId) {
    logLine(
      `RELAY_SESSION_DISCONNECT_END device_id=${device.deviceId} session_id=${session.sessionId} command_id=${commandId}`,
    );
  }
  closeSessionRelay(device, "device_disconnected");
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
    device.tunnelPort = address.port;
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
    // D62: a dropped tunnel ends an open controller session (harness writes session_ended).
    if (device.session) endSessionOnDisconnect(device);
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
    const data = msg["data"] !== undefined && msg["data"] !== null ? msg["data"] : null;
    const dataSize = data !== null && typeof data === "object" ? Object.keys(data as Record<string, Json>).length : 0;
    logLine(
      `RELAY_COMMAND_RESULT device_id=${device.deviceId} command_id=${commandId} session_id=${sessionId} ` +
        `status=${status} error_code=${errorCode} duration_ms=${durationMs ?? ""} implementation=${implementation ?? ""} ` +
        `data_fields=${dataSize}`,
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
        data,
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
      if (device.session) endSessionOnDisconnect(device);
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
  const display = parseDisplay(msg["display"]);
  const previous = devices.get(deviceId);
  if (previous) {
    // One channel per device: a new registration replaces the old channel.
    disconnectDevice(previous, "replaced_by_new_registration");
  }
  const device = new Device(deviceId, assetTag, deviceClass, campaignId);
  device.ws = ws;
  device.online = true;
  device.display = display;
  devices.set(deviceId, device);
  conn.device = device;
  logLine(
    `RELAY_DEVICE_REGISTERED device_id=${deviceId} asset_tag=${assetTag} device_class=${deviceClass} ` +
      `campaign_id=${campaignId} display=${display ? `${display.w}x${display.h}` : "none"}`,
  );
  sendJson(ws, {
    type: "registered",
    device_id: deviceId,
    campaign_id: campaignId,
    signing_key_id: args.keyId,
    // D68 A: campaign ends_at in relay time; the harness blocks capture families at this deadline.
    campaign_ends_at: args.campaignEndsAt > 0 ? new Date(args.campaignEndsAt).toISOString() : null,
  });
  createTunnelListener(device);
  // D68 A: a device that registers after the campaign deadline ends immediately (D69).
  if (args.campaignEndsAt > 0 && Date.now() >= args.campaignEndsAt) {
    endCampaignForDevice(device);
  }
  // D70 B: queued commands are replayed on reconnect, in order.
  void flushDeviceQueue(device);
}

function disconnectDevice(device: Device, reason: string): void {
  // D61: keep the registry record so the controller list shows the device offline with last-seen.
  device.listener?.close();
  device.listener = null;
  device.tunnelPort = null;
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
  if (device.session) endSessionOnDisconnect(device);
  else stopScrcpyWatch(device, "device_disconnected");
  device.ws?.close(1000);
  device.ws = null;
  device.online = false;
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

/** D66 A: per-seat bearer token (replaces the D59 static operator token). */
function authenticateRequest(req: IncomingMessage): SeatRecord | null {
  const header = req.headers["authorization"];
  if (typeof header !== "string" || !header.startsWith("Bearer ")) return null;
  const token = header.slice("Bearer ".length).trim();
  const result = authenticateSeat(currentSeats(), token);
  if (!result.ok) {
    logLine(`RELAY_SEAT_AUTH_REJECTED reason=${result.reason}`);
    return null;
  }
  return result.seat;
}

function readBodyBuffer(req: IncomingMessage, limit = 65536): Promise<Buffer> {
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
    req.on("end", () => resolve(Buffer.concat(chunks)));
    req.on("error", (e) => reject(e));
  });
}

async function readBody(req: IncomingMessage, limit = 65536): Promise<string> {
  const buf = await readBodyBuffer(req, limit);
  return buf.toString("utf8");
}

const WEB_DIR = path.join(__dirname, "..", "web");

function sendStatic(
  res: ServerResponse,
  file: string,
  type: string,
  headers: Record<string, string> = {},
): void {
  try {
    const body = fs.readFileSync(path.join(WEB_DIR, file));
    res.writeHead(200, {
      "Content-Type": type,
      "Content-Length": String(body.length),
      "Cache-Control": "no-store",
      "X-Content-Type-Options": "nosniff",
      ...headers,
    });
    res.end(body);
  } catch (e) {
    logLine(`RELAY_WEB_ERROR file=${file} error=${(e as Error).message}`);
    res.writeHead(404, { "Content-Type": "text/plain" });
    res.end("not found");
  }
}

/** D61 CSP of the controller page: same-origin script/style, stream iframe from ws-scrcpy-web, never framed. */
function controllerCsp(): string {
  const frameSrc = args.wsswOrigin ? `'self' ${args.wsswOrigin}` : "'self'";
  return (
    `default-src 'self'; script-src 'self'; style-src 'self'; frame-src ${frameSrc}; ` +
    "frame-ancestors 'none'; base-uri 'none'; form-action 'none'"
  );
}

/** D61: device list from the relay registry. */
function deviceList(): Json[] {
  const out: Json[] = [];
  for (const d of devices.values()) {
    out.push({
      device_id: d.deviceId,
      asset_tag: d.assetTag,
      device_class: d.deviceClass,
      campaign_id: d.campaignId,
      online: d.online && !!d.ws && !d.ws.isClosed,
      last_seen: new Date(d.lastSeen).toISOString(),
      tunnel_state: d.active ? "active" : d.pending ? "opening" : "idle",
      tunnel_endpoint: d.tunnelPort ? `127.0.0.1:${d.tunnelPort}` : null,
      display: d.display ? { w: d.display.w, h: d.display.h } : null,
      session: d.session
        ? { session_id: d.session.sessionId, started_at: new Date(d.session.startedAt).toISOString() }
        : null,
    });
  }
  out.sort((a, b) =>
    String((a as Record<string, Json>)["device_id"]).localeCompare(String((b as Record<string, Json>)["device_id"])),
  );
  return out;
}

/** D61: opening a stream = session_start (controller-initiated; the harness writes the session rows). */
async function startSession(res: ServerResponse, deviceId: string): Promise<void> {
  const device = devices.get(deviceId);
  if (!device || !device.ws || device.ws.isClosed) {
    logLine(`RELAY_SESSION_REJECTED device_id=${deviceId} error=device_not_registered`);
    sendResponse(res, 409, { error: "device_not_registered" });
    return;
  }
  if (!device.active) {
    logLine(`RELAY_SESSION_REJECTED device_id=${deviceId} error=tunnel_not_open`);
    sendResponse(res, 409, { error: "tunnel_not_open" });
    return;
  }
  if (device.session) {
    sendResponse(res, 409, { error: "session_already_open", session_id: device.session.sessionId });
    return;
  }
  const sessionId = crypto.randomUUID();
  const params: Record<string, Json> = {};
  const commandId = sendSignedCommand(device, "session.start", "session", sessionId, params, sessionOptionsHash(params));
  if (!commandId) {
    sendResponse(res, 409, { error: "device_not_registered" });
    return;
  }
  const outcome = await waitForResult(commandId);
  if (outcome.status !== "ok") {
    logLine(
      `RELAY_SESSION_REJECTED device_id=${deviceId} session_id=${sessionId} status=${outcome.status} ` +
        `error_code=${outcome.error_code ?? ""}`,
    );
    sendResponse(res, 403, {
      error: "session_denied",
      error_code: outcome.error_code ?? outcome.status,
      session_id: sessionId,
    });
    return;
  }
  device.session = { sessionId, startedAt: Date.now() };
  logRow({
    event_type: "session_started",
    action: "session.start",
    device_id: device.deviceId,
    campaign_id: device.campaignId,
    session_id: sessionId,
    session_type: "mirror",
    initiator: "controller",
    indicator_location: "controller",
    signing_key_id: args.keyId,
    timestamp: nowIso(),
  });
  logLine(`RELAY_SESSION_STARTED device_id=${deviceId} session_id=${sessionId}`);
  startScrcpyWatch(device, sessionId);
  const endpoint = device.tunnelPort ? `127.0.0.1:${device.tunnelPort}` : null;
  const embedBase = args.wsswOrigin ? args.wsswOrigin.replace(/\/+$/, "") : "";
  const wsScrcpyUrl =
    embedBase && endpoint
      ? `${embedBase}/embed.html?device=${encodeURIComponent(endpoint)}` +
        "&codec=h264&audio=false&keyboard=false&maxSize=1024&secure=true"
      : null;
  sendResponse(res, 200, {
    session_id: sessionId,
    device_id: device.deviceId,
    asset_tag: device.assetTag,
    display: device.display ? { w: device.display.w, h: device.display.h } : null,
    tunnel_endpoint: endpoint,
    ws_scrcpy_url: wsScrcpyUrl,
  });
}

/** D61: closing the stream = session_end. */
async function endSession(res: ServerResponse, deviceId: string, sessionId: string): Promise<void> {
  const device = devices.get(deviceId);
  const session = device?.session;
  if (!device || !session || session.sessionId !== sessionId) {
    sendResponse(res, 404, { error: "session_not_found" });
    return;
  }
  const params: Record<string, Json> = { reason: "controller_closed" };
  let outcome: CommandResult = { status: "ok", error_code: null, duration_ms: null, implementation: null, data: null };
  const commandId = sendSignedCommand(device, "session.end", "session", sessionId, params, sessionOptionsHash(params));
  if (commandId) outcome = await waitForResult(commandId);
  const durationMs = Date.now() - session.startedAt;
  if (outcome.status !== "ok") {
    logLine(
      `RELAY_SESSION_END_FAILED device_id=${deviceId} session_id=${sessionId} status=${outcome.status} ` +
        `error_code=${outcome.error_code ?? ""}`,
    );
  }
  device.session = null;
  stopScrcpyWatch(device, "session_ended");
  logRow({
    event_type: "session_ended",
    action: "session.end",
    device_id: device.deviceId,
    campaign_id: device.campaignId,
    session_id: sessionId,
    session_type: "mirror",
    initiator: "controller",
    indicator_location: "controller",
    reason: "controller_closed",
    duration_ms: durationMs,
    signing_key_id: args.keyId,
    timestamp: nowIso(),
  });
  logLine(`RELAY_SESSION_ENDED device_id=${deviceId} session_id=${sessionId} reason=controller_closed duration_ms=${durationMs}`);
  sendResponse(res, outcome.status === "ok" ? 200 : 502, {
    session_id: sessionId,
    status: outcome.status,
    error_code: outcome.error_code,
    duration_ms: durationMs,
  });
}

/**
 * D68 B: controller "Request release" opens an approval request (two approvers, same D66 flow).
 * The action is `release_requested` (approval.schema.json). Nothing is sent to the device yet.
 */
async function openReleaseApprovalRequest(device: Device, seat: SeatRecord, res: ServerResponse): Promise<void> {
  const request = createApprovalRequest({
    device_id: device.deviceId,
    campaign_id: device.campaignId,
    command: "release",
    package: "",
    actor: { seat_id: seat.seat_id, operator_id: seat.operator_id, role: seat.role },
    command_id: crypto.randomUUID(),
  });
  request.requested_by_name = seat.display_name;
  approvalRequests.set(request.approval_id, request);
  const params: Record<string, Json> = {
    approval_id: request.approval_id,
    action: request.action,
    requested_by: request.requested_by,
    command: request.command,
  };
  const sessionId = device.session ? device.session.sessionId : crypto.randomUUID();
  const approvalCommandId = sendSignedCommand(
    device,
    "approval.requested",
    "approval",
    sessionId,
    params,
    sessionOptionsHash(params),
    { operatorId: seat.operator_id, seatId: seat.seat_id },
  );
  if (approvalCommandId) await waitForResult(approvalCommandId);
  logRow({
    event_type: "approval_requested",
    action: request.action,
    device_id: device.deviceId,
    campaign_id: device.campaignId,
    approval_id: request.approval_id,
    requested_by: request.requested_by,
    seat_id: seat.seat_id,
    approval_refs: [request.approval_id],
    signing_key_id: args.keyId,
    timestamp: nowIso(),
  });
  logLine(
    `RELAY_RELEASE_REQUESTED approval_id=${request.approval_id} device_id=${device.deviceId} ` +
      `action=${request.action} requested_by=${request.requested_by}`,
  );
  sendResponse(res, 202, {
    status: "pending",
    approval_id: request.approval_id,
    action: request.action,
    command: request.command,
    device_id: device.deviceId,
    requested_by: request.requested_by,
    required_approvals: 2,
    expires_at: request.expires_at,
  });
}

/** D66 B: a destructive command opens an approval request; it is not sent to the device yet. */
async function openApprovalRequest(
  device: Device,
  seat: SeatRecord,
  plan: { command: string; wireFamily?: string; args: { [key: string]: Json }; destructive?: string },
  res: ServerResponse,
): Promise<void> {
  const pkg = String(plan.args["package"] ?? "");
  const request = createApprovalRequest({
    device_id: device.deviceId,
    campaign_id: device.campaignId,
    command: plan.command,
    package: pkg,
    // D71: the approved command's family and params (persistence.disarm has no package).
    command_family: plan.wireFamily ?? "app_management",
    params: plan.args,
    actor: { seat_id: seat.seat_id, operator_id: seat.operator_id, role: seat.role },
    command_id: crypto.randomUUID(),
  });
  request.requested_by_name = seat.display_name;
  approvalRequests.set(request.approval_id, request);
  const params: Record<string, Json> = {
    approval_id: request.approval_id,
    action: request.action,
    requested_by: request.requested_by,
    command: request.command,
    package: pkg,
  };
  const sessionId = device.session ? device.session.sessionId : crypto.randomUUID();
  const approvalCommandId = sendSignedCommand(
    device,
    "approval.requested",
    "approval",
    sessionId,
    params,
    sessionOptionsHash(params),
    { operatorId: seat.operator_id, seatId: seat.seat_id },
  );
  if (approvalCommandId) await waitForResult(approvalCommandId);
  logRow({
    event_type: "approval_requested",
    action: request.action,
    device_id: device.deviceId,
    campaign_id: device.campaignId,
    approval_id: request.approval_id,
    requested_by: request.requested_by,
    seat_id: seat.seat_id,
    package: pkg,
    approval_refs: [request.approval_id],
    signing_key_id: args.keyId,
    timestamp: nowIso(),
  });
  logLine(
    `RELAY_APPROVAL_REQUESTED approval_id=${request.approval_id} device_id=${device.deviceId} ` +
      `action=${request.action} requested_by=${request.requested_by} package=${pkg}`,
  );
  sendResponse(res, 202, {
    status: "pending",
    approval_id: request.approval_id,
    action: request.action,
    command: request.command,
    package: pkg,
    device_id: device.deviceId,
    requested_by: request.requested_by,
    required_approvals: 2,
    expires_at: request.expires_at,
  });
}

/** D70 B: append one command to the per-device offline queue and record its queued status. */
function enqueueCommand(
  device: Device,
  seat: SeatRecord,
  command: string,
  wireFamily: string,
  params: { [key: string]: Json },
  commandId: string,
  sessionId: string,
): QueuedCommand {
  const now = Date.now();
  const entry = commandQueue.enqueue(
    {
      command_id: commandId,
      device_id: device.deviceId,
      campaign_id: device.campaignId,
      command,
      wire_family: wireFamily,
      params,
      options_hash: inputOptionsHash(params),
      seat_id: seat.seat_id,
      operator_id: seat.operator_id,
      session_id: sessionId,
    },
    now,
  );
  const position = commandQueue.position(device.deviceId, commandId);
  commandStatuses.set(commandId, {
    command_id: commandId,
    device_id: device.deviceId,
    command,
    seat_id: seat.seat_id,
    operator_id: seat.operator_id,
    status: "queued",
    error_code: null,
    queued: true,
    queued_at: new Date(entry.enqueued_at).toISOString(),
    delivered_at: null,
    completed_at: null,
    expires_at: new Date(entry.expires_at).toISOString(),
    duration_ms: null,
    implementation: null,
  });
  logRow({
    event_type: "command_queued",
    device_id: device.deviceId,
    campaign_id: device.campaignId,
    command_id: commandId,
    command,
    queue_position: position,
    seat_id: seat.seat_id,
    operator_id: seat.operator_id,
    queued_at: new Date(entry.enqueued_at).toISOString(),
    expires_at: new Date(entry.expires_at).toISOString(),
    signing_key_id: args.keyId,
    timestamp: nowIso(),
  });
  logLine(
    `RELAY_COMMAND_QUEUED device_id=${device.deviceId} command_id=${commandId} command=${command} ` +
      `position=${position} expires_at=${new Date(entry.expires_at).toISOString()} seat=${seat.seat_id} operator=${seat.operator_id}`,
  );
  return entry;
}

function queuedResponse(entry: QueuedCommand): Record<string, Json> {
  const position = commandQueue.position(entry.device_id, entry.command_id);
  return {
    status: "queued",
    queued: true,
    command_id: entry.command_id,
    device_id: entry.device_id,
    command: entry.command,
    queue_position: position > 0 ? position : null,
    queued_at: new Date(entry.enqueued_at).toISOString(),
    expires_at: new Date(entry.expires_at).toISOString(),
  };
}

/** D70 B: a queued command that outlived the TTL is audited as expired (relay log row + line). */
function expireCommand(entry: QueuedCommand): void {
  const at = Date.now();
  const rec = commandStatuses.get(entry.command_id);
  if (rec) {
    rec.status = "expired";
    rec.error_code = "queue_ttl_expired";
    rec.completed_at = new Date(at).toISOString();
  }
  logRow({
    event_type: "command_expired",
    device_id: entry.device_id,
    campaign_id: entry.campaign_id,
    command_id: entry.command_id,
    command: entry.command,
    reason: "ttl_expired",
    ttl_ms: args.queueTtlMs,
    queued_at: new Date(entry.enqueued_at).toISOString(),
    expired_at: new Date(at).toISOString(),
    signing_key_id: args.keyId,
    timestamp: nowIso(),
  });
  logLine(
    `RELAY_COMMAND_EXPIRED device_id=${entry.device_id} command_id=${entry.command_id} ` +
      `command=${entry.command} reason=ttl_expired ttl_ms=${args.queueTtlMs}`,
  );
}

/** D70 B: flush the device queue in order on reconnect (queued -> delivered -> result). */
async function flushDeviceQueue(device: Device): Promise<void> {
  if (flushingDevices.has(device.deviceId)) return;
  if (commandQueue.pendingCount(device.deviceId) === 0) return;
  flushingDevices.add(device.deviceId);
  try {
    logLine(
      `RELAY_QUEUE_REPLAY device_id=${device.deviceId} pending=${commandQueue.pendingCount(device.deviceId)}`,
    );
    while (device.ws && !device.ws.isClosed) {
      const { entry, expired } = commandQueue.peek(device.deviceId, Date.now());
      for (const old of expired) expireCommand(old);
      if (!entry) break;
      const taken = commandQueue.take(device.deviceId, entry.command_id);
      if (!taken) continue;
      taken.status = "delivered";
      taken.delivered_at = Date.now();
      markDelivered(taken.command_id, taken.delivered_at);
      logRow({
        event_type: "command_delivered",
        device_id: taken.device_id,
        campaign_id: taken.campaign_id,
        command_id: taken.command_id,
        command: taken.command,
        queued: true,
        seat_id: taken.seat_id,
        operator_id: taken.operator_id,
        delivered_at: new Date(taken.delivered_at).toISOString(),
        signing_key_id: args.keyId,
        timestamp: nowIso(),
      });
      logLine(
        `RELAY_COMMAND_DELIVERED device_id=${taken.device_id} command_id=${taken.command_id} ` +
          `command=${taken.command} queued=true`,
      );
      const envelope = buildEnvelope({
        command: taken.command,
        commandFamily: taken.wire_family,
        deviceId: device.deviceId,
        campaignId: device.campaignId,
        sessionId: taken.session_id,
        params: taken.params,
        optionsHash: taken.options_hash,
        signingKeyId: args.keyId,
        commandId: taken.command_id,
        operatorId: taken.operator_id,
        seatId: taken.seat_id,
      });
      const pending = waitForResult(taken.command_id, timeoutForCommand(taken.command));
      device.ws.sendText(commandMessage(envelope, relayPrivateKey));
      logLine(
        `RELAY_COMMAND_SENT device_id=${device.deviceId} command=${taken.command} session_id=${taken.session_id} ` +
          `command_id=${taken.command_id} queued=true`,
      );
      const outcome = await pending;
      markResult(taken.command_id, outcome, true);
      logLine(
        `RELAY_OPERATOR_RESULT device_id=${taken.device_id} command_id=${taken.command_id} status=${outcome.status} ` +
          `error_code=${outcome.error_code ?? ""} duration_ms=${outcome.duration_ms ?? ""} ` +
          `implementation=${outcome.implementation ?? ""} queued=true`,
      );
    }
  } finally {
    flushingDevices.delete(device.deviceId);
  }
}

/** D70 A: store an uploaded APK (bounded size), record its sha256 and return an upload id. */
async function handleApkUpload(
  req: IncomingMessage,
  res: ServerResponse,
  deviceId: string,
  seat: SeatRecord,
): Promise<void> {
  if (seat.role !== "operator") {
    logLine(`RELAY_APK_UPLOAD_REJECTED device_id=${deviceId} reason=operator_role_required seat=${seat.seat_id}`);
    sendResponse(res, 403, { error: "operator_role_required" });
    return;
  }
  const device = devices.get(deviceId);
  if (!device) {
    logLine(`RELAY_APK_UPLOAD_REJECTED device_id=${deviceId} reason=device_not_registered`);
    sendResponse(res, 409, { error: "device_not_registered" });
    return;
  }
  let bytes: Buffer;
  try {
    bytes = await readBodyBuffer(req, args.apkMaxBytes);
  } catch (e) {
    const detail = (e as Error).message;
    if (detail === "body_too_large") {
      logLine(`RELAY_APK_UPLOAD_REJECTED device_id=${deviceId} reason=body_too_large max_bytes=${args.apkMaxBytes}`);
      sendResponse(res, 413, { error: "body_too_large", max_bytes: args.apkMaxBytes });
      return;
    }
    sendResponse(res, 400, { error: "invalid_body", detail });
    return;
  }
  if (bytes.length === 0) {
    logLine(`RELAY_APK_UPLOAD_REJECTED device_id=${deviceId} reason=empty_body`);
    sendResponse(res, 400, { error: "empty_body" });
    return;
  }
  const sha256 = crypto.createHash("sha256").update(bytes).digest("hex");
  const apkId = crypto.randomUUID();
  const uploadedAt = nowIso();
  try {
    fs.mkdirSync(args.apkDir, { recursive: true });
    fs.writeFileSync(path.join(args.apkDir, `${apkId}.apk`), bytes);
  } catch (e) {
    logLine(`RELAY_APK_UPLOAD_REJECTED device_id=${deviceId} reason=store_failed detail=${(e as Error).message}`);
    sendResponse(res, 500, { error: "apk_store_failed" });
    return;
  }
  const rec: ApkRecord = {
    apk_id: apkId,
    device_id: deviceId,
    sha256,
    size: bytes.length,
    download_token: crypto.randomBytes(24).toString("hex"),
    uploaded_at: uploadedAt,
    uploaded_by: seat.operator_id,
  };
  apkStore.set(apkId, rec);
  logRow({
    event_type: "apk_uploaded",
    device_id: deviceId,
    campaign_id: device.campaignId,
    apk_id: apkId,
    sha256,
    size: bytes.length,
    operator_id: seat.operator_id,
    signing_key_id: args.keyId,
    timestamp: uploadedAt,
  });
  logLine(
    `RELAY_APK_UPLOADED device_id=${deviceId} apk_id=${apkId} sha256=${sha256} size=${bytes.length} operator=${seat.operator_id}`,
  );
  sendResponse(res, 201, {
    apk_id: apkId,
    device_id: deviceId,
    sha256,
    size: bytes.length,
    uploaded_at: uploadedAt,
  });
}

async function handleCommandRequest(
  req: IncomingMessage,
  res: ServerResponse,
  deviceId: string,
  seat: SeatRecord,
): Promise<void> {
  let parsed: Json;
  try {
    const text = await readBody(req);
    parsed = JSON.parse(text) as Json;
  } catch (e) {
    sendResponse(res, 400, { error: "invalid_json", detail: (e as Error).message });
    return;
  }
  const validation = validateOperatorCommand(parsed);
  if (!validation.ok) {
    logLine(`RELAY_OPERATOR_COMMAND_REJECTED error=invalid_request`);
    sendResponse(res, 400, { error: "invalid_request", detail: validation.error });
    return;
  }
  const plan = validation.plan;
  const device = devices.get(deviceId);
  if (plan.destructive) {
    if (!device || !device.ws || device.ws.isClosed) {
      logLine(`RELAY_OPERATOR_COMMAND_REJECTED device_id=${deviceId} error=device_not_registered`);
      sendResponse(res, 409, { error: "device_not_registered" });
      return;
    }
    await openApprovalRequest(device, seat, plan, res);
    return;
  }
  const command = plan.command;
  let params: { [key: string]: Json } = plan.args;
  if (plan.install) {
    // D70 A: app.install is allowed for the operator role, no approval (not on the D8 list).
    if (seat.role !== "operator") {
      logLine(
        `RELAY_OPERATOR_COMMAND_REJECTED device_id=${deviceId} command=${command} reason=operator_role_required seat=${seat.seat_id}`,
      );
      sendResponse(res, 403, { error: "operator_role_required" });
      return;
    }
    if (!device) {
      logLine(`RELAY_OPERATOR_COMMAND_REJECTED device_id=${deviceId} error=device_not_registered`);
      sendResponse(res, 409, { error: "device_not_registered" });
      return;
    }
    const apk = apkStore.get(plan.install.apk_id);
    if (!apk || apk.device_id !== deviceId) {
      logLine(`RELAY_APK_NOT_FOUND device_id=${deviceId} apk_id=${plan.install.apk_id} seat=${seat.seat_id}`);
      sendResponse(res, 404, { error: "apk_not_found", apk_id: plan.install.apk_id });
      return;
    }
    const base = (args.publicUrl || `https://127.0.0.1:${args.port}`).replace(/\/+$/, "");
    params = {
      apk_id: apk.apk_id,
      package: plan.install.package,
      sha256: apk.sha256,
      size: apk.size,
      url: `${base}/v1/apk/${apk.apk_id}?token=${apk.download_token}`,
    };
  }
  const commandId = crypto.randomUUID();
  if (!device) {
    logLine(`RELAY_OPERATOR_COMMAND_REJECTED device_id=${deviceId} error=device_not_registered`);
    sendResponse(res, 409, { error: "device_not_registered" });
    return;
  }
  // D70 B: no channel (or a replay still in progress) -> per-device queue, 202 queued.
  if (!device.ws || device.ws.isClosed || commandQueue.pendingCount(deviceId) > 0 || flushingDevices.has(deviceId)) {
    const entry = enqueueCommand(device, seat, command, plan.wireFamily, params, commandId, crypto.randomUUID());
    sendResponse(res, 202, queuedResponse(entry));
    return;
  }
  // D61: an operator command belongs to the open controller session; otherwise a fresh id (D59).
  const sessionId = device.session ? device.session.sessionId : crypto.randomUUID();
  const envelope = buildEnvelope({
    command,
    commandFamily: plan.wireFamily,
    deviceId: device.deviceId,
    campaignId: device.campaignId,
    sessionId,
    params,
    optionsHash: inputOptionsHash(params),
    signingKeyId: args.keyId,
    commandId,
    operatorId: seat.operator_id,
    seatId: seat.seat_id,
  });
  commandStatuses.set(commandId, {
    command_id: commandId,
    device_id: deviceId,
    command,
    seat_id: seat.seat_id,
    operator_id: seat.operator_id,
    status: "queued",
    error_code: null,
    queued: false,
    queued_at: nowIso(),
    delivered_at: null,
    completed_at: null,
    expires_at: null,
    duration_ms: null,
    implementation: null,
  });
  const result = waitForResult(commandId, timeoutForCommand(command));
  device.ws.sendText(commandMessage(envelope, relayPrivateKey));
  markDelivered(commandId);
  logLine(
    `RELAY_OPERATOR_COMMAND device_id=${deviceId} command_id=${commandId} session_id=${sessionId} command=${command} seat=${seat.seat_id} operator=${seat.operator_id}`,
  );
  const outcome = await result;
  markResult(commandId, outcome, false);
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
    data: outcome.data,
  });
}

/** D66 B: an approver grants or denies one approval request. */
async function handleApprovalDecision(
  req: IncomingMessage,
  res: ServerResponse,
  approvalId: string,
  seat: SeatRecord,
): Promise<void> {
  let body: { decision?: unknown; note?: unknown };
  try {
    body = JSON.parse(await readBody(req)) as { decision?: unknown; note?: unknown };
  } catch (e) {
    sendResponse(res, 400, { error: "invalid_json", detail: (e as Error).message });
    return;
  }
  const decision = body.decision === "granted" || body.decision === "denied" ? body.decision : null;
  if (!decision) {
    sendResponse(res, 400, { error: "invalid_request", detail: "decision must be granted or denied" });
    return;
  }
  const note = typeof body.note === "string" ? body.note.slice(0, 200) : null;
  const request = approvalRequests.get(approvalId);
  if (!request) {
    logLine(`RELAY_APPROVAL_DECISION_REJECTED approval_id=${approvalId} reason=approval_not_found`);
    sendResponse(res, 404, { error: "approval_not_found", approval_id: approvalId });
    return;
  }
  // D68 B: the release code is shown to the approvers only; never include it for the requester.
  const actor: ApprovalActor = { seat_id: seat.seat_id, operator_id: seat.operator_id, role: seat.role };
  const decided = decideApproval(request, actor, decision, note);
  if (!decided.ok) {
    const status =
      decided.code === "self_approval_forbidden" || decided.code === "approver_role_required"
        ? 403
        : decided.code === "invalid_decision"
          ? 400
          : 409;
    logLine(
      `RELAY_APPROVAL_DECISION_REJECTED approval_id=${approvalId} seat_id=${seat.seat_id} ` +
        `operator=${seat.operator_id} reason=${decided.code}`,
    );
    sendResponse(res, status, { error: decided.code, approval_id: approvalId });
    return;
  }
  const device = devices.get(request.device_id);
  const closedRecord = decided.closedRecords.length > 0 ? decided.closedRecords[decided.closedRecords.length - 1] : null;
  const params: Record<string, Json> = {
    approval_id: request.approval_id,
    approver_id: seat.operator_id,
    seat_id: seat.seat_id,
    decision,
  };
  if (closedRecord) params["approval_record_id"] = String(closedRecord["approval_id"] ?? "");
  if (device && device.ws && !device.ws.isClosed) {
    const sessionId = device.session ? device.session.sessionId : crypto.randomUUID();
    const command = decision === "granted" ? "approval.granted" : "approval.denied";
    const cid = sendSignedCommand(device, command, "approval", sessionId, params, sessionOptionsHash(params), {
      operatorId: seat.operator_id,
      seatId: seat.seat_id,
    });
    if (cid) await waitForResult(cid);
  }
  logRow({
    event_type: decision === "granted" ? "approval_granted" : "approval_denied",
    action: request.action,
    device_id: request.device_id,
    campaign_id: request.campaign_id,
    approval_id: request.approval_id,
    approver_id: seat.operator_id,
    seat_id: seat.seat_id,
    approval_refs: [request.approval_id],
    signing_key_id: args.keyId,
    timestamp: nowIso(),
  });
  logLine(
    `RELAY_APPROVAL_${decision === "granted" ? "GRANTED" : "DENIED"} approval_id=${request.approval_id} ` +
      `approver=${seat.operator_id} approvals=${request.approvals.length} status=${request.status}`,
  );
  if (decided.justGranted && request.command === "release") {
    // D68 B: second approval -> issue the 6-digit one-time code (10 min). The code goes to the
    // approvers only; the harness gets a signed release.challenge with the hash and expiry.
    const issued = issueReleaseCode(request);
    let outcome: CommandResult = {
      status: "timeout",
      error_code: "device_not_registered",
      duration_ms: null,
      implementation: null,
      data: null,
    };
    if (device && device.ws && !device.ws.isClosed) {
      const challengeParams: Record<string, Json> = {
        challenge_id: issued.challenge_id,
        code_hash: issued.code_hash,
        expires_at: issued.expires_at,
        approval_id: request.approval_id,
      };
      const sessionId = device.session ? device.session.sessionId : crypto.randomUUID();
      const challengeCommandId = sendSignedCommand(
        device,
        "release.challenge",
        "campaign",
        sessionId,
        challengeParams,
        sessionOptionsHash(challengeParams),
        {
          operatorId: seat.operator_id,
          seatId: seat.seat_id,
          approvalRefs: request.approval_refs,
        },
      );
      if (challengeCommandId) {
        logLine(
          `RELAY_RELEASE_CHALLENGE_SENT device_id=${device.deviceId} challenge_id=${issued.challenge_id} ` +
            `command_id=${challengeCommandId}`,
        );
        outcome = await waitForResult(challengeCommandId);
      }
    }
    logRow({
      event_type: "release_requested",
      action: "release_requested",
      device_id: request.device_id,
      campaign_id: request.campaign_id,
      approval_id: request.approval_id,
      requested_by: request.requested_by,
      approval_refs: request.approval_refs,
      signing_key_id: args.keyId,
      timestamp: nowIso(),
    });
    // The plaintext code is never logged.
    logLine(
      `RELAY_RELEASE_CODE_ISSUED approval_id=${request.approval_id} challenge_id=${issued.challenge_id} ` +
        `status=${outcome.status} approver=${seat.operator_id}`,
    );
    sendResponse(res, 200, {
      approval_id: request.approval_id,
      status: request.status,
      approvals: request.approvals.length,
      approval_refs: request.approval_refs,
      challenge_id: issued.challenge_id,
      release_code: issued.code,
      release_code_expires_at: issued.expires_at,
      command_status: outcome.status,
      error_code: outcome.error_code,
    });
    return;
  }
  if (decided.justGranted) {
    let outcome: CommandResult = {
      status: "timeout",
      error_code: "device_not_registered",
      duration_ms: null,
      implementation: null,
      data: null,
    };
    if (device && device.ws && !device.ws.isClosed) {
      // D71: the approved command uses the family and params recorded on the request.
      const commandParams: Record<string, Json> = request.params ?? { package: request.package };
      const sessionId = device.session ? device.session.sessionId : crypto.randomUUID();
      const envelope = buildEnvelope({
        command: request.command,
        commandFamily: request.command_family ?? "app_management",
        deviceId: device.deviceId,
        campaignId: device.campaignId,
        sessionId,
        params: commandParams,
        optionsHash: inputOptionsHash(commandParams),
        signingKeyId: args.keyId,
        commandId: request.command_id,
        operatorId: request.requested_by,
        seatId: request.requested_by_seat,
        approvalRefs: request.approval_refs,
      });
      const pending = waitForResult(request.command_id);
      device.ws.sendText(commandMessage(envelope, relayPrivateKey));
      logLine(
        `RELAY_APPROVED_COMMAND_SENT device_id=${device.deviceId} command=${request.command} ` +
          `command_id=${request.command_id} approval_refs=${request.approval_refs.join(",")} session_id=${sessionId}`,
      );
      outcome = await pending;
      logLine(
        `RELAY_APPROVED_COMMAND_RESULT device_id=${device.deviceId} command_id=${request.command_id} ` +
          `status=${outcome.status} error_code=${outcome.error_code ?? ""} implementation=${outcome.implementation ?? ""}`,
      );
    }
    sendResponse(res, 200, {
      approval_id: request.approval_id,
      status: request.status,
      approvals: request.approvals.length,
      approval_refs: request.approval_refs,
      command_id: request.command_id,
      command_status: outcome.status,
      error_code: outcome.error_code,
      implementation: outcome.implementation,
      data: outcome.data,
    });
    return;
  }
  sendResponse(res, 200, {
    approval_id: request.approval_id,
    status: request.status,
    approvals: request.approvals.length,
    required_approvals: 2,
    approval_refs: request.approval_refs,
  });
}

/**
 * D68 A: hold_campaign / resume_campaign (operator role, no approvals). The relay signs the
 * command; the harness ends active sessions, stops tunnel opens and keeps the enrollment.
 */
async function handleCampaignCommand(
  res: ServerResponse,
  deviceId: string,
  seat: SeatRecord,
  action: "hold" | "resume",
): Promise<void> {
  // D68 A: operator role only, no approvals.
  if (seat.role !== "operator") {
    logLine(`RELAY_CAMPAIGN_COMMAND_REJECTED device_id=${deviceId} seat_id=${seat.seat_id} reason=operator_role_required`);
    sendResponse(res, 403, { error: "operator_role_required" });
    return;
  }
  const device = devices.get(deviceId);
  if (!device || !device.ws || device.ws.isClosed) {
    sendResponse(res, 409, { error: "device_not_registered" });
    return;
  }
  const command = action === "hold" ? "campaign.hold" : "campaign.resume";
  const params: Record<string, Json> = {};
  const sessionId = device.session ? device.session.sessionId : crypto.randomUUID();
  // D68 A: hold ends the open controller session on the relay side before the command is sent,
  // so the relay session_ended row records reason campaign_held (not the later tunnel close).
  if (action === "hold" && device.session) closeSessionRelay(device, "campaign_held");
  const commandId = sendSignedCommand(
    device,
    command,
    "campaign",
    sessionId,
    params,
    sessionOptionsHash(params),
    { operatorId: seat.operator_id, seatId: seat.seat_id },
  );
  if (!commandId) {
    sendResponse(res, 409, { error: "device_not_registered" });
    return;
  }
  const outcome = await waitForResult(commandId);
  if (outcome.status === "ok") {
    if (action === "hold") {
      // D68 A: the hold ends the open controller session and stops tunnel opens on the relay side too.
      stopScrcpyWatch(device, "campaign_held");
    }
    logRow({
      event_type: action === "hold" ? "hold_campaign" : "resume_campaign",
      action: action === "hold" ? "campaign.hold" : "campaign.resume",
      device_id: device.deviceId,
      campaign_id: device.campaignId,
      operator_id: seat.operator_id,
      seat_id: seat.seat_id,
      signing_key_id: args.keyId,
      timestamp: nowIso(),
    });
  }
  logLine(
    `RELAY_CAMPAIGN_${action === "hold" ? "HELD" : "RESUMED"} device_id=${device.deviceId} ` +
      `operator=${seat.operator_id} status=${outcome.status} error_code=${outcome.error_code ?? ""}`,
  );
  sendResponse(res, outcome.status === "timeout" ? 504 : 200, {
    command_id: commandId,
    status: outcome.status,
    error_code: outcome.error_code,
    campaign_state: action === "hold" ? "hold" : "active",
  });
}

/**
 * D68 A/D69: relay-time campaign deadline; sends signed campaign.ended and ends relay sessions.
 * Tracked per device so a device that registers after the deadline is ended too.
 */
const campaignEndedDevices = new Set<string>();
function endCampaignForDevice(device: Device): void {
  if (args.campaignEndsAt <= 0) return;
  if (campaignEndedDevices.has(device.deviceId)) return;
  campaignEndedDevices.add(device.deviceId);
  const endsAtIso = new Date(args.campaignEndsAt).toISOString();
  const params: Record<string, Json> = { ends_at: endsAtIso, reason: "campaign_ends_at" };
  if (device.ws && !device.ws.isClosed) {
    sendSignedCommand(
      device,
      "campaign.ended",
      "campaign",
      device.session ? device.session.sessionId : crypto.randomUUID(),
      params,
      sessionOptionsHash(params),
    );
  }
  if (device.session) closeSessionRelay(device, "campaign_ended");
  else stopScrcpyWatch(device, "campaign_ended");
  logRow({
    event_type: "campaign_ended",
    action: "campaign.ended",
    device_id: device.deviceId,
    campaign_id: device.campaignId,
    reason: "campaign_ends_at",
    signing_key_id: args.keyId,
    timestamp: nowIso(),
  });
  logLine(`RELAY_CAMPAIGN_ENDED device_id=${device.deviceId} ends_at=${endsAtIso} reason=campaign_ends_at`);
}

function checkCampaignEndsAt(): void {
  if (args.campaignEndsAt <= 0) return;
  if (Date.now() < args.campaignEndsAt) return;
  for (const device of Array.from(devices.values())) {
    endCampaignForDevice(device);
  }
}

/**
 * D70 A negative check (CI only, gated by --test-hooks): sign app.install with a wrong sha256 so
 * the harness download + hash check rejects it (`install_sha_mismatch`). The download URL and
 * size are the real uploaded APK; only the expected hash is wrong.
 */
async function handleTestInstallShaMismatch(
  req: IncomingMessage,
  res: ServerResponse,
  deviceId: string,
  seat: SeatRecord,
): Promise<void> {
  if (!args.testHooks) {
    sendResponse(res, 404, { error: "not_found" });
    return;
  }
  let body: { apk_id?: unknown; package?: unknown };
  try {
    body = JSON.parse(await readBody(req)) as { apk_id?: unknown; package?: unknown };
  } catch (e) {
    sendResponse(res, 400, { error: "invalid_json", detail: (e as Error).message });
    return;
  }
  const apkId = typeof body.apk_id === "string" ? body.apk_id : "";
  const pkg = typeof body.package === "string" ? body.package : "";
  const apk = apkStore.get(apkId);
  if (!apk || apk.device_id !== deviceId || !/^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$/.test(pkg)) {
    sendResponse(res, 400, {
      error: "invalid_request",
      detail: "apk_id must be an uploaded APK for this device and package a valid package name",
    });
    return;
  }
  const device = devices.get(deviceId);
  if (!device || !device.ws || device.ws.isClosed) {
    sendResponse(res, 409, { error: "device_not_registered" });
    return;
  }
  const base = (args.publicUrl || `https://127.0.0.1:${args.port}`).replace(/\/+$/, "");
  const wrongSha = crypto.createHash("sha256").update(apk.sha256 + ":wrong").digest("hex");
  const params: Record<string, Json> = {
    apk_id: apk.apk_id,
    package: pkg,
    sha256: wrongSha,
    size: apk.size,
    url: `${base}/v1/apk/${apk.apk_id}?token=${apk.download_token}`,
  };
  const commandId = crypto.randomUUID();
  const sessionId = device.session ? device.session.sessionId : crypto.randomUUID();
  const envelope = buildEnvelope({
    command: "app.install",
    commandFamily: "app_management",
    deviceId: device.deviceId,
    campaignId: device.campaignId,
    sessionId,
    params,
    optionsHash: inputOptionsHash(params),
    signingKeyId: args.keyId,
    commandId,
    operatorId: seat.operator_id,
    seatId: seat.seat_id,
  });
  const pending = waitForResult(commandId, timeoutForCommand("app.install"));
  device.ws.sendText(commandMessage(envelope, relayPrivateKey));
  logLine(
    `RELAY_TEST_INSTALL_SHA_MISMATCH device_id=${deviceId} apk_id=${apk.apk_id} command_id=${commandId} expected_sha256=${wrongSha.slice(0, 12)}`,
  );
  const outcome = await pending;
  sendResponse(res, 200, {
    command_id: commandId,
    status: outcome.status,
    error_code: outcome.error_code,
    data: outcome.data,
  });
}

/** D66 C negative check (CI only, gated by --test-hooks): sign app.uninstall with no approval_refs. */
async function handleTestUnapprovedUninstall(
  req: IncomingMessage,
  res: ServerResponse,
  deviceId: string,
  seat: SeatRecord,
): Promise<void> {
  if (!args.testHooks) {
    sendResponse(res, 404, { error: "not_found" });
    return;
  }
  let body: { package?: unknown };
  try {
    body = JSON.parse(await readBody(req)) as { package?: unknown };
  } catch (e) {
    sendResponse(res, 400, { error: "invalid_json", detail: (e as Error).message });
    return;
  }
  const pkg = typeof body.package === "string" ? body.package : "";
  if (!/^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$/.test(pkg)) {
    sendResponse(res, 400, { error: "invalid_request", detail: "package must be a valid package name" });
    return;
  }
  const device = devices.get(deviceId);
  if (!device || !device.ws || device.ws.isClosed) {
    sendResponse(res, 409, { error: "device_not_registered" });
    return;
  }
  const params: Record<string, Json> = { package: pkg };
  const commandId = crypto.randomUUID();
  const sessionId = device.session ? device.session.sessionId : crypto.randomUUID();
  const envelope = buildEnvelope({
    command: "app.uninstall",
    commandFamily: "app_management",
    deviceId: device.deviceId,
    campaignId: device.campaignId,
    sessionId,
    params,
    optionsHash: inputOptionsHash(params),
    signingKeyId: args.keyId,
    commandId,
    operatorId: seat.operator_id,
    seatId: seat.seat_id,
    approvalRefs: [],
  });
  const pending = waitForResult(commandId);
  device.ws.sendText(commandMessage(envelope, relayPrivateKey));
  logLine(`RELAY_TEST_UNAPPROVED_UNINSTALL device_id=${deviceId} command_id=${commandId} approval_refs=none`);
  const outcome = await pending;
  sendResponse(res, 200, {
    command_id: commandId,
    status: outcome.status,
    error_code: outcome.error_code,
    implementation: outcome.implementation,
  });
}

async function handleOperatorRequest(req: IncomingMessage, res: ServerResponse): Promise<void> {
  const urlPath = (req.url ?? "/").split("?")[0];
  if (!urlPath.startsWith("/v1/")) {
    if (req.method === "GET" && urlPath === "/") {
      sendStatic(res, "index.html", "text/html; charset=utf-8", { "Content-Security-Policy": controllerCsp() });
      return;
    }
    if (req.method === "GET" && urlPath === "/controller.js") {
      sendStatic(res, "controller.js", "text/javascript; charset=utf-8");
      return;
    }
    if (req.method === "GET" && urlPath === "/controller.css") {
      sendStatic(res, "controller.css", "text/css; charset=utf-8");
      return;
    }
    sendResponse(res, 404, { error: "not_found" });
    return;
  }
  // D67: the CI test hook routes do not exist in a production relay (no --test-hooks flag).
  if (/^\/v1\/devices\/[^/]+\/_test\//.test(urlPath) && !args.testHooks) {
    logLine(`RELAY_TEST_HOOKS_BLOCKED path=${urlPath}`);
    sendResponse(res, 404, { error: "not_found" });
    return;
  }
  // D70 A: APK download uses the signed command's one-time capability token (the harness has
  // no seat token). The URL token is never logged; a bad or missing token is a plain 404.
  const apkDownloadRoute = /^\/v1\/apk\/([^/]+)$/.exec(urlPath);
  if (apkDownloadRoute) {
    if (req.method !== "GET") {
      sendResponse(res, 405, { error: "method_not_allowed" });
      return;
    }
    const apkId = decodeURIComponent(apkDownloadRoute[1]);
    const query = (req.url ?? "").split("?")[1] ?? "";
    const token = new URLSearchParams(query).get("token") ?? "";
    const rec = apkStore.get(apkId);
    if (!rec || !token || !timingSafeEqualStr(token, rec.download_token)) {
      logLine(`RELAY_APK_DOWNLOAD_REJECTED apk_id=${apkId} reason=not_found_or_bad_token`);
      sendResponse(res, 404, { error: "not_found" });
      return;
    }
    try {
      const data = fs.readFileSync(path.join(args.apkDir, `${apkId}.apk`));
      logLine(`RELAY_APK_DOWNLOADED device_id=${rec.device_id} apk_id=${apkId} size=${data.length}`);
      res.writeHead(200, {
        "Content-Type": "application/vnd.android.package-archive",
        "Content-Length": String(data.length),
        "Cache-Control": "no-store",
        "X-Content-Type-Options": "nosniff",
      });
      res.end(data);
    } catch {
      logLine(`RELAY_APK_DOWNLOAD_FAILED apk_id=${apkId}`);
      sendResponse(res, 404, { error: "not_found" });
    }
    return;
  }
  const seat = authenticateRequest(req);
  if (!seat) {
    logLine(`RELAY_OPERATOR_AUTH_REJECTED path=${urlPath}`);
    sendResponse(res, 401, { error: "unauthorized" });
    return;
  }
  const commandRoute = /^\/v1\/devices\/([^/]+)\/commands$/.exec(urlPath);
  const sessionOpenRoute = /^\/v1\/devices\/([^/]+)\/sessions$/.exec(urlPath);
  const sessionCloseRoute = /^\/v1\/devices\/([^/]+)\/sessions\/([^/]+)$/.exec(urlPath);
  const unapprovedTestRoute = /^\/v1\/devices\/([^/]+)\/_test\/unapproved-uninstall$/.exec(urlPath);
  const installShaTestRoute = /^\/v1\/devices\/([^/]+)\/_test\/install-sha-mismatch$/.exec(urlPath);
  const approvalDecisionRoute = /^\/v1\/approvals\/([^/]+)\/decisions$/.exec(urlPath);
  const releaseRoute = /^\/v1\/devices\/([^/]+)\/release$/.exec(urlPath);
  const campaignHoldRoute = /^\/v1\/devices\/([^/]+)\/campaign\/hold$/.exec(urlPath);
  const campaignResumeRoute = /^\/v1\/devices\/([^/]+)\/campaign\/resume$/.exec(urlPath);
  const apkUploadRoute = /^\/v1\/devices\/([^/]+)\/apk$/.exec(urlPath);
  const commandStatusRoute = /^\/v1\/commands\/([^/]+)$/.exec(urlPath);
  if (commandStatusRoute) {
    if (req.method !== "GET") {
      sendResponse(res, 405, { error: "method_not_allowed" });
      return;
    }
    const rec = commandStatuses.get(decodeURIComponent(commandStatusRoute[1]));
    if (!rec) {
      sendResponse(res, 404, { error: "command_not_found" });
      return;
    }
    sendResponse(res, 200, statusJson(rec));
    return;
  }
  if (apkUploadRoute) {
    if (req.method !== "POST") {
      sendResponse(res, 405, { error: "method_not_allowed" });
      return;
    }
    await handleApkUpload(req, res, decodeURIComponent(apkUploadRoute[1]), seat);
    return;
  }
  if (urlPath === "/v1/devices") {
    if (req.method !== "GET") {
      sendResponse(res, 405, { error: "method_not_allowed" });
      return;
    }
    sendResponse(res, 200, { devices: deviceList() });
    return;
  }
  if (urlPath === "/v1/approvals") {
    if (req.method !== "GET") {
      sendResponse(res, 405, { error: "method_not_allowed" });
      return;
    }
    const query = (req.url ?? "").split("?")[1] ?? "";
    const statusFilter = new URLSearchParams(query).get("status");
    const list = Array.from(approvalRequests.values())
      .filter((r) => !statusFilter || r.status === statusFilter)
      .map(
        (r) =>
          approvalView(r, {
            // D68 B: the release code is visible to approver seats only, never to the requester.
            includeReleaseCode: seat.role === "approver" && seat.operator_id !== r.requested_by,
          }) as unknown as Json,
      )
      .sort((a, b) =>
        String((a as Record<string, Json>)["requested_at"]).localeCompare(
          String((b as Record<string, Json>)["requested_at"]),
        ),
      );
    sendResponse(res, 200, { approvals: list });
    return;
  }
  if (approvalDecisionRoute) {
    if (req.method !== "POST") {
      sendResponse(res, 405, { error: "method_not_allowed" });
      return;
    }
    await handleApprovalDecision(req, res, decodeURIComponent(approvalDecisionRoute[1]), seat);
    return;
  }
  if (unapprovedTestRoute) {
    if (req.method !== "POST") {
      sendResponse(res, 405, { error: "method_not_allowed" });
      return;
    }
    await handleTestUnapprovedUninstall(req, res, decodeURIComponent(unapprovedTestRoute[1]), seat);
    return;
  }
  if (installShaTestRoute) {
    if (req.method !== "POST") {
      sendResponse(res, 405, { error: "method_not_allowed" });
      return;
    }
    await handleTestInstallShaMismatch(req, res, decodeURIComponent(installShaTestRoute[1]), seat);
    return;
  }
  if (releaseRoute) {
    if (req.method !== "POST") {
      sendResponse(res, 405, { error: "method_not_allowed" });
      return;
    }
    const deviceId = decodeURIComponent(releaseRoute[1]);
    const device = devices.get(deviceId);
    if (!device || !device.ws || device.ws.isClosed) {
      sendResponse(res, 409, { error: "device_not_registered" });
      return;
    }
    await openReleaseApprovalRequest(device, seat, res);
    return;
  }
  if (campaignHoldRoute || campaignResumeRoute) {
    if (req.method !== "POST") {
      sendResponse(res, 405, { error: "method_not_allowed" });
      return;
    }
    const match = (campaignHoldRoute ?? campaignResumeRoute) as RegExpExecArray;
    await handleCampaignCommand(
      res,
      decodeURIComponent(match[1]),
      seat,
      campaignHoldRoute ? "hold" : "resume",
    );
    return;
  }
  if (commandRoute) {
    if (req.method !== "POST") {
      sendResponse(res, 405, { error: "method_not_allowed" });
      return;
    }
    await handleCommandRequest(req, res, decodeURIComponent(commandRoute[1]), seat);
    return;
  }
  if (sessionOpenRoute) {
    if (req.method !== "POST") {
      sendResponse(res, 405, { error: "method_not_allowed" });
      return;
    }
    await startSession(res, decodeURIComponent(sessionOpenRoute[1]));
    return;
  }
  if (sessionCloseRoute) {
    if (req.method !== "DELETE") {
      sendResponse(res, 405, { error: "method_not_allowed" });
      return;
    }
    await endSession(res, decodeURIComponent(sessionCloseRoute[1]), decodeURIComponent(sessionCloseRoute[2]));
    return;
  }
  sendResponse(res, 404, { error: "not_found" });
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

const campaignTimer = setInterval(() => {
  checkCampaignEndsAt();
}, 500);

// D70 B: queued commands age out after the TTL (configurable, --queue-ttl-ms).
const queueTimer = setInterval(() => {
  for (const expired of commandQueue.expireDue(Date.now())) expireCommand(expired);
}, 1000);

const heartbeatTimer = setInterval(() => {
  const now = Date.now();
  for (const device of Array.from(devices.values())) {
    // D61: registry records stay after a disconnect (offline list entry); only live channels time out.
    if (!device.online || !device.ws) continue;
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
  clearInterval(campaignTimer);
  clearInterval(queueTimer);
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
  // D67: the test hooks and the campaign deadline are explicit opt-in flags only.
  if (args.testHooks) logLine(`RELAY_TEST_HOOKS_ENABLED path_prefix=/v1/devices/{id}/_test/`);
  if (args.campaignEndsAt > 0) logLine(`RELAY_CAMPAIGN_DEADLINE ends_at=${new Date(args.campaignEndsAt).toISOString()}`);
  logLine(
    `RELAY_READY host=${args.host} port=${address.port} key_id=${args.keyId} device_port=${args.devicePort} ` +
      `test_hooks=${args.testHooks ? "on" : "off"}`,
  );
});
