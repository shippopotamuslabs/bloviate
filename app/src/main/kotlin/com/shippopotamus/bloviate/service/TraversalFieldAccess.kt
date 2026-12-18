package com.shippopotamus.bloviate.service

import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.shippopotamus.bloviate.domain.evaluator.EditableNodeRule
import com.shippopotamus.bloviate.domain.evaluator.TraversalFieldLocator
import com.shippopotamus.bloviate.domain.model.FieldLocationStage
import com.shippopotamus.bloviate.domain.model.FieldNodeSnapshot
import com.shippopotamus.bloviate.domain.model.TraversalLocation

/**
 * The traversal stage of insertion field location (BLO-239), extracted
 * from [FieldWatcherService] so the location mechanics — snapshot,
 * locate, re-walk, verify — live in one place and the service keeps
 * only lifecycle, signal publishing, and the paste/splice blocks.
 *
 * Flow: snapshot the window tree (structural flags only, every node
 * recycled as the snapshot is built), let [TraversalFieldLocator]
 * judge the snapshot, then re-walk the live tree by child-index path
 * and run the caller's block on the real node — snapshots are
 * evidence, never handles. The re-walked node is re-verified before
 * the block runs (still focused, not password, still editable per
 * [EditableNodeRule]): the tree can move between snapshot and
 * re-walk, and whatever now sits at the path is not the field the
 * locator judged unless it still proves itself.
 *
 * Node ownership: [runOnTraversalField] never recycles [root] (the
 * caller owns it); every other node obtained here is recycled before
 * the call returns, including the located node after the block runs.
 */
class TraversalFieldAccess {

    fun runOnTraversalField(
        root: AccessibilityNodeInfo,
        hostPackageName: String?,
        block: (AccessibilityNodeInfo) -> FocusedFieldOutcome,
    ): FieldOperationResult {
        val builder = SnapshotTreeBuilder()
        return when (val location = TraversalFieldLocator.locate(builder.build(root))) {
            is TraversalLocation.Located ->
                if (location.childPath.isEmpty()) {
                    // The root itself is the field; the caller owns it.
                    runBlockVerified(root, hostPackageName, block)
                } else {
                    val node = root.nodeAtPath(location.childPath)
                    if (node == null) {
                        // The tree changed under the re-walk; nothing
                        // safe to act on.
                        FieldOperationResult(
                            outcome = FocusedFieldOutcome.NO_EDITABLE_FIELD,
                            locatedBy = FieldLocationStage.NONE,
                            hostPackageName = hostPackageName,
                        )
                    } else {
                        try {
                            runBlockVerified(node, hostPackageName, block)
                        } finally {
                            node.recycle()
                        }
                    }
                }
            TraversalLocation.FocusedPassword -> FieldOperationResult(
                outcome = FocusedFieldOutcome.PASSWORD_FIELD,
                locatedBy = FieldLocationStage.TRAVERSAL,
                hostPackageName = hostPackageName,
            )
            is TraversalLocation.NotFound -> FieldOperationResult(
                outcome = FocusedFieldOutcome.NO_EDITABLE_FIELD,
                locatedBy = FieldLocationStage.NONE,
                hostPackageName = hostPackageName,
                // The census reports the truncation that actually
                // happened: the locator's own cap plus any cut the
                // snapshot builder made before the locator ran.
                census = location.census.copy(
                    walkCapped = location.census.walkCapped || builder.truncated,
                ),
            )
        }
    }

    /**
     * Runs [block] only when [node] still proves it is the located
     * field: focused, not password, editable. A node that fails —
     * including one recycled mid-check — settles the operation as
     * [FocusedFieldOutcome.NO_EDITABLE_FIELD] instead of receiving
     * the transcript.
     */
    private fun runBlockVerified(
        node: AccessibilityNodeInfo,
        hostPackageName: String?,
        block: (AccessibilityNodeInfo) -> FocusedFieldOutcome,
    ): FieldOperationResult {
        val stillTheField = try {
            node.isFocused && !node.isPassword &&
                EditableNodeRule.isEditable(node.isEditable, node.className?.toString())
        } catch (exception: IllegalStateException) {
            Log.d(TAG, "located node was recycled before verification", exception)
            false
        }
        return if (stillTheField) {
            FieldOperationResult(
                outcome = block(node),
                locatedBy = FieldLocationStage.TRAVERSAL,
                hostPackageName = hostPackageName,
            )
        } else {
            FieldOperationResult(
                outcome = FocusedFieldOutcome.NO_EDITABLE_FIELD,
                locatedBy = FieldLocationStage.NONE,
                hostPackageName = hostPackageName,
            )
        }
    }

    /**
     * Re-walks this node to the descendant at [childPath], recycling
     * every intermediate node obtained. Returns the target node (the
     * caller recycles it), or null when the tree changed under the
     * walk. This node itself is never recycled here — the caller owns
     * it.
     */
    private fun AccessibilityNodeInfo.nodeAtPath(childPath: List<Int>): AccessibilityNodeInfo? {
        var current = this
        var currentOwned = false
        for (index in childPath) {
            val next = try {
                current.getChild(index)
            } catch (exception: IllegalStateException) {
                // A node recycled mid-walk by a concurrent window
                // change: the tree moved, so there is no target.
                Log.d(TAG, "traversal re-walk hit a recycled node", exception)
                null
            }
            if (currentOwned) current.recycle()
            if (next == null) return null
            current = next
            currentOwned = true
        }
        return current
    }

    /**
     * Bounded snapshot walk over the live tree. The node budget is
     * [TraversalFieldLocator.MAX_VISITED_NODES] — one owner for the
     * bound — and depth is capped at [MAX_SNAPSHOT_DEPTH]. Children
     * the framework will not hand over (a null or recycled child)
     * become [ABSENT_NODE] placeholders so snapshot child indices
     * always match live child indices; a placeholder reports no
     * flags, so it can never be located. [truncated] records when a
     * budget actually cut children, for the census.
     */
    private class SnapshotTreeBuilder {

        private var remainingNodes: Int = TraversalFieldLocator.MAX_VISITED_NODES

        var truncated: Boolean = false
            private set

        fun build(root: AccessibilityNodeInfo): FieldNodeSnapshot {
            remainingNodes -= 1
            return snapshotOf(node = root, depth = 0)
        }

        private fun snapshotOf(node: AccessibilityNodeInfo, depth: Int): FieldNodeSnapshot =
            try {
                FieldNodeSnapshot(
                    className = node.className?.toString(),
                    isEditable = node.isEditable,
                    isFocused = node.isFocused,
                    isPassword = node.isPassword,
                    children = childrenOf(node, depth),
                )
            } catch (exception: IllegalStateException) {
                // Recycled mid-walk by a concurrent window change:
                // the node is absent for location purposes.
                Log.d(TAG, "snapshot hit a recycled node; treating it as absent", exception)
                ABSENT_NODE
            }

        private fun childrenOf(
            node: AccessibilityNodeInfo,
            depth: Int,
        ): List<FieldNodeSnapshot> {
            if (depth >= MAX_SNAPSHOT_DEPTH) {
                if (node.childCount > 0) truncated = true
                return emptyList()
            }
            val children = ArrayList<FieldNodeSnapshot>(node.childCount)
            var index = 0
            while (index < node.childCount && remainingNodes > 0) {
                remainingNodes -= 1
                children += snapshotChild(node, index, depth)
                index += 1
            }
            if (index < node.childCount) truncated = true
            return children
        }

        private fun snapshotChild(
            parent: AccessibilityNodeInfo,
            index: Int,
            depth: Int,
        ): FieldNodeSnapshot {
            val child = try {
                parent.getChild(index)
            } catch (exception: IllegalStateException) {
                Log.d(TAG, "snapshot child lookup hit a recycled node", exception)
                null
            } ?: return ABSENT_NODE
            try {
                return snapshotOf(child, depth + 1)
            } finally {
                child.recycle()
            }
        }

        private companion object {
            const val MAX_SNAPSHOT_DEPTH: Int = 64

            /** Placeholder for a child the framework would not hand over: no flags, never located. */
            val ABSENT_NODE: FieldNodeSnapshot = FieldNodeSnapshot(
                className = null,
                isEditable = false,
                isFocused = false,
                isPassword = false,
            )
        }
    }

    private companion object {
        const val TAG: String = "FieldWatcher"
    }
}
