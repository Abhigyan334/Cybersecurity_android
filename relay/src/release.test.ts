// D68 B: D13 release code helpers.
import assert from "node:assert/strict";
import test from "node:test";
import {
  RELEASE_CODE_TTL_MS,
  generateReleaseCode,
  isSixDigitCode,
  newReleaseChallengeId,
  releaseCodeHash,
} from "./release";

test("release codes are 6 digits with leading zeros allowed", () => {
  for (let i = 0; i < 200; i++) {
    const code = generateReleaseCode();
    assert.equal(code.length, 6);
    assert.match(code, /^[0-9]{6}$/);
    assert.equal(isSixDigitCode(code), true);
  }
  assert.equal(isSixDigitCode("12345"), false);
  assert.equal(isSixDigitCode("1234567"), false);
  assert.equal(isSixDigitCode("12a456"), false);
  assert.equal(isSixDigitCode(123456), false);
});

test("release code hash is SHA-256 of '<challenge_id>:<code>' (the harness fixture)", () => {
  // The harness test CampaignTest uses the same fixture vector.
  assert.equal(
    releaseCodeHash("challenge-1", "123456"),
    "26851bdaf41ccae474086a957122c1e607704115749c090808fbd194bcdf821d",
  );
  assert.notEqual(releaseCodeHash("challenge-1", "123456"), releaseCodeHash("challenge-2", "123456"));
  assert.notEqual(releaseCodeHash("challenge-1", "123456"), releaseCodeHash("challenge-1", "654321"));
});

test("challenge ids are unique UUIDs and the code TTL is 10 minutes", () => {
  const a = newReleaseChallengeId();
  const b = newReleaseChallengeId();
  assert.notEqual(a, b);
  assert.match(a, /^[0-9a-f-]{36}$/);
  assert.equal(RELEASE_CODE_TTL_MS, 10 * 60_000);
});
