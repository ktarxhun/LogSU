package com.ktarxhun.logsu.ui.player

import com.ktarxhun.logsu.data.model.TouchEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchOverlayUtilsTest {

    @Test
    fun findActiveTouchesUsesWindowAndExcludesUpEvents() {
        val events = listOf(
            TouchEvent(100L, 0.1f, 0.2f, 0),
            TouchEvent(950L, 0.2f, 0.3f, 0),
            TouchEvent(1000L, 0.3f, 0.4f, 1), // UP olayi cizilmemeli
            TouchEvent(1050L, 0.4f, 0.5f, 0),
            TouchEvent(1200L, 0.5f, 0.6f, 0)
        )

        val active = findActiveTouchesAt(events, currentPlaybackMs = 1000L, windowMs = 120L)
        assertEquals(2, active.size)
        assertEquals(950L, active[0].timestampMs)
        assertEquals(1050L, active[1].timestampMs)

        assertTrue(findActiveTouchesAt(events, currentPlaybackMs = 5000L).isEmpty())
        assertTrue(findActiveTouchesAt(emptyList(), currentPlaybackMs = 1000L).isEmpty())
    }

    @Test
    fun resolvesBothNormalizedAndLegacyPixelCoordinates() {
        val normalized = resolveNormalizedTouchPoint(TouchEvent(0L, 0.25f, 0.75f, 0))
        assertEquals(0.25f, normalized.first, 0.0001f)
        assertEquals(0.75f, normalized.second, 0.0001f)

        val legacy = resolveNormalizedTouchPoint(TouchEvent(0L, 539.5f, 1199.5f, 0))
        assertEquals(0.5f, legacy.first, 0.001f)
        assertEquals(0.5f, legacy.second, 0.001f)

        val clamped = resolveNormalizedTouchPoint(TouchEvent(0L, 9999f, -5f, 0))
        assertEquals(1.0f, clamped.first, 0.0001f)
        assertEquals(0.0f, clamped.second, 0.0001f)
    }
}
