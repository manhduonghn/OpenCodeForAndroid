package com.opencode.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAttentionMonitorTest {

    @Test
    fun `the first snapshot only establishes the baseline`() {
        val monitor = ChatAttentionMonitor()
        val change = monitor.update(setOf("form:a", "permission:b"))
        assertTrue(change.added.isEmpty())
        assertTrue(change.removed.isEmpty())
    }

    @Test
    fun `a new request is reported once and an answered one is dismissed once`() {
        val monitor = ChatAttentionMonitor()
        monitor.update(setOf("form:a"))
        assertEquals(listOf("form:b"), monitor.update(setOf("form:a", "form:b")).added)
        assertTrue(monitor.update(setOf("form:a", "form:b")).added.isEmpty())
        val change = monitor.update(setOf("form:b"))
        assertEquals(listOf("form:a"), change.removed)
        assertTrue(monitor.update(setOf("form:b")).removed.isEmpty())
    }

    @Test
    fun `a reset hides requests that appeared while nothing was observed`() {
        val monitor = ChatAttentionMonitor()
        monitor.update(setOf("form:a"))
        monitor.reset()
        val change = monitor.update(setOf("form:b"))
        assertTrue(change.added.isEmpty())
        assertTrue(change.removed.isEmpty())
    }

    @Test
    fun `priming accepts the current requests without reporting them`() {
        val monitor = ChatAttentionMonitor()
        monitor.update(setOf("form:a"))
        monitor.prime(setOf("form:a", "form:b"))
        val change = monitor.update(setOf("form:a", "form:b"))
        assertTrue(change.added.isEmpty())
        assertTrue(change.removed.isEmpty())
    }
}
