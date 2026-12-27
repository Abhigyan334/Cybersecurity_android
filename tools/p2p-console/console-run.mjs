#!/usr/bin/env node
// D89 (Slice 18): real-browser driver for the static console page (Playwright, pinned).
//
// Phases (one persistent browser profile so the browser-generated seat key stays in IndexedDB):
//   --phase seat       open the page, generate the seat key if needed, check IndexedDB
//                      persistence, CSP and no-inline-script, print the public key display
//   --phase connect    type the arm code (from --arm-code-file, never echoed), connect,
//                      read device state, run the denied command, end the session
//   --phase reconnect  try the same (consumed) arm code again: refused (no offer)
import * as fs from "node:fs";
import * as path from "node:path";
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
const OUT = arg("--out", "artifacts/p2p-console.json");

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

async function main() {
  fs.mkdirSync(path.dirname(OUT), { recursive: true });
  const { context, page, cspViolations } = await open();
  const chromiumVersion = context.browser()
    ? context.browser().version()
    : await page.evaluate(() => navigator.userAgent);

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
      mirror: document.querySelector('[data-testid="mirror-placeholder"]')?.textContent || "",
    }));
    assert(pageInfo.metaCsp === "default-src 'self'", `meta CSP is ${pageInfo.metaCsp}`);
    assert(pageInfo.inlineScripts === 0, "inline script present");
    assert(pageInfo.inlineHandlers === 0, "inline event handler present");
    assert(pageInfo.panels === 3, `expected 3 panels, found ${pageInfo.panels}`);
    assert(/mirror not wired yet \(Slice 19\)/.test(pageInfo.mirror), "mirror placeholder text missing");

    let st = await stateOf(page);
    if (!st.seatDisplay) {
      await page.click('[data-testid="seat-generate"]');
      st = await waitFor(page, (s) => !!s.seatDisplay, 10000, "seat key generated");
    }
    assert(/^[A-Z2-7]{52}-[A-Z2-7]{4}$/.test(st.seatDisplay), "seat display has the wrong format");
    const domKey = (await page.textContent('[data-testid="seat-key"]')) || "";
    const domChk = (await page.textContent('[data-testid="seat-checksum"]')) || "";
    const domId = (await page.textContent('[data-testid="seat-id"]')) || "";
    assert(domKey === st.seatKey && domChk === st.seatChecksum && domId === st.seatId, "seat display DOM mismatch");
    // Export is shown once in the page, never logged; then hidden.
    await page.click('[data-testid="seat-export"]');
    const exported = await page.inputValue('[data-testid="seat-export-out"]');
    assert(/^[A-Z2-7]{52}$/.test(exported), "exported seed is not 52 base32 characters");
    await page.click('[data-testid="seat-hide-export"]');
    assert((await page.inputValue('[data-testid="seat-export-out"]')) === "", "export not cleared");
    // Import round-trip of the same seed (seed stays in the browser).
    await page.fill('[data-testid="seat-import-in"]', exported);
    await page.click('[data-testid="seat-import"]');
    await page.waitForTimeout(300);
    const st2 = await stateOf(page);
    assert(st2.seatDisplay === st.seatDisplay, "import changed the seat key");
    // Reload: the key comes back from IndexedDB.
    await page.reload({ waitUntil: "load" });
    await page.waitForFunction(() => window.__ldahConsole && typeof window.__ldahConsole.getState === "function", null, { timeout: 10000 });
    const st3 = await waitFor(page, (s) => !!s.seatDisplay, 15000, "seat key loaded from IndexedDB after reload");
    assert(st3.seatDisplay === st.seatDisplay && st3.seatId === st.seatId, "seat key not persisted in IndexedDB");
    assert(cspViolations.length === 0, `CSP violations: ${cspViolations.join(" | ")}`);
    const result = {
      chromium_version: chromiumVersion,
      seat_display: st.seatDisplay,
      seat_key: st.seatKey,
      seat_checksum: st.seatChecksum,
      seat_id: st.seatId,
      meta_csp: pageInfo.metaCsp,
      inline_scripts: pageInfo.inlineScripts,
      panels: pageInfo.panels,
      mirror_placeholder: pageInfo.mirror.trim(),
      persisted_in_indexeddb: true,
      export_shown_once_and_hidden: true,
      csp_violations: cspViolations.length,
    };
    fs.writeFileSync(OUT, JSON.stringify(result, null, 2));
    out("seat", { chromium_version: chromiumVersion, seat_display: st.seatDisplay, seat_id: st.seatId });
    console.log(`CONSOLE_SEAT_DISPLAY=${st.seatDisplay}`);
    console.log(`CONSOLE_SEAT_ID=${st.seatId}`);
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
    const auditTail = await page.$$eval('[data-testid="audit-tail"] li', (els) => els.map((e) => e.textContent));
    assert(auditTail.some((l) => l.includes("binding.verified")), "audit tail has no binding event");
    assert(auditTail.some((l) => l.includes("state.get") && l.includes("ok")), "audit tail has no state.get result");
    assert(auditTail.some((l) => l.includes("app.uninstall") && l.includes("denied")), "audit tail has no denied result");

    const tEnd = Date.now();
    await page.click('[data-testid="end-session"]');
    const ended = await waitFor(page, (s) => s.channelState === "ended" || s.pageState === "ended", 8000, "session ended");
    out("session_ended", { wall_ms: Date.now() - tEnd, page_state: ended.pageState });

    const result = {
      chromium_version: chromiumVersion,
      seat_id: st.seatId,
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
      session_end_wall_ms: Date.now() - tEnd,
      audit_tail: auditTail,
      csp_violations: cspViolations.length,
    };
    fs.writeFileSync(OUT, JSON.stringify(result, null, 2));
    out("connect_summary", {
      arm_code_entry_to_channel_ms: boundWallMs,
      first_state_ms: withState.firstStateMs,
      denied: `${result.denied_status} ${result.denied_error_code}`,
    });
    console.log(
      `CONSOLE_RESULT bound_ms=${boundWallMs} first_state_ms=${withState.firstStateMs} denied=${result.denied_status} ${result.denied_error_code} session_end_ms=${result.session_end_wall_ms}`,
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
      chromium_version: chromiumVersion,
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
