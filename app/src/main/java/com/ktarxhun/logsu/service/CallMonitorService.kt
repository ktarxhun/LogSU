package com.ktarxhun.logsu.service

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.ktarxhun.logsu.LogSuApp
import com.ktarxhun.logsu.data.model.CallRecord
import com.ktarxhun.logsu.data.model.CallType
import com.ktarxhun.logsu.root.AudioCaptureController
import com.ktarxhun.logsu.root.RootShellManager
import com.ktarxhun.logsu.stt.OfflineSpeechTranscriber
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

class CallMonitorService : Service() {

    companion object {
        private const val TAG = "CallMonitorService"
        const val ACTION_START_CALL = "com.ktarxhun.logsu.ACTION_START_CALL"
        const val ACTION_STOP_CALL = "com.ktarxhun.logsu.ACTION_STOP_CALL"
        const val ACTION_START_AMBIENT = "com.ktarxhun.logsu.ACTION_START_AMBIENT"
        const val ACTION_STOP_AMBIENT = "com.ktarxhun.logsu.ACTION_STOP_AMBIENT"

        const val EXTRA_PHONE_NUMBER = "extra_phone_number"
        const val EXTRA_CALL_TYPE = "extra_call_type"

        private const val CALL_LOG_RETRY_DELAY_MS = 500L
        private const val CALL_LOG_QUERY_ATTEMPTS = 4
        private const val CALL_LOG_STRICT_DISTANCE_MS = 45_000L
        private const val CALL_LOG_MATCH_WINDOW_MS = 120_000L

        private val rootFallbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private val _isAmbientRecordingFlow = MutableStateFlow(false)
        val isAmbientRecordingFlow = _isAmbientRecordingFlow.asStateFlow()

        @Volatile
        var isCallRecordingActive: Boolean = false
            private set

        @Volatile
        var isVoipRecordingActive: Boolean = false
            private set

        @Volatile
        private var instance: CallMonitorService? = null

        fun updateActiveCallNumber(phoneNumber: String): Boolean {
            if (phoneNumber.isBlank() || phoneNumber == "Bilinmeyen") return false
            val svc = instance ?: return false
            if (!svc.isRecording || svc.currentCallType == CallType.AMBIENT_RECORDING) return false
            if (svc.currentPhoneNumber == "Bilinmeyen" || svc.currentPhoneNumber.isBlank()) {
                svc.currentPhoneNumber = phoneNumber
            }
            return true
        }

        fun startCall(context: Context, phoneNumber: String, callType: CallType) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, CallMonitorService::class.java).apply {
                action = ACTION_START_CALL
                putExtra(EXTRA_PHONE_NUMBER, phoneNumber)
                putExtra(EXTRA_CALL_TYPE, callType.name)
            }
            var started = false
            try {
                appCtx.startForegroundService(intent)
                started = true
            } catch (e: Exception) {
                Log.w(TAG, "Standart startForegroundService basarisiz (${e.javaClass.simpleName}: ${e.message}), Root Shell deneniyor")
            }

            if (!started) {
                rootFallbackScope.launch {
                    startViaRoot(appCtx, ACTION_START_CALL, phoneNumber, callType)
                }
            }
        }

        fun stopCall(context: Context, onlyIfVoip: Boolean = false) {
            if (onlyIfVoip && !isVoipRecordingActive) return
            if (!isCallRecordingActive && instance == null) return

            val appCtx = context.applicationContext
            val intent = Intent(appCtx, CallMonitorService::class.java).apply {
                action = ACTION_STOP_CALL
            }
            var stopped = false
            try {
                appCtx.startService(intent)
                stopped = true
            } catch (e: Exception) {
                Log.w(TAG, "Standart stopService basarisiz (${e.javaClass.simpleName}: ${e.message}), Root Shell deneniyor")
            }

            if (!stopped) {
                rootFallbackScope.launch {
                    stopViaRoot(appCtx)
                }
            }
        }

        private fun startViaRoot(context: Context, action: String, phoneNumber: String, callType: CallType) {
            val pkg = context.packageName
            val cls = CallMonitorService::class.java.name
            val cmd = "am start-foreground-service -a ${RootShellManager.shellQuote(action)} " +
                "--es ${RootShellManager.shellQuote(EXTRA_PHONE_NUMBER)} ${RootShellManager.shellQuote(phoneNumber)} " +
                "--es ${RootShellManager.shellQuote(EXTRA_CALL_TYPE)} ${RootShellManager.shellQuote(callType.name)} " +
                RootShellManager.shellQuote("$pkg/$cls")
            RootShellManager.execute(cmd)
        }

        private fun stopViaRoot(context: Context) {
            val pkg = context.packageName
            val cls = CallMonitorService::class.java.name
            val cmd = "am start-service -a ${RootShellManager.shellQuote(ACTION_STOP_CALL)} ${RootShellManager.shellQuote("$pkg/$cls")}"
            RootShellManager.execute(cmd)
        }

        fun toggleAmbientRecording(context: Context) {
            if (_isAmbientRecordingFlow.value) {
                stopAmbientRecording(context)
            } else {
                startAmbientRecording(context)
            }
        }

        fun startAmbientRecording(context: Context): Boolean {
            val appCtx = context.applicationContext
            if (isCallRecordingActive) {
                showMainToast(appCtx, "Aktif arama kaydı sürerken ortam ses kaydı başlatılamaz.")
                _isAmbientRecordingFlow.value = false
                return false
            }
            if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                showMainToast(appCtx, "Mikrofon izni verilmediği için ses kaydı başlatılamadı.")
                _isAmbientRecordingFlow.value = false
                return false
            }
            _isAmbientRecordingFlow.value = true
            val intent = Intent(appCtx, CallMonitorService::class.java).apply {
                action = ACTION_START_AMBIENT
            }
            return try {
                appCtx.startForegroundService(intent)
                true
            } catch (e: Exception) {
                Log.e(TAG, "Ortam ses kaydi servisi baslatilamadi", e)
                _isAmbientRecordingFlow.value = false
                showMainToast(appCtx, "Ses kaydı başlatılamadı: ${e.message ?: "servis hatası"}")
                false
            }
        }

        fun stopAmbientRecording(context: Context) {
            _isAmbientRecordingFlow.value = false
            if (instance == null) return
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, CallMonitorService::class.java).apply {
                action = ACTION_STOP_AMBIENT
            }
            try {
                appCtx.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Ortam ses kaydi durdurma istegi gonderilemedi", e)
            }
        }

        private fun showMainToast(context: Context, message: String) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private data class ActiveSession(
        val generation: Long,
        val startTimeMs: Long,
        val callType: CallType,
        val file: File
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionMutex = Mutex()
    private val audioController = AudioCaptureController()
    private val sessionGenCounter = AtomicLong(0L)

    @Volatile
    private var currentPhoneNumber: String = "Bilinmeyen"
    @Volatile
    private var currentCallType: CallType = CallType.INCOMING_GSM
    @Volatile
    private var activeSession: ActiveSession? = null
    @Volatile
    private var isRecording = false
    @Volatile
    private var isForegroundStarted = false
    @Volatile
    private var activeStartJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_CALL -> {
                val number = intent.getStringExtra(EXTRA_PHONE_NUMBER) ?: "Bilinmeyen"
                val typeStr = intent.getStringExtra(EXTRA_CALL_TYPE) ?: CallType.INCOMING_GSM.name
                val type = try { CallType.valueOf(typeStr) } catch (_: Exception) { CallType.INCOMING_GSM }
                handleStartCall(number, type)
            }
            ACTION_STOP_CALL -> {
                if (isRecording && currentCallType != CallType.AMBIENT_RECORDING) {
                    stopRecordingSession()
                } else if (!isRecording) {
                    stopSelfIfIdle()
                }
            }
            ACTION_START_AMBIENT -> {
                handleStartAmbient()
            }
            ACTION_STOP_AMBIENT -> {
                if (isRecording && currentCallType == CallType.AMBIENT_RECORDING) {
                    stopRecordingSession()
                } else if (!isRecording) {
                    _isAmbientRecordingFlow.value = false
                    stopSelfIfIdle()
                }
            }
            else -> {
                if (!isRecording) {
                    stopSelfIfIdle()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStartCall(phoneNumber: String, callType: CallType) {
        if (isRecording && currentCallType != CallType.AMBIENT_RECORDING) {
            if (!isForegroundStarted) {
                ensureForeground(callType)
            }
            if (phoneNumber.isNotBlank() && phoneNumber != "Bilinmeyen" &&
                (currentPhoneNumber == "Bilinmeyen" || currentPhoneNumber.isBlank())
            ) {
                currentPhoneNumber = phoneNumber
            }
            return
        }

        // Ortam ses kaydi surerken gelen arama varsa once ortam kaydini kaydedip kapat, sonra aramayi baslat.
        if (isRecording && currentCallType == CallType.AMBIENT_RECORDING) {
            if (!ensureForeground(callType)) return
            val previous = detachActiveSession()
            audioController.requestStop()
            val prevStartJob = activeStartJob
            // Yeni arama oturumunu hemen kaydet ki gecis sirasindaki ikinci OFFHOOK/IDLE yayini yarismasin.
            val nextSession = allocateSession(phoneNumber, callType)
            activeStartJob = serviceScope.launch {
                prevStartJob?.join()
                if (previous != null) {
                    finalizeStoppedSession(previous, "Ortam Ses Kaydı", System.currentTimeMillis(), shutdownWhenDone = false)
                }
                runSessionStart(nextSession)
            }
            return
        }

        startRecordingSessionInternal(phoneNumber, callType, foregroundReady = false)
    }

    private fun handleStartAmbient() {
        if (isRecording) {
            if (currentCallType != CallType.AMBIENT_RECORDING) {
                if (!isForegroundStarted) ensureForeground(currentCallType)
                _isAmbientRecordingFlow.value = false
                showMainToast(applicationContext, "Aktif arama kaydı sürerken ortam ses kaydı başlatılamaz.")
            } else if (!isForegroundStarted) {
                ensureForeground(CallType.AMBIENT_RECORDING)
            }
            return
        }
        startRecordingSessionInternal("Ortam Ses Kaydı", CallType.AMBIENT_RECORDING, foregroundReady = false)
    }

    private fun ensureForeground(callType: CallType): Boolean {
        val notification = buildNotification(callType)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    startForeground(
                        1001,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } catch (e: SecurityException) {
                    val rootReady = RootShellManager.isRootCached()
                    Log.w(
                        TAG,
                        "MICROPHONE FGS tipi reddedildi, specialUse ile devam ediliyor (rootCached=$rootReady): ${e.message}"
                    )
                    startForeground(
                        1001,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    1001,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(1001, notification)
            }
            isForegroundStarted = true
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground basarisiz oldu", e)
            isForegroundStarted = false
            false
        }
    }

    private fun allocateSession(phoneNumber: String, callType: CallType): ActiveSession {
        val generation = sessionGenCounter.incrementAndGet()
        val nowMs = System.currentTimeMillis()
        val dir = getRecordingsDir()
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(nowMs))
        val prefix = when (callType) {
            CallType.WHATSAPP_CALL -> "whatsapp"
            CallType.AMBIENT_RECORDING -> "ambient"
            else -> "call"
        }
        val targetFile = File(dir, "${prefix}_${timeStamp}.wav")
        val session = ActiveSession(
            generation = generation,
            startTimeMs = nowMs,
            callType = callType,
            file = targetFile
        )
        isRecording = true
        currentPhoneNumber = phoneNumber
        currentCallType = callType
        activeSession = session
        syncStaticFlags(callType)
        return session
    }

    private fun startRecordingSessionInternal(
        phoneNumber: String,
        callType: CallType,
        foregroundReady: Boolean
    ) {
        if (!foregroundReady && !ensureForeground(callType)) {
            isRecording = false
            syncStaticFlags(null)
            stopSelf()
            return
        }

        val session = allocateSession(phoneNumber, callType)
        activeStartJob = serviceScope.launch {
            runSessionStart(session)
        }
    }

    private suspend fun runSessionStart(session: ActiveSession) {
        val generation = session.generation
        val callType = session.callType
        val targetFile = session.file
        val isDualChannel = callType != CallType.AMBIENT_RECORDING
        val rootMode = when (callType) {
            CallType.WHATSAPP_CALL -> "voip"
            CallType.AMBIENT_RECORDING -> "ambient"
            else -> "gsm"
        }
        Log.i(TAG, "Ses kaydi oturumu baslatildi: $currentPhoneNumber ($callType, dual=$isDualChannel, mode=$rootMode)")

        val started = sessionMutex.withLock {
            if (!isRecording || activeSession?.generation != generation) {
                return@withLock false
            }
            audioController.startRecording(
                targetWavFile = targetFile,
                enableDualInternalMic = isDualChannel,
                useRootCapture = isDualChannel,
                rootApkPath = packageCodePath,
                rootCaptureMode = rootMode
            )
        }

        if (!started) {
            var shouldShutdown = false
            sessionMutex.withLock {
                if (activeSession?.generation == generation) {
                    Log.w(TAG, "Ses kaydi baslatilamadi, bos oturum kapatiliyor")
                    isRecording = false
                    activeSession = null
                    syncStaticFlags(null)
                    shouldShutdown = true
                }
                if (targetFile.exists() && targetFile.length() <= 44L) {
                    runCatching { targetFile.delete() }
                }
            }
            if (shouldShutdown) {
                if (callType == CallType.AMBIENT_RECORDING) {
                    showMainToast(applicationContext, "Ses kaydı başlatılamadı.")
                }
                shutdownIfIdle("kayit baslatilamadi")
            }
        }
        // Not: started == true iken oturum durdurulduysa, stopRecordingSession/onDestroy bu job'u
        // join() ile bekleyip finalizeStoppedSession icinde durdurur ve gecerli sesi kaydeder.
    }

    private fun detachActiveSession(): ActiveSession? {
        val current = activeSession
        isRecording = false
        activeSession = null
        syncStaticFlags(null)
        return current
    }

    private fun syncStaticFlags(activeType: CallType?) {
        _isAmbientRecordingFlow.value = activeType == CallType.AMBIENT_RECORDING
        isCallRecordingActive = activeType != null && activeType != CallType.AMBIENT_RECORDING
        isVoipRecordingActive = activeType == CallType.WHATSAPP_CALL
    }

    private fun stopRecordingSession() {
        val session = detachActiveSession() ?: run {
            stopSelfIfIdle()
            return
        }
        val endTimeMs = System.currentTimeMillis()
        val capturedNumber = currentPhoneNumber
        val pendingStart = activeStartJob
        // Baslatma hala root bekleme dongusundeyse hemen iptal et.
        audioController.requestStop()

        serviceScope.launch {
            withContext(NonCancellable) {
                pendingStart?.join()
                finalizeStoppedSession(session, capturedNumber, endTimeMs, shutdownWhenDone = true)
            }
        }
    }

    private suspend fun finalizeStoppedSession(
        session: ActiveSession,
        capturedNumber: String,
        endTimeMs: Long,
        shutdownWhenDone: Boolean
    ) {
        sessionMutex.withLock {
            runCatching { audioController.stopRecordingSuspend() }
                .onFailure { Log.e(TAG, "Ses kontrolcusu durdurma hatasi", it) }
        }

        val capturedFile = session.file
        val capturedType = session.callType
        val capturedStart = session.startTimeMs

        val wavDurationSec = computeWavDurationSeconds(capturedFile)
        val wallDurationSec = ((endTimeMs - capturedStart) / 1000L).coerceAtLeast(0L)
        val durationSec = if (wavDurationSec > 0L) wavDurationSec else wallDurationSec

        val hasValidAudio = capturedFile.exists() && capturedFile.length() > 44L
        if (!hasValidAudio || durationSec < 1L) {
            Log.w(TAG, "Bos veya 0 saniyelik kayit elendi (size=${capturedFile.length()}, sure=${durationSec}s)")
            runCatching { capturedFile.delete() }
            if (shutdownWhenDone) shutdownIfIdle("gecersiz kayit")
            return
        }

        var finalNumber = capturedNumber
        var finalContactName: String? = null
        var finalCallType = capturedType

        when (capturedType) {
            CallType.AMBIENT_RECORDING -> {
                finalContactName = "Yüz Yüze / Ortam Kaydı"
            }
            CallType.WHATSAPP_CALL -> {
                finalContactName = null
            }
            else -> {
                if (finalNumber == "Bilinmeyen" || finalNumber.isBlank()) {
                    val logInfo = resolveCallInfoFromLog(capturedStart, endTimeMs)
                    if (logInfo != null) {
                        finalNumber = logInfo.number
                        finalContactName = logInfo.cachedName
                        logInfo.callType?.let { finalCallType = it }
                    }
                }
                if (finalContactName.isNullOrBlank()) {
                    finalContactName = getContactName(finalNumber)
                }
            }
        }
        val isContact = capturedType != CallType.AMBIENT_RECORDING && !finalContactName.isNullOrBlank()

        val record = CallRecord(
            phoneNumber = finalNumber,
            contactName = finalContactName,
            isContact = isContact,
            callType = finalCallType,
            startTime = capturedStart,
            endTime = endTimeMs,
            durationSeconds = durationSec,
            audioFilePath = capturedFile.absolutePath,
            videoFilePath = null,
            touchFilePath = null,
            transcript = null,
            isLocked = false
        )

        val recordId = runCatching {
            LogSuApp.instance.repository.insertCallRecord(record)
        }.onFailure {
            Log.e(TAG, "Ses kaydi veritabanina eklenemedi", it)
        }.getOrNull()

        if (recordId != null) {
            Log.i(TAG, "Ses kaydi veritabanina eklendi, ID: $recordId (${durationSec}s)")
            val transcriptText = runCatching {
                OfflineSpeechTranscriber.transcribeCallSuspend(capturedFile)
            }.getOrDefault("")
            if (transcriptText.isNotBlank()) {
                runCatching { LogSuApp.instance.repository.updateTranscript(recordId, transcriptText) }
            }
        }

        if (shutdownWhenDone) {
            shutdownIfIdle("kayit tamamlandi")
        }
    }

    private fun stopSelfIfIdle() {
        if (!isRecording) {
            if (isForegroundStarted) {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                isForegroundStarted = false
            }
            stopSelf()
        }
    }

    /**
     * Servisi yalnizca bu sirada baska bir kayit baslamadiysa kapatir.
     */
    private suspend fun shutdownIfIdle(reason: String) {
        sessionMutex.withLock {
            if (isRecording) {
                Log.i(TAG, "Baska kayit aktif, servis kapatilmiyor ($reason)")
                return@withLock
            }
            if (isForegroundStarted) {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                isForegroundStarted = false
            }
            stopSelf()
        }
    }

    private fun computeWavDurationSeconds(wavFile: File?): Long {
        if (wavFile == null || !wavFile.exists() || wavFile.length() <= 44L) return 0L
        return try {
            RandomAccessFile(wavFile, "r").use { raf ->
                val header = ByteArray(44)
                if (raf.read(header) < 44) return 0L
                val channels = ((header[22].toInt() and 0xFF) or ((header[23].toInt() and 0xFF) shl 8)).coerceIn(1, 2)
                val sampleRate = ((header[24].toInt() and 0xFF) or
                    ((header[25].toInt() and 0xFF) shl 8) or
                    ((header[26].toInt() and 0xFF) shl 16) or
                    ((header[27].toInt() and 0xFF) shl 24)).coerceAtLeast(8000)
                val audioBytes = wavFile.length() - 44L
                val bytesPerSec = sampleRate.toLong() * channels.toLong() * 2L
                if (bytesPerSec > 0L) audioBytes / bytesPerSec else 0L
            }
        } catch (_: Exception) {
            0L
        }
    }

    private fun getRecordingsDir(): File {
        val dir = File(filesDir, "recordings")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private data class CallLogInfo(
        val number: String,
        val cachedName: String?,
        val callType: CallType?,
        val dateMs: Long,
        val durationSec: Long
    )

    /**
     * Kaydin baslangic/bitis zamanina en yakin CallLog satirini secer.
     * CallLog.Calls.DATE gelen aramada calma baslangici olabildigi icin 45 sn'lik siki pencere kullanilir.
     */
    private suspend fun resolveCallInfoFromLog(startMs: Long, endMs: Long): CallLogInfo? {
        repeat(CALL_LOG_QUERY_ATTEMPTS) { attempt ->
            val strictMatch = queryClosestCallLog(startMs, endMs, CALL_LOG_STRICT_DISTANCE_MS)
            if (strictMatch != null) {
                if (attempt > 0) Log.d(TAG, "CallLog kaydi ${attempt + 1}. denemede bulundu")
                return strictMatch
            }
            if (attempt < CALL_LOG_QUERY_ATTEMPTS - 1) {
                delay(CALL_LOG_RETRY_DELAY_MS)
            }
        }

        val looseMatch = queryClosestCallLog(startMs, endMs, CALL_LOG_MATCH_WINDOW_MS)
        if (looseMatch != null) {
            Log.i(TAG, "CallLog kaydi genis pencerede eslesti (kayit=$startMs, log=${looseMatch.dateMs})")
        } else {
            Log.w(TAG, "CallLog eslesmesi bulunamadi (kayit=$startMs)")
        }
        return looseMatch
    }

    private fun queryClosestCallLog(startMs: Long, endMs: Long, maxDistanceMs: Long): CallLogInfo? {
        val windowStart = startMs - CALL_LOG_MATCH_WINDOW_MS
        return try {
            val cursor = contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DATE,
                    CallLog.Calls.DURATION
                ),
                "${CallLog.Calls.DATE} >= ?",
                arrayOf(windowStart.toString()),
                "${CallLog.Calls.DATE} DESC"
            )
            val expectedDurationSec = ((endMs - startMs) / 1000L).coerceAtLeast(0L)
            cursor?.use {
                val numberIdx = it.getColumnIndexOrThrow(CallLog.Calls.NUMBER)
                val nameIdx = it.getColumnIndexOrThrow(CallLog.Calls.CACHED_NAME)
                val typeIdx = it.getColumnIndexOrThrow(CallLog.Calls.TYPE)
                val dateIdx = it.getColumnIndexOrThrow(CallLog.Calls.DATE)
                val durationIdx = it.getColumnIndexOrThrow(CallLog.Calls.DURATION)

                var best: CallLogInfo? = null
                var bestScore = Long.MAX_VALUE

                while (it.moveToNext()) {
                    val num = it.getString(numberIdx)
                    if (num.isNullOrBlank()) continue

                    val typeInt = it.getInt(typeIdx)
                    val inferredType = when (typeInt) {
                        CallLog.Calls.INCOMING_TYPE -> CallType.INCOMING_GSM
                        CallLog.Calls.OUTGOING_TYPE -> CallType.OUTGOING_GSM
                        CallLog.Calls.ANSWERED_EXTERNALLY_TYPE -> CallType.INCOMING_GSM
                        else -> continue
                    }

                    val dateMs = it.getLong(dateIdx)
                    val durationSec = it.getLong(durationIdx).coerceAtLeast(0L)
                    val callEndMs = dateMs + durationSec * 1000L

                    val distance = when {
                        dateMs in startMs..endMs || callEndMs in startMs..endMs -> 0L
                        startMs in dateMs..callEndMs -> 0L
                        dateMs < startMs -> startMs - callEndMs.coerceAtLeast(dateMs)
                        else -> dateMs - endMs
                    }.coerceAtLeast(0L)
                    if (distance > maxDistanceMs) continue

                    val durationDiff = abs(durationSec - expectedDurationSec).coerceAtMost(999L)
                    val score = distance * 1000L + durationDiff
                    if (score < bestScore) {
                        bestScore = score
                        best = CallLogInfo(
                            number = num,
                            cachedName = it.getString(nameIdx),
                            callType = inferredType,
                            dateMs = dateMs,
                            durationSec = durationSec
                        )
                    }
                }
                best
            }
        } catch (e: Exception) {
            Log.w(TAG, "CallLog sorgulanamadi: ${e.message}")
            null
        }
    }

    private fun getContactName(phoneNumber: String): String? {
        if (phoneNumber.isBlank() || phoneNumber == "Bilinmeyen" || phoneNumber == "Ortam Ses Kaydı") return null
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phoneNumber))
            val cursor: Cursor? = contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    it.getString(it.getColumnIndexOrThrow(ContactsContract.PhoneLookup.DISPLAY_NAME))
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun buildNotification(callType: CallType): Notification {
        val title = if (callType == CallType.AMBIENT_RECORDING) "Ortam Ses Kaydı" else "Arama Servisi"
        val desc = if (callType == CallType.AMBIENT_RECORDING) "Arka planda ses kaydediliyor" else "Arama ses kaydı aktif"

        return NotificationCompat.Builder(this, LogSuApp.CHANNEL_CALL_MONITOR)
            .setContentTitle(title)
            .setContentText(desc)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        val lingeringSession = detachActiveSession()
        val capturedNum = currentPhoneNumber
        val pendingStart = activeStartJob
        isForegroundStarted = false
        instance = null
        audioController.requestStop()
        val needsCleanup = lingeringSession != null || audioController.isActiveRecording() || pendingStart?.isActive == true
        serviceScope.cancel()
        if (needsCleanup) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                runCatching { pendingStart?.join() }
                if (lingeringSession != null) {
                    runCatching {
                        finalizeStoppedSession(lingeringSession, capturedNum, System.currentTimeMillis(), shutdownWhenDone = false)
                    }
                } else {
                    sessionMutex.withLock {
                        runCatching { audioController.stopRecordingSuspend() }
                    }
                }
                Log.i(TAG, "Servis kapanirken aktif ses kaydi durduruldu")
            }
        }
        super.onDestroy()
    }
}
