package com.opencode.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatToolOutputTest {

    private fun lines(count: Int): String = (1..count).joinToString("\n") { "line $it" }

    @Test
    fun shortOutputIsPaintedWhole() {
        val output = lines(5)
        val folded = ChatToolOutput.fold(output)
        assertEquals(output, folded.text)
        assertEquals(5, folded.totalLines)
        assertFalse(folded.folded)
    }

    @Test
    fun longOutputFoldsToTheHeadAndCanBeShownInFull() {
        val output = lines(40)
        val folded = ChatToolOutput.fold(output)
        assertEquals(lines(ChatToolOutput.FOLD_LINES - 1) + "\n…", folded.text)
        assertEquals(ChatToolOutput.FOLD_LINES, folded.text.lines().size)
        assertEquals(40, folded.totalLines)
        assertTrue(folded.folded)

        val expanded = ChatToolOutput.fold(output, showAll = true)
        assertEquals(output, expanded.text)
        assertEquals(40, expanded.totalLines)
        assertFalse(expanded.folded)
    }

    @Test
    fun aTailSliceShowsTheEndOfTheCapture() {
        val output = lines(40)
        val folded = ChatToolOutput.fold(output, preferTail = true)
        val tail = output.lineSequence().takeLast(ChatToolOutput.FOLD_LINES - 1).joinToString("\n")
        assertEquals("…\n$tail", folded.text)
        assertTrue(folded.folded)
    }

    @Test
    fun trailingNewlinesDoNotCountAsLines() {
        val folded = ChatToolOutput.fold(lines(3) + "\n\n")
        assertEquals(lines(3), folded.text)
        assertEquals(3, folded.totalLines)
        assertFalse(folded.folded)
    }

    @Test
    fun exactScreenfulDoesNotOfferAFold() {
        val folded = ChatToolOutput.fold(lines(ChatToolOutput.FOLD_LINES))
        assertEquals(lines(ChatToolOutput.FOLD_LINES), folded.text)
        assertEquals(ChatToolOutput.FOLD_LINES, folded.totalLines)
        assertFalse(folded.folded)
    }

    @Test
    fun blankOutputIsEmpty() {
        val folded = ChatToolOutput.fold("\n\n")
        assertEquals("", folded.text)
        assertEquals(0, folded.totalLines)
        assertFalse(folded.folded)
    }
}
