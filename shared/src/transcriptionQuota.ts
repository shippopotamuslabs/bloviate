/**
 * The cloud-transcription fair-use budget (BLO-235), defined once for
 * both backends that draw from it: the Firebase one-shot broker and
 * the Cloud Run streaming relay reserve against the same
 * `users/{uid}/transcriptionCalls` UTC day/month counters, so a user's
 * cloud transcription budget is one budget however the audio travels.
 */
import type { FairUseQuotaConfig } from "./fairUseQuota";

export const TRANSCRIPTION_MAX_PER_DAY = 300;
export const TRANSCRIPTION_MAX_PER_MONTH = 3000;

export function transcriptionCallsCollectionPath(uid: string): string {
  return `users/${uid}/transcriptionCalls`;
}

export const TRANSCRIPTION_QUOTA_CONFIG: FairUseQuotaConfig = {
  collectionPath: transcriptionCallsCollectionPath,
  maxPerDay: TRANSCRIPTION_MAX_PER_DAY,
  maxPerMonth: TRANSCRIPTION_MAX_PER_MONTH,
};
