package com.ktarxhun.logsu.root

import android.os.SystemClock
import android.util.Log
import com.ktarxhun.logsu.data.model.TouchEvent
import kotlinx.coroutines.*
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

class TouchCaptureController {
    companion object {
        private const val TAG = "TouchCaptureController"
        private const val PID_LINE_PREFIX = "LOGSU_TOUCH_PID="
    }

    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val processLock = Any()

    @Volatile
    private var captureJob: Job? = null
    @Volatile
    private var process: Process? = null
    @Volatile
    private var remotePid: Int = -1
    @Volatile
    private var isCapturing = false

    /**
     * Dokunmatik giris aygitini dinleyerek normalize edilmis (0.0..1.0) koordinatlari
     * .touch dosyasina yazar.
     */
    fun startCapture(outputTouchFile: File, startTimeMs: Long) {
        synchronized(processLock) {
            if (isCapturing) return
            isCapturing = true
            remotePid = -1
        }

        captureJob = controllerScope.launch {
            try {
                val deviceInfo = RootShellManager.findTouchDeviceInfo()
                if (deviceInfo == null) {
                    Log.w(TAG, "Dokunmatik giris aygiti bulunamadi, dokunma kaydi devre disi birakildi")
                    isCapturing = false
                    return@launch
                }
                if (!isCapturing || !isActive) return@launch

                outputTouchFile.parentFile?.mkdirs()
                Log.i(
                    TAG,
                    "Dokunma yakalama baslatildi, aygit=${deviceInfo.devicePath} " +
                        "(x=${deviceInfo.minX}..${deviceInfo.maxX}, y=${deviceInfo.minY}..${deviceInfo.maxY})"
                )

                val quotedDev = RootShellManager.shellQuote(deviceInfo.devicePath)
                val proc = ProcessBuilder(
                    "su",
                    "-c",
                    "echo ${PID_LINE_PREFIX}\$\$; exec getevent -l $quotedDev"
                )
                    .redirectErrorStream(true)
                    .start()

                val shouldContinue = synchronized(processLock) {
                    if (!isCapturing) {
                        false
                    } else {
                        process = proc
                        true
                    }
                }
                if (!shouldContinue) {
                    runCatching { proc.destroyForcibly() }
                    return@launch
                }

                val reader = BufferedReader(InputStreamReader(proc.inputStream))
                val initialOffsetMs = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
                val captureBaseElapsedMs = SystemClock.elapsedRealtime()

                var currentSlot = 0
                val activeSlots = HashSet<Int>()
                var currentX = 0f
                var currentY = 0f
                var isDown = false
                var wasDown = false
                var hasBtnTouch = false

                outputTouchFile.bufferedWriter().use { writer ->
                    var line: String? = reader.readLine()
                    while (isCapturing && isActive && line != null) {
                        val trimmed = line.trim()
                        if (trimmed.startsWith(PID_LINE_PREFIX)) {
                            val parsedPid = trimmed.removePrefix(PID_LINE_PREFIX).trim().toIntOrNull() ?: -1
                            if (parsedPid > 0) {
                                synchronized(processLock) { remotePid = parsedPid }
                                if (!isCapturing) break
                            }
                        } else if (trimmed.isNotEmpty()) {
                            val tokens = trimmed.split("\\s+".toRegex())
                            val lastToken = tokens.lastOrNull() ?: ""

                            if (trimmed.contains("ABS_MT_SLOT")) {
                                lastToken.toIntOrNull(16)?.let { currentSlot = it }
                            } else if (trimmed.contains("ABS_MT_POSITION_X") || trimmed.contains(" 0035 ")) {
                                val hexVal = lastToken.toLongOrNull(16)?.toFloat()
                                if (hexVal != null) currentX = hexVal
                            } else if (trimmed.contains("ABS_MT_POSITION_Y") || trimmed.contains(" 0036 ")) {
                                val hexVal = lastToken.toLongOrNull(16)?.toFloat()
                                if (hexVal != null) currentY = hexVal
                            } else if (trimmed.contains("ABS_MT_TRACKING_ID")) {
                                if (lastToken.contains("ffffffff", ignoreCase = true)) {
                                    activeSlots.remove(currentSlot)
                                } else {
                                    activeSlots.add(currentSlot)
                                }
                                if (!hasBtnTouch) {
                                    isDown = activeSlots.isNotEmpty()
                                }
                            } else if (trimmed.contains("BTN_TOUCH")) {
                                hasBtnTouch = true
                                if (trimmed.contains("DOWN")) {
                                    isDown = true
                                } else if (trimmed.contains("UP")) {
                                    isDown = false
                                    activeSlots.clear()
                                }
                            } else if (trimmed.contains("SYN_REPORT")) {
                                if (isDown || wasDown) {
                                    val relTime = initialOffsetMs + (SystemClock.elapsedRealtime() - captureBaseElapsedMs)
                                    val action = if (isDown) 0 else 1
                                    val normX = deviceInfo.normalizeX(currentX)
                                    val normY = deviceInfo.normalizeY(currentY)
                                    val event = TouchEvent(relTime, normX, normY, action)
                                    writer.write(event.toLogLine())
                                    writer.newLine()
                                    writer.flush()
                                    wasDown = isDown
                                }
                            }
                        }
                        line = reader.readLine()
                    }
                }
            } catch (e: Exception) {
                if (isCapturing) {
                    Log.e(TAG, "Dokunma yakalama okuma hatasi", e)
                }
            } finally {
                isCapturing = false
                terminateActiveProcess()
            }
        }
    }

    private fun terminateActiveProcess() {
        val proc: Process?
        val pid: Int
        synchronized(processLock) {
            proc = process
            pid = remotePid
            process = null
            remotePid = -1
        }
        if (pid > 0) {
            runCatching {
                RootShellManager.execute("kill -15 $pid 2>/dev/null; kill -9 $pid 2>/dev/null")
            }
        }
        proc?.let { p ->
            runCatching { p.destroy() }
            if (p.isAlive) runCatching { p.destroyForcibly() }
        }
    }

    /**
     * Yakalamayi durdurur. Idempotenttir; servis yok edilirken kosulsuz cagrilabilir.
     */
    fun stopCapture() {
        isCapturing = false
        val pidToKill: Int
        val procToKill: Process?
        synchronized(processLock) {
            pidToKill = remotePid
            procToKill = process
            remotePid = -1
            process = null
        }

        try {
            if (pidToKill > 0) {
                controllerScope.launch {
                    runCatching {
                        RootShellManager.execute("kill -15 $pidToKill 2>/dev/null; kill -9 $pidToKill 2>/dev/null")
                    }
                }
            }
            procToKill?.let { proc ->
                runCatching { proc.destroy() }
                if (proc.isAlive) runCatching { proc.destroyForcibly() }
            }
            captureJob?.cancel()
            captureJob = null
        } catch (e: Exception) {
            Log.e(TAG, "Dokunma yakalama durdurma hatasi", e)
        }
    }
}
