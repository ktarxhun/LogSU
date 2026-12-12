package com.ktarxhun.logsu.util

import android.content.Context

/**
 * Kullanici tercihlerini saklayan basit SharedPreferences sarmalayici.
 * CallReceiver'in kendi durum prefs'inden ayridir; burada yalnizca kalici kullanici ayarlari tutulur.
 */
object AppSettings {
    private const val PREFS_NAME = "logsu_settings"
    private const val KEY_ONLY_HIDDEN_NUMBERS = "only_hidden_numbers"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Acikken yalnizca numarasi gizli/bilinmeyen GSM aramalari kaydedilir. */
    fun isOnlyHiddenNumbers(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ONLY_HIDDEN_NUMBERS, false)

    fun setOnlyHiddenNumbers(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ONLY_HIDDEN_NUMBERS, enabled).apply()
    }

    /**
     * Bir numaranin "gizli" (sebeke tarafindan verilmemis / withheld / restricted) sayilip
     * sayilmayacagini belirler. Android 10+ gizlilik kisitlari ve CallLog'da numarasi bos kalan
     * restricted aramalar nedeniyle, cozumlenemeyen numara pratikte gizli numaradir.
     */
    fun isHiddenNumber(number: String?): Boolean {
        if (number == null) return true
        val trimmed = number.trim()
        return trimmed.isEmpty() ||
            trimmed.equals("Bilinmeyen", ignoreCase = true) ||
            trimmed.none { it.isDigit() }
    }
}
