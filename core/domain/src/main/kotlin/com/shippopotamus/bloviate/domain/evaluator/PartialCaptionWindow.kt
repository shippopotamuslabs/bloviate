package com.shippopotamus.bloviate.domain.evaluator

/**
 * Tail windowing for the live partial caption (BLO-238).
 *
 * The caption under the recording bar is capped at a fixed line budget.
 * Rendering the provider's cumulative partial head-first with end
 * ellipsis freezes the caption on the opening words once the partial
 * outgrows the budget, and the newest words — the only part the user
 * is checking — are never visible. This window instead keeps the
 * TAIL: the longest word-boundary suffix of the partial that still
 * fits the budget, prefixed with an ellipsis marker so the truncation
 * reads as intentional.
 *
 * Pure and measurement-agnostic: the caller supplies [fits], a
 * predicate that reports whether a candidate string renders inside
 * the caption's budget (the composable backs it with a real text
 * measurement at the caption's width, style, and line cap). Short
 * partials that already fit are returned untouched, so they render
 * exactly as they did before this windowing existed.
 */
object PartialCaptionWindow {

    /** Marker prepended to a windowed caption whose head was dropped. */
    const val ELLIPSIS_PREFIX: String = "… "

    private val WORD_START = Regex("\\S+")

    /**
     * The display string for [text]: [text] itself when it fits,
     * otherwise the longest word-boundary suffix (with
     * [ELLIPSIS_PREFIX]) that fits. If even the final word alone does
     * not fit, the final word is hard-trimmed from the left so its
     * tail — the newest characters — is what shows.
     */
    fun tail(text: String, fits: (String) -> Boolean): String {
        if (text.isEmpty() || fits(text)) return text
        val wordStarts = WORD_START.findAll(text).map { it.range.first }.toList()
        if (wordStarts.isEmpty()) return text
        // Extend the suffix backwards one word at a time until the next
        // word would break the budget. Partials are short and arrive a
        // few times a second, so the linear walk is cheap; the first
        // candidate tried is the final word alone.
        var windowStart = wordStarts.last()
        for (index in wordStarts.lastIndex - 1 downTo 0) {
            val candidateStart = wordStarts[index]
            if (fits(ELLIPSIS_PREFIX + text.substring(candidateStart))) {
                windowStart = candidateStart
            } else {
                break
            }
        }
        val wordBounded = ELLIPSIS_PREFIX + text.substring(windowStart)
        if (fits(wordBounded)) return wordBounded
        // Pathological: the last word alone exceeds the budget. Keep
        // its tail, binary-searching the longest fitting suffix.
        val lastWord = text.substring(wordStarts.last())
        var low = 0
        var high = lastWord.length
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (fits(ELLIPSIS_PREFIX + lastWord.substring(lastWord.length - mid))) {
                low = mid
            } else {
                high = mid - 1
            }
        }
        return ELLIPSIS_PREFIX + lastWord.substring(lastWord.length - low)
    }
}
