/**
 * Neutral completion contract shared by the chain orchestrator
 * (providerChain) and every transport builder (Cerebras direct,
 * OpenRouter). Lives in its own module so transport implementations
 * never import upward from the orchestrator that dispatches to them
 * (no providerChain <-> transport module cycle).
 */

export type ChatMessage = { role: string; content: string };

/**
 * Structured-output request for models that support it. `json_schema`
 * carries a strict schema; `json_object` asks for JSON without a schema
 * (retry path for endpoints that reject schema/parameterized requests).
 */
export type StructuredResponseFormat =
  | { type: "json_schema"; name: string; schema: Record<string, unknown>; strict: boolean }
  | { type: "json_object" };

export type CompletionTransport = "cerebras" | "openrouter";

/**
 * Fields every transport request carries. Transport-specific fields
 * live only on their own variant: a Cerebras request has no OpenRouter
 * routing fields at all, so there is nothing for a builder to ignore
 * and nothing for a caller to remember to leave undefined.
 */
export type CompletionRequestBase = {
  model: string;
  messages: ChatMessage[];
  reasoningEffort: string;
  degraded: boolean;
  maxTokens: number;
  temperature: number;
  responseFormat?: StructuredResponseFormat;
};

export type CerebrasCompletionRequest = CompletionRequestBase & {
  transport: "cerebras";
};

export type OpenRouterCompletionRequest = CompletionRequestBase & {
  transport: "openrouter";
  providerOrder?: string[];
  providerOnly?: string[];
  providerSort?: string;
  allowFallbacks?: boolean;
  requireParameters?: boolean;
};

export type CompletionRequest = CerebrasCompletionRequest | OpenRouterCompletionRequest;

export type CompletionUsage = {
  promptTokens?: number;
  completionTokens?: number;
  reasoningTokens?: number;
};

export type CompletionResult = {
  content: string;
  provider?: string;
  usage?: CompletionUsage;
};

export type CompletionFn = (req: CompletionRequest) => Promise<CompletionResult>;

/**
 * Typed chain-outcome contract: an error that carries the outcome
 * label the chain records for the attempt (instead of an HTTP status
 * or the generic transport label). Both transports' missing-key
 * errors implement it, so the label literals live exactly here.
 */
export interface ChainOutcomeError extends Error {
  readonly chainOutcome: string;
}

export const NO_CEREBRAS_KEY_OUTCOME = "no-cerebras-key";
export const NO_OPENROUTER_KEY_OUTCOME = "no-openrouter-key";

/**
 * The chainOutcome an error carries, if it implements the contract.
 * Single implementation of the structural check — callers never
 * duck-type the property themselves.
 */
export function chainOutcomeOf(err: unknown): string | undefined {
  if (err && typeof err === "object" && "chainOutcome" in err) {
    const o = (err as { chainOutcome?: unknown }).chainOutcome;
    if (typeof o === "string" && o.length > 0) return o;
  }
  return undefined;
}
