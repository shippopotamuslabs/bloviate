import { test } from "node:test";
import assert from "node:assert/strict";
import { HttpsError } from "firebase-functions/v2/https";
import {
  createCloudTranscriptionStatusHandler,
  createTranscribeAudioHandler,
  fetchMetaTranscription,
  metaFetchTimeoutMs,
  parseTranscribeAudioRequest,
  MAX_AUDIO_BASE64_CHARS,
} from "./transcribeAudio";

/** A minimal valid WAV: the RIFF header plus one frame of silence. */
function wavBase64(): string {
  const wav = Buffer.alloc(48);
  wav.write("RIFF", 0, "ascii");
  return wav.toString("base64");
}

function validData(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return { audioBase64: wavBase64(), format: "wav", keywords: [], ...overrides };
}

function handlerWith(
  overrides: Partial<Parameters<typeof createTranscribeAudioHandler>[0]> = {},
) {
  const calls: { apiKey: string; wavBytes: number; keywords: string[] }[] = [];
  const quotaCalls: string[] = [];
  const handler = createTranscribeAudioHandler({
    getApiKey: () => "test-key",
    fetchTranscription: async (apiKey, wav, keywords) => {
      calls.push({ apiKey, wavBytes: wav.length, keywords });
      return "hello from the cloud";
    },
    reserveQuota: async (uid) => {
      quotaCalls.push(uid);
    },
    log: () => {},
    ...overrides,
  });
  return { handler, calls, quotaCalls };
}

test("parse accepts the exact client payload and trims keywords", () => {
  const parsed = parseTranscribeAudioRequest(
    validData({ keywords: [" Bloviate ", "", "Parakeet"] }),
  );
  assert.equal(parsed.audioBase64, wavBase64());
  assert.deepEqual(parsed.keywords, ["Bloviate", "Parakeet"]);
});

// The keyword shaping is the shared core's (shared/src/keywords), shared
// with the streaming relay: these two edges are where the broker's old
// parser and the relay's disagreed, pinned here so the alignment is
// explicit — the relay suite pins the same cases.
test("parse measures the keyword cap after trimming and dedupes terms", () => {
  const padded = `  ${"x".repeat(63)}  `; // 67 raw chars, 63 once trimmed
  const parsed = parseTranscribeAudioRequest(
    validData({ keywords: [padded, "Bloviate", "Bloviate", " Parakeet ", "Parakeet"] }),
  );
  assert.deepEqual(parsed.keywords, ["x".repeat(63), "Bloviate", "Parakeet"]);
});

test("parse rejects trimmed over-length terms and over-cap vocabularies", () => {
  assert.throws(
    () => parseTranscribeAudioRequest(validData({ keywords: ["x".repeat(65)] })),
    (err: unknown) => err instanceof HttpsError && err.code === "invalid-argument",
  );
  assert.throws(
    () =>
      parseTranscribeAudioRequest(
        validData({ keywords: Array.from({ length: 101 }, (_, i) => `k${i}`) }),
      ),
    (err: unknown) => err instanceof HttpsError && err.code === "invalid-argument",
  );
});

test("parse accepts a duplicate term arriving at the keyword cap", () => {
  const terms = Array.from({ length: 100 }, (_, i) => `k${i}`);
  const parsed = parseTranscribeAudioRequest(validData({ keywords: [...terms, "k0"] }));
  assert.equal(parsed.keywords.length, 100);
});

test("parse rejects extra keys, wrong formats and oversized audio", () => {
  assert.throws(
    () => parseTranscribeAudioRequest(validData({ prompt: "free form" })),
    (err: unknown) => err instanceof HttpsError && err.code === "invalid-argument",
  );
  assert.throws(
    () => parseTranscribeAudioRequest(validData({ format: "flac" })),
    (err: unknown) => err instanceof HttpsError && err.code === "invalid-argument",
  );
  assert.throws(
    () =>
      parseTranscribeAudioRequest(
        validData({ audioBase64: "A".repeat(MAX_AUDIO_BASE64_CHARS + 1) }),
      ),
    (err: unknown) => err instanceof HttpsError && err.code === "invalid-argument",
  );
});

test("handler requires sign-in before any other work", async () => {
  const { handler, calls } = handlerWith();
  await assert.rejects(
    () => handler({ auth: null, data: validData() }),
    (err: unknown) => err instanceof HttpsError && err.code === "unauthenticated",
  );
  assert.equal(calls.length, 0);
});

test("handler reports failed-precondition while no key is configured", async () => {
  const { handler, calls, quotaCalls } = handlerWith({ getApiKey: () => undefined });
  await assert.rejects(
    () => handler({ auth: { uid: "uid-1" }, data: validData() }),
    (err: unknown) => err instanceof HttpsError && err.code === "failed-precondition",
  );
  assert.equal(calls.length, 0);
  // The unconfigured state burns no quota.
  assert.equal(quotaCalls.length, 0);
});

test("handler rejects anonymous sessions before any other work", async () => {
  const { handler, calls } = handlerWith();
  await assert.rejects(
    () =>
      handler({
        auth: { uid: "anon-1", signInProvider: "anonymous" },
        data: validData(),
      }),
    (err: unknown) => err instanceof HttpsError && err.code === "unauthenticated",
  );
  assert.equal(calls.length, 0);
});

test("handler propagates a quota rejection and never calls the provider", async () => {
  const { handler, calls } = handlerWith({
    reserveQuota: async () => {
      throw new HttpsError("resource-exhausted", "Daily transcription limit reached.");
    },
  });
  await assert.rejects(
    () => handler({ auth: { uid: "uid-1" }, data: validData() }),
    (err: unknown) => err instanceof HttpsError && err.code === "resource-exhausted",
  );
  assert.equal(calls.length, 0);
});

test("handler returns the provider transcript for a valid call", async () => {
  const { handler, calls } = handlerWith();
  const result = await handler({
    auth: { uid: "uid-1" },
    data: validData({ keywords: ["Bloviate"] }),
  });
  assert.equal(result.transcript, "hello from the cloud");
  assert.equal(calls.length, 1);
  assert.equal(calls[0]?.apiKey, "test-key");
  assert.deepEqual(calls[0]?.keywords, ["Bloviate"]);
});

test("handler rejects audio that is not a WAV", async () => {
  const { handler } = handlerWith();
  const notWav = Buffer.from("this is not a wav file at all, nope").toString("base64");
  await assert.rejects(
    () => handler({ auth: { uid: "uid-1" }, data: validData({ audioBase64: notWav }) }),
    (err: unknown) => err instanceof HttpsError && err.code === "invalid-argument",
  );
});

test("handler maps a provider failure to the single unavailable code", async () => {
  const { handler } = handlerWith({
    fetchTranscription: async () => {
      throw new Error("provider down");
    },
  });
  await assert.rejects(
    () => handler({ auth: { uid: "uid-1" }, data: validData() }),
    (err: unknown) =>
      err instanceof HttpsError &&
      err.code === "unavailable" &&
      err.message === "transcribe-unavailable",
  );
});

test("handler maps an empty provider transcript to unavailable", async () => {
  const { handler } = handlerWith({ fetchTranscription: async () => "   " });
  await assert.rejects(
    () => handler({ auth: { uid: "uid-1" }, data: validData() }),
    (err: unknown) => err instanceof HttpsError && err.code === "unavailable",
  );
});

test("status handler reports configuration from key presence only", async () => {
  const configured = createCloudTranscriptionStatusHandler({ getApiKey: () => "k" });
  assert.deepEqual(await configured({ auth: { uid: "uid-1" }, data: {} }), {
    configured: true,
  });

  const unconfigured = createCloudTranscriptionStatusHandler({ getApiKey: () => undefined });
  assert.deepEqual(await unconfigured({ auth: { uid: "uid-1" }, data: {} }), {
    configured: false,
  });

  await assert.rejects(
    () => configured({ auth: null, data: {} }),
    (err: unknown) => err instanceof HttpsError && err.code === "unauthenticated",
  );
  await assert.rejects(
    () =>
      configured({
        auth: { uid: "anon-1", signInProvider: "anonymous" },
        data: {},
      }),
    (err: unknown) => err instanceof HttpsError && err.code === "unauthenticated",
  );
});

test("provider timeout scales with utterance duration (BLO-237)", () => {
  // A WAV of `seconds` at 16 kHz PCM16 mono (byte rate 32,000).
  const wavOfSeconds = (seconds: number): Buffer => {
    const wav = Buffer.alloc(44 + Math.round(seconds * 32_000));
    wav.write("RIFF", 0, "ascii");
    wav.writeUInt32LE(32_000, 28);
    return wav;
  };
  // Short utterances keep the near-flat fast-fail budget (duration + 30 s).
  assert.equal(metaFetchTimeoutMs(wavOfSeconds(2)), 32_000);
  // The Dec 18 field case: ~78 s of audio must not die at 30 s.
  assert.equal(metaFetchTimeoutMs(wavOfSeconds(78)), 105_000);
  // Mid-length: base + duration, under the cap.
  assert.equal(metaFetchTimeoutMs(wavOfSeconds(40)), 70_000);
  // A header with no usable byte rate falls back to 16 kHz PCM16.
  const noRate = Buffer.alloc(44 + 32_000 * 10);
  noRate.write("RIFF", 0, "ascii");
  assert.equal(metaFetchTimeoutMs(noRate), 40_000);
});

test("provider request carries the schema-required audioEncoding", async () => {
  // Regression (BLO-235): Meta's Transcribe Request schema requires
  // audioEncoding with no default; the BLO-234 payload omitted it and
  // every live call was a 400. Verified against the real endpoint.
  let capturedBody: FormData | undefined;
  let capturedUrl: string | undefined;
  const fakeFetch = (async (url: unknown, init?: { body?: unknown }) => {
    capturedUrl = String(url);
    capturedBody = init?.body as FormData;
    return new Response(JSON.stringify({ transcript: "provider text" }), {
      status: 200,
      headers: { "content-type": "application/json" },
    });
  }) as typeof fetch;
  const transcript = await fetchMetaTranscription(
    "test-key",
    Buffer.from(wavBase64(), "base64"),
    ["Bloviate"],
    fakeFetch,
  );
  assert.equal(transcript, "provider text");
  assert.match(capturedUrl ?? "", /api\.meta\.ai\/v1\/asr\/transcribe/);
  const requestPart = capturedBody?.get("request");
  assert.ok(requestPart instanceof Blob);
  const requestJson = JSON.parse(await requestPart.text()) as Record<string, unknown>;
  assert.equal(requestJson.audioEncoding, "WAV");
  assert.equal(requestJson.model, "muse-voice-transcribe-1.0");
  assert.equal(requestJson.mode, "PUSH_TO_TALK");
  assert.deepEqual(requestJson.keywords, ["Bloviate"]);
  assert.ok(capturedBody?.get("audio") instanceof Blob);
});
