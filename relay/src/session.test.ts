import { test } from "node:test";
import assert from "node:assert/strict";
import WebSocket, { WebSocketServer } from "ws";
import { AuthError } from "./auth";
import { QuotaExceededError } from "./quota";
import type { MetaSession, MetaSessionEvents } from "./metaClient";
import { handleClientSocket, type SessionDeps } from "./session";
import { until } from "./testUntil";

class FakeMeta implements MetaSession {
  audio: Buffer[] = [];
  finished = false;
  aborted = false;
  constructor(private events: MetaSessionEvents) {}
  sendAudio(pcm: Buffer) {
    this.audio.push(pcm);
  }
  finish() {
    this.finished = true;
  }
  abort() {
    this.aborted = true;
  }
  ready(sessionId = "sess-1") {
    this.events.onReady(sessionId);
  }
  partial(text: string) {
    this.events.onPartial(text);
  }
  final(text: string) {
    this.events.onFinal(text);
  }
  error(reason: string) {
    this.events.onError(reason);
  }
}

async function startRelay(deps: Partial<SessionDeps>) {
  const metas: FakeMeta[] = [];
  const full: SessionDeps = {
    verifyAuth: async () => ({ uid: "uid-1" }),
    reserveQuota: async () => {},
    metaFactory: (_args, events) => {
      const meta = new FakeMeta(events);
      metas.push(meta);
      return meta;
    },
    getApiKey: () => "key",
    log: () => {},
    ...deps,
  };
  const wss = new WebSocketServer({ port: 0 });
  await new Promise<void>((resolve) => wss.on("listening", resolve));
  wss.on("connection", (socket) => {
    handleClientSocket(socket, { idToken: "t", appCheckToken: "a" }, full);
  });
  const port = (wss.address() as { port: number }).port;
  const close = () => {
    for (const client of wss.clients) {
      client.terminate();
    }
    wss.close();
  };
  return { close, metas, url: `ws://127.0.0.1:${port}` };
}

function connectClient(url: string) {
  const socket = new WebSocket(url);
  const frames: Record<string, unknown>[] = [];
  let closeCode: number | null = null;
  socket.on("message", (data) => {
    frames.push(JSON.parse(data.toString()) as Record<string, unknown>);
  });
  const closed = new Promise<void>((resolve) => {
    socket.on("close", (code) => {
      closeCode = code;
      resolve();
    });
  });
  const opened = new Promise<void>((resolve) => socket.on("open", resolve));
  return { socket, frames, closed, opened, closeCode: () => closeCode };
}

test("happy path: ready, partials, final, clean close", async () => {
  const { close, metas, url } = await startRelay({});
  const client = connectClient(url);
  try {
    await client.opened;
    client.socket.send(JSON.stringify({ type: "start", keywords: ["Bloviate"] }));
    await until(() => metas.length === 1, "provider session");
    metas[0].ready();
    await until(() => client.frames.length === 1, "ready frame");
    client.socket.send(Buffer.alloc(320));
    await until(() => metas[0].audio.length === 1, "audio forwarded");
    metas[0].partial("hello");
    await until(() => client.frames.length === 2, "partial frame");
    client.socket.send(JSON.stringify({ type: "finish" }));
    await until(() => metas[0].finished, "provider finish");
    metas[0].final("hello world");
    await client.closed;
    assert.equal(client.closeCode(), 1000);
    assert.deepEqual(client.frames, [
      { type: "ready", sessionId: "sess-1" },
      { type: "partial", text: "hello" },
      { type: "final", text: "hello world" },
    ]);
  } finally {
    client.socket.terminate();
    close();
  }
});

test("auth failure: error frame, no quota, no provider session", async () => {
  let quotaCalls = 0;
  const { close, metas, url } = await startRelay({
    verifyAuth: async () => {
      throw new AuthError("invalid-id-token");
    },
    reserveQuota: async () => {
      quotaCalls += 1;
    },
  });
  const client = connectClient(url);
  try {
    await client.opened;
    client.socket.send(JSON.stringify({ type: "start", keywords: [] }));
    await client.closed;
    assert.deepEqual(client.frames, [{ type: "error", reason: "unauthenticated" }]);
    assert.equal(client.closeCode(), 4401);
    assert.equal(quotaCalls, 0);
    assert.equal(metas.length, 0);
  } finally {
    client.socket.terminate();
    close();
  }
});

test("quota rejection happens before the provider session opens", async () => {
  const { close, metas, url } = await startRelay({
    reserveQuota: async () => {
      throw new QuotaExceededError("day");
    },
  });
  const client = connectClient(url);
  try {
    await client.opened;
    client.socket.send(JSON.stringify({ type: "start", keywords: [] }));
    await client.closed;
    assert.deepEqual(client.frames, [{ type: "error", reason: "quota-exceeded" }]);
    assert.equal(client.closeCode(), 4429);
    assert.equal(metas.length, 0);
  } finally {
    client.socket.terminate();
    close();
  }
});

test("missing provider key is the cloud-unconfigured state", async () => {
  const { close, metas, url } = await startRelay({ getApiKey: () => undefined });
  const client = connectClient(url);
  try {
    await client.opened;
    client.socket.send(JSON.stringify({ type: "start", keywords: [] }));
    await client.closed;
    assert.deepEqual(client.frames, [{ type: "error", reason: "cloud-unconfigured" }]);
    assert.equal(metas.length, 0);
  } finally {
    client.socket.terminate();
    close();
  }
});

test("cancel aborts the provider session and produces no final", async () => {
  const { close, metas, url } = await startRelay({});
  const client = connectClient(url);
  try {
    await client.opened;
    client.socket.send(JSON.stringify({ type: "start", keywords: [] }));
    await until(() => metas.length === 1, "provider session");
    metas[0].ready();
    await until(() => client.frames.length === 1, "ready frame");
    client.socket.send(JSON.stringify({ type: "cancel" }));
    await client.closed;
    assert.equal(metas[0].aborted, true);
    assert.deepEqual(client.frames, [{ type: "ready", sessionId: "sess-1" }]);
  } finally {
    client.socket.terminate();
    close();
  }
});

test("audio sent before the provider exists flushes into it at creation", async () => {
  const { close, metas, url } = await startRelay({});
  const client = connectClient(url);
  try {
    await client.opened;
    client.socket.send(JSON.stringify({ type: "start", keywords: [] }));
    client.socket.send(Buffer.from([1]));
    // The chunk predates the provider session (auth/quota run first);
    // it is handed over the moment the session is created — the meta
    // client's pre-ack buffer is the only queue from there.
    await until(() => metas.length === 1 && metas[0].audio.length === 1, "audio handed over");
    assert.deepEqual(metas[0].audio[0], Buffer.from([1]));
    metas[0].ready();
    await until(() => client.frames.length === 1, "ready frame");
    client.socket.send(Buffer.from([2]));
    await until(() => metas[0].audio.length === 2, "live audio flows straight through");
    client.socket.send(JSON.stringify({ type: "cancel" }));
    await client.closed;
  } finally {
    client.socket.terminate();
    close();
  }
});

test("audio past the session budget fails the session", async () => {
  const { close, metas, url } = await startRelay({ maxAudioBytes: 1_000 });
  const client = connectClient(url);
  try {
    await client.opened;
    client.socket.send(JSON.stringify({ type: "start", keywords: [] }));
    await until(() => metas.length === 1, "provider session");
    metas[0].ready();
    await until(() => client.frames.length === 1, "ready frame");
    client.socket.send(Buffer.alloc(600));
    client.socket.send(Buffer.alloc(600));
    await client.closed;
    assert.deepEqual(client.frames[1], { type: "error", reason: "protocol" });
    assert.equal(client.closeCode(), 4400);
    assert.equal(metas[0].aborted, true);
  } finally {
    client.socket.terminate();
    close();
  }
});

test("a duplicate finish frame does not abort the turn", async () => {
  const { close, metas, url } = await startRelay({});
  const client = connectClient(url);
  try {
    await client.opened;
    client.socket.send(JSON.stringify({ type: "start", keywords: [] }));
    await until(() => metas.length === 1, "provider session");
    metas[0].ready();
    await until(() => client.frames.length === 1, "ready frame");
    client.socket.send(JSON.stringify({ type: "finish" }));
    client.socket.send(JSON.stringify({ type: "finish" }));
    await until(() => metas[0].finished, "provider finish");
    metas[0].final("hello world");
    await client.closed;
    assert.equal(client.closeCode(), 1000);
    assert.deepEqual(client.frames, [
      { type: "ready", sessionId: "sess-1" },
      { type: "final", text: "hello world" },
    ]);
  } finally {
    client.socket.terminate();
    close();
  }
});
