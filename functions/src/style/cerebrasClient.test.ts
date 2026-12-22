import { test } from "node:test";
import assert from "node:assert/strict";
import {
  buildCerebrasCompletionFn,
  CerebrasHttpError,
  CerebrasKeyMissingError,
  type CerebrasFetchFn,
} from "./cerebrasClient";
import type { CompletionRequest } from "./providerChain";

function baseRequest(overrides?: Partial<CompletionRequest>): CompletionRequest {
  return {
    model: "gpt-oss-120b",
    transport: "cerebras",
    messages: [
      { role: "system", content: "sys" },
      { role: "user", content: "usr" },
    ],
    reasoningEffort: "low",
    degraded: false,
    maxTokens: 1234,
    temperature: 0.3,
    ...overrides,
  };
}

function capturingFetch(responseBody: unknown, ok = true, status = 200) {
  const calls: Array<{ url: string; method: string; headers: Record<string, string>; body: Record<string, unknown>; signal?: AbortSignal }> = [];
  const fetchFn: CerebrasFetchFn = async (url, init) => {
    calls.push({ url, method: init.method, headers: init.headers, body: JSON.parse(init.body) as Record<string, unknown>, signal: init.signal });
    return { ok, status, json: async () => responseBody };
  };
  return { calls, fetchFn };
}

test("cerebras request payload shape: url, auth header, body fields", async () => {
  const { calls, fetchFn } = capturingFetch({
    choices: [{ message: { content: "polished text" } }],
    usage: { prompt_tokens: 42, completion_tokens: 17, completion_tokens_details: { reasoning_tokens: 6 } },
  });
  const complete = buildCerebrasCompletionFn(() => "secret-test-key", fetchFn);
  const result = await complete(baseRequest());
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url, "https://api.cerebras.ai/v1/chat/completions");
  assert.equal(calls[0].method, "POST");
  assert.equal(calls[0].headers.Authorization, "Bearer secret-test-key");
  assert.equal(calls[0].headers["Content-Type"], "application/json");
  assert.ok(calls[0].signal instanceof AbortSignal, "per-attempt timeout signal supplied");
  assert.deepEqual(calls[0].body, {
    model: "gpt-oss-120b",
    messages: [
      { role: "system", content: "sys" },
      { role: "user", content: "usr" },
    ],
    temperature: 0.3,
    max_tokens: 1234,
    reasoning_effort: "low",
  });
  assert.equal(result.content, "polished text");
  assert.equal(result.provider, "cerebras");
  assert.deepEqual(result.usage, { promptTokens: 42, completionTokens: 17, reasoningTokens: 6 });
});

test("cerebras response_format maps json_schema and json_object", async () => {
  const { calls, fetchFn } = capturingFetch({ choices: [{ message: { content: "{}" } }] });
  const complete = buildCerebrasCompletionFn(() => "k", fetchFn);
  await complete(
    baseRequest({
      responseFormat: { type: "json_schema", name: "draft", schema: { type: "object" }, strict: true },
    }),
  );
  assert.deepEqual(calls[0].body.response_format, {
    type: "json_schema",
    json_schema: { name: "draft", strict: true, schema: { type: "object" } },
  });
  await complete(baseRequest({ responseFormat: { type: "json_object" } }));
  assert.deepEqual(calls[1].body.response_format, { type: "json_object" });
});

test("cerebras missing key throws the no-cerebras-key chain outcome, no fetch", async () => {
  const { calls, fetchFn } = capturingFetch({});
  const complete = buildCerebrasCompletionFn(() => undefined, fetchFn);
  await assert.rejects(
    () => complete(baseRequest()),
    (err: unknown) => {
      assert.ok(err instanceof CerebrasKeyMissingError);
      assert.equal((err as CerebrasKeyMissingError).chainOutcome, "no-cerebras-key");
      return true;
    },
  );
  assert.equal(calls.length, 0);
});

test("cerebras http error carries status for chain outcome", async () => {
  const { fetchFn } = capturingFetch({}, false, 429);
  const complete = buildCerebrasCompletionFn(() => "k", fetchFn);
  await assert.rejects(
    () => complete(baseRequest()),
    (err: unknown) => {
      assert.ok(err instanceof CerebrasHttpError);
      assert.equal((err as CerebrasHttpError).status, 429);
      return true;
    },
  );
});
