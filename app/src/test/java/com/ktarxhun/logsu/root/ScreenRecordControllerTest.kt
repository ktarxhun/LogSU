package com.ktarxhun.logsu.root

import org.junit.Assert.assertEquals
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
}
