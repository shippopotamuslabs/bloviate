/**
 * Caller verification for the relay (BLO-235), mirroring the one-shot
 * broker's posture in functions/src/transcription:
 *
 * - A Firebase ID token for a signed-in, non-anonymous user is required.
 *   Anonymous sign-in is rejected: cloud transcription is an account
 *   feature, and the fair-use quota is keyed by uid.
 * - A valid Firebase App Check token is required (Play Integrity in
 *   production), matching the broker's `enforceAppCheck: true`.
 *
 * Verification runs entirely in-band over the WebSocket upgrade headers;
 * the Cloud Run service itself is deployed `--allow-unauthenticated`
 * because an app client cannot present a Google identity token from a
 * Firebase session. Nothing about the tokens is logged.
 */

export class AuthError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "AuthError";
  }
}

export type VerifyAuth = (
  idToken: string | null,
  appCheckToken: string | null,
) => Promise<{ uid: string }>;

/** The slice of firebase-admin this module needs (fakeable in tests). */
export interface FirebaseAuthSurface {
  verifyIdToken: (token: string) => Promise<{
    uid: string;
    firebase?: { sign_in_provider?: string };
  }>;
}

export interface FirebaseAppCheckSurface {
  verifyToken: (token: string) => Promise<{ appId: string }>;
}

export function createFirebaseAuthVerifier(
  auth: FirebaseAuthSurface,
  appCheck: FirebaseAppCheckSurface,
): VerifyAuth {
  return async (idToken, appCheckToken) => {
    if (!idToken) {
      throw new AuthError("missing-id-token");
    }
    if (!appCheckToken) {
      throw new AuthError("missing-appcheck-token");
    }
    let decoded: { uid: string; firebase?: { sign_in_provider?: string } };
    try {
      decoded = await auth.verifyIdToken(idToken);
    } catch {
      throw new AuthError("invalid-id-token");
    }
    if (!decoded.uid || decoded.firebase?.sign_in_provider === "anonymous") {
      throw new AuthError("signed-in-user-required");
    }
    try {
      await appCheck.verifyToken(appCheckToken);
    } catch {
      throw new AuthError("invalid-appcheck-token");
    }
    return { uid: decoded.uid };
  };
}

/** Extract the bearer token from an Authorization header value. */
export function bearerToken(header: string | undefined): string | null {
  if (!header) {
    return null;
  }
  const match = /^Bearer (.+)$/.exec(header.trim());
  return match ? match[1] : null;
}
