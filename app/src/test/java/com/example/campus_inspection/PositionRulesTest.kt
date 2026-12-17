package com.example.campus_inspection

import org.junit.Assert.*
import org.junit.Test

class PositionRulesTest {
    @Test fun liveAndCachedPositionsHaveDifferentTimeLimits() {
        assertTrue(usableFix(20_000_000_000L, 5f, 60))
        assertFalse(usableFix(20_000_000_000L, 5f, 15))
        assertFalse(usableFix(61_000_000_000L, 5f, 60))
        assertFalse(usableFix(-1L, 5f, 15))
    }

    @Test fun rejectInvalidAccuracyAndIncreaseThresholdForWeakSignals() {
        assertFalse(usableFix(1L, 0f, 15))
        assertFalse(usableFix(1L, 51f, 15))
        assertEquals(3f, minMove(5f, 5f), 0f)
        assertEquals(12f, minMove(45f, 40f), 0f)
    }
}
