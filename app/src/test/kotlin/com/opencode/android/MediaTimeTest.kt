package com.opencode.android

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaTimeTest {

    @Test
    fun unknownAndNegativeDurationsReadZero() {
        assertEquals("0:00", formatMediaTime(0))
        assertEquals("0:00", formatMediaTime(-1))
        assertEquals("0:00", formatMediaTime(999))
    }

    @Test
    fun minutesAndSecondsArePadded() {
        assertEquals("0:01", formatMediaTime(1_000))
        assertEquals("1:05", formatMediaTime(65_000))
        assertEquals("59:59", formatMediaTime(3_599_000))
    }

    @Test
    fun hoursAppearOnlyWhenNeeded() {
        assertEquals("1:00:00", formatMediaTime(3_600_000))
        assertEquals("2:03:04", formatMediaTime(7_384_000))
    }
}
