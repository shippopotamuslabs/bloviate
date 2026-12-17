import { HttpsError, onCall } from "firebase-functions/v2/https";
import { createLogger, hashUid } from "../observability/structuredLog";
import { reserveFairUseSlot, utcDateKeys, type FairUseCounterConfig } from "../fairUseLimits";
import {
  MAX_KEYWORD_CHARS,
  MAX_KEYWORDS,
  normalizeKeywords,
} from "../../../shared/src/keywords";
import { TRANSCRIPTION_QUOTA_CONFIG } from "../../../shared/src/transcriptionQuota";

/**
 * Cloud transcription broker (BLO-234). The Meta Model API key lives in
 * this function's secret config (`META_MODEL_API_KEY`) and never ships
 * in the app: the client sends one whole utterance as a WAV to
 * `transcribeAudio`, this function calls Meta's Muse Voice Transcribe
 * one-shot endpoint in PUSH_TO_TALK mode (the client delimits the turn;
 * the endpoint returns the single-pass transcript for the full audio),
 * and the transcript goes back. `cloudTranscriptionStatus` lets the app
 * ask whether a key is configured without exposing anything about it.
 *
 * Until the secret is set, every transcription call fails with
 * `failed-precondition` and the status probe reports
 * `configured: false` — the app treats both as "cloud isn't set up yet"
 * and keeps dictating on-device.
 */

export const MAX_AUDIO_BASE64_CHARS = 9_500_000;

const META_TRANSCRIBE_URL = "https://api.meta.ai/v1/asr/transcribe";
const META_MODEL = "muse-voice-transcribe-1.0";
const WAV_HEADER_BYTES = 44;

/**
 * Provider fetch timeout (BLO-237): a short utterance keeps the
 * original flat 30 s — a stalled provider surfaces fast and the
 * client's fallback is not held hostage. Past that, the budget grows
 * with the audio's duration at realtime rate (the provider cannot
 * answer a 78-second utterance inside a flat 30 s when it processes
 * near realtime; the Dec 18, 2026 field failure was exactly that —
 * a 2,485,484-byte / ~78 s WAV aborted at 30 s), capped below the
 * function's own 120 s timeout so the abort, not the platform,
 * ends the call.
 */
const META_FETCH_TIMEOUT_BASE_MS = 30_000;
const META_FETCH_TIMEOUT_MAX_MS = 105_000;
/** Fallback when the WAV header carries no usable byte rate: 16 kHz PCM16 mono. */
const DEFAULT_WAV_BYTE_RATE = 32_000;

/**
 * The fetch timeout for one utterance, derived from the WAV's own
 * byte rate (header offset 28): base + duration, clamped to
 * [META_FETCH_TIMEOUT_BASE_MS, META_FETCH_TIMEOUT_MAX_MS].
 */
export function metaFetchTimeoutMs(wav: Buffer): number {
  const byteRate =
    wav.length >= WAV_HEADER_BYTES ? wav.readUInt32LE(28) : 0;
  const rate = byteRate > 0 ? byteRate : DEFAULT_WAV_BYTE_RATE;
  const durationMs = Math.max(0, ((wav.length - WAV_HEADER_BYTES) / rate) * 1000);
  // AbortSignal.timeout takes an integer; round the scaled budget.
  return Math.round(
    Math.min(
      META_FETCH_TIMEOUT_MAX_MS,
      Math.max(META_FETCH_TIMEOUT_BASE_MS, META_FETCH_TIMEOUT_BASE_MS + durationMs),
    ),
  );
}

export type TranscribeAudioRequestData = { audioBase64: string; keywords: string[] };

function isPlainObject(value: unknown): value is Record<string, unknown> {
  if (typeof value !== "object" || value === null || Array.isArray(value)) return false;
  const proto = Object.getPrototypeOf(value) as unknown;
  return proto === Object.prototype || proto === null;
}

export function parseTranscribeAudioRequest(data: unknown): TranscribeAudioRequestData {
  if (!isPlainObject(data)) {
    throw new HttpsError("invalid-argument", "Request data must be an object.");
  }
  const keys = Object.keys(data);
  if (
    keys.length !== 3 ||
    !keys.includes("audioBase64") ||
    !keys.includes("format") ||
    !keys.includes("keywords")
  ) {
    throw new HttpsError(
      "invalid-argument",
      "Only audioBase64, format and keywords are allowed.",
    );
  }
  if (data.format !== "wav") {
    throw new HttpsError("invalid-argument", "Only wav audio is supported.");
  }
  const audioBase64 = data.audioBase64;
  if (typeof audioBase64 !== "string" || audioBase64.length === 0) {
    throw new HttpsError("invalid-argument", "Audio is required.");
  }
  if (audioBase64.length > MAX_AUDIO_BASE64_CHARS) {
    throw new HttpsError(
      "invalid-argument",
      `Audio must be at most ${MAX_AUDIO_BASE64_CHARS} base64 characters.`,
    );
  }
  // Keyword caps and shaping are the shared core's (shared/src/keywords),
  // identical to the streaming relay's start-frame parser: trim first,
  // caps apply to the trimmed term, duplicates removed.
  const rawKeywords = data.keywords;
  if (!Array.isArray(rawKeywords)) {
    throw new HttpsError(
      "invalid-argument",
      `Keywords must be an array of at most ${MAX_KEYWORDS} terms.`,
    );
  }
  const normalized = normalizeKeywords(rawKeywords);
  if (!normalized.ok) {
    throw new HttpsError(
      "invalid-argument",
      normalized.reason === "count"
        ? `Keywords must be an array of at most ${MAX_KEYWORDS} terms.`
        : `Each keyword must be a string of at most ${MAX_KEYWORD_CHARS} characters.`,
    );
  }
  return { audioBase64, keywords: normalized.keywords };
}

export type TranscribeAudioAuth = {
  uid: string;
  signInProvider?: string;
};

/**
 * The app's sessions are Google identities (ENC-197): anonymous Firebase
 * users count as signed OUT everywhere in the client, and they count as
 * signed out here too — an anonymous uid never reaches the paid provider.
 */
function requireSignedInUid(auth: TranscribeAudioAuth | null | undefined): string {
  if (!auth?.uid || auth.signInProvider === "anonymous") {
    throw new HttpsError("unauthenticated", "Sign-in required.");
  }
  return auth.uid;
}

export type TranscribeAudioDeps = {
  getApiKey: () => string | undefined;
  fetchTranscription: (apiKey: string, wav: Buffer, keywords: string[]) => Promise<string>;
  reserveQuota: (uid: string) => Promise<void>;
  log: (record: Record<string, unknown>) => void;
};

export function createTranscribeAudioHandler(
  deps: TranscribeAudioDeps,
): (
  request: { auth?: TranscribeAudioAuth | null; data: unknown },
) => Promise<{ transcript: string }> {
  return async (request) => {
    const uid = requireSignedInUid(request.auth);
    const { audioBase64, keywords } = parseTranscribeAudioRequest(request.data);
    const uidHash = hashUid(uid);
    const apiKey = deps.getApiKey();
    if (!apiKey) {
      // The key-later state (BLO-234): a first-class answer, not a crash.
      // The client maps this code to "cloud isn't set up yet".
      deps.log({ uidHash, outcome: "unconfigured" });
      throw new HttpsError("failed-precondition", "META_MODEL_API_KEY missing.");
    }
    // Fair-use quota before any paid provider work (the style family's
    // rule): a rejected reservation propagates as resource-exhausted and
    // no provider call happens. The unconfigured state above never
    // reaches this — it burns no quota and costs nothing.
    try {
      await deps.reserveQuota(uid);
    } catch (err) {
      deps.log({
        uidHash,
        outcome: err instanceof HttpsError ? err.code : "quota-error",
      });
      throw err;
    }
    const wav = Buffer.from(audioBase64, "base64");
    if (wav.length <= WAV_HEADER_BYTES || wav.subarray(0, 4).toString("ascii") !== "RIFF") {
      throw new HttpsError("invalid-argument", "Audio must be a WAV file.");
    }
    let transcript: string;
    try {
      transcript = await deps.fetchTranscription(apiKey, wav, keywords);
    } catch (err) {
      deps.log({
        uidHash,
        outcome: "provider-error",
        audioBytes: wav.length,
        detail: err instanceof Error ? err.message : "unknown",
      });
      // One client-visible failure code for the whole provider chain:
      // the client falls back to the on-device engine.
      throw new HttpsError("unavailable", "transcribe-unavailable");
    }
    if (transcript.trim().length === 0) {
      deps.log({ uidHash, outcome: "empty-transcript", audioBytes: wav.length });
      throw new HttpsError("unavailable", "transcribe-unavailable");
    }
    deps.log({ uidHash, outcome: "transcribed", audioBytes: wav.length });
    return { transcript };
  };
}

export type CloudTranscriptionStatusDeps = {
  getApiKey: () => string | undefined;
};

export function createCloudTranscriptionStatusHandler(
  deps: CloudTranscriptionStatusDeps,
): (
  request: { auth?: TranscribeAudioAuth | null; data: unknown },
) => Promise<{ configured: boolean }> {
  return async (request) => {
    requireSignedInUid(request.auth);
    return { configured: Boolean(deps.getApiKey()) };
  };
}

/**
 * Meta's one-shot transcription endpoint: a multipart POST with a
 * `request` JSON part (model + PUSH_TO_TALK mode + biasing) and the WAV
 * as the `audio` part. PUSH_TO_TALK only — the client delimits the turn,
 * so the endpoint returns one transcript for the whole utterance.
 */
/**
 * Meta's Transcribe Request payload, typed so the schema-required
 * fields are structurally mandatory: omitting one is a compile error,
 * not a live 400. (The BLO-234 payload was an untyped record and
 * dropped `audioEncoding`, which Meta requires with no default —
 * verified live 2026-12-17, BLO-235.)
 */
export type MetaTranscribeRequest = {
  model: string;
  audioEncoding: "WAV";
  mode: "PUSH_TO_TALK";
  languageBias: string[];
  keywords?: string[];
};

export async function fetchMetaTranscription(
  apiKey: string,
  wav: Buffer,
  keywords: string[],
  fetchImpl: typeof fetch = globalThis.fetch,
): Promise<string> {
  const requestPayload: MetaTranscribeRequest = {
    model: META_MODEL,
    audioEncoding: "WAV",
    mode: "PUSH_TO_TALK",
    languageBias: ["English"],
  };
  if (keywords.length > 0) {
    requestPayload.keywords = keywords;
  }
  const form = new FormData();
  form.append(
    "request",
    new Blob([JSON.stringify(requestPayload)], { type: "application/json" }),
  );
  form.append("audio", new Blob([new Uint8Array(wav)], { type: "audio/wav" }), "audio.wav");
  const response = await fetchImpl(META_TRANSCRIBE_URL, {
    method: "POST",
    headers: { Authorization: `Bearer ${apiKey}` },
    body: form,
    // A stalled provider must surface in seconds, not at the function's
    // 120-second timeout: the client is suspended on this call the whole
    // time, and its fallback waits for the answer. The budget scales
    // with the utterance's duration (see metaFetchTimeoutMs, BLO-237).
    signal: AbortSignal.timeout(metaFetchTimeoutMs(wav)),
  });
  if (!response.ok) {
    throw new Error(`Meta transcription failed with status ${response.status}.`);
  }
  const payload = (await response.json()) as { transcript?: unknown };
  if (typeof payload.transcript !== "string") {
    throw new Error("Meta transcription response carried no transcript.");
  }
  return payload.transcript;
}

const transcribeLogger = createLogger({ service: "transcribeAudio" });

const TRANSCRIPTION_QUOTA: FairUseCounterConfig = {
  ...TRANSCRIPTION_QUOTA_CONFIG,
  limitMessage: "Daily transcription limit reached. On-device dictation still works.",
};

export const transcribeAudio = onCall(
  {
    secrets: ["META_MODEL_API_KEY"],
    timeoutSeconds: 120,
    memory: "512MiB",
    // App Check enforced (BLO-172), same as the style family: only the
    // genuine app binary gets tokens. Handler tests exercise the
    // factories, not this wrapper.
    enforceAppCheck: true,
  },
  async (request) => {
    const handler = createTranscribeAudioHandler({
      getApiKey: () => process.env.META_MODEL_API_KEY,
      fetchTranscription: fetchMetaTranscription,
      reserveQuota: async (uid) => {
        const { dayKey, monthKey } = utcDateKeys(Date.now());
        await reserveFairUseSlot(uid, dayKey, monthKey, TRANSCRIPTION_QUOTA);
      },
      log: (record) => transcribeLogger.info("transcribeAudio", record),
    });
    return handler({
      auth: request.auth
        ? {
            uid: request.auth.uid,
            signInProvider: request.auth.token.firebase.sign_in_provider,
          }
        : null,
      data: request.data,
    });
  },
);

export const cloudTranscriptionStatus = onCall(
  {
    secrets: ["META_MODEL_API_KEY"],
    timeoutSeconds: 30,
    memory: "256MiB",
    enforceAppCheck: true,
  },
  async (request) => {
    const handler = createCloudTranscriptionStatusHandler({
      getApiKey: () => process.env.META_MODEL_API_KEY,
    });
    return handler({
      auth: request.auth
        ? {
            uid: request.auth.uid,
            signInProvider: request.auth.token.firebase.sign_in_provider,
          }
        : null,
      data: request.data,
    });
  },
);
