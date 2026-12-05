import { createHash } from "node:crypto";
import { HttpsError, onCall } from "firebase-functions/v2/https";
import { assertUserEntitled } from "../entitlement/assertEntitled";
import { createLogger } from "../observability/structuredLog";
import { styleTextSessionId } from "../openrouterSession";
import { fetchCustomStyleDoc, GOOGLE_PROVIDER_ID, isCustomStyleId } from "./customStyleStore";
import { screenCustomStyleFields } from "./customStyleScreening";
import { styleById, type StyleDefinition } from "./styleCatalog";
import { buildStylePrompt } from "./stylePromptBuilder";
import {
  buildOpenRouterCompletionFn,
  runStyleChain,
  StyleChainError,
  type CompletionFn,
} from "./providerChain";

export type StyleTextRequestData = { styleId: string; transcript: string };

function isPlainObject(value: unknown): value is Record<string, unknown> {
  if (typeof value !== "object" || value === null || Array.isArray(value)) return false;
  const proto = Object.getPrototypeOf(value) as unknown;
  return proto === Object.prototype || proto === null;
}

export function parseStyleTextRequest(data: unknown): StyleTextRequestData {
  if (!isPlainObject(data)) {
    throw new HttpsError("invalid-argument", "Request data must be an object.");
  }
  const keys = Object.keys(data);
  // No-free-form-prompt law: exactly styleId + transcript, any extra key rejected.
  if (keys.length !== 2 || !keys.includes("styleId") || !keys.includes("transcript")) {
    throw new HttpsError("invalid-argument", "Only styleId and transcript are allowed.");
  }
  const styleId = data.styleId;
  // Shape check only: built-in ids resolve against the catalog, while
  // custom- ids must match the bounded custom-id pattern before any Admin
  // SDK read or logging.
  if (typeof styleId !== "string" || (!styleById(styleId) && !isCustomStyleId(styleId))) {
    throw new HttpsError("invalid-argument", "Unknown styleId.");
  }
  const transcript = data.transcript;
  if (typeof transcript !== "string" || transcript.trim().length === 0) {
    throw new HttpsError("invalid-argument", "Transcript is required.");
  }
  // No character-length check of any kind (amended ruling: no per-call cap).
  return { styleId, transcript };
}

export function hashUid(uid: string): string {
  return createHash("sha256").update(uid).digest("hex");
}

/**
 * Safe styleId representation for Cloud Logging: built-in catalog ids log
 * verbatim, valid custom ids log a fixed-length hash marker, and anything else
 * logs "invalid". Never emits raw user-supplied strings.
 */
export function logSafeStyleId(styleId: string): string {
  if (styleById(styleId)) return styleId;
  if (isCustomStyleId(styleId)) {
    return `custom:${createHash("sha256").update(styleId).digest("hex").slice(0, 16)}`;
  }
  return "invalid";
}

export type StyleTextAuth = {
  uid: string;
  signInProvider?: string;
};

export type StyleTextDeps = {
  assertEntitled: (uid: string) => Promise<void>;
  complete: CompletionFn;
  log: (record: Record<string, unknown>) => void;
  now?: () => number;
  fetchCustomStyle: (uid: string, styleId: string) => Promise<StyleDefinition | null>;
};

export function createStyleTextHandler(
  deps: StyleTextDeps,
): (
  request: { auth?: StyleTextAuth | null; data: unknown },
) => Promise<{ styledText: string; model: string; provider: string | null }> {
  return async (request) => {
    const uid = request.auth?.uid;
    if (!uid) {
      throw new HttpsError("unauthenticated", "Sign-in required.");
    }
    const { styleId, transcript } = parseStyleTextRequest(request.data);
    const uidHash = hashUid(uid);
    const safeStyleId = logSafeStyleId(styleId);
    // Entitlement MUST precede any model call; its permission-denied propagates.
    // A rejection is logged with the uid hash before propagating (ENC-187):
    // without this record a rejected call leaves zero structured function
    // logs, and a rotated anonymous uid becomes undiagnosable — the hash is
    // what an operator matches against candidate uids to re-grant access.
    try {
      await deps.assertEntitled(uid);
    } catch (err) {
      deps.log({
        uidHash,
        styleId: safeStyleId,
        outcome: err instanceof HttpsError ? err.code : "entitlement-error",
      });
      throw err;
    }
    // Catalog resolution, after entitlement so no provider/model call happens
    // on any reject path below.
    let style = styleById(styleId);
    if (!style && isCustomStyleId(styleId)) {
      if (request.auth?.signInProvider !== GOOGLE_PROVIDER_ID) {
        throw new HttpsError("permission-denied", "Google sign-in required for custom styles.");
      }
      const custom = await deps.fetchCustomStyle(uid, styleId);
      if (!custom) {
        throw new HttpsError("invalid-argument", "Unknown styleId.");
      }
      // BLO-149: legacy custom styles were saved before save-time
      // screening existed, so the read path screens too. A hit refuses
      // the call with the same plain message the save path returns;
      // the user can edit or delete the style. Log carries codes only.
      const legacyHit = screenCustomStyleFields({
        displayName: custom.displayName,
        description: custom.description,
        systemInstructions: custom.systemInstructions,
      });
      if (legacyHit) {
        deps.log({
          uidHash,
          styleId: safeStyleId,
          outcome: "screened-legacy",
          screeningCode: legacyHit.code,
        });
        throw new HttpsError("invalid-argument", legacyHit.message, {
          screeningCode: legacyHit.code,
        });
      }
      style = custom;
    }
    if (!style) {
      throw new HttpsError("invalid-argument", "Unknown styleId.");
    }
    const prompt = buildStylePrompt(style, transcript);
    let result: Awaited<ReturnType<typeof runStyleChain>>;
    try {
      result = await runStyleChain({
        complete: deps.complete,
        system: prompt.system,
        user: prompt.user,
        sourceText: transcript,
        isCustomStyle: style.category === "custom",
        now: deps.now,
      });
    } catch (err) {
      if (err instanceof StyleChainError) {
        for (const a of err.attempts) {
          deps.log({
            uidHash,
            styleId: safeStyleId,
            model: a.model,
            provider: undefined,
            degraded: a.degraded,
            outcome: a.outcome,
            promptTokens: a.promptTokens,
            completionTokens: a.completionTokens,
            reasoningTokens: a.reasoningTokens,
            latencyMs: a.latencyMs,
            estimatedCostUsd: a.estimatedCostUsd,
          });
        }
        // Today's client contract: FellBack -> keep local text; a server chain
        // failure maps to this single code (ENC-151 will treat it as such).
        throw new HttpsError("unavailable", "style-unavailable");
      }
      throw err;
    }
    for (const a of result.attempts) {
      deps.log({
        uidHash,
        styleId: safeStyleId,
        model: a.model,
        provider: a.outcome === "styled" ? result.provider : undefined,
        degraded: a.degraded,
        outcome: a.outcome,
        promptTokens: a.promptTokens,
        completionTokens: a.completionTokens,
        reasoningTokens: a.reasoningTokens,
        latencyMs: a.latencyMs,
        estimatedCostUsd: a.estimatedCostUsd,
      });
    }
    const last = result.attempts[result.attempts.length - 1];
    if (last) {
      deps.log({
        uidHash,
        styleId: safeStyleId,
        model: result.model,
        provider: result.provider,
        degraded: last.degraded,
        outcome: last.outcome,
        promptTokens: last.promptTokens,
        completionTokens: last.completionTokens,
        reasoningTokens: last.reasoningTokens,
        latencyMs: last.latencyMs,
        estimatedCostUsd: last.estimatedCostUsd,
      });
    }
    // BLO-148: model/provider ride along so the client can attach real
    // provenance to a user-initiated report. Additive fields only; the
    // styledText contract is unchanged.
    return { styledText: result.text, model: result.model, provider: result.provider ?? null };
  };
}

const logger = createLogger({ service: "styleText" });

export const styleText = onCall(
  {
    secrets: ["OPENROUTER_API_KEY"],
    timeoutSeconds: 120,
    memory: "512MiB",
    // App Check enforced (BLO-172): the client mints tokens via Play
    // Integrity (release) or the debug provider (debug), and only the
    // genuine Play-distributed binary gets release tokens. Auth +
    // entitlement still gate every call on top of attestation. Handler
    // tests exercise the factory, not this wrapper.
    enforceAppCheck: true,
  },
  async (request) => {
    let cachedComplete: CompletionFn | undefined;
    const complete: CompletionFn = async (req) => {
      if (!cachedComplete) {
        const apiKey = process.env.OPENROUTER_API_KEY;
        if (!apiKey) {
          throw new HttpsError("failed-precondition", "OPENROUTER_API_KEY missing.");
        }
        // Built lazily after the unauthenticated check inside the handler path.
        cachedComplete = buildOpenRouterCompletionFn(
          apiKey,
          styleTextSessionId(request.auth?.uid ?? ""),
        );
      }
      return cachedComplete(req);
    };
    const handler = createStyleTextHandler({
      assertEntitled: (uid) => assertUserEntitled(uid),
      complete,
      log: (record) => logger.info("styleText", record),
      fetchCustomStyle: (uid, styleId) => fetchCustomStyleDoc(uid, styleId),
    });
    return handler({
      auth: request.auth
        ? { uid: request.auth.uid, signInProvider: request.auth.token?.firebase?.sign_in_provider }
        : null,
      data: request.data,
    });
  },
);
