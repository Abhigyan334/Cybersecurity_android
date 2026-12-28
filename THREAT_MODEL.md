# LDAH threat model (v1.0.0)

This document names the adversaries LDAH v1.0.0 considers, what each can see, what each can
do, and what each cannot do. It matches the code in this repository (P2P transport with
WebRTC data channels, scrcpy video over the data channel, static browser console, on-device
audit ledger). Terms: **harness** is the on-phone instrumentation app; **seat** is an
enrolled operator key; **session** is one observing operation; **arm window** is the bounded
(max 5 minutes) time in which a seat can bind; **capture source** is scrcpy (selected) or
MediaProjection (dormant).

## Summary of assets

| Asset | Where it lives | Why it matters |
| --- | --- | --- |
| Seat private key (Ed25519 seed) | Browser IndexedDB only; optional one-time export | Signs knocks and command envelopes; proven by the enrolled seat public key |
| Harness identity key (Ed25519 seed) | Harness app-private files | Signs the session binding sent over the data channel |
| Per-arm code (60 bits, single use) | Shown on the harness overlay and Settings screen during the window | Derives the room id with the seat public key; never logged, audited or persisted |
| Command envelopes and results | WebRTC data channel only | Operator commands and device state |
| Screen video | WebRTC data channel only (`video.config`, `0x02` chunks) | Live screen content |
| Audit ledger | Harness `files/audit/ledger.jsonl` (hash chain) | Record of every session and command |
| Enrollment record | Harness `files/enrollment/record.json` | Device class, campaign, asset tag, lab networks (no secrets) |

## Adversaries

### 1. Hostile signalling service

**Sees:** SDP offers and answers (DTLS fingerprints, ICE candidates/addresses), the hashed
room id (base32 of HKDF-SHA-256(arm code bytes || seat public key)), signalling message
kinds and sizes, the `harness_pub` and `harness_proof` on the offer, and connection
metadata. It does not see the arm code or seat private key.

**Can do:** Deny service (drop, delay, reorder or close the signalling socket); learn
which rooms connect and when; observe ICE addresses.

**Cannot do:** Read or modify command envelopes or video (they travel on the DTLS-encrypted
WebRTC data channel, not on the signalling socket). Splice its own peer into a session:
the harness verifies the seat's signature over `ldah/p2p/1 || seat_fp || harness_fp ||
nonce` against the enrolled seat key before any envelope, and the seat verifies the
harness's binding signature (`ldah/p2p/1 || harness_fp || seat_fp || nonce`). Impersonate
the harness to a seat without the arm code: `harness_proof` is an HMAC keyed by the arm
code over `harness_pub || room_id`. Replay a knock or answer: nonces are single use with a
30 s TTL. Brute-force the room id without the 60-bit arm code. The signalling socket is
closed and left at session end.

### 2. Hostile TURN operator

**Sees:** Ciphertext and traffic shape (source/destination addresses, packet sizes, timing,
duration, volume). With a TURN server configured, relayed traffic goes through the
operator's host; the operator knows a session exists and roughly how much data it carries.

**Can do:** Deny service, drop or delay packets, observe traffic metadata.

**Cannot do:** Read screen video, commands, results or audit data: TURN relays DTLS
records, not plaintext. Forge or alter packets undetected (DTLS integrity). Impersonate a
peer (DTLS fingerprint binding is part of the signed handshake).

**Note:** v1.0.0 configures **no TURN or STUN server** anywhere: `iceServers` is empty in
the app, the page and CI, and CI scans the repo and APK for provider URLs. This section
applies if an operator later configures one.

### 3. Passive network observer

**Sees:** The signalling connection (TLS when `wss://`; the only plaintext `ws://` option
is loopback `127.0.0.1`/`localhost`), DTLS ciphertext of the data channel, and traffic
metadata. The signalling socket itself carries SDP, ICE candidates, the hashed room id,
signed knock/answer frames and `harness_proof`, none of which contains the arm code,
private keys, commands or video.

**Can do:** Block or throttle traffic; record metadata and encrypted traffic for later
analysis.

**Cannot do:** Decrypt the data channel, read the screen, read commands or results, or
modify traffic undetected. There is no certificate pinning on `wss://`: the harness trusts
the Android platform trust store, so a compromised trusted CA can impersonate the
signalling endpoint (it still cannot read the data channel or forge the signed handshake).

### 4. Stolen seat key in browser storage

**What an attacker with the browser profile (IndexedDB seed) can do:** Act as that seat:
sign knocks, answers and command envelopes. Reaching a device also needs an **armed
window** and its **arm code**. The room id is derived from the arm code and the seat
public key, and the arm code is only shown on the device (overlay and Settings screen)
while a window is open. With the arm code during an open window, the attacker can bind
first (the first successful bind consumes the arm) and then use the seat's reach: the
enrolled-lab scope gate applies, destructive commands still need two distinct approver
ids, and the seat fingerprint is shown on the harness indicator (ACTIVE `fp=<8 hex>`) and
on the page so a mismatch or an unexpected session is visible. There is no reach outside
an armed window (indicator down, signalling socket closed, no listener).

**Revoke:** On the harness Settings screen, enter the seat id in the seat removal field,
"Request seat removal", then two distinct approver ids approve (`RESULT=seat_revoked`,
audit row `p2p_seat_revoked`). Delete the browser profile / clear site data so the seed
is gone. Because the seat key is the identity, removal is the revocation: a removed seat's
knock is refused (`unknown_knocker`).

**What the attacker cannot do:** Read other seats' keys or the harness identity seed
(they are not in the browser). Read the ledger (it lives on the device). Unlock a device.
Use the arm code after the window closes (single use, consumed on bind, 5-minute cap).

### 5. Stolen lab phone

**What the ledger reveals:** Session and command history metadata: event types, times,
device and campaign ids, seat ids, approver ids, command families, result status/error
codes, options hashes, `p2p_session_established` candidate pair type, and
`video_stream_started` / `video_stream_stopped` counts and dimensions. It does **not**
contain arm codes, seat or harness private keys, command argument values (only their
hashes), or video frames. The enrollment record contains no secrets.

**What a person with the unlocked phone can do:** Open the harness Settings screen, see
the device state, arm a new window (which shows a new arm code on screen and overlay), and
read the last audit rows. The browser seat seed is not on the phone (unless a browser
profile is installed there). The device protects the app's private files with normal
Android app sandboxing and the phone's screen lock; there is no root, no custom ROM and no
exploit in the harness.

**Response:** Disarm the P2P window on the Settings screen (`Disarm`), remove the seats
that should no longer have access (two approvals each), verify the ledger hash chain
(off-device `verify_ledger.py` and by hand), and treat any window opened while the phone
was out of custody as compromised (its arm code was readable on screen).

### 6. Ledger tampering

**Properties:** The ledger is append-only JSON lines with a SHA-256 hash chain
(`prev_hash` links each row, `this_hash = SHA-256(prev_bytes || RFC 8785 canonical row
excluding this_hash)`). There is no update or delete API in the app. On start the harness
recomputes the chain; a broken chain writes `audit_chain_broken` and refuses capture
families until repaired. CI pulls the ledger off-device and recomputes the chain in Python
without using any app code (`LEDGER VERIFY OK`).

**What tampering can do and cannot hide:** Changing, reordering or removing any row in the
middle breaks the chain and is detected at the next verification. Deleting the whole file
or truncating the trailing rows leaves a chain that is still internally valid, so the
defence is off-device copies: pull and verify the ledger after each session and keep the
copy. A gap in `seq` between two off-device copies shows truncation. Rewriting the trail
after a break requires recomputing all later hashes, which cannot be done undetected
against a saved earlier copy.

### 7. Arms the harness does **not** have

- No root, no custom ROM, no privilege escalation or exploit. The harness runs with normal
  app permissions plus the Accessibility service and the UID-2000 ADB shell the operator
  enables during onboarding.
- No hidden capture. A session needs an armed window with the on-device indicator up
  (bound to the controller); the scrcpy server is launched over the shell as
  `app_process`, visible to the system; video starts only after the binding verifies inside
  the open window and stops on window close, session end or channel loss. The
  MediaProjection fallback would show the OS projection indicator and rows with
  `os_indicator: true`; it is dormant (compiles, never selected, consent flow not wired).
- No capture without an enrolled seat. Unknown knockers get no SDP (`unknown_knocker`),
  five failed knocks close the window early (`knock_flood`).
- No silent rejoin. One session per arm code; the window ends with the session.
- No audio, clipboard, pinch, long press or background/cloud sync in v1.0.0 (see
  `KNOWN_LIMITS.md` and `ROADMAP.md`).
- Not in scope: a compromised browser, a malicious browser extension, a compromised
  operator workstation, collusion of two approvers, or an attacker with the phone's screen
  lock bypassed.

## 8. Operator-absent onboarding and the shell transport trade-off (Slice 23, D110–D115)

**Surface added.** On a unit in unattended mode the harness finishes its own one-time
enrolment: the supervisor (`OnboardingSupervisor`, in the presence service process) waits
for the D111 preconditions, raises the setup curtain ("System update") while the existing
enrolment walk runs, lowers it when the walk ends, grants `WRITE_SECURE_SETTINGS` to its own
package (D114), picks a durable shell transport (D115) and persists the state in
`files/onboarding/state.json`. No new inbound listener is opened by the harness; the only
new listening socket is `adbd` when the fixed transport is chosen (below).

**Curtain.** The overlay is visible maintenance UI: title "System update", body
"Installing system update… Do not turn off your device", indeterminate progress bar. It
carries no harness name, package name, seat, arm code or credential. It is not focusable
(so the Accessibility service keeps reading Settings underneath), consumes touches, is
raised only while the walk runs, is lowered within 1 s of the walk ending and has a 120 s
watchdog. It does not hide the walk from the system: the walk uses Developer options,
Wireless debugging, the pairing dialog and a loopback ADB pairing — all visible to a person
at the device and to adb logcat.

**Transport trade-off (D115).**

| | A: wireless-debugging TLS | B: fixed port 5555 |
| --- | --- | --- |
| Endpoint | `127.0.0.1:<ephemeral wireless-debugging port>` (or the wlan0 address if loopback is refused) | `127.0.0.1:5555`, adbd binds all interfaces |
| Authentication | paired ADB key (the harness identity key / paired client) over TLS | **none** — any client that reaches the port gets the UID-2000 shell |
| Exposure | loopback only while Wireless debugging is on; Android tears the port down when Wi-Fi changes or the device restarts | plaintext TCP on every interface: any app on the device and any host on the same network that can reach the device can obtain the shell |
| Survival | breaks on `svc wifi disable` and on reboot | survives Wi-Fi changes; survives reboot because adbd reads `persist.adb.tcp.port` at boot |

**Decision rule (`shell_transport = auto`, the unattended default).** The supervisor runs
both experiments inside the first attempt, after the fixed port is verified (it is also the
restore channel for Wi-Fi). It disables Wi-Fi, checks whether an existing wireless TLS
connection and a fresh wireless connect still work, checks the fixed port, restores Wi-Fi
through the fixed port, and chooses **wireless (TLS) only when both wireless checks
survived** — the least-exposure transport that survives. Otherwise it chooses fixed 5555 and
records that in the ledger and state. When wireless wins it reverts the fixed port.
`shell_transport = wireless` skips the experiments and never opens 5555. `shell_transport =
fixed` opens 5555 and falls back to wireless only when the switch fails. On boot and on a
network change the probe tries the chosen durable transport first and falls back to the
wireless-debugging discovery path only if it fails (`LDAH_SHELL_TRANSPORT ... durable=...
fallback=...`).

**Residual risk with fixed 5555.** With the fixed transport chosen, the harness has
deliberately left an unauthenticated shell reachable on all interfaces of the fixture. This
is the same UID-2000 shell the enrolment already requires; it cannot be root and the boot
image's ADB authentication does not apply to a plain TCP listener. Mitigations: the choice
is recorded (`onboard_attempt.after_state.transport`, `state.json`), an operator can pin
`shell_transport = wireless` to refuse the fixed fallback, CI asserts `ss -lntup` evidence
(0 harness listeners; adbd on :5555 for fixed) and that the shell still answers after
`svc wifi disable`, and the fixed port is reverted when the wireless TLS path survives.
Clearing the listener is `setprop service.adb.tcp.port ""` and restarting `adbd`, or a
reboot after clearing `persist.adb.tcp.port`; `adb usb` also drops the TCP listener.

**Privilege durability (D114).** `WRITE_SECURE_SETTINGS` is granted to the harness package
only, over the shell obtained in the same attempt, read back in-app and audited
(`privilege_durability granted=true|false`). It lets the harness restore its own
Accessibility service through `Settings.Secure` after a reboot or when it was switched off
(`LDAH_SELF_HEAL_ACTIVATED`). A failed grant does not fail the enrolment; the self-heal loop
then logs `LDAH_SELF_HEAL_NO_PERMISSION` and stops trying.

**Response.** Inspect `files/onboarding/state.json` and the `onboard_wait` / `onboard_attempt`
/ `privilege_durability` ledger rows on the device; a unit that should not expose 5555 gets
`shell_transport = wireless` on the Settings screen and an `adb usb` (or the revert commands
above) from the operator workstation.
