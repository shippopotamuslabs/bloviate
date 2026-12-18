/**
 * Custom-style generation limits + usage accounting (BLO-159 S6).
 *
 * Delegates atomic counter reservation and monthly usage accounting to
 * fairUseLimits.ts.
 */
import {
  addNormalizedTokensToUsage,
  reserveFairUseSlot,
  usageDocPath,
  utcDateKeys,
} from "../fairUseLimits";

export const MAX_GENERATIONS_PER_DAY = 20;
export const MAX_GENERATIONS_PER_MONTH = 100;

export const GENERATION_LIMIT_REACHED_MESSAGE = "Custom style generation limit reached.";

export function generationLimitCollectionPath(uid: string): string {
  return `users/${uid}/customGenerationLimits`;
}

export const generationUsageDocPath = usageDocPath;
export const generationDateKeys = utcDateKeys;

export type GenerationLimitStore = {
  /**
   * Atomically reserve one generation against the day + month counters.
   * Throws resource-exhausted when either cap would be exceeded (no
   * reservation recorded). Returns the post-reservation counts.
   */
  reserveGeneration(uid: string, dayKey: string, monthKey: string): Promise<{
    dayUsed: number;
    monthUsed: number;
  }>;
  /** Add normalized tokens to the month usage doc (merge write). */
  addNormalizedTokens(uid: string, monthKey: string, tokens: number): Promise<void>;
};

export function adminGenerationLimitStore(): GenerationLimitStore {
  const config = {
    collectionPath: generationLimitCollectionPath,
    maxPerDay: MAX_GENERATIONS_PER_DAY,
    maxPerMonth: MAX_GENERATIONS_PER_MONTH,
    limitMessage: GENERATION_LIMIT_REACHED_MESSAGE,
  };
  return {
    reserveGeneration: (uid, dayKey, monthKey) =>
      reserveFairUseSlot(uid, dayKey, monthKey, config),
    addNormalizedTokens: addNormalizedTokensToUsage,
  };
}
