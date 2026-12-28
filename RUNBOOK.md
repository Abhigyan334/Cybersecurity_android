# LDAH operator runbook (v1.0.0)

This runbook is for a person who has never seen the repository. It covers: enroll a seat,
arm a window, connect, end a session, what happens when the window expires, revoke a
seat, rotate a seat key, recover from a stuck capture process, verify the ledger by hand,
and the real-network rehearsal (no terminal needed for the rehearsal).

## 0. What you need

- **Lab phone** (phone A): Android phone with the LDAH harness app installed and onboarded
  (enrollment record present, Accessibility service enabled, overlay permission granted),
  connected to the lab network. The harness Settings screen is the control surface.
- **Operator browser** (phone B or a laptop): Chrome or Chromium 94+ (needs WebCodecs
  `VideoDecoder`; if it is missing the page says so and mirroring is off).
- **Operator console page**: the static files in `web/` (`index.html`, `console.css`,
  `console-core.js`, `console.js`, `vendor/tweetnacl.min.js`) served over HTTPS from the
  **same origin** as the signalling WebSocket. The page has CSP `default-src 'self'`, so
  the WebSocket must be same-origin. For lab/CI loopback tests, plain `http://127.0.0.1`
  with `ws://127.0.0.1` is allowed.
- **Signalling service**: a `wss://` WebSocket endpoint that forwards JSON frames between
  the two sockets in one room path `/room/<room_id>` (`knock`, `offer`, `answer`, `bye`).
  LDAH does not host one; the operator provides it. The page defaults its signalling URL
  to `wss://<page-host>/signal` (the harness joins `<signalling-url>/room/<room_id>`).

## 1. Enroll a seat

The seat key is generated in the operator browser and kept there (IndexedDB). Its private
seed never leaves the browser.

1. Open the console page over HTTPS in the operator browser.
2. In panel **Seat**, tap **Generate seat key**. The page shows the public key (base32),
   a checksum, a seat id, and the **Key fingerprint** (8 hex characters). Keep this page
   (or the same browser profile) for the rest of the flow.
3. Tap **Enroll string (paste on harness)** / copy the value shown in **Enroll string
   (paste on harness)**. It is 52 base32 characters, a dash, and 4 checksum characters.
4. On the lab phone, open the harness Settings screen and go to **Seats**.
5. Paste the enroll string into **Browser seat public key** and tap **Request seat
   enrollment**. The result line reads `RESULT=approval_requested id=... seat=... ... fp=<8 hex>`.
6. Compare the `fp=` value with the **Key fingerprint** shown on the page. They must be
   equal. If they differ, stop: a wrong key is being enrolled.
7. In **Pending approval**, type an approver id (for example `approver-a`) and tap
   **Approve**. Result: `RESULT=approved_1_of_2 by=approver-a`.
8. Type a second, **different** approver id and tap **Approve** again. Result:
   `RESULT=seat_enrolled seat=seat-...`. The same approver id twice is refused.
9. Repeat for each operator who needs access. The **Seat list** shows enrolled seats.

## 2. Arm a window

Only an explicit arm opens P2P reachability, for at most 5 minutes. The window ends with
the session; a new session needs a new window and a new arm code.

1. On the lab phone, open the harness Settings screen and go to **P2P signalling**.
2. Enter the signalling URL (for example `wss://signal.example/signal`; `ws://127.0.0.1`
   is accepted for local tests only) and tap **Save signalling URL**. Wait for
   `RESULT=saved`. An invalid URL is refused (`RESULT=refused:...`).
3. Under **P2P armed window**, enter the window length in seconds (default 60; clamped to
   300) and, if several seats are enrolled, the seat id to bind. Tap **Arm P2P window**.
4. Wait for `RESULT=armed seat=seat-...`. The on-device indicator appears (bound to the
   controller) and shows the **arm code** `XXXX-XXXX-XXXX`; the same code is on the
   Settings screen. The code is single use and is never written to disk or logs.
5. If you must cancel, tap **Disarm**. The indicator goes down and the window closes.

## 3. Connect

1. In the console page, panel **Connect**, check the **Signalling URL** (it defaults to
   `wss://<page-host>/signal`; `?signal=` in the page URL presets it).
2. Type the arm code from the lab phone into **Arm code** and tap **Connect**. The arm
   code field clears after binding.
3. Watch the **Session** panel: `channel: open, bound to <seat-id>`. Then the mirror
   starts: `video: waiting for video.config` → live picture in the letterboxed canvas,
   and the stats line shows fps, bitrate, frames, dropped, decoder queue, resolution and
   codec.
4. Watch the **Connection diagnostics** panel (live):
   - **Connection**: `connecting` → `bound` (or `not connected`).
   - **Path**: `DIRECT` or `RELAYED` (clear word).
   - **Candidate pair**: type `host` / `srflx` / `prflx` / `relay` with local and remote
     candidate types.
   - **Bytes sent / received** on the selected pair.
   - **Round-trip**: current round-trip time in ms (or `n/a`).
   - **Arm window left**: seconds left in the armed window, counting down.
5. Tap or drag on the canvas to send a tap or swipe to the device (mapped through the
   video letterbox to device coordinates). The result shows in the device and in **Last
   result** / **Audit tail**.
6. Use **Read device state**, **Campaign hold**, **Campaign resume** as needed. The denied
   command button shows a destructive command is refused without approvals.

If Connect fails, the page **Connect** panel shows the reason (`no offer: harness did not
answer in time (arm code consumed or window closed)`, `harness_proof_invalid`, `ice
failed`, `refused: ...`). Check that the window is still armed, the URL is right and the
arm code was read correctly; a consumed or expired arm code needs a new window.

## 4. End a session

1. Tap **End session** on the console page. The page state becomes `ended`, the channel
   closes, the decoder closes, the mirror notice says the session ended and the stream
   stopped.
2. On the lab phone the indicator goes down and the Settings result changes to
   `RESULT=window closed` (the window closed with the session, reason `session_ended`).
3. No video frames arrive after the end; the harness writes `video_stream_stopped` with
   `stop_reason = session_ended` and leaves no scrcpy `app_process` behind.

## 5. When the window expires

Windows auto-close at their deadline (max 5 minutes). If a session is live, the harness
pushes `window.closing` about one second before the close:

1. The page state becomes `window_expired`; the notice says the arm window expired, the
   stream stopped, and to re-arm the harness to continue. The decoder closes; no frames
   appear after the close.
2. The diagnostics panel shows **Arm window left** `0 s`.
3. On the phone the indicator goes down and the Settings result reads
   `RESULT=window closed`. The stream stop row says `stop_reason = window_expired`.
4. To continue, arm a **new** window (new arm code) and connect again. The old arm code is
   refused.

## 6. Revoke a seat

Seat changes need two distinct approver ids on the harness; there is no remote revoke.

1. On the lab phone Settings screen, under **Seats**, find **Remove a seat**.
2. Enter the seat id to remove (shown on the page and in the seat list) and tap
   **Request seat removal**.
3. Enter approver id 1 and tap **Approve** (`RESULT=approved_1_of_2`).
4. Enter a different approver id 2 and tap **Approve** (`RESULT=seat_revoked seat=...`).
   The audit ledger records `p2p_seat_revoked` with both approvers.
5. On the old operator browser, clear the site data for the console page (removes the
   seat seed from IndexedDB) or use **Generate seat key** to replace it.
6. A removed seat's knock is refused (`unknown_knocker`); the device does not need a
   restart.

## 7. Rotate a seat key

There is no in-place rotation: rotate by enrolling a new key and removing the old one.

1. If you need the old seed, tap **Export seed (show once)**, copy it, then **Hide
   export**; otherwise skip.
2. Tap **Generate seat key** on the console page. It creates a new keypair and stores the
   new seed in IndexedDB (the old seed is replaced in this browser). Note the new public
   key, seat id and 8-hex fingerprint.
3. Enroll the new seat on the harness with two approvers as in section 1. Confirm the
   `fp=` on the harness matches the new page fingerprint.
4. Remove the old seat id as in section 6 (two approvers). Do this after the new seat is
   enrolled so you do not lock yourself out.
5. End any open session and check the ledger (section 9). Remove the old seat id from
   operator records.

## 8. Recover from a stuck capture process

The scrcpy server runs on the phone as `app_process` launched over the harness's shell
entry. The harness kills it on stream stop, session end, window close and stream failure.

1. If the mirror freezes: a stall of 8 seconds without a frame restarts the stream once
   automatically; a second stall stops the stream (`stop_reason = stalled`) and the page
   stops decoding. **End session** (page) or **Disarm** (harness Settings) and arm a new
   window.
2. If the page is gone or unresponsive: on the lab phone tap **Disarm** in the P2P armed
   window section, or wait for the window to expire (max 5 minutes). The window close
   stops the stream and kills the server.
3. If the harness itself is stuck: force-stop the LDAH harness app from Android Settings
   → Apps → LDAH → Force stop, then open the harness Settings screen again. A new arm
   window creates a new server process; the old one is killed with the old session.
4. If a `com.genymobile.scrcpy.Server` process still runs after the window closed (rare),
   reboot the lab phone. Do not use adb root; none is needed.
5. Never leave the phone armed without an operator watching: the arm code is readable on
   screen while the window is open.

## 9. Verify the ledger

The harness writes one JSON row per line to its app-private file
`files/audit/ledger.jsonl` and never updates or deletes rows. Every row is linked by a
SHA-256 hash chain.

### With the script (off-device copy)

1. Copy the ledger off the phone (in CI this is `adb shell run-as dev.ldah.harness cat
   files/audit/ledger.jsonl > ledger.jsonl`).
2. Run `python3 .github/scripts/verify_ledger.py ledger.jsonl` (add `--expect-p2p` after
   a P2P session to check the P2P rows; the CI script uses it). It prints `chain: OK - N
   rows verified` and `LEDGER VERIFY OK`.

### By hand (no app code)

1. Read the file line by line; each line is one row. `seq` starts at 1 and increases by 1.
2. `prev_hash` is `null` on row 1; on every later row it equals the previous row's
   `this_hash`.
3. For each row, build the canonical row: the row object **without** `this_hash` (and
   without the relay-only fields `relay_chain` and `ingest_status`), serialized as RFC 8785
   canonical JSON (keys sorted, no whitespace, UTF-8).
4. Compute `SHA-256(prev_material || canonical_row)` where `prev_material` is the 32 raw
   bytes of the previous row's `this_hash`, or 32 zero bytes for row 1, and `||` is byte
   concatenation. The lowercase hex result must equal the row's `this_hash`.
5. A changed, reordered or missing middle row breaks the chain. Trailing rows deleted from
   the file are found by comparing with an earlier off-device copy (a gap in `seq`).
6. Keep the verified copy; it is the off-device record of the session.

## 10. Real-network rehearsal (D99)

Goal: connect over a real network (not the CI loopback) and record what happened. **No
step here needs a terminal.** Everything is visible on the phone screens and the console
page.

Setup:

1. Prepare phone A (lab phone) with the harness installed and onboarded. Turn **Wi-Fi
   off** and **mobile data on**. Note the carrier/network name.
2. Prepare phone B (operator) on **Wi-Fi** (a different network from phone A's mobile
   data). Open Chrome (or Chromium 94+) and go to the console page over **HTTPS** at the
   same host as the signalling service (for example `https://<host>/`). The page
   **Connect** panel should show `wss://<host>/signal`.
3. On phone A, harness Settings → **P2P signalling**: enter the real `wss://` signalling
   URL and tap **Save signalling URL** → `RESULT=saved`.
4. On phone B, generate the seat key, enroll it on phone A with two approvers (section 1),
   and compare the fingerprints (`fp=` on phone A vs **Key fingerprint** on the page).
5. On phone A, arm a window for 120 seconds for that seat (section 2). Note the arm code
   shown on screen / indicator.
6. On phone B, type the arm code and tap **Connect**. Watch the **Connection diagnostics**
   panel and the mirror.

Record, on paper or a note, for the outcome:

- **Outcome** (pick one): connected **DIRECT**; connected **RELAYED**; no offer; ICE
  failed; video missing; input failed; other (write the page message).
- **Diagnostics panel at the time the picture is live**: Connection, Path (`DIRECT` /
  `RELAYED`), Candidate pair (type with local/remote), Bytes sent / received, Round-trip
  ms, Arm window left seconds.
- **Environment**: phone A model and Android version, phone B model and Android version,
  Chrome version, carrier/network on phone A, Wi-Fi network on phone B, date and time.
- **Result checks**: is the picture live in the canvas (not stretched)? Does a tap on the
  canvas change the device screen? Does the stats line show fps and frames? Does the
  **Arm window left** count down? After **End session**, does the harness Settings show
  `RESULT=window closed` and the indicator go down?

If it fails to connect, report back (no secrets):

- the exact page error message in the **Connect** panel and the page state;
- the **Connection diagnostics** values (Connection, Path, Candidate pair, Bytes,
  Round-trip, Arm window left);
- the harness Settings `RESULT=` line (`armed`, `window closed`, or `refused:<code>
  <message>`), and whether the indicator showed ARMED or ACTIVE;
- phone A network (Wi-Fi off / mobile data on, carrier) and phone B network;
- the host and scheme used for the page and signalling (`https://` + `wss://`), and the
  Chrome version;
- screenshots of the diagnostics panel and the harness Settings result line.

Never report the arm code, the seat seed (52-character export) or any private key.

## 11. Provisioning and unattended mode (D104-D109)

This section is for a device that stays in a rack or on another floor: nobody is at the
device when the operator opens a session.

### Produce the provisioning file (operator build step)

The file is `assets/ldah_provisioning.json` inside the APK. Put these fields in it:

- `signalling_url`: the signalling service URL. `wss://host[:port][/path]`; `ws://127.0.0.1`
  is allowed only for local tests (for example `ws://127.0.0.1:8787/signal`).
- `inventory_id`: a 128-bit room name as 26 lowercase base32 characters
  (`a-z`, `2-7`). It names the room; it is not a secret.
- `mode`: `"attended"` or `"unattended"`.
- `indicator` (optional): `"on"` or `"off"` (default `"off"`).
- `ice_servers` (optional, Slice 25 D127): array of `{urls, username?, credential?}` for
  STUN/TURN. Absent means one public STUN entry (`stun:stun.cloudflare.com:3478`). TURN is
  optional: the code already supports it, so you add it later by changing this field only
  (no app code change; on the device, re-run the same build with
  `-Pldah.provisioning.ice_servers='[{"urls":["turn:..."],"username":"...","credential":"..."}]'`;
  on the console, paste the same JSON in the **ICE servers** field).
  The audit row `ice_config_applied` records only the entry count and whether a TURN entry
  is present (`LDAH_ICE_CONFIG entries=N turn=true|false`); credentials are never written
  or logged.

Example (unattended, no overlay):

```json
{"inventory_id":"aaaqeayeaudaocajbifqydiob4","mode":"unattended","signalling_url":"wss://signal.example/signal","indicator":"off"}
```

Optional `ice_servers` example (one STUN and one TURN entry; omit the field for the default
one public STUN entry):

```json
{"ice_servers":[{"urls":"stun:stun.cloudflare.com:3478"},{"urls":["turn:turn.example:3478?transport=udp"],"username":"u","credential":"c"}]}
```

Build it with the Gradle properties (the build task `generateProvisioning` writes the asset;
it makes a random `inventory_id` when you do not give one):

```bash
./gradlew :app:assembleDebug \
  -Pldah.provisioning.url=wss://signal.example/signal \
  -Pldah.provisioning.mode=unattended \
  -Pldah.provisioning.indicator=off
```

For a fixed `inventory_id`, write the JSON file into `app/src/main/assets/` before the build
(or pass the URL/mode properties and read the generated id from the APK:
`unzip -p app/build/outputs/apk/debug/app-debug.apk assets/ldah_provisioning.json`). Without
the property and without the file the app behaves as in v1.0.0 (attended, manual settings,
arm code). Check the file before you ship: if it is malformed, has a bad URL or a bad mode,
the device fails closed (`RESULT=refused:<code> ...` on Settings) and does not start
presence.

### What the device does (unattended)

1. At process start, after a reboot (BOOT_COMPLETED) and after a process kill (the presence
   service is `START_STICKY`), the harness opens ONE outbound WebSocket to the presence room
   and sends its `presence` frame (`device_id`, `state`, `protocol`) on connect and every
   30 s. It reconnects on its own (1, 2, 4 ... 60 s) and at once on a network change.
2. It never opens an inbound port. `ss -lntup` on the device shows no listening socket
   owned by the harness.
3. The Settings screen shows the provisioning read-only. The "Arm P2P window" button is
   refused in unattended mode: no arm code is shown, generated or needed.
4. In unattended mode the overlay indicator is NOT drawn by default (it would paint over the
   fixture under test). Set `indicator: "on"` if you want the overlay back; the record is
   the `session_armed` / `session_active` ledger rows and the console banner.

### Connect from the roster (console)

1. Open the console page. In the **Roster** panel enter your `inventory_id` and the signalling
   URL, set **Window (min)** (1..30, default 5) and tap **Open roster**.
2. A device that announces itself shows as a row: `device_id`, `state`, `last seen`. Tap the
   row. The console knocks in the presence room, the device answers if the knock is signed by
   an enrolled seat and no session is active, the channel binds and the page shows the
   session. Run **Read device state** and the other buttons as usual.
3. Tap **End session**. The device returns to `idle` in the roster within 5 s, the presence
   socket stays open and the next tap connects again without a reconnect.
4. A device that stops announcing goes grey after 90 s and is removed from the roster after
   15 min. When it announces again it comes back with no operator action.

### If a session is refused

- `bye unknown_knocker` in the roster: the seat key is not enrolled on the device (or is
  revoked). Enroll it on the device with two approvers (section 1) and try again.
- `bye session_active`: a session or armed window is already open on the device. End it (or
  wait for its window to expire) and tap again.
- No offer after a tap: the device is unreachable, its presence frame is older than expected
  (row grey), or its provisioning file was rejected (check the on-device Settings line).
- After a process kill: no operator action is needed; presence returns by itself. If the
  device was force-stopped (Settings → Force stop, or `am force-stop`) the system does not
  restart it: open the app once on the device.

## 12. Operator-absent onboarding (Slice 23, D110–D117)

On a provisioned unit in unattended mode the harness finishes its own one-time enrolment
when no operator is at the device. This section is the operator view.

### Before the unit goes out (one-time, already part of staging)

The supervisor can only do the D49 walk when the one-time shell grants already exist (C5):

- Developer options enabled and the Accessibility service enabled and bound:
  `settings put global development_settings_enabled 1`,
  `settings put secure enabled_accessibility_services dev.ldah.harness/.persistence.HarnessAccessibilityService`,
  `settings put secure accessibility_enabled 1` (the same one-time grant as attended
  onboarding; the harness cannot grant Accessibility to itself before it has a shell).
- Overlay permission: `appops set dev.ldah.harness SYSTEM_ALERT_WINDOW allow` (the setup
  curtain is a `TYPE_APPLICATION_OVERLAY` window).
- Provisioning file in the APK with `"mode":"unattended"` (section 11).
- Optional: `settings put global adb_wifi_enabled 0` so the walk exercises the Wireless
  debugging switch and its "Allow on this network" dialog.

If the unit has never been staged (no Accessibility grant), the supervisor waits with
`onboard_wait reason=accessibility_not_bound` and does nothing else.

### What the device does

1. The supervisor lives in the presence service process and starts at process start,
   BOOT_COMPLETED, presence service start, on `ACTION_USER_PRESENT`, on a Wi-Fi network
   becoming available, and every 15 min from its periodic job
   (`OnboardingJobService`, job id 4231, persisted). State is in
   `files/onboarding/state.json`: `waiting`, `curtain`, `backoff`, `done`.
2. An attempt starts only when all hold: provisioned, unattended, Accessibility granted and
   bound, not DONE, no session active, no onboarding running, Wi-Fi connected, unlocked,
   screen on. A locked device is never woken; `onboard_wait reason=<reason>` is written once
   per state change (not per tick). The preconditions are checked again immediately before
   the curtain goes up; a failure there does not count as an attempt.
3. When the attempt starts the curtain shows "System update" / "Installing system update…
   Do not turn off your device". The existing enrolment walk runs as one bounded unit
   (90 s deadline; a lock, another app or a session aborts it). The curtain goes down within
   1 s of the walk ending; it has a 120 s watchdog.
4. After the first shell: `pm grant <pkg> WRITE_SECURE_SETTINGS` and a read-back, audited as
   `privilege_durability granted=true|false`. A failed grant never fails the enrolment.
   With the grant the self-heal loop restores the Accessibility service through
   `Settings.Secure` when it is off (`LDAH_SELF_HEAL_ACTIVATED`).
5. The shell transport experiments run (see THREAT_MODEL §8) and the choice plus endpoint
   are stored (`transport`, `transport_port` in `state.json`, `onboard_attempt` after_state).
   Slice 24: the switch is the real ADB request `tcpip:5555` over the wireless-debugging
   entry, proven on port 5557 and back; `ADB_ENABLED=1` is set and read back (`adb_enabled`).
   On boot the durable endpoint is probed: if it is gone and Wi-Fi is up it is restored over
   the wireless-debugging TLS path (no pairing UI, no curtain); without Wi-Fi
   `shell_unavailable reason=reboot_no_wifi` is audited and the harness waits.
6. Retry limits: at most one attempt per 30 min and 6 per 24 h, exponential backoff
   1/2/4/8/16/30 min (the 30 min spacing floor dominates the lower steps). After 6 failures
   in 24 h the supervisor stops and writes `onboard_backoff` with the count. Every attempt
   writes `onboard_attempt` with start reason, end reason, curtain ms, walk ms, transport
   and the experiment results.

Audit rows (all `transport=p2p`, `command_family=enrollment`): `onboard_wait`,
`onboard_attempt`, `onboard_backoff`, `privilege_durability`, then the walk rows
`onboarding_step` x6, `pairing_attempted`, `pairing_succeeded`, `shell_verified`.

### Setting `shell_transport`

Settings screen field "Onboarding shell transport": `auto` (default in unattended: run both
experiments, pick the least-exposure transport that survives), `wireless` (TLS
wireless-debugging port only, never opens 5555), `fixed` (adbd on 5555, falls back to
wireless only if the switch fails). Log lines `LdahOnboard`: `LDAH_TRANSPORT_SWITCH`,
`LDAH_TRANSPORT_EXPERIMENT`, `LDAH_ONBOARD_TRANSPORT`, `LDAH_SHELL_TRANSPORT`,
`LDAH_ONBOARD_DONE total_ms=...`.

### If onboarding does not finish

- `adb logcat -s LdahOnboard:I LdahOnboarding:I` — read the last `LDAH_ONBOARD_WAIT`,
  `LDAH_ONBOARD_ATTEMPT`, `LDAH_ONBOARD_CURTAIN_DOWN`, `LDAH_ONBOARD_WALK_FAIL`,
  `LDAH_ONBOARD_NEXT` lines.
- `run-as dev.ldah.harness cat files/onboarding/state.json` — state, failures,
  `next_attempt_ms`, transport choice.
- `waiting` with `last_wait_reason=accessibility_not_bound` or `no_wifi`: fix the
  precondition (enable the Accessibility service, connect Wi-Fi) and unlock the screen; the
  next trigger re-evaluates at once.
- `backoff`: wait for `next_attempt_ms`, or clear the state for a fresh attempt:
  `run-as dev.ldah.harness rm files/onboarding/state.json` (the supervisor then starts from
  `waiting` on the next trigger; existing walk rows in the ledger are kept).
- A failed walk after 6 attempts in 24 h stops with `onboard_backoff`; check the ledger and
  logcat for the step that failed, then continue as in the attended onboarding steps.
- Fixed 5555 exposure: set `shell_transport = wireless`, then clear the listener with
  `adb usb` or `setprop service.adb.tcp.port ""` and an adbd restart.

## 13. Peer hand-off and the post-boot shell (Slice 24, D118–D125)

### Handing the installer to another device (D121–D125)

1. On the enrolled unit open the harness Settings screen and scroll to "Hand off to another
   device". The card explains the one remaining step on the receiver (turn on Accessibility
   for the app) and has one button.
2. Tap "Hand off to another device". The harness copies its own base APK to
   `files/handoff/<handoff_label>.apk` (default `dev.ldah.harness.apk`) and opens the
   standard share sheet with type `application/vnd.android.package-archive` and the invite
   text. Pick a transfer method (for example Bluetooth, Nearby Share or a file manager) or
   dismiss the sheet; either way `handoff_shared` is audited when the chooser returns.
   Log lines (tag `LdahHandoff`): `LDAH_HANDOFF_OFFERED file=... bytes=... sha256=...`,
   `LDAH_HANDOFF_SHARED file=... result=ok|cancelled`.
3. On the receiving device install the APK, open LDAH, and follow the single first-run card:
   "Open Accessibility settings", select LDAH, turn it on, then return. The card shows
   "Waiting for accessibility" and disappears once the service binds. No other setup is
   needed: the installer carries the same provisioning file (`inventory_id`, mode,
   signalling URL, hand-off label and invite text).
4. After the first successful session the unit shows one dismissible notification offering
   the hand-off (at most once every 7 days, at most 3 times in total; swipe it away to
   dismiss; audited as `handoff_prompted`).
5. Provisioning fields (optional): `handoff_label` (1–64 letters/digits/`.`/`_`/`-`,
   default `dev.ldah.harness`) and `invite_text` (1–500 printable characters, default
   message). An invalid value fails closed with `handoff_label_invalid` /
   `invite_text_invalid` in the Settings provisioning line. The exported file is a copy of
   the whole installer; remove it with
   `run-as dev.ldah.harness rm files/handoff/<file>.apk` if it is no longer needed.

### After a reboot (D118–D120)

- `Settings.Global.ADB_ENABLED = 1` is set after the durability grant and on boot
  (`LDAH_ADB_ENABLED adb_enabled=true source=grant|boot`, ledger `adb_enabled`), so adbd
  stays alive when Wireless debugging is switched off.
- `service.adb.tcp.port` is not persistent: after a reboot the fixed 5555 listener is
  normally gone. With Wi-Fi up, the harness restores it on its own:
  `adb_wifi_enabled=1`, the TLS port from mDNS, connect with the retained pairing key,
  `tcpip:5555`. Search `LdahOnboard` for `LDAH_BOOT_SHELL mode=wifi ok=true port=5555
  restore_ms=...`; the state file's `transport_port` is back to 5555.
- With no Wi-Fi after boot: `LDAH_SHELL_UNAVAILABLE reason=reboot_no_wifi` and a
  `shell_unavailable` ledger row; `state.json` has `restore_pending: true` while the
  supervisor waits. Connect Wi-Fi (or let the unit reach a lab network); the next trigger
  finishes the restore. The harness does not re-run the enrolment walk and does not claim a
  shell it does not have. A failed restore is audited as `shell_unavailable`
  `reason=reboot_restore_failed`.
- To check manually: `adb shell getprop service.adb.tcp.port` (empty on the emulator even
  when 5555 listens; the emulator image opens 5555 itself at boot), and
  `adb logcat -s LdahOnboard:I | grep -E "LDAH_BOOT_SHELL|LDAH_SHELL_TRANSPORT|LDAH_SHELL_UNAVAILABLE"`.
- To move off 5555: set `shell_transport = wireless`, then clear the listener with
  `adb usb` or `setprop service.adb.tcp.port ""` and an adbd restart.

## 14. Hosted relay, ICE configuration and console hosting (Slice 25, D126–D131)

This section is the short operator view. The relay details are in
`tools/signal-relay/README.md`; the code is `tools/signal-relay/worker.js`.

### Step 1: get a relay URL (one time)

The dashboard online editor (**Edit code**) cannot create the Durable Object class: the
Durable Object binding list stays empty ("No Durable Object found"). Cloudflare creates
the class and the binding migration only when **Wrangler** uploads the Worker with
`wrangler.toml`. Use one of these two paths; both use Wrangler.

1. Sign in at `https://dash.cloudflare.com`. Pick a **neutral** workers.dev subdomain
   (Workers & Pages → your subdomain; no personal or site name).
2. Choose one path:
   - **No terminal (Workers Builds):** push this repository to GitHub, then in Workers &
     Pages → Create → Import a repository (or Worker → Settings → Build → Connect to
     Git), repository, branch `main`, name `ldah-signal-relay`, root directory
     `tools/signal-relay`, build command empty, deploy command `npx wrangler deploy`. If
     a Worker `ldah-signal-relay` from the online editor exists, delete it first.
   - **Terminal:** `cd tools/signal-relay && npx wrangler deploy` (`wrangler login`
     opens a browser once).
3. Wrangler applies `wrangler.toml`: binding `SIGNAL_ROOM` → `SignalRoom`, SQLite
   migration `v1`, and the `ASSETS` binding for `web/`.
4. Your relay URL is
   `wss://ldah-signal-relay.<your-subdomain>.workers.dev/signal`
   (the harness and the console add `/room/<room_id>` themselves).

Put that URL in the provisioning file as `signalling_url` (section 11). The relay URL is
configuration: it is not stored in this repository.

### Step 2: host the console page over HTTPS

The console needs HTTPS for WebRTC and its CSP is `default-src 'self'`; it carries no
secrets. Because of the CSP, the page can only open a WebSocket to a relay on **its own
origin**:

- **Recommended:** let the same Worker serve the page (the `ASSETS` binding in
  `wrangler.toml` points at `web/`). Then open
  `https://ldah-signal-relay.<your-subdomain>.workers.dev/`; the page defaults its
  signalling URL to `wss://<same host>/signal`.
- **Cloudflare Pages** (free plan, no card, unlimited bandwidth): Workers & Pages →
  Create → Pages → Upload assets, upload the `web/` folder. The page is at
  `https://<project>.pages.dev/`. Attach a same-origin `/signal` route (Worker route on a
  custom domain, or a Pages Function) — otherwise the browser blocks a cross-origin relay.
- **GitHub Pages:** publish `web/` as the Pages site (for example a `gh-pages` branch);
  the page is at `https://<user>.github.io/<repo>/`. Same rule: use it only with a
  same-origin `/signal` WebSocket.

### Step 3: connect and check

1. Open the console page. In **ICE servers (JSON, optional)** leave the field empty for
   the default public STUN entry (`stun:stun.cloudflare.com:3478`), or paste the same
   `ice_servers` JSON your provisioning uses (including TURN, if any). The field is stored
   in this browser only.
2. Connect as in section 3 (arm code) or section 11 (roster). The audit line and the
   ledger record `ice_config_applied` with only `entries` and `turn` (no credentials).
3. To prove the transport off the test machine without a phone: add the repository
   variable `LDAH_RELAY_URL` (GitHub → Settings → Secrets and variables → Actions →
   Variables) with the relay URL. The `live-transport` workflow then runs
   `tools/live-check/live-check.mjs`: two peers exchange presence, knock, offer, answer and
   candidates, bind, and print `connect_ms`, `round_trip_ms`, `pair_types` and one
   `RESULT: LIVE PASS|FAIL` line. Without the variable the workflow skips cleanly. Run it
   locally with:
   `cd tools/live-check && npm ci && node live-check.mjs --relay-url wss://...`.

### If it does not connect

- The page says `signalling socket error` or the browser console shows a CSP error: the
  relay is on another origin. Host the page on the relay origin (Step 2, first option).
- `ICE servers invalid: ...` on the page: the JSON must be an array of 1–8 entries with
  `urls` using `stun:`, `stuns:`, `turn:` or `turns:`.
- Device provisioning rejected with `ice_servers_invalid`: check the same rules in the
  provisioning file.
- ICE still fails with TURN configured: check the TURN username/credential and that the
  TURN host is reachable from both networks. The default STUN entry works for direct
  (host/srflx) pairs; TURN is only needed when both peers are behind symmetric NAT.
- Free-plan ceiling (D130): 100,000 requests/day, Durable Objects 13,000 GB-s/day,
  incoming WebSocket messages bill 20:1, outgoing messages and pings are free. A 30 s
  presence heartbeat is ~144 billed requests per device per day (roughly 690 devices); a
  60 s heartbeat doubles that. See `tools/signal-relay/README.md`.
