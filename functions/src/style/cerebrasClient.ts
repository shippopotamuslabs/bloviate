import {
  NO_CEREBRAS_KEY_OUTCOME,
  type ChainOutcomeError,
  type CompletionFn,
  type CompletionRequest,
  type CompletionResult,
} from "./completionContract";
import { parseChatCompletionResponse, toOpenAIResponseFormat } from "./openAiCompat";

export const CEREBRAS_CHAT_COMPLETIONS_URL = "https://api.cerebras.ai/v1/chat/completions";
export const CEREBRAS_PROVIDER_NAME = "cerebras";

/**
 * Thrown when a Cerebras request is attempted without a configured API
 * key. Implements the shared ChainOutcomeError contract: the chain
 * records the "no-cerebras-key" outcome (cost 0) for the attempt
 * before advancing to the next link — a missing key must fail over,
 * never fail the whole chain.
 */
export class CerebrasKeyMissingError extends Error implements ChainOutcomeError {
  readonly chainOutcome = NO_CEREBRAS_KEY_OUTCOME;
  constructor() {
    super("CEREBRAS_API_KEY missing.");
    this.name = "CerebrasKeyMissingError";
  }
}

export class CerebrasHttpError extends Error {
  readonly status: number;
  constructor(status: number) {
    super(`cerebras http ${status}`);
    this.name = "CerebrasHttpError";
    this.status = status;
  }
}

export type CerebrasFetchResponse = {
  ok: boolean;
  status: number;
  json: () => Promise<unknown>;
};

export type CerebrasFetchFn = (
  url: string,
  init: {
    method: string;
    headers: Record<string, string>;
    body: string;
    signal?: AbortSignal;
  },
) => Promise<CerebrasFetchResponse>;

/** Per-attempt timeout, matching the OpenRouter link's 20s. */
export const CEREBRAS_TIMEOUT_MS = 20_000;

/**
 * CompletionFn talking to Cerebras DIRECT (OpenAI-compatible chat
 * completions), bypassing OpenRouter. The API key is read per
 * invocation through the getter (symmetric with the OpenRouter
 * builder), so an unset key only skips this link. The request body
 * carries the shared OpenAI-compatible fields (model, messages,
 * temperature, max_tokens, reasoning_effort, response_format); the
 * response is mapped by the same shared parser the OpenRouter
 * builder uses.
 */
export function buildCerebrasCompletionFn(
  getApiKey: () => string | undefined,
  fetchFn: CerebrasFetchFn = (url, init) => fetch(url, init),
): CompletionFn {
  return async (req: CompletionRequest): Promise<CompletionResult> => {
    const apiKey = getApiKey();
    if (!apiKey) {
      throw new CerebrasKeyMissingError();
    }
    const body: Record<string, unknown> = {
      model: req.model,
      messages: req.messages,
      temperature: req.temperature,
      max_tokens: req.maxTokens,
      reasoning_effort: req.reasoningEffort,
    };
    if (req.responseFormat !== undefined) {
      body.response_format = toOpenAIResponseFormat(req.responseFormat);
    }
    const response = await fetchFn(CEREBRAS_CHAT_COMPLETIONS_URL, {
      method: "POST",
      headers: {
        Authorization: `Bearer ${apiKey}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify(body),
      // A stalled Cerebras response must reject as a transport error so
      // the chain records the attempt and fails over instead of hanging
      // until the function timeout.
      signal: AbortSignal.timeout(CEREBRAS_TIMEOUT_MS),
    });
    if (!response.ok) {
      throw new CerebrasHttpError(response.status);
    }
    const parsed = await response.json();
    return parseChatCompletionResponse(parsed, CEREBRAS_PROVIDER_NAME);
  };
}
