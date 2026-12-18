/**
 * Shared keyword normalization for Bloviate's server backends (BLO-235).
 *
 * Personal-dictionary terms ride along with cloud transcription as
 * recognition-biasing vocabulary, on both paths: the one-shot broker's
 * callable payload and the streaming relay's `start` frame. The caps
 * and the shaping rules live here exactly once so the two parsers can
 * never disagree about what vocabulary reaches the provider.
 *
 * Semantics (the relay's original rules, adopted by both parsers when
 * the cores were unified): each term is trimmed first and the caps
 * apply to the trimmed term; empty-after-trim terms are dropped;
 * duplicates are removed keeping first occurrence — a duplicate never
 * counts against the cap, which limits the deduplicated list; a term
 * that is not a string, trims to more than `MAX_KEYWORD_CHARS`, or is a
 * new term past `MAX_KEYWORDS` rejects the whole input — an
 * over-limit vocabulary is never silently truncated.
 */

export const MAX_KEYWORDS = 100;
export const MAX_KEYWORD_CHARS = 64;

export type KeywordNormalization =
  | { ok: true; keywords: string[] }
  | { ok: false; reason: "term" | "count" };

/**
 * Normalize raw biasing terms. `reason: "term"` marks a malformed or
 * over-length term; `reason: "count"` marks the deduplicated cap, so
 * each caller can phrase its own rejection.
 */
export function normalizeKeywords(rawTerms: readonly unknown[]): KeywordNormalization {
  const keywords: string[] = [];
  for (const term of rawTerms) {
    if (typeof term !== "string") {
      return { ok: false, reason: "term" };
    }
    const trimmed = term.trim();
    if (trimmed.length === 0) {
      continue;
    }
    if (trimmed.length > MAX_KEYWORD_CHARS) {
      return { ok: false, reason: "term" };
    }
    if (keywords.includes(trimmed)) {
      continue;
    }
    if (keywords.length >= MAX_KEYWORDS) {
      return { ok: false, reason: "count" };
    }
    keywords.push(trimmed);
  }
  return { ok: true, keywords };
}
