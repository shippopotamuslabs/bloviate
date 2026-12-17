import { HttpsError, onCall } from "firebase-functions/v2/https";
import { createLogger, hashUid } from "../observability/structuredLog";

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
export const MAX_KEYWORDS = 100;
export const MAX_KEYWORD_CHARS = 64;

const META_TRANSCRIBE_URL = "https://api.meta.ai/v1/asr/transcribe";
const META_MODEL = "muse-voice-transcribe-1.0";
const WAV_HEADER_BYTES = 44;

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
  const rawKeywords = data.keywords;
  if (!Array.isArray(rawKeywords) || rawKeywords.length > MAX_KEYWORDS) {
    throw new HttpsError(
      "invalid-argument",
      `Keywords must be an array of at most ${MAX_KEYWORDS} terms.`,
    );
  }
  const keywords: string[] = [];
  for (const term of rawKeywords) {
    if (typeof term !== "string" || term.length > MAX_KEYWORD_CHARS) {
      throw new HttpsError(
        "invalid-argument",
        `Each keyword must be a string of at most ${MAX_KEYWORD_CHARS} characters.`,
      );
    }
    const trimmed = term.trim();
    if (trimmed.length > 0) keywords.push(trimmed);
  }
  return { audioBase64, keywords };
}

export type TranscribeAudioAuth = {
  uid: string;
};

export type TranscribeAudioDeps = {
  getApiKey: () => string | undefined;
  fetchTranscription: (apiKey: string, wav: Buffer, keywords: string[]) => Promise<string>;
  log: (record: Record<string, unknown>) => void;
};

export function createTranscribeAudioHandler(
  deps: TranscribeAudioDeps,
): (
  request: { auth?: TranscribeAudioAuth | null; data: unknown },
) => Promise<{ transcript: string }> {
  return async (request) => {
    const uid = request.auth?.uid;
    if (!uid) {
      throw new HttpsError("unauthenticated", "Sign-in required.");
    }
    const { audioBase64, keywords } = parseTranscribeAudioRequest(request.data);
    const uidHash = hashUid(uid);
    const apiKey = deps.getApiKey();
    if (!apiKey) {
      // The key-later state (BLO-234): a first-class answer, not a crash.
      // The client maps this code to "cloud isn't set up yet".
      deps.log({ uidHash, outcome: "unconfigured" });
      throw new HttpsError("failed-precondition", "META_MODEL_API_KEY missing.");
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
    if (!request.auth?.uid) {
      throw new HttpsError("unauthenticated", "Sign-in required.");
    }
    return { configured: Boolean(deps.getApiKey()) };
  };
}

/**
 * Meta's one-shot transcription endpoint: a multipart POST with a
 * `request` JSON part (model + PUSH_TO_TALK mode + biasing) and the WAV
 * as the `audio` part. PUSH_TO_TALK only — the client delimits the turn,
 * so the endpoint returns one transcript for the whole utterance.
 */
async function fetchMetaTranscription(
  apiKey: string,
  wav: Buffer,
  keywords: string[],
): Promise<string> {
  const requestPayload: Record<string, unknown> = {
    model: META_MODEL,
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
  const response = await fetch(META_TRANSCRIBE_URL, {
    method: "POST",
    headers: { Authorization: `Bearer ${apiKey}` },
    body: form,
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
      log: (record) => transcribeLogger.info("transcribeAudio", record),
    });
    return handler(request);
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
    return handler(request);
  },
);
