import { after, before, test } from "node:test";
import assert from "node:assert/strict";
import { deleteApp, getApps, initializeApp, type App } from "firebase-admin/app";
import { getFirestore } from "firebase-admin/firestore";
import { HttpsError } from "firebase-functions/v2/https";
import {
  adminGenerationLimitStore,
  generationUsageDocPath,
} from "./customGenerationLimits";
import { adminStyleLimitStore, styleLimitCollectionPath } from "./styleLimits";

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

test("BLO-216 emulator: concurrent burst settles exactly at day quota via Firestore transaction", async () => {
  const uid = "blo-216-burst-user";
  const dayKey = "2026-12-05";
  const monthKey = "2026-12";
  const store = adminStyleLimitStore({
    maxPerDay: 5,
    maxPerMonth: 100,
    maxNormalizedTokensPerMonth: 20_000_000,
  });

  const results = await Promise.allSettled(
    Array.from({ length: 15 }, () => store.reserveStyleCall(uid, dayKey, monthKey)),
  );
  const ok = results.filter((r) => r.status === "fulfilled");
  const rejected = results.filter((r) => r.status === "rejected");
  assert.equal(ok.length, 5);
  assert.equal(rejected.length, 10);
  for (const r of rejected) {
    const err = (r as PromiseRejectedResult).reason;
    assert.ok(err instanceof HttpsError);
    assert.equal(err.code, "resource-exhausted");
  }

  const db = getFirestore(app);
  const daySnap = await db.doc(`${styleLimitCollectionPath(uid)}/${dayKey}`).get();
  const monthSnap = await db.doc(`${styleLimitCollectionPath(uid)}/${monthKey}`).get();
  assert.equal(daySnap.data()?.count, 5);
  assert.equal(monthSnap.data()?.count, 5);
});

test("BLO-216 emulator: concurrent burst cannot overshoot monthly normalized-token ceiling", async () => {
  const uid = "blo-216-token-burst-user";
  const dayKey = "2026-12-05";
  const monthKey = "2026-12";
  const store = adminStyleLimitStore({
    maxPerDay: 100,
    maxPerMonth: 100,
    maxNormalizedTokensPerMonth: 100_000,
  });

  const results = await Promise.allSettled(
    Array.from({ length: 10 }, () => store.reserveStyleCall(uid, dayKey, monthKey, 40_000)),
  );
  const ok = results.filter((r) => r.status === "fulfilled");
  const rejected = results.filter((r) => r.status === "rejected");
  assert.equal(ok.length, 2);
  assert.equal(rejected.length, 8);
  for (const r of rejected) {
    const err = (r as PromiseRejectedResult).reason;
    assert.ok(err instanceof HttpsError);
    assert.equal(err.code, "resource-exhausted");
  }

  const monthSnap = await getFirestore(app)
    .doc(`${styleLimitCollectionPath(uid)}/${monthKey}`)
    .get();
  assert.equal(monthSnap.data()?.reservedNormalizedTokens, 80_000);
});

test("BLO-216 emulator: addNormalizedTokens shares users/{uid}/usage/{monthKey} with generateCustomStyle", async () => {
  const uid = "blo-216-usage-user";
  const monthKey = "2026-12";
  const styleLimits = adminStyleLimitStore({
    maxPerDay: 100,
    maxPerMonth: 2,
  });
  const genLimits = adminGenerationLimitStore();

  await styleLimits.reserveStyleCall(uid, "2026-12-05", monthKey);
  await styleLimits.reserveStyleCall(uid, "2026-12-06", monthKey);
  await assert.rejects(
    () => styleLimits.reserveStyleCall(uid, "2026-12-07", monthKey),
    (err: unknown) => {
      assert.ok(err instanceof HttpsError);
      assert.equal(err.code, "resource-exhausted");
      return true;
    },
  );

  await styleLimits.addNormalizedTokens(uid, monthKey, 600);
  await genLimits.addNormalizedTokens(uid, monthKey, 400);

  const usageSnap = await getFirestore(app)
    .doc(generationUsageDocPath(uid, monthKey))
    .get();
  assert.equal(usageSnap.data()?.normalizedTokensUsed, 1_000);
});
