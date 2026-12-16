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

    @Test
    fun `filtre kapaliyken tum GSM aramalari saklanir`() {
        assertTrue(AppSettings.shouldKeepGsmCall(onlyHidden = false, onlyUnknown = false, phoneNumber = "05321234567", isContact = true))
        assertTrue(AppSettings.shouldKeepGsmCall(onlyHidden = false, onlyUnknown = false, phoneNumber = "05321234567", isContact = false))
        assertTrue(AppSettings.shouldKeepGsmCall(onlyHidden = false, onlyUnknown = false, phoneNumber = "Bilinmeyen", isContact = false))
    }

    @Test
    fun `sadece kayitli olmayanlar acikken rehberdekiler elenir`() {
        assertFalse(AppSettings.shouldKeepGsmCall(onlyHidden = false, onlyUnknown = true, phoneNumber = "05321234567", isContact = true))
        assertTrue(AppSettings.shouldKeepGsmCall(onlyHidden = false, onlyUnknown = true, phoneNumber = "05321234567", isContact = false))
        assertTrue(AppSettings.shouldKeepGsmCall(onlyHidden = false, onlyUnknown = true, phoneNumber = "Bilinmeyen", isContact = false))
    }

    @Test
    fun `sadece gizli numaralar acikken sadece gizliler kalir`() {
        assertFalse(AppSettings.shouldKeepGsmCall(onlyHidden = true, onlyUnknown = true, phoneNumber = "05321234567", isContact = false))
        assertTrue(AppSettings.shouldKeepGsmCall(onlyHidden = true, onlyUnknown = true, phoneNumber = "Bilinmeyen", isContact = false))
    }
}
