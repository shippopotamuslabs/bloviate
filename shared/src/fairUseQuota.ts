/**
 * Shared fair-use quota core for Bloviate's server backends (BLO-235).
 *
 * This module is the single definition of the fair-use reservation:
 * the UTC date keys, the counter layout, the caps check and the
 * reservation transaction. It is consumed by BOTH deployable backends —
 * the Firebase functions broker (`functions/`, via the adapter in
 * `functions/src/style/fairUseLimits.ts`) and the Cloud Run ASR relay
 * (`relay/`, via `relay/src/quota.ts`) — because both write the same
 * Firestore counters and the budget must never drift between them.
 *
 * The module is dependency-free: Firestore is a narrow structural
 * interface (the shape both the admin SDK and the test fakes satisfy),
 * and an exceeded cap is reported as a scoped `QuotaExceededError`.
 * Each edge maps that outcome to its own surface — the broker to a
 * scope-less `resource-exhausted` HttpsError, the relay to its
 * quota-exceeded close — so the shared outcome has exactly one
 * definition while the client-visible errors stay where they were.
 *
 * Firestore layout (unchanged):
 * - Day/month counters: `<collectionPath(uid)>/{yyyy-MM-dd}` and
 *   `{yyyy-MM}` holding `{ count }` (plus a monotonic
 *   `reservedNormalizedTokens` on the month counter when a token
 *   ceiling is configured, so concurrent bursts cannot overshoot the
 *   monthly token budget).
 * - Monthly normalized usage: `users/{uid}/usage/{yyyy-MM}` holding
 *   `{ normalizedTokensUsed }`.
 */

export interface QuotaDocSnapshot {
  data: () => Record<string, unknown> | undefined;
}

/** A document reference, opaque beyond identity: created by doc(), consumed by the transaction. */
export interface QuotaDocRef {
  readonly path: string;
}

export interface QuotaTransaction<Ref extends QuotaDocRef = QuotaDocRef> {
  get: (ref: Ref) => Promise<QuotaDocSnapshot>;
  set: (ref: Ref, data: Record<string, number>, options?: { merge?: boolean }) => void;
}

export interface QuotaFirestore<Ref extends QuotaDocRef = QuotaDocRef> {
  doc: (path: string) => Ref;
  runTransaction: <T>(fn: (tx: QuotaTransaction<Ref>) => Promise<T>) => Promise<T>;
}

/** Which cap a rejected reservation hit. */
export type QuotaScope = "day" | "month" | "tokens";

export class QuotaExceededError extends Error {
  readonly scope: QuotaScope;
  constructor(scope: QuotaScope) {
    super(`fair-use quota exceeded (${scope})`);
    this.name = "QuotaExceededError";
    this.scope = scope;
  }
}

export type FairUseQuotaConfig = {
  collectionPath: (uid: string) => string;
  maxPerDay: number;
  maxPerMonth: number;
  tokenCeiling?: {
    maxNormalizedTokensPerMonth: number;
  };
};

/** UTC `yyyy-MM-dd` + `yyyy-MM` keys for an epoch-millis timestamp. */
export function utcDateKeys(nowEpochMillis: number): { dayKey: string; monthKey: string } {
  const iso = new Date(nowEpochMillis).toISOString();
  return { dayKey: iso.slice(0, 10), monthKey: iso.slice(0, 7) };
}

export function usageDocPath(uid: string, monthKey: string): string {
  return `users/${uid}/usage/${monthKey}`;
}

export function numericField(data: Record<string, unknown> | undefined, field: string): number {
  const value = data?.[field];
  return typeof value === "number" && Number.isFinite(value) ? value : 0;
}

/**
 * Atomically reserve one call slot against the UTC day and month
 * counters (and the optional monthly normalized-token ceiling).
 * Throws `QuotaExceededError` carrying the exceeded scope, without
 * writing, when any cap would be exceeded.
 */
export async function reserveFairUseSlotCore<Ref extends QuotaDocRef>(
  db: QuotaFirestore<Ref>,
  uid: string,
  dayKey: string,
  monthKey: string,
  config: FairUseQuotaConfig,
  reserveNormalizedTokens = 0,
): Promise<{ dayUsed: number; monthUsed: number }> {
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
    const day = numericField(daySnap.data(), "count");
    const monthData = monthSnap.data();
    const month = numericField(monthData, "count");

    if (day + 1 > config.maxPerDay) {
      throw new QuotaExceededError("day");
    }
    if (month + 1 > config.maxPerMonth) {
      throw new QuotaExceededError("month");
    }

    const monthUpdate: Record<string, number> = { count: month + 1 };
    if (config.tokenCeiling) {
      const reservedTokens = numericField(monthData, "reservedNormalizedTokens");
      const actualTokens = numericField(usageSnap?.data(), "normalizedTokensUsed");
      const effectiveTokens = Math.max(reservedTokens, actualTokens);
      if (
        effectiveTokens + reserveNormalizedTokens >
        config.tokenCeiling.maxNormalizedTokensPerMonth
      ) {
        throw new QuotaExceededError("tokens");
      }
      monthUpdate.reservedNormalizedTokens = effectiveTokens + reserveNormalizedTokens;
    }

    tx.set(dayRef, { count: day + 1 }, { merge: true });
    tx.set(monthRef, monthUpdate, { merge: true });
    return { dayUsed: day + 1, monthUsed: month + 1 };
  });
}
