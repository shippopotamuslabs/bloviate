/**
 * styleText fair-use limits + usage accounting (BLO-216), mirroring
 * customGenerationLimits.ts.
 *
 * Firestore layout:
 * - Day/month call counters:
 *   users/{uid}/styleTextLimits/{yyyy-MM-dd} { count }
 *   users/{uid}/styleTextLimits/{yyyy-MM}    { count }
 *   (UTC date keys.) Before any model work the handler atomically reserves
 *   one call against the day/month counters and checks the monthly normalized
 *   token ceiling; over any cap the call fails with resource-exhausted and
 *   zero model calls are made.
 * - Normalized usage: users/{uid}/usage/{yyyy-MM} { normalizedTokensUsed },
 *   shared with generateCustomStyle and incremented (merge) after the flow —
 *   success or model-failure — by the summed normalized tokens of every attempt.
 */
import { FieldValue, getFirestore } from "firebase-admin/firestore";
import { HttpsError } from "firebase-functions/v2/https";
import { generationUsageDocPath } from "./customGenerationLimits";

export const MAX_STYLE_CALLS_PER_DAY = 300;
export const MAX_STYLE_CALLS_PER_MONTH = 5_000;
export const MAX_STYLE_NORMALIZED_TOKENS_PER_MONTH = 20_000_000;

export const STYLE_LIMIT_REACHED_MESSAGE = "Styling limit reached.";

export function styleLimitCollectionPath(uid: string): string {
  return `users/${uid}/styleTextLimits`;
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
  reserveStyleCall(uid: string, dayKey: string, monthKey: string): Promise<{
    dayUsed: number;
    monthUsed: number;
  }>;
  /** Add normalized tokens to the month usage doc (merge write). */
  addNormalizedTokens(uid: string, monthKey: string, tokens: number): Promise<void>;
};

function numericField(data: Record<string, unknown> | undefined, field: string): number {
  const val = data?.[field];
  return typeof val === "number" && Number.isFinite(val) ? val : 0;
}

export function adminStyleLimitStore(config?: StyleLimitConfig): StyleLimitStore {
  const maxPerDay = config?.maxPerDay ?? MAX_STYLE_CALLS_PER_DAY;
  const maxPerMonth = config?.maxPerMonth ?? MAX_STYLE_CALLS_PER_MONTH;
  const maxNormalizedTokensPerMonth =
    config?.maxNormalizedTokensPerMonth ?? MAX_STYLE_NORMALIZED_TOKENS_PER_MONTH;

  return {
    async reserveStyleCall(uid, dayKey, monthKey) {
      const db = getFirestore();
      const collection = styleLimitCollectionPath(uid);
      const dayRef = db.doc(`${collection}/${dayKey}`);
      const monthRef = db.doc(`${collection}/${monthKey}`);
      const usageRef = db.doc(generationUsageDocPath(uid, monthKey));
      return db.runTransaction(async (tx) => {
        const [daySnap, monthSnap, usageSnap] = await Promise.all([
          tx.get(dayRef),
          tx.get(monthRef),
          tx.get(usageRef),
        ]);
        const day = numericField(daySnap.data() as Record<string, unknown> | undefined, "count");
        const month = numericField(monthSnap.data() as Record<string, unknown> | undefined, "count");
        const monthTokens = numericField(
          usageSnap.data() as Record<string, unknown> | undefined,
          "normalizedTokensUsed",
        );
        if (
          day + 1 > maxPerDay ||
          month + 1 > maxPerMonth ||
          monthTokens >= maxNormalizedTokensPerMonth
        ) {
          throw new HttpsError("resource-exhausted", STYLE_LIMIT_REACHED_MESSAGE);
        }
        tx.set(dayRef, { count: day + 1 }, { merge: true });
        tx.set(monthRef, { count: month + 1 }, { merge: true });
        return { dayUsed: day + 1, monthUsed: month + 1 };
      });
    },
    async addNormalizedTokens(uid, monthKey, tokens) {
      await getFirestore()
        .doc(generationUsageDocPath(uid, monthKey))
        .set({ normalizedTokensUsed: FieldValue.increment(tokens) }, { merge: true });
    },
  };
}
