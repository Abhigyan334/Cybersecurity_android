// D87/D88/D89 (Slice 18): the LDAH static console page.
// Three panels only: seat (my key), connect (arm code), session (device state, one read-only
// command, one command that must be denied, audit tail). No server, no secrets in files, no
// runtime CDN. The seat seed is generated here and kept in IndexedDB; it is never logged.
(function () {
  "use strict";
  const C = window.LdahCore;
  const els = {};
  const ids = [
    "pageState", "seatKey", "seatChecksum", "seatDisplay", "seatId", "seatExportOut", "seatMsg",
    "signalUrl", "armCode", "connectMsg", "channelStatus", "stateBlock", "resultBlock", "auditTail",
    "seatGenerateBtn", "seatExportBtn", "seatHideExportBtn", "seatImportBtn", "seatImportIn",
    "connectBtn", "stateBtn", "deniedBtn", "endSessionBtn",
  ];
  for (const id of ids) els[id] = document.getElementById(id);

  let seed = null; // Uint8Array(32) while a seat key exists in this browser
  let publicKey = null;
  let seatDisplayText = "";
  let seatIdText = "";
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
      tx.onsuccess = () => resolve(tx.result || null);
      tx.onerror = () => reject(tx.error);
    });
  }
  async function dbPut(key, value) {
    const db = await openDb();
    return new Promise((resolve, reject) => {
      const store = db.transaction("kv", "readwrite").objectStore("kv");
      store.put(value, key);
      store.transaction.oncomplete = () => resolve();
      store.transaction.onerror = () => reject(store.transaction.error);
    });
  }

  async function applySeed(newSeed, persist) {
    seed = newSeed;
    const kp = nacl.sign.keyPair.fromSeed(seed);
    publicKey = kp.publicKey;
    seatDisplayText = await C.seatDisplay(publicKey);
    seatIdText = await C.seatId(publicKey);
    const key = C.seatKeyBase32(publicKey);
    els.seatKey.textContent = key;
    els.seatChecksum.textContent = seatDisplayText.split("-")[1];
    els.seatDisplay.textContent = seatDisplayText;
    els.seatId.textContent = seatIdText;
    els.seatExportOut.value = "";
    if (persist) await dbPut("seat_seed", Array.from(seed));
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
      this.nextId = 1;
      this.reasm = null;
      this.lastId = -1;
      this.onJson = () => {};
    }
    sendJson(text) {
      const payload = C.utf8(text);
      const id = this.nextId;
      this.nextId = this.nextId >= 0xffff ? 1 : this.nextId + 1;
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

  // ---------------------------------------------------------------- signalling / WebRTC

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
    const arm = C.armCodeParse(els.armCode.value);
    const hPub = offer.harness_pub ? C.unb64(offer.harness_pub) : null;
    const hProof = offer.harness_proof ? C.unb64(offer.harness_proof) : null;
    const expectedFp = C.fingerprintFromSdp(offer.sdp);
    if (!arm || !hPub || hPub.length !== 32 || !hProof || !expectedFp) {
      fail("offer is missing arm proof or fingerprint");
      return;
    }
    const expectedProof = await C.armProof(arm.bytes, hPub, currentRoom);
    if (!C.equalBytes(expectedProof, hProof)) {
      fail("harness_proof_invalid: the offer does not know this arm code");
      return;
    }
    event("offer.proof_verified harness_fp=" + expectedFp.slice(0, 8));
    harnessFp = expectedFp;
    harnessPub = hPub;
    offerNonceB64 = offer.nonce;
    pc = new RTCPeerConnection({ iceServers: [] });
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
    event("answer.sent ice_servers=0");
  }

  function onChannelOpen() {
    channelState = "open";
    els.channelStatus.textContent = "channel: open, waiting for harness binding";
    event("channel.open label=ldah/ctrl");
    updateButtons();
  }

  function onChannelClosed() {
    if (channelState === "ended") return;
    channelState = "closed";
    els.channelStatus.textContent = "channel: closed";
    event("channel.closed");
    setState("ended");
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
      updateButtons();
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

  function sendCommand(command, family, params) {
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
        }, 10000);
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
    event("session.end controller_closed");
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
  els.endSessionBtn.addEventListener("click", endSession);

  const params = new URLSearchParams(location.search);
  const preset = params.get("signal");
  if (preset && validSignalUrl(preset)) {
    els.signalUrl.value = preset;
  } else {
    const scheme = location.protocol === "https:" ? "wss" : "ws";
    els.signalUrl.value = scheme + "://" + location.host + "/signal";
  }
  updateButtons();

  // Test hooks (D89): read-only view of non-secret state for Playwright assertions.
  window.__ldahConsole = {
    getState() {
      return {
        pageState,
        channelState,
        seatDisplay: seatDisplayText || null,
        seatKey: publicKey ? C.seatKeyBase32(publicKey) : null,
        seatChecksum: seatDisplayText ? seatDisplayText.split("-")[1] : null,
        seatId: seatIdText || null,
        deviceId,
        campaignId,
        boundSeatId,
        boundMs,
        firstStateMs,
        lastResult: lastResult
          ? { command_id: lastResult.command_id, status: lastResult.status, error_code: lastResult.error_code || null }
          : null,
        lastError,
        audit,
      };
    },
  };

  loadSeat().catch((e) => {
    els.seatMsg.textContent = "seat store unavailable: " + String(e && e.message ? e.message : e);
  });
})();
