package io.github.mangi.eta.ui.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RunDurationTest {
    @Test fun computesWallClockDelta() {
        assertEquals(12_300L, turnDurationMs(1_000L, 13_300L))
    }

    @Test fun missingOrInvalidEdgesDoNotInventDuration() {
        assertNull(turnDurationMs(null, 2_000L))
        assertNull(turnDurationMs(1_000L, null))
        assertNull(turnDurationMs(0L, 2_000L))
        assertNull(turnDurationMs(2_000L, 1_000L))
    }

    @Test fun clampsAbsurdlyLongRuns() {
        assertEquals(MAX_TURN_DURATION_MS, turnDurationMs(1_000L, 1_000L + MAX_TURN_DURATION_MS + 5L))
    }
}