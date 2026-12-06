package com.opencode.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRunMonitorTest {

    @Test
    fun `the first snapshot only establishes the baseline`() {
        val monitor = ChatRunMonitor()
        assertTrue(monitor.update(setOf("ses_a")).isEmpty())
    }

    @Test
    fun `a session that leaves the active set is reported once`() {
        val monitor = ChatRunMonitor()
        monitor.update(setOf("ses_a"))
        assertTrue(monitor.update(setOf("ses_a", "ses_b")).isEmpty())
        assertEquals(listOf("ses_a"), monitor.update(setOf("ses_b")))
        assertTrue(monitor.update(setOf("ses_b")).isEmpty())
        assertEquals(listOf("ses_b"), monitor.update(emptySet()))
        assertTrue(monitor.update(emptySet()).isEmpty())
    }

    @Test
    fun `a reset hides transitions that happened while nothing was observed`() {
        val monitor = ChatRunMonitor()
        monitor.update(setOf("ses_a"))
        monitor.reset()
        assertTrue(monitor.update(emptySet()).isEmpty())
    }

    @Test
    fun `priming accepts a new baseline without reporting`() {
        val monitor = ChatRunMonitor()
        monitor.update(setOf("ses_a"))
        monitor.prime(emptySet())
        assertTrue(monitor.update(emptySet()).isEmpty())
    }
}
