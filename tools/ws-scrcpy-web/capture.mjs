// D57 step 5: capture the emulator screen inside the ws-scrcpy-web embed page.
// Signs in on the HTTPS origin (login is on), opens embed.html for the relay tunnel serial,
// counts decoded frames through a VideoDecoder wrapper installed before page scripts, and
// writes a screenshot.
//
// Env: WSSW_DIR, BASE_URL (https://127.0.0.1:8444), LDAH_USER, LDAH_PASS, DEVICE,
//      SHOT (png path), FRAME_TIMEOUT_MS.
import { execFileSync } from 'node:child_process';
import { createRequire } from 'node:module';
import path from 'node:path';

const wsswDir = process.env.WSSW_DIR;
const require = createRequire(path.join(wsswDir, 'package.json'));
const { chromium } = require('@playwright/test');

const baseURL = process.env.BASE_URL;
const user = process.env.LDAH_USER;
const pass = process.env.LDAH_PASS;
const device = process.env.DEVICE;
const shot = process.env.SHOT || 'artifacts/ws-scrcpy-frame.png';
const frameTimeoutMs = Number(process.env.FRAME_TIMEOUT_MS || 90000);

const result = {
    login: false,
    status: '',
    connected: false,
    frames: 0,
    secureContext: false,
    hasVideoDecoder: false,
    shot: false,
    scrcpyServer: null,
    psError: null,
    psCandidates: [],
    deviceUptimeSec: null,
    error: null,
};

// D57 step 4: while the stream is live, show scrcpy-server on the device and its user.
function probeDevice(adbBin, serial) {
    if (!adbBin) return;
    try {
        const run = (args) =>
            execFileSync(adbBin, ['-s', serial, 'shell', ...args], {
                encoding: 'utf8',
                env: process.env,
                timeout: 30000,
            });
        const splitLines = (out) =>
            out
                .split(/\r?\n/)
                .map((l) => l.trim())
                .filter(Boolean);
        const isScrcpy = (l) => l.includes('com.genymobile.scrcpy.Server');
        // The Android 15 kernel comm is `app_process`; the scrcpy server is the argv after it
        // (run 51889259952). Plain `ps -A` also truncates NAME when stdout is a pipe
        // (run 51888400540). So: try `ps -A -o USER,PID,NAME,ARGS` (full command line), then
        // the USER,PID,NAME table, then /proc/<pid>/cmdline for each app_process pid.
        let line = '';
        try {
            line = splitLines(run(['ps', '-A', '-o', 'USER,PID,NAME,ARGS'])).find(isScrcpy) || '';
        } catch (e) {
            result.psError = e && e.message ? e.message : String(e);
        }
        if (line) {
            result.scrcpyServer = { user: line.split(/\s+/)[0], line };
        } else {
            const tableLines = splitLines(run(['ps', '-A', '-o', 'USER,PID,NAME']));
            result.psCandidates = tableLines.filter((l) => /scrcpy|app_process/i.test(l)).slice(0, 5);
            const cmdlines = splitLines(
                run(['for p in $(pidof app_process); do printf "%s " "$p"; tr "\\0" " " < /proc/$p/cmdline; echo; done']),
            );
            const hit = cmdlines.find(isScrcpy);
            if (hit) {
                const pid = hit.split(/\s+/)[0];
                const row = tableLines.find((l) => l.split(/\s+/)[1] === pid);
                result.scrcpyServer = {
                    user: row ? row.split(/\s+/)[0] : null,
                    pid,
                    line: hit,
                };
            }
        }
    } catch (e) {
        result.psError = e && e.message ? e.message : String(e);
    }
    try {
        const uptime = execFileSync(adbBin, ['-s', serial, 'shell', 'cat', '/proc/uptime'], {
            encoding: 'utf8',
            env: process.env,
            timeout: 15000,
        }).trim();
        const seconds = Number.parseFloat(uptime.split(/\s+/)[0]);
        if (Number.isFinite(seconds)) result.deviceUptimeSec = Math.round(seconds);
    } catch {
        // uptime is informational only
    }
}

const browser = await chromium.launch({ headless: true, args: ['--no-sandbox'] });
try {
    const context = await browser.newContext({
        ignoreHTTPSErrors: true,
        viewport: { width: 480, height: 1000 },
        deviceScaleFactor: 1,
    });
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
    const logs = [];
    page.on('console', (m) => logs.push(`console.${m.type()}: ${m.text()}`));
    page.on('pageerror', (e) => logs.push(`pageerror: ${e.message}`));
    try {
        // The login page is served on the app origin; it also mints the instance token cookie.
        await page.goto(`${baseURL}/`, { waitUntil: 'domcontentloaded', timeout: 30000 });
        if ((await page.locator('form#f').count()) > 0) {
            await page.locator('#u').fill(user);
            await page.locator('#p').fill(pass);
            await page.locator('form#f button[type="submit"]').click();
            await page.waitForFunction(() => !document.querySelector('form#f'), null, { timeout: 30000 });
        }
        result.login = true;
        const embedUrl =
            `${baseURL}/embed.html?device=${encodeURIComponent(device)}` +
            // secure=true: embed defaults to ws:// and the HTTPS listener only accepts wss://.
            '&codec=h264&audio=false&keyboard=false&maxSize=1024&secure=true';
        await page.goto(embedUrl, { waitUntil: 'domcontentloaded', timeout: 30000 });
        const env = await page.evaluate(() => ({
            secureContext: window.isSecureContext,
            hasVideoDecoder: typeof window.VideoDecoder !== 'undefined',
        }));
        result.secureContext = env.secureContext;
        result.hasVideoDecoder = env.hasVideoDecoder;

        const deadline = Date.now() + frameTimeoutMs;
        while (Date.now() < deadline) {
            const statusText = (await page.locator('#status').count())
                ? ((await page.locator('#status').textContent()) || '').trim()
                : '';
            const frames = await page.evaluate(() => window.__ldahFrames || 0);
            result.status = statusText;
            result.frames = frames;
            if (/^error:/.test(statusText)) break;
            if (frames > 0) {
                result.connected = true;
                break;
            }
            await page.waitForTimeout(500);
        }
        // The stream is still open here: probe the device before the browser closes it.
        // Probe as soon as frames arrive (the stream and scrcpy-server live only while the
        // page is connected).
        probeDevice(process.env.ADB_BIN, device);
        // Let the last decoded frame land on the canvas before the screenshot.
        await page.waitForTimeout(1500);
        result.frames = await page.evaluate(() => window.__ldahFrames || 0);
        await page.screenshot({ path: shot, fullPage: false });
        result.shot = true;
    } catch (err) {
        result.error = err && err.message ? err.message : String(err);
        try {
            await page.screenshot({ path: shot, fullPage: false });
            result.shot = true;
        } catch {
            // no page to capture
        }
    }
    result.logs = logs.slice(-15);
} catch (err) {
    result.error = err && err.message ? err.message : String(err);
} finally {
    await browser.close();
}
console.log(`LDAH_SCRCPY_CAPTURE ${JSON.stringify(result)}`);
process.exit(result.connected ? 0 : 1);
