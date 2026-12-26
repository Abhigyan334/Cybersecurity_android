// D61 (Slice 11): Playwright driver for the controller page, run in the emulator job.
//
// Steps:
//   1. Sign in on ws-scrcpy-web (same browser context; cookies are host-scoped so the
//      controller's stream iframe on the same host shares them).
//   2. Open the controller page on the relay origin, sign in with the operator token, and
//      assert the device appears in the list.
//   3. Click the device: POST /v1/devices/{id}/sessions (session_start), the embed iframe
//      loads and plays; wait for a first decoded media frame.
//   4. Tap the debug counter through the transparent touch overlay: the target device
//      coordinates come from a uiautomator dump (never hard-coded); the controller's own
//      mapping (mapDeviceToClient) turns them into a CSS point; page.mouse clicks there.
//      Then assert the on-device counter incremented (`TAPS=1` in a fresh dump).
//   5. Click End session (session_end), assert the session view is gone.
//   6. D63 Tools panel: state block, searchable app list, last command result.
//   7. D66: click Uninstall for UNINSTALL_PKG in the Tools panel -> POST app/uninstall ->
//      202 with an approval request id (pending); the Pending approvals screen lists it
//      with Approve/Deny. The driver only requests; CI decides with the approver seats.
//   8. D68: click Request release -> POST /v1/devices/{id}/release -> 202 pending approval
//      (action release_requested). The driver only requests; CI approves with the approver
//      seats and enters the code on the harness Settings screen.
//   9. Print `LDAH_CONTROLLER_DRIVER {...}`; exit 0 only when every check passed.
//
// Env: WSSW_DIR, WSSW_URL (https://127.0.0.1:8444), LDAH_USER, LDAH_PASS,
//      RELAY_URL (https://127.0.0.1:8443), OP_TOKEN, DEVICE_ID, TAP_X, TAP_Y,
//      HOST_ADB (adb binary), HOST_SERIAL (emulator serial), SHOT (png path),
//      SHOT_END (png path), AFTER_XML (path for the post-tap dump), FRAME_TIMEOUT_MS,
//      UNINSTALL_PKG (disposable package for the D66 approval request; optional).
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';

const wsswDir = process.env.WSSW_DIR;
const require = createRequire(path.join(wsswDir, 'package.json'));
const { chromium } = require('@playwright/test');

const wsswUrl = process.env.WSSW_URL;
const relayUrl = process.env.RELAY_URL;
const user = process.env.LDAH_USER;
const pass = process.env.LDAH_PASS;
const opToken = process.env.OP_TOKEN;
const deviceId = process.env.DEVICE_ID;
const tapX = Number(process.env.TAP_X);
const tapY = Number(process.env.TAP_Y);
const hostAdb = process.env.HOST_ADB || 'adb';
const hostSerial = process.env.HOST_SERIAL;
const shot = process.env.SHOT || 'artifacts/controller-page.png';
const shotEnd = process.env.SHOT_END || 'artifacts/controller-end.png';
const afterXml = process.env.AFTER_XML || 'artifacts/controller-after.xml';
const frameTimeoutMs = Number(process.env.FRAME_TIMEOUT_MS || 120000);
const uninstallPkg = process.env.UNINSTALL_PKG || '';

const result = {
    login: false,
    controllerLoaded: false,
    deviceListed: false,
    deviceText: '',
    sessionStarted: false,
    sessionId: null,
    embedUrl: null,
    frames: 0,
    status: '',
    mapping: null,
    tapResult: null,
    chipText: '',
    counterBefore: null,
    counterAfter: null,
    sessionEnded: false,
    shot: false,
    error: null,
    logs: [],
    // D63 Tools panel checks.
    toolsState: null,
    toolsStateText: '',
    toolsAppsCount: 0,
    toolsAppsHasHarness: false,
    toolsSearchCount: 0,
    toolsSearchText: '',
    toolsResultText: '',
    toolsOk: false,
    // D66 approval request opened from the Tools panel.
    approvalId: null,
    approvalStatus: null,
    approvalHttpStatus: null,
    approvalResultText: '',
    approvalsCount: 0,
    approvalsScreenOk: false,
    // D68 release request opened from the controller.
    releaseApprovalId: null,
    releaseStatus: null,
    releaseHttpStatus: null,
    releaseResultText: '',
    releaseOk: false,
};

function dumpTexts() {
    try {
        execFileSync(hostAdb, ['-s', hostSerial, 'shell', 'uiautomator', 'dump', '/sdcard/ldah-ctl-ui.xml'], {
            encoding: 'utf8',
            timeout: 30000,
            stdio: 'ignore',
        });
        const xml = execFileSync(hostAdb, ['-s', hostSerial, 'exec-out', 'cat', '/sdcard/ldah-ctl-ui.xml'], {
            encoding: 'utf8',
            timeout: 30000,
        });
        if (afterXml) fs.writeFileSync(afterXml, xml);
        const match = /text="(TAPS=\d+)"/.exec(xml);
        return match ? match[1] : null;
    } catch (e) {
        return null;
    }
}

const browser = await chromium.launch({ headless: true, args: ['--no-sandbox'] });
let context = null;
try {
    context = await browser.newContext({
        ignoreHTTPSErrors: true,
        viewport: { width: 1100, height: 1000 },
        deviceScaleFactor: 1,
    });
    // Count decoded video frames in every frame (the stream runs inside the iframe).
    await context.addInitScript(() => {
        window.__ldahFrames = 0;
        const Orig = window.VideoDecoder;
        if (!Orig) return;
        window.VideoDecoder = class extends Orig {
            constructor(init) {
                const output = init.output;
                super({
                    ...init,
                    output: (frame) => {
                        window.__ldahFrames += 1;
                        output(frame);
                    },
                });
            }
        };
    });

    const page = await context.newPage();
    page.on('console', (m) => result.logs.push(`console.${m.type()}: ${m.text()}`));
    page.on('pageerror', (e) => result.logs.push(`pageerror: ${e.message}`));

    // 1. Sign in on ws-scrcpy-web so the embed iframe can authenticate (cookies are host-scoped).
    result.counterBefore = dumpTexts();
    await page.goto(`${wsswUrl}/`, { waitUntil: 'domcontentloaded', timeout: 30000 });
    if ((await page.locator('form#f').count()) > 0) {
        await page.locator('#u').fill(user);
        await page.locator('#p').fill(pass);
        await page.locator('form#f button[type="submit"]').click();
        await page.waitForFunction(() => !document.querySelector('form#f'), null, { timeout: 30000 });
    }
    result.login = true;

    // 2. Controller page on the relay origin: sign in with the operator token.
    await page.goto(`${relayUrl}/`, { waitUntil: 'domcontentloaded', timeout: 30000 });
    await page.locator('#token').fill(opToken);
    await page.locator('#loginBtn').click();
    const item = page.locator(`#deviceList li[data-device-id="${deviceId}"]`);
    await item.waitFor({ state: 'visible', timeout: 30000 });
    result.controllerLoaded = true;
    result.deviceListed = true;
    result.deviceText = ((await item.innerText()) || '').replace(/\s+/g, ' ').trim();

    // 3. Open the device: session_start + embed iframe; wait for a first media frame.
    await item.locator('button.device').click();
    await page.waitForFunction(() => {
        const c = window.__ldahController;
        return !!(c && c.getState().session);
    }, null, { timeout: 30000 });
    const state = await page.evaluate(() => window.__ldahController.getState());
    result.sessionStarted = true;
    result.sessionId = state.session.session_id;
    result.embedUrl = state.session.ws_scrcpy_url;
    await page.locator('#session').waitFor({ state: 'visible', timeout: 15000 });

    const deadline = Date.now() + frameTimeoutMs;
    let frame = null;
    while (Date.now() < deadline) {
        frame = page.frames().find((f) => f.url().includes('/embed.html'));
        if (frame) {
            const frames = await frame.evaluate(() => window.__ldahFrames || 0).catch(() => 0);
            const statusText = await frame
                .locator('#status')
                .textContent({ timeout: 1000 })
                .catch(() => '');
            result.frames = frames;
            result.status = (statusText || '').trim();
            if (frames > 0) break;
            if (/^error:/.test(result.status)) break;
        }
        await page.waitForTimeout(500);
    }
    if (result.frames > 0) {
        // 4. Tap the debug counter through the touch overlay.
        await page.waitForTimeout(500);
        const point = await page.evaluate(
            ([x, y]) => window.__ldahController.mapDeviceToClient(x, y),
            [tapX, tapY],
        );
        result.mapping = await page.evaluate(() => window.__ldahController.layout());
        await page.mouse.click(point.x, point.y);
        await page.waitForFunction(
            () => {
                const r = window.__ldahController.getState().lastResult;
                return !!(r && r.command_id);
            },
            null,
            { timeout: 20000 },
        );
        result.tapResult = await page.evaluate(() => window.__ldahController.getState().lastResult);
        result.chipText = ((await page.locator('#chipResult').innerText()) || '').trim();
        await page.waitForTimeout(1500);
        if (shot) await page.screenshot({ path: shot, fullPage: false });
        result.shot = true;
        result.counterAfter = dumpTexts();
    }
    // 5. End the session (session_end).
    await page.locator('#endBtn').click();
    await page.waitForFunction(
        () => {
            const c = window.__ldahController;
            return !!(c && !c.getState().session);
        },
        null,
        { timeout: 30000 },
    );
    await page.locator('#session').waitFor({ state: 'hidden', timeout: 15000 });
    result.sessionEnded = true;
    await page.waitForTimeout(500);
    if (shotEnd) await page.screenshot({ path: shotEnd, fullPage: false });

    // 6. D63 Tools panel: state block, searchable app list, last command result.
    await page.locator('#stateBtn').click();
    await page.waitForFunction(
        () => {
            const t = window.__ldahController.getTools();
            return !!(t && t.state && typeof t.state.battery_percent === 'number');
        },
        null,
        { timeout: 30000 },
    );
    result.toolsState = await page.evaluate(() => window.__ldahController.getTools().state);
    result.toolsStateText = ((await page.locator('#stateBlock').innerText()) || '').trim();
    await page.locator('#appsBtn').click();
    await page.waitForFunction(
        () => {
            const t = window.__ldahController.getTools();
            return !!(t && t.apps && t.apps.length > 0);
        },
        null,
        { timeout: 90000 },
    );
    const apps = await page.evaluate(() => window.__ldahController.getTools().apps);
    result.toolsAppsCount = apps.length;
    result.toolsAppsHasHarness = apps.some((a) => a.package === 'dev.ldah.harness');
    await page.locator('#appSearch').fill('dev.ldah.harness');
    await page
        .waitForFunction(
            (total) => {
                const n = document.querySelectorAll('#appList li').length;
                return n > 0 && n < total;
            },
            result.toolsAppsCount,
            { timeout: 10000 },
        )
        .catch(() => {});
    result.toolsSearchCount = await page.locator('#appList li').count();
    result.toolsSearchText = ((await page.locator('#appList').innerText()) || '').slice(0, 200);
    result.toolsResultText = ((await page.locator('#toolResult').innerText()) || '').trim();
    await page.locator('#appSearch').fill('');

    // 7. D66: destructive action -> approval request from the Tools panel (202 pending).
    if (uninstallPkg) {
        const uninstallBtn = page.locator(
            `#appList li[data-package="${uninstallPkg}"] button[data-testid="app-uninstall"]`,
        );
        await uninstallBtn.scrollIntoViewIfNeeded({ timeout: 15000 });
        await uninstallBtn.click();
        await page.waitForFunction(
            (pkg) => {
                const t = window.__ldahController.getTools();
                return !!(t && t.toolResult && t.toolResult.action === 'uninstall' && t.toolResult.args && t.toolResult.args.package === pkg);
            },
            uninstallPkg,
            { timeout: 30000 },
        );
        const toolResult = await page.evaluate(() => window.__ldahController.getTools().toolResult);
        result.approvalId = toolResult.approval_id || null;
        result.approvalStatus = toolResult.status || null;
        result.approvalHttpStatus = toolResult.httpStatus || null;
        result.approvalResultText = ((await page.locator('#toolResult').innerText()) || '').trim();
        await page.waitForFunction(
            (id) => {
                const a = window.__ldahController.getApprovals();
                return !!(a && Array.isArray(a.approvals) && a.approvals.some((x) => x.approval_id === id));
            },
            result.approvalId,
            { timeout: 15000 },
        );
        const approvals = await page.evaluate(() => window.__ldahController.getApprovals().approvals);
        result.approvalsCount = approvals.length;
        const listed = approvals.find((a) => a.approval_id === result.approvalId);
        const rowButtons = await page
            .locator(`#approvalList li[data-approval-id="${result.approvalId}"] button[data-testid="approval-approve"]`)
            .count();
        result.approvalsScreenOk = !!(listed && listed.status === 'pending' && listed.package === uninstallPkg && rowButtons === 1);
    }

    // 8. D68: Request release -> approval request (202 pending, action release_requested).
    await page.locator('#releaseBtn').click();
    await page.waitForFunction(
        () => {
            const r = window.__ldahController.getRelease();
            return !!(r && r.result && r.result.approval_id);
        },
        null,
        { timeout: 30000 },
    );
    const release = await page.evaluate(() => window.__ldahController.getRelease().result);
    result.releaseApprovalId = release.approval_id || null;
    result.releaseStatus = release.status || null;
    result.releaseHttpStatus = release.httpStatus || null;
    result.releaseResultText = ((await page.locator('#releaseResult').innerText()) || '').trim();
    result.releaseOk = !!(
        release.httpStatus === 202 &&
        release.status === 'pending' &&
        release.action === 'release_requested' &&
        typeof release.approval_id === 'string' &&
        release.approval_id.length > 0
    );
} catch (err) {
    result.error = err && err.message ? err.message : String(err);
    try {
        const pages = context ? context.pages() : [];
        if (pages.length > 0) await pages[pages.length - 1].screenshot({ path: shot, fullPage: false });
    } catch {
        // no page to capture
    }
} finally {
    await browser.close();
}

const tapOk =
    result.tapResult &&
    result.tapResult.status === 'ok' &&
    result.tapResult.action === 'tap' &&
    Number.isFinite(tapX) &&
    Number.isFinite(tapY);
const toolsOk =
    !!result.toolsState &&
    typeof result.toolsState.battery_percent === 'number' &&
    typeof result.toolsState.storage_free_kb === 'number' &&
    typeof result.toolsState.foreground_pkg === 'string' &&
    result.toolsAppsCount > 0 &&
    result.toolsAppsHasHarness &&
    result.toolsSearchCount >= 1 &&
    result.toolsSearchCount < result.toolsAppsCount &&
    result.toolsSearchText.includes('dev.ldah.harness');
result.toolsOk = toolsOk;
const approvalOk =
    !uninstallPkg ||
    (result.approvalHttpStatus === 202 &&
        result.approvalStatus === 'pending' &&
        typeof result.approvalId === 'string' &&
        result.approvalId.length > 0 &&
        result.approvalsScreenOk);
result.approvalOk = approvalOk;
const passed =
    result.login &&
    result.deviceListed &&
    result.sessionStarted &&
    result.frames > 0 &&
    !!tapOk &&
    result.counterBefore !== result.counterAfter &&
    result.counterAfter !== null &&
    result.sessionEnded &&
    toolsOk &&
    approvalOk &&
    result.releaseOk &&
    !result.error;
result.passed = passed;
result.tapCoords = { x: tapX, y: tapY };
result.logs = result.logs.slice(-15);
console.log(`LDAH_CONTROLLER_DRIVER ${JSON.stringify(result)}`);
process.exit(passed ? 0 : 1);
