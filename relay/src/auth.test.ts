import { test } from "node:test";
import assert from "node:assert/strict";
import { AuthError, bearerToken, createFirebaseAuthVerifier } from "./auth";

const okAuth = {
  verifyIdToken: async (token: string) => {
    if (token === "anon-token") {
      return { uid: "anon-1", firebase: { sign_in_provider: "anonymous" } };
    }
    if (token !== "good-token") {
      throw new Error("bad token");
    }
    return { uid: "uid-1", firebase: { sign_in_provider: "google.com" } };
  },
};

const okAppCheck = {
  verifyToken: async (token: string) => {
    if (token !== "good-appcheck") {
      throw new Error("bad app check");
    }
    return { appId: "app-1" };
  },
};

test("valid signed-in caller passes with its uid", async () => {
  const verify = createFirebaseAuthVerifier(okAuth, okAppCheck);
  assert.deepEqual(await verify("good-token", "good-appcheck"), { uid: "uid-1" });
});

test("anonymous sign-in is rejected", async () => {
  const verify = createFirebaseAuthVerifier(okAuth, okAppCheck);
  await assert.rejects(() => verify("anon-token", "good-appcheck"), AuthError);
});

test("missing or invalid tokens are rejected", async () => {
  const verify = createFirebaseAuthVerifier(okAuth, okAppCheck);
  await assert.rejects(() => verify(null, "good-appcheck"), AuthError);
  await assert.rejects(() => verify("good-token", null), AuthError);
  await assert.rejects(() => verify("bad-token", "good-appcheck"), AuthError);
  await assert.rejects(() => verify("good-token", "bad-appcheck"), AuthError);
});

test("bearerToken parses only the Bearer scheme", () => {
  assert.equal(bearerToken("Bearer abc123"), "abc123");
  assert.equal(bearerToken("bearer abc123"), null);
  assert.equal(bearerToken("abc123"), null);
  assert.equal(bearerToken(undefined), null);
});
