/**
 * Server-side membership check. Cloud jobs admit only entitled users.
 *
 * Entitled if:
 * - `users/{uid}/entitlement/override` has `{ freeAccess: true }` (Admin / complimentary VIP), or
 * - `users/{uid}/entitlement/play` has `{ active: true }` and no expiry, or expiryTimeMillis > now.
 *
 * Clients cannot write these docs (Firestore rules write:false). ENC-149 owns the
 * Play-backed sync that writes `users/{uid}/entitlement/play`; this ticket implements
 * the port plus this Firestore-document check behind it.
 */
import { getFirestore } from "firebase-admin/firestore";
import { HttpsError } from "firebase-functions/v2/https";

export const OVERRIDE_ENTITLEMENT_DOC_ID = "override";
export const PLAY_ENTITLEMENT_DOC_ID = "play";
export const SUBSCRIPTION_REQUIRED_MESSAGE = "Bloviate styles subscription required.";

export type EntitlementDocSnapshot = {
  exists: boolean;
  data(): Record<string, unknown> | undefined;
};

export type EntitlementFirestore = {
  doc(path: string): {
    get(): Promise<EntitlementDocSnapshot>;
  };
};

export function entitlementDocPath(uid: string, docId: string): string {
  return `users/${uid}/entitlement/${docId}`;
}

export function deletedAccountDocPath(uid: string): string {
  return `deletedAccounts/${uid}`;
}

function defaultEntitlementFirestore(): EntitlementFirestore {
  return getFirestore();
}

let entitlementFirestoreGetter: () => EntitlementFirestore = defaultEntitlementFirestore;

/** Test-only: replace Admin Firestore used by entitlement reads. */
export function setEntitlementFirestoreGetter(getter: () => EntitlementFirestore): void {
  entitlementFirestoreGetter = getter;
}

export function resetEntitlementFirestoreGetter(): void {
  entitlementFirestoreGetter = defaultEntitlementFirestore;
}

export type EntitlementDocs = {
  override?: Record<string, unknown>;
  play?: Record<string, unknown>;
};

function isFiniteNumber(value: unknown): value is number {
  return typeof value === "number" && Number.isFinite(value);
}

/**
 * Pure membership decision from already-loaded entitlement docs.
 */
export function isEntitledFromDocs(docs: EntitlementDocs, nowMs: number): boolean {
  if (docs.override?.freeAccess === true) {
    return true;
  }
  const play = docs.play;
  if (!play || play.active !== true) {
    return false;
  }
  if (!Object.prototype.hasOwnProperty.call(play, "expiryTimeMillis") || play.expiryTimeMillis == null) {
    return true;
  }
  return isFiniteNumber(play.expiryTimeMillis) && play.expiryTimeMillis > nowMs;
}

export async function isAccountDeleted(
  uid: string,
  getFirestore?: () => EntitlementFirestore,
): Promise<boolean> {
  const db = (getFirestore ?? entitlementFirestoreGetter)();
  const tombstoneSnap = await db.doc(deletedAccountDocPath(uid)).get();
  return tombstoneSnap.exists;
}

export async function isUserEntitled(
  uid: string,
  nowMs?: number,
  getFirestore?: () => EntitlementFirestore,
): Promise<boolean> {
  const now = nowMs ?? Date.now();
  const db = (getFirestore ?? entitlementFirestoreGetter)();
  // BLO-178 tombstone: a deleted account is never entitled, even if a
  // delayed billing/backend write recreates its entitlement docs after
  // deletion. The tombstone lives outside users/{uid} so recursive
  // deletion of the user subtree cannot remove it.
  if (await isAccountDeleted(uid, () => db)) {
    return false;
  }
  const overrideSnap = await db.doc(entitlementDocPath(uid, OVERRIDE_ENTITLEMENT_DOC_ID)).get();
  const playSnap = await db.doc(entitlementDocPath(uid, PLAY_ENTITLEMENT_DOC_ID)).get();
  return isEntitledFromDocs(
    {
      override: overrideSnap.exists ? overrideSnap.data() : undefined,
      play: playSnap.exists ? playSnap.data() : undefined,
    },
    now,
  );
}

export async function assertUserEntitled(
  uid: string,
  nowMs?: number,
  getFirestore?: () => EntitlementFirestore,
): Promise<void> {
  if (!(await isUserEntitled(uid, nowMs, getFirestore))) {
    throw new HttpsError("permission-denied", SUBSCRIPTION_REQUIRED_MESSAGE);
  }
}
