/**
 * Fair-use quota reservation for streaming sessions (BLO-235).
 *
 * Same posture as the one-shot broker (functions/src/transcription):
 * one slot per session against `users/{uid}/transcriptionCalls` UTC
 * day/month counters, capped at 300/day and 3,000/month, reserved
 * BEFORE any provider work so a rejected reservation costs nothing.
 * The counters are shared with the broker on purpose: a user's cloud
 * transcription budget is one budget however the audio travels.
 *
 * The Firestore surface is a narrow structural interface so the
 * reservation logic is unit-testable without an emulator; the shape
 * mirrors `reserveFairUseSlot` in functions/src/style/fairUseLimits.ts.
 */

export const TRANSCRIPTION_MAX_PER_DAY = 300;
export const TRANSCRIPTION_MAX_PER_MONTH = 3000;

export class QuotaExceededError extends Error {
  readonly scope: "day" | "month";
  constructor(scope: "day" | "month") {
    super(`transcription quota exceeded (${scope})`);
    this.name = "QuotaExceededError";
    this.scope = scope;
  }
}

export interface QuotaDocSnapshot {
  data: () => Record<string, unknown> | undefined;
}

/** A document reference, opaque beyond identity: created by doc(), consumed by the transaction. */
export interface QuotaDocRef {
  readonly path: string;
}

export interface QuotaTransaction<Ref extends QuotaDocRef = QuotaDocRef> {
  get: (ref: Ref) => Promise<QuotaDocSnapshot>;
  set: (ref: Ref, data: Record<string, number>) => void;
}

export interface QuotaFirestore<Ref extends QuotaDocRef = QuotaDocRef> {
  doc: (path: string) => Ref;
  runTransaction: <T>(fn: (tx: QuotaTransaction<Ref>) => Promise<T>) => Promise<T>;
}

/** UTC `yyyy-MM-dd` + `yyyy-MM` keys for an epoch-millis timestamp. */
export function utcDateKeys(nowEpochMillis: number): { dayKey: string; monthKey: string } {
  const iso = new Date(nowEpochMillis).toISOString();
  return { dayKey: iso.slice(0, 10), monthKey: iso.slice(0, 7) };
}

function numericField(data: Record<string, unknown> | undefined, field: string): number {
  const value = data?.[field];
  return typeof value === "number" && Number.isFinite(value) ? value : 0;
}

/**
 * Atomically reserve one transcription slot. Throws QuotaExceededError
 * without writing when either cap would be exceeded. Generic over the
 * caller's real document-reference type (the admin SDK's
 * DocumentReference in production, the fake's in tests), so the wiring
 * boundary is type-checked end to end.
 */
export async function reserveTranscriptionSlot<Ref extends QuotaDocRef>(
  db: QuotaFirestore<Ref>,
  uid: string,
  nowEpochMillis: number,
): Promise<void> {
  const { dayKey, monthKey } = utcDateKeys(nowEpochMillis);
  const collection = `users/${uid}/transcriptionCalls`;
  const dayRef = db.doc(`${collection}/${dayKey}`);
  const monthRef = db.doc(`${collection}/${monthKey}`);
  await db.runTransaction(async (tx) => {
    const [daySnap, monthSnap] = await Promise.all([tx.get(dayRef), tx.get(monthRef)]);
    const day = numericField(daySnap.data(), "count");
    const month = numericField(monthSnap.data(), "count");
    if (day + 1 > TRANSCRIPTION_MAX_PER_DAY) {
      throw new QuotaExceededError("day");
    }
    if (month + 1 > TRANSCRIPTION_MAX_PER_MONTH) {
      throw new QuotaExceededError("month");
    }
    tx.set(dayRef, { count: day + 1 });
    tx.set(monthRef, { count: month + 1 });
  });
}
