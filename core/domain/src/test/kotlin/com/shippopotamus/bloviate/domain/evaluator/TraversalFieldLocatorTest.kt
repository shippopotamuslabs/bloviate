package com.shippopotamus.bloviate.domain.evaluator

import com.shippopotamus.bloviate.domain.model.FieldNodeSnapshot
import com.shippopotamus.bloviate.domain.model.TraversalLocation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The traversal field locator over fake node trees (BLO-239): the
 * fallback that finds the field `findFocus` missed, with the password
 * gate holding on this path exactly as on the `findFocus` path.
 */
class TraversalFieldLocatorTest {

    @Test
    fun `focused editable node is located with its child path`() {
        val tree = node(
            className = "android.widget.FrameLayout",
            children = listOf(
                node(className = "android.widget.TextView"),
                node(
                    className = "android.webkit.WebView",
                    children = listOf(
                        node(
                            className = "android.widget.EditText",
                            isEditable = true,
                            isFocused = true,
                        ),
                    ),
                ),
            ),
        )

        val location = TraversalFieldLocator.locate(tree)

        assertEquals(TraversalLocation.Located(listOf(1, 0)), location)
    }

    @Test
    fun `the root itself can be the field`() {
        val tree = node(
            className = "android.widget.EditText",
            isEditable = true,
            isFocused = true,
        )

        assertEquals(
            TraversalLocation.Located(emptyList()),
            TraversalFieldLocator.locate(tree),
        )
    }

    @Test
    fun `edittext class name counts as editable when the flag lies`() {
        val tree = node(
            className = "android.widget.FrameLayout",
            children = listOf(
                node(
                    className = "com.example.CustomEditText",
                    isEditable = false,
                    isFocused = true,
                ),
            ),
        )

        assertEquals(
            TraversalLocation.Located(listOf(0)),
            TraversalFieldLocator.locate(tree),
        )
    }

    @Test
    fun `focused editable descendant of a focused non-editable container is located`() {
        val tree = node(
            className = "android.webkit.WebView",
            isFocused = true,
            children = listOf(
                node(
                    className = "android.widget.EditText",
                    isEditable = true,
                    isFocused = true,
                ),
            ),
        )

        assertEquals(
            TraversalLocation.Located(listOf(0)),
            TraversalFieldLocator.locate(tree),
        )
    }

    @Test
    fun `focused password node refuses the search`() {
        val tree = node(
            className = "android.widget.FrameLayout",
            children = listOf(
                node(
                    className = "android.widget.EditText",
                    isEditable = true,
                    isFocused = true,
                    isPassword = true,
                ),
            ),
        )

        assertEquals(
            TraversalLocation.FocusedPassword,
            TraversalFieldLocator.locate(tree),
        )
    }

    @Test
    fun `a password focus claim wins over an editable claim elsewhere in a broken tree`() {
        val tree = node(
            className = "android.widget.FrameLayout",
            children = listOf(
                node(
                    className = "android.widget.EditText",
                    isEditable = true,
                    isFocused = true,
                ),
                node(
                    className = "android.widget.EditText",
                    isEditable = true,
                    isFocused = true,
                    isPassword = true,
                ),
            ),
        )

        assertEquals(
            TraversalLocation.FocusedPassword,
            TraversalFieldLocator.locate(tree),
        )
    }

    @Test
    fun `nothing focused is not found and the census records what the walk saw`() {
        val tree = node(
            className = "android.widget.FrameLayout",
            children = listOf(
                node(className = "android.widget.TextView"),
                node(className = "android.widget.EditText", isEditable = true),
            ),
        )

        val location = TraversalFieldLocator.locate(tree)

        val notFound = location as TraversalLocation.NotFound
        assertEquals(3, notFound.census.totalNodeCount)
        assertEquals(
            listOf("android.widget.FrameLayout", "android.widget.TextView", "android.widget.EditText"),
            notFound.census.entries.map { entry -> entry.className },
        )
        assertEquals(
            "android.widget.FrameLayout[] x1, android.widget.TextView[] x1, " +
                "android.widget.EditText[e] x1",
            notFound.census.describeForLog(),
        )
    }

    @Test
    fun `an editable node that is not focused is not the field`() {
        val tree = node(
            className = "android.widget.FrameLayout",
            children = listOf(
                node(className = "android.widget.EditText", isEditable = true),
                node(className = "android.widget.Button", isFocused = true),
            ),
        )

        assertTrue(TraversalFieldLocator.locate(tree) is TraversalLocation.NotFound)
    }

    @Test
    fun `the first located field wins when several nodes claim focus`() {
        val tree = node(
            className = "android.widget.FrameLayout",
            children = listOf(
                node(
                    className = "android.widget.EditText",
                    isEditable = true,
                    isFocused = true,
                ),
                node(
                    className = "android.widget.EditText",
                    isEditable = true,
                    isFocused = true,
                ),
            ),
        )

        assertEquals(
            TraversalLocation.Located(listOf(0)),
            TraversalFieldLocator.locate(tree),
        )
    }

    @Test
    fun `a tree beyond the walk bound is capped and the census says so`() {
        val wideTree = node(
            className = "android.widget.FrameLayout",
            children = List(600) { node(className = "android.widget.TextView") },
        )

        val location = TraversalFieldLocator.locate(wideTree)

        val notFound = location as TraversalLocation.NotFound
        assertEquals(TraversalFieldLocator.MAX_VISITED_NODES, notFound.census.totalNodeCount)
        assertTrue(notFound.census.walkCapped)
        assertTrue(notFound.census.describeForLog().contains("walk capped"))
    }

    private fun node(
        className: String?,
        isEditable: Boolean = false,
        isFocused: Boolean = false,
        isPassword: Boolean = false,
        children: List<FieldNodeSnapshot> = emptyList(),
    ): FieldNodeSnapshot = FieldNodeSnapshot(
        className = className,
        isEditable = isEditable,
        isFocused = isFocused,
        isPassword = isPassword,
        children = children,
    )
}
