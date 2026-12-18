/**
 * styleText fair-use limits + usage accounting (BLO-216), mirroring
 * customGenerationLimits.ts and sharing fairUseLimits.ts.
 *
 * Firestore layout:
 * - Day/month call counters:
 *   users/{uid}/styleTextLimits/{yyyy-MM-dd} { count }
 *   users/{uid}/styleTextLimits/{yyyy-MM}    { count, reservedNormalizedTokens }
 *   (UTC date keys.) Before any model work the handler atomically reserves
 *   one call against the day/month counters and the monthly normalized-token
 *   ceiling; over any cap the call fails with resource-exhausted and zero
 *   model calls are made.
 * - Normalized usage: users/{uid}/usage/{yyyy-MM} { normalizedTokensUsed },
 *   shared with generateCustomStyle and updated transactionally after the flow —
 *   success or model-failure — by the summed normalized tokens of every attempt.
 */
import { addNormalizedTokensToUsage, reserveFairUseSlot } from "../fairUseLimits";

export const MAX_STYLE_CALLS_PER_DAY = 200;
export const MAX_STYLE_CALLS_PER_MONTH = 2_000;
export const MAX_STYLE_NORMALIZED_TOKENS_PER_MONTH = 20_000_000;

export const STYLE_LIMIT_REACHED_MESSAGE = "Styling limit reached.";

export function styleLimitCollectionPath(uid: string): string {
  return `users/${uid}/styleTextLimits`;
}

/**
 * Conservative upper-bound normalized-token estimate for one styleText call
 * (system prompt + transcript prompt tokens at 1x, plus maxTokens output at 4x).
 */
export function estimateStyleCallNormalizedTokens(transcriptChars: number): number {
  const chars = Math.max(0, transcriptChars);
  const promptEstimate = 2_000 + Math.ceil(chars / 4);
  const outputEstimate = Math.min(8_000, Math.max(1_024, Math.ceil(chars / 4) * 2));
  return promptEstimate + outputEstimate * 4;
}

export type StyleLimitConfig = {
  maxPerDay?: number;
  maxPerMonth?: number;
  maxNormalizedTokensPerMonth?: number;
};

export type StyleLimitStore = {
  /**
   * Atomically reserve one styleText call against the day, month, and monthly
   * normalized-token caps. Throws resource-exhausted when any cap would be
   * exceeded (no reservation recorded). Returns the post-reservation counts.
   */
  reserveStyleCall(
    uid: string,
    dayKey: string,
    monthKey: string,
    estimatedNormalizedTokens?: number,
  ): Promise<{
    dayUsed: number;
    monthUsed: number;
  }>;
  /** Add normalized tokens to the month usage doc (transactional merge write). */
  addNormalizedTokens(uid: string, monthKey: string, tokens: number): Promise<void>;
};

export function adminStyleLimitStore(config?: StyleLimitConfig): StyleLimitStore {
  const counterConfig = {
    collectionPath: styleLimitCollectionPath,
    maxPerDay: config?.maxPerDay ?? MAX_STYLE_CALLS_PER_DAY,
    maxPerMonth: config?.maxPerMonth ?? MAX_STYLE_CALLS_PER_MONTH,
    limitMessage: STYLE_LIMIT_REACHED_MESSAGE,
    tokenCeiling: {
      maxNormalizedTokensPerMonth:
        config?.maxNormalizedTokensPerMonth ?? MAX_STYLE_NORMALIZED_TOKENS_PER_MONTH,
    },
  };
  return {
    reserveStyleCall: (uid, dayKey, monthKey, estimatedNormalizedTokens) =>
      reserveFairUseSlot(
        uid,
        dayKey,
        monthKey,
        counterConfig,
        estimatedNormalizedTokens ?? estimateStyleCallNormalizedTokens(0),
      ),
    addNormalizedTokens: addNormalizedTokensToUsage,
  };
}
