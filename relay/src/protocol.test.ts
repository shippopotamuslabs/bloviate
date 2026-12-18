import { test } from "node:test";
import assert from "node:assert/strict";
import { parseClientFrame } from "./protocol";

test("start frame trims and dedupes keywords", () => {
  const frame = parseClientFrame(
    JSON.stringify({ type: "start", keywords: [" Bloviate ", "", "Bloviate", "Stratum"] }),
  );
  assert.deepEqual(frame, { type: "start", keywords: ["Bloviate", "Stratum"] });
});

// The keyword shaping is the shared core's (shared/src/keywords), shared
// with the one-shot broker: the cap is measured after trimming, the edge
// the two parsers originally disagreed on — the broker suite pins the
// same case.
test("start frame measures the keyword cap after trimming", () => {
  const padded = `  ${"x".repeat(63)}  `; // 67 raw chars, 63 once trimmed
  const frame = parseClientFrame(JSON.stringify({ type: "start", keywords: [padded] }));
  assert.deepEqual(frame, { type: "start", keywords: ["x".repeat(63)] });
});

test("start frame accepts a duplicate term arriving at the keyword cap", () => {
  const terms = Array.from({ length: 100 }, (_, i) => `k${i}`);
  const frame = parseClientFrame(
    JSON.stringify({ type: "start", keywords: [...terms, "k0"] }),
  );
  assert.deepEqual(frame, { type: "start", keywords: terms });
});

test("start frame rejects extra keys, non-string terms and over-limit terms", () => {
  assert.equal(
    parseClientFrame(JSON.stringify({ type: "start", keywords: [], prompt: "x" })),
    null,
  );
  assert.equal(parseClientFrame(JSON.stringify({ type: "start", keywords: [42] })), null);
  assert.equal(
    parseClientFrame(JSON.stringify({ type: "start", keywords: ["x".repeat(65)] })),
    null,
  );
  assert.equal(
    parseClientFrame(
      JSON.stringify({ type: "start", keywords: Array.from({ length: 101 }, (_, i) => `k${i}`) }),
    ),
    null,
  );
});

test("finish and cancel frames carry no payload", () => {
  assert.deepEqual(parseClientFrame('{"type":"finish"}'), { type: "finish" });
  assert.deepEqual(parseClientFrame('{"type":"cancel"}'), { type: "cancel" });
  assert.equal(parseClientFrame('{"type":"finish","extra":1}'), null);
});

test("malformed frames are rejected", () => {
  assert.equal(parseClientFrame("not json"), null);
  assert.equal(parseClientFrame('{"type":"bogus"}'), null);
  assert.equal(parseClientFrame("[]"), null);
});
