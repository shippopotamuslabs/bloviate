package com.shippopotamus.bloviate.domain.model

/**
 * Where a window traversal for the insertion field ended
 * (`TraversalFieldLocator`, BLO-239).
 */
sealed interface TraversalLocation {

    /**
     * A focused, editable, non-password node was found. [childPath]
     * is the child-index path from the window root to that node
     * (empty when the root itself is the field), so the service can
     * re-walk the live tree and act on the real node — snapshots are
     * evidence, never handles.
     */
    data class Located(val childPath: List<Int>) : TraversalLocation

    /**
     * A node claiming input focus is a password field. Password wins
     * over any editable claim elsewhere in the tree: in a broken tree
     * where several nodes claim focus, insertion still refuses.
     */
    data object FocusedPassword : TraversalLocation

    /**
     * No node in the tree claims to be the focused editable field.
     * [census] records what the walk actually saw.
     */
    data class NotFound(val census: WindowNodeCensus) : TraversalLocation
}

/** Which lookup stage located the field an insertion acted on (BLO-239). */
enum class FieldLocationStage {

    /** `findFocus(FOCUS_INPUT)` on the active window root — the fast first attempt. */
    FIND_FOCUS,

    /** The window traversal fallback, after `findFocus` yielded no insertable node. */
    TRAVERSAL,

    /** No stage located an insertable field (or no operation ran at all). */
    NONE,
}
