/**
 * Shared fair-use quota counters and normalized usage accounting for LLM-backed
 * callables (`generateCustomStyle`, `styleText`).
 *
 * Firestore layout:
 * - Day/month counters: `<collectionPath(uid)>/{yyyy-MM-dd}` and `{yyyy-MM}` `{ count }`
 * - Monthly normalized usage: `users/{uid}/usage/{yyyy-MM}` `{ normalizedTokensUsed }`
 */
import { FieldValue, getFirestore } from "firebase-admin/firestore";
import { HttpsError } from "firebase-functions/v2/https";

export type FairUseCounterConfig = {
  collectionPath: (uid: string) => string;
  maxPerDay: number;
  maxPerMonth: number;
  limitMessage: string;
};

/** UTC `yyyy-MM-dd` + `yyyy-MM` keys for an epoch-millis timestamp. */
export function utcDateKeys(nowEpochMillis: number): { dayKey: string; monthKey: string } {
  const iso = new Date(nowEpochMillis).toISOString();
  return { dayKey: iso.slice(0, 10), monthKey: iso.slice(0, 7) };
}

export function usageDocPath(uid: string, monthKey: string): string {
  return `users/${uid}/usage/${monthKey}`;
}

function countOf(data: Record<string, unknown> | undefined): number {
  return typeof data?.count === "number" && Number.isFinite(data.count) ? data.count : 0;
}

/**
 * Atomically reserve one call slot against both the UTC day and month counters.
 * Throws `resource-exhausted` when either cap would be exceeded without writing.
 */
export async function reserveFairUseSlot(
  uid: string,
  dayKey: string,
  monthKey: string,
  config: FairUseCounterConfig,
): Promise<{ dayUsed: number; monthUsed: number }> {
  const db = getFirestore();
  const collection = config.collectionPath(uid);
  const dayRef = db.doc(`${collection}/${dayKey}`);
  const monthRef = db.doc(`${collection}/${monthKey}`);
  return db.runTransaction(async (tx) => {
    const [daySnap, monthSnap] = await Promise.all([tx.get(dayRef), tx.get(monthRef)]);
    const day = countOf(daySnap.data() as Record<string, unknown> | undefined);
    const month = countOf(monthSnap.data() as Record<string, unknown> | undefined);
    if (day + 1 > config.maxPerDay || month + 1 > config.maxPerMonth) {
      throw new HttpsError("resource-exhausted", config.limitMessage);
    }
    tx.set(dayRef, { count: day + 1 }, { merge: true });
    tx.set(monthRef, { count: month + 1 }, { merge: true });
    return { dayUsed: day + 1, monthUsed: month + 1 };
  });
}

/** Increment normalized token usage on `users/{uid}/usage/{monthKey}` (merge write). */
export async function addNormalizedTokensToUsage(
  uid: string,
  monthKey: string,
  tokens: number,
): Promise<void> {
  await getFirestore()
    .doc(usageDocPath(uid, monthKey))
    .set({ normalizedTokensUsed: FieldValue.increment(tokens) }, { merge: true });
}
