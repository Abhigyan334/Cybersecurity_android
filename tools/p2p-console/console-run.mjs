#!/usr/bin/env node
// D89/Slice 19 (D95-D97): real-browser driver for the static console page (Playwright, pinned).
//
// Phases (one persistent browser profile so the browser-generated seat key stays in IndexedDB):
//   --phase seat       open the page, generate the seat key if needed, check IndexedDB
//                      persistence, CSP and no-inline-script, print the public key display and
//                      its short fingerprint (D97)
//   --phase connect    type the arm code (from --arm-code-file, never echoed), connect,
//                      read device state, run the denied command, wait for the video stream
//                      (WebCodecs), sample 10 s of frames, tap a device control through the
//                      canvas and check the device-side change through the UI dump, run
//                      campaign.hold / campaign.resume over P2P, end the session
//   --phase expiry     connect to a short armed window and wait for the harness window.closing
//                      push (window expiry mid-stream): page says expired + re-arm, no frames
//                      after the close
//   --phase reconnect  try the same (consumed) arm code again: refused (no offer)
//   --phase roster     D105-D109 (Slice 22): open the presence roster, wait for the
//                      provisioned device row, tap it to connect (no arm code), state.get,
//                      knock again while active (refused session_active), end the session
//                      (device idle within 5 s, presence socket kept), second tap connects
//                      with no presence reconnect, end again
import * as fs from "node:fs";
import * as path from "node:path";
import { execFileSync } from "node:child_process";
import { chromium } from "playwright";

const args = process.argv.slice(2);
function arg(name, fallback = null) {
  const i = args.indexOf(name);
  return i >= 0 && i + 1 < args.length ? args[i + 1] : fallback;
}
const PHASE = arg("--phase", "seat");
const URL = arg("--url", "http://127.0.0.1:8787/");
const PROFILE = arg("--profile", "/tmp/ldah-console-profile");
const SIGNAL = arg("--signal", "");
const ARM_CODE_FILE = arg("--arm-code-file", "");
const INVENTORY_ID = arg("--inventory-id", "");
const ROSTER_WINDOW_MIN = arg("--window-min", "5");
const OUT = arg("--out", "artifacts/p2p-console.json");
const SERIAL = arg("--serial", process.env.ANDROID_SERIAL || "");

function out(event, extra = {}) {
  console.log(JSON.stringify({ ts: new Date().toISOString(), event, ...extra }));
}
function fail(message, extra = {}) {
  out("error", { message, ...extra });
  process.exit(1);
}
function assert(cond, message) {
  if (!cond) fail(message);
}

async function stateOf(page) {
  return page.evaluate(() => window.__ldahConsole.getState());
}

async function waitFor(page, fn, timeoutMs, label) {
  const deadline = Date.now() + timeoutMs;
  let last = null;
  while (Date.now() < deadline) {
    last = await stateOf(page);
    if (fn(last)) return last;
    await page.waitForTimeout(100);
  }
  throw new Error(`timeout waiting for ${label}; state=${JSON.stringify(last)}`);
}

async function idbSeed(page) {
  return page.evaluate(
    () =>
      new Promise((resolve) => {
        const req = indexedDB.open("ldah-console", 1);
        req.onupgradeneeded = () => {
          try {
            req.result.createObjectStore("kv");
          } catch {}
        };
        req.onerror = () => resolve(null);
        req.onsuccess = () => {
          const db = req.result;
          try {
            const get = db.transaction("kv", "readonly").objectStore("kv").get("seat_seed");
            get.onsuccess = () => {
              const v = Array.isArray(get.result) && get.result.length === 32 ? get.result : null;
              db.close();
              resolve(v);
            };
            get.onerror = () => {
              db.close();
              resolve(null);
            };
          } catch {
            db.close();
            resolve(null);
          }
        };
      }),
  );
}

function b32decode(text) {
  const A = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
  let bits = 0;
  let value = 0;
  const out = [];
  for (const ch of String(text).toUpperCase()) {
    const idx = A.indexOf(ch);
    if (idx < 0) throw new Error("bad base32 character in exported seed");
    value = (value << 5) | idx;
    bits += 5;
    if (bits >= 8) {
      bits -= 8;
      out.push((value >> bits) & 0xff);
    }
  }
  return out;
}

async function waitPersisted(page, timeoutMs, label, expected) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const stored = await idbSeed(page);
    const ok =
      stored !== null && (expected ? expected.length === stored.length && expected.every((b, i) => b === stored[i]) : true);
    if (ok) return;
    await page.waitForTimeout(150);
  }
  throw new Error(`timeout waiting for ${label}`);
}

async function open() {
  const context = await chromium.launchPersistentContext(PROFILE, {
    headless: true,
    args: [
      "--disable-features=WebRtcHideLocalIpsWithMdns",
      "--allow-loopback-in-peer-connection",
      "--no-sandbox",
    ],
  });
  const page = context.pages()[0] || (await context.newPage());
  const cspViolations = [];
  page.on("console", (m) => {
    const t = m.text() || "";
    if (/Content Security Policy/i.test(t)) cspViolations.push(t.slice(0, 200));
  });
  await page.goto(URL, { waitUntil: "load" });
  await page.waitForFunction(() => window.__ldahConsole && typeof window.__ldahConsole.getState === "function", null, {
    timeout: 10000,
  });
  return { context, page, cspViolations };
}

async function chromiumVersion(context, page) {
  return context.browser() ? context.browser().version() : page.evaluate(() => navigator.userAgent);
}

// ---------------------------------------------------------------- adb helpers (host side)

function adb(argv, check = true) {
  if (!SERIAL) throw new Error("--serial or ANDROID_SERIAL is required for the device UI check");
  try {
    return execFileSync("adb", ["-s", SERIAL, ...argv], { encoding: "utf8", timeout: 30000 });
  } catch (e) {
    if (check) throw new Error(`adb ${argv.slice(0, 3).join(" ")} failed: ${e.message}`);
    return "";
  }
}

function uiDump() {
  adb(["shell", "rm", "-f", "/sdcard/ldah_video_ui.xml"], false);
  for (let attempt = 0; attempt < 3; attempt++) {
    try {
      adb(["shell", "uiautomator", "dump", "/sdcard/ldah_video_ui.xml"], false);
      const xml = adb(["shell", "cat", "/sdcard/ldah_video_ui.xml"], false);
      if (xml && xml.includes("<hierarchy")) return xml;
    } catch {}
    Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 600);
  }
  throw new Error("uiautomator dump failed");
}

function nodeTag(xml, desc) {
  const re = /<node\b[^>]*>/g;
  let m;
  while ((m = re.exec(xml))) {
    if (m[0].includes(`content-desc="${desc}"`)) return m[0];
  }
  return null;
}

function nodeText(xml, desc) {
  const tag = nodeTag(xml, desc);
  if (!tag) return null;
  const m = / text="([^"]*)"/.exec(tag);
  return m ? m[1] : "";
}

function nodeCenter(xml, desc) {
  const tag = nodeTag(xml, desc);
  if (!tag) return null;
  const m = /bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/.exec(tag);
  if (!m) return null;
  const [x1, y1, x2, y2] = m.slice(1).map(Number);
  if (x2 <= x1 || y2 <= y1) return null;
  return { x: Math.round((x1 + x2) / 2), y: Math.round((y1 + y2) / 2), bounds: [x1, y1, x2, y2] };
}

function pickInputTarget(xml) {
  // Benign determinism: a button that changes a result text without changing any state.
  for (const desc of ["seat_add_request", "seat_approve_button", "p2p_signalling_url_save"]) {
    const c = nodeCenter(xml, desc);
    if (c) return { desc, center: c };
  }
  return null;
}

async function main() {
  fs.mkdirSync(path.dirname(OUT), { recursive: true });
  const { context, page, cspViolations } = await open();
  const version = await chromiumVersion(context, page);

  if (PHASE === "seat") {
    // CSP: header enforced, meta present, no inline script/style in the page.
    const pageInfo = await page.evaluate(() => ({
      metaCsp: document.querySelector('meta[http-equiv="Content-Security-Policy"]')?.getAttribute("content") || null,
      inlineScripts: document.querySelectorAll("script:not([src])").length,
      inlineHandlers: Array.from(document.querySelectorAll("*")).reduce(
        (n, el) => n + Array.from(el.attributes).filter((a) => a.name.startsWith("on")).length,
        0,
      ),
      panels: document.querySelectorAll("section.card").length,
      canvas: !!document.querySelector('[data-testid="mirror-canvas"]'),
      notice: document.querySelector('[data-testid="mirror-notice"]')?.textContent || "",
      hasDecoder: typeof window.VideoDecoder === "function",
    }));
    assert(pageInfo.metaCsp === "default-src 'self'", `meta CSP is ${pageInfo.metaCsp}`);
    assert(pageInfo.inlineScripts === 0, "inline script present");
    assert(pageInfo.inlineHandlers === 0, "inline event handler present");
    assert(pageInfo.panels === 5, `expected 5 panels (seat, connect, session, roster, diagnostics), found ${pageInfo.panels}`);
    assert(await page.locator('[data-testid="roster-panel"]').count() === 1, "roster panel missing (D107)");
    assert(pageInfo.canvas, "mirror canvas missing");
    assert(pageInfo.notice.trim().length > 0, "mirror notice is empty");

    let st = await stateOf(page);
    if (!st.seatDisplay) {
      await page.click('[data-testid="seat-generate"]');
      st = await waitFor(page, (s) => !!s.seatDisplay, 10000, "seat key generated");
    }
    await waitPersisted(page, 10000, "seat seed persisted in IndexedDB");
    assert(/^[A-Z2-7]{52}-[A-Z2-7]{4}$/.test(st.seatDisplay), "seat display has the wrong format");
    const domKey = (await page.textContent('[data-testid="seat-key"]')) || "";
    const domChk = (await page.textContent('[data-testid="seat-checksum"]')) || "";
    const domId = (await page.textContent('[data-testid="seat-id"]')) || "";
    const domFp = (await page.textContent('[data-testid="seat-fingerprint"]')) || "";
    assert(domKey === st.seatKey && domChk === st.seatChecksum && domId === st.seatId, "seat display DOM mismatch");
    // D97: the page shows a short fingerprint of the seat key that must match the harness.
    assert(/^[0-9a-f]{8}$/.test(st.seatFingerprint || ""), "seat fingerprint missing on the page");
    assert(domFp === st.seatFingerprint, "seat fingerprint DOM mismatch");
    // Export is shown once in the page, never logged; then hidden.
    await page.click('[data-testid="seat-export"]');
    const exported = await page.inputValue('[data-testid="seat-export-out"]');
    assert(/^[A-Z2-7]{52}$/.test(exported), "exported seed is not 52 base32 characters");
    await page.click('[data-testid="seat-hide-export"]');
    assert((await page.inputValue('[data-testid="seat-export-out"]')) === "", "export not cleared");
    // Import round-trip of the same seed (seed stays in the browser).
    await page.fill('[data-testid="seat-import-in"]', exported);
    await page.click('[data-testid="seat-import"]');
    // Wait for the imported seed itself in IndexedDB (the seat message can be overwritten
    // by the startup loadSeat retry, so it is not a reliable completion signal).
    await waitPersisted(page, 10000, "imported seat seed persisted in IndexedDB", b32decode(exported));
    const st2 = await stateOf(page);
    assert(st2.seatDisplay === st.seatDisplay, "import changed the seat key");
    // Reload: the key comes back from IndexedDB.
    await page.reload({ waitUntil: "load" });
    await page.waitForFunction(() => window.__ldahConsole && typeof window.__ldahConsole.getState === "function", null, { timeout: 10000 });
    const st3 = await waitFor(page, (s) => !!s.seatDisplay, 15000, "seat key loaded from IndexedDB after reload");
    assert(st3.seatDisplay === st.seatDisplay && st3.seatId === st.seatId, "seat key not persisted in IndexedDB");
    assert(st3.seatFingerprint === st.seatFingerprint, "seat fingerprint changed after reload");
    assert(cspViolations.length === 0, `CSP violations: ${cspViolations.join(" | ")}`);
    const result = {
      chromium_version: version,
      seat_display: st.seatDisplay,
      seat_key: st.seatKey,
      seat_checksum: st.seatChecksum,
      seat_id: st.seatId,
      seat_fingerprint: st.seatFingerprint,
      meta_csp: pageInfo.metaCsp,
      inline_scripts: pageInfo.inlineScripts,
      panels: pageInfo.panels,
      mirror_canvas: pageInfo.canvas,
      webcodecs_video_decoder: pageInfo.hasDecoder,
      persisted_in_indexeddb: true,
      export_shown_once_and_hidden: true,
      csp_violations: cspViolations.length,
    };
    fs.writeFileSync(OUT, JSON.stringify(result, null, 2));
    out("seat", { chromium_version: version, seat_display: st.seatDisplay, seat_id: st.seatId, seat_fingerprint: st.seatFingerprint });
    console.log(`CONSOLE_SEAT_DISPLAY=${st.seatDisplay}`);
    console.log(`CONSOLE_SEAT_ID=${st.seatId}`);
    console.log(`CONSOLE_SEAT_FP=${st.seatFingerprint}`);
    await context.close();
    return;
  }

  if (PHASE === "roster") {
    assert(INVENTORY_ID, "--inventory-id is required");
    assert(SIGNAL, "--signal is required");
    const st = await waitFor(page, (s) => !!s.seatDisplay, 8000, "seat key loaded");
    await page.fill('[data-testid="signal-url"]', SIGNAL);
    await page.fill('[data-testid="inventory-id"]', INVENTORY_ID);
    await page.fill('[data-testid="roster-window-min"]', String(ROSTER_WINDOW_MIN));
    const tOpen = Date.now();
    await page.click('[data-testid="roster-connect"]');
    const seen = await waitFor(
      page,
      (s) => s.presence.connected && s.presence.roster.length >= 1 && s.presence.roster[0].state === "idle",
      35000,
      "roster row for the provisioned device",
    );
    const presenceSeenMs = Date.now() - tOpen;
    const device = seen.presence.roster[0].device_id;
    out("roster_seen", { device_id: device, presence_seen_ms: presenceSeenMs, rows: seen.presence.roster.length });
    assert(/^[0-9a-f]{8}$/.test(device), `roster device id is ${device}`);
    const row = `[data-testid="roster-rows"] [data-device-id="${device}"]`;
    assert((await page.locator(row).count()) === 1, "roster row for the device is missing on the page");
    const rowText = (await page.locator(row).textContent()) || "";
    assert(rowText.includes(device) && rowText.includes("idle"), `roster row text is '${rowText}'`);

    const t1 = Date.now();
    await page.click(row);
    const bound = await waitFor(page, (s) => s.channelState === "bound", 30000, "channel bound (unattended)");
    const boundWallMs = Date.now() - t1;
    assert(bound.deviceId, "binding frame carried no device_id");
    assert(bound.unattended === true, "page did not mark the session unattended");
    out("channel_bound", { bound_ms_wall: boundWallMs, bound_ms_page: bound.boundMs, device_id: bound.deviceId });

    const tState = Date.now();
    await page.click('[data-testid="state-get"]');
    const withState = await waitFor(
      page,
      (s) => s.lastResult && s.lastResult.status && s.firstStateMs !== null,
      15000,
      "state.get result",
    );
    assert(withState.lastResult.status === "ok", `state.get was not ok: ${JSON.stringify(withState.lastResult)}`);
    out("state_get", { status: withState.lastResult.status, first_state_ms: withState.firstStateMs, wall_ms: Date.now() - tState });
    assert(withState.boundMs !== null && withState.diagnostics && withState.diagnostics.armSecondsLeft !== null, "no active-session banner/window data");

    // D109 negative: knock while a session is active -> refused session_active + audited.
    const byeBefore = (await stateOf(page)).presence.byes.length;
    const sentAgain = await page.evaluate(() => window.__ldahConsole.knockPresence());
    assert(sentAgain === true, "presence knock hook did not send");
    const activeRefused = await waitFor(
      page,
      (s) => s.presence.byes.length > byeBefore && s.presence.byes.includes("session_active"),
      8000,
      "bye session_active (knock while active)",
    );
    out("active_knock_refused", { reason: "session_active", byes: activeRefused.presence.byes });

    // D109: session end -> device idle within 5 s, presence socket still open.
    const tEnd = Date.now();
    await page.click('[data-testid="end-session"]');
    await waitFor(page, (s) => s.channelState === "ended" || s.pageState === "ended", 8000, "session ended");
    const idle = await waitFor(
      page,
      (s) => s.presence.roster.some((r) => r.device_id === device && r.state === "idle"),
      8000,
      "device idle after session end",
    );
    const idleMs = Date.now() - tEnd;
    assert(idleMs <= 5000, `device returned to idle in ${idleMs} ms (limit 5000 ms)`);
    assert(
      idle.presence.connected === true && idle.presence.connects === 1,
      `presence socket was dropped: connected=${idle.presence.connected} connects=${idle.presence.connects}`,
    );
    out("session_ended", { idle_ms: idleMs, presence_connects: idle.presence.connects });

    // D109: next knock succeeds with no presence reconnect.
    const t2 = Date.now();
    await page.click(row);
    const bound2 = await waitFor(page, (s) => s.channelState === "bound", 30000, "second session bound");
    const bound2Ms = Date.now() - t2;
    assert(
      bound2.presence.connects === 1 && bound2.presence.connected === true,
      "presence socket reconnected between sessions",
    );
    await page.click('[data-testid="state-get"]');
    const state2 = await waitFor(page, (s) => s.lastResult && s.lastResult.status === "ok", 15000, "second state.get result");
    assert(state2.lastResult.status === "ok", "second state.get was not ok");
    const t3 = Date.now();
    await page.click('[data-testid="end-session"]');
    await waitFor(page, (s) => s.channelState === "ended" || s.pageState === "ended", 8000, "second session ended");
    const idle2 = await waitFor(
      page,
      (s) => s.presence.roster.some((r) => r.device_id === device && r.state === "idle"),
      8000,
      "device idle after second session",
    );
    const idle2Ms = Date.now() - t3;
    assert(idle2Ms <= 5000, `device returned to idle in ${idle2Ms} ms after second session`);

    const result = {
      chromium_version: version,
      seat_id: st.seatId,
      seat_fingerprint: st.seatFingerprint,
      device_id: device,
      inventory_id: INVENTORY_ID,
      window_min: Number(ROSTER_WINDOW_MIN),
      presence_seen_ms: presenceSeenMs,
      knock_to_bound_ms: boundWallMs,
      page_bound_ms: bound.boundMs,
      first_state_get_ms: withState.firstStateMs,
      state_get_status: withState.lastResult.status,
      active_knock_refused: true,
      active_knock_reason: "session_active",
      idle_after_session_end_ms: idleMs,
      presence_connects: idle.presence.connects,
      presence_connected_after_session_end: idle.presence.connected,
      second_session_bound_ms: bound2Ms,
      second_state_get_status: state2.lastResult.status,
      second_idle_ms: idle2Ms,
      presence_byes: idle2.presence.byes,
      csp_violations: cspViolations.length,
    };
    fs.writeFileSync(OUT, JSON.stringify(result, null, 2));
    console.log(
      `CONSOLE_ROSTER_RESULT device_id=${device} bound_ms=${boundWallMs} first_state_ms=${withState.firstStateMs} ` +
        `idle_ms=${idleMs} second_bound_ms=${bound2Ms} presence_connects=${idle.presence.connects} active_knock=session_active`,
    );
    await context.close();
    return;
  }

  if (PHASE === "connect") {
    assert(ARM_CODE_FILE, "--arm-code-file is required");
    const armCode = fs.readFileSync(ARM_CODE_FILE, "utf8").trim();
    assert(/^[A-Z2-7]{4}-[A-Z2-7]{4}-[A-Z2-7]{4}$/.test(armCode), "arm code file has the wrong format");
    assert(SIGNAL, "--signal is required");
    const st = await waitFor(page, (s) => !!s.seatDisplay, 8000, "seat key loaded");
    await page.fill('[data-testid="signal-url"]', SIGNAL);
    await page.fill('[data-testid="arm-code"]', armCode);
    const t0 = Date.now();
    await page.click('[data-testid="connect"]');
    const bound = await waitFor(page, (s) => s.channelState === "bound", 30000, "channel bound");
    const boundWallMs = Date.now() - t0;
    out("channel_bound", { bound_ms_wall: boundWallMs, bound_ms_page: bound.boundMs, device_id: bound.deviceId });
    assert(bound.deviceId, "binding frame carried no device_id");

    const tState = Date.now();
    await page.click('[data-testid="state-get"]');
    const withState = await waitFor(
      page,
      (s) => s.lastResult && s.lastResult.status && s.firstStateMs !== null,
      15000,
      "state.get result",
    );
    const firstStateWallMs = Date.now() - tState;
    assert(withState.lastResult.status === "ok", `state.get was not ok: ${JSON.stringify(withState.lastResult)}`);
    out("state_get", { status: withState.lastResult.status, first_state_ms: withState.firstStateMs, wall_ms: firstStateWallMs });

    await page.click('[data-testid="denied-command"]');
    const denied = await waitFor(
      page,
      (s) => s.lastResult && s.lastResult.error_code === "approval_required",
      15000,
      "denied app.uninstall result",
    );
    assert(denied.lastResult.status === "denied", `app.uninstall was not denied: ${JSON.stringify(denied.lastResult)}`);
    const stateText = (await page.textContent('[data-testid="state-block"]')) || "";
    assert(stateText.includes('"') || stateText.length > 2, "state block is empty");

    // ---- D96: video stream evidence (real canvas pixels, not log lines)
    out("video_wait", { note: "waiting for video.config and the first decoded frame" });
    const firstVideo = await waitFor(
      page,
      (s) => s.video.configured && s.video.framesDecoded >= 1,
      45000,
      "first decoded video frame",
    );
    assert(firstVideo.video.captureSource === "scrcpy", `capture source is ${firstVideo.video.captureSource}`);
    assert(firstVideo.video.codec === "h264", `codec is ${firstVideo.video.codec}`);
    const bindToFirstFrameMs = firstVideo.video.firstFrameAtMs - firstVideo.boundMs;
    out("video_first_frame", {
      bind_to_first_frame_ms: bindToFirstFrameMs,
      first_frame_at_ms: firstVideo.video.firstFrameAtMs,
      width: firstVideo.video.width,
      height: firstVideo.video.height,
      device_width: firstVideo.video.deviceWidth,
      device_height: firstVideo.video.deviceHeight,
      codec_string: firstVideo.video.codecString,
      csd_bytes: firstVideo.video.firstConfigAtMs,
    });
    const nonUniform = await waitFor(page, (s) => s.video.canvasNonUniform, 12000, "non-uniform canvas pixels");
    assert(nonUniform.video.canvasNonUniform === true, "canvas pixels are uniform (no picture)");

    // 10 s window: frames decoded, bytes, average bitrate, dropped frames, decoder queue depth.
    const snap0 = await stateOf(page);
    const sampleStart = Date.now();
    await page.waitForTimeout(10000);
    const snap1 = await stateOf(page);
    const sampleSec = (Date.now() - sampleStart) / 1000;
    const frames10 = snap1.video.framesDecoded - snap0.video.framesDecoded;
    const bytes10 = snap1.video.bytesReceived - snap0.video.bytesReceived;
    const avgBitrateBps = Math.round((bytes10 * 8) / sampleSec);
    const fps10 = Math.round((frames10 / sampleSec) * 10) / 10;
    const dropped10 = snap1.video.framesDroppedPage - snap0.video.framesDroppedPage;
    const statsText = (await page.textContent('[data-testid="video-stats"]')) || "";
    assert(frames10 >= 3, `only ${frames10} frames decoded in ${sampleSec}s`);
    assert(/fps\s+\d/.test(statsText), `stats line has no fps: ${statsText}`);
    out("video_sample", {
      frames_10s: frames10,
      bytes_10s: bytes10,
      avg_bitrate_bps: avgBitrateBps,
      fps_10s: fps10,
      dropped_10s: dropped10,
      decoder_queue_depth: snap1.video.decoderQueueSize,
      frames_decoded_total: snap1.video.framesDecoded,
      bytes_total: snap1.video.bytesReceived,
      canvas_non_uniform: snap1.video.canvasNonUniform,
      canvas_range: snap1.video.canvasRange,
      canvas_variance: snap1.video.canvasVariance,
      overlay_os_indicator: snap1.video.osIndicator,
      stats_text: statsText,
    });

    // ---- D99: live connection diagnostics panel (pair type, DIRECT/RELAYED, bytes, RTT, arm window)
    const diagState = await waitFor(
      page,
      (s) =>
        s.diagnostics.pairType !== "unknown" &&
        s.diagnostics.path !== "unknown" &&
        s.diagnostics.bytesReceived > 0 &&
        s.diagnostics.rttMs !== null &&
        s.diagnostics.armSecondsLeft !== null,
      15000,
      "connection diagnostics (pair type, path, bytes, rtt, arm window left)",
    );
    const diagDom = await page.evaluate(() => ({
      conn: document.querySelector('[data-testid="diag-conn"]')?.textContent || "",
      path: document.querySelector('[data-testid="diag-path"]')?.textContent || "",
      pair: document.querySelector('[data-testid="diag-pair"]')?.textContent || "",
      bytes: document.querySelector('[data-testid="diag-bytes"]')?.textContent || "",
      rtt: document.querySelector('[data-testid="diag-rtt"]')?.textContent || "",
      arm: document.querySelector('[data-testid="diag-arm"]')?.textContent || "",
    }));
    assert(
      ["host", "srflx", "prflx", "relay"].includes(diagState.diagnostics.pairType),
      `diagnostics pair type is ${diagState.diagnostics.pairType}`,
    );
    assert(diagState.diagnostics.path === "DIRECT" || diagState.diagnostics.path === "RELAYED", `diagnostics path is ${diagState.diagnostics.path}`);
    assert(
      diagState.diagnostics.path === (diagState.diagnostics.pairType === "relay" ? "RELAYED" : "DIRECT"),
      "diagnostics path label does not match the candidate pair type",
    );
    assert(diagDom.conn === "bound", `diagnostics connection DOM is '${diagDom.conn}'`);
    assert(diagDom.path === diagState.diagnostics.path, `diagnostics path DOM is '${diagDom.path}'`);
    assert(/\d+ \/ \d+/.test(diagDom.bytes), `diagnostics bytes DOM is '${diagDom.bytes}'`);
    assert(/\d+ ms/.test(diagDom.rtt), `diagnostics round-trip DOM is '${diagDom.rtt}'`);
    assert(/\d+ s/.test(diagDom.arm), `diagnostics arm window DOM is '${diagDom.arm}'`);
    assert(diagState.diagnostics.armSecondsLeft > 0, `arm window left is ${diagState.diagnostics.armSecondsLeft}`);
    out("diagnostics", {
      pair_type: diagState.diagnostics.pairType,
      local_type: diagState.diagnostics.localType,
      remote_type: diagState.diagnostics.remoteType,
      path: diagState.diagnostics.path,
      bytes_sent: diagState.diagnostics.bytesSent,
      bytes_received: diagState.diagnostics.bytesReceived,
      rtt_ms: diagState.diagnostics.rttMs,
      arm_seconds_left: diagState.diagnostics.armSecondsLeft,
      dom_path: diagDom.path,
      dom_pair: diagDom.pair,
      dom_rtt: diagDom.rtt,
      dom_arm: diagDom.arm,
    });

    // ---- D96: input round trip through the canvas -> existing input.tap command -> device
    const beforeXml = uiDump();
    const target = pickInputTarget(beforeXml);
    assert(target, "no benign input target found on the device screen");
    const beforeText = nodeText(beforeXml, "seat_result") || "";
    // Scroll the canvas fully into the viewport first: earlier clicks (state.get, denied
    // command) can leave it partly off-screen, and page.mouse events outside the viewport
    // are not delivered to the element.
    await page.locator('[data-testid="mirror-canvas"]').scrollIntoViewIfNeeded();
    const viewport = await page.evaluate(() => ({ w: window.innerWidth, h: window.innerHeight }));
    const point = await page.evaluate(
      ([dx, dy]) => window.__ldahConsole.deviceToCanvas(dx, dy),
      [target.center.x, target.center.y],
    );
    assert(point && point.inside, `device point ${target.center.x},${target.center.y} is not on the canvas: ${JSON.stringify(point)}`);
    assert(
      point.x >= 0 && point.y >= 0 && point.x <= viewport.w && point.y <= viewport.h,
      `canvas point ${Math.round(point.x)},${Math.round(point.y)} is outside the viewport ${viewport.w}x${viewport.h}`,
    );
    const inputBefore = (await stateOf(page)).input.count;
    await page.mouse.move(point.x, point.y);
    await page.mouse.down();
    await page.waitForTimeout(70);
    await page.mouse.up();
    const sentInput = await waitFor(
      page,
      (s) => s.input.count > inputBefore && s.input.lastCommand === "input.tap",
      20000,
      "input.tap result",
    );
    assert(sentInput.input.lastStatus === "ok", `input.tap was not ok: ${JSON.stringify(sentInput.input)}`);
    const tapRoundTripMs = sentInput.input.lastRoundTripMs;
    assert(typeof tapRoundTripMs === "number" && tapRoundTripMs >= 0, `tap round-trip is ${tapRoundTripMs}`);
    let afterText = beforeText;
    const deadline = Date.now() + 15000;
    while (Date.now() < deadline) {
      await page.waitForTimeout(600);
      const xml = uiDump();
      const t = nodeText(xml, "seat_result");
      if (t !== null && t !== beforeText) {
        afterText = t;
        break;
      }
    }
    assert(afterText !== beforeText, `device UI did not change after the tap (still ${beforeText})`);
    out("input_round_trip", {
      target: target.desc,
      device_x: target.center.x,
      device_y: target.center.y,
      canvas_client_x: Math.round(point.x),
      canvas_client_y: Math.round(point.y),
      status: sentInput.input.lastStatus,
      device_text_before: beforeText,
      device_text_after: afterText,
      device_state_changed: true,
      round_trip_ms: tapRoundTripMs,
    });

    // ---- D97: campaign commands over P2P in the CI emulator (not JVM-only)
    await page.click('[data-testid="campaign-hold"]');
    const held = await waitFor(page, (s) => s.campaign.holdStatus !== null, 20000, "campaign.hold result");
    assert(held.campaign.holdStatus === "ok", `campaign.hold: ${JSON.stringify(held.campaign)}`);
    await page.click('[data-testid="campaign-resume"]');
    const resumed = await waitFor(page, (s) => s.campaign.resumeStatus !== null, 20000, "campaign.resume result");
    assert(resumed.campaign.resumeStatus === "ok", `campaign.resume: ${JSON.stringify(resumed.campaign)}`);
    out("campaign_commands", { hold: resumed.campaign.holdStatus, resume: resumed.campaign.resumeStatus });

    const auditTail = await page.$$eval('[data-testid="audit-tail"] li', (els) => els.map((e) => e.textContent));
    assert(auditTail.some((l) => l.includes("binding.verified")), "audit tail has no binding event");
    assert(auditTail.some((l) => l.includes("state.get") && l.includes("ok")), "audit tail has no state.get result");
    assert(auditTail.some((l) => l.includes("app.uninstall") && l.includes("denied")), "audit tail has no denied result");
    assert(auditTail.some((l) => l.includes("video.first_frame")), "audit tail has no video.first_frame event");

    // ---- End session from the page: window closes (session_ended), stream stops, no frames after.
    const tEnd = Date.now();
    await page.click('[data-testid="end-session"]');
    const ended = await waitFor(page, (s) => s.channelState === "ended" || s.pageState === "ended", 8000, "session ended");
    // A frame sent just before the harness handled session.end can still be in the decoder
    // pipeline. Let that drain, then take the count: from here on nothing may decode.
    await page.waitForTimeout(500);
    const atEnd = await stateOf(page);
    await page.waitForTimeout(2000);
    const afterEnd = await stateOf(page);
    assert(afterEnd.video.framesDecoded === atEnd.video.framesDecoded, `frames decoded after session end: ${afterEnd.video.framesDecoded - atEnd.video.framesDecoded}`);
    assert(afterEnd.video.framesAfterClose === 0, `chunks after close: ${afterEnd.video.framesAfterClose}`);
    out("session_ended", { wall_ms: Date.now() - tEnd, page_state: ended.pageState, frames_after_close: afterEnd.video.framesAfterClose });
    out("window_aftersession_end", { frames_after_end: afterEnd.video.framesDecoded - atEnd.video.framesDecoded });

    const result = {
      chromium_version: version,
      seat_id: st.seatId,
      seat_fingerprint: st.seatFingerprint,
      device_id: bound.deviceId,
      campaign_id: bound.campaignId,
      bound_seat_id: bound.boundSeatId,
      arm_code_entry_to_channel_ms: boundWallMs,
      page_bound_ms: bound.boundMs,
      arm_code_entry_to_first_state_get_ms: boundWallMs + firstStateWallMs,
      first_state_get_ms: withState.firstStateMs,
      state_get_status: withState.lastResult.status,
      denied_status: denied.lastResult.status,
      denied_error_code: denied.lastResult.error_code,
      bind_to_first_frame_ms: bindToFirstFrameMs,
      video_width: snap1.video.width,
      video_height: snap1.video.height,
      device_width: snap1.video.deviceWidth,
      device_height: snap1.video.deviceHeight,
      codec_string: snap1.video.codecString,
      capture_source: snap1.video.captureSource,
      overlay_os_indicator: snap1.video.osIndicator,
      frames_10s: frames10,
      bytes_10s: bytes10,
      sample_seconds: sampleSec,
      avg_bitrate_bps: avgBitrateBps,
      fps_10s: fps10,
      dropped_10s: dropped10,
      decoder_queue_depth: snap1.video.decoderQueueSize,
      frames_decoded_total: snap1.video.framesDecoded,
      bytes_total: snap1.video.bytesReceived,
      frames_sent_page_total: snap1.video.framesSubmitted,
      chunks_received: snap1.video.chunksReceived,
      canvas_non_uniform: snap1.video.canvasNonUniform,
      canvas_range: snap1.video.canvasRange,
      canvas_variance: snap1.video.canvasVariance,
      video_stats_text: statsText,
      input_target: target.desc,
      input_device_x: target.center.x,
      input_device_y: target.center.y,
      input_status: sentInput.input.lastStatus,
      tap_round_trip_ms: tapRoundTripMs,
      diagnostics_conn_state: diagState.diagnostics.connState,
      diagnostics_pair_type: diagState.diagnostics.pairType,
      diagnostics_local_type: diagState.diagnostics.localType,
      diagnostics_remote_type: diagState.diagnostics.remoteType,
      diagnostics_path: diagState.diagnostics.path,
      diagnostics_bytes_sent: diagState.diagnostics.bytesSent,
      diagnostics_bytes_received: diagState.diagnostics.bytesReceived,
      diagnostics_rtt_ms: diagState.diagnostics.rttMs,
      diagnostics_arm_seconds_left: diagState.diagnostics.armSecondsLeft,
      diagnostics_dom_path: diagDom.path,
      diagnostics_dom_pair: diagDom.pair,
      diagnostics_dom_bytes: diagDom.bytes,
      diagnostics_dom_rtt: diagDom.rtt,
      diagnostics_dom_arm: diagDom.arm,
      device_state_before: beforeText,
      device_state_after: afterText,
      device_state_changed: true,
      campaign_hold_status: resumed.campaign.holdStatus,
      campaign_resume_status: resumed.campaign.resumeStatus,
      frames_at_end: atEnd.video.framesDecoded,
      frames_after_end: afterEnd.video.framesDecoded - atEnd.video.framesDecoded,
      frames_after_close: afterEnd.video.framesAfterClose,
      session_end_wall_ms: Date.now() - tEnd,
      notice_after_end: afterEnd.video.notice,
      audit_tail: auditTail,
      csp_violations: cspViolations.length,
    };
    fs.writeFileSync(OUT, JSON.stringify(result, null, 2));
    out("connect_summary", {
      arm_code_entry_to_channel_ms: boundWallMs,
      first_state_ms: withState.firstStateMs,
      bind_to_first_frame_ms: bindToFirstFrameMs,
      frames_10s: frames10,
      avg_bitrate_bps: avgBitrateBps,
      canvas_non_uniform: snap1.video.canvasNonUniform,
      device_state_changed: true,
      denied: `${result.denied_status} ${result.denied_error_code}`,
    });
    console.log(
      `CONSOLE_RESULT bound_ms=${boundWallMs} first_state_ms=${withState.firstStateMs} bind_to_first_frame_ms=${bindToFirstFrameMs} ` +
        `frames_10s=${frames10} avg_bps=${avgBitrateBps} canvas_non_uniform=${snap1.video.canvasNonUniform} device_changed=true ` +
        `denied=${result.denied_status} ${result.denied_error_code} session_end_ms=${result.session_end_wall_ms} ` +
        `diag_path=${result.diagnostics_path} diag_pair=${result.diagnostics_pair_type} diag_rtt_ms=${result.diagnostics_rtt_ms} ` +
        `tap_roundtrip_ms=${tapRoundTripMs} arm_left_s=${result.diagnostics_arm_seconds_left}`,
    );
    await context.close();
    return;
  }

  if (PHASE === "expiry") {
    // D93/D97: a short armed window expires mid-stream: the harness pushes window.closing, the
    // stream stops, the page says expired and needs re-arming, no frames after the close.
    assert(ARM_CODE_FILE, "--arm-code-file is required");
    const armCode = fs.readFileSync(ARM_CODE_FILE, "utf8").trim();
    assert(/^[A-Z2-7]{4}-[A-Z2-7]{4}-[A-Z2-7]{4}$/.test(armCode), "arm code file has the wrong format");
    assert(SIGNAL, "--signal is required");
    const st = await waitFor(page, (s) => !!s.seatDisplay, 8000, "seat key loaded");
    await page.fill('[data-testid="signal-url"]', SIGNAL);
    await page.fill('[data-testid="arm-code"]', armCode);
    await page.click('[data-testid="connect"]');
    const bound = await waitFor(page, (s) => s.channelState === "bound", 30000, "channel bound (expiry window)");
    out("expiry_bound", { bound_ms_page: bound.boundMs, device_id: bound.deviceId });
    const closed = await waitFor(
      page,
      (s) => s.video.windowClosing !== null && s.pageState === "window_expired",
      45000,
      "window.closing push (window_expired)",
    );
    const notice = (await page.textContent('[data-testid="mirror-notice"]')) || "";
    assert(/expired/i.test(notice), `page notice does not say expired: ${notice}`);
    assert(/re-arm/i.test(notice), `page notice does not say re-arm: ${notice}`);
    assert(closed.video.windowClosing.reason === "window_expired", `closing reason ${closed.video.windowClosing.reason}`);
    const atClose = closed.video.framesAtClose;
    const bytesAtClose = closed.video.bytesAtClose;
    await page.waitForTimeout(3000);
    const after = await stateOf(page);
    assert(after.pageState === "window_expired", `page state after close: ${after.pageState}`);
    assert(after.video.framesAfterClose === 0, `chunks after window close: ${after.video.framesAfterClose}`);
    assert(after.video.framesDecoded === atClose, `frames decoded after close: ${after.video.framesDecoded - atClose}`);
    assert(after.video.decoderState === "closed", `decoder state after close: ${after.video.decoderState}`);
    assert(after.channelState !== "bound", "channel still bound after window close");
    assert(after.diagnostics.armSecondsLeft === 0, `arm window seconds left after close: ${after.diagnostics.armSecondsLeft}`);
    const armDomAfter = (await page.textContent('[data-testid="diag-arm"]')) || "";
    assert(/^0 s$/.test(armDomAfter.trim()), `arm window DOM after close is '${armDomAfter}'`);
    out("expiry_closed", {
      window_closing_epoch_ms: closed.video.windowClosing.atEpochMs,
      window_closing_page_ms: closed.video.windowClosing.atMs,
      frames_at_close: atClose,
      bytes_at_close: bytesAtClose,
      frames_after_close: after.video.framesAfterClose,
      arm_seconds_left: after.diagnostics.armSecondsLeft,
      notice,
    });
    const result = {
      chromium_version: version,
      seat_id: st.seatId,
      device_id: bound.deviceId,
      page_bound_ms: bound.boundMs,
      window_closing_reason: closed.video.windowClosing.reason,
      window_closing_at_epoch_ms: closed.video.windowClosing.atEpochMs,
      window_closing_at_page_ms: closed.video.windowClosing.atMs,
      frames_decoded_at_close: atClose,
      bytes_at_close: bytesAtClose,
      frames_after_close: after.video.framesAfterClose,
      frames_decoded_after_close: after.video.framesDecoded - atClose,
      diagnostics_arm_seconds_left: after.diagnostics.armSecondsLeft,
      diagnostics_dom_arm: armDomAfter,
      page_state: after.pageState,
      decoder_state: after.video.decoderState,
      channel_state: after.channelState,
      notice,
      video_configured: after.video.configured,
      capture_source: after.video.captureSource,
      csp_violations: cspViolations.length,
    };
    fs.writeFileSync(OUT, JSON.stringify(result, null, 2));
    console.log(
      `CONSOLE_EXPIRY_RESULT reason=${result.window_closing_reason} at_epoch_ms=${result.window_closing_at_epoch_ms} ` +
        `frames_at_close=${atClose} frames_after_close=${after.video.framesAfterClose} page_state=${result.page_state}`,
    );
    await context.close();
    return;
  }

  if (PHASE === "reconnect") {
    assert(ARM_CODE_FILE, "--arm-code-file is required");
    assert(SIGNAL, "--signal is required");
    const armCode = fs.readFileSync(ARM_CODE_FILE, "utf8").trim();
    await waitFor(page, (s) => !!s.seatDisplay, 8000, "seat key loaded");
    await page.fill('[data-testid="signal-url"]', SIGNAL);
    await page.fill('[data-testid="arm-code"]', armCode);
    await page.click('[data-testid="connect"]');
    const refused = await waitFor(page, (s) => s.pageState === "error" && !!s.lastError, 15000, "second arm refused");
    assert(/no offer|refused/.test(refused.lastError), `unexpected reconnect error: ${refused.lastError}`);
    const result = {
      chromium_version: version,
      second_arm_on_consumed_arm_refused: true,
      reason: refused.lastError,
    };
    fs.writeFileSync(OUT, JSON.stringify(result, null, 2));
    out("reconnect_refused", { reason: refused.lastError });
    await context.close();
    return;
  }

  fail(`unknown phase ${PHASE}`);
}

main().catch((e) => fail(String(e && e.message ? e.message : e), { stack: e && e.stack ? String(e.stack).split("\n").slice(0, 6) : [] }));
