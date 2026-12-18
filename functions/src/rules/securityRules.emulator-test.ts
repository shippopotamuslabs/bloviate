import { after, before, test } from "node:test";
import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import path from "node:path";
import {
  assertFails,
  initializeTestEnvironment,
  type RulesTestEnvironment,
} from "@firebase/rules-unit-testing";
import {
  collection,
  deleteDoc,
  doc,
  getDoc,
  getDocs,
  setDoc,
  updateDoc,
} from "firebase/firestore";
import {
  deleteObject,
  getBytes,
  getMetadata,
  ref,
  uploadString,
} from "firebase/storage";

const PROJECT_ID = "demo-bloviate-rules";
const UID = "user-rules-1";
const OTHER_UID = "user-rules-2";

const SEEDED_FIRESTORE_PATHS = [
  `users/${UID}/entitlement/override`,
  `users/${UID}/entitlement/play`,
  `users/${UID}/customStyles/custom-1`,
  `users/${UID}/customGenerationLimits/2026-12-05`,
  `users/${UID}/customGenerationLimits/2026-12`,
  `users/${UID}/styleTextLimits/2026-12-05`,
  `users/${UID}/styleTextLimits/2026-12`,
  `users/${UID}/reportLimits/2026-12-05`,
  `users/${UID}/reportLimits/2026-12`,
  `users/${UID}/usage/2026-12`,
  `deletedAccounts/${UID}`,
  "reports/report-1",
  "unmatchedCollection/arbitrary-doc",
  "unmatchedCollection/arbitrary-doc/sub/leaf",
] as const;

const SEEDED_COLLECTIONS = [
  `users/${UID}/entitlement`,
  `users/${UID}/customStyles`,
  `users/${UID}/customGenerationLimits`,
  `users/${UID}/styleTextLimits`,
  `users/${UID}/reportLimits`,
  `users/${UID}/usage`,
  "deletedAccounts",
  "reports",
  "unmatchedCollection",
] as const;

const STORAGE_PATHS = [
  `users/${UID}/file.txt`,
  "reports/report-1.txt",
  "unmatched/arbitrary.bin",
] as const;

function parseHostPort(envValue: string | undefined, fallbackHost: string, fallbackPort: number): {
  host: string;
  port: number;
} {
  if (!envValue) return { host: fallbackHost, port: fallbackPort };
  const idx = envValue.lastIndexOf(":");
  if (idx === -1) return { host: envValue, port: fallbackPort };
  const port = Number(envValue.slice(idx + 1));
  return {
    host: envValue.slice(0, idx) || fallbackHost,
    port: Number.isFinite(port) && port > 0 ? port : fallbackPort,
  };
}

let testEnv: RulesTestEnvironment;

/**
 * The repo root, found by climbing from the compiled test until the
 * rules files appear. The climb depth is not fixed: the functions
 * build's rootDir covers the repo root (shared server core, BLO-235),
 * so the compiled layout is lib/functions/src/rules, not lib/rules.
 */
function findRepoRoot(startDir: string): string {
  let dir = startDir;
  for (;;) {
    if (existsSync(path.join(dir, "firestore.rules"))) {
      return dir;
    }
    const parent = path.dirname(dir);
    if (parent === dir) {
      throw new Error(`firestore.rules not found above ${startDir}`);
    }
    dir = parent;
  }
}

before(async () => {
  const repoRoot = findRepoRoot(__dirname);
  const firestoreRules = readFileSync(path.join(repoRoot, "firestore.rules"), "utf8");
  const storageRules = readFileSync(path.join(repoRoot, "storage.rules"), "utf8");
  const firestoreHost = parseHostPort(process.env.FIRESTORE_EMULATOR_HOST, "127.0.0.1", 8080);
  const storageHost = parseHostPort(process.env.FIREBASE_STORAGE_EMULATOR_HOST, "127.0.0.1", 9199);

  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules: firestoreRules,
      host: firestoreHost.host,
      port: firestoreHost.port,
    },
    storage: {
      rules: storageRules,
      host: storageHost.host,
      port: storageHost.port,
    },
  });

  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    for (const docPath of SEEDED_FIRESTORE_PATHS) {
      await setDoc(doc(db, docPath), { seeded: true });
    }
    const storage = ctx.storage();
    for (const objectPath of STORAGE_PATHS) {
      await uploadString(ref(storage, objectPath), "seeded-content");
    }
  });
});

after(async () => {
  await testEnv?.cleanup();
});

function clientContexts() {
  return [
    { label: "unauthenticated", ctx: testEnv.unauthenticatedContext() },
    {
      label: "authenticated-owner",
      ctx: testEnv.authenticatedContext(UID, {
        firebase: { sign_in_provider: "google.com" },
      }),
    },
    {
      label: "authenticated-other",
      ctx: testEnv.authenticatedContext(OTHER_UID, {
        firebase: { sign_in_provider: "google.com" },
      }),
    },
  ];
}

async function expectDenied(description: string, promise: Promise<unknown>): Promise<void> {
  try {
    await assertFails(promise);
  } catch (err) {
    assert.fail(`${description}: ${err instanceof Error ? err.message : String(err)}`);
  }
}

test("BLO-215 Firestore: deny-all blocks unauthenticated and authenticated client reads and writes", async () => {
  for (const { label, ctx } of clientContexts()) {
    const db = ctx.firestore();
    for (const docPath of SEEDED_FIRESTORE_PATHS) {
      const refDoc = doc(db, docPath);
      await expectDenied(`${label} getDoc(${docPath})`, getDoc(refDoc));
      await expectDenied(`${label} setDoc(${docPath})`, setDoc(refDoc, { forged: true }));
      await expectDenied(`${label} updateDoc(${docPath})`, updateDoc(refDoc, { forged: true }));
      await expectDenied(`${label} deleteDoc(${docPath})`, deleteDoc(refDoc));
    }
    for (const colPath of SEEDED_COLLECTIONS) {
      await expectDenied(`${label} getDocs(${colPath})`, getDocs(collection(db, colPath)));
    }
  }
});

test("BLO-215 Storage: deny-all blocks unauthenticated and authenticated client reads and writes", async () => {
  for (const { label, ctx } of clientContexts()) {
    const storage = ctx.storage();
    for (const objectPath of STORAGE_PATHS) {
      const objRef = ref(storage, objectPath);
      await expectDenied(`${label} getBytes(${objectPath})`, getBytes(objRef));
      await expectDenied(`${label} getMetadata(${objectPath})`, getMetadata(objRef));
      await expectDenied(`${label} uploadString(${objectPath})`, uploadString(objRef, "forged"));
      await expectDenied(`${label} deleteObject(${objectPath})`, deleteObject(objRef));
    }
  }
});
