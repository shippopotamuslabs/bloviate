package com.shippopotamus.bloviate.domain.model

/**
 * A bounded census of the nodes a window traversal visited (BLO-239):
 * class names and structural flags only — never text, hints, or
 * content descriptions. The census rides insertion-failure telemetry
 * so a field no lookup could find is diagnosable from the record the
 * attempt leaves behind: what the window actually contained is the
 * evidence.
 *
 * [entries] holds the first [MAX_ENTRIES] visited nodes in visit
 * order; [totalNodeCount] counts every visited node, so a census of a
 * large tree says how much of it the listing omits.
 */
data class WindowNodeCensus(
    val entries: List<Entry>,
    val totalNodeCount: Int,
    val walkCapped: Boolean,
) {

    /** One visited node: its class name and the three structural flags. */
    data class Entry(
        val className: String?,
        val isEditable: Boolean,
        val isFocused: Boolean,
        val isPassword: Boolean,
    )

    /**
     * One-line rendering for logs and telemetry keys: identical nodes
     * grouped with counts, flags as letters (`e` editable, `f`
     * focused, `p` password), e.g.
     * `android.widget.EditText[ef] x1, android.webkit.WebView[] x3`.
     * Bounded to [MAX_DESCRIBE_CHARS] so it always fits a Crashlytics
     * custom-key value.
     */
    fun describeForLog(): String {
        val grouped = entries
            .groupingBy { entry -> entry }
            .eachCount()
            .entries
            .joinToString(separator = ", ") { (entry, count) ->
                "${entry.className ?: UNKNOWN_CLASS}[${entry.flagLetters()}] x$count"
            }
        val suffix = buildString {
            val unlisted = totalNodeCount - entries.size
            if (unlisted > 0) append(", +$unlisted unlisted nodes")
            if (walkCapped) append(", walk capped")
        }
        val described = grouped + suffix
        return if (described.length <= MAX_DESCRIBE_CHARS) {
            described
        } else {
            described.take(MAX_DESCRIBE_CHARS) + TRUNCATION_MARKER
        }
    }

    private fun Entry.flagLetters(): String = buildString {
        if (isEditable) append('e')
        if (isFocused) append('f')
        if (isPassword) append('p')
    }

    companion object {
        /** Census listings stop here; the count still covers the whole walk. */
        const val MAX_ENTRIES: Int = 40

        /** Hard bound on [describeForLog] output (Crashlytics key values cap at 1024). */
        const val MAX_DESCRIBE_CHARS: Int = 900

        private const val UNKNOWN_CLASS: String = "unknown"
        private const val TRUNCATION_MARKER: String = "…"
    }
}
