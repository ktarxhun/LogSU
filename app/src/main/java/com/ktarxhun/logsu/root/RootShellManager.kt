package com.ktarxhun.logsu.root

import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class TouchDeviceInfo(
    val devicePath: String,
    val minX: Int = 0,
    val maxX: Int = 1079,
    val minY: Int = 0,
    val maxY: Int = 2399
) {
    fun normalizeX(rawX: Float): Float {
        val span = (maxX - minX).toFloat()
        return if (span > 0f) ((rawX - minX) / span).coerceIn(0f, 1f) else 0f
    }

    fun normalizeY(rawY: Float): Float {
        val span = (maxY - minY).toFloat()
        return if (span > 0f) ((rawY - minY) / span).coerceIn(0f, 1f) else 0f
    }
}

object RootShellManager {
    private const val TAG = "RootShellManager"
    private const val NON_ROOT_RETRY_COOLDOWN_MS = 60_000L
    private val AXIS_MIN_REGEX = Regex("""min\s+(-?\d+)""")
    private val AXIS_MAX_REGEX = Regex("""max\s+(-?\d+)""")

    @Volatile
    private var cachedTouchDeviceInfo: TouchDeviceInfo? = null
    @Volatile
    private var lastNonRootRetryElapsedMs: Long = 0L
    private val interactiveMutex = Mutex()

    fun isRootCached(): Boolean {
        return try {
            val cached = Shell.getCachedShell()
            cached != null && cached.isAlive && cached.isRoot
        } catch (_: Exception) {
            false
        }
    }

    fun isRootAvailable(): Boolean {
        if (isMainThread()) {
            Log.w(TAG, "isRootAvailable ana thread uzerinde cagrildi, onbellek donuluyor")
            return isRootCached()
        }

        return try {
            acquireRootShell() != null
        } catch (e: Exception) {
            Log.e(TAG, "Root kontrol hatasi", e)
            false
        }
    }

    /**
     * On plan arayuzunden cagrilir: daha once non-root shell onbelleklendiyse temizler
     * ve Magisk/KernelSU uzerinden kullaniciya root onay penceresi cikarir.
     */
    suspend fun ensureRootInteractive(): Boolean = withContext(Dispatchers.IO) {
        interactiveMutex.withLock {
            try {
                val cached = Shell.getCachedShell()
                if (cached != null && cached.isAlive && cached.isRoot) {
                    return@withLock true
                }
                if (cached != null) {
                    try {
                        cached.close()
                    } catch (_: Exception) {}
                }
                lastNonRootRetryElapsedMs = safeElapsedRealtime()
                val shell = Shell.getShell()
                shell.isAlive && shell.isRoot
            } catch (e: Exception) {
                Log.e(TAG, "Etkilesimli root isteme hatasi", e)
                false
            }
        }
    }

    fun shellQuote(value: String): String {
        return "'" + value.replace("'", "'\\''") + "'"
    }

    fun execute(cmd: String): List<String> {
        return try {
            val shell = acquireRootShell()
            if (shell == null) {
                // Non-root kabukta komutu sessizce calistirmak yaniltici sonuc uretir.
                Log.w(TAG, "Root kabugu yok, komut calistirilmadi: ${preview(cmd)}")
                return emptyList()
            }
            val out = ArrayList<String>()
            val err = ArrayList<String>()
            val result = shell.newJob().add(cmd).to(out, err).exec()
            if (!result.isSuccess) {
                Log.e(
                    TAG,
                    "Komut basarisiz (exit=${result.code}): ${preview(cmd)} | " +
                        "out=${result.out.take(2)} err=${result.err.take(2)}"
                )
            }
            result.out
        } catch (e: Exception) {
            Log.e(TAG, "Komut calistirma hatasi: ${preview(cmd)}", e)
            emptyList()
        }
    }

    /**
     * Root sureclerinin /proc/<pid> gorunurlugu uygulama UID'sine hidepid=2 ve SELinux
     * nedeniyle kapali oldugundan canlilik kontrolu mutlaka root kabugunda yapilir.
     */
    fun isProcessAlive(pid: Int): Boolean {
        if (pid <= 0) return false
        return executeSingle("if [ -d /proc/$pid ]; then echo 1; else echo 0; fi").trim() == "1"
    }

    private fun acquireRootShell(): Shell? {
        val cached = runCatching { Shell.getCachedShell() }.getOrNull()
        if (cached != null) {
            if (cached.isAlive && cached.isRoot) return cached
            if (isMainThread()) return null
            // Erken acilis/zaman asimi sonucu non-root veya olu kabuk onbellekte kaldiysa belirli aralikla yenile.
            val now = safeElapsedRealtime()
            val shouldRetry = !cached.isAlive || (now - lastNonRootRetryElapsedMs >= NON_ROOT_RETRY_COOLDOWN_MS)
            if (!shouldRetry) return null
            lastNonRootRetryElapsedMs = now
            runCatching { cached.close() }
        }
        // Onbellekte kabuk yoksa root kabugu istenir; ana thread uzerinde bloklayici istek yapilmaz.
        if (isMainThread()) {
            Log.w(TAG, "Root kabugu onbellekte yok, ana thread uzerinde root istenmiyor")
            return null
        }
        return runCatching { Shell.getShell() }.getOrNull()?.takeIf { it.isAlive && it.isRoot }
    }

    private fun safeElapsedRealtime(): Long = runCatching {
        SystemClock.elapsedRealtime()
    }.getOrElse { System.currentTimeMillis() }

    private fun isMainThread(): Boolean = runCatching {
        val main = Looper.getMainLooper()
        main != null && Looper.myLooper() == main
    }.getOrDefault(false)

    private fun preview(cmd: String): String =
        if (cmd.length > 160) cmd.take(160) + "..." else cmd

    fun executeSingle(cmd: String): String {
        return execute(cmd).joinToString("\n")
    }

    fun findTouchDevice(): String? = findTouchDeviceInfo()?.devicePath

    fun findTouchDeviceInfo(): TouchDeviceInfo? {
        cachedTouchDeviceInfo?.let { return it }
        val out = execute("getevent -p")
        val parsed = parseTouchDeviceInfo(out)
        if (parsed != null) {
            cachedTouchDeviceInfo = parsed
            return parsed
        }
        val hasEvent1 = executeSingle("if [ -e /dev/input/event1 ]; then echo 1; fi").trim() == "1"
        return if (hasEvent1) TouchDeviceInfo("/dev/input/event1") else null
    }

    internal fun parseTouchDeviceInfo(lines: List<String>): TouchDeviceInfo? {
        var currentDevice: String? = null
        var currentHasMtX = false
        var currentMinX = 0
        var currentMaxX = 1079
        var currentMinY = 0
        var currentMaxY = 2399
        var fallbackDevice: String? = null

        fun buildCurrentIfReady(): TouchDeviceInfo? {
            val dev = currentDevice ?: return null
            if (!currentHasMtX) return null
            return TouchDeviceInfo(
                devicePath = dev,
                minX = currentMinX,
                maxX = currentMaxX,
                minY = currentMinY,
                maxY = currentMaxY
            )
        }

        for (line in lines) {
            if (line.startsWith("add device")) {
                buildCurrentIfReady()?.let { return it }
                val parts = line.split(":")
                currentDevice = if (parts.size >= 2) parts[1].trim() else null
                currentHasMtX = false
                currentMinX = 0
                currentMaxX = 1079
                currentMinY = 0
                currentMaxY = 2399
                continue
            }

            if (currentDevice == null) continue

            val isXAxis = line.contains("ABS_MT_POSITION_X") || line.contains(" 0035 ") || line.trimStart().startsWith("0035 ")
            val isYAxis = line.contains("ABS_MT_POSITION_Y") || line.contains(" 0036 ") || line.trimStart().startsWith("0036 ")

            if (isXAxis) {
                currentHasMtX = true
                AXIS_MIN_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { currentMinX = it }
                AXIS_MAX_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
                    if (it > currentMinX) currentMaxX = it
                }
            } else if (isYAxis) {
                AXIS_MIN_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { currentMinY = it }
                AXIS_MAX_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
                    if (it > currentMinY) currentMaxY = it
                }
            }

            if (fallbackDevice == null &&
                (line.contains("input_mt", ignoreCase = true) || line.contains("TOUCH", ignoreCase = true))
            ) {
                fallbackDevice = currentDevice
            }
        }

        buildCurrentIfReady()?.let { return it }
        return fallbackDevice?.let { TouchDeviceInfo(it) }
    }
}
