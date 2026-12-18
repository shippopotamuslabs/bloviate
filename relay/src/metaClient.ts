/**
 * Muse Voice Transcribe realtime client (BLO-235), speaking Meta's
 * documented protocol at `wss://api.meta.ai/v1/asr/realtime`:
 *
 * - The session configuration is the first JSON text frame, sent within
 *   10s of connect, and carries the API key in its `authorization`
 *   object (the HTTP Authorization header is ignored). The server's ack
 *   is the only frame with no `type` field; no audio may be sent before
 *   it, so early audio is buffered here.
 * - Audio is binary frames of raw signed 16-bit LE mono PCM. Meta
 *   enforces realtime pacing (at most ~5s ahead of processing); the
 *   relay's source is a live microphone, so pacing holds by construction.
 * - Input ends with a `{"type":"endStream"}` text frame; the server
 *   flushes pending results and closes 1000.
 * - Final-text strategy: prefer a `speechComplete` event's transcript
 *   (the completed, post-processed turn), then a `transcript` event with
 *   `final: true`, then the last cumulative partial at close.
 *
 * Events with unknown `type` values are ignored, per the API contract.
 * Nothing about transcripts or keys is logged here.
 */
import WebSocket from "ws";

export const META_REALTIME_URL = "wss://api.meta.ai/v1/asr/realtime";
export const META_MODEL = "muse-voice-transcribe-1.0";

/** How long to wait for the server's close after `endStream`. */
const FINISH_WATCHDOG_MS = 15_000;
/** Cap on audio buffered while waiting for the handshake ack (~10s). */
const MAX_PRE_ACK_BYTES = 320_000;

export type MetaSessionEvents = {
  onReady: (sessionId: string) => void;
  onPartial: (text: string) => void;
  onFinal: (text: string) => void;
  /** Terminal failure; `reason` is a stable client-safe code. */
  onError: (reason: string) => void;
};

export interface MetaSession {
  sendAudio: (pcm: Buffer) => void;
  /** Half-close input and resolve the final transcript via events. */
  finish: () => void;
  /** Tear the session down immediately; no final is produced. */
  abort: () => void;
}

export type MetaSessionFactory = (
  args: { apiKey: string; keywords: string[] },
  events: MetaSessionEvents,
) => MetaSession;

/** Map a Meta close to the relay's stable reason codes. */
export function metaCloseReason(code: number): string {
  switch (code) {
    case 1008:
      // Invalid request or streaming-policy failure; retrying the same
      // request would fail again.
      return "provider-invalid";
    case 1013:
      return "provider-rate-limited";
    default:
      return "provider-unavailable";
  }
}

export const createMetaSessionAt =
  (url: string): MetaSessionFactory =>
  (args, events) => {
    const socket = new WebSocket(url);
    let acked = false;
    let settled = false;
    let finishing = false;
    let lastPartial = "";
    let finalCandidate: string | null = null;
    let preAckAudio: Buffer[] = [];
    let preAckBytes = 0;
    let watchdog: NodeJS.Timeout | null = null;

    const clearWatchdog = () => {
      if (watchdog) {
        clearTimeout(watchdog);
        watchdog = null;
      }
    };

    const settleFinal = (text: string) => {
      if (settled) return;
      settled = true;
      clearWatchdog();
      events.onFinal(text);
    };

    const settleError = (reason: string) => {
      if (settled) return;
      settled = true;
      clearWatchdog();
      events.onError(reason);
    };

    /** Resolve once the stream ends, from the best final candidate. */
    const resolveAtClose = (closeCode: number) => {
      if (settled) return;
      const best = finalCandidate ?? (lastPartial.trim().length > 0 ? lastPartial : null);
      if (best !== null && best.trim().length > 0) {
        settleFinal(best);
      } else if (finishing || closeCode === 1000) {
        // The turn ended cleanly but produced no words (silence-only
        // dictation): the client falls back down its chain, where the
        // standard empty-dictation handling applies.
        settleError("empty-transcript");
      } else {
        settleError(metaCloseReason(closeCode));
      }
    };

    socket.on("open", () => {
      const handshake: Record<string, unknown> = {
        authorization: { accessToken: `Bearer ${args.apiKey}` },
        audioEncoding: "PCM_16KHZ",
        model: META_MODEL,
        mode: "PUSH_TO_TALK",
        partialMode: "CUMULATIVE",
        emitAudioProgress: false,
        languageBias: ["English"],
      };
      if (args.keywords.length > 0) {
        handshake.keywords = args.keywords;
      }
      socket.send(JSON.stringify(handshake));
    });

    socket.on("message", (data: WebSocket.RawData) => {
      let frame: Record<string, unknown>;
      try {
        frame = JSON.parse(data.toString()) as Record<string, unknown>;
      } catch {
        return; // Non-JSON frames carry no protocol meaning; ignore.
      }
      const type = frame.type;
      if (type === undefined) {
        // The handshake ack: the only frame without a `type`.
        if (!acked && typeof frame.sessionId === "string") {
          acked = true;
          const buffered = preAckAudio;
          preAckAudio = [];
          preAckBytes = 0;
          for (const chunk of buffered) {
            socket.send(chunk);
          }
          events.onReady(frame.sessionId);
        }
        return;
      }
      switch (type) {
        case "transcript": {
          const text = typeof frame.transcript === "string" ? frame.transcript : "";
          if (frame.final === true) {
            if (text.trim().length > 0) {
              finalCandidate = text;
            }
            if (finishing) {
              resolveAtClose(1000);
            }
          } else if (text.length > 0) {
            lastPartial = text;
            events.onPartial(text);
          }
          break;
        }
        case "speechComplete": {
          const text = typeof frame.transcript === "string" ? frame.transcript : "";
          if (text.trim().length > 0) {
            finalCandidate = text;
          }
          if (finishing) {
            resolveAtClose(1000);
          }
          break;
        }
        case "error": {
          // The provider sends this just before closing; the error frame
          // is authoritative over the close code that follows.
          settleError("provider-unavailable");
          try {
            socket.close();
          } catch {
            // Already closing.
          }
          break;
        }
        default:
          // speechStart / speechEnd / audioProgress / speaker and any
          // future event types: no relay action.
          break;
      }
    });

    socket.on("close", (code: number) => {
      resolveAtClose(code);
    });

    socket.on("error", () => {
      // The close event follows and performs settlement.
    });

    return {
      sendAudio: (pcm: Buffer) => {
        if (settled) return;
        if (!acked) {
          preAckBytes += pcm.length;
          if (preAckBytes > MAX_PRE_ACK_BYTES) {
            settleError("provider-unavailable");
            socket.close();
            return;
          }
          preAckAudio.push(pcm);
          return;
        }
        if (socket.readyState === WebSocket.OPEN) {
          socket.send(pcm);
        }
      },
      finish: () => {
        if (settled || finishing) return;
        finishing = true;
        if (socket.readyState === WebSocket.OPEN) {
          socket.send(JSON.stringify({ type: "endStream" }));
        }
        watchdog = setTimeout(() => {
          // The provider is expected to close after flushing; if it does
          // not, resolve from whatever candidate exists and move on.
          resolveAtClose(1000);
          try {
            socket.close();
          } catch {
            // Already closing.
          }
        }, FINISH_WATCHDOG_MS);
      },
      abort: () => {
        if (settled) return;
        // Suppress settlement: the session owner is gone and no final
        // may be produced for a cancelled dictation.
        settled = true;
        clearWatchdog();
        try {
          socket.close();
        } catch {
          // Already closing.
        }
      },
    };
  };

export const createMetaSession: MetaSessionFactory = createMetaSessionAt(META_REALTIME_URL);
