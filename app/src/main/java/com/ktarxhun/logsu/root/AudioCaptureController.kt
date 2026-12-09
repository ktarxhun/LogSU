package com.ktarxhun.logsu.root

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

class AudioCaptureController {
    companion object {
        private const val TAG = "AudioCaptureController"
        const val SAMPLE_RATE = 44100
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val MAX_QUEUED_CHUNKS = 32
        private const val INTERNAL_RETRY_DELAY_MS = 150L
        private const val INTERNAL_STARTUP_TOLERANCE_MS = 4000L
        /** Sag kanal icin mono kararinin verildigi pencere (saniye). */
        private const val MONO_DECISION_WINDOW_SECONDS = 4
        private const val MONO_DECISION_WINDOW_FRAMES = SAMPLE_RATE * MONO_DECISION_WINDOW_SECONDS
        private const val ROOT_HELPER_CLASS = "com.ktarxhun.logsu.root.RootAudioRecorder"
        private const val APP_PACKAGE = "com.ktarxhun.logsu"

        /** app_process + ART sinif yukleme + AudioRecord acilisi icin taninan gercek pencere (~9 s). */
        private const val ROOT_STARTUP_WAIT_MS = 100L
        private const val ROOT_STARTUP_ATTEMPTS = 90
        private const val ROOT_STARTUP_PROGRESS_LOG_MS = 2000L
        private const val ROOT_STARTUP_ERROR_POLL_MS = 1000L
        private const val ROOT_STARTUP_ALIVE_POLL_MS = 400L
        private const val ROOT_STOP_WAIT_ATTEMPTS = 60
        private const val ROOT_STOP_TERM_WAIT_ATTEMPTS = 30
    }

    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleLock = Any()
    @Volatile
    private var audioRecord: AudioRecord? = null
    @Volatile
    private var internalAudioRecord: AudioRecord? = null
    @Volatile
    private var recordingJob: Job? = null
    @Volatile
    private var internalReadJob: Job? = null
    @Volatile
    private var outputFile: File? = null
    @Volatile
    private var recordedChannels: Int = 2
    @Volatile
    private var rootRecording = false
    @Volatile
    private var rootRecorderPid: Int = -1
    @Volatile
    private var rootStopFile: File? = null
    @Volatile
    private var rootLogFile: File? = null

    @Volatile
    private var isRecording = false
    @Volatile
    private var stopRequested = false

    /** Servis onDestroy gibi kapanis yollarinda kaydin hala acik olup olmadigini bildirir. */
    fun isActiveRecording(): Boolean = isRecording

    /** Baslatma surerken durdurma gelirse bekleme dongusunu hemen kirar. */
    fun requestStop() {
        stopRequested = true
    }

    /**
     * Ses kaydi baslatir.
     * enableDualInternalMic = true: Stereo WAV (Sol=Mikrofon, Sag=Karsi Taraf)
     * enableDualInternalMic = false: Tek kanalli Mono WAV (Mikrofon)
     * useRootCapture = true: Root yetkisi varsa ses kaydini RootAudioRecorder sureciyle alir.
     * rootCaptureMode: "gsm", "voip" veya "ambient".
     */
    @SuppressLint("MissingPermission")
    fun startRecording(
        targetWavFile: File,
        enableDualInternalMic: Boolean = true,
        useRootCapture: Boolean = false,
        rootApkPath: String? = null,
        rootCaptureMode: String = "gsm"
    ): Boolean {
        synchronized(lifecycleLock) {
            if (isRecording) return true
            stopRequested = false
            outputFile = targetWavFile
            rootRecording = false
            rootRecorderPid = -1
            rootStopFile = null
            rootLogFile = null
        }

        if (useRootCapture && hasRootAccess()) {
            val apkPath = rootApkPath ?: resolveApkPath()
            if (!apkPath.isNullOrBlank() && startRootRecording(targetWavFile, apkPath, rootCaptureMode)) {
                Log.i(TAG, "Ses kaydi root yardimcisiyla baslatildi (mode=$rootCaptureMode): ${targetWavFile.name}")
                return true
            }
            if (stopRequested) {
                Log.i(TAG, "Root ses kaydi baslatma sirasinda durduruldu")
                return false
            }
            Log.w(TAG, "Root ses kaydedici baslatilamadi, standart AudioRecord yoluna donuluyor")
        }

        if (stopRequested) return false

        val monoBufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AUDIO_FORMAT)
            .coerceAtLeast(4096) * 2

        if (!enableDualInternalMic) {
            val micOnly = createMonoRecord(
                intArrayOf(
                    MediaRecorder.AudioSource.MIC,
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.DEFAULT
                ),
                monoBufSize
            ) ?: run {
                Log.e(TAG, "Ortam mikrofonu baslatilamadi")
                return false
            }

            if (stopRequested) {
                runCatching { micOnly.release() }
                return false
            }

            try {
                micOnly.startRecording()
            } catch (e: Exception) {
                Log.e(TAG, "Ortam mikrofonu startRecording hatasi: ${e.message}")
                runCatching { micOnly.release() }
                return false
            }

            synchronized(lifecycleLock) {
                if (stopRequested) {
                    runCatching { micOnly.stop() }
                    runCatching { micOnly.release() }
                    return false
                }
                audioRecord = micOnly
                recordedChannels = 1
                isRecording = true
                recordingJob = controllerScope.launch {
                    writePcmToWav(micOnly, targetWavFile, monoBufSize)
                }
            }
            Log.i(TAG, "Mono ortam ses kaydi baslatildi: ${targetWavFile.name}")
            return true
        }

        // 1. Kullanici Mikrofonu (Sol Kanal)
        val micRec = createMonoRecord(
            intArrayOf(
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.DEFAULT
            ),
            monoBufSize
        )

        // 2. Karsi Taraf Sesi (Sag Kanal) - root yolu zaten basarisiz olduysa veya VoIP ise
        // cift AudioRecord ile Qualcomm Audio HAL/audioserver'i zorlama; yalnizca tek kanal MIC kullan.
        val intRec = if (!useRootCapture && rootCaptureMode == "gsm") {
            createMonoRecord(
                intArrayOf(MediaRecorder.AudioSource.VOICE_CALL),
                monoBufSize
            )
        } else {
            null
        }

        if (micRec != null) {
            try {
                micRec.startRecording()
            } catch (e: Exception) {
                Log.e(TAG, "Mikrofon startRecording hatasi: ${e.message}")
                runCatching { micRec.release() }
                runCatching { intRec?.release() }
                return false
            }
            audioRecord = micRec

            var startedIntRec: AudioRecord? = null
            if (intRec != null) {
                try {
                    intRec.startRecording()
                    startedIntRec = intRec
                } catch (e: Exception) {
                    Log.w(TAG, "Dahili ses kaydi baslatilamadi, sadece mikrofon kullanilacak: ${e.message}")
                    try { intRec.release() } catch (_: Exception) {}
                }
            }

            internalAudioRecord = startedIntRec
            val activeIntRec = startedIntRec

            if (activeIntRec != null) {
                synchronized(lifecycleLock) {
                    if (stopRequested) {
                        runCatching { micRec.stop() }
                        runCatching { micRec.release() }
                        runCatching { activeIntRec.stop() }
                        runCatching { activeIntRec.release() }
                        audioRecord = null
                        internalAudioRecord = null
                        return false
                    }
                    recordedChannels = 2
                    isRecording = true
                }
                val internalQueue = ConcurrentLinkedQueue<ShortArray>()
                val queuedChunks = AtomicInteger(0)

                // Ikinci kaynak ayri is parcaciginda okunur; HAL hata verirse veya mono kararina gecilirse hemen kapatilir.
                internalReadJob = controllerScope.launch {
                    val tempBuf = ShortArray(monoBufSize / 2)
                    val readStartedAt = SystemClock.elapsedRealtime()
                    var consecutiveErrors = 0
                    while (isRecording && isActive) {
                        val read = try {
                            activeIntRec.read(tempBuf, 0, tempBuf.size)
                        } catch (_: Exception) {
                            AudioRecord.ERROR_DEAD_OBJECT
                        }
                        if (read > 0) {
                            consecutiveErrors = 0
                            val copy = tempBuf.copyOf(read)
                            internalQueue.offer(copy)
                            if (queuedChunks.incrementAndGet() > MAX_QUEUED_CHUNKS) {
                                if (internalQueue.poll() != null) {
                                    queuedChunks.decrementAndGet()
                                }
                            }
                        } else if (read < 0) {
                            consecutiveErrors++
                            if (read == AudioRecord.ERROR_DEAD_OBJECT || consecutiveErrors >= 5) {
                                Log.w(TAG, "Dahili ses kaynagi HAL hatasi verdi (read=$read), audioserver kararligi icin kapatiliyor")
                                break
                            }
                            delay(INTERNAL_RETRY_DELAY_MS)
                        } else {
                            val elapsedMs = SystemClock.elapsedRealtime() - readStartedAt
                            if (elapsedMs > INTERNAL_STARTUP_TOLERANCE_MS) {
                                Log.w(TAG, "Dahili ses kaynagi veri uretmedi, mono kayda gecilerek serbest birakiliyor")
                                break
                            }
                            delay(INTERNAL_RETRY_DELAY_MS)
                        }
                    }
                    try { activeIntRec.stop() } catch (_: Exception) {}
                    try { activeIntRec.release() } catch (_: Exception) {}
                    if (internalAudioRecord === activeIntRec) {
                        internalAudioRecord = null
                    }
                }

                recordingJob = controllerScope.launch {
                    writeDualPcmToWav(micRec, targetWavFile, monoBufSize, internalQueue, queuedChunks) {
                        internalReadJob?.cancel()
                    }
                }
                Log.i(TAG, "Cift kanalli kayit baslatildi (Sol=Mic, Sag=Aktif)")
                return true
            } else {
                synchronized(lifecycleLock) {
                    if (stopRequested) {
                        runCatching { micRec.stop() }
                        runCatching { micRec.release() }
                        audioRecord = null
                        return false
                    }
                    recordedChannels = 1
                    isRecording = true
                    recordingJob = controllerScope.launch {
                        writePcmToWav(micRec, targetWavFile, monoBufSize)
                    }
                }
                Log.i(TAG, "Mono mikrofon kaydi baslatildi (Dahili ses baslatilamadi): ${targetWavFile.name}")
                return true
            }
        }

        // Son çare fallback: doğrudan stereo AudioRecord
        val stereoBufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AUDIO_FORMAT)
            .coerceAtLeast(8192) * 2
        val stereoSources = if (!useRootCapture && rootCaptureMode == "gsm") {
            intArrayOf(
                MediaRecorder.AudioSource.VOICE_CALL,
                MediaRecorder.AudioSource.MIC
            )
        } else {
            intArrayOf(MediaRecorder.AudioSource.MIC)
        }

        var fallbackRecord: AudioRecord? = null
        for (source in stereoSources) {
            try {
                val candidate = AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AUDIO_FORMAT, stereoBufSize)
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    fallbackRecord = candidate
                    break
                } else {
                    candidate.release()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Stereo kaynak $source acilamadi: ${e.message}")
            }
        }

        if (fallbackRecord == null) {
            Log.e(TAG, "Hicbir ses kaynagi baslatilamadi!")
            return false
        }

        try {
            fallbackRecord.startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "Yedek stereo startRecording hatasi: ${e.message}")
            runCatching { fallbackRecord.release() }
            return false
        }

        synchronized(lifecycleLock) {
            if (stopRequested) {
                runCatching { fallbackRecord.stop() }
                runCatching { fallbackRecord.release() }
                return false
            }
            audioRecord = fallbackRecord
            recordedChannels = 2
            isRecording = true
            recordingJob = controllerScope.launch {
                writePcmToWav(fallbackRecord, targetWavFile, stereoBufSize)
            }
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun createMonoRecord(sources: IntArray, bufferSize: Int): AudioRecord? {
        for (source in sources) {
            try {
                val candidate = AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AUDIO_FORMAT, bufferSize)
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    return candidate
                }
                candidate.release()
            } catch (e: Exception) {
                Log.w(TAG, "Mono kaynak $source acilamadi: ${e.message}")
            }
        }
        return null
    }

    suspend fun stopRecordingSuspend() = withContext(Dispatchers.IO) {
        stopRequested = true
        val wasRecording: Boolean
        val wasRoot: Boolean
        val currentOutput: File?
        val activeRecJob: Job?
        val activeIntJob: Job?
        synchronized(lifecycleLock) {
            wasRecording = isRecording
            wasRoot = rootRecording
            currentOutput = outputFile
            activeRecJob = recordingJob
            activeIntJob = internalReadJob
            isRecording = false
        }
        if (!wasRecording && rootRecorderPid <= 0) return@withContext

        if (wasRoot || rootRecorderPid > 0) {
            stopRootRecording()
            currentOutput?.let { wavFile ->
                if (wavFile.exists() && wavFile.length() > 44L) {
                    recordedChannels = 1
                    ensureValidRootWavHeader(wavFile)
                }
            }
            outputFile = null
            Log.i(TAG, "Root ses kaydi tamamlandi: ${currentOutput?.absolutePath}")
            return@withContext
        }

        try {
            audioRecord?.stop()
        } catch (_: Exception) {}
        try {
            internalAudioRecord?.stop()
        } catch (_: Exception) {}

        val recJoined = withTimeoutOrNull(1500) {
            activeRecJob?.join()
            true
        } ?: false
        if (!recJoined) {
            activeRecJob?.cancel()
            withTimeoutOrNull(400) { activeRecJob?.join() }
        }
        activeIntJob?.cancel()
        withTimeoutOrNull(500) {
            activeIntJob?.join()
        }

        recordingJob = null
        internalReadJob = null

        try {
            audioRecord?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Mic release hatasi", e)
        } finally {
            audioRecord = null
        }

        try {
            internalAudioRecord?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Dahili ses release hatasi", e)
        } finally {
            internalAudioRecord = null
        }

        // Mono karari yazici tarafinda ilk saniyelerde verilir; burada tum dosya kopyalanmaz.
        currentOutput?.let { updateWavHeader(it, recordedChannels) }
        outputFile = null
        Log.i(TAG, "Ses kaydi tamamlandi: ${currentOutput?.absolutePath}")
    }

    private fun hasRootAccess(): Boolean {
        return try {
            RootShellManager.isRootCached() || RootShellManager.isRootAvailable()
        } catch (e: Exception) {
            Log.w(TAG, "Root kontrolu yapilamadi: ${e.message}")
            false
        }
    }

    private fun resolveApkPath(): String? {
        return try {
            RootShellManager.executeSingle("pm path ${RootShellManager.shellQuote(APP_PACKAGE)}")
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("package:") }
                ?.removePrefix("package:")
                ?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            Log.w(TAG, "APK yolu okunamadi: ${e.message}")
            null
        }
    }

    /**
     * RootDisplayRecorder ile ayni app_process desenini kullanarak sesi UID 0 altinda kaydeder.
     * Basarili olursa isRecording true yapilir ve normal AudioRecord yolu atlanir.
     */
    private fun startRootRecording(targetWavFile: File, apkPath: String, mode: String): Boolean {
        val parentDir = targetWavFile.parentFile ?: return false
        if (!parentDir.exists()) parentDir.mkdirs()

        val stopFile = File(parentDir, "${targetWavFile.name}.stop")
        val errFile = File(parentDir, "root_audio_${System.currentTimeMillis()}.log")

        runCatching { if (stopFile.exists()) stopFile.delete() }
        runCatching { if (targetWavFile.exists()) targetWavFile.delete() }

        val cmd = "CLASSPATH=${RootShellManager.shellQuote(apkPath)} " +
            "app_process /system/bin $ROOT_HELPER_CLASS " +
            "${RootShellManager.shellQuote(targetWavFile.absolutePath)} " +
            "${RootShellManager.shellQuote(stopFile.absolutePath)} " +
            "${Process.myPid()} " +
            "${RootShellManager.shellQuote(mode)} " +
            "</dev/null >/dev/null 2>${RootShellManager.shellQuote(errFile.absolutePath)} & echo \$!"

        val pidStr = RootShellManager.executeSingle(cmd).trim()
        val pid = pidStr.lineSequence().map { it.trim() }.lastOrNull()?.toIntOrNull() ?: -1
        if (pid <= 0) {
            Log.e(TAG, "Root ses kaydedici PID alinamadi: '$pidStr'")
            cleanupRootArtifacts(stopFile, errFile, targetWavFile)
            return false
        }

        var started = false
        var failureReason: String? = null
        var lastError = ""
        val startupBeganAt = SystemClock.elapsedRealtime()
        var lastProgressLogAt = startupBeganAt
        var lastErrorPollAt = startupBeganAt
        var lastAlivePollAt = startupBeganAt

        for (i in 0 until ROOT_STARTUP_ATTEMPTS) {
            if (stopRequested) {
                failureReason = "durdurma istendi"
                break
            }
            try {
                Thread.sleep(ROOT_STARTUP_WAIT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                failureReason = "bekleme kesildi"
                break
            }
            if (stopRequested) {
                failureReason = "durdurma istendi"
                break
            }

            // 44 baytlik WAV basligi yalnizca AudioRecord gercek PCM urettikten sonra yazilir.
            if (targetWavFile.exists() && targetWavFile.length() > 44L) {
                started = true
                break
            }

            val now = SystemClock.elapsedRealtime()
            // Root surecleri hidepid=2/SELinux nedeniyle uygulama UID'sinden gorulemez; root kabugundan kontrol edilir.
            if (now - lastAlivePollAt >= ROOT_STARTUP_ALIVE_POLL_MS) {
                lastAlivePollAt = now
                if (!RootShellManager.isProcessAlive(pid)) {
                    // Surec hemen kapanmadan once veri yazmis olabilir, son kez kontrol et.
                    if (targetWavFile.exists() && targetWavFile.length() > 44L) {
                        started = true
                    } else {
                        failureReason = "yardimci surec sonlandi"
                    }
                    break
                }
            }

            if (now - lastErrorPollAt >= ROOT_STARTUP_ERROR_POLL_MS) {
                lastErrorPollAt = now
                lastError = readRootError(errFile)
                // ART/linker stderr'e zararsiz uyarilar yazabilir; yalnizca acik FATAL isaretinde erken iptal et.
                if (lastError.contains(RootAudioRecorder.FATAL_PREFIX)) {
                    failureReason = "fatal stderr hatasi"
                    break
                }
            }
            if (now - lastProgressLogAt >= ROOT_STARTUP_PROGRESS_LOG_MS) {
                lastProgressLogAt = now
                Log.w(TAG, "Root ses kaydedici hala baslatiliyor (PID=$pid, ${now - startupBeganAt} ms)")
            }
        }

        if (!started || stopRequested) {
            if (lastError.isEmpty()) lastError = readRootError(errFile)
            Log.e(TAG, "Root ses kaydedici baslayamadi (PID=$pid, ${failureReason ?: "zaman asimi"}): $lastError")
            runCatching { RootShellManager.execute("touch ${RootShellManager.shellQuote(stopFile.absolutePath)}") }
            waitForHelperExit(pid, 10, 50L)
            if (RootShellManager.isProcessAlive(pid)) {
                runCatching { RootShellManager.execute("kill -15 $pid 2>/dev/null") }
                waitForHelperExit(pid, 10, 50L)
            }
            if (RootShellManager.isProcessAlive(pid)) {
                runCatching { RootShellManager.execute("kill -9 $pid 2>/dev/null") }
            }
            cleanupRootArtifacts(stopFile, errFile, targetWavFile)
            return false
        }

        synchronized(lifecycleLock) {
            if (stopRequested) {
                rootRecorderPid = pid
                rootStopFile = stopFile
                rootLogFile = errFile
                rootRecording = true
                stopRootRecording()
                cleanupRootArtifacts(stopFile, errFile, targetWavFile)
                return false
            }
            rootRecorderPid = pid
            rootStopFile = stopFile
            rootLogFile = errFile
            rootRecording = true
            recordedChannels = 1
            isRecording = true
        }

        if (errFile.length() == 0L) {
            runCatching { errFile.delete() }
        }

        Log.i(TAG, "Root ses kaydedici baslatildi: PID=$pid, dosya=${targetWavFile.name}")
        return true
    }

    private fun stopRootRecording() {
        val stopFile = rootStopFile
        val pid = rootRecorderPid
        val logFile = rootLogFile
        rootStopFile = null
        rootRecorderPid = -1
        rootLogFile = null
        rootRecording = false

        if (stopFile != null) {
            runCatching {
                RootShellManager.execute("touch ${RootShellManager.shellQuote(stopFile.absolutePath)}")
            }
        }

        if (pid > 0) {
            var stillAlive = waitForHelperExit(pid, ROOT_STOP_WAIT_ATTEMPTS, 50L)
            if (stillAlive) {
                Log.w(TAG, "Root ses kaydedici stop dosyasini islemedi, SIGTERM gonderiliyor: PID=$pid")
                runCatching { RootShellManager.execute("kill -15 $pid 2>/dev/null") }
                stillAlive = waitForHelperExit(pid, ROOT_STOP_TERM_WAIT_ATTEMPTS, 50L)
            }
            if (stillAlive) {
                Log.w(TAG, "Root ses kaydedici SIGTERM sonrasi kapanmadi, zorla sonlandiriliyor: PID=$pid")
                runCatching { RootShellManager.execute("kill -9 $pid 2>/dev/null") }
                waitForHelperExit(pid, 10, 50L)
            }
        }

        if (stopFile != null) {
            runCatching {
                RootShellManager.execute("rm -f ${RootShellManager.shellQuote(stopFile.absolutePath)}")
            }
        }

        outputFile?.let { wavFile ->
            runCatching {
                RootShellManager.execute("chmod 666 ${RootShellManager.shellQuote(wavFile.absolutePath)} 2>/dev/null")
            }
        }

        if (logFile != null) {
            val removed = runCatching { logFile.delete() }.getOrDefault(false)
            if (!removed && logFile.exists()) {
                runCatching {
                    RootShellManager.execute("rm -f ${RootShellManager.shellQuote(logFile.absolutePath)}")
                }
            }
        }
    }

    /** Yardimci surec kapanana kadar root kabugundan bekler; true donerse surec hala calisiyordur. */
    private fun waitForHelperExit(pid: Int, attempts: Int, delayMs: Long): Boolean {
        if (pid <= 0) return false
        for (i in 0 until attempts) {
            if (!RootShellManager.isProcessAlive(pid)) return false
            try {
                Thread.sleep(delayMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return RootShellManager.isProcessAlive(pid)
    }

    private fun readRootError(errFile: File): String {
        return try {
            RootShellManager.executeSingle("cat ${RootShellManager.shellQuote(errFile.absolutePath)} 2>/dev/null")
                .trim()
                .take(300)
        } catch (_: Exception) {
            ""
        }
    }

    private fun cleanupRootArtifacts(stopFile: File?, errFile: File?, output: File?) {
        val paths = listOfNotNull(stopFile?.absolutePath, errFile?.absolutePath, output?.absolutePath)
        if (paths.isEmpty()) return
        val cmd = "rm -f " + paths.joinToString(" ") { RootShellManager.shellQuote(it) }
        runCatching { RootShellManager.execute(cmd) }
    }

    /**
     * Karar penceresinde biriken stereo baytlari sol kanala indirger.
     * Tum dosya degil, yalnizca ilk birkac saniyelik tampon islenir.
     */
    private fun writeMonoFromStereo(stereo: ByteArray, out: FileOutputStream) {
        val frames = stereo.size / 4
        if (frames <= 0) return
        val mono = ByteArray(frames * 2)
        for (frame in 0 until frames) {
            mono[frame * 2] = stereo[frame * 4]
            mono[frame * 2 + 1] = stereo[frame * 4 + 1]
        }
        out.write(mono, 0, mono.size)
    }

    private fun writeDualPcmToWav(
        micRecord: AudioRecord,
        file: File,
        monoBufSize: Int,
        internalQueue: ConcurrentLinkedQueue<ShortArray>,
        queuedChunks: AtomicInteger,
        onSwitchedToMono: () -> Unit = {}
    ) {
        val fos = FileOutputStream(file)
        fos.write(ByteArray(44))

        val micBuf = ShortArray(monoBufSize / 2)
        val stereoBytes = ByteArray(micBuf.size * 4)
        val monoBytes = ByteArray(micBuf.size * 2)
        var currentIntChunk: ShortArray? = null
        var intOffset = 0

        // Ilk saniyeler tamponda tutulur. Sag kanal veri uretmezse dosya en bastan mono yazilir,
        // boylece durdurmada tum WAV kopyalanip donusturulmez.
        val probation = ByteArrayOutputStream(64 * 1024)
        var pendingFrames = 0
        var stereoMode: Boolean? = null
        var rightSignificant = false

        try {
            while (isRecording) {
                val readMic = micRecord.read(micBuf, 0, micBuf.size)
                if (readMic > 0) {
                    var stereoLen = 0
                    var monoLen = 0
                    for (i in 0 until readMic) {
                        val sampleLeft = micBuf[i]

                        if (currentIntChunk == null || intOffset >= currentIntChunk.size) {
                            currentIntChunk = internalQueue.poll()
                            if (currentIntChunk != null) {
                                queuedChunks.decrementAndGet()
                            }
                            intOffset = 0
                        }
                        var sampleRight: Short = 0
                        if (currentIntChunk != null && intOffset < currentIntChunk.size) {
                            sampleRight = currentIntChunk[intOffset++]
                            // Tamamen sifir ornekler "veri var" sayilmaz.
                            if (sampleRight.toInt() != 0) rightSignificant = true
                        }

                        val leftValue = sampleLeft.toInt()
                        val rightValue = sampleRight.toInt()
                        val base = i * 4
                        stereoBytes[base] = (leftValue and 0xFF).toByte()
                        stereoBytes[base + 1] = ((leftValue shr 8) and 0xFF).toByte()
                        stereoBytes[base + 2] = (rightValue and 0xFF).toByte()
                        stereoBytes[base + 3] = ((rightValue shr 8) and 0xFF).toByte()
                        monoBytes[i * 2] = (leftValue and 0xFF).toByte()
                        monoBytes[i * 2 + 1] = ((leftValue shr 8) and 0xFF).toByte()
                        stereoLen = (i + 1) * 4
                        monoLen = (i + 1) * 2
                    }

                    when (stereoMode) {
                        null -> {
                            probation.write(stereoBytes, 0, stereoLen)
                            pendingFrames += readMic
                            if (rightSignificant || pendingFrames >= MONO_DECISION_WINDOW_FRAMES) {
                                val pending = probation.toByteArray()
                                probation.reset()
                                pendingFrames = 0
                                if (rightSignificant) {
                                    stereoMode = true
                                    fos.write(pending, 0, pending.size)
                                    Log.i(TAG, "Sag kanal veri uretiyor, kayit stereo surduruluyor")
                                } else {
                                    stereoMode = false
                                    recordedChannels = 1
                                    writeMonoFromStereo(pending, fos)
                                    onSwitchedToMono()
                                    Log.w(
                                        TAG,
                                        "Ilk $MONO_DECISION_WINDOW_SECONDS sn icinde sag kanal veri uretmedi, kayit mono surduruluyor"
                                    )
                                }
                            }
                        }
                        true -> fos.write(stereoBytes, 0, stereoLen)
                        false -> fos.write(monoBytes, 0, monoLen)
                    }
                } else if (readMic < 0) {
                    break
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Cift kanal PCM yazma hatasi", e)
        } finally {
            // Karar verilemeden biten kayitlarda tampon yine mono/stereo olarak kapatilir.
            if (stereoMode == null) {
                val pending = probation.toByteArray()
                if (rightSignificant) {
                    if (pending.isNotEmpty()) fos.write(pending, 0, pending.size)
                } else {
                    recordedChannels = 1
                    if (pending.isNotEmpty()) writeMonoFromStereo(pending, fos)
                }
            }
            try { fos.flush() } catch (_: Exception) {}
            try { fos.close() } catch (_: Exception) {}
        }
    }

    private fun writePcmToWav(record: AudioRecord, file: File, bufferSize: Int) {
        val buffer = ByteArray(bufferSize)
        val fos = FileOutputStream(file)
        fos.write(ByteArray(44))

        try {
            while (isRecording) {
                val read = record.read(buffer, 0, buffer.size)
                if (read > 0) {
                    fos.write(buffer, 0, read)
                } else if (read < 0) {
                    break
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "PCM yazma hatasi", e)
        } finally {
            try { fos.flush() } catch (_: Exception) {}
            try { fos.close() } catch (_: Exception) {}
        }
    }

    /**
     * RootAudioRecorder kendi ornekleme hizini (16k/48k/44.1k) WAV basligina yazar.
     * Gecerli RIFF basligi zaten varsa ornekleme hizini bozma; yalnizca eksik/bozuksa onar.
     */
    internal fun ensureValidRootWavHeader(wavFile: File, fallbackSampleRate: Int = 16000) {
        if (!wavFile.exists() || wavFile.length() <= 44L) return
        val hasValidRiff = runCatching {
            RandomAccessFile(wavFile, "r").use { raf ->
                val header = ByteArray(44)
                if (raf.read(header) < 44) return@use false
                val isRiff = header[0] == 'R'.code.toByte() &&
                    header[1] == 'I'.code.toByte() &&
                    header[2] == 'F'.code.toByte() &&
                    header[3] == 'F'.code.toByte() &&
                    header[8] == 'W'.code.toByte() &&
                    header[9] == 'A'.code.toByte() &&
                    header[10] == 'V'.code.toByte() &&
                    header[11] == 'E'.code.toByte()
                val rate = (header[24].toInt() and 0xFF) or
                    ((header[25].toInt() and 0xFF) shl 8) or
                    ((header[26].toInt() and 0xFF) shl 16) or
                    ((header[27].toInt() and 0xFF) shl 24)
                val dataSize = (header[40].toInt() and 0xFF) or
                    ((header[41].toInt() and 0xFF) shl 8) or
                    ((header[42].toInt() and 0xFF) shl 16) or
                    ((header[43].toInt() and 0xFF) shl 24)
                isRiff && rate >= 8000 && dataSize > 0
            }
        }.getOrDefault(false)
        if (!hasValidRiff) {
            updateWavHeader(wavFile, 1, fallbackSampleRate)
        }
    }

    private fun updateWavHeader(wavFile: File, channels: Int, sampleRate: Int = SAMPLE_RATE) {
        if (!wavFile.exists() || wavFile.length() < 44) return

        val safeRate = sampleRate.coerceAtLeast(8000)
        val totalAudioLen = wavFile.length() - 44
        val totalDataLen = totalAudioLen + 36
        val byteRate = safeRate * channels * 2

        val header = ByteArray(44)
        header[0] = 'R'.code.toByte()
        header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte()
        header[3] = 'F'.code.toByte()
        header[4] = (totalDataLen and 0xff).toByte()
        header[5] = ((totalDataLen shr 8) and 0xff).toByte()
        header[6] = ((totalDataLen shr 16) and 0xff).toByte()
        header[7] = ((totalDataLen shr 24) and 0xff).toByte()
        header[8] = 'W'.code.toByte()
        header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte()
        header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte()
        header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte()
        header[15] = ' '.code.toByte()
        header[16] = 16
        header[17] = 0
        header[18] = 0
        header[19] = 0
        header[20] = 1
        header[21] = 0
        header[22] = channels.toByte()
        header[23] = 0
        header[24] = (safeRate and 0xff).toByte()
        header[25] = ((safeRate shr 8) and 0xff).toByte()
        header[26] = ((safeRate shr 16) and 0xff).toByte()
        header[27] = ((safeRate shr 24) and 0xff).toByte()
        header[28] = (byteRate and 0xff).toByte()
        header[29] = ((byteRate shr 8) and 0xff).toByte()
        header[30] = ((byteRate shr 16) and 0xff).toByte()
        header[31] = ((byteRate shr 24) and 0xff).toByte()
        header[32] = (channels * 2).toByte()
        header[33] = 0
        header[34] = 16
        header[35] = 0
        header[36] = 'd'.code.toByte()
        header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte()
        header[39] = 'a'.code.toByte()
        header[40] = (totalAudioLen and 0xff).toByte()
        header[41] = ((totalAudioLen shr 8) and 0xff).toByte()
        header[42] = ((totalAudioLen shr 16) and 0xff).toByte()
        header[43] = ((totalAudioLen shr 24) and 0xff).toByte()

        try {
            RandomAccessFile(wavFile, "rw").use { raf ->
                raf.seek(0)
                raf.write(header)
            }
        } catch (e: Exception) {
            Log.e(TAG, "WAV basligi guncelleme hatasi", e)
        }
    }
}
