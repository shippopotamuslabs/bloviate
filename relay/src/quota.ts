/**
 * Fair-use quota reservation for streaming sessions (BLO-235).
 *
 * The reservation core is shared with the one-shot broker:
 * `shared/src/fairUseQuota.ts` defines the date keys, the counter
 * layout and the reservation transaction exactly once, and
 * `shared/src/transcriptionQuota.ts` defines the transcription budget
 * (the `users/{uid}/transcriptionCalls` counters, 300/day and
 * 3,000/month) both backends reserve against — a user's cloud
 * transcription budget is one budget however the audio travels, and
 * the two services can no longer drift apart on it.
 *
 * This file is the relay's thin edge over that core: it derives the
 * UTC keys from the session start and lets the core's scoped
 * `QuotaExceededError` propagate to the session, which maps it to the
 * quota-exceeded close. The reservation still lands BEFORE any
 * provider work, so a rejected reservation costs nothing.
 */
import {
  reserveFairUseSlotCore,
  utcDateKeys,
  type QuotaDocRef,
  type QuotaFirestore,
} from "../../shared/src/fairUseQuota";
import { TRANSCRIPTION_QUOTA_CONFIG } from "../../shared/src/transcriptionQuota";

export {
  QuotaExceededError,
  utcDateKeys,
  type QuotaDocRef,
  type QuotaDocSnapshot,
  type QuotaFirestore,
  type QuotaTransaction,
} from "../../shared/src/fairUseQuota";
export {
  TRANSCRIPTION_MAX_PER_DAY,
  TRANSCRIPTION_MAX_PER_MONTH,
} from "../../shared/src/transcriptionQuota";

/**
 * Atomically reserve one transcription slot for a streaming session.
 * Throws the shared `QuotaExceededError` (scope "day" | "month")
 * without writing when either cap would be exceeded.
 */
export async function reserveTranscriptionSlot<Ref extends QuotaDocRef>(
  db: QuotaFirestore<Ref>,
  uid: string,
  nowEpochMillis: number,
): Promise<void> {
  const { dayKey, monthKey } = utcDateKeys(nowEpochMillis);
  await reserveFairUseSlotCore(db, uid, dayKey, monthKey, TRANSCRIPTION_QUOTA_CONFIG);
}
