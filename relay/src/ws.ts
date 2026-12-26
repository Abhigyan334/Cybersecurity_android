// Minimal RFC 6455 WebSocket server connection. Zero dependencies (D55: relay is Node + TypeScript).
// Supports masked client frames, fragmentation, ping/pong and close. Text and binary only otherwise.
import * as crypto from "node:crypto";
import type { IncomingMessage } from "node:http";
import type { Duplex } from "node:stream";

const GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
const MAX_FRAME_BYTES = 16 * 1024 * 1024;

export function acceptKey(clientKey: string): string {
  return crypto.createHash("sha1").update(clientKey + GUID).digest("base64");
}

export interface WsHandlers {
  onText(text: string): void;
  onBinary(data: Buffer): void;
  onClose(): void;
}

interface RawFrame {
  fin: boolean;
  opcode: number;
  payload: Buffer;
}

function encodeFrame(opcode: number, payload: Buffer): Buffer {
  const len = payload.length;
  let header: Buffer;
  if (len < 126) {
    header = Buffer.alloc(2);
    header[1] = len;
  } else if (len < 65536) {
    header = Buffer.alloc(4);
    header[1] = 126;
    header.writeUInt16BE(len, 2);
  } else {
    header = Buffer.alloc(10);
    header[1] = 127;
    header.writeBigUInt64BE(BigInt(len), 2);
  }
  header[0] = 0x80 | opcode; // FIN set: the relay never fragments outgoing messages.
  return Buffer.concat([header, payload]);
}

export class WsConnection {
  private buf: Buffer = Buffer.alloc(0);
  private fragments: Buffer[] = [];
  private fragmentOpcode = 0;
  private closed = false;
  private closeSent = false;

  private constructor(private readonly socket: Duplex, private readonly handlers: WsHandlers) {}

  static accept(req: IncomingMessage, socket: Duplex, handlers: WsHandlers): WsConnection | null {
    const key = req.headers["sec-websocket-key"];
    if (typeof key !== "string" || String(req.headers.upgrade ?? "").toLowerCase() !== "websocket") {
      socket.destroy();
      return null;
    }
    const response = [
      "HTTP/1.1 101 Switching Protocols",
      "Upgrade: websocket",
      "Connection: Upgrade",
      "Sec-WebSocket-Accept: " + acceptKey(key),
      "",
      "",
    ].join("\r\n");
    socket.write(response);
    const conn = new WsConnection(socket, handlers);
    socket.on("data", (chunk: Buffer) => conn.onData(chunk));
    socket.on("close", () => conn.fireClose());
    socket.on("error", () => conn.fireClose());
    return conn;
  }

  get isClosed(): boolean {
    return this.closed;
  }

  sendText(text: string): void {
    this.write(encodeFrame(0x1, Buffer.from(text, "utf8")));
  }

  sendBinary(data: Buffer): void {
    this.write(encodeFrame(0x2, data));
  }

  close(code = 1000): void {
    if (!this.closeSent) {
      this.closeSent = true;
      const payload = Buffer.alloc(2);
      payload.writeUInt16BE(code, 0);
      this.write(encodeFrame(0x8, payload));
    }
    try {
      this.socket.end();
    } catch {
      // already closed
    }
    this.fireClose();
  }

  private write(data: Buffer): void {
    if (this.closed || this.socket.destroyed) return;
    try {
      this.socket.write(data);
    } catch {
      this.fireClose();
    }
  }

  private onData(chunk: Buffer): void {
    this.buf = this.buf.length === 0 ? chunk : Buffer.concat([this.buf, chunk]);
    for (;;) {
      const frame = this.takeFrame();
      if (!frame) return;
      this.dispatch(frame);
    }
  }

  private takeFrame(): RawFrame | null {
    if (this.buf.length < 2) return null;
    const b0 = this.buf[0];
    const b1 = this.buf[1];
    const fin = (b0 & 0x80) !== 0;
    const opcode = b0 & 0x0f;
    const masked = (b1 & 0x80) !== 0;
    let len = b1 & 0x7f;
    let offset = 2;
    if (len === 126) {
      if (this.buf.length < 4) return null;
      len = this.buf.readUInt16BE(2);
      offset = 4;
    } else if (len === 127) {
      if (this.buf.length < 10) return null;
      const big = this.buf.readBigUInt64BE(2);
      if (big > BigInt(MAX_FRAME_BYTES)) {
        this.close(1009);
        return null;
      }
      len = Number(big);
      offset = 10;
    }
    if (len > MAX_FRAME_BYTES) {
      this.close(1009);
      return null;
    }
    let maskKey: Buffer | null = null;
    if (masked) {
      if (this.buf.length < offset + 4) return null;
      maskKey = this.buf.subarray(offset, offset + 4);
      offset += 4;
    }
    if (this.buf.length < offset + len) return null;
    const payload = Buffer.from(this.buf.subarray(offset, offset + len));
    if (maskKey) {
      for (let i = 0; i < payload.length; i++) payload[i] ^= maskKey[i & 3];
    }
    this.buf = this.buf.subarray(offset + len);
    return { fin, opcode, payload };
  }

  private dispatch(frame: RawFrame): void {
    const { fin, opcode, payload } = frame;
    if (opcode === 0x8) {
      this.close(1000);
      return;
    }
    if (opcode === 0x9) {
      this.write(encodeFrame(0xa, payload));
      return;
    }
    if (opcode === 0xa) return;
    if (opcode === 0x1 || opcode === 0x2) {
      if (fin) {
        this.deliver(opcode, payload);
      } else {
        this.fragments = [payload];
        this.fragmentOpcode = opcode;
      }
      return;
    }
    if (opcode === 0x0 && this.fragmentOpcode !== 0) {
      this.fragments.push(payload);
      if (fin) {
        const full = Buffer.concat(this.fragments);
        const op = this.fragmentOpcode;
        this.fragments = [];
        this.fragmentOpcode = 0;
        this.deliver(op, full);
      }
    }
  }

  private deliver(opcode: number, payload: Buffer): void {
    try {
      if (opcode === 0x1) this.handlers.onText(payload.toString("utf8"));
      else this.handlers.onBinary(payload);
    } catch {
      this.close(1011);
    }
  }

  private fireClose(): void {
    if (this.closed) return;
    this.closed = true;
    try {
      this.handlers.onClose();
    } catch {
      // ignore handler errors on close
    }
  }
}
