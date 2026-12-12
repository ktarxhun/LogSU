package com.ktarxhun.logsu.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSettingsTest {

    @Test
    fun `null numara gizli sayilir`() {
        assertTrue(AppSettings.isHiddenNumber(null))
    }

    @Test
    fun `bos veya bosluk numara gizli sayilir`() {
        assertTrue(AppSettings.isHiddenNumber(""))
        assertTrue(AppSettings.isHiddenNumber("   "))
    }

    @Test
    fun `Bilinmeyen gizli sayilir (buyuk-kucuk harf farketmez)`() {
        assertTrue(AppSettings.isHiddenNumber("Bilinmeyen"))
        assertTrue(AppSettings.isHiddenNumber("bilinmeyen"))
    }

    @Test
    fun `rakam icermeyen metin gizli sayilir`() {
        assertTrue(AppSettings.isHiddenNumber("Private"))
        assertTrue(AppSettings.isHiddenNumber("Gizli Numara"))
    }

    @Test
    fun `gercek numara gizli sayilmaz`() {
        assertFalse(AppSettings.isHiddenNumber("+905321234567"))
        assertFalse(AppSettings.isHiddenNumber("05321234567"))
        assertFalse(AppSettings.isHiddenNumber("112"))
    }
}
