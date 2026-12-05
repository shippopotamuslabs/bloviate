/**
 * Output-report flood caps + limits layout (BLO-217), mirroring
 * customGenerationLimits.ts.
 *
 * Firestore layout:
 * - Day/month report counters:
 *   users/{uid}/reportLimits/{yyyy-MM-dd} { count }
 *   users/{uid}/reportLimits/{yyyy-MM}    { count }
 *   (UTC date keys.) Atomically checked and incremented inside the same
 *   Firestore transaction that creates reports/{reportId}. Duplicate retries
 *   (same clientReportId) return duplicate without consuming quota.
 */
export const MAX_REPORTS_PER_DAY = 10;
export const MAX_REPORTS_PER_MONTH = 50;

export const REPORT_LIMIT_REACHED_MESSAGE = "Output report limit reached.";
export const ACCOUNT_DELETED_MESSAGE = "Account has been deleted.";

export function reportLimitCollectionPath(uid: string): string {
  return `users/${uid}/reportLimits`;
}

export type ReportLimitConfig = {
  maxPerDay?: number;
  maxPerMonth?: number;
};
