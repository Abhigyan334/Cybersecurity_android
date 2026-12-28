// D87/D88/D89 (Slice 18): the LDAH static console page.
// Three panels only: seat (my key), connect (arm code), session (device state, one read-only
// command, one command that must be denied, audit tail). No server, no secrets in files, no
// runtime CDN. The seat seed is generated here and kept in IndexedDB; it is never logged.
(function () {
  "use strict";
  const C = window.LdahCore;
  const els = {};
  const ids = [
    "pageState", "seatKey", "seatChecksum", "seatDisplay", "seatId", "seatFingerprint", "seatExportOut", "seatMsg",
    "signalUrl", "iceServersInput", "armCode", "connectMsg", "channelStatus", "stateBlock", "resultBlock", "auditTail",
    "inventoryId", "rosterWindowMin", "rosterConnectBtn", "rosterMsg", "rosterRows",
    "seatGenerateBtn", "seatExportBtn", "seatHideExportBtn", "seatImportBtn", "seatImportIn",
    "connectBtn", "stateBtn", "deniedBtn", "campaignHoldBtn", "campaignResumeBtn", "endSessionBtn",
    "mirrorCanvas", "mirrorNotice", "videoStats", "mirrorWrap",
    "diagConn", "diagPath", "diagPair", "diagBytes", "diagRtt", "diagArm",
  ];
  for (const id of ids) els[id] = document.getElementById(id);

  let seed = null; // Uint8Array(32) while a seat key exists in this browser
  let publicKey = null;
  let seatDisplayText = "";
  let seatIdText = "";
  let seatFingerprintText = "";
  let pageState = "idle";
  let channelState = "closed";
  let lastError = null;
  let lastResult = null;
  let boundMs = null;
  let firstStateMs = null;
  let deviceId = null;
  let campaignId = null;
  let boundSeatId = null;
  let ws = null;
  let pc = null;
  let dc = null;
  let framed = null;
  let currentRoom = null;
  let harnessFp = null;
  let harnessPub = null;
  let offerNonceB64 = null;
  let offerHandled = false;
  let offerWaiters = [];
  let offerTimer = null;
  let pendingResults = new Map();
  let connectStartedAt = 0;
  let stateRequestedAt = 0;
  let audit = [];

  // D105-D107 (Slice 22): presence roster (unattended mode).
  let presenceWs = null;
  let presenceRoomId = null;
  let inventoryIdText = "";
  let presenceConnects = 0;
  let presenceOpen = false;
  let rosterMap = {};
  let rosterSelected = null;
  let rosterFirstSeenAt = null;
  let pendingUnattended = null;
  let unattendedSession = false;
  let presenceByes = [];
  let lastPresenceBye = null;

  // D91/D95/D97 (Slice 19): video mirror state (WebCodecs), input, campaign buttons.
  const CANVAS_W = 360;
  const CANVAS_H = 640;
  let ctx = null;
  let decoder = null;
  const streamFrames = new Map();
  let video = newVideoState();
  const lastFrameTimes = [];
  let statsTimer = null;
  let statsLastBytes = 0;
  let statsLastAt = 0;
  let inputState = { lastCommand: null, lastStatus: null, lastError: null, lastAtMs: null, lastRoundTripMs: null, count: 0 };
  let campaignState = { holdStatus: null, holdError: null, resumeStatus: null, resumeError: null };

  // D99 (Slice 20): live connection diagnostics for a human operator.
  let diag = newDiagState();
  let armDeadlinePerf = null;
  let diagBusy = false;
  // D127 (Slice 25): ICE configuration from the operator (default: one public STUN).
  let activeIceServers = null;
  let iceState = { entries: 1, turn: false, default: true, source: "default" };

  function newDiagState() {
    return {
      connState: "not connected",
      pairType: "unknown",
      localType: null,
      remoteType: null,
      path: "unknown",
      bytesSent: 0,
      bytesReceived: 0,
      rttMs: null,
      statsReads: 0,
      updatedAtMs: null,
    };
  }

  function newVideoState() {
    const supported = typeof window.VideoDecoder === "function" && typeof window.EncodedVideoChunk === "function";
    return {
      supported,
      configured: false,
      captureSource: null,
      codec: null,
      codecString: null,
      width: 0,
      height: 0,
      deviceWidth: 0,
      deviceHeight: 0,
      osIndicator: false,
      maxFps: 0,
      maxBitrateBps: 0,
      chunksReceived: 0,
      bytesReceived: 0,
      framesSubmitted: 0,
      framesDecoded: 0,
      framesDroppedPage: 0,
      framesAfterClose: 0,
      framesAtClose: null,
      bytesAtClose: null,
      firstConfigAtMs: null,
      firstFrameAtMs: null,
      lastFrameAtMs: null,
      lastConfigAtMs: null,
      configChanges: 0,
      decoderState: "unconfigured",
      decoderQueueSize: 0,
      canvasNonUniform: false,
      canvasRange: 0,
      canvasVariance: 0,
      canvasChecked: 0,
      windowClosing: null,
      notice: supported ? "no video yet" : "This browser has no WebCodecs VideoDecoder, so screen mirroring is not available here. Use Chrome or Chromium 94+ with WebCodecs (video). Everything else on this page still works.",
      error: null,
      fps: 0,
      avgBitrateBps: 0,
    };
  }

  function setState(next) {
    pageState = next;
    els.pageState.textContent = next;
  }
  function event(line) {
    audit.push(line);
    const li = document.createElement("li");
    li.textContent = line;
    els.auditTail.appendChild(li);
  }
  function fail(message) {
    lastError = message;
    setState("error");
    els.connectMsg.textContent = message;
    event("error " + message);
  }
  function updateButtons() {
    const bound = channelState === "bound";
    els.stateBtn.disabled = !bound;
    els.deniedBtn.disabled = !bound;
    els.campaignHoldBtn.disabled = !bound;
    els.campaignResumeBtn.disabled = !bound;
    els.endSessionBtn.disabled = !(bound || channelState === "open");
  }

  // ---------------------------------------------------------------- IndexedDB seat store

  function openDb() {
    return new Promise((resolve, reject) => {
      const req = indexedDB.open("ldah-console", 1);
      req.onupgradeneeded = () => {
        req.result.createObjectStore("kv");
      };
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error);
    });
  }
  async function dbGet(key) {
    const db = await openDb();
    return new Promise((resolve, reject) => {
      const tx = db.transaction("kv", "readonly").objectStore("kv").get(key);
      tx.onsuccess = () => {
        const value = tx.result || null;
        db.close();
        resolve(value);
      };
      tx.onerror = () => {
        db.close();
        reject(tx.error);
      };
    });
  }
  async function dbPut(key, value) {
    const db = await openDb();
    return new Promise((resolve, reject) => {
      const store = db.transaction("kv", "readwrite").objectStore("kv");
      store.put(value, key);
      store.transaction.oncomplete = () => {
        db.close();
        resolve();
      };
      store.transaction.onerror = () => {
        db.close();
        reject(store.transaction.error);
      };
    });
  }

  async function applySeed(newSeed, persist) {
    const kp = nacl.sign.keyPair.fromSeed(newSeed);
    const pub = kp.publicKey;
    const display = await C.seatDisplay(pub);
    const id = await C.seatId(pub);
    const fp = await C.seatFingerprint(pub);
    const key = C.seatKeyBase32(pub);
    // Write first: the page must never show a seat key it has not persisted yet.
    if (persist) await dbPut("seat_seed", Array.from(newSeed));
    seed = newSeed;
    publicKey = pub;
    seatDisplayText = display;
    seatIdText = id;
    seatFingerprintText = fp;
    els.seatKey.textContent = key;
    els.seatChecksum.textContent = seatDisplayText.split("-")[1];
    els.seatDisplay.textContent = seatDisplayText;
    els.seatId.textContent = seatIdText;
    els.seatFingerprint.textContent = seatFingerprintText;
    els.seatExportOut.value = "";
  }

  async function loadSeat() {
    // IndexedDB can be briefly busy right after a reload; retry before giving up.
    for (let attempt = 0; attempt < 12; attempt++) {
      try {
        const stored = await dbGet("seat_seed");
        if (Array.isArray(stored) && stored.length === 32) {
          await applySeed(new Uint8Array(stored), false);
          els.seatMsg.textContent = "seat key loaded from IndexedDB";
          event("seat.loaded");
          return;
        }
      } catch (e) {
        // retry
      }
      await new Promise((resolve) => setTimeout(resolve, 250));
    }
    els.seatMsg.textContent = "no seat key yet";
  }

  async function generateSeat() {
    const s = crypto.getRandomValues(new Uint8Array(32));
    await applySeed(s, true);
    els.seatMsg.textContent = "seat key generated and stored in IndexedDB";
    event("seat.generated");
  }

  async function exportSeed() {
    if (!seed) return;
    els.seatExportOut.value = C.base32Encode(seed, C.B32_UPPER);
    els.seatMsg.textContent = "seed export shown once; hide it when done";
    event("seat.exported");
  }

  function hideExport() {
    els.seatExportOut.value = "";
  }

  async function importSeed() {
    const text = els.seatImportIn.value.trim().toUpperCase();
    els.seatImportIn.value = "";
    if (!/^[A-Z2-7]{52}$/.test(text)) {
      els.seatMsg.textContent = "import rejected: seed must be 52 base32 characters";
      return;
    }
    const bytes = C.base32Decode(text, C.B32_UPPER);
    if (!bytes || bytes.length !== 32 || C.base32Encode(bytes, C.B32_UPPER) !== text) {
      els.seatMsg.textContent = "import rejected: seed format";
      return;
    }
    await applySeed(new Uint8Array(bytes), true);
    els.seatMsg.textContent = "seat seed imported";
    event("seat.imported");
  }

  // ---------------------------------------------------------------- framing (D78)

  function frameBytes(kind, id, payload) {
    const out = new Uint8Array(7 + payload.length);
    out[0] = kind;
    out[1] = (payload.length >>> 24) & 0xff;
    out[2] = (payload.length >>> 16) & 0xff;
    out[3] = (payload.length >>> 8) & 0xff;
    out[4] = payload.length & 0xff;
    out[5] = (id >>> 8) & 0xff;
    out[6] = id & 0xff;
    out.set(payload, 7);
    return out;
  }

  class Framed {
    constructor(sendBytes) {
      this.sendBytes = sendBytes;
      // D91 (contract v0.16): control message ids start at 0x100; kind 0x02 tags 1..255 are
      // stream chunks (substream id 1 = video).
      this.nextId = 0x100;
      this.reasm = null;
      this.lastId = -1;
      this.onJson = () => {};
      this.onStreamChunk = () => {};
    }
    sendJson(text) {
      const payload = C.utf8(text);
      const id = this.nextId;
      this.nextId = this.nextId >= 0xffff ? 0x100 : this.nextId + 1;
      if (payload.length <= 16384) {
        this.sendBytes(frameBytes(0x01, id, payload));
        return;
      }
      for (let o = 0; o < payload.length; o += 16384) {
        this.sendBytes(frameBytes(0x02, id, payload.subarray(o, Math.min(o + 16384, payload.length))));
      }
      this.sendBytes(frameBytes(0x02, id, new Uint8Array(0)));
    }
    onFrame(data) {
      if (data.length < 7) return;
      const kind = data[0] & 0xff;
      const len = ((data[1] << 24) | (data[2] << 16) | (data[3] << 8) | data[4]) >>> 0;
      const id = (data[5] << 8) | data[6];
      if (len > 16384 || data.length !== 7 + len) return;
      const payload = data.subarray(7);
      if (kind === 0x03) return;
      if (kind === 0x01) {
        if (this.reasm) return;
        if (id === this.lastId) return;
        this.lastId = id;
        this.onJson(new TextDecoder().decode(payload));
        return;
      }
      if (kind === 0x02) {
        if (id >= 1 && id <= 255) {
          this.onStreamChunk(id, payload);
          return;
        }
        if (!this.reasm) {
          if (id === this.lastId || payload.length === 0) return;
          this.reasm = { id, chunks: [payload.slice()], size: payload.length };
          return;
        }
        if (id !== this.reasm.id) return;
        if (payload.length === 0) {
          const all = C.concat(...this.reasm.chunks);
          this.lastId = this.reasm.id;
          this.reasm = null;
          this.onJson(new TextDecoder().decode(all));
          return;
        }
        this.reasm.chunks.push(payload.slice());
        this.reasm.size += payload.length;
        if (this.reasm.size > 1048576) this.reasm = null;
      }
    }
  }


  // ---------------------------------------------------------------- video mirror (D91-D98)

  function msgOf(e) {
    return String(e && e.message ? e.message : e);
  }

  function canvasCtx() {
    if (!ctx && els.mirrorCanvas) ctx = els.mirrorCanvas.getContext("2d", { willReadFrequently: true });
    return ctx;
  }

  function layoutContent() {
    if (!video.width || !video.height) return null;
    const scale = Math.min(CANVAS_W / video.width, CANVAS_H / video.height);
    const w = video.width * scale;
    const h = video.height * scale;
    return { x: (CANVAS_W - w) / 2, y: (CANVAS_H - h) / 2, w, h, scale };
  }

  function clearCanvas() {
    const c = canvasCtx();
    if (!c) return;
    c.fillStyle = "#000";
    c.fillRect(0, 0, CANVAS_W, CANVAS_H);
  }

  function stopDecoder() {
    if (decoder) {
      try {
        if (decoder.state !== "closed") decoder.close();
      } catch {}
      decoder = null;
    }
    video.decoderState = "closed";
  }

  function resetVideo() {
    stopDecoder();
    streamFrames.clear();
    lastFrameTimes.length = 0;
    statsLastBytes = 0;
    statsLastAt = 0;
    video = newVideoState();
    clearCanvas();
    if (els.mirrorNotice) els.mirrorNotice.textContent = video.notice;
    if (els.videoStats) els.videoStats.textContent = video.supported ? "video: idle" : "video: WebCodecs VideoDecoder missing";
  }

  function ensureDecoder() {
    if (!video.supported) {
      if (els.mirrorNotice) els.mirrorNotice.textContent = video.notice;
      return false;
    }
    if (decoder) return true;
    try {
      decoder = new VideoDecoder({
        output: onDecodedFrame,
        error: (e) => {
          video.error = "decoder error: " + msgOf(e);
          event("video.decoder_error " + video.error);
          // D98: no keyframe request path; a lost decoder asks the harness to restart the stream.
          if (channelState === "bound" && framed && !video.windowClosing) {
            try {
              framed.sendJson(C.canonicalize({ type: "video.restart" }));
              event("video.restart_requested");
            } catch {}
          }
        },
      });
      return true;
    } catch (e) {
      video.supported = false;
      video.notice = "WebCodecs VideoDecoder could not be created: " + msgOf(e);
      if (els.mirrorNotice) els.mirrorNotice.textContent = video.notice;
      return false;
    }
  }

  function onVideoConfig(msg) {
    if (channelState === "ended" || channelState === "window_expired" || channelState === "window_closed") return;
    if (!video.supported) {
      video.notice = "This browser has no WebCodecs VideoDecoder, so screen mirroring is not available here. Use Chrome or Chromium 94+ with WebCodecs (video).";
      if (els.mirrorNotice) els.mirrorNotice.textContent = video.notice;
      return;
    }
    let desc;
    try {
      desc = C.unb64(String(msg.csd || ""));
    } catch {
      desc = null;
    }
    if (!desc || desc.length < 7) {
      video.error = "video.config has no usable csd";
      event("video.config_error no_csd");
      return;
    }
    const rel = Math.round(performance.now() - connectStartedAt);
    const wasConfigured = video.configured;
    video.captureSource = msg.capture_source || "unknown";
    video.osIndicator = !!msg.os_indicator;
    video.deviceWidth = Number(msg.device_width) || 0;
    video.deviceHeight = Number(msg.device_height) || 0;
    video.maxFps = Number(msg.max_fps) || 0;
    video.maxBitrateBps = Number(msg.max_bitrate_bps) || 0;
    video.codec = msg.codec || "h264";
    video.codecString = msg.codec_string || "";
    video.width = Number(msg.width) || 0;
    video.height = Number(msg.height) || 0;
    if (wasConfigured) video.configChanges += 1;
    else video.firstConfigAtMs = rel;
    video.lastConfigAtMs = rel;
    if (!ensureDecoder()) return;
    try {
      // D95: a video.config change mid-session reconfigures the decoder (no reconnect).
      decoder.configure({
        codec: video.codecString,
        description: desc,
        optimizeForLatency: true,
        hardwareAcceleration: "no-preference",
      });
    } catch (e) {
      video.error = "decoder configure failed: " + msgOf(e);
      event("video.configure_error " + video.error);
      return;
    }
    streamFrames.clear();
    video.configured = true;
    video.decoderState = decoder.state;
    video.notice = wasConfigured
      ? "reconfigured " + video.width + "x" + video.height + " · " + video.codecString
      : "waiting for first frame (" + video.width + "x" + video.height + ")";
    if (els.mirrorNotice) els.mirrorNotice.textContent = video.notice;
    event(
      "video.config " + video.captureSource + " " + video.width + "x" + video.height + " " +
        video.codecString + " csd_bytes=" + desc.length + " device=" + video.deviceWidth + "x" + video.deviceHeight,
    );
    updateVideoStats();
  }

  function onStreamChunk(substreamId, payload) {
    if (substreamId !== 1) return;
    if (channelState !== "bound") {
      // D96: frames that arrive after the window/session closed are counted, never drawn.
      video.framesAfterClose += 1;
      return;
    }
    if (!video.supported || !video.configured) return;
    if (payload.length < 17) {
      video.framesDroppedPage += 1;
      return;
    }
    const flags = payload[0] & 0xff;
    let ptsBig = 0n;
    for (let i = 1; i <= 8; i++) ptsBig = (ptsBig << 8n) | BigInt(payload[i]);
    const ptsUs = Number(ptsBig & 0x1fffffffffffffffn);
    const view = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
    const frameLen = view.getUint32(9);
    const offset = view.getUint32(13);
    const data = payload.subarray(17);
    video.chunksReceived += 1;
    video.bytesReceived += data.length;
    if (frameLen <= 0 || frameLen > 8 * 1024 * 1024) {
      video.framesDroppedPage += 1;
      return;
    }
    let acc = streamFrames.get(1);
    if (offset === 0) {
      acc = { buf: new Uint8Array(frameLen), got: 0, key: (flags & 1) === 1, ptsUs };
      streamFrames.set(1, acc);
    }
    if (!acc || offset !== acc.got || offset + data.length > frameLen) {
      streamFrames.delete(1);
      video.framesDroppedPage += 1;
      return;
    }
    acc.buf.set(data, offset);
    acc.got += data.length;
    if (acc.got === frameLen) {
      streamFrames.delete(1);
      decodeFrame(acc.buf, acc.key, acc.ptsUs);
    }
  }

  function decodeFrame(data, key, ptsUs) {
    if (!decoder || decoder.state !== "configured") {
      video.framesDroppedPage += 1;
      return;
    }
    try {
      decoder.decode(new EncodedVideoChunk({ type: key ? "key" : "delta", timestamp: ptsUs, data }));
      video.framesSubmitted += 1;
    } catch (e) {
      video.framesDroppedPage += 1;
      video.error = "decode submit failed: " + msgOf(e);
    }
  }

  function pushFrameTime(now) {
    lastFrameTimes.push(now);
    const cutoff = now - 1000;
    while (lastFrameTimes.length && lastFrameTimes[0] < cutoff) lastFrameTimes.shift();
    video.fps = lastFrameTimes.length;
  }

  function onDecodedFrame(frame) {
    if (channelState === "ended" || channelState === "window_expired" || channelState === "window_closed") {
      // D93: a frame that was already in the decoder queue when the session ended or the window
      // closed is not shown or counted; the stream is stopped.
      try {
        frame.close();
      } catch {}
      return;
    }
    video.framesDecoded += 1;
    const now = performance.now();
    const rel = Math.round(now - connectStartedAt);
    if (video.firstFrameAtMs === null) {
      video.firstFrameAtMs = rel;
      event("video.first_frame ms=" + rel + " " + video.width + "x" + video.height + " " + video.codecString);
    }
    video.lastFrameAtMs = rel;
    pushFrameTime(now);
    const c = canvasCtx();
    const r = layoutContent();
    if (c && r) {
      c.fillStyle = "#000";
      c.fillRect(0, 0, CANVAS_W, CANVAS_H);
      try {
        c.drawImage(frame, r.x, r.y, r.w, r.h);
      } catch (e) {
        video.error = "draw failed: " + msgOf(e);
      }
    }
    try {
      frame.close();
    } catch {}
    if (!video.canvasNonUniform && (video.framesDecoded <= 30 || video.framesDecoded % 10 === 0)) checkCanvas();
    if (video.notice !== "live") {
      video.notice = "live";
      if (els.mirrorNotice) {
        els.mirrorNotice.textContent =
          "live " + video.width + "x" + video.height + " · " + video.codecString + " · " + video.captureSource;
      }
    }
    updateVideoStats();
  }

  function checkCanvas() {
    const c = canvasCtx();
    const r = layoutContent();
    if (!c || !r) return;
    video.canvasChecked += 1;
    const x = Math.max(0, Math.floor(r.x));
    const y = Math.max(0, Math.floor(r.y));
    const w = Math.max(1, Math.floor(r.w));
    const h = Math.max(1, Math.floor(r.h));
    let d;
    try {
      d = c.getImageData(x, y, w, h).data;
    } catch (e) {
      return;
    }
    const step = Math.max(1, Math.floor(d.length / 4 / 4096)) * 4;
    let min = 255;
    let max = 0;
    let n = 0;
    let sum = 0;
    let sum2 = 0;
    for (let i = 0; i + 2 < d.length; i += step) {
      const lum = (d[i] * 77 + d[i + 1] * 150 + d[i + 2] * 29) >> 8;
      if (lum < min) min = lum;
      if (lum > max) max = lum;
      sum += lum;
      sum2 += lum * lum;
      n += 1;
    }
    if (n < 20) return;
    const mean = sum / n;
    const variance = sum2 / n - mean * mean;
    if (max - min > video.canvasRange) video.canvasRange = max - min;
    if (variance > video.canvasVariance) video.canvasVariance = Math.round(variance * 10) / 10;
    if (max - min > 24 && variance > 12) video.canvasNonUniform = true;
  }

  function updateVideoStats() {
    if (decoder) {
      video.decoderState = decoder.state;
      video.decoderQueueSize = decoder.decodeQueueSize || 0;
    }
    if (!els.videoStats) return;
    let text;
    if (!video.supported) {
      text = "video: WebCodecs VideoDecoder missing (no mirror in this browser)";
    } else if (!video.configured) {
      text = "video: waiting for video.config";
    } else {
      text = "fps " + video.fps + " · " + (video.avgBitrateBps / 1e6).toFixed(2) + " Mbit/s · frames " +
        video.framesDecoded + " · dropped " + video.framesDroppedPage + " · decoder queue " + video.decoderQueueSize +
        " · " + video.width + "x" + video.height + " " + video.codecString;
    }
    els.videoStats.textContent = text;
  }

  function statsTick() {
    const now = performance.now();
    if (video.configured) {
      const dt = statsLastAt > 0 ? (now - statsLastAt) / 1000 : 0.5;
      const dBytes = Math.max(0, video.bytesReceived - statsLastBytes);
      if (statsLastAt > 0 && dt > 0) {
        const inst = (dBytes * 8) / dt;
        video.avgBitrateBps = video.avgBitrateBps === 0 ? inst : Math.round(video.avgBitrateBps * 0.6 + inst * 0.4);
      }
      statsLastBytes = video.bytesReceived;
      statsLastAt = now;
      const cutoff = now - 1000;
      while (lastFrameTimes.length && lastFrameTimes[0] < cutoff) lastFrameTimes.shift();
      video.fps = lastFrameTimes.length;
      updateVideoStats();
    }
  }

  function onWindowClosing(reason) {
    if (video.windowClosing) return;
    armDeadlinePerf = 0;
    const rel = Math.round(performance.now() - connectStartedAt);
    video.windowClosing = { reason, atMs: rel, atEpochMs: Date.now(), perfMs: performance.now() };
    video.framesAtClose = video.framesDecoded;
    video.bytesAtClose = video.bytesReceived;
    streamFrames.clear();
    stopDecoder();
    const text =
      reason === "window_expired"
        ? "The arm window expired. The stream stopped. Re-arm the harness to continue."
        : "The arm window closed (" + reason + "). The stream stopped. Re-arm the harness to continue.";
    video.notice = text;
    if (els.mirrorNotice) els.mirrorNotice.textContent = text;
    channelState = reason === "window_expired" ? "window_expired" : "window_closed";
    els.channelStatus.textContent = "channel: closed (" + reason + ")";
    setState(channelState);
    updateVideoStats();
    renderDiagnostics();
    event("window.closing reason=" + reason + " ms=" + rel);
  }

  // ---------------------------------------------------------------- diagnostics (D99)

  function diagConnState() {
    if (pageState === "connecting") return "connecting";
    if (channelState === "bound") return "bound";
    if (channelState === "open") return "open, not bound";
    if (channelState === "ended") return "ended";
    if (channelState === "window_expired") return "window expired";
    if (channelState === "window_closed") return "window closed";
    return "not connected";
  }

  function armSecondsLeftNow() {
    if (armDeadlinePerf === null) return null;
    return Math.max(0, Math.ceil((armDeadlinePerf - performance.now()) / 1000));
  }

  function renderDiagnostics() {
    diag.connState = diagConnState();
    const armLeft = armSecondsLeftNow();
    if (els.diagConn) els.diagConn.textContent = diag.connState;
    if (els.diagPath) els.diagPath.textContent = diag.path === "unknown" ? "no path yet" : diag.path;
    if (els.diagPair) {
      els.diagPair.textContent =
        diag.pairType === "unknown"
          ? "none"
          : diag.pairType + " (local " + (diag.localType || "?") + ", remote " + (diag.remoteType || "?") + ")";
    }
    if (els.diagBytes) els.diagBytes.textContent = diag.bytesSent + " / " + diag.bytesReceived;
    if (els.diagRtt) els.diagRtt.textContent = diag.rttMs === null ? "n/a" : diag.rttMs + " ms";
    if (els.diagArm) els.diagArm.textContent = armLeft === null ? "no window" : armLeft + " s";
  }

  async function refreshDiagnostics() {
    if (!pc || diagBusy) return;
    diagBusy = true;
    try {
      const stats = await pc.getStats();
      if (!stats || typeof stats.forEach !== "function") return;
      let transport = null;
      let pair = null;
      stats.forEach((s) => {
        if (s.type === "transport") transport = s;
      });
      const get = (id) => (typeof stats.get === "function" ? stats.get(id) : null);
      if (transport && transport.selectedCandidatePairId) pair = get(transport.selectedCandidatePairId) || null;
      if (!pair) {
        stats.forEach((s) => {
          if (pair || s.type !== "candidate-pair") return;
          if ((s.nominated === true || s.selected === true) && (s.state === "succeeded" || !s.state)) pair = s;
        });
      }
      if (!pair) {
        stats.forEach((s) => {
          if (pair || s.type !== "candidate-pair") return;
          if (s.state === "succeeded") pair = s;
        });
      }
      if (!pair) return;
      const local = pair.localCandidateId ? get(pair.localCandidateId) : null;
      const remote = pair.remoteCandidateId ? get(pair.remoteCandidateId) : null;
      const localType = local && local.candidateType ? local.candidateType : null;
      const remoteType = remote && remote.candidateType ? remote.candidateType : null;
      const types = [localType, remoteType].filter(Boolean);
      let pairType = "unknown";
      if (types.length) {
        if (types.includes("relay")) pairType = "relay";
        else if (types.includes("srflx")) pairType = "srflx";
        else if (types.includes("prflx")) pairType = "prflx";
        else if (types.every((t) => t === "host")) pairType = "host";
      }
      diag.pairType = pairType;
      diag.localType = localType;
      diag.remoteType = remoteType;
      diag.path = pairType === "relay" ? "RELAYED" : pairType === "unknown" ? "unknown" : "DIRECT";
      if (typeof pair.bytesSent === "number") diag.bytesSent = pair.bytesSent;
      if (typeof pair.bytesReceived === "number") diag.bytesReceived = pair.bytesReceived;
      if (typeof pair.currentRoundTripTime === "number" && isFinite(pair.currentRoundTripTime)) {
        diag.rttMs = Math.round(pair.currentRoundTripTime * 1000);
      }
      diag.statsReads += 1;
      diag.updatedAtMs = Math.round(performance.now() - connectStartedAt);
    } catch {
      // stats are best effort; keep the last values
    } finally {
      diagBusy = false;
    }
  }

  function diagTick() {
    renderDiagnostics();
    refreshDiagnostics();
  }

  function canvasToDevice(clientX, clientY) {
    const rect = els.mirrorCanvas.getBoundingClientRect();
    const content = layoutContent();
    if (!rect.width || !rect.height || !content || !video.deviceWidth || !video.deviceHeight) return null;
    const px = (clientX - rect.left) * (CANVAS_W / rect.width);
    const py = (clientY - rect.top) * (CANVAS_H / rect.height);
    const vx = (px - content.x) / content.scale;
    const vy = (py - content.y) / content.scale;
    if (vx < 0 || vy < 0 || vx > video.width || vy > video.height) return null;
    const dx = Math.round((vx / video.width) * video.deviceWidth);
    const dy = Math.round((vy / video.height) * video.deviceHeight);
    return {
      x: Math.max(0, Math.min(video.deviceWidth - 1, dx)),
      y: Math.max(0, Math.min(video.deviceHeight - 1, dy)),
    };
  }

  function deviceToCanvas(dx, dy) {
    const content = layoutContent();
    const rect = els.mirrorCanvas.getBoundingClientRect();
    if (!content || !rect.width || !video.deviceWidth || !video.deviceHeight) return null;
    const px = content.x + (dx / video.deviceWidth) * video.width * content.scale;
    const py = content.y + (dy / video.deviceHeight) * video.height * content.scale;
    return {
      x: rect.left + px * (rect.width / CANVAS_W),
      y: rect.top + py * (rect.height / CANVAS_H),
      inside: px >= content.x && px <= content.x + content.w && py >= content.y && py <= content.y + content.h,
    };
  }

  async function sendInput(command, params) {
    if (channelState !== "bound") return;
    inputState.lastCommand = command;
    const inputStartedAt = performance.now();
    try {
      const res = await sendCommand(command, "input_automation", params, 20000);
      inputState.lastStatus = res.status;
      inputState.lastError = res.error_code || null;
      inputState.lastAtMs = Math.round(performance.now() - connectStartedAt);
      inputState.lastRoundTripMs = Math.round(performance.now() - inputStartedAt);
      inputState.count += 1;
      event("input.sent " + command + " status=" + res.status + " error=" + (res.error_code || "none") + " rtt_ms=" + inputState.lastRoundTripMs);
    } catch (e) {
      inputState.lastStatus = "timeout";
      inputState.lastError = msgOf(e);
      inputState.lastRoundTripMs = Math.round(performance.now() - inputStartedAt);
      event("input.error " + command + " " + inputState.lastError);
    }
  }

  let pointerDown = null;

  async function sendCampaign(which) {
    if (channelState !== "bound") return;
    const command = which === "hold" ? "campaign.hold" : "campaign.resume";
    try {
      const res = await sendCommand(command, "campaign", {}, 20000);
      if (which === "hold") {
        campaignState.holdStatus = res.status;
        campaignState.holdError = res.error_code || null;
      } else {
        campaignState.resumeStatus = res.status;
        campaignState.resumeError = res.error_code || null;
      }
      event("command.result " + command + " status=" + res.status + " error=" + (res.error_code || "none"));
    } catch (e) {
      if (which === "hold") {
        campaignState.holdStatus = "timeout";
        campaignState.holdError = msgOf(e);
      } else {
        campaignState.resumeStatus = "timeout";
        campaignState.resumeError = msgOf(e);
      }
      fail(msgOf(e));
    }
  }

  // ---------------------------------------------------------------- presence roster (D105-D107, Slice 22)

  function rosterRowsNow() {
    return C.rosterEntries(rosterMap, Date.now());
  }

  function renderRoster() {
    const now = Date.now();
    const rows = C.rosterEntries(rosterMap, now);
    els.rosterRows.innerHTML = "";
    for (const row of rows) {
      const tr = document.createElement("tr");
      tr.setAttribute("data-testid", "roster-row-" + row.device_id);
      tr.setAttribute("data-device-id", row.device_id);
      tr.className = "roster-row" + (row.stale ? " stale" : "") + (rosterSelected === row.device_id ? " selected" : "");
      const tdId = document.createElement("td");
      tdId.textContent = row.device_id;
      const tdState = document.createElement("td");
      tdState.textContent = row.stale ? row.state + " (grey)" : row.state;
      const tdSeen = document.createElement("td");
      tdSeen.textContent = Math.round(row.age_ms / 1000) + " s ago";
      tr.appendChild(tdId);
      tr.appendChild(tdState);
      tr.appendChild(tdSeen);
      tr.addEventListener("click", () => {
        connectUnattended(row.device_id).catch((e) => fail(String(e && e.message ? e.message : e)));
      });
      els.rosterRows.appendChild(tr);
    }
    for (const id of Object.keys(rosterMap)) {
      if (now - rosterMap[id].lastSeenMs > C.ROSTER_REMOVE_MS) delete rosterMap[id];
    }
  }

  function closePresence() {
    try {
      if (presenceWs) presenceWs.close();
    } catch {}
    presenceWs = null;
    presenceOpen = false;
  }

  async function openRoster() {
    const inventory = (els.inventoryId.value || "").trim().toLowerCase();
    if (!C.inventoryIdBytes(inventory)) {
      els.rosterMsg.textContent = "inventory id invalid (26 lowercase base32 characters)";
      return;
    }
    const signalUrl = els.signalUrl.value.trim().replace(/\/$/, "");
    if (!validSignalUrl(signalUrl)) {
      els.rosterMsg.textContent = "signalling URL must be wss:// or ws://127.0.0.1";
      return;
    }
    closePresence();
    inventoryIdText = inventory;
    presenceRoomId = await C.presenceRoom(inventory);
    els.rosterMsg.textContent = "opening presence room";
    const wsRef = new WebSocket(signalUrl + "/room/" + presenceRoomId);
    presenceWs = wsRef;
    wsRef.onopen = () => {
      presenceOpen = true;
      presenceConnects += 1;
      els.rosterMsg.textContent = "listening for devices";
      event("presence.open room_len=" + presenceRoomId.length);
    };
    wsRef.onmessage = (ev) => {
      let msg;
      try {
        msg = JSON.parse(ev.data);
      } catch {
        return;
      }
      if (msg.type === "presence" && typeof msg.device_id === "string") {
        const state = msg.state === "busy" ? "busy" : "idle";
        if (rosterFirstSeenAt === null) rosterFirstSeenAt = Date.now();
        rosterMap[msg.device_id] = { state, lastSeenMs: Date.now() };
        event("presence.seen device=" + msg.device_id + " state=" + state);
        renderRoster();
        return;
      }
      if (msg.type === "bye") {
        lastPresenceBye = msg.reason || "bye";
        presenceByes.push(lastPresenceBye);
        event("presence.bye " + lastPresenceBye);
        if (pendingUnattended && pageState === "connecting" && !offerHandled && /unknown_knocker|session_active|arm_consumed/.test(lastPresenceBye)) {
          fail("refused: " + lastPresenceBye);
        }
      }
    };
    wsRef.onclose = () => {
      if (presenceWs !== wsRef) return;
      presenceOpen = false;
      els.rosterMsg.textContent = "presence socket closed";
    };
    wsRef.onerror = () => {
      if (presenceWs === wsRef) els.rosterMsg.textContent = "presence socket error";
    };
  }

  async function connectUnattended(targetDeviceId) {
    if (pageState === "connecting" || channelState === "bound" || channelState === "open") return;
    if (!presenceWs || presenceWs.readyState !== WebSocket.OPEN) {
      fail("roster is not open");
      return;
    }
    lastError = null;
    lastResult = null;
    boundMs = null;
    firstStateMs = null;
    deviceId = null;
    campaignId = null;
    boundSeatId = null;
    offerHandled = false;
    offerWaiters = [];
    pendingResults = new Map();
    resetVideo();
    inputState = { lastCommand: null, lastStatus: null, lastError: null, lastAtMs: null, lastRoundTripMs: null, count: 0 };
    diag = newDiagState();
    armDeadlinePerf = null;
    renderDiagnostics();
    campaignState = { holdStatus: null, holdError: null, resumeStatus: null, resumeError: null };
    if (!seed || !publicKey) {
      fail("no seat key: generate or import one first");
      return;
    }
    const signalUrl = els.signalUrl.value.trim().replace(/\/$/, "");
    if (!validSignalUrl(signalUrl)) {
      fail("signalling URL must be wss:// or ws://127.0.0.1");
      return;
    }
    if (!resolveIceServers()) return;
    const inventory = inventoryIdText || (els.inventoryId.value || "").trim().toLowerCase();
    const windowMin = C.clampWindowMinutes(els.rosterWindowMin.value);
    rosterSelected = targetDeviceId;
    pendingUnattended = { deviceId: targetDeviceId, windowMin, inventory };
    unattendedSession = true;
    renderRoster();
    setState("connecting");
    els.connectMsg.textContent = "knocking " + targetDeviceId;
    try {
      currentRoom = await C.sessionRoomV3(inventory, targetDeviceId);
    } catch (e) {
      fail(String(e && e.message ? e.message : e));
      return;
    }
    connectStartedAt = performance.now();
    event("connect.started room_len=" + currentRoom.length + " unattended=true");
    try {
      ws = new WebSocket(signalUrl + "/room/" + currentRoom);
    } catch (e) {
      fail("websocket failed: " + String(e && e.message ? e.message : e));
      return;
    }
    ws.onopen = async () => {
      try {
        const knock = await C.buildPresenceKnock(seed, seatIdText, presenceRoomId, targetDeviceId, windowMin, null);
        presenceWs.send(JSON.stringify(knock));
        event("knock.presence.sent device=" + targetDeviceId + " window_min=" + windowMin);
        offerWaiters.forEach((w) => w());
        if (offerTimer) clearTimeout(offerTimer);
        offerTimer = setTimeout(() => {
          if (!offerHandled && pageState === "connecting") {
            fail("no offer: device did not answer the knock in time");
            closeTransport();
          }
        }, 10000);
      } catch (e) {
        fail("knock failed: " + String(e && e.message ? e.message : e));
      }
    };
    ws.onmessage = (ev) => {
      let msg;
      try {
        msg = JSON.parse(ev.data);
      } catch {
        return;
      }
      handleSignal(msg).catch((e) => fail("signal error: " + String(e && e.message ? e.message : e)));
    };
    ws.onclose = () => {
      if (channelState === "bound" || channelState === "open") {
        if (channelState !== "ended") {
          channelState = "closed";
          els.channelStatus.textContent = "channel: closed (signalling socket closed)";
          event("signalling.closed");
          updateButtons();
        }
      } else if (pageState === "connecting") {
        fail("signalling socket closed before the channel opened");
      }
    };
    ws.onerror = () => {
      if (pageState === "connecting") els.connectMsg.textContent = "signalling socket error";
    };
  }

  // Test hook: send a presence knock for the selected device while a session is active (D109).
  async function sendPresenceKnock() {
    if (!presenceWs || presenceWs.readyState !== WebSocket.OPEN || !seed) return false;
    const device = (pendingUnattended && pendingUnattended.deviceId) || rosterSelected;
    if (!device) return false;
    const windowMin = C.clampWindowMinutes(els.rosterWindowMin.value);
    const knock = await C.buildPresenceKnock(seed, seatIdText, presenceRoomId, device, windowMin, null);
    presenceWs.send(JSON.stringify(knock));
    event("knock.presence.sent device=" + device + " window_min=" + windowMin + " while_active=true");
    return true;
  }

  // ---------------------------------------------------------------- signalling / WebRTC

  function loadIceInput() {
    try {
      const saved = window.localStorage.getItem("ldah_ice_servers");
      if (saved) els.iceServersInput.value = saved;
    } catch {}
  }

  function resolveIceServers() {
    const parsed = C.parseIceServers(els.iceServersInput ? els.iceServersInput.value : "");
    if (!parsed.ok) {
      fail("ICE servers invalid: " + parsed.error);
      return null;
    }
    activeIceServers = parsed.servers;
    iceState = {
      entries: parsed.entries,
      turn: parsed.turn,
      default: parsed.default,
      source: parsed.default ? "default" : "configured",
    };
    try {
      const raw = (els.iceServersInput.value || "").trim();
      if (raw) window.localStorage.setItem("ldah_ice_servers", raw);
      else window.localStorage.removeItem("ldah_ice_servers");
    } catch {}
    event("ice.config entries=" + parsed.entries + " turn=" + parsed.turn + " default=" + parsed.default);
    return parsed;
  }

  function validSignalUrl(url) {
    const m = /^(wss?):\/\/([^/?#]+)(\/[^?#]*)?$/.exec(url);
    if (!m) return false;
    if (m[1] === "ws") {
      const host = m[2].split(":")[0];
      return host === "127.0.0.1" || host === "localhost";
    }
    return true;
  }

  function waitIce(peer, timeoutMs) {
    return new Promise((resolve) => {
      if (peer.iceGatheringState === "complete") return resolve();
      let done = false;
      const finish = () => {
        if (!done) {
          done = true;
          resolve();
        }
      };
      const timer = setTimeout(finish, timeoutMs || 2500);
      peer.addEventListener("icegatheringstatechange", () => {
        if (peer.iceGatheringState === "complete") {
          clearTimeout(timer);
          finish();
        }
      });
    });
  }

  function sendSignal(obj) {
    if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(obj));
  }

  function closeTransport() {
    try {
      if (dc) dc.close();
    } catch {}
    try {
      if (pc) pc.close();
    } catch {}
    try {
      if (ws) ws.close();
    } catch {}
    dc = null;
    pc = null;
    ws = null;
    framed = null;
  }

  async function connect() {
    if (pageState === "connecting" || channelState === "bound" || channelState === "open") return;
    lastError = null;
    lastResult = null;
    boundMs = null;
    firstStateMs = null;
    deviceId = null;
    campaignId = null;
    boundSeatId = null;
    offerHandled = false;
    offerWaiters = [];
    pendingResults = new Map();
    resetVideo();
    inputState = { lastCommand: null, lastStatus: null, lastError: null, lastAtMs: null, lastRoundTripMs: null, count: 0 };
    diag = newDiagState();
    armDeadlinePerf = null;
    renderDiagnostics();
    campaignState = { holdStatus: null, holdError: null, resumeStatus: null, resumeError: null };
    pendingUnattended = null;
    unattendedSession = false;
    rosterSelected = null;
    renderRoster();
    setState("connecting");
    els.connectMsg.textContent = "connecting";
    if (!seed || !publicKey) {
      fail("no seat key: generate or import one first");
      return;
    }
    const arm = C.armCodeParse(els.armCode.value);
    if (!arm) {
      fail("arm code invalid (12 base32 characters, XXXX-XXXX-XXXX)");
      return;
    }
    const signalUrl = els.signalUrl.value.trim().replace(/\/$/, "");
    if (!validSignalUrl(signalUrl)) {
      fail("signalling URL must be wss:// or ws://127.0.0.1");
      return;
    }
    if (!resolveIceServers()) return;
    currentRoom = await C.roomId(arm.bytes, publicKey);
    const wsUrl = signalUrl + "/room/" + currentRoom;
    connectStartedAt = performance.now();
    event("connect.started room_len=" + currentRoom.length);
    try {
      ws = new WebSocket(wsUrl);
    } catch (e) {
      fail("websocket failed: " + String(e && e.message ? e.message : e));
      return;
    }
    ws.onopen = async () => {
      try {
        const knock = await C.buildKnock(seed, seatIdText, currentRoom, null);
        sendSignal(knock);
        event("knock.sent");
        offerWaiters.forEach((w) => w());
        if (offerTimer) clearTimeout(offerTimer);
        offerTimer = setTimeout(() => {
          if (!offerHandled && pageState === "connecting") {
            fail("no offer: harness did not answer in time (arm code consumed or window closed)");
            closeTransport();
          }
        }, 8000);
      } catch (e) {
        fail("knock failed: " + String(e && e.message ? e.message : e));
      }
    };
    ws.onmessage = (ev) => {
      let msg;
      try {
        msg = JSON.parse(ev.data);
      } catch {
        return;
      }
      handleSignal(msg).catch((e) => fail("signal error: " + String(e && e.message ? e.message : e)));
    };
    ws.onclose = () => {
      if (channelState === "bound" || channelState === "open") {
        if (channelState !== "ended") {
          channelState = "closed";
          els.channelStatus.textContent = "channel: closed (signalling socket closed)";
          event("signalling.closed");
          updateButtons();
        }
      } else if (pageState === "connecting") {
        fail("signalling socket closed before the channel opened");
      }
    };
    ws.onerror = () => {
      if (pageState === "connecting") els.connectMsg.textContent = "signalling socket error";
    };
  }

  async function handleSignal(msg) {
    if (msg.type === "bye") {
      event("signal.bye " + (msg.reason || ""));
      if (channelState !== "bound" && channelState !== "open" && pageState === "connecting") {
        fail("refused: " + (msg.reason || "bye"));
      }
      return;
    }
    if (msg.type === "offer") {
      if (offerHandled) return;
      if (msg.room !== currentRoom) return;
      offerHandled = true;
      if (offerTimer) clearTimeout(offerTimer);
      await handleOffer(msg);
      return;
    }
  }

  async function handleOffer(offer) {
    const hPub = offer.harness_pub ? C.unb64(offer.harness_pub) : null;
    const expectedFp = C.fingerprintFromSdp(offer.sdp);
    if (!hPub || hPub.length !== 32 || !expectedFp) {
      fail("offer is missing harness_pub or fingerprint");
      return;
    }
    if (pendingUnattended) {
      // D106: unattended offers carry no arm proof. The DTLS fingerprint binding is the
      // proof; the offer must name the knocked device_id and match SHA-256(harness_pub).
      const wanted = pendingUnattended.deviceId;
      const derived = await C.deviceIdForPublicKey(hPub);
      if (offer.device_id !== wanted || derived !== wanted) {
        fail("offer_device_mismatch: offer does not belong to the knocked device");
        return;
      }
      event("offer.device_verified device=" + wanted + " harness_fp=" + expectedFp.slice(0, 8));
    } else {
      const arm = C.armCodeParse(els.armCode.value);
      const hProof = offer.harness_proof ? C.unb64(offer.harness_proof) : null;
      if (!arm || !hProof) {
        fail("offer is missing arm proof or fingerprint");
        return;
      }
      const expectedProof = await C.armProof(arm.bytes, hPub, currentRoom);
      if (!C.equalBytes(expectedProof, hProof)) {
        fail("harness_proof_invalid: the offer does not know this arm code");
        return;
      }
      event("offer.proof_verified harness_fp=" + expectedFp.slice(0, 8));
    }
    harnessFp = expectedFp;
    harnessPub = hPub;
    offerNonceB64 = offer.nonce;
    const iceForPeer = activeIceServers || C.parseIceServers(null).servers;
    pc = new RTCPeerConnection({ iceServers: iceForPeer });
    pc.ondatachannel = (ev) => {
      dc = ev.channel;
      if (dc.label !== "ldah/ctrl") {
        fail("data channel label is " + dc.label);
        return;
      }
      dc.binaryType = "arraybuffer";
      framed = new Framed((bytes) => {
        if (dc && dc.readyState === "open") dc.send(bytes);
      });
      framed.onJson = (text) => onControl(text);
      framed.onStreamChunk = (id, payload) => onStreamChunk(id, payload);
      dc.onmessage = (m) => {
        const data = m.data instanceof ArrayBuffer ? new Uint8Array(m.data) : new Uint8Array(m.data.buffer);
        framed.onFrame(data);
      };
      dc.onopen = () => onChannelOpen();
      dc.onclose = () => onChannelClosed();
    };
    pc.onconnectionstatechange = () => {
      if (pc && (pc.connectionState === "failed" || pc.connectionState === "disconnected")) {
        if (pageState === "connecting") fail("ice failed: " + pc.connectionState);
      }
    };
    await pc.setRemoteDescription({ type: "offer", sdp: offer.sdp });
    const answer = await pc.createAnswer();
    await pc.setLocalDescription(answer);
    await waitIce(pc, 2500);
    const answerSdp = pc.localDescription.sdp;
    const peerFp = C.fingerprintFromSdp(answerSdp);
    if (!peerFp) {
      fail("answer SDP has no fingerprint");
      return;
    }
    const nonce = C.unb64(offerNonceB64);
    const transcript = C.sessionTranscript(C.PROTOCOL_ID, peerFp, harnessFp, nonce);
    const sig = C.sign(seed, transcript);
    sendSignal({
      type: "answer",
      room: currentRoom,
      nonce: offerNonceB64,
      sdp: answerSdp,
      sig: C.b64(sig),
    });
    event(
      "answer.sent ice_servers=" + iceState.entries + " turn=" + iceState.turn +
        (iceState.default ? " default=1" : ""),
    );
  }

  function onChannelOpen() {
    channelState = "open";
    els.channelStatus.textContent = "channel: open, waiting for harness binding";
    event("channel.open label=ldah/ctrl");
    renderDiagnostics();
    updateButtons();
  }

  function onChannelClosed() {
    if (video.windowClosing) {
      els.channelStatus.textContent = "channel: closed (" + video.windowClosing.reason + ")";
      updateButtons();
      return;
    }
    if (channelState === "ended") return;
    channelState = "closed";
    els.channelStatus.textContent = "channel: closed";
    event("channel.closed");
    setState("ended");
    renderDiagnostics();
    updateButtons();
  }

  async function onControl(text) {
    let msg;
    try {
      msg = JSON.parse(text);
    } catch {
      return;
    }
    if (msg.type === "binding") {
      const nonce = C.unb64(offerNonceB64 || "");
      const answerFp = pc && pc.localDescription ? C.fingerprintFromSdp(pc.localDescription.sdp) : null;
      if (!answerFp || !harnessPub || !harnessFp) {
        fail("binding without offer context");
        return;
      }
      const transcript = C.sessionTranscript(C.PROTOCOL_ID, harnessFp, answerFp, nonce);
      const sig = msg.sig ? C.unb64(msg.sig) : new Uint8Array(0);
      if (msg.nonce !== offerNonceB64 || msg.transport !== "p2p" || !C.verify(harnessPub, transcript, sig)) {
        fail("harness binding signature does not verify");
        return;
      }
      boundMs = Math.round(performance.now() - connectStartedAt);
      channelState = "bound";
      deviceId = msg.device_id || null;
      campaignId = msg.campaign_id || null;
      boundSeatId = msg.seat_id || seatIdText;
      els.armCode.value = "";
      els.channelStatus.textContent = "channel: open, bound to " + (boundSeatId || seatIdText);
      els.connectMsg.textContent = "connected";
      setState("bound");
      event("binding.verified ms=" + boundMs);
      // D99: the harness sends the remaining armed-window time; the page counts down locally.
      const remaining = Number(msg.window_remaining_ms);
      if (isFinite(remaining) && remaining > 0) {
        armDeadlinePerf = performance.now() + remaining;
        event("window.arm remaining_ms=" + Math.round(remaining));
      } else {
        armDeadlinePerf = null;
      }
      renderDiagnostics();
      updateButtons();
      return;
    }
    if (msg.type === "video.config") {
      onVideoConfig(msg);
      return;
    }
    if (msg.type === "window.closing") {
      onWindowClosing(msg.reason || "window_closed");
      return;
    }
    if (msg.type === "command_result") {
      lastResult = msg;
      const waiter = pendingResults.get(msg.command_id);
      if (waiter) {
        pendingResults.delete(msg.command_id);
        waiter(msg);
      }
      return;
    }
  }

  function sendCommand(command, family, params, timeoutMs) {
    return C.makeEnvelope({
      seed,
      seatId: boundSeatId || seatIdText,
      deviceId: deviceId || "",
      campaignId: campaignId || "",
      command,
      family,
      params,
      sessionId: "web-session-1",
      approvalRefs: [],
    }).then(({ commandId, message }) => {
      return new Promise((resolve, reject) => {
        const timer = setTimeout(() => {
          pendingResults.delete(commandId);
          reject(new Error("timeout waiting for command_result " + command));
        }, timeoutMs || 10000);
        pendingResults.set(commandId, (result) => {
          clearTimeout(timer);
          resolve(result);
        });
        framed.sendJson(message);
        event("command.sent " + command);
      });
    });
  }

  async function readState() {
    if (channelState !== "bound") return;
    stateRequestedAt = performance.now();
    try {
      const res = await sendCommand("state.get", "state_inventory", {});
      if (firstStateMs === null) firstStateMs = Math.round(performance.now() - stateRequestedAt);
      els.stateBlock.textContent = JSON.stringify(res.data !== null && res.data !== undefined ? res.data : res, null, 2);
      els.resultBlock.textContent = JSON.stringify({ command: "state.get", status: res.status, error_code: res.error_code }, null, 2);
      event("command.result state.get status=" + res.status + " ms=" + (firstStateMs === null ? "" : firstStateMs));
    } catch (e) {
      fail(String(e && e.message ? e.message : e));
    }
  }

  async function runDenied() {
    if (channelState !== "bound") return;
    try {
      const res = await sendCommand("app.uninstall", "app_management", { package: "com.example.tool" });
      els.resultBlock.textContent = JSON.stringify({ command: "app.uninstall", status: res.status, error_code: res.error_code }, null, 2);
      event("command.result app.uninstall status=" + res.status + " error=" + (res.error_code || "none"));
    } catch (e) {
      fail(String(e && e.message ? e.message : e));
    }
  }

  function endSession() {
    if (!ws && !dc) return;
    sendSignal({ type: "bye", room: currentRoom, reason: "controller_closed" });
    channelState = "ended";
    armDeadlinePerf = 0;
    pendingUnattended = null;
    rosterSelected = null;
    unattendedSession = false;
    renderRoster();
    event("session.end controller_closed");
    renderDiagnostics();
    video.framesAtClose = video.framesDecoded;
    video.bytesAtClose = video.bytesReceived;
    streamFrames.clear();
    stopDecoder();
    video.notice = "Session ended. The stream stopped.";
    if (els.mirrorNotice) els.mirrorNotice.textContent = video.notice;
    updateVideoStats();
    closeTransport();
    els.channelStatus.textContent = "channel: ended";
    els.connectMsg.textContent = "session ended";
    setState("ended");
    updateButtons();
  }

  // ---------------------------------------------------------------- wiring

  els.seatGenerateBtn.addEventListener("click", () => generateSeat().catch((e) => fail(String(e))));
  els.seatExportBtn.addEventListener("click", () => exportSeed().catch((e) => fail(String(e))));
  els.seatHideExportBtn.addEventListener("click", hideExport);
  els.seatImportBtn.addEventListener("click", () => importSeed().catch((e) => fail(String(e))));
  els.connectBtn.addEventListener("click", () => connect().catch((e) => fail(String(e))));
  els.stateBtn.addEventListener("click", () => readState());
  els.deniedBtn.addEventListener("click", () => runDenied());
  els.campaignHoldBtn.addEventListener("click", () => sendCampaign("hold"));
  els.campaignResumeBtn.addEventListener("click", () => sendCampaign("resume"));
  els.endSessionBtn.addEventListener("click", endSession);
  els.rosterConnectBtn.addEventListener("click", () => openRoster().catch((e) => fail(String(e && e.message ? e.message : e))));
  els.mirrorCanvas.addEventListener("pointerdown", (ev) => {
    if (channelState !== "bound") return;
    pointerDown = { x: ev.clientX, y: ev.clientY, t: performance.now() };
    try {
      els.mirrorCanvas.setPointerCapture(ev.pointerId);
    } catch {}
    ev.preventDefault();
  });
  els.mirrorCanvas.addEventListener("pointermove", (ev) => {
    if (pointerDown) ev.preventDefault();
  });
  els.mirrorCanvas.addEventListener("pointerup", (ev) => {
    if (!pointerDown) return;
    const p = pointerDown;
    pointerDown = null;
    const a = canvasToDevice(p.x, p.y);
    const b = canvasToDevice(ev.clientX, ev.clientY);
    if (!a || !b) {
      event("input.outside");
      return;
    }
    const dist = Math.hypot(ev.clientX - p.x, ev.clientY - p.y);
    if (dist < 8) {
      sendInput("input.tap", { x: a.x, y: a.y });
    } else {
      const dur = Math.max(50, Math.min(2000, Math.round(performance.now() - p.t)));
      sendInput("input.swipe", { x1: a.x, y1: a.y, x2: b.x, y2: b.y, duration_ms: dur });
    }
    ev.preventDefault();
  });
  els.mirrorCanvas.addEventListener("pointercancel", () => {
    pointerDown = null;
  });

  const params = new URLSearchParams(location.search);
  const preset = params.get("signal");
  if (preset && validSignalUrl(preset)) {
    els.signalUrl.value = preset;
  } else {
    const scheme = location.protocol === "https:" ? "wss" : "ws";
    els.signalUrl.value = scheme + "://" + location.host + "/signal";
  }
  loadIceInput();
  updateButtons();
  clearCanvas();
  els.mirrorNotice.textContent = video.notice;
  updateVideoStats();
  renderDiagnostics();
  statsTimer = setInterval(statsTick, 500);
  setInterval(diagTick, 500);
  setInterval(renderRoster, 2000);

  // Test hooks (D89/D96): read-only view of non-secret state for Playwright assertions.
  window.__ldahConsole = {
    getState() {
      return {
        pageState,
        channelState,
        seatDisplay: seatDisplayText || null,
        seatKey: publicKey ? C.seatKeyBase32(publicKey) : null,
        seatChecksum: seatDisplayText ? seatDisplayText.split("-")[1] : null,
        seatId: seatIdText || null,
        seatFingerprint: seatFingerprintText || null,
        deviceId,
        campaignId,
        boundSeatId,
        boundMs,
        // D127 (Slice 25): applied ICE configuration: entry count and TURN flag only.
        ice: { entries: iceState.entries, turn: iceState.turn, default: iceState.default, source: iceState.source },
        firstStateMs,
        lastResult: lastResult
          ? { command_id: lastResult.command_id, status: lastResult.status, error_code: lastResult.error_code || null }
          : null,
        lastError,
        // D105-D107 (Slice 22): presence roster and unattended session state.
        unattended: unattendedSession || pendingUnattended !== null,
        presence: {
          connected: presenceOpen,
          room: presenceRoomId,
          connects: presenceConnects,
          firstSeenAt: rosterFirstSeenAt,
          byes: presenceByes.slice(),
          lastBye: lastPresenceBye,
          roster: rosterRowsNow(),
          selected: rosterSelected,
        },
        video: {
          supported: video.supported,
          configured: video.configured,
          captureSource: video.captureSource,
          codec: video.codec,
          codecString: video.codecString,
          width: video.width,
          height: video.height,
          deviceWidth: video.deviceWidth,
          deviceHeight: video.deviceHeight,
          osIndicator: video.osIndicator,
          maxFps: video.maxFps,
          maxBitrateBps: video.maxBitrateBps,
          chunksReceived: video.chunksReceived,
          bytesReceived: video.bytesReceived,
          framesSubmitted: video.framesSubmitted,
          framesDecoded: video.framesDecoded,
          framesDroppedPage: video.framesDroppedPage,
          framesAfterClose: video.framesAfterClose,
          framesAtClose: video.framesAtClose,
          bytesAtClose: video.bytesAtClose,
          firstConfigAtMs: video.firstConfigAtMs,
          firstFrameAtMs: video.firstFrameAtMs,
          lastFrameAtMs: video.lastFrameAtMs,
          lastConfigAtMs: video.lastConfigAtMs,
          configChanges: video.configChanges,
          decoderState: video.decoderState,
          decoderQueueSize: video.decoderQueueSize,
          canvasNonUniform: video.canvasNonUniform,
          canvasRange: video.canvasRange,
          canvasVariance: video.canvasVariance,
          canvasChecked: video.canvasChecked,
          windowClosing: video.windowClosing,
          notice: video.notice,
          error: video.error,
          fps: video.fps,
          avgBitrateBps: video.avgBitrateBps,
        },
        diagnostics: {
          connState: diagConnState(),
          pairType: diag.pairType,
          localType: diag.localType,
          remoteType: diag.remoteType,
          path: diag.path,
          bytesSent: diag.bytesSent,
          bytesReceived: diag.bytesReceived,
          rttMs: diag.rttMs,
          armSecondsLeft: armSecondsLeftNow(),
          statsReads: diag.statsReads,
          updatedAtMs: diag.updatedAtMs,
        },
        input: inputState,
        campaign: campaignState,
        audit,
      };
    },
    deviceToCanvas(dx, dy) {
      return deviceToCanvas(dx, dy);
    },
    knockPresence() {
      return sendPresenceKnock();
    },
  };

  loadSeat().catch((e) => {
    els.seatMsg.textContent = "seat store unavailable: " + String(e && e.message ? e.message : e);
  });
})();
