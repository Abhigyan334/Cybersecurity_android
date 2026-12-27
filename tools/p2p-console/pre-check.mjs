#!/usr/bin/env node
// Slice 21 (CI cycle time): loads the static console page in headless Chromium (Playwright
// pinned, same version as CI) and fails on page errors, CSP errors or a missing console
// object. Run through tools/p2p-console/pre-check.sh (it sets the local library paths).
import { spawn } from "node:child_process";
import { chromium } from "playwright";

const PORT = 8799;
const URL = `http://127.0.0.1:${PORT}/`;

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
}

async function waitForServer() {
  const deadline = Date.now() + 10000;
  while (Date.now() < deadline) {
    try {
      const res = await fetch(URL);
      if (res.ok) return;
    } catch {
      // not up yet
    }
    await sleep(200);
  }
  throw new Error(`static console server did not start on ${URL}`);
}

const stub = spawn(process.execPath, ["tools/signal-stub/server.mjs", "--port", String(PORT), "--log", "/dev/null", "--static", "web"], {
  stdio: "ignore",
});

let browser = null;
try {
  await waitForServer();
  browser = await chromium.launch({ args: ["--no-sandbox"] });
  const page = await browser.newPage();
  const errors = [];
  page.on("pageerror", (e) => errors.push(`pageerror: ${e.message}`));
  page.on("console", (m) => {
    if (m.type() === "error") errors.push(`console.error: ${m.text()}`);
  });
  await page.goto(URL, { waitUntil: "load", timeout: 15000 });
  await page.waitForFunction(() => window.__ldahConsole && typeof window.__ldahConsole.getState === "function", null, {
    timeout: 10000,
  });
  const state = await page.evaluate(() => window.__ldahConsole.getState());
  const panels = await page.locator("section.card").count();
  if (panels !== 4) throw new Error(`expected 4 panels, found ${panels}`);
  if (!state || typeof state.pageState !== "string") throw new Error("console state is missing pageState");
  if (errors.length > 0) throw new Error(`page reported errors:\n${errors.join("\n")}`);
  console.log(`PRE-CHECK OK chromium=${browser.version()} panels=${panels} pageState=${state.pageState}`);
} catch (e) {
  console.error("PRE-CHECK FAIL", e && e.message ? e.message : e);
  process.exitCode = 1;
} finally {
  if (browser) await browser.close().catch(() => {});
  stub.kill("SIGTERM");
}
