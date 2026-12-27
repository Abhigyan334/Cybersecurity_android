# Web console third-party code (D88)

The console page is static files only (`web/`): no server, no secrets, no runtime CDN.
Every third-party file is vendored, pinned and licensed:

| File | Upstream | Version | Licence | SHA-256 |
| --- | --- | --- | --- | --- |
| `vendor/tweetnacl.min.js` | [TweetNaCl.js](https://github.com/dchest/tweetnacl-js) | 1.0.3 (`tweetnacl.min.js`) | Public domain / Unlicense (see `vendor/tweetnacl.LICENSE`) | `3ec535c004aeeb225785d8e93fb33bf99f52e399bd7dfc01969b5629baea5131` |
| `vendor/tweetnacl.LICENSE` | same | 1.0.3 | Public domain / Unlicense | `88d9b4eb…` (licence text, upstream `LICENSE`) |

Used only for Ed25519 signing and verification of the browser seat key in the page
(`nacl.sign.keyPair.fromSeed`, `nacl.sign.detached`, `nacl.sign.detached.verify`).
The page has no other dependency; `console-core.js` (base32, HKDF/SHA-256, room id v2,
arm code, seat display/checksum, arm proof, canonical JSON, envelopes) is first-party code
in this repository and is cross-checked in Node by `tools/p2p-console/core-check.mjs`
against the Kotlin test vectors (`TransportCoreTest`, `ArmCodeTest`, `SeatEnrollmentTest`).

CSP: served with the header `content-security-policy: default-src 'self'` (and the same
value in the page's `<meta>`); no inline script, no inline style, no inline event handler,
no external origin. The page reaches the signalling WebSocket on the same origin.

Build-time only, not shipped in `web/` or the APK: Playwright 1.66.1 (Apache-2.0) and its
pinned Chromium build, installed in the `p2p-control` CI job from
`tools/p2p-console/package-lock.json`.
