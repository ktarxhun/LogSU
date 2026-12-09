package com.ktarxhun.logsu.util

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class StorageGuardTest {

    @Test
    fun allowsContinueWhenAllLimitsUnderThreshold() {
        val reason = StorageGuard.evaluateStop(
            freeBytes = 5_000_000_000L,
            sessionBytes = 100_000_000L,
            sessionDurationMs = 10L * 60L * 1000L
        )
        assertNull(reason)
    }

    @Test
    fun stopsWhenFreeSpaceLow() {
        val reason = StorageGuard.evaluateStop(
            freeBytes = 500_000_000L, // 0.5 GB < 1 GB
            sessionBytes = 10_000_000L,
            sessionDurationMs = 1_000L
        )
        assertNotNull(reason)
    }

    @Test
    fun stopsWhenSessionSizeExceedsCap() {
        val reason = StorageGuard.evaluateStop(
            freeBytes = 5_000_000_000L,
            sessionBytes = StorageGuard.MAX_SESSION_BYTES,
            sessionDurationMs = 1_000L
        )
        assertNotNull(reason)
    }

    @Test
    fun stopsWhenSessionTooLong() {
        val reason = StorageGuard.evaluateStop(
            freeBytes = 5_000_000_000L,
            sessionBytes = 10_000_000L,
            sessionDurationMs = StorageGuard.MAX_SESSION_DURATION_MS
        )
        assertNotNull(reason)
    }
}
