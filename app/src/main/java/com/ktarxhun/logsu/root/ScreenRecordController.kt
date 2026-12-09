package com.ktarxhun.logsu.root

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import com.ktarxhun.logsu.data.model.TouchEvent
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.ByteBuffer
import java.util.Collections

class ScreenRecordController {
    companion object {
        private const val TAG = "ScreenRecordController"
        private const val MAX_RECORD_DURATION_MS = 60L * 60L * 1000L
        private const val MAX_CONSECUTIVE_FAILURES = 5
        private const val MAX_SHORT_SIDE_PX = 1080
        // Segmentler arasi birlestirmede eklenen ~1 kare (33333 us) boslugun ms karsiligi.
        private const val INTER_SEGMENT_GAP_MS = 33L
        private val SEGMENT_NAME_REGEX = Regex(""".*_seg\d+\.mp4""")
        private val STOP_FLAG_REGEX = Regex("""rec_stop_\d+\.flag""")

        /**
         * `RootDisplayRecorder` tarafindan segment yanina yazilan `.sync` dosyasini okur:
         * "<ilkKareElapsedMs> <segmentSuresiMs>". Gecersizse null.
         */
        internal fun readSegmentSyncFile(syncFile: File): Pair<Long, Long>? {
            return try {
                if (!syncFile.exists()) return null
                val parts = syncFile.readText().trim().split(Regex("\\s+"))
                val firstFrame = parts.getOrNull(0)?.toLongOrNull() ?: return null
                val duration = parts.getOrNull(1)?.toLongOrNull() ?: return null
                if (firstFrame <= 0L || duration < 0L) return null
                firstFrame to duration
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Gecerli segmentlerin `.sync` dosyalarindan birlestirilmis video zaman cizelgesini kurar.
         * Herhangi bir segmentin `.sync` dosyasi yoksa (ornegin native screenrecord yedegi) bos liste
         * doner; bu durumda dokunma yeniden eslemesi guvenli sekilde atlanir.
         */
        internal fun buildSegmentTimeline(syncPairs: List<Pair<Long, Long>?>): List<SegmentSync> {
            if (syncPairs.isEmpty() || syncPairs.any { it == null }) return emptyList()
            val timeline = ArrayList<SegmentSync>(syncPairs.size)
            var mergedStart = 0L
            for (pair in syncPairs) {
                val (firstFrame, duration) = pair!!
                timeline.add(SegmentSync(firstFrame, duration, mergedStart))
                mergedStart += duration + INTER_SEGMENT_GAP_MS
            }
            return timeline
        }

        /**
         * Mutlak `elapsedRealtime` dokunma zaman damgasini birlestirilmis video konumuna (ms) esler.
         * Olay hicbir segmentin suresine denk gelmiyorsa (baslangictaki ~2 sn gecikme veya ekran-kapali
         * bosluk) null doner ve olay atilir.
         */
        internal fun mapTouchTimestamp(absElapsedMs: Long, timeline: List<SegmentSync>): Long? {
            for (seg in timeline) {
                val segEnd = seg.firstFrameElapsedMs + seg.durationMs
                if (absElapsedMs in seg.firstFrameElapsedMs..segEnd) {
                    return seg.mergedStartMs + (absElapsedMs - seg.firstFrameElapsedMs)
                }
            }
            return null
        }

        /**
         * Ham `.touch` satirlarini (mutlak elapsedRealtime) segment zaman cizelgesine gore
         * video-goreli ms'ye yeniden esler. Zaman cizelgesi bossa satirlar oldugu gibi birakilir.
         */
        internal fun remapTouchLines(rawLines: List<String>, timeline: List<SegmentSync>): List<String> {
            if (timeline.isEmpty()) return rawLines
            val out = ArrayList<String>(rawLines.size)
            for (line in rawLines) {
                if (line.isBlank()) continue
                val ev = TouchEvent.fromLogLine(line) ?: continue
                val mapped = mapTouchTimestamp(ev.timestampMs, timeline) ?: continue
                out.add(ev.copy(timestampMs = mapped).toLogLine())
            }
            return out
        }

        internal fun normalizeVideoDimensions(rawWidth: Int, rawHeight: Int): Pair<Int, Int> {
            val safeW = rawWidth.coerceAtLeast(240)
            val safeH = rawHeight.coerceAtLeast(320)
            val portraitW = minOf(safeW, safeH)
            val portraitH = maxOf(safeW, safeH)
            val scale = if (portraitW > MAX_SHORT_SIDE_PX) {
                MAX_SHORT_SIDE_PX.toFloat() / portraitW.toFloat()
            } else {
                1f
            }
            val scaledW = ((portraitW * scale).toInt() and 1.inv()).coerceAtLeast(240)
            val scaledH = ((portraitH * scale).toInt() and 1.inv()).coerceAtLeast(320)
            return scaledW to scaledH
        }
    }

    /**
     * Birlestirilmis videodaki tek bir ekran kaydi segmentinin zaman konumu.
     * [firstFrameElapsedMs] segmentin ilk karesinin mutlak `SystemClock.elapsedRealtime()` degeri,
     * [durationMs] segment video suresi, [mergedStartMs] ise segmentin nihai videodaki baslangic ofseti.
     */
    data class SegmentSync(
        val firstFrameElapsedMs: Long,
        val durationMs: Long,
        val mergedStartMs: Long
    )

    private val stateMutex = Mutex()
    private val activeProcessLock = Any()
    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var shouldRecord = false
    @Volatile
    private var isScreenInteractive: Boolean = true
    @Volatile
    private var activePid: Int = -1
    @Volatile
    private var activeStopFile: File? = null
    private var supervisorJob: Job? = null
    private var targetOutputFile: File? = null
    private val segmentFiles = Collections.synchronizedList(mutableListOf<File>())

    fun setScreenInteractive(interactive: Boolean) {
        isScreenInteractive = interactive
    }

    /**
     * Root yetkisiyle arka planda surekli ekran kaydi baslatir.
     * Android 14+ uzerinde VirtualDisplay tabanli RootDisplayRecorder kullanir,
     * desteklenmeyen ortamlarda native screenrecord yedegine gecer.
     */
    suspend fun startRecording(
        context: Context,
        outputFile: File,
        bitRate: Int = 4000000,
        size: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        stateMutex.withLock {
            if (shouldRecord) return@withContext true

            if (!RootShellManager.isRootAvailable()) {
                Log.w(TAG, "Root yetkisi yok, ekran kaydi baslatilamadi")
                return@withContext false
            }

            targetOutputFile = outputFile
            segmentFiles.clear()
            synchronized(activeProcessLock) {
                activeStopFile = null
                activePid = -1
            }
            shouldRecord = true

            // Yalnizca takili kalmis eski screenrecord sureci varsa temizle
            RootShellManager.execute("if pidof screenrecord >/dev/null 2>&1; then killall -2 screenrecord 2>/dev/null; sleep 0.2; fi")
            cleanupOrphanedRecorders(context, outputFile)

            val powerManager = context.getSystemService(PowerManager::class.java)
            val apkPath = context.packageCodePath
            val (width, height) = resolveRecordingDimensions(context, size)
            val resolvedSize = "${width}x${height}"

            val nativeTimeLimitArg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) "0" else "180"
            val appPid = Process.myPid()

            supervisorJob = controllerScope.launch {
                var partIdx = 0
                var consecutiveFailures = 0
                var useVirtualDisplay = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !apkPath.isNullOrBlank()

                while (shouldRecord && isActive) {
                    if (!isScreenInteractive || (powerManager?.isInteractive == false)) {
                        delay(250)
                        continue
                    }

                    if (!RootShellManager.isRootAvailable()) {
                        Log.w(TAG, "Root kabugu erisilemez, ekran kaydi dongusu durduruluyor")
                        break
                    }

                    val segFile = File(
                        outputFile.parentFile,
                        "${outputFile.nameWithoutExtension}_seg${partIdx++}.mp4"
                    )
                    val errFile = File(context.cacheDir, "screenrecord_err.log")
                    val stopFile = File(context.filesDir, "rec_stop_${System.nanoTime()}.flag")

                    val usingDisplayRecorder = useVirtualDisplay
                    val cmd = if (usingDisplayRecorder) {
                        synchronized(activeProcessLock) { activeStopFile = stopFile }
                        "rm -f ${RootShellManager.shellQuote(stopFile.absolutePath)}; " +
                            "CLASSPATH=${RootShellManager.shellQuote(apkPath!!)} app_process /system/bin " +
                            "com.ktarxhun.logsu.root.RootDisplayRecorder " +
                            "${RootShellManager.shellQuote(segFile.absolutePath)} $width $height $bitRate " +
                            "${RootShellManager.shellQuote(stopFile.absolutePath)} $appPid $MAX_RECORD_DURATION_MS " +
                            "</dev/null >/dev/null 2>${RootShellManager.shellQuote(errFile.absolutePath)} & echo \$!"
                    } else {
                        synchronized(activeProcessLock) { activeStopFile = null }
                        "screenrecord --bit-rate $bitRate --size $resolvedSize --time-limit $nativeTimeLimitArg " +
                            "${RootShellManager.shellQuote(segFile.absolutePath)} " +
                            "</dev/null >/dev/null 2>${RootShellManager.shellQuote(errFile.absolutePath)} & echo \$!"
                    }

                    val pidStr = RootShellManager.executeSingle(cmd).trim()
                    val pid = pidStr.lines().lastOrNull()?.trim()?.toIntOrNull() ?: -1

                    if (!shouldRecord || !isActive) {
                        if (pid > 0 || usingDisplayRecorder) {
                            withContext(NonCancellable) {
                                stopActiveRecorderProcess(pid, if (usingDisplayRecorder) stopFile else null)
                            }
                        }
                        synchronized(activeProcessLock) {
                            activeStopFile = null
                            activePid = -1
                        }
                        break
                    }

                    if (pid <= 0) {
                        Log.e(TAG, "Ekran kaydi PID alinamadi: '$pidStr'")
                        synchronized(activeProcessLock) {
                            activeStopFile = null
                            activePid = -1
                        }
                        if (usingDisplayRecorder) {
                            useVirtualDisplay = false
                        } else {
                            consecutiveFailures++
                            if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                                Log.e(TAG, "Ekran kaydi ust uste $consecutiveFailures kez basarisiz oldu, deneme birakiliyor")
                                break
                            }
                        }
                        delay(500L * consecutiveFailures.coerceAtLeast(1))
                        continue
                    }

                    segmentFiles.add(segFile)
                    synchronized(activeProcessLock) {
                        activePid = pid
                        activeStopFile = if (usingDisplayRecorder) stopFile else null
                    }
                    Log.i(
                        TAG,
                        "Ekran kaydi baslatildi (${if (usingDisplayRecorder) "VirtualDisplay" else "screenrecord"}): " +
                            "PID=$pid, cozunurluk=$resolvedSize, dosya=${segFile.name}"
                    )

                    var tickCount = 0
                    while (shouldRecord && isActive) {
                        delay(250)
                        if (!isScreenInteractive || (powerManager?.isInteractive == false)) {
                            Log.i(TAG, "Ekran kapandi, segment kaydi duraklatiliyor: PID=$pid")
                            val claimed = claimActiveProcess()
                            if (claimed.first > 0 || claimed.second != null) {
                                withContext(NonCancellable) {
                                    stopActiveRecorderProcess(claimed.first, claimed.second)
                                }
                            }
                            RootShellManager.execute("chmod 666 ${RootShellManager.shellQuote(segFile.absolutePath)} 2>/dev/null")
                            break
                        }
                        tickCount++
                        if (tickCount % 4 == 0) {
                            if (!RootShellManager.isProcessAlive(pid)) {
                                break
                            }
                        }
                    }

                    val cleared = synchronized(activeProcessLock) {
                        if (activePid == pid) {
                            activePid = -1
                            activeStopFile = null
                            true
                        } else {
                            false
                        }
                    }
                    if (cleared) {
                        RootShellManager.execute("chmod 666 ${RootShellManager.shellQuote(segFile.absolutePath)} 2>/dev/null")
                    }

                    val isScreenOn = isScreenInteractive && (powerManager?.isInteractive != false)
                    val producedValidSegment = segFile.exists() && segFile.length() > 1024L
                    if (producedValidSegment) {
                        consecutiveFailures = 0
                    } else if (shouldRecord && isScreenOn) {
                        val errMsg = RootShellManager.executeSingle(
                            "cat ${RootShellManager.shellQuote(errFile.absolutePath)} 2>/dev/null"
                        ).trim()
                        if (errMsg.isNotEmpty()) {
                            Log.w(TAG, "Ekran kaydi erken cikti: $errMsg")
                        }
                        if (usingDisplayRecorder) {
                            Log.w(TAG, "VirtualDisplay kaydedici basarisiz, native screenrecord yedegine geciliyor")
                            useVirtualDisplay = false
                        } else {
                            consecutiveFailures++
                            if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                                Log.e(TAG, "Ekran kaydi ust uste $consecutiveFailures kez bos cikti, durduruluyor")
                                break
                            }
                        }
                        delay(500L * consecutiveFailures.coerceAtLeast(1))
                    }
                }
            }
            true
        }
    }

    private fun resolveRecordingDimensions(context: Context, explicitSize: String?): Pair<Int, Int> {
        if (!explicitSize.isNullOrBlank()) {
            val parts = explicitSize.split("x")
            val w = parts.getOrNull(0)?.toIntOrNull()
            val h = parts.getOrNull(1)?.toIntOrNull()
            if (w != null && h != null && w >= 240 && h >= 320) {
                return normalizeVideoDimensions(w, h)
            }
        }
        return try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.maximumWindowMetrics.bounds
                normalizeVideoDimensions(bounds.width(), bounds.height())
            } else if (wm != null) {
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(metrics)
                normalizeVideoDimensions(metrics.widthPixels, metrics.heightPixels)
            } else {
                1080 to 2400
            }
        } catch (_: Exception) {
            1080 to 2400
        }
    }

    private fun claimActiveProcess(): Pair<Int, File?> {
        return synchronized(activeProcessLock) {
            val p = activePid
            val f = activeStopFile
            activePid = -1
            activeStopFile = null
            p to f
        }
    }

    private suspend fun cleanupOrphanedRecorders(context: Context, outputFile: File) {
        runCatching {
            RootShellManager.execute(
                "pkill -f 'com.ktarxhun.logsu.root.RootDisplayRecor[d]er' 2>/dev/null; true"
            )
        }.onFailure { Log.w(TAG, "Artik root kaydedici temizligi basarisiz", it) }

        val cutoff = System.currentTimeMillis() - 10L * 60L * 1000L

        val parent = outputFile.parentFile
        if (parent != null) {
            val staleSegments = runCatching {
                parent.listFiles { file ->
                    file.isFile && SEGMENT_NAME_REGEX.matches(file.name) && file.lastModified() < cutoff
                }
            }.getOrNull().orEmpty()
            for (file in staleSegments) {
                runCatching {
                    RootShellManager.execute("rm -f ${RootShellManager.shellQuote(file.absolutePath)} 2>/dev/null")
                    // Segmentin dokunma senkron yardimci dosyasini da temizle.
                    val sync = File("${file.absolutePath}.sync")
                    if (sync.exists() && !sync.delete()) {
                        RootShellManager.execute("rm -f ${RootShellManager.shellQuote(sync.absolutePath)} 2>/dev/null")
                    }
                }.onFailure { Log.w(TAG, "Artik segment silinemedi: ${file.name}", it) }
            }
        }

        val staleFlags = runCatching {
            context.filesDir.listFiles { file ->
                file.isFile && STOP_FLAG_REGEX.matches(file.name) && file.lastModified() < cutoff
            }
        }.getOrNull().orEmpty()
        for (flag in staleFlags) {
            runCatching {
                if (!flag.delete()) {
                    RootShellManager.execute("rm -f ${RootShellManager.shellQuote(flag.absolutePath)} 2>/dev/null")
                }
            }
        }
    }

    private suspend fun waitForProcessExit(pid: Int, attempts: Int, delayMs: Long = 50L): Boolean {
        for (i in 0 until attempts) {
            if (!RootShellManager.isProcessAlive(pid)) return false
            delay(delayMs)
        }
        return RootShellManager.isProcessAlive(pid)
    }

    private suspend fun stopActiveRecorderProcess(pid: Int, stopFile: File?) {
        if (stopFile != null) {
            val quotedStop = RootShellManager.shellQuote(stopFile.absolutePath)
            RootShellManager.execute("touch $quotedStop")
            if (pid > 0) {
                waitForProcessExit(pid, attempts = 50)
            }
            RootShellManager.execute("rm -f $quotedStop")
        }

        val stillAlive = if (pid > 0) {
            RootShellManager.isProcessAlive(pid)
        } else {
            stopFile == null
        }

        if (stillAlive) {
            val killCmd = if (pid > 0) {
                "kill -2 $pid 2>/dev/null; killall -2 screenrecord 2>/dev/null"
            } else {
                "killall -2 screenrecord 2>/dev/null"
            }
            RootShellManager.execute(killCmd)

            if (pid > 0) {
                if (waitForProcessExit(pid, attempts = 40)) {
                    RootShellManager.execute("kill -9 $pid 2>/dev/null")
                }
            } else {
                delay(400)
            }
        }
    }

    /**
     * Ekran kaydini zarifce durdurur, MP4 moov atomunun kapanmasini bekler
     * ve varsa coklu segmentleri tek dosyada birlestirir.
     */
    suspend fun stopRecording(): List<SegmentSync> = withContext(Dispatchers.IO) {
        shouldRecord = false
        stateMutex.withLock {
            var resultTimeline: List<SegmentSync> = emptyList()
            val syncFilesToClean = ArrayList<File>()
            val (pid, stopFile) = claimActiveProcess()
            try {
                if (pid > 0 || stopFile != null) {
                    stopActiveRecorderProcess(pid, stopFile)
                }

                supervisorJob?.cancel()
                withTimeoutOrNull(3000) {
                    supervisorJob?.join()
                }

                val finalOutput = targetOutputFile
                val snapshotSegments = synchronized(segmentFiles) { segmentFiles.toList() }
                snapshotSegments.forEach { syncFilesToClean.add(File("${it.absolutePath}.sync")) }
                val validSegments = snapshotSegments.filter { seg ->
                    RootShellManager.execute("chmod 666 ${RootShellManager.shellQuote(seg.absolutePath)} 2>/dev/null")
                    seg.exists() && seg.length() > 1024L
                }

                // Dokunma senkronu icin segment zaman cizelgesini .sync dosyalarindan (RootDisplayRecorder) kur.
                // Siralama birlestirmeyle ayni: segmentFiles ekleme sirasi korunur.
                val syncPairs = validSegments.map { readSegmentSyncFile(File("${it.absolutePath}.sync")) }
                resultTimeline = buildSegmentTimeline(syncPairs)

                if (finalOutput != null && validSegments.isNotEmpty()) {
                    val quotedOut = RootShellManager.shellQuote(finalOutput.absolutePath)
                    if (validSegments.size == 1) {
                        val single = validSegments.first()
                        if (single.absolutePath != finalOutput.absolutePath) {
                            val quotedSingle = RootShellManager.shellQuote(single.absolutePath)
                            RootShellManager.execute("mv -f $quotedSingle $quotedOut && chmod 666 $quotedOut")
                            if (!finalOutput.exists() && single.exists()) {
                                runCatching {
                                    single.copyTo(finalOutput, overwrite = true)
                                    if (finalOutput.exists() && finalOutput.length() > 1024L) {
                                        single.delete()
                                    }
                                }
                            }
                        }
                    } else {
                        val merged = mergeMp4Segments(validSegments, finalOutput)
                        if (!merged || !finalOutput.exists() || finalOutput.length() <= 1024L) {
                            val largest = validSegments.maxByOrNull { it.length() }
                            largest?.let {
                                val quotedLargest = RootShellManager.shellQuote(it.absolutePath)
                                RootShellManager.execute("cp -f $quotedLargest $quotedOut && chmod 666 $quotedOut")
                                if (!finalOutput.exists() || finalOutput.length() <= 1024L) {
                                    runCatching { it.copyTo(finalOutput, overwrite = true) }
                                }
                            }
                        }
                        // Yalnizca nihai cikti dogrulandiktan sonra kaynak segmentleri temizle.
                        if (finalOutput.exists() && finalOutput.length() > 1024L) {
                            validSegments.forEach { seg ->
                                if (seg.absolutePath != finalOutput.absolutePath) {
                                    if (!seg.delete() && seg.exists()) {
                                        RootShellManager.execute("rm -f ${RootShellManager.shellQuote(seg.absolutePath)} 2>/dev/null")
                                    }
                                }
                            }
                        }
                    }
                }

                // Bos veya gecersiz gecici segmentleri temizle
                snapshotSegments.forEach { seg ->
                    if (seg.exists() && seg.absolutePath != finalOutput?.absolutePath && seg.length() <= 1024L) {
                        if (!seg.delete() && seg.exists()) {
                            RootShellManager.execute("rm -f ${RootShellManager.shellQuote(seg.absolutePath)} 2>/dev/null")
                        }
                    }
                }
                if (finalOutput != null && finalOutput.exists()) {
                    RootShellManager.execute("chmod 666 ${RootShellManager.shellQuote(finalOutput.absolutePath)} 2>/dev/null")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Screenrecord durdurma hatasi", e)
            } finally {
                synchronized(activeProcessLock) {
                    activePid = -1
                    activeStopFile = null
                }
                supervisorJob = null
                segmentFiles.clear()
                // Dokunma senkron yardimci dosyalarini (.sync) temizle.
                syncFilesToClean.forEach { sf ->
                    runCatching {
                        if (sf.exists() && !sf.delete()) {
                            RootShellManager.execute("rm -f ${RootShellManager.shellQuote(sf.absolutePath)} 2>/dev/null")
                        }
                    }
                }
            }
            resultTimeline
        }
    }

    private fun mergeMp4Segments(segments: List<File>, outputFile: File): Boolean {
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var writtenSamples = 0
        try {
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var videoTrackIndex = -1
            var primaryWidth = -1
            var primaryHeight = -1
            var primaryMime: String? = null
            var timeOffsetUs = 0L
            val bufferInfo = MediaCodec.BufferInfo()
            var sampleBuf = ByteBuffer.allocate(2 * 1024 * 1024)

            for (segment in segments) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(segment.absolutePath)
                    var segVideoTrack = -1
                    for (i in 0 until extractor.trackCount) {
                        val fmt = extractor.getTrackFormat(i)
                        val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                        if (mime.startsWith("video/")) {
                            val segW = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else -1
                            val segH = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else -1
                            if (!muxerStarted) {
                                primaryWidth = segW
                                primaryHeight = segH
                                primaryMime = mime
                                videoTrackIndex = muxer.addTrack(fmt)
                                muxer.start()
                                muxerStarted = true
                                segVideoTrack = i
                            } else if (mime == primaryMime && segW == primaryWidth && segH == primaryHeight) {
                                segVideoTrack = i
                            } else {
                                Log.w(TAG, "Uyumsuz video segmenti atlandi: ${segment.name} ($mime ${segW}x${segH})")
                            }
                            if (segVideoTrack >= 0 && fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                                val reqSize = fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                                if (reqSize > sampleBuf.capacity() && reqSize <= 16 * 1024 * 1024) {
                                    sampleBuf = ByteBuffer.allocate(reqSize)
                                }
                            }
                            break
                        }
                    }
                    if (segVideoTrack < 0 || !muxerStarted) continue

                    extractor.selectTrack(segVideoTrack)
                    var lastSegPtsUs = 0L
                    var firstSegPtsUs = -1L
                    while (true) {
                        sampleBuf.clear()
                        val size = extractor.readSampleData(sampleBuf, 0)
                        if (size < 0) break

                        val rawPtsUs = extractor.sampleTime.coerceAtLeast(0L)
                        if (firstSegPtsUs < 0L) firstSegPtsUs = rawPtsUs
                        val normalizedPtsUs = (rawPtsUs - firstSegPtsUs).coerceAtLeast(0L)
                        lastSegPtsUs = maxOf(lastSegPtsUs, normalizedPtsUs)

                        val extractorFlags = extractor.sampleFlags
                        var codecFlags = 0
                        if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                        }
                        if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                        }

                        bufferInfo.set(0, size, timeOffsetUs + normalizedPtsUs, codecFlags)
                        muxer.writeSampleData(videoTrackIndex, sampleBuf, bufferInfo)
                        writtenSamples++
                        extractor.advance()
                    }
                    timeOffsetUs += lastSegPtsUs + 33333L
                } catch (e: Exception) {
                    Log.w(TAG, "Segment atlandi: ${segment.name}", e)
                } finally {
                    extractor.release()
                }
            }
            return muxerStarted && writtenSamples > 0
        } catch (e: Exception) {
            Log.e(TAG, "MP4 segment birlestirme hatasi", e)
            return false
        } finally {
            if (muxerStarted && writtenSamples > 0) {
                try { muxer?.stop() } catch (_: Exception) {}
            }
            try { muxer?.release() } catch (_: Exception) {}
        }
    }
}
