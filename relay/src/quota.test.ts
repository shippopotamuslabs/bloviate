import { test } from "node:test";
import assert from "node:assert/strict";
import {
  QuotaExceededError,
  reserveTranscriptionSlot,
  utcDateKeys,
  type QuotaFirestore,
} from "./quota";

/** In-memory QuotaFirestore: docs keyed by path, transactions staged. */
function fakeFirestore(seed: Record<string, Record<string, number>> = {}) {
  const docs = new Map(Object.entries(seed));
  const db: QuotaFirestore = {
    doc: (path: string) => ({ path }),
    runTransaction: async (fn) => {
      const staged = new Map<string, Record<string, number>>();
      const tx = {
        get: async (ref: { path: string }) => ({
          data: () => docs.get(ref.path) ?? staged.get(ref.path),
        }),
        set: (ref: { path: string }, data: Record<string, number>) => {
          staged.set(ref.path, data);
        },
      };
      const result = await fn(tx);
      for (const [path, data] of staged) {
        docs.set(path, data);
      }
      return result;
    },
  };
  return { db, docs };
}

const NOW = Date.UTC(2026, 11, 17, 12, 0, 0); // 2026-12-17T12:00:00Z

test("utcDateKeys formats UTC day and month", () => {
  assert.deepEqual(utcDateKeys(NOW), { dayKey: "2026-12-17", monthKey: "2026-12" });
});

test("reservation increments the shared day and month counters", async () => {
  const { db, docs } = fakeFirestore();
  await reserveTranscriptionSlot(db, "uid-1", NOW);
  await reserveTranscriptionSlot(db, "uid-1", NOW);
  assert.equal(docs.get("users/uid-1/transcriptionCalls/2026-12-17")?.count, 2);
  assert.equal(docs.get("users/uid-1/transcriptionCalls/2026-12")?.count, 2);
});

test("day cap rejects without writing", async () => {
  const { db, docs } = fakeFirestore({
    "users/uid-1/transcriptionCalls/2026-12-17": { count: 300 },
    "users/uid-1/transcriptionCalls/2026-12": { count: 300 },
  });
  await assert.rejects(
    () => reserveTranscriptionSlot(db, "uid-1", NOW),
    (err: unknown) => err instanceof QuotaExceededError && err.scope === "day",
  );
  assert.equal(docs.get("users/uid-1/transcriptionCalls/2026-12")?.count, 300);
});

test("month cap rejects with month scope", async () => {
  const { db } = fakeFirestore({
    "users/uid-1/transcriptionCalls/2026-12-17": { count: 3 },
    "users/uid-1/transcriptionCalls/2026-12": { count: 3000 },
  });
  await assert.rejects(
    () => reserveTranscriptionSlot(db, "uid-1", NOW),
    (err: unknown) => err instanceof QuotaExceededError && err.scope === "month",
  );
});
