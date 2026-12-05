package com.opencode.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ComposerTriggersTest {

    @Test
    fun aSlashAtTheStartStartsACommand() {
        val trigger = composerTrigger("/com", 4)!!
        assertEquals(0, trigger.start)
        assertEquals(4, trigger.end)
        assertEquals("com", trigger.query)
        assertEquals('/', trigger.kind)
    }

    @Test
    fun aSlashAfterTextIsNotACommand() {
        assertNull(composerTrigger("please /compact", 15))
    }

    @Test
    fun aMentionIsFoundAnywhereInTheMessage() {
        val text = "look @src/Main.kt"
        val trigger = composerTrigger(text, text.length)!!
        assertEquals(5, trigger.start)
        assertEquals(text.length, trigger.end)
        assertEquals("src/Main.kt", trigger.query)
        assertEquals('@', trigger.kind)
    }

    @Test
    fun anEmailIsNotAMention() {
        assertNull(composerTrigger("mail user@example.com", 21))
    }

    @Test
    fun aCaretJustAfterWhitespaceHasNoTrigger() {
        assertNull(composerTrigger("@file and ", 10))
    }

    @Test
    fun anOutOfRangeCaretHasNoTrigger() {
        assertNull(composerTrigger("@file", 99))
        assertNull(composerTrigger("@file", -1))
    }

    @Test
    fun aChosenCommandSplitsIntoNameAndTrimmedArguments() {
        val split = splitSlashCommand("/compact  keep the summary  ", "compact", emptyList())!!
        assertEquals("compact", split.first)
        assertEquals("keep the summary", split.second)
    }

    @Test
    fun aCommandFromTheCatalogSplitsToo() {
        val catalog = listOf(ChatClient.CommandOption("review", "Review changes"))
        val split = splitSlashCommand("/review HEAD~2", null, catalog)!!
        assertEquals("review", split.first)
        assertEquals("HEAD~2", split.second)
    }

    @Test
    fun anUnknownOrBareSlashIsNotACommand() {
        assertNull(splitSlashCommand("/nope", null, listOf(ChatClient.CommandOption("review", ""))))
        assertNull(splitSlashCommand("/", null, emptyList()))
        assertNull(splitSlashCommand("plain text", null, emptyList()))
    }

    @Test
    fun mentionUrisArePercentEncodedFilePaths() {
        assertEquals("file:///tmp/plain.txt", mentionFileUri("/tmp/plain.txt"))
        assertEquals("file:///tmp/a%20b.txt", mentionFileUri("/tmp/a b.txt"))
        assertEquals("file:///tmp/%E1%BA%A3.txt", mentionFileUri("/tmp/ả.txt"))
    }
}
