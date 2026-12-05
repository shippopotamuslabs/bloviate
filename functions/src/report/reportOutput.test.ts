import { createHash } from "node:crypto";
import { test } from "node:test";
import assert from "node:assert/strict";
import { HttpsError } from "firebase-functions/v2/https";
import {
  createSubmitOutputReportHandler,
  reportDocumentId,
  type OutputReportRecord,
  type ReportStore,
} from "./reportOutput";
import {
  MAX_REPORTS_PER_DAY,
  MAX_REPORTS_PER_MONTH,
} from "./reportLimits";

const UID = "user-report-1";
const GOOGLE_AUTH = { uid: UID, signInProvider: "google.com" };
const REPORT_ID = "123e4567-e89b-42d3-a456-426614174000";

function validData(overrides: Record<string, unknown> = {}) {
  return {
    clientReportId: REPORT_ID,
    styledOutput: "Some styled text.",
    sourceTranscript: "some styled text",
    reason: "offensive",
    styleId: "professional",
    provider: "deepinfra/fp8",
    model: "deepseek/deepseek-v4.1-flash-1017",
    appVersion: "1.0 (42)",
    ...overrides,
  };
}

function fakeStore(opts?: {
  maxPerDay?: number;
  maxPerMonth?: number;
  initialDayCount?: number;
  initialMonthCount?: number;
  tombstonedUids?: Set<string>;
}) {
  const docs = new Map<string, OutputReportRecord>();
  const dayCounts = new Map<string, number>();
  const monthCounts = new Map<string, number>();
  let createAttempts = 0;
  const maxPerDay = opts?.maxPerDay ?? MAX_REPORTS_PER_DAY;
  const maxPerMonth = opts?.maxPerMonth ?? MAX_REPORTS_PER_MONTH;

  const store: ReportStore = {
    async createIfAbsent(reportId, record, quota) {
      createAttempts++;
      if (opts?.tombstonedUids?.has(record.reporterUid)) {
        throw new HttpsError("permission-denied", "Account has been deleted.");
      }
      if (docs.has(reportId)) return false;
      const dKey = `${record.reporterUid}:${quota.dayKey}`;
      const mKey = `${record.reporterUid}:${quota.monthKey}`;
      const day = dayCounts.get(dKey) ?? opts?.initialDayCount ?? 0;
      const month = monthCounts.get(mKey) ?? opts?.initialMonthCount ?? 0;
      if (day + 1 > maxPerDay || month + 1 > maxPerMonth) {
        throw new HttpsError("resource-exhausted", "Output report limit reached.");
      }
      dayCounts.set(dKey, day + 1);
      monthCounts.set(mKey, month + 1);
      docs.set(reportId, record);
      return true;
    },
  };
  return { store, docs, dayCounts, monthCounts, getCreateAttempts: () => createAttempts };
}

function handler(
  store: ReportStore,
  logs: Array<Record<string, unknown>> = [],
  opts?: {
    isAccountDeleted?: (uid: string) => Promise<boolean>;
    now?: () => number;
  },
) {
  return createSubmitOutputReportHandler({
    store,
    isAccountDeleted: opts?.isAccountDeleted ?? (async () => false),
    log: (record) => logs.push(record),
    now: opts?.now ?? (() => Date.parse("2026-12-05T12:00:00.000Z")),
  });
}

test("BLO-148: a valid report is stored with identity bound from the token", async () => {
  const { store, docs } = fakeStore();
  const res = await handler(store)({ auth: GOOGLE_AUTH, data: validData() });
  assert.equal(res.duplicate, false);
  assert.equal(res.reportId, reportDocumentId(UID, REPORT_ID));
  const doc = docs.get(res.reportId);
  assert.equal(doc?.reporterUid, UID);
  assert.equal(doc?.styledOutput, "Some styled text.");
  assert.equal(doc?.sourceTranscript, "some styled text");
  assert.equal(doc?.reason, "offensive");
  assert.equal(doc?.styleId, "professional");
  assert.equal(doc?.provider, "deepinfra/fp8");
  assert.equal(doc?.model, "deepseek/deepseek-v4.1-flash-1017");
  assert.equal(doc?.appVersion, "1.0 (42)");
  assert.equal(doc?.status, "new");
});

test("BLO-148: a retry with the same clientReportId is a duplicate, not a second doc", async () => {
  const { store, docs } = fakeStore();
  const h = handler(store);
  const first = await h({ auth: GOOGLE_AUTH, data: validData() });
  const second = await h({ auth: GOOGLE_AUTH, data: validData() });
  assert.equal(first.reportId, second.reportId);
  assert.equal(second.duplicate, true);
  assert.equal(docs.size, 1);
});

test("BLO-148: the same clientReportId from another user is a different doc", async () => {
  const { store, docs } = fakeStore();
  const h = handler(store);
  await h({ auth: GOOGLE_AUTH, data: validData() });
  const other = await h({
    auth: { uid: "user-report-2", signInProvider: "google.com" },
    data: validData(),
  });
  assert.equal(other.duplicate, false);
  assert.equal(docs.size, 2);
});

test("BLO-148: unauthenticated and non-Google callers are rejected", async () => {
  const { store, docs } = fakeStore();
  const h = handler(store);
  await assert.rejects(h({ auth: null, data: validData() }), (err: unknown) => {
    assert.ok(err instanceof HttpsError);
    assert.equal(err.code, "unauthenticated");
    return true;
  });
  await assert.rejects(
    h({ auth: { uid: UID, signInProvider: "anonymous" }, data: validData() }),
    (err: unknown) => {
      assert.ok(err instanceof HttpsError);
      assert.equal(err.code, "permission-denied");
      return true;
    },
  );
  assert.equal(docs.size, 0);
});

test("BLO-148: invalid payloads are rejected and store nothing", async () => {
  const { store, docs } = fakeStore();
  const h = handler(store);
  const badPayloads: Array<Record<string, unknown>> = [
    validData({ reason: "rude" }),
    validData({ clientReportId: "not-a-uuid" }),
    validData({ styledOutput: "" }),
    validData({ styledOutput: "x".repeat(20_001) }),
    validData({ sourceTranscript: 42 }),
    validData({ styleId: "nonsense-style" }),
    validData({ provider: "p".repeat(129) }),
    validData({ appVersion: "" }),
    validData({ uid: "spoofed-uid" }),
    validData({ extra: "field" }),
  ];
  for (const data of badPayloads) {
    await assert.rejects(h({ auth: GOOGLE_AUTH, data }), (err: unknown) => {
      assert.ok(err instanceof HttpsError);
      assert.equal(err.code, "invalid-argument");
      return true;
    });
  }
  assert.equal(docs.size, 0);
});

test("BLO-148: null provider/model are accepted (provenance can be unavailable)", async () => {
  const { store, docs } = fakeStore();
  const res = await handler(store)({
    auth: GOOGLE_AUTH,
    data: validData({ provider: null, model: null }),
  });
  const doc = docs.get(res.reportId);
  assert.equal(doc?.provider, null);
  assert.equal(doc?.model, null);
});

test("BLO-148: logs never carry report content", async () => {
  const { store } = fakeStore();
  const logs: Array<Record<string, unknown>> = [];
  await handler(store, logs)({ auth: GOOGLE_AUTH, data: validData() });
  const serialized = JSON.stringify(logs);
  assert.ok(!serialized.includes("Some styled text."));
  assert.ok(!serialized.includes("some styled text"));
  assert.ok(serialized.includes('"reason":"offensive"'));
});

function uuidForIndex(i: number): string {
  const hex = createHash("sha256").update(`report-${i}`).digest("hex");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-4${hex.slice(13, 16)}-a${hex.slice(17, 20)}-${hex.slice(20, 32)}`;
}

test("BLO-217: burst of reports with fresh clientReportIds stops at daily and monthly quotas", async () => {
  const { store, docs } = fakeStore();
  const h = handler(store);
  for (let i = 0; i < MAX_REPORTS_PER_DAY; i++) {
    const res = await h({
      auth: GOOGLE_AUTH,
      data: validData({ clientReportId: uuidForIndex(i) }),
    });
    assert.equal(res.duplicate, false);
  }
  assert.equal(docs.size, MAX_REPORTS_PER_DAY);

  await assert.rejects(
    () =>
      h({
        auth: GOOGLE_AUTH,
        data: validData({ clientReportId: uuidForIndex(999) }),
      }),
    (err: unknown) => {
      assert.ok(err instanceof HttpsError);
      assert.equal(err.code, "resource-exhausted");
      return true;
    },
  );
  assert.equal(docs.size, MAX_REPORTS_PER_DAY);

  // Monthly cap also enforces across distinct days.
  const monthly = fakeStore({ initialMonthCount: MAX_REPORTS_PER_MONTH });
  await assert.rejects(
    () =>
      handler(monthly.store)({
        auth: GOOGLE_AUTH,
        data: validData({ clientReportId: uuidForIndex(1000) }),
      }),
    (err: unknown) => {
      assert.ok(err instanceof HttpsError);
      assert.equal(err.code, "resource-exhausted");
      return true;
    },
  );
  assert.equal(monthly.docs.size, 0);
});

test("BLO-217: retry of same clientReportId yields one doc and succeeds even at quota cap", async () => {
  const { store, docs } = fakeStore({ maxPerDay: 1 });
  const h = handler(store);
  const first = await h({ auth: GOOGLE_AUTH, data: validData() });
  const second = await h({ auth: GOOGLE_AUTH, data: validData() });
  assert.equal(first.duplicate, false);
  assert.equal(second.duplicate, true);
  assert.equal(first.reportId, second.reportId);
  assert.equal(docs.size, 1);
});

test("BLO-217: tombstoned uid is rejected with zero store writes", async () => {
  const { store, docs, getCreateAttempts } = fakeStore();
  const h = handler(store, [], {
    isAccountDeleted: async (uid) => uid === UID,
  });
  await assert.rejects(
    () => h({ auth: GOOGLE_AUTH, data: validData() }),
    (err: unknown) => {
      assert.ok(err instanceof HttpsError);
      assert.equal(err.code, "permission-denied");
      return true;
    },
  );
  assert.equal(getCreateAttempts(), 0);
  assert.equal(docs.size, 0);
});

test("BLO-217: free non-entitled Google user can still file a report", async () => {
  const { store, docs } = fakeStore();
  // Handler performs no entitlement lookup; free Google users retain Play-compliance reporting.
  const res = await handler(store)({ auth: GOOGLE_AUTH, data: validData() });
  assert.equal(res.duplicate, false);
  assert.equal(docs.size, 1);
});

test("BLO-217: over-length and slash styleIds are rejected via bounded isCustomStyleId", async () => {
  const { store, docs, getCreateAttempts } = fakeStore();
  const h = handler(store);
  for (const badStyleId of [
    "custom-" + "a".repeat(122),
    "custom-" + "a".repeat(2_000_000),
    "custom-a/b",
  ]) {
    await assert.rejects(
      () => h({ auth: GOOGLE_AUTH, data: validData({ styleId: badStyleId }) }),
      (err: unknown) => {
        assert.ok(err instanceof HttpsError);
        assert.equal(err.code, "invalid-argument");
        return true;
      },
      badStyleId.slice(0, 32),
    );
  }
  assert.equal(getCreateAttempts(), 0);
  assert.equal(docs.size, 0);
});
