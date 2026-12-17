package com.shippopotamus.bloviate.domain.evaluator

import com.shippopotamus.bloviate.domain.model.FieldNodeSnapshot
import com.shippopotamus.bloviate.domain.model.TraversalLocation
import com.shippopotamus.bloviate.domain.model.WindowNodeCensus

/**
 * Locates the insertion field in a window tree snapshot when
 * `findFocus(FOCUS_INPUT)` came back empty or unusable (BLO-239,
 * `contracts/ARCHITECTURE_RULES.md` §5.3): some hosts — the Muse app
 * is the known case — focus a real text field that `findFocus` never
 * surfaces, while the node itself reports `isFocused` in the tree.
 *
 * Rules:
 * - A node is the field when it reports focused **and** editable,
 *   with the §5.1 editable rule: the framework flag, or an `EditText`
 *   class name (WebView/legacy inputs lie about the flag).
 * - A focused node flagged password refuses the whole search
 *   ([TraversalLocation.FocusedPassword]) and wins over an editable
 *   claim elsewhere: several nodes claiming focus is a broken tree,
 *   and the password gate never loses a tie. The locator reads flags
 *   only — a password node is classified, never inspected.
 * - The walk is depth-first, first located field wins, and bounded
 *   at [MAX_VISITED_NODES] so a pathological tree cannot stall an
 *   insertion; a capped walk reports itself in the census.
 */
object TraversalFieldLocator {

    fun locate(root: FieldNodeSnapshot): TraversalLocation {
        val walk = Walk()
        walk.descend(node = root, path = emptyList())
        return when {
            walk.focusedPasswordSeen -> TraversalLocation.FocusedPassword
            walk.locatedPath != null -> TraversalLocation.Located(walk.locatedPath.orEmpty())
            else -> TraversalLocation.NotFound(walk.census())
        }
    }

    private class Walk {

        var locatedPath: List<Int>? = null
            private set

        var focusedPasswordSeen: Boolean = false
            private set

        private var visited: Int = 0
        private var capped: Boolean = false
        private val censusEntries: MutableList<WindowNodeCensus.Entry> = mutableListOf()

        fun descend(node: FieldNodeSnapshot, path: List<Int>) {
            if (visited >= MAX_VISITED_NODES) {
                capped = true
                return
            }
            visited += 1
            if (censusEntries.size < WindowNodeCensus.MAX_ENTRIES) {
                censusEntries += WindowNodeCensus.Entry(
                    className = node.className,
                    isEditable = node.isEditable,
                    isFocused = node.isFocused,
                    isPassword = node.isPassword,
                )
            }
            if (node.isFocused) {
                when {
                    node.isPassword -> focusedPasswordSeen = true
                    locatedPath == null && node.isEditableNode() -> locatedPath = path
                }
            }
            node.children.forEachIndexed { index, child ->
                descend(node = child, path = path + index)
            }
        }

        fun census(): WindowNodeCensus = WindowNodeCensus(
            entries = censusEntries.toList(),
            totalNodeCount = visited,
            walkCapped = capped,
        )

        /** The §5.1 editable rule, owned by [EditableNodeRule]. */
        private fun FieldNodeSnapshot.isEditableNode(): Boolean =
            EditableNodeRule.isEditable(isEditable, className)
    }

    /**
     * Bound on nodes visited per walk; insertion stays responsive on
     * any tree. The production snapshot builder enforces this same
     * bound (it references this constant) so the two layers cannot
     * drift apart.
     */
    const val MAX_VISITED_NODES: Int = 512
}
