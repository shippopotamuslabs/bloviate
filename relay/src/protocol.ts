/**
 * Client-facing relay protocol (BLO-235).
 *
 * The Android client opens a WebSocket to `/v1/asr/realtime` with two
 * headers: `Authorization: Bearer <Firebase ID token>` and
 * `X-Firebase-AppCheck: <App Check token>`. No key material ever travels
 * client-side; the Meta Model API key exists only in this service's
 * environment (Secret Manager via Cloud Run).
 *
 * Frames after the socket opens:
 * - client → relay, text: `{"type":"start","keywords":["Bloviate",...]}`
 *   must be the first frame; keywords are the personal-dictionary biasing
 *   terms (same caps as the one-shot broker: 100 terms, 64 chars each).
 * - relay → client, text: `{"type":"ready","sessionId":"..."}` once the
 *   provider session is live and audio may flow.
 * - client → relay, binary: raw signed 16-bit LE mono PCM at 16 kHz,
 *   streamed as captured. The client sends live, so the provider's
 *   realtime pacing rule holds by construction.
 * - relay → client, text: `{"type":"partial","text":"..."}` cumulative
 *   partial transcripts. Display-only: the client never inserts them and
 *   never feeds them to post-processing (TRANSCRIPTION_RULES §6).
 * - client → relay, text: `{"type":"finish"}` ends the turn.
 * - relay → client, text: `{"type":"final","text":"..."}` the completed
 *   transcript, then the relay closes 1000.
 * - relay → client, text: `{"type":"error","reason":"<code>"}` on any
 *   failure, then the relay closes with a matching code. Reason codes are
 *   stable kebab-case and carry no provider payloads.
 * - client → relay, text: `{"type":"cancel"}` (or a plain disconnect)
 *   discards the session: no final is produced and nothing is inserted.
 */

export const MAX_KEYWORDS = 100;
export const MAX_KEYWORD_CHARS = 64;

export type ClientFrame =
  | { type: "start"; keywords: string[] }
  | { type: "finish" }
  | { type: "cancel" };

export type RelayFrame =
  | { type: "ready"; sessionId: string }
  | { type: "partial"; text: string }
  | { type: "final"; text: string }
  | { type: "error"; reason: string };

/** Close codes the relay uses (4000–4999 are application-defined). */
export const CloseCode = {
  NORMAL: 1000,
  INTERNAL: 1011,
  BAD_REQUEST: 4400,
  UNAUTHENTICATED: 4401,
  QUOTA_EXCEEDED: 4429,
  UNCONFIGURED: 4503,
} as const;

/** Parse and validate a client text frame; null when malformed. */
export function parseClientFrame(text: string): ClientFrame | null {
  let raw: unknown;
  try {
    raw = JSON.parse(text);
  } catch {
    return null;
  }
  if (typeof raw !== "object" || raw === null) {
    return null;
  }
  const frame = raw as Record<string, unknown>;
  switch (frame.type) {
    case "start": {
      const keys = Object.keys(frame).filter((k) => k !== "type" && k !== "keywords");
      if (keys.length > 0 || !Array.isArray(frame.keywords)) {
        return null;
      }
      const keywords: string[] = [];
      for (const term of frame.keywords) {
        if (typeof term !== "string") {
          return null;
        }
        const trimmed = term.trim();
        if (trimmed.length === 0) {
          continue;
        }
        if (trimmed.length > MAX_KEYWORD_CHARS || keywords.length >= MAX_KEYWORDS) {
          // Mirror the broker: an over-limit term rejects the request
          // rather than silently biasing on a truncated vocabulary.
          return null;
        }
        if (!keywords.includes(trimmed)) {
          keywords.push(trimmed);
        }
      }
      return { type: "start", keywords };
    }
    case "finish":
    case "cancel":
      return Object.keys(frame).length === 1 ? { type: frame.type } : null;
    default:
      return null;
  }
}

export function encodeRelayFrame(frame: RelayFrame): string {
  return JSON.stringify(frame);
}
