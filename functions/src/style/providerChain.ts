import { HttpsError } from "firebase-functions/v2/https";
import { buildCerebrasCompletionFn, type CerebrasFetchFn } from "./cerebrasClient";
import {
  chainOutcomeOf,
  type ChatMessage,
  type CompletionFn,
  type CompletionRequest,
  type CompletionRequestBase,
  type CompletionResult,
  type CompletionTransport,
  type CompletionUsage,
  type StructuredResponseFormat,
} from "./completionContract";
import { cleanLlmResponse } from "./llmResponseCleaner";
import { buildOpenRouterCompletionFn } from "./openRouterClient";
import { classifyStyleOutput } from "./styleOutputGuard";

// The completion contract types live in completionContract.ts (a
// neutral module both transport builders can import without a cycle);
// they are re-exported here so existing import sites keep working.
export type {
  CerebrasCompletionRequest,
  ChatMessage,
  CompletionFn,
  CompletionRequest,
  CompletionResult,
  CompletionTransport,
  CompletionUsage,
  OpenRouterCompletionRequest,
  StructuredResponseFormat,
} from "./completionContract";
export { buildOpenRouterCompletionFn } from "./openRouterClient";

// BLO-248: the primary link is GPT-OSS-120B served by Cerebras DIRECT
// (api.cerebras.ai), bypassing OpenRouter — the Dec 10 bench measured a
// ~0.9-1.1s time-to-first-token floor through OpenRouter for every
// provider, and direct Cerebras removes it. The model id below is the
// Cerebras model id (no provider prefix). The Gemini link stays on
// OpenRouter as the fallback.
export const PRIMARY_MODEL = "gpt-oss-120b";
export const FALLBACK_MODEL = "google/gemini-3.1-flash-lite";
export const CEREBRAS_REASONING_EFFORT = "low";
export const FALLBACK_PROVIDER_ONLY: readonly string[] = [
  "google-vertex/global",
  "google-vertex/us",
  "google-vertex/eu",
];
export const FALLBACK_PROVIDER_SORT = "latency";
export const TEMPERATURE = 0.3;
export const REASONING_EFFORT = "none";

export const MODEL_PRICES_USD_PER_1M: Record<string, { input: number; output: number }> = {
  [PRIMARY_MODEL]: { input: 0.35, output: 0.75 },
  [FALLBACK_MODEL]: { input: 0.25, output: 1.50 },
};

export type AttemptRecord = {
  model: string;
  degraded: boolean;
  outcome: string;
  latencyMs: number;
  promptTokens?: number;
  completionTokens?: number;
  reasoningTokens?: number;
  estimatedCostUsd?: number;
  normalizedTokens?: number;
};

export class StyleChainError extends Error {
  readonly reason: string;
  readonly attempts: AttemptRecord[];
  constructor(reason: string, attempts: AttemptRecord[]) {
    super(reason);
    this.name = "StyleChainError";
    this.reason = reason;
    this.attempts = attempts;
  }
}

export function estimateCostUsd(model: string, usage?: CompletionUsage): number {
  if (!usage) return 0;
  const price = MODEL_PRICES_USD_PER_1M[model];
  if (!price) return 0;
  const prompt = usage.promptTokens ?? 0;
  const completion = usage.completionTokens ?? 0;
  return (prompt / 1_000_000) * price.input + (completion / 1_000_000) * price.output;
}

/**
 * Normalized token accounting: token usage re-based to the primary input
 * price ($0.15/1M) so usage sums are comparable across models. Reasoning
 * tokens count as completion (output) tokens.
 */
export function normalizedTokens(model: string, usage?: CompletionUsage): number {
  if (!usage) return 0;
  const price = MODEL_PRICES_USD_PER_1M[model];
  if (!price) return 0;
  const prompt = usage.promptTokens ?? 0;
  const completion = (usage.completionTokens ?? 0) + (usage.reasoningTokens ?? 0);
  return Math.round((prompt * price.input) / 0.15 + (completion * price.output) / 0.15);
}

export function maxTokensForTranscript(transcript: string): number {
  return Math.min(8000, Math.max(1024, Math.ceil(transcript.length / 4) * 2));
}

export type Link = {
  model: string;
  transport: CompletionTransport;
  reasoningEffort: string;
  providerOrder?: string[];
  providerOnly?: string[];
  providerSort?: string;
  allowFallbacks?: boolean;
};

export const PRIMARY_LINK: Link = {
  model: PRIMARY_MODEL,
  transport: "cerebras",
  // GPT-OSS rejects reasoning effort "none"; "low" spends only ~5-8
  // reasoning tokens (Dec 10 bench).
  reasoningEffort: CEREBRAS_REASONING_EFFORT,
};

export const FALLBACK_LINK: Link = {
  model: FALLBACK_MODEL,
  transport: "openrouter",
  reasoningEffort: REASONING_EFFORT,
  providerOnly: [...FALLBACK_PROVIDER_ONLY],
  providerSort: FALLBACK_PROVIDER_SORT,
};

const LINKS: Link[] = [PRIMARY_LINK, FALLBACK_LINK];

export type CompletionRequestOverrides = {
  messages: ChatMessage[];
  degraded: boolean;
  maxTokens: number;
  temperature: number;
  responseFormat?: StructuredResponseFormat;
  requireParameters?: boolean;
};

/**
 * The single link-to-request builder both chain runners use. Common
 * fields come from the link plus the caller's overrides; the degraded
 * flag drops only the optional providerSort, and structured-output
 * keys stay absent unless set, so plain styling requests serialize
 * byte-identically to before. The result is the discriminated
 * transport request: Cerebras requests carry no routing fields at all.
 */
export function completionRequestForLink(
  link: Link,
  overrides: CompletionRequestOverrides,
): CompletionRequest {
  const base: CompletionRequestBase = {
    model: link.model,
    messages: overrides.messages,
    reasoningEffort: link.reasoningEffort,
    degraded: overrides.degraded,
    maxTokens: overrides.maxTokens,
    temperature: overrides.temperature,
    ...(overrides.responseFormat !== undefined
      ? { responseFormat: overrides.responseFormat }
      : {}),
  };
  if (link.transport === "cerebras") {
    return { ...base, transport: "cerebras" };
  }
  return {
    ...base,
    transport: "openrouter",
    providerOrder: link.providerOrder ? [...link.providerOrder] : undefined,
    providerOnly: link.providerOnly ? [...link.providerOnly] : undefined,
    providerSort: overrides.degraded ? undefined : link.providerSort,
    allowFallbacks: link.allowFallbacks,
    ...(overrides.requireParameters !== undefined
      ? { requireParameters: overrides.requireParameters }
      : {}),
  };
}

/**
 * Outcome label for a failed attempt: an explicit chainOutcome on the
 * error wins (e.g. "no-cerebras-key"), then an HTTP status, then the
 * generic transport label.
 */
export function errorOutcome(err: unknown): string {
  const outcome = chainOutcomeOf(err);
  if (outcome !== undefined) return outcome;
  const status = errorStatus(err);
  return status !== undefined ? `http-${status}` : "transport-error";
}

function errorStatus(err: unknown): number | undefined {
  if (err && typeof err === "object" && "status" in err) {
    const s = (err as { status?: unknown }).status;
    if (typeof s === "number" && Number.isFinite(s)) return s;
  }
  return undefined;
}

export async function runStyleChain(deps: {
  complete: CompletionFn;
  system: string;
  user: string;
  sourceText: string;
  /** BLO-149: enables the custom-only restricted-output checks in the guard. */
  isCustomStyle?: boolean;
  now?: () => number;
}): Promise<{ text: string; model: string; provider?: string; attempts: AttemptRecord[] }> {
  const now = deps.now ?? Date.now;
  const attempts: AttemptRecord[] = [];
  const maxTokens = maxTokensForTranscript(deps.sourceText);
  let lastReason = "transport-error";

  for (const link of LINKS) {
    // Full attempt, then at most one degraded retry on clientError.
    for (let attemptIndex = 0; attemptIndex < 2; attemptIndex++) {
      const degraded = attemptIndex === 1;
      const started = now();
      // Degraded drops only the optional providerSort; order/only pins and
      // reasoning effort "none" stay on every attempt (mirrors the Kotlin
      // degraded shape, which drops stream_options and keeps reasoning).
      const request = completionRequestForLink(link, {
        messages: [
          { role: "system", content: deps.system },
          { role: "user", content: deps.user },
        ],
        degraded,
        maxTokens,
        temperature: TEMPERATURE,
      });
      let result: CompletionResult;
      try {
        result = await deps.complete(request);
      } catch (err) {
        const status = errorStatus(err);
        const outcome = errorOutcome(err);
        const latencyMs = now() - started;
        attempts.push({
          model: link.model,
          degraded,
          outcome,
          latencyMs,
          estimatedCostUsd: 0,
          normalizedTokens: 0,
        });
        lastReason = outcome;
        const isClientError = status !== undefined && status >= 400 && status < 500;
        if (!degraded && isClientError) {
          continue; // one degraded retry on same model
        }
        break; // advance chain
      }
      const latencyMs = now() - started;
      const usage = result.usage;
      const baseRecord: AttemptRecord = {
        model: link.model,
        degraded,
        outcome: "",
        latencyMs,
        promptTokens: usage?.promptTokens,
        completionTokens: usage?.completionTokens,
        reasoningTokens: usage?.reasoningTokens,
        estimatedCostUsd: estimateCostUsd(link.model, usage),
        normalizedTokens: normalizedTokens(link.model, usage),
      };
      const cleaned = cleanLlmResponse(result.content ?? "");
      if (cleaned.trim().length === 0) {
        baseRecord.outcome = "empty-response";
        attempts.push(baseRecord);
        lastReason = "empty-response";
        break;
      }
      const verdict = classifyStyleOutput(deps.sourceText, cleaned, {
        isCustomStyle: deps.isCustomStyle ?? false,
      });
      if (verdict === "refusal") {
        baseRecord.outcome = "refusal";
        attempts.push(baseRecord);
        lastReason = "refusal";
        break;
      }
      if (verdict === "restricted") {
        // BLO-149: restricted output is never returned; try the next
        // link. If every link fails, the caller falls back to the
        // user's own transcript, which is the safe replacement.
        baseRecord.outcome = "restricted";
        attempts.push(baseRecord);
        lastReason = "restricted";
        break;
      }
      if (verdict === "fidelity-loss") {
        baseRecord.outcome = "fidelity";
        attempts.push(baseRecord);
        lastReason = "fidelity";
        break;
      }
      baseRecord.outcome = "styled";
      attempts.push(baseRecord);
      return { text: cleaned, model: link.model, provider: result.provider, attempts };
    }
  }
  throw new StyleChainError(lastReason, attempts);
}

/**
 * Raw JSON-generation chain (custom-style generation). Unlike
 * runStyleChain this performs NO response cleaning and NO output-guard
 * classification: it returns the model's raw content for the caller to
 * parse and validate. Walks the given links (default: primary then
 * fallback), one attempt each (no degraded retry); transport/HTTP
 * errors advance the chain exactly like runStyleChain. Every attempt
 * records usage plus normalizedTokens for accounting. Blank content
 * advances the chain with an empty-response outcome. Throws
 * StyleChainError when every link fails.
 */
export async function runGenerationCompletion(deps: {
  complete: CompletionFn;
  messages: ChatMessage[];
  links?: readonly Link[];
  responseFormat?: StructuredResponseFormat;
  requireParameters?: boolean;
  temperature: number;
  maxTokens: number;
  now?: () => number;
}): Promise<{
  content: string;
  model: string;
  link: Link;
  provider?: string;
  attempts: AttemptRecord[];
}> {
  const now = deps.now ?? Date.now;
  const attempts: AttemptRecord[] = [];
  const links = deps.links ?? LINKS;
  let lastReason = "transport-error";

  for (const link of links) {
    const model = link.model;
    const started = now();
    const request = completionRequestForLink(link, {
      messages: deps.messages.map((m) => ({ role: m.role, content: m.content })),
      degraded: false,
      maxTokens: deps.maxTokens,
      temperature: deps.temperature,
      responseFormat: deps.responseFormat,
      requireParameters: deps.requireParameters,
    });
    let result: CompletionResult;
    try {
      result = await deps.complete(request);
    } catch (err) {
      const outcome = errorOutcome(err);
      attempts.push({
        model,
        degraded: false,
        outcome,
        latencyMs: now() - started,
        estimatedCostUsd: 0,
        normalizedTokens: 0,
      });
      lastReason = outcome;
      continue;
    }
    const latencyMs = now() - started;
    const usage = result.usage;
    const record: AttemptRecord = {
      model,
      degraded: false,
      outcome: "",
      latencyMs,
      promptTokens: usage?.promptTokens,
      completionTokens: usage?.completionTokens,
      reasoningTokens: usage?.reasoningTokens,
      estimatedCostUsd: estimateCostUsd(model, usage),
      normalizedTokens: normalizedTokens(model, usage),
    };
    if ((result.content ?? "").trim().length === 0) {
      record.outcome = "empty-response";
      attempts.push(record);
      lastReason = "empty-response";
      continue;
    }
    record.outcome = "ok";
    attempts.push(record);
    return { content: result.content, model, link, provider: result.provider, attempts };
  }
  throw new StyleChainError(lastReason, attempts);
}

/**
 * Combined completion fn for the whole chain (BLO-248): dispatches by
 * the request's transport — Cerebras links go to Cerebras direct,
 * every other link goes through OpenRouter. Both transport builders
 * are constructed once here and read their keys lazily per request,
 * so an unset CEREBRAS_API_KEY only skips the Cerebras link (the
 * Cerebras builder throws the "no-cerebras-key" outcome and the chain
 * fails over); the OpenRouter key stays mandatory, as before, but is
 * only demanded when an OpenRouter link is actually attempted.
 */
export function buildChainCompletionFn(deps: {
  sessionId: string;
  getOpenRouterApiKey: () => string | undefined;
  getCerebrasApiKey: () => string | undefined;
  cerebrasFetchFn?: CerebrasFetchFn;
  onMissingOpenRouterKey?: () => never;
}): CompletionFn {
  const cerebrasFn = buildCerebrasCompletionFn(deps.getCerebrasApiKey, deps.cerebrasFetchFn);
  const openRouterFn = buildOpenRouterCompletionFn({
    getApiKey: deps.getOpenRouterApiKey,
    sessionId: deps.sessionId,
    onMissingKey: deps.onMissingOpenRouterKey,
  });
  return async (req: CompletionRequest): Promise<CompletionResult> =>
    req.transport === "cerebras" ? cerebrasFn(req) : openRouterFn(req);
}

/**
 * The one environment wiring for the chain, shared by both callables:
 * owns the process.env getters for both transports and the
 * failed-precondition HttpsError mapping for a missing OpenRouter key.
 * Call sites supply only their session id.
 */
export function buildEnvChainCompletionFn(
  sessionId: string,
  opts?: { cerebrasFetchFn?: CerebrasFetchFn },
): CompletionFn {
  return buildChainCompletionFn({
    sessionId,
    getOpenRouterApiKey: () => process.env.OPENROUTER_API_KEY,
    getCerebrasApiKey: () => process.env.CEREBRAS_API_KEY,
    cerebrasFetchFn: opts?.cerebrasFetchFn,
    onMissingOpenRouterKey: () => {
      throw new HttpsError("failed-precondition", "OPENROUTER_API_KEY missing.");
    },
  });
}
