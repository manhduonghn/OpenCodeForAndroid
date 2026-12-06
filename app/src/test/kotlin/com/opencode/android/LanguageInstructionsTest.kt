package com.opencode.android

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The global instruction that keeps the model in the user's language has to survive edits. */
class LanguageInstructionsTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private fun file(): File = LanguageInstructions.file(temporary.root.absolutePath)

    @Test
    fun `creates the global instruction file and its directories`() {
        val file = file()
        assertFalse(file.exists())

        assertTrue(LanguageInstructions.ensure(file))
        assertTrue(file.isFile)
        val text = file.readText()
        assertTrue(text.contains(LanguageInstructions.BEGIN))
        assertTrue(text.contains(LanguageInstructions.END))
        assertTrue(text.contains("same language"))
    }

    @Test
    fun `appends to instructions the user already wrote`() {
        val file = file()
        file.parentFile?.mkdirs()
        file.writeText("# My rules\n\n- Use tabs.\n")

        assertTrue(LanguageInstructions.ensure(file))
        val text = file.readText()
        assertTrue(text.startsWith("# My rules\n\n- Use tabs."))
        assertTrue(text.contains(LanguageInstructions.BLOCK))
        assertEquals(1, text.split(LanguageInstructions.BEGIN).size - 1)
    }

    @Test
    fun `replaces an older managed block without duplicating it`() {
        val file = file()
        file.parentFile?.mkdirs()
        val stale = "<!-- >>> OpenCode for Android language >>> -->\nold rule\n" +
            "<!-- <<< OpenCode for Android language <<< -->"
        file.writeText("# My rules\n\n$stale\n\n- Keep this.\n")

        assertTrue(LanguageInstructions.ensure(file))
        val text = file.readText()
        assertFalse(text.contains("old rule"))
        assertTrue(text.contains(LanguageInstructions.BLOCK))
        assertTrue(text.contains("- Keep this."))
        assertEquals(1, text.split(LanguageInstructions.BEGIN).size - 1)
    }

    @Test
    fun `leaves an up to date file untouched`() {
        val file = file()
        assertTrue(LanguageInstructions.ensure(file))
        val first = file.readText()

        assertFalse(LanguageInstructions.ensure(file))
        assertEquals(first, file.readText())
    }

    @Test
    fun `keeps text the user added after the block`() {
        val file = file()
        file.parentFile?.mkdirs()
        file.writeText(LanguageInstructions.BLOCK + "\n\n- Still mine.\n")

        assertTrue(LanguageInstructions.ensure(file))
        val text = file.readText()
        assertTrue(text.contains("- Still mine."))
        assertEquals(1, text.split(LanguageInstructions.BEGIN).size - 1)
    }

    @Test
    fun `a missing end marker drops the stale block`() {
        val file = file()
        file.parentFile?.mkdirs()
        file.writeText("# My rules\n\n${LanguageInstructions.BEGIN}\nnever finished\n")

        assertTrue(LanguageInstructions.ensure(file))
        val text = file.readText()
        assertFalse(text.contains("never finished"))
        assertTrue(text.contains(LanguageInstructions.BLOCK))
    }

    @Test
    fun `the block keeps the reason rule next to the answer rule`() {
        assertTrue(LanguageInstructions.BLOCK.contains("reasoning and your final answer"))
        assertTrue(LanguageInstructions.BLOCK.contains("switches language"))
    }
}
