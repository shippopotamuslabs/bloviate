/**
 * styleText fair-use limits + usage accounting (BLO-216), mirroring
 * customGenerationLimits.ts and sharing fairUseLimits.ts.
 *
 * Firestore layout:
 * - Day/month call counters:
 *   users/{uid}/styleTextLimits/{yyyy-MM-dd} { count }
 *   users/{uid}/styleTextLimits/{yyyy-MM}    { count }
 *   (UTC date keys.) Before any model work the handler atomically reserves
 *   one call against the day/month counters; over either cap the call fails
 *   with resource-exhausted and zero model calls are made.
 * - Normalized usage: users/{uid}/usage/{yyyy-MM} { normalizedTokensUsed },
 *   shared with generateCustomStyle and incremented (merge) after the flow —
 *   success or model-failure — by the summed normalized tokens of every attempt.
 */
import { addNormalizedTokensToUsage, reserveFairUseSlot } from "./fairUseLimits";

export const MAX_STYLE_CALLS_PER_DAY = 200;
export const MAX_STYLE_CALLS_PER_MONTH = 2_000;

export const STYLE_LIMIT_REACHED_MESSAGE = "Styling limit reached.";

export function styleLimitCollectionPath(uid: string): string {
  return `users/${uid}/styleTextLimits`;
}

export type StyleLimitConfig = {
  maxPerDay?: number;
  maxPerMonth?: number;
};

export type StyleLimitStore = {
  /**
   * Atomically reserve one styleText call against the day and month caps.
   * Throws resource-exhausted when either cap would be exceeded (no
   * reservation recorded). Returns the post-reservation counts.
   */
  reserveStyleCall(uid: string, dayKey: string, monthKey: string): Promise<{
    dayUsed: number;
    monthUsed: number;
  }>;
  /** Add normalized tokens to the month usage doc (merge write). */
  addNormalizedTokens(uid: string, monthKey: string, tokens: number): Promise<void>;
};

export function adminStyleLimitStore(config?: StyleLimitConfig): StyleLimitStore {
  const counterConfig = {
    collectionPath: styleLimitCollectionPath,
    maxPerDay: config?.maxPerDay ?? MAX_STYLE_CALLS_PER_DAY,
    maxPerMonth: config?.maxPerMonth ?? MAX_STYLE_CALLS_PER_MONTH,
    limitMessage: STYLE_LIMIT_REACHED_MESSAGE,
  };
  return {
    reserveStyleCall: (uid, dayKey, monthKey) =>
      reserveFairUseSlot(uid, dayKey, monthKey, counterConfig),
    addNormalizedTokens: addNormalizedTokensToUsage,
  };
}
