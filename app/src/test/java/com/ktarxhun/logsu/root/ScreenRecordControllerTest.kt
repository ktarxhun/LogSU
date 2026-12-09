package com.ktarxhun.logsu.root

import com.ktarxhun.logsu.data.model.TouchEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenRecordControllerTest {

    @Test
    fun keepsStandard1080pPortraitDimensionsExact() {
        val (w, h) = ScreenRecordController.normalizeVideoDimensions(1080, 2400)
        assertEquals(1080, w)
        assertEquals(2400, h)
        assertEquals(0, w % 2)
        assertEquals(0, h % 2)
    }

    @Test
    fun scalesDownQhdAndNormalizesLandscapeOrder() {
        val (w, h) = ScreenRecordController.normalizeVideoDimensions(3200, 1440)
        assertTrue("Short side should be <= 1080, got $w", w <= 1080)
        assertTrue("Portrait height should exceed width: ${w}x${h}", h > w)
        assertEquals(0, w % 2)
        assertEquals(0, h % 2)
        assertEquals(1080, w)
        assertEquals(2400, h)
    }

    @Test
    fun enforcesEvenAndMinimumValidDimensions() {
        val (oddW, oddH) = ScreenRecordController.normalizeVideoDimensions(1081, 2341)
        assertEquals(0, oddW % 2)
        assertEquals(0, oddH % 2)
        assertTrue(oddW <= 1080)

        val (w, h) = ScreenRecordController.normalizeVideoDimensions(100, 120)
        assertEquals(240, w)
        assertEquals(320, h)
    }

    @Test
    fun buildSegmentTimelineAccumulatesMergedStartWithGap() {
        val timeline = ScreenRecordController.buildSegmentTimeline(
            listOf(
                1000L to 5000L,   // ilk segment: ilk kare 1000, sure 5000
                20000L to 3000L   // ikinci segment (ekran kapali bosluktan sonra)
            )
        )
        assertEquals(2, timeline.size)
        assertEquals(0L, timeline[0].mergedStartMs)
        // Ikinci segmentin ofseti: 5000 + 33 (segmentler arasi ~1 kare bosluk)
        assertEquals(5033L, timeline[1].mergedStartMs)
        assertEquals(20000L, timeline[1].firstFrameElapsedMs)
    }

    @Test
    fun buildSegmentTimelineReturnsEmptyWhenAnySyncMissing() {
        assertTrue(ScreenRecordController.buildSegmentTimeline(listOf(1000L to 5000L, null)).isEmpty())
        assertTrue(ScreenRecordController.buildSegmentTimeline(emptyList()).isEmpty())
    }

    @Test
    fun mapTouchTimestampZeroesStartupDelayAndDropsGaps() {
        val timeline = ScreenRecordController.buildSegmentTimeline(
            listOf(1000L to 5000L, 20000L to 3000L)
        )
        // Ilk segment baslangici -> video 0 (baslangictaki ~2 sn gecikme sifirlanir)
        assertEquals(0L, ScreenRecordController.mapTouchTimestamp(1000L, timeline))
        // Ilk segment icinde 2000 ms sonra -> video 2000
        assertEquals(2000L, ScreenRecordController.mapTouchTimestamp(3000L, timeline))
        // Ikinci segment icinde -> mergedStart (5033) + segment ici ofset (1000)
        assertEquals(6033L, ScreenRecordController.mapTouchTimestamp(21000L, timeline))
        // Ekran-kapali bosluktaki olay (segmentler arasinda) -> null (atilir)
        assertNull(ScreenRecordController.mapTouchTimestamp(10000L, timeline))
        // Kayit baslamadan onceki olay -> null
        assertNull(ScreenRecordController.mapTouchTimestamp(500L, timeline))
    }

    @Test
    fun remapTouchLinesRewritesTimestampsAndDropsOutOfRange() {
        val timeline = ScreenRecordController.buildSegmentTimeline(listOf(1000L to 5000L))
        val rawLines = listOf(
            TouchEvent(1000L, 0.5f, 0.5f, 0, 0).toLogLine(),  // -> 0
            TouchEvent(3000L, 0.4f, 0.6f, 0, 0).toLogLine(),  // -> 2000
            TouchEvent(500L, 0.1f, 0.1f, 0, 0).toLogLine()    // kayit oncesi -> atilir
        )
        val remapped = ScreenRecordController.remapTouchLines(rawLines, timeline)
        assertEquals(2, remapped.size)
        assertEquals(0L, TouchEvent.fromLogLine(remapped[0])!!.timestampMs)
        assertEquals(2000L, TouchEvent.fromLogLine(remapped[1])!!.timestampMs)
        // Normalize koordinatlar ve slot korunur
        assertEquals(0.5f, TouchEvent.fromLogLine(remapped[0])!!.x, 0.0001f)

        // Bos zaman cizelgesi -> satirlar oldugu gibi kalir
        assertEquals(rawLines, ScreenRecordController.remapTouchLines(rawLines, emptyList()))
    }
}
