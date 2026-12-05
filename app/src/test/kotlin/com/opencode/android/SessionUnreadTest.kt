package com.opencode.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionUnreadTest {

    @Test
    fun aChangeAfterTheWatermarkIsUnread() {
        assertTrue(sessionUnread(updated = 200L, readAt = 100L, open = false))
    }

    @Test
    fun anAlreadyReadSessionIsNotUnread() {
        assertFalse(sessionUnread(updated = 100L, readAt = 100L, open = false))
        assertFalse(sessionUnread(updated = 90L, readAt = 100L, open = false))
    }

    @Test
    fun theOpenSessionIsNeverUnread() {
        assertFalse(sessionUnread(updated = 200L, readAt = 0L, open = true))
    }

    @Test
    fun missingTimestampsDoNotMarkSessionsUnread() {
        assertFalse(sessionUnread(updated = 0L, readAt = 0L, open = false))
        assertFalse(sessionUnread(updated = -5L, readAt = 0L, open = false))
    }
}
