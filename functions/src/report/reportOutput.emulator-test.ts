import { after, before, test } from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { deleteApp, getApps, initializeApp, type App } from "firebase-admin/app";
import { getFirestore } from "firebase-admin/firestore";
import { HttpsError } from "firebase-functions/v2/https";
import { deletedAccountDocPath, isAccountDeleted } from "../entitlement/assertEntitled";
import { reportLimitCollectionPath } from "./reportLimits";
import {
  adminReportStore,
  createSubmitOutputReportHandler,
  reportDocumentId,
  type OutputReportRecord,
} from "./reportOutput";

const PROJECT_ID = "demo-bloviate-rules";
let app: App;

before(() => {
  if (!process.env.FIRESTORE_EMULATOR_HOST) {
    process.env.FIRESTORE_EMULATOR_HOST = "127.0.0.1:8080";
  }
  app =
    getApps().length > 0
      ? getApps()[0]
      : initializeApp({ projectId: PROJECT_ID });
});

after(async () => {
  await getFirestore(app).terminate();
  await deleteApp(app);
});

function uuidFor(seed: string): string {
  const hex = createHash("sha256").update(seed).digest("hex");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-4${hex.slice(13, 16)}-a${hex.slice(17, 20)}-${hex.slice(20, 32)}`;
}

function makeRecord(uid: string, clientReportId: string): OutputReportRecord {
  return {
    reporterUid: uid,
    styledOutput: "Styled output.",
    sourceTranscript: "source transcript",
    reason: "offensive",
    styleId: "professional",
    provider: "deepinfra/fp8",
    model: "deepseek/deepseek-v4.1-flash-1017",
    appVersion: "1.0 (42)",
    clientReportId,
    status: "new",
  };
}

test("BLO-217 emulator: concurrent burst stops at quota, idempotent retry succeeds at cap", async () => {
  const uid = "blo-217-burst-user";
  const quota = { dayKey: "2026-12-05", monthKey: "2026-12" };
  const store = adminReportStore({ maxPerDay: 5, maxPerMonth: 50 });

  const ids = Array.from({ length: 12 }, (_, i) => uuidFor(`burst-${i}`));
  const settled = await Promise.allSettled(
    ids.map((id) => store.createIfAbsent(reportDocumentId(uid, id), makeRecord(uid, id), quota)),
  );
  const created = settled.filter((s) => s.status === "fulfilled" && s.value === true);
  const rejected = settled.filter((s) => s.status === "rejected");
  assert.equal(created.length, 5);
  assert.equal(rejected.length, 7);
  for (const r of rejected) {
    const err = (r as PromiseRejectedResult).reason;
    assert.ok(err instanceof HttpsError);
    assert.equal(err.code, "resource-exhausted");
  }

  const db = getFirestore(app);
  const reportsSnap = await db.collection("reports").where("reporterUid", "==", uid).get();
  assert.equal(reportsSnap.size, 5);

  const daySnap = await db.doc(`${reportLimitCollectionPath(uid)}/${quota.dayKey}`).get();
  const monthSnap = await db.doc(`${reportLimitCollectionPath(uid)}/${quota.monthKey}`).get();
  assert.equal(daySnap.data()?.count, 5);
  assert.equal(monthSnap.data()?.count, 5);

  // Retrying one of the created reports while at cap returns false (duplicate) without error or extra doc.
  const firstCreatedDoc = reportsSnap.docs[0].data() as OutputReportRecord;
  const duplicateResult = await store.createIfAbsent(
    reportDocumentId(uid, firstCreatedDoc.clientReportId),
    makeRecord(uid, firstCreatedDoc.clientReportId),
    quota,
  );
  assert.equal(duplicateResult, false);
  const reportsAfterRetry = await db.collection("reports").where("reporterUid", "==", uid).get();
  assert.equal(reportsAfterRetry.size, 5);
});

test("BLO-217 emulator: tombstoned uid rejected and free user succeeds", async () => {
  const db = getFirestore(app);
  const tombUid = "blo-217-deleted-user";
  await db.doc(deletedAccountDocPath(tombUid)).set({ source: "in-app" });

  const h = createSubmitOutputReportHandler({
    store: adminReportStore(),
    isAccountDeleted: (uid) => isAccountDeleted(uid, () => db),
    log: () => {},
    now: () => Date.parse("2026-12-05T12:00:00.000Z"),
  });

  await assert.rejects(
    () =>
      h({
        auth: { uid: tombUid, signInProvider: "google.com" },
        data: {
          clientReportId: uuidFor("tomb-1"),
          styledOutput: "Styled.",
          sourceTranscript: "source",
          reason: "offensive",
          styleId: "professional",
          provider: null,
          model: null,
          appVersion: "1.0 (42)",
        },
      }),
    (err: unknown) => {
      assert.ok(err instanceof HttpsError);
      assert.equal(err.code, "permission-denied");
      return true;
    },
  );
  const tombReports = await db.collection("reports").where("reporterUid", "==", tombUid).get();
  assert.equal(tombReports.size, 0);

  // Free non-entitled user (no users/{uid}/entitlement/* docs) succeeds.
  const freeUid = "blo-217-free-user";
  const freeId = uuidFor("free-1");
  const freeRes = await h({
    auth: { uid: freeUid, signInProvider: "google.com" },
    data: {
      clientReportId: freeId,
      styledOutput: "Styled.",
      sourceTranscript: "source",
      reason: "other",
      styleId: "custom-user-style",
      provider: null,
      model: null,
      appVersion: "1.0 (42)",
    },
  });
  assert.equal(freeRes.duplicate, false);
  const freeDoc = await db.doc(`reports/${freeRes.reportId}`).get();
  assert.equal(freeDoc.exists, true);
  assert.equal(freeDoc.data()?.reporterUid, freeUid);
});
