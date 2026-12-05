import { HttpsError, onCall } from "firebase-functions/v2/https";
import { assertUserEntitled } from "../entitlement/assertEntitled";
import { createLogger, hashUid } from "../observability/structuredLog";
import { styleTextSessionId } from "../openrouterSession";
import { fetchCustomStyleDoc, GOOGLE_PROVIDER_ID, isCustomStyleId, logSafeStyleId } from "./customStyleStore";
import { screenCustomStyleFields } from "./customStyleScreening";
import { generationDateKeys } from "./customGenerationLimits";
import { styleById, type StyleDefinition } from "./styleCatalog";
import { adminStyleLimitStore, type StyleLimitStore } from "./styleLimits";
import { buildStylePrompt } from "./stylePromptBuilder";
import {
  buildOpenRouterCompletionFn,
  runStyleChain,
  StyleChainError,
  type AttemptRecord,
  type CompletionFn,
} from "./providerChain";

export const MAX_STYLE_TRANSCRIPT_CHARS = 25_000;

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
  if (transcript.length > MAX_STYLE_TRANSCRIPT_CHARS) {
    throw new HttpsError(
      "invalid-argument",
      `Transcript must be at most ${MAX_STYLE_TRANSCRIPT_CHARS} characters.`,
    );
  }
  return { styleId, transcript };
}

export type StyleTextAuth = {
  uid: string;
  signInProvider?: string;
};

export type StyleTextDeps = {
  assertEntitled: (uid: string) => Promise<void>;
  complete: CompletionFn;
  limits: StyleLimitStore;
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
    const now = deps.now ?? Date.now;
    const { dayKey, monthKey } = generationDateKeys(now());
    try {
      await deps.limits.reserveStyleCall(uid, dayKey, monthKey);
    } catch (err) {
      deps.log({
        uidHash,
        styleId: safeStyleId,
        outcome: err instanceof HttpsError ? err.code : "limit-error",
      });
      throw err;
    }
    const prompt = buildStylePrompt(style, transcript);
    let attempts: AttemptRecord[] = [];
    let result: Awaited<ReturnType<typeof runStyleChain>>;
    try {
      try {
        result = await runStyleChain({
          complete: deps.complete,
          system: prompt.system,
          user: prompt.user,
          sourceText: transcript,
          isCustomStyle: style.category === "custom",
          now,
        });
        attempts = result.attempts;
      } catch (err) {
        if (err instanceof StyleChainError) {
          attempts = err.attempts;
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
              normalizedTokens: a.normalizedTokens ?? 0,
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
          normalizedTokens: a.normalizedTokens ?? 0,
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
          normalizedTokens: last.normalizedTokens ?? 0,
          latencyMs: last.latencyMs,
          estimatedCostUsd: last.estimatedCostUsd,
        });
      }
      // BLO-148: model/provider ride along so the client can attach real
      // provenance to a user-initiated report. Additive fields only; the
      // styledText contract is unchanged.
      return { styledText: result.text, model: result.model, provider: result.provider ?? null };
    } finally {
      if (attempts.length > 0) {
        const total = attempts.reduce((sum, a) => sum + (a.normalizedTokens ?? 0), 0);
        try {
          await deps.limits.addNormalizedTokens(uid, monthKey, total);
        } catch {
          deps.log({ uidHash, styleId: safeStyleId, outcome: "accounting-error" });
        }
      }
    }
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
      limits: adminStyleLimitStore(),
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
