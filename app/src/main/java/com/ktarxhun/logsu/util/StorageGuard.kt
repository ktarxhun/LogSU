package com.ktarxhun.logsu.util

import android.util.Log
import java.io.File

/**
 * Emanet (koruma) modu acik unutuldugunda cihaz depolamasinin dolmasini onleyen depolama korumasi.
 *
 * Iki katman:
 *  1. Baslatmada: en az [MIN_FREE_BYTES_TO_START] bos alan yoksa oturum hic baslatilmaz.
 *  2. Oturum sirasinda [CHECK_INTERVAL_MS] araliklarla; su kosullardan biri olursa oturum
 *     temiz sekilde durdurulur:
 *       - bos alan [MIN_FREE_BYTES_RUNTIME] altina duserse,
 *       - emanet kayit klasoru [MAX_SESSION_BYTES] boyutunu asarsa,
 *       - oturum suresi [MAX_SESSION_DURATION_MS] degerini asarsa.
 *
 * Karar mantigi ([evaluateStop]) saf (I/O'suz) tutuldugu icin birim testi yapilabilir.
 */
object StorageGuard {
    private const val TAG = "StorageGuard"

    const val MIN_FREE_BYTES_TO_START = 1_500_000_000L   // 1.5 GB
    const val MIN_FREE_BYTES_RUNTIME = 1_000_000_000L    // 1.0 GB
    const val MAX_SESSION_BYTES = 2_000_000_000L         // 2.0 GB
    const val MAX_SESSION_DURATION_MS = 2L * 60L * 60L * 1000L // 2 saat
    const val CHECK_INTERVAL_MS = 15_000L

    /** Kullanilabilir (uygulamanin yazabilecegi) bos alan; hata olursa Long.MAX_VALUE (engel degil). */
    fun usableSpaceBytes(dir: File): Long {
        return try {
            val space = dir.usableSpace
            if (space <= 0L) Long.MAX_VALUE else space
        } catch (e: Exception) {
            Log.w(TAG, "Bos alan okunamadi: ${dir.absolutePath}", e)
            Long.MAX_VALUE
        }
    }

    /** Verilen klasordeki dosyalarin toplam boyutu (ozyinelemeli, yalnizca duz dosyalar). */
    fun directorySizeBytes(dir: File): Long {
        return try {
            if (!dir.exists()) return 0L
            var total = 0L
            dir.walkTopDown().forEach { f ->
                if (f.isFile) total += f.length()
            }
            total
        } catch (e: Exception) {
            Log.w(TAG, "Klasor boyutu hesaplanamadi: ${dir.absolutePath}", e)
            0L
        }
    }

    /** Oturum baslatmak icin yeterli bos alan var mi. */
    fun hasEnoughToStart(dir: File): Boolean {
        return usableSpaceBytes(dir) >= MIN_FREE_BYTES_TO_START
    }

    /**
     * Oturumun durdurulmasi gerekip gerekmedigini degerlendirir.
     * Durdurulmaliysa kisa bir sebep dizesi, aksi halde null doner (saf fonksiyon).
     */
    fun evaluateStop(freeBytes: Long, sessionBytes: Long, sessionDurationMs: Long): String? {
        if (freeBytes < MIN_FREE_BYTES_RUNTIME) {
            return "dusuk depolama (bos alan ${freeBytes / 1_000_000L} MB < ${MIN_FREE_BYTES_RUNTIME / 1_000_000L} MB)"
        }
        if (sessionBytes >= MAX_SESSION_BYTES) {
            return "oturum boyutu siniri (${sessionBytes / 1_000_000L} MB >= ${MAX_SESSION_BYTES / 1_000_000L} MB)"
        }
        if (sessionDurationMs >= MAX_SESSION_DURATION_MS) {
            return "oturum sure siniri (${sessionDurationMs / 60_000L} dk >= ${MAX_SESSION_DURATION_MS / 60_000L} dk)"
        }
        return null
    }

    /**
     * Canli dizin ve zaman bilgisiyle durdurma karari verir (I/O yapar, [evaluateStop]'u cagirir).
     */
    fun evaluateStopForDir(dir: File, sessionStartMs: Long, nowMs: Long): String? {
        val free = usableSpaceBytes(dir)
        val used = directorySizeBytes(dir)
        val duration = (nowMs - sessionStartMs).coerceAtLeast(0L)
        return evaluateStop(free, used, duration)
    }
}
