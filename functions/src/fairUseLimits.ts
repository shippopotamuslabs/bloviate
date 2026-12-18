/**
 * Fair-use quota surface for the Firebase functions codebase.
 *
 * The reservation core — date keys, counter layout, caps check and the
 * reservation transaction — lives in the shared server module
 * (`shared/src/fairUseQuota.ts`), consumed by both this codebase and
 * the Cloud Run ASR relay so the counters they share can never drift
 * (BLO-235). This file is the functions edge over that core: it binds
 * the core to the admin Firestore and maps the core's scoped
 * `QuotaExceededError` to the scope-less `resource-exhausted`
 * HttpsError the callables have always thrown, with each caller's own
 * limit message. Normalized-token accounting stays here: only the
 * style family uses it.
 *
 * Firestore layout:
 * - Day/month counters: `<collectionPath(uid)>/{yyyy-MM-dd}` and `{yyyy-MM}` `{ count }`
 *   (plus optional monotonic `reservedNormalizedTokens` on the month counter when
 *   `tokenCeiling` is configured, so concurrent bursts cannot overshoot the monthly
 *   token budget).
 * - Monthly normalized usage: `users/{uid}/usage/{yyyy-MM}` `{ normalizedTokensUsed }`
 */
import { getFirestore, type DocumentReference } from "firebase-admin/firestore";
import { HttpsError } from "firebase-functions/v2/https";
import {
  QuotaExceededError,
  numericField,
  reserveFairUseSlotCore,
  usageDocPath,
  utcDateKeys,
  type QuotaFirestore,
} from "../../../shared/src/fairUseQuota";

export { usageDocPath, utcDateKeys };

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

/** The admin Firestore behind the shared core's structural surface. */
function adminQuotaFirestore(): QuotaFirestore<DocumentReference> {
  const db = getFirestore();
  return {
    doc: (path) => db.doc(path),
    runTransaction: (fn) =>
      db.runTransaction(async (tx) =>
        fn({
          get: async (ref) => {
            const snap = await tx.get(ref);
            return {
              data: () => snap.data() as Record<string, unknown> | undefined,
            };
          },
          set: (ref, data, options) => {
            tx.set(ref, data, { merge: options?.merge ?? false });
          },
        }),
      ),
  };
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
  try {
    return await reserveFairUseSlotCore(
      adminQuotaFirestore(),
      uid,
      dayKey,
      monthKey,
      config,
      reserveNormalizedTokens,
    );
  } catch (err) {
    if (err instanceof QuotaExceededError) {
      throw new HttpsError("resource-exhausted", config.limitMessage);
    }
    throw err;
  }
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
