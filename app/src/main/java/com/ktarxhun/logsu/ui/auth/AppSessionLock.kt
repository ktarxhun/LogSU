package com.ktarxhun.logsu.ui.auth

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ktarxhun.logsu.service.GuardTileLaunchActivity

/**
 * Uygulama ici oturum kilidi:
 * Kullanici uygulamayi ilk actiginda kilidi actiktan sonra uygulama ici ekran gecislerinde
 * (orn. MainActivity <-> LogSuPlayerActivity) tekrar parmak izi istemez.
 * Uygulama tamamen arka plana gectiginde oturum tekrar kilitlenir.
 */
object AppSessionLock : Application.ActivityLifecycleCallbacks {
    private const val SUPPRESS_TIMEOUT_MS = 20_000L

    var isUnlocked by mutableStateOf(false)
        private set

    private var startedActivityCount = 0
    @Volatile
    private var suppressLockUntilElapsedMs: Long = 0L

    fun unlock() {
        isUnlocked = true
    }

    fun lock() {
        suppressLockUntilElapsedMs = 0L
        isUnlocked = false
    }

    /**
     * Sistem izin penceresi acildiginda Activity gecici olarak durabilir;
     * kisa sureli tek seferlik baskilama ile izin -> kilit sonsuz dongusu engellenir.
     */
    fun beginInternalSystemPrompt() {
        suppressLockUntilElapsedMs = SystemClock.elapsedRealtime() + SUPPRESS_TIMEOUT_MS
    }

    fun endInternalSystemPrompt() {
        suppressLockUntilElapsedMs = 0L
    }

    override fun onActivityStarted(activity: Activity) {
        if (activity is GuardTileLaunchActivity) return
        startedActivityCount++
    }

    override fun onActivityStopped(activity: Activity) {
        if (activity is GuardTileLaunchActivity) return
        startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
        val suppressed = SystemClock.elapsedRealtime() < suppressLockUntilElapsedMs
        // Yapilandirma degisimi (ekran dondurme vb.) veya aktif izin penceresi degilse kilitle
        if (startedActivityCount == 0 && !activity.isChangingConfigurations && !suppressed) {
            isUnlocked = false
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
