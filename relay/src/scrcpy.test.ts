// D60/D61: relay-side scrcpy-server observation, D28 options hash and session helpers.
import * as crypto from "node:crypto";
import assert from "node:assert/strict";
import test from "node:test";
import { canonical } from "./jcs";
import {
  parseDisplay,
  parseScrcpyPs,
  scrcpyOptionsHash,
  scrcpyParams,
  scrcpyStoppedParams,
  sessionOptionsHash,
} from "./scrcpy";

// Same ps line shape the device prints on the API 35 emulator (D57 step 5).
const PS_SAMPLE =
  "USER PID NAME ARGS\n" +
  "shell 5449 sh sh -c CLASSPATH=/data/local/tmp/scrcpy-server.jar app_process / " +
  "com.genymobile.scrcpy.Server 5.0 max_size=992 max_fps=15 audio=false scid=281b7098";

test("parseScrcpyPs finds scrcpy-server by argv token and splits version and args", () => {
  const obs = parseScrcpyPs(PS_SAMPLE);
  assert.ok(obs);
  assert.equal(obs.user, "shell");
  assert.equal(obs.pid, "5449");
  assert.equal(obs.version, "5.0");
  assert.deepEqual(obs.args, ["max_size=992", "max_fps=15", "audio=false", "scid=281b7098"]);
  assert.equal(parseScrcpyPs("USER PID NAME ARGS\nu0_a209 1 dev.ldah.harness x\n"), null);
  assert.equal(parseScrcpyPs(""), null);
});

test("scrcpy options hash follows D28 and matches the harness rule", () => {
  const obs = parseScrcpyPs(PS_SAMPLE);
  assert.ok(obs);
  const hash = scrcpyOptionsHash(obs.args, obs.version);
  const expected = crypto
    .createHash("sha256")
    .update(
      Buffer.from(
        canonical({
          args: ["max_size=992", "max_fps=15", "audio=false", "scid=281b7098"],
          scrcpy_server_version: "5.0",
        }),
        "utf8",
      ),
    )
    .digest("hex");
  assert.equal(hash, expected);
  assert.match(hash, /^[0-9a-f]{64}$/);
});

test("scrcpy observation params carry no argument strings", () => {
  const obs = parseScrcpyPs(PS_SAMPLE);
  assert.ok(obs);
  const started = scrcpyParams(obs);
  assert.deepEqual(started, { version: "5.0", pid: 5449, user: "shell", comm: "sh" });
  assert.equal(JSON.stringify(started).includes("scid"), false);
  const stopped = scrcpyStoppedParams(obs, "process_gone");
  assert.equal(stopped["reason"], "process_gone");
});

test("session options hash is the D28 hash of the params object", () => {
  const empty = sessionOptionsHash({});
  assert.equal(
    empty,
    crypto.createHash("sha256").update(Buffer.from("{}", "utf8")).digest("hex"),
  );
  assert.equal(sessionOptionsHash({ reason: "controller_closed" }), sessionOptionsHash({ reason: "controller_closed" }));
  assert.notEqual(sessionOptionsHash({}), sessionOptionsHash({ reason: "controller_closed" }));
});

test("register display must be an object with integer w, h in range", () => {
  assert.deepEqual(parseDisplay({ w: 1080, h: 2400 }), { w: 1080, h: 2400 });
  assert.equal(parseDisplay(undefined), null);
  assert.equal(parseDisplay(null), null);
  assert.equal(parseDisplay({ w: 1080 }), null);
  assert.equal(parseDisplay({ w: 10.5, h: 2400 }), null);
  assert.equal(parseDisplay({ w: 0, h: 2400 }), null);
  assert.equal(parseDisplay({ w: 1080, h: 99999 }), null);
  assert.equal(parseDisplay([1080, 2400] as unknown as { w: number; h: number }), null);
});
