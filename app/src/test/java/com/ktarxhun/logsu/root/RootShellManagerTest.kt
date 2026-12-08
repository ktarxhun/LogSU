package com.ktarxhun.logsu.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RootShellManagerTest {

    @Test
    fun parsesTouchDeviceWithHighPrecisionAxisRanges() {
        val geteventOutput = listOf(
            "add device 1: /dev/input/event0",
            "  name:     \"gpio-keys\"",
            "add device 2: /dev/input/event3",
            "  name:     \"fts_ts\"",
            "  events:",
            "    ABS (0003): 0035  : value 0, min 0, max 10799, fuzz 0, flat 0, resolution 0",
            "                0036  : value 0, min 0, max 23999, fuzz 0, flat 0, resolution 0",
            "add device 3: /dev/input/event4",
            "  name:     \"uinput-fpc\""
        )

        val info = RootShellManager.parseTouchDeviceInfo(geteventOutput)
        assertNotNull(info)
        assertEquals("/dev/input/event3", info!!.devicePath)
        assertEquals(0, info.minX)
        assertEquals(10799, info.maxX)
        assertEquals(0, info.minY)
        assertEquals(23999, info.maxY)
        assertEquals(0.5f, info.normalizeX(5399.5f), 0.001f)
        assertEquals(1.0f, info.normalizeY(30000f), 0.001f)
        assertEquals(0.0f, info.normalizeX(-10f), 0.001f)
    }

    @Test
    fun parsesSymbolicAbsMtAxisNames() {
        val geteventOutput = listOf(
            "add device 1: /dev/input/event2",
            "  name:     \"goodix_ts\"",
            "  ABS_MT_POSITION_X : value 0, min 10, max 4095, fuzz 0",
            "  ABS_MT_POSITION_Y : value 0, min 20, max 8191, fuzz 0"
        )

        val info = RootShellManager.parseTouchDeviceInfo(geteventOutput)
        assertNotNull(info)
        assertEquals("/dev/input/event2", info!!.devicePath)
        assertEquals(10, info.minX)
        assertEquals(4095, info.maxX)
        assertEquals(20, info.minY)
        assertEquals(8191, info.maxY)
    }

    @Test
    fun returnsFallbackDeviceOrNullWhenNoMtAxisPresent() {
        val withFallback = listOf(
            "add device 1: /dev/input/event5",
            "  name:     \"virtual_touch_panel\""
        )
        val fallback = RootShellManager.parseTouchDeviceInfo(withFallback)
        assertNotNull(fallback)
        assertEquals("/dev/input/event5", fallback!!.devicePath)

        val noTouch = listOf(
            "add device 1: /dev/input/event0",
            "  name:     \"power_button\""
        )
        assertNull(RootShellManager.parseTouchDeviceInfo(noTouch))
    }

    @Test
    fun shellQuoteEscapesSingleQuotesSafely() {
        assertEquals("'simple/path.wav'", RootShellManager.shellQuote("simple/path.wav"))
        assertEquals("'a'\\''b; rm -rf /'", RootShellManager.shellQuote("a'b; rm -rf /"))
    }
}
