/**
 * One relayed dictation session (BLO-235): verifies the caller, takes
 * the `start` frame, reserves the fair-use slot, then pipes the client's
 * live PCM to a Meta realtime session and the provider's partials back.
 *
 * Guarantees the client contract relies on:
 * - Quota is reserved before the provider socket opens; a rejection
 *   means no provider work happened.
 * - Partials are forwarded verbatim and never stored or logged.
 * - A client cancel/disconnect aborts the provider session and produces
 *   no final: a cancelled dictation inserts nothing, anywhere.
 * - Every failure reaches the client as one `error` frame with a stable
 *   reason code, followed by a close; the client's fallback chain
 *   (one-shot broker, then the local engine) takes it from there.
 */
import type WebSocket from "ws";
import { AuthError, type VerifyAuth } from "./auth";
import { QuotaExceededError } from "./quota";
import type { MetaSession, MetaSessionFactory } from "./metaClient";
import { CloseCode, encodeRelayFrame, parseClientFrame } from "./protocol";

/** The client must send `start` within this window after connecting. */
const START_FRAME_TIMEOUT_MS = 10_000;
/**
 * Hard session cap. The client's own backstop finishes a dictation at
 * 10 minutes; the relay force-finishes a minute later to salvage a
 * final rather than strand the audio.
 */
const MAX_SESSION_MS = 11 * 60_000;
/** Audio buffered before the provider session exists (~5s of 16 kHz PCM16). */
const MAX_PENDING_AUDIO_BYTES = 160_000;
/**
 * Total audio budget for one session: 10 minutes of 16 kHz PCM16 —
 * the client's own recording backstop. The session timer force-
 * finishes at 11 minutes as a second net, but a byte budget binds
 * regardless of how fast a client sends: past it the stream is
 * abusive or broken, and the session fails to the fallback chain.
 */
const MAX_AUDIO_BYTES = 600 * 32_000;
const HEARTBEAT_INTERVAL_MS = 30_000;

export type SessionLog = (event: string, fields?: Record<string, unknown>) => void;

export type SessionDeps = {
  verifyAuth: VerifyAuth;
  reserveQuota: (uid: string) => Promise<void>;
  metaFactory: MetaSessionFactory;
  getApiKey: () => string | undefined;
  log: SessionLog;
  now?: () => number;
  /** Test seam: the production default is MAX_AUDIO_BYTES. */
  maxAudioBytes?: number;
};

type Phase =
  | "awaiting-start"
  | "starting"
  | "streaming"
  | "finishing"
  | "closed";

export function handleClientSocket(
  socket: WebSocket,
  headers: { idToken: string | null; appCheckToken: string | null },
  deps: SessionDeps,
): void {
  const now = deps.now ?? Date.now;
  const startedAt = now();
  let phase: Phase = "awaiting-start";
  let meta: MetaSession | null = null;
  let pendingAudio: Buffer[] = [];
  let pendingBytes = 0;
  let audioBytes = 0;
  let finishRequested = false;
  let alive = true;

  const heartbeat = setInterval(() => {
    if (!alive) {
      // A dead peer is a terminal transition like any other: through
      // the shared path (provider aborted, session closed), with a
      // hard socket terminate because the peer is not answering.
      terminate(() => {
        meta?.abort();
        socket.terminate();
      });
      return;
    }
    alive = false;
    try {
      socket.ping();
    } catch {
      // Socket already closing.
    }
  }, HEARTBEAT_INTERVAL_MS);
  socket.on("pong", () => {
    alive = true;
  });

  const startTimer = setTimeout(() => {
    fail("protocol-timeout", CloseCode.BAD_REQUEST);
  }, START_FRAME_TIMEOUT_MS);

  const sessionTimer = setTimeout(() => {
    // Safety net only; the client's 10-minute backstop fires first.
    if (phase === "streaming" && meta) {
      phase = "finishing";
      meta.finish();
    }
  }, MAX_SESSION_MS);

  // Phase reads go through a call so TypeScript does not narrow the
  // mutable phase across awaits (fail/discard mutate it asynchronously).
  const isClosed = () => phase === "closed";

  function cleanup() {
    clearTimeout(startTimer);
    clearTimeout(sessionTimer);
    clearInterval(heartbeat);
  }

  function send(frame: Parameters<typeof encodeRelayFrame>[0]) {
    if (socket.readyState === socket.OPEN) {
      socket.send(encodeRelayFrame(frame));
    }
  }

  function closeSocket(code: number) {
    try {
      socket.close(code);
    } catch {
      // Already closing.
    }
  }

  /** The one terminal path: guard, mark closed, clean up, then effect. */
  function terminate(effect: () => void) {
    if (phase === "closed") return;
    phase = "closed";
    cleanup();
    effect();
  }

  function fail(reason: string, closeCode: number) {
    terminate(() => {
      deps.log("session.error", { reason, durationMs: now() - startedAt });
      send({ type: "error", reason });
      meta?.abort();
      closeSocket(closeCode);
    });
  }

  function complete(finalText: string) {
    terminate(() => {
      deps.log("session.final", { durationMs: now() - startedAt, audioBytes });
      send({ type: "final", text: finalText });
      closeSocket(CloseCode.NORMAL);
    });
  }

  function discard() {
    terminate(() => {
      deps.log("session.cancelled", { durationMs: now() - startedAt });
      meta?.abort();
      closeSocket(CloseCode.NORMAL);
    });
  }

  async function onStart(keywords: string[]) {
    phase = "starting";
    const apiKey = deps.getApiKey();
    if (!apiKey) {
      fail("cloud-unconfigured", CloseCode.UNCONFIGURED);
      return;
    }
    let uid: string;
    try {
      const verified = await deps.verifyAuth(headers.idToken, headers.appCheckToken);
      uid = verified.uid;
    } catch (err) {
      if (err instanceof AuthError) {
        fail("unauthenticated", CloseCode.UNAUTHENTICATED);
      } else {
        fail("internal", CloseCode.INTERNAL);
      }
      return;
    }
    if (isClosed()) return;
    try {
      await deps.reserveQuota(uid);
    } catch (err) {
      if (err instanceof QuotaExceededError) {
        fail("quota-exceeded", CloseCode.QUOTA_EXCEEDED);
      } else {
        fail("internal", CloseCode.INTERNAL);
      }
      return;
    }
    if (isClosed()) return;
    deps.log("session.started", {});
    meta = deps.metaFactory(
      { apiKey, keywords },
      {
        onReady: (sessionId) => {
          if (phase === "closed") return;
          phase = "streaming";
          send({ type: "ready", sessionId });
          if (finishRequested) {
            phase = "finishing";
            meta?.finish();
          }
        },
        onPartial: (text) => {
          if (phase === "streaming" || phase === "finishing") {
            send({ type: "partial", text });
          }
        },
        onFinal: (text) => complete(text),
        onError: (reason) => fail(reason, CloseCode.INTERNAL),
      },
    );
    // Audio that arrived before the provider session existed flushes
    // into it now; from here the meta client's own pre-ack buffer is
    // the only queue, and chunks flow straight through.
    const buffered = pendingAudio;
    pendingAudio = [];
    pendingBytes = 0;
    for (const chunk of buffered) {
      meta.sendAudio(chunk);
    }
  }

  socket.on("message", (data: WebSocket.RawData, isBinary: boolean) => {
    if (phase === "closed") return;
    if (isBinary) {
      const chunk = Buffer.isBuffer(data) ? data : Buffer.from(data as ArrayBuffer);
      audioBytes += chunk.length;
      if (audioBytes > (deps.maxAudioBytes ?? MAX_AUDIO_BYTES)) {
        fail("protocol", CloseCode.BAD_REQUEST);
        return;
      }
      if (meta) {
        meta.sendAudio(chunk);
      } else if (phase === "awaiting-start" || phase === "starting") {
        pendingBytes += chunk.length;
        if (pendingBytes > MAX_PENDING_AUDIO_BYTES) {
          fail("protocol", CloseCode.BAD_REQUEST);
          return;
        }
        pendingAudio.push(chunk);
      }
      return;
    }
    const frame = parseClientFrame(data.toString());
    if (!frame) {
      fail("protocol", CloseCode.BAD_REQUEST);
      return;
    }
    switch (frame.type) {
      case "start":
        if (phase !== "awaiting-start") {
          fail("protocol", CloseCode.BAD_REQUEST);
          return;
        }
        clearTimeout(startTimer);
        void onStart(frame.keywords);
        break;
      case "finish":
        if (phase === "streaming" && meta) {
          phase = "finishing";
          meta.finish();
        } else if (phase === "starting") {
          // Finish raced the provider handshake; onReady honors it.
          finishRequested = true;
        } else if (phase === "finishing") {
          // A duplicate finish (a client retry) changes nothing: the
          // turn is already ending.
        } else {
          fail("protocol", CloseCode.BAD_REQUEST);
        }
        break;
      case "cancel":
        discard();
        break;
    }
  });

  socket.on("close", () => {
    if (phase !== "closed") {
      // Client vanished mid-session: same guarantee as an explicit
      // cancel — the provider session dies and no final is produced.
      discard();
    }
  });

  socket.on("error", () => {
    // The close event follows and performs teardown.
  });
}
