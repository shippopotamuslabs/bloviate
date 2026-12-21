import type { CompletionResult, StructuredResponseFormat } from "./completionContract";

/**
 * Shared OpenAI-compatible wire mapping used by every transport
 * builder (Cerebras direct and OpenRouter both speak the OpenAI chat
 * completions shape). One implementation: a change to the
 * structured-output shape or the usage fields lands in exactly one
 * place instead of drifting between per-transport copies.
 */
export function toOpenAIResponseFormat(
  format: StructuredResponseFormat,
): Record<string, unknown> {
  return format.type === "json_schema"
    ? {
        type: "json_schema",
        json_schema: {
          name: format.name,
          strict: format.strict,
          schema: format.schema,
        },
      }
    : { type: "json_object" };
}

type ChatCompletionPayload = {
  choices?: Array<{ message?: { content?: string | null } }>;
  usage?: {
    prompt_tokens?: number;
    completion_tokens?: number;
    completion_tokens_details?: { reasoning_tokens?: number };
  };
};

/** Map a raw chat-completions payload to the neutral result shape. */
export function parseChatCompletionResponse(
  payload: unknown,
  provider: string | undefined,
): CompletionResult {
  const parsed = payload as ChatCompletionPayload;
  return {
    content: parsed.choices?.[0]?.message?.content ?? "",
    provider,
    usage: parsed.usage
      ? {
          promptTokens: parsed.usage.prompt_tokens,
          completionTokens: parsed.usage.completion_tokens,
          reasoningTokens: parsed.usage.completion_tokens_details?.reasoning_tokens,
        }
      : undefined,
  };
}
