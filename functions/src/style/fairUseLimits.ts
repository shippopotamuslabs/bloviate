/**
 * Shared fair-use quota counters and normalized usage accounting for LLM-backed
 * callables (`generateCustomStyle`, `styleText`).
 *
 * Firestore layout:
 * - Day/month counters: `<collectionPath(uid)>/{yyyy-MM-dd}` and `{yyyy-MM}` `{ count }`
 *   (plus optional monotonic `reservedNormalizedTokens` on the month counter when
 *   `tokenCeiling` is configured, so concurrent bursts cannot overshoot the monthly
 *   token budget).
 * - Monthly normalized usage: `users/{uid}/usage/{yyyy-MM}` `{ normalizedTokensUsed }`
 */
import { getFirestore } from "firebase-admin/firestore";
import { HttpsError } from "firebase-functions/v2/https";

export type FairUseCounterConfig = {
  collectionPath: (uid: string) => string;
  maxPerDay: number;
  maxPerMonth: number;
  limitMessage: string;
  tokenCeiling?: {
    maxNormalizedTokensPerMonth: number;
  };
};

const ACCOUNTING_MAX_ATTEMPTS = 3;

/** UTC `yyyy-MM-dd` + `yyyy-MM` keys for an epoch-millis timestamp. */
export function utcDateKeys(nowEpochMillis: number): { dayKey: string; monthKey: string } {
  const iso = new Date(nowEpochMillis).toISOString();
  return { dayKey: iso.slice(0, 10), monthKey: iso.slice(0, 7) };
}

export function usageDocPath(uid: string, monthKey: string): string {
  return `users/${uid}/usage/${monthKey}`;
}

function numericField(data: Record<string, unknown> | undefined, field: string): number {
  const value = data?.[field];
  return typeof value === "number" && Number.isFinite(value) ? value : 0;
}

/**
 * Atomically reserve one call slot against the UTC day and month counters (and
 * optional monthly normalized-token ceiling). Throws `resource-exhausted` when
 * any cap would be exceeded without writing.
 */
export async function reserveFairUseSlot(
  uid: string,
  dayKey: string,
  monthKey: string,
  config: FairUseCounterConfig,
  reserveNormalizedTokens = 0,
): Promise<{ dayUsed: number; monthUsed: number }> {
  const db = getFirestore();
  const collection = config.collectionPath(uid);
  const dayRef = db.doc(`${collection}/${dayKey}`);
  const monthRef = db.doc(`${collection}/${monthKey}`);
  const usageRef = config.tokenCeiling ? db.doc(usageDocPath(uid, monthKey)) : null;

  return db.runTransaction(async (tx) => {
    const [daySnap, monthSnap, usageSnap] = await Promise.all([
      tx.get(dayRef),
      tx.get(monthRef),
      usageRef ? tx.get(usageRef) : Promise.resolve(null),
    ]);
    const day = numericField(daySnap.data() as Record<string, unknown> | undefined, "count");
    const monthData = monthSnap.data() as Record<string, unknown> | undefined;
    const month = numericField(monthData, "count");

    if (day + 1 > config.maxPerDay || month + 1 > config.maxPerMonth) {
      throw new HttpsError("resource-exhausted", config.limitMessage);
    }

    const monthUpdate: Record<string, number> = { count: month + 1 };
    if (config.tokenCeiling) {
      const reservedTokens = numericField(monthData, "reservedNormalizedTokens");
      const actualTokens = numericField(
        usageSnap?.data() as Record<string, unknown> | undefined,
        "normalizedTokensUsed",
      );
      const effectiveTokens = Math.max(reservedTokens, actualTokens);
      if (
        effectiveTokens + reserveNormalizedTokens >
        config.tokenCeiling.maxNormalizedTokensPerMonth
      ) {
        throw new HttpsError("resource-exhausted", config.limitMessage);
      }
      monthUpdate.reservedNormalizedTokens = effectiveTokens + reserveNormalizedTokens;
    }

    tx.set(dayRef, { count: day + 1 }, { merge: true });
    tx.set(monthRef, monthUpdate, { merge: true });
    return { dayUsed: day + 1, monthUsed: month + 1 };
  });
}

/**
 * Transactionally increment `normalizedTokensUsed` on `users/{uid}/usage/{monthKey}`
 * with bounded retries so burst contention does not drop usage accounting.
 */
export async function addNormalizedTokensToUsage(
  uid: string,
  monthKey: string,
  tokens: number,
): Promise<void> {
  const db = getFirestore();
  const usageRef = db.doc(usageDocPath(uid, monthKey));
  let lastErr: unknown;
  for (let attempt = 0; attempt < ACCOUNTING_MAX_ATTEMPTS; attempt++) {
    try {
      await db.runTransaction(async (tx) => {
        const snap = await tx.get(usageRef);
        const current = numericField(
          snap.data() as Record<string, unknown> | undefined,
          "normalizedTokensUsed",
        );
        tx.set(usageRef, { normalizedTokensUsed: current + tokens }, { merge: true });
      });
      return;
    } catch (err) {
      lastErr = err;
    }
  }
  throw lastErr;
}
