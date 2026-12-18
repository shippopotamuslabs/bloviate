import { test } from "node:test";
import assert from "node:assert/strict";
import { WebSocketServer, type WebSocket } from "ws";
import { createMetaSessionAt, type MetaSessionEvents } from "./metaClient";

/**
 * A scripted fake Meta realtime server: captures the handshake and
 * audio, and lets each test drive the event sequence.
 */
async function fakeMetaServer() {
  const wss = new WebSocketServer({ port: 0 });
  await new Promise<void>((resolve) => wss.on("listening", resolve));
  const port = (wss.address() as { port: number }).port;
  const state = {
    socket: null as WebSocket | null,
    handshake: null as Record<string, unknown> | null,
    audioBytes: 0,
    gotEndStream: false,
  };
  wss.on("connection", (socket) => {
    state.socket = socket;
    socket.on("message", (data, isBinary) => {
      if (isBinary) {
        state.audioBytes += (data as Buffer).length;
        return;
      }
      const frame = JSON.parse(data.toString()) as Record<string, unknown>;
      if (frame.type === "endStream") {
        state.gotEndStream = true;
      } else if (state.handshake === null) {
        state.handshake = frame;
      }
    });
  });
  const close = () => {
    for (const client of wss.clients) {
      client.terminate();
    }
    wss.close();
  };
  return { state, close, url: `ws://127.0.0.1:${port}` };
}

function collectEvents() {
  const events: string[] = [];
  const sink: MetaSessionEvents = {
    onReady: (sessionId) => events.push(`ready:${sessionId}`),
    onPartial: (text) => events.push(`partial:${text}`),
    onFinal: (text) => events.push(`final:${text}`),
    onError: (reason) => events.push(`error:${reason}`),
  };
  return { events, sink };
}

/** Poll a condition instead of sleeping a fixed span (CI load varies). */
async function until(predicate: () => boolean, description: string): Promise<void> {
  const deadline = Date.now() + 5_000;
  while (!predicate()) {
    if (Date.now() > deadline) {
      throw new Error(`timed out waiting for: ${description}`);
    }
    await new Promise((resolve) => setTimeout(resolve, 10));
  }
}

test("handshake shape, pre-ack buffering, speechComplete final", async () => {
  const { state, close, url } = await fakeMetaServer();
  const { events, sink } = collectEvents();
  try {
    const session = createMetaSessionAt(url)(
      { apiKey: "secret-key", keywords: ["Bloviate"] },
      sink,
    );
    session.sendAudio(Buffer.alloc(320)); // before ack: buffered
    await until(() => state.handshake !== null, "handshake");
    const handshake = state.handshake as Record<string, unknown>;
    assert.equal(
      (handshake.authorization as Record<string, unknown>).accessToken,
      "Bearer secret-key",
    );
    assert.equal(handshake.audioEncoding, "PCM_16KHZ");
    assert.equal(handshake.model, "muse-voice-transcribe-1.0");
    assert.equal(handshake.mode, "PUSH_TO_TALK");
    assert.deepEqual(handshake.keywords, ["Bloviate"]);
    assert.equal(state.audioBytes, 0); // nothing before the ack

    state.socket?.send(JSON.stringify({ sessionId: "sess-1" }));
    await until(() => events.length === 1, "ready event");
    assert.equal(state.audioBytes, 320); // flushed after the ack
    assert.deepEqual(events, ["ready:sess-1"]);

    state.socket?.send(
      JSON.stringify({ type: "transcript", transcript: "hello", final: false, audioProcessedMs: 100 }),
    );
    await until(() => events.length === 2, "partial event");
    session.sendAudio(Buffer.alloc(160));
    session.finish();
    await until(() => state.gotEndStream, "endStream");
    state.socket?.send(
      JSON.stringify({
        type: "speechComplete",
        transcript: "hello world",
        audioProcessedMs: 500,
        turnId: "t1",
      }),
    );
    await until(() => events.length === 3, "final event");
    state.socket?.close(1000);
    assert.deepEqual(events, ["ready:sess-1", "partial:hello", "final:hello world"]);
  } finally {
    close();
  }
});

test("policy close before any final maps to provider-invalid", async () => {
  const { state, close, url } = await fakeMetaServer();
  const { events, sink } = collectEvents();
  try {
    createMetaSessionAt(url)({ apiKey: "k", keywords: [] }, sink);
    await until(() => state.socket !== null, "connection");
    state.socket?.send(JSON.stringify({ sessionId: "sess-2" }));
    await until(() => events.length === 1, "ready event");
    state.socket?.close(1008);
    await until(() => events.length === 2, "error event");
    assert.deepEqual(events, ["ready:sess-2", "error:provider-invalid"]);
  } finally {
    close();
  }
});

test("clean close with no words is the empty-transcript outcome", async () => {
  const { state, close, url } = await fakeMetaServer();
  const { events, sink } = collectEvents();
  try {
    const session = createMetaSessionAt(url)({ apiKey: "k", keywords: [] }, sink);
    await until(() => state.socket !== null, "connection");
    state.socket?.send(JSON.stringify({ sessionId: "sess-3" }));
    await until(() => events.length === 1, "ready event");
    session.finish();
    await until(() => state.gotEndStream, "endStream");
    state.socket?.close(1000);
    await until(() => events.length === 2, "error event");
    assert.deepEqual(events, ["ready:sess-3", "error:empty-transcript"]);
  } finally {
    close();
  }
});

test("last cumulative partial is the final when nothing stronger arrives", async () => {
  const { state, close, url } = await fakeMetaServer();
  const { events, sink } = collectEvents();
  try {
    const session = createMetaSessionAt(url)({ apiKey: "k", keywords: [] }, sink);
    await until(() => state.socket !== null, "connection");
    state.socket?.send(JSON.stringify({ sessionId: "sess-4" }));
    await until(() => events.length === 1, "ready event");
    state.socket?.send(
      JSON.stringify({ type: "transcript", transcript: "partial words", final: false, audioProcessedMs: 10 }),
    );
    await until(() => events.length === 2, "partial event");
    session.finish();
    await until(() => state.gotEndStream, "endStream");
    state.socket?.close(1000);
    await until(() => events.length === 3, "final event");
    assert.deepEqual(events, ["ready:sess-4", "partial:partial words", "final:partial words"]);
  } finally {
    close();
  }
});
