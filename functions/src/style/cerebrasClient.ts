import type {
  CompletionFn,
  CompletionRequest,
  CompletionResult,
} from "./providerChain";

export const CEREBRAS_CHAT_COMPLETIONS_URL = "https://api.cerebras.ai/v1/chat/completions";
export const CEREBRAS_PROVIDER_NAME = "cerebras";

/**
 * Thrown when a Cerebras request is attempted without a configured API
 * key. Carries the chain outcome label the provider chain records for
 * the attempt ("no-cerebras-key", cost 0) before advancing to the next
 * link — a missing key must fail over, never fail the whole chain.
 */
export class CerebrasKeyMissingError extends Error {
  readonly chainOutcome = "no-cerebras-key";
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
 * completions), bypassing OpenRouter. The request body mirrors the
 * OpenRouter link's fields (model, messages, temperature, max_tokens,
 * reasoning_effort, response_format) in the Cerebras shape; usage maps
 * back exactly like buildOpenRouterCompletionFn's mapping.
 */
export function buildCerebrasCompletionFn(
  apiKey: string | undefined,
  fetchFn: CerebrasFetchFn = (url, init) => fetch(url, init),
): CompletionFn {
  return async (req: CompletionRequest): Promise<CompletionResult> => {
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
      body.response_format =
        req.responseFormat.type === "json_schema"
          ? {
              type: "json_schema",
              json_schema: {
                name: req.responseFormat.name,
                strict: req.responseFormat.strict,
                schema: req.responseFormat.schema,
              },
            }
          : { type: "json_object" };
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
    const parsed = (await response.json()) as {
      choices?: Array<{ message?: { content?: string | null } }>;
      usage?: {
        prompt_tokens?: number;
        completion_tokens?: number;
        completion_tokens_details?: { reasoning_tokens?: number };
      };
    };
    return {
      content: parsed.choices?.[0]?.message?.content ?? "",
      provider: CEREBRAS_PROVIDER_NAME,
      usage: parsed.usage
        ? {
            promptTokens: parsed.usage.prompt_tokens,
            completionTokens: parsed.usage.completion_tokens,
            reasoningTokens: parsed.usage.completion_tokens_details?.reasoning_tokens,
          }
        : undefined,
    };
  };
}
