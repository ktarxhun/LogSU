package com.ktarxhun.logsu.util

import android.content.Context

/**
 * Kullanici tercihlerini saklayan basit SharedPreferences sarmalayici.
 * CallReceiver'in kendi durum prefs'inden ayridir; burada yalnizca kalici kullanici ayarlari tutulur.
 */
object AppSettings {
    private const val PREFS_NAME = "logsu_settings"
    private const val KEY_ONLY_HIDDEN_NUMBERS = "only_hidden_numbers"
    private const val KEY_ONLY_UNKNOWN_NUMBERS = "only_unknown_numbers"
    private const val KEY_RECORD_WHATSAPP_CALLS = "record_whatsapp_calls"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Acikken yalnizca numarasi gizli/bilinmeyen GSM aramalari kaydedilir. */
    fun isOnlyHiddenNumbers(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ONLY_HIDDEN_NUMBERS, false)

    fun setOnlyHiddenNumbers(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ONLY_HIDDEN_NUMBERS, enabled).apply()
    }

    /** Acikken yalnizca rehberde kayitli olmayan numaralar (gizliler dahil) kaydedilir. */
    fun isOnlyUnknownNumbers(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ONLY_UNKNOWN_NUMBERS, false)

    fun setOnlyUnknownNumbers(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ONLY_UNKNOWN_NUMBERS, enabled).apply()
    }

    /** Acikken WhatsApp VoIP aramalari LogSU tarafindan kaydedilir. */
    fun isRecordWhatsAppCalls(context: Context): Boolean =
        prefs(context).getBoolean(KEY_RECORD_WHATSAPP_CALLS, true)

    fun setRecordWhatsAppCalls(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_RECORD_WHATSAPP_CALLS, enabled).apply()
    }

    /**
     * GSM aramasinin kullanici filtrelerine gore saklanip saklanmayacagina karar verir.
     * - onlyHidden aciksa yalnizca gizli numaralar saklanir.
     * - onlyUnknown aciksa rehberde kayitli (isContact=true) numaralar elenir.
     */
    fun shouldKeepGsmCall(
        onlyHidden: Boolean,
        onlyUnknown: Boolean,
        phoneNumber: String?,
        isContact: Boolean
    ): Boolean {
        if (onlyHidden && !isHiddenNumber(phoneNumber)) return false
        if (onlyUnknown && isContact) return false
        return true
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
