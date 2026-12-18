package com.shippopotamus.bloviate.domain.evaluator

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * BLO-238: the live partial caption shows the partial's tail once the
 * partial outgrows the caption budget, instead of freezing on the
 * opening words. The fits predicate here is a plain character budget
 * standing in for the composable's real text measurement.
 */
class PartialCaptionWindowTest {

    private fun fitsWithin(budget: Int): (String) -> Boolean = { it.length <= budget }

    @Test
    fun `text that fits is returned unchanged`() {
        val text = "the quick brown fox"
        assertEquals(text, PartialCaptionWindow.tail(text, fitsWithin(64)))
    }

    @Test
    fun `empty text is returned unchanged`() {
        assertEquals("", PartialCaptionWindow.tail("", fitsWithin(64)))
    }

    @Test
    fun `long text windows to a word-boundary tail with the ellipsis marker`() {
        val text = "one two three four five six seven eight nine ten"
        val window = PartialCaptionWindow.tail(text, fitsWithin(24))
        assertTrue(window.startsWith(PartialCaptionWindow.ELLIPSIS_PREFIX))
        assertTrue(window.endsWith("ten"))
        assertTrue(window.length <= 24)
        // The dropped head is whole words only: the window body is a
        // substring of the original starting at a word boundary.
        val body = window.removePrefix(PartialCaptionWindow.ELLIPSIS_PREFIX)
        assertTrue(text.endsWith(body))
        assertTrue(text[text.length - body.length - 1] == ' ')
    }

    @Test
    fun `window is the longest fitting suffix - one more word breaks the budget`() {
        val text = "alpha bravo charlie delta echo foxtrot golf hotel"
        val budget = 30
        val window = PartialCaptionWindow.tail(text, fitsWithin(budget))
        val body = window.removePrefix(PartialCaptionWindow.ELLIPSIS_PREFIX)
        val dropped = text.removeSuffix(body).trimEnd()
        val previousWord = dropped.split(" ").last()
        val oneMoreWord = "$previousWord $body"
        assertTrue(oneMoreWord.length + PartialCaptionWindow.ELLIPSIS_PREFIX.length > budget)
    }

    @Test
    fun `a single word longer than the budget is hard-trimmed to its tail`() {
        val word = "abcdefghijklmnopqrstuvwxyz"
        val window = PartialCaptionWindow.tail(word, fitsWithin(10))
        assertEquals("… " + word.takeLast(8), window)
    }

    @Test
    fun `the newest words stay visible as the partial grows`() {
        val budget = 28
        val first = PartialCaptionWindow.tail("the stream keeps flowing with", fitsWithin(budget))
        val grown = PartialCaptionWindow.tail(
            "the stream keeps flowing with brand new words arriving",
            fitsWithin(budget),
        )
        assertTrue(first.endsWith("with"))
        assertTrue(grown.endsWith("arriving"))
        assertTrue(grown.contains("new words"))
    }
}
