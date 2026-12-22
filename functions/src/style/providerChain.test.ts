import { test } from "node:test";
import assert from "node:assert/strict";
import {
  PRIMARY_MODEL,
  FALLBACK_MODEL,
  PRIMARY_LINK,
  FALLBACK_LINK,
  buildChainCompletionFn,
  estimateCostUsd,
  maxTokensForTranscript,
  normalizedTokens,
  runGenerationCompletion,
  runStyleChain,
  StyleChainError,
  type CompletionFn,
  type CompletionRequest,
} from "./providerChain";

function errWithStatus(status: number): Error {
  const e = new Error(`http ${status}`) as Error & { status: number };
  e.status = status;
  return e;
}

test("per-link reasoning across full 4-attempt failure (cerebras low, fallback none)", async () => {
  const requests: CompletionRequest[] = [];
  const complete: CompletionFn = async (req) => {
    requests.push(req);
    throw errWithStatus(400);
  };
  let t = 0;
  const now = () => (t += 5);
  await assert.rejects(
    () =>
      runStyleChain({
        complete,
        system: "sys",
        user: "usr",
        sourceText: "hello world this is a test",
        now,
      }),
    (err: unknown) => {
      assert.ok(err instanceof StyleChainError);
      assert.equal(err.attempts.length, 4);
      assert.equal(err.reason, "http-400");
      return true;
    },
  );
  assert.equal(requests.length, 4);
  assert.deepEqual(
    requests.map((r) => r.model),
    [PRIMARY_MODEL, PRIMARY_MODEL, FALLBACK_MODEL, FALLBACK_MODEL],
  );
  assert.deepEqual(
    requests.map((r) => r.degraded),
    [false, true, false, true],
  );
  for (const r of requests.slice(0, 2)) {
    assert.equal(r.reasoningEffort, "low");
    assert.equal(r.transport, "cerebras");
  }
  for (const r of requests.slice(2)) {
    assert.equal(r.reasoningEffort, "none");
    assert.equal(r.transport, "openrouter");
  }
  // degraded fallback drops providerSort, full fallback carries it
  const fullFallback = requests[2];
  const degradedFallback = requests[3];
  if (fullFallback.transport !== "openrouter" || degradedFallback.transport !== "openrouter") {
    assert.fail("fallback requests must be openrouter transport");
  }
  assert.equal(fullFallback.providerSort, "latency");
  assert.equal(degradedFallback.providerSort, undefined);
});

test("BLO-248: primary link is Cerebras direct, fallback link unchanged", async () => {
  const requests: CompletionRequest[] = [];
  const complete: CompletionFn = async (req) => {
    requests.push(req);
    throw errWithStatus(400);
  };
  let t = 0;
  await assert.rejects(() =>
    runStyleChain({
      complete,
      system: "sys",
      user: "usr",
      sourceText: "hello world this is a test",
      now: () => (t += 5),
    }),
  );
  assert.equal(requests.length, 4);
  // Both primary attempts (full + degraded) go to Cerebras direct with
  // no OpenRouter routing fields at all — the Cerebras variant of the
  // request union has no such fields to leave undefined.
  for (const r of requests.slice(0, 2)) {
    assert.equal(r.transport, "cerebras");
    assert.equal("providerOrder" in r, false);
    assert.equal("providerOnly" in r, false);
    assert.equal("allowFallbacks" in r, false);
  }
  // The Gemini fallback link is unchanged: OpenRouter, vertex-only.
  for (const r of requests.slice(2)) {
    assert.equal(r.transport, "openrouter");
    if (r.transport !== "openrouter") assert.fail("fallback must be openrouter transport");
    assert.deepEqual(r.providerOnly, ["google-vertex/global", "google-vertex/us", "google-vertex/eu"]);
    assert.equal(r.allowFallbacks, undefined);
  }
});

test("BLO-248: missing Cerebras key records no-cerebras-key and fails over", async () => {
  const { CerebrasKeyMissingError } = await import("./cerebrasClient");
  const complete: CompletionFn = async (req) => {
    if (req.transport === "cerebras") throw new CerebrasKeyMissingError();
    return { content: "Yeah so dinner tomorrow.", provider: "google-vertex", usage: { promptTokens: 10, completionTokens: 5 } };
  };
  let t = 0;
  const result = await runStyleChain({
    complete,
    system: "sys",
    user: "usr",
    sourceText: "yeah so dinner tomorrow",
    now: () => (t += 5),
  });
  assert.equal(result.model, FALLBACK_MODEL);
  assert.equal(result.attempts.length, 2);
  assert.equal(result.attempts[0].model, PRIMARY_MODEL);
  assert.equal(result.attempts[0].outcome, "no-cerebras-key");
  assert.equal(result.attempts[0].estimatedCostUsd, 0);
  assert.equal(result.attempts[1].outcome, "styled");
});

test("BLO-248: chain dispatch serves Cerebras without an OpenRouter key", async () => {
  const seen: Array<{ url: string; body: Record<string, unknown> }> = [];
  const complete = buildChainCompletionFn({
    sessionId: "test-session",
    getOpenRouterApiKey: () => undefined,
    getCerebrasApiKey: () => "cerebras-test-key",
    cerebrasFetchFn: async (url, init) => {
      seen.push({ url, body: JSON.parse(init.body) as Record<string, unknown> });
      return {
        ok: true,
        status: 200,
        json: async () => ({
          choices: [{ message: { content: "clean text" } }],
          usage: { prompt_tokens: 11, completion_tokens: 7, completion_tokens_details: { reasoning_tokens: 3 } },
        }),
      };
    },
  });
  let t = 0;
  const result = await runStyleChain({
    complete,
    system: "sys",
    user: "usr",
    sourceText: "clean text",
    now: () => (t += 5),
  });
  assert.equal(result.text, "clean text");
  assert.equal(result.model, PRIMARY_MODEL);
  assert.equal(result.provider, "cerebras");
  assert.equal(seen.length, 1);
  assert.equal(seen[0].url, "https://api.cerebras.ai/v1/chat/completions");
  assert.equal(result.attempts[0].reasoningTokens, 3);
});

test("cost estimate primary 1000/1000 approx 0.0011 (cerebras 0.35/0.75)", () => {
  const cost = estimateCostUsd(PRIMARY_MODEL, { promptTokens: 1000, completionTokens: 1000 });
  assert.ok(Math.abs(cost - 0.0011) < 1e-9, `cost ${cost}`);
  assert.equal(estimateCostUsd(PRIMARY_MODEL, undefined), 0);
  assert.equal(estimateCostUsd(PRIMARY_MODEL), 0);
});

test("maxTokensForTranscript bounds", () => {
  assert.equal(maxTokensForTranscript("hi"), 1024);
  const mid = maxTokensForTranscript("x".repeat(12000));
  assert.ok(mid > 1024 && mid <= 8000, `mid ${mid}`);
  assert.equal(mid, 6000);
  assert.equal(maxTokensForTranscript("x".repeat(100000)), 8000);
});

test("styling requests carry no structured-output keys (byte-identical pin)", async () => {
  const requests: CompletionRequest[] = [];
  const complete: CompletionFn = async (req) => {
    requests.push(req);
    return { content: "Yeah so dinner tomorrow.", usage: { promptTokens: 10, completionTokens: 5 } };
  };
  let t = 0;
  await runStyleChain({
    complete,
    system: "sys",
    user: "usr",
    sourceText: "yeah so dinner tomorrow",
    now: () => (t += 5),
  });
  assert.equal(requests.length, 1);
  assert.equal("responseFormat" in requests[0], false);
  assert.equal("requireParameters" in requests[0], false);
});

test("normalizedTokens rebases to primary input price; reasoning counts as output", () => {
  // Primary (Cerebras gpt-oss-120b): input 0.35, output 0.75, re-based
  // to the unchanged $0.15 reference.
  assert.equal(normalizedTokens(PRIMARY_MODEL, { promptTokens: 1000, completionTokens: 1000 }), 7333);
  assert.equal(
    normalizedTokens(PRIMARY_MODEL, { promptTokens: 100, completionTokens: 50, reasoningTokens: 0 }),
    483,
  );
  // Reasoning tokens bill at the output rate.
  assert.equal(normalizedTokens(PRIMARY_MODEL, { promptTokens: 0, completionTokens: 0, reasoningTokens: 100 }), 500);
  // Fallback: input 0.25 (-> x5/3), output 1.50 (-> x10).
  assert.equal(
    normalizedTokens(FALLBACK_MODEL, { promptTokens: 300, completionTokens: 100 }),
    Math.round((300 * 0.25) / 0.15 + (100 * 1.5) / 0.15),
  );
  assert.equal(normalizedTokens(PRIMARY_MODEL, undefined), 0);
  assert.equal(normalizedTokens("unknown-model", { promptTokens: 10, completionTokens: 10 }), 0);
});

function generationComplete(
  outcomes: (
    | { kind: "return"; content: string; usage?: { promptTokens: number; completionTokens: number; reasoningTokens?: number } }
    | { kind: "throw"; status?: number }
  )[],
) {
  const requests: CompletionRequest[] = [];
  const queue = [...outcomes];
  const complete: CompletionFn = async (req) => {
    requests.push(req);
    const o = queue.shift();
    if (!o) throw new Error("fake queue exhausted");
    if (o.kind === "throw") {
      const e = new Error(`http ${o.status}`) as Error & { status?: number };
      if (o.status !== undefined) e.status = o.status;
      throw e;
    }
    return { content: o.content, provider: "fake", usage: o.usage ?? { promptTokens: 10, completionTokens: 5 } };
  };
  return { requests, complete };
}

test("runGenerationCompletion returns raw content with per-model routing", async () => {
  const { requests, complete } = generationComplete([{ kind: "return", content: '  {"a": 1}  ' }]);
  let t = 0;
  const result = await runGenerationCompletion({
    complete,
    messages: [{ role: "system", content: "sys" }],
    temperature: 0.7,
    maxTokens: 3500,
    responseFormat: { type: "json_schema", name: "n", schema: { type: "object" }, strict: true },
    requireParameters: true,
    now: () => (t += 5),
  });
  // Raw: no cleaning, no guard — whitespace preserved byte-identical.
  assert.equal(result.content, '  {"a": 1}  ');
  assert.equal(result.model, PRIMARY_MODEL);
  assert.equal(result.attempts.length, 1);
  assert.equal(result.attempts[0].outcome, "ok");
  assert.equal(result.attempts[0].normalizedTokens, normalizedTokens(PRIMARY_MODEL, { promptTokens: 10, completionTokens: 5 }));
  assert.equal(requests.length, 1);
  assert.equal(requests[0].model, PRIMARY_MODEL);
  assert.equal(requests[0].temperature, 0.7);
  assert.equal(requests[0].maxTokens, 3500);
  assert.equal(requests[0].reasoningEffort, "low");
  assert.equal(requests[0].transport, "cerebras");
  assert.equal(requests[0].degraded, false);
  // Routing fields exist only on the openrouter variant; the Cerebras
  // request carries none of them (see the openrouter pin below).
  assert.equal("providerOrder" in requests[0], false);
  assert.deepEqual(requests[0].responseFormat, {
    type: "json_schema",
    name: "n",
    schema: { type: "object" },
    strict: true,
  });
  assert.equal("requireParameters" in requests[0], false);
});

test("runGenerationCompletion puts structured-output routing on the openrouter request", async () => {
  const { requests, complete } = generationComplete([{ kind: "return", content: "{}" }]);
  let t = 0;
  await runGenerationCompletion({
    complete,
    messages: [{ role: "user", content: "hi" }],
    links: [FALLBACK_LINK],
    temperature: 0,
    maxTokens: 100,
    responseFormat: { type: "json_object" },
    requireParameters: true,
    now: () => (t += 5),
  });
  assert.equal(requests.length, 1);
  const req = requests[0];
  if (req.transport !== "openrouter") assert.fail("fallback request must be openrouter transport");
  assert.equal(req.requireParameters, true);
  assert.deepEqual(req.providerOnly, ["google-vertex/global", "google-vertex/us", "google-vertex/eu"]);
  assert.equal(req.providerSort, "latency");
});

test("runGenerationCompletion advances on transport errors and blank content", async () => {
  const { requests, complete } = generationComplete([
    { kind: "throw", status: 500 },
    { kind: "return", content: "   " },
    { kind: "return", content: '{"ok": true}' },
  ]);
  let t = 0;
  const result = await runGenerationCompletion({
    complete,
    messages: [{ role: "user", content: "hi" }],
    links: [PRIMARY_LINK, PRIMARY_LINK, FALLBACK_LINK],
    temperature: 0,
    maxTokens: 100,
    now: () => (t += 5),
  });
  assert.equal(result.content, '{"ok": true}');
  assert.equal(result.model, FALLBACK_MODEL);
  assert.deepEqual(result.attempts.map((a) => a.outcome), ["http-500", "empty-response", "ok"]);
  assert.deepEqual(result.attempts.map((a) => a.normalizedTokens), [0, result.attempts[1].normalizedTokens, result.attempts[2].normalizedTokens]);
  assert.deepEqual(requests.map((r) => r.model), [PRIMARY_MODEL, PRIMARY_MODEL, FALLBACK_MODEL]);
});

test("runGenerationCompletion throws StyleChainError with all attempts when every link fails", async () => {
  const { complete } = generationComplete([{ kind: "throw", status: 400 }, { kind: "throw" }]);
  let t = 0;
  await assert.rejects(
    () =>
      runGenerationCompletion({
        complete,
        messages: [{ role: "user", content: "hi" }],
        temperature: 0,
        maxTokens: 100,
        now: () => (t += 5),
      }),
    (err: unknown) => {
      assert.ok(err instanceof StyleChainError);
      assert.equal(err.attempts.length, 2);
      assert.deepEqual(err.attempts.map((a) => a.outcome), ["http-400", "transport-error"]);
      assert.equal(err.reason, "transport-error");
      return true;
    },
  );
});
