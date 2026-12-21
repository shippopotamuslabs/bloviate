import { createOpenRouterClient, buildOpenRouterChatCompletionExtras } from "../openrouterSession";
import {
  NO_OPENROUTER_KEY_OUTCOME,
  type ChainOutcomeError,
  type CompletionFn,
  type CompletionRequest,
  type CompletionResult,
} from "./completionContract";
import { parseChatCompletionResponse, toOpenAIResponseFormat } from "./openAiCompat";

/**
 * Thrown when an OpenRouter request is attempted without a configured
 * API key and no onMissingKey callback intercepted it. Implements the
 * shared ChainOutcomeError contract, symmetric with the Cerebras
 * missing-key error.
 */
export class OpenRouterKeyMissingError extends Error implements ChainOutcomeError {
  readonly chainOutcome = NO_OPENROUTER_KEY_OUTCOME;
  constructor() {
    super("OPENROUTER_API_KEY missing.");
    this.name = "OpenRouterKeyMissingError";
  }
}

/**
 * CompletionFn talking to OpenRouter. The API key is read per
 * invocation through the getter (symmetric with the Cerebras
 * builder): an unset key invokes onMissingKey when provided (call
 * sites map it to a Firebase HttpsError) and otherwise throws
 * OpenRouterKeyMissingError. The underlying client is built lazily
 * and rebuilt only if the key value changes.
 */
export function buildOpenRouterCompletionFn(deps: {
  getApiKey: () => string | undefined;
  sessionId: string;
  onMissingKey?: () => never;
}): CompletionFn {
  let client: ReturnType<typeof createOpenRouterClient> | undefined;
  let clientKey: string | undefined;
  return async (req: CompletionRequest): Promise<CompletionResult> => {
    if (req.transport !== "openrouter") {
      throw new Error(`openrouter builder received ${req.transport} request`);
    }
    const apiKey = deps.getApiKey();
    if (!apiKey) {
      if (deps.onMissingKey) deps.onMissingKey();
      throw new OpenRouterKeyMissingError();
    }
    if (!client || clientKey !== apiKey) {
      client = createOpenRouterClient(apiKey, deps.sessionId);
      clientKey = apiKey;
    }
    // Deviation: buildOpenRouterProviderRouting expresses only a single
    // preferredProvider order entry and no `only` allow-list, so the chain's
    // order-array + only + sort routing is built directly here, keeping the
    // helper's defaults in spirit (data_collection deny, zdr true).
    const provider: Record<string, unknown> = {
      // BLO-230: the primary link pins Baseten with allowFallbacks: false;
      // links that do not set it keep the default of allowing fallbacks.
      allow_fallbacks: req.allowFallbacks ?? true,
      data_collection: "deny",
      zdr: true,
    };
    if (req.providerOrder) provider.order = req.providerOrder;
    if (req.providerOnly) provider.only = req.providerOnly;
    if (req.providerSort) provider.sort = req.providerSort;
    // Structured-output routing only when the caller set it: plain
    // styling requests must serialize exactly as before.
    if (req.requireParameters !== undefined) provider.require_parameters = req.requireParameters;
    const extras = buildOpenRouterChatCompletionExtras(deps.sessionId);
    const body: Record<string, unknown> = {
      model: req.model,
      messages: req.messages,
      temperature: req.temperature,
      max_tokens: req.maxTokens,
      reasoning: { effort: req.reasoningEffort },
      provider,
      session_id: extras.session_id,
    };
    if (req.responseFormat !== undefined) {
      body.response_format = toOpenAIResponseFormat(req.responseFormat);
    }
    const response = (await (client.chat.completions.create as (...args: unknown[]) => Promise<unknown>)(
      body,
      { timeout: 20000, maxRetries: 0 },
    )) as {
      choices?: Array<{ message?: { content?: string | null } }>;
      provider?: string;
      usage?: {
        prompt_tokens?: number;
        completion_tokens?: number;
        completion_tokens_details?: { reasoning_tokens?: number };
      };
    };
    return parseChatCompletionResponse(response, response.provider);
  };
}
