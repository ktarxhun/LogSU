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
     *
     * Zaman damgasi olarak HAM `SystemClock.elapsedRealtime()` (mutlak, sistem geneli monotonik)
     * yazilir; oturum kapanisinda ScreenRecordController segment `.sync` zaman cizelgesine gore
     * video PTS'sine yeniden eslenir. Boylece app_process ekran kaydinin ~2 sn gec baslamasindan
     * kaynaklanan dokunma gecikmesi ve ekran-kapali bosluklar sifirlanir.
     * `startTimeMs` artik zaman damgasinda kullanilmaz (geriye donuk imza korundu).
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

                var currentSlot = 0
                val activeSlots = HashSet<Int>()
                // Slot bazli konum: X ve Y gelmeden (0,0) yazilmasin.
                val slotX = HashMap<Int, Float>()
                val slotY = HashMap<Int, Float>()
                val slotHasPos = HashSet<Int>()
                val slotLastWriteMs = HashMap<Int, Long>()
                // Tek dokunmali (BTN_TOUCH tabanli, MT olmayan) aygitlar icin yedek durum.
                var btnTouchDown = false
                var hasMtSlots = false
                // 120 Hz ekranlarda ~16 ms ornekleme ile temiz kayit.
                val sampleIntervalMs = 16L

                outputTouchFile.bufferedWriter().use { writer ->
                    fun writeEvent(slot: Int, action: Int, nowMs: Long) {
                        val nx = deviceInfo.normalizeX(slotX[slot] ?: return)
                        val ny = deviceInfo.normalizeY(slotY[slot] ?: return)
                        val event = TouchEvent(nowMs, nx, ny, action, slot)
                        writer.write(event.toLogLine())
                        writer.newLine()
                        writer.flush()
                    }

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
                                hasMtSlots = true
                                lastToken.toIntOrNull(16)?.let { currentSlot = it }
                            } else if (trimmed.contains("ABS_MT_POSITION_X") || trimmed.contains(" 0035 ")) {
                                lastToken.toLongOrNull(16)?.toFloat()?.let { x ->
                                    slotX[currentSlot] = x
                                    if (slotY.containsKey(currentSlot)) slotHasPos.add(currentSlot)
                                }
                            } else if (trimmed.contains("ABS_MT_POSITION_Y") || trimmed.contains(" 0036 ")) {
                                lastToken.toLongOrNull(16)?.toFloat()?.let { y ->
                                    slotY[currentSlot] = y
                                    if (slotX.containsKey(currentSlot)) slotHasPos.add(currentSlot)
                                }
                            } else if (trimmed.contains("ABS_MT_TRACKING_ID")) {
                                hasMtSlots = true
                                if (lastToken.contains("ffffffff", ignoreCase = true)) {
                                    // Parmak kaldirildi: son konumda bir UP olayi yaz, sonra yuvayi temizle.
                                    if (currentSlot in activeSlots && currentSlot in slotHasPos) {
                                        writeEvent(currentSlot, 1, SystemClock.elapsedRealtime())
                                    }
                                    activeSlots.remove(currentSlot)
                                    slotHasPos.remove(currentSlot)
                                    slotX.remove(currentSlot)
                                    slotY.remove(currentSlot)
                                    slotLastWriteMs.remove(currentSlot)
                                } else {
                                    activeSlots.add(currentSlot)
                                }
                            } else if (trimmed.contains("BTN_TOUCH")) {
                                if (trimmed.contains("DOWN")) {
                                    btnTouchDown = true
                                    if (!hasMtSlots) activeSlots.add(0)
                                } else if (trimmed.contains("UP")) {
                                    btnTouchDown = false
                                    if (!hasMtSlots) {
                                        if (0 in slotHasPos) writeEvent(0, 1, SystemClock.elapsedRealtime())
                                        activeSlots.clear()
                                        slotHasPos.clear()
                                        slotX.clear()
                                        slotY.clear()
                                        slotLastWriteMs.clear()
                                    }
                                }
                            } else if (trimmed.contains("SYN_REPORT")) {
                                val nowMs = SystemClock.elapsedRealtime()
                                // Her aktif ve konumu bilinen yuva icin (en fazla ~16 ms'de bir) DOWN olayi yaz.
                                val slotsToWrite = if (hasMtSlots) activeSlots else if (btnTouchDown) setOf(0) else emptySet()
                                for (slot in slotsToWrite) {
                                    if (slot !in slotHasPos) continue
                                    val last = slotLastWriteMs[slot] ?: 0L
                                    if (nowMs - last < sampleIntervalMs) continue
                                    slotLastWriteMs[slot] = nowMs
                                    writeEvent(slot, 0, nowMs)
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
