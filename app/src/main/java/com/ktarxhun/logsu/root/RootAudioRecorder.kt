package com.ktarxhun.logsu.root

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

private const val DEFAULT_SAMPLE_RATE = 44100
private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
private const val READ_BUFFER_SAMPLES = 2048
private const val EMPTY_READ_SLEEP_MS = 20L
private const val STOP_POLL_MS = 250L
private const val WORLD_READ_WRITE = 438 // 0666
private const val GSM_SETTLE_DELAY_MS = 700L
private const val GSM_PRIMARY_PROBE_MS = 3000L
private const val FALLBACK_PROBE_MS = 1200L
private const val MAX_CONSECUTIVE_READ_ERRORS = 5

/** Kayit sirasinda alt sinirin altina inilince ( or. <200 MB) temiz durma esigi. */
private const val MIN_FREE_BYTES = 200L * 1024 * 1024
private const val STORAGE_CHECK_INTERVAL_MS = 15_000L

/** Stop dosyasi gorulunce ya da SIGTERM alininca dongunun kirilmasi icin ortak bayrak. */
private val stopRequested = AtomicBoolean(false)

/**
 * Root (app_process) altinda calisan, Context gerektirmeyen cagri ve ortam sesi kaydedici.
 * Uygulama UID'si yerine UID 0 ile AudioRecord actigi icin Android 14/15 arka plan
 * mikrofon kisitlarindan (App op 27, setSilenced) bagimsiz calisir.
 * Qualcomm Audio HAL kararligi icin GSM modunda yalnizca VOICE_CALL -> MIC sirasini,
 * VoIP modunda VOICE_COMMUNICATION -> MIC sirasini kullanir; GSM sirasinda DSP modunu
 * bozan VOICE_COMMUNICATION veya VoIP sirasinda VOICE_CALL acmaz.
 *
 * Kullanim: RootAudioRecorder <outputWav> <stopFile> <parentPid> [mode: gsm|voip|ambient]
 * Cikis kodlari: 0 basarili, 1 kayit hatasi, 2 arguman hatasi, 3 ses kaynagi yok.
 */
object RootAudioRecorder {
    const val FATAL_PREFIX = "FATAL:"

    private data class OpenedRecord(
        val record: AudioRecord,
        val sampleRate: Int,
        val channels: Int,
        val initialSamples: ShortArray,
        val initialCount: Int
    )

    /** Denenecek kaynak + kanal kombinasyonu (GSM'de once stereo, sonra mono yedekler). */
    private data class SourceConfig(val source: Int, val channelMask: Int, val channels: Int)

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 3) {
            System.err.println("$FATAL_PREFIX Kullanim: RootAudioRecorder <outputWav> <stopFile> <parentPid> [mode]")
            exitProcess(2)
        }

        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        } catch (_: Throwable) {
        }

        val outputFile = File(args[0])
        val stopFile = File(args[1])
        val parentPid = args[2].toIntOrNull() ?: -1
        val mode = args.getOrNull(3)?.lowercase() ?: "gsm"

        val finalizer = Finalizer(outputFile, stopFile)
        val shutdownHook = Thread({ finalizer.finalizeRecording() }, "RootAudioRecorderShutdown")
        try {
            Runtime.getRuntime().addShutdownHook(shutdownHook)
        } catch (_: Throwable) {
        }

        var exitCode = 0
        var watchdog: Thread? = null

        try {
            outputFile.parentFile?.mkdirs()

            // GSM/VoLTE aramasinda OFFHOOK aninda RIL/IMS ses yolunun oturmasi icin kisa bekleme.
            if (mode == "gsm") {
                val settleUntil = SystemClock.elapsedRealtime() + GSM_SETTLE_DELAY_MS
                while (SystemClock.elapsedRealtime() < settleUntil && !stopRequested.get() && !stopFile.exists()) {
                    if (parentPid > 0 && !File("/proc/$parentPid").exists()) break
                    Thread.sleep(50L)
                }
            }

            val candidateConfigs = configsForMode(mode)
            val candidateRates = sampleRatesForMode(mode)
            val sampleBuffer = ShortArray(READ_BUFFER_SAMPLES)
            val byteBuffer = ByteArray(READ_BUFFER_SAMPLES * 2)

            val opened = openProducingRecord(candidateConfigs, candidateRates, sampleBuffer, stopFile, parentPid)
            if (opened == null) {
                if (!stopRequested.get() && !stopFile.exists()) {
                    System.err.println("$FATAL_PREFIX Hicbir ses kaynagi veri uretemedi (mode=$mode)")
                    exitCode = 3
                }
            } else {
                val source = opened.record
                val channels = opened.channels
                finalizer.record = source
                finalizer.sampleRate = opened.sampleRate
                finalizer.channels = channels

                val out = FileOutputStream(outputFile)
                finalizer.fos = out
                out.write(ByteArray(44))
                try {
                    Os.chmod(outputFile.absolutePath, WORLD_READ_WRITE)
                } catch (_: Throwable) {
                }

                // Ilk dogrulanmis PCM blogunu hemen diske yaz ve flush et; uygulama sureci >44 bayti aninda gorur.
                if (opened.initialCount > 0) {
                    writeSamples(out, opened.initialSamples, alignToFrame(opened.initialCount, channels), byteBuffer)
                    out.flush()
                }

                watchdog = startStopWatchdog(source, stopFile, parentPid)

                var loggedWaiting = false
                var consecutiveEmptyReads = 0
                var consecutiveErrors = 0
                var lastStorageCheck = SystemClock.elapsedRealtime()

                while (!stopRequested.get()) {
                    if (stopFile.exists()) break
                    if (parentPid > 0 && !File("/proc/$parentPid").exists()) {
                        System.out.println("Ust surec kapandi, kayit sonlandiriliyor")
                        break
                    }

                    // Depolama korumasi: bos alan alt sinirin altina inince temiz dur.
                    val nowStorage = SystemClock.elapsedRealtime()
                    if (nowStorage - lastStorageCheck >= STORAGE_CHECK_INTERVAL_MS) {
                        lastStorageCheck = nowStorage
                        val free = try {
                            outputFile.usableSpace
                        } catch (_: Throwable) {
                            Long.MAX_VALUE
                        }
                        if (free in 1 until MIN_FREE_BYTES) {
                            System.out.println("Depolama alt sinirin altinda ($free bayt), kayit temiz durduruluyor")
                            break
                        }
                    }

                    val read = try {
                        source.read(sampleBuffer, 0, sampleBuffer.size, AudioRecord.READ_NON_BLOCKING)
                    } catch (t: Throwable) {
                        if (stopRequested.get()) break
                        AudioRecord.ERROR_DEAD_OBJECT
                    }

                    if (read > 0) {
                        loggedWaiting = false
                        consecutiveEmptyReads = 0
                        consecutiveErrors = 0
                        writeSamples(out, sampleBuffer, alignToFrame(read, channels), byteBuffer)
                    } else if (read < 0) {
                        if (stopRequested.get()) break
                        // DEAD_OBJECT (-6) veya tekrarlayan HAL hatasinda audioserver'i zorlamadan temiz cik.
                        if (read == AudioRecord.ERROR_DEAD_OBJECT || ++consecutiveErrors >= MAX_CONSECUTIVE_READ_ERRORS) {
                            System.err.println("$FATAL_PREFIX Ses okuma hatasi (read=$read, tekrar=$consecutiveErrors)")
                            break
                        }
                        Thread.sleep(EMPTY_READ_SLEEP_MS)
                    } else {
                        consecutiveEmptyReads++
                        if (!loggedWaiting && consecutiveEmptyReads >= 50) {
                            loggedWaiting = true
                            System.out.println("Ses kaynagi gecici olarak bos (read=0), bekleniyor")
                        }
                        Thread.sleep(EMPTY_READ_SLEEP_MS)
                    }
                }

                try {
                    out.flush()
                } catch (_: Throwable) {
                }
                try {
                    out.fd.sync()
                } catch (_: Throwable) {
                }
            }
        } catch (t: Throwable) {
            System.err.println("$FATAL_PREFIX ${t.javaClass.simpleName}: ${t.message}")
            t.printStackTrace(System.err)
            exitCode = 1
        } finally {
            try {
                watchdog?.interrupt()
            } catch (_: Throwable) {
            }
            finalizer.finalizeRecording()
            if (finalizer.headerFailed && exitCode == 0) exitCode = 1
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook)
            } catch (_: Throwable) {
            }
        }

        exitProcess(exitCode)
    }

    /** Stereo akista cerceve (L+R) butunlugunu korumak icin ornek sayisini kanal katina indirger. */
    private fun alignToFrame(count: Int, channels: Int): Int {
        if (count <= 0) return 0
        return if (channels == 2) count and 1.inv() else count
    }

    private fun writeSamples(
        out: FileOutputStream,
        samples: ShortArray,
        count: Int,
        byteBuffer: ByteArray
    ) {
        for (i in 0 until count) {
            val sample = samples[i].toInt()
            byteBuffer[i * 2] = (sample and 0xFF).toByte()
            byteBuffer[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        out.write(byteBuffer, 0, count * 2)
    }

    /**
     * Qualcomm Audio HAL / audioserver kararligi icin yalnizca guvenli kaynak kombinasyonlari denenir:
     * - gsm: once VOICE_CALL STEREO (uplink=sol, downlink=sag ayrimi), basarisizsa VOICE_CALL mono -> MIC mono.
     *   VOICE_COMMUNICATION/DOWNLINK/UPLINK acilmaz.
     * - voip: MIC -> VOICE_COMMUNICATION mono (WhatsApp mikrofonunu calma riskini azaltmak icin MIC onde).
     * - ambient: MIC -> VOICE_RECOGNITION -> DEFAULT mono.
     * Redmi Note 9 Pro (`miatoll`/atoll) audio_policy_configuration.xml voice_rx kaydinda
     * AUDIO_CHANNEL_IN_STEREO destekli oldugu cihazdan dogrulandi.
     */
    private fun configsForMode(mode: String): List<SourceConfig> = when (mode) {
        "voip" -> listOf(
            SourceConfig(MediaRecorder.AudioSource.MIC, AudioFormat.CHANNEL_IN_MONO, 1),
            SourceConfig(MediaRecorder.AudioSource.VOICE_COMMUNICATION, AudioFormat.CHANNEL_IN_MONO, 1)
        )
        "ambient" -> listOf(
            SourceConfig(MediaRecorder.AudioSource.MIC, AudioFormat.CHANNEL_IN_MONO, 1),
            SourceConfig(MediaRecorder.AudioSource.VOICE_RECOGNITION, AudioFormat.CHANNEL_IN_MONO, 1),
            SourceConfig(MediaRecorder.AudioSource.DEFAULT, AudioFormat.CHANNEL_IN_MONO, 1)
        )
        else -> listOf(
            SourceConfig(MediaRecorder.AudioSource.VOICE_CALL, AudioFormat.CHANNEL_IN_STEREO, 2),
            SourceConfig(MediaRecorder.AudioSource.VOICE_CALL, AudioFormat.CHANNEL_IN_MONO, 1),
            SourceConfig(MediaRecorder.AudioSource.MIC, AudioFormat.CHANNEL_IN_MONO, 1)
        )
    }

    /**
     * GSM aramasinda Qualcomm voc_rec/AMR-WB dogal hizi olan 16 kHz once denenir;
     * 44.1 kHz kesirli ornekleme donusumunun audioserver/DSP uzerindeki yukunu azaltir.
     */
    private fun sampleRatesForMode(mode: String): IntArray = when (mode) {
        "gsm" -> intArrayOf(16000, 48000, 44100)
        "voip" -> intArrayOf(16000, 48000, 44100)
        else -> intArrayOf(44100, 48000, 16000)
    }

    @SuppressLint("MissingPermission")
    private fun openProducingRecord(
        configs: List<SourceConfig>,
        sampleRates: IntArray,
        probeBuffer: ShortArray,
        stopFile: File,
        parentPid: Int
    ): OpenedRecord? {
        for (config in configs) {
            if (stopRequested.get() || stopFile.exists()) return null
            if (parentPid > 0 && !File("/proc/$parentPid").exists()) return null

            val source = config.source
            val channelMask = config.channelMask
            val channels = config.channels
            var candidate: AudioRecord? = null
            var chosenRate = DEFAULT_SAMPLE_RATE
            try {
                for (rate in sampleRates) {
                    val minBuf = AudioRecord.getMinBufferSize(rate, channelMask, AUDIO_FORMAT)
                    if (minBuf <= 0) continue
                    val bufSize = minBuf.coerceAtLeast(4096) * 2
                    val attempt = try {
                        AudioRecord(source, rate, channelMask, AUDIO_FORMAT, bufSize)
                    } catch (_: Throwable) {
                        null
                    }
                    if (attempt != null && attempt.state == AudioRecord.STATE_INITIALIZED) {
                        candidate = attempt
                        chosenRate = rate
                        break
                    }
                    runCatching { attempt?.release() }
                }

                if (candidate == null) continue

                candidate.startRecording()
                if (candidate.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    runCatching { candidate.stop() }
                    candidate.release()
                    continue
                }

                val probeBudgetMs = if (source == MediaRecorder.AudioSource.VOICE_CALL) {
                    GSM_PRIMARY_PROBE_MS
                } else {
                    FALLBACK_PROBE_MS
                }
                val deadline = SystemClock.elapsedRealtime() + probeBudgetMs
                var errorCount = 0

                while (SystemClock.elapsedRealtime() < deadline && !stopRequested.get() && !stopFile.exists()) {
                    if (parentPid > 0 && !File("/proc/$parentPid").exists()) {
                        runCatching { candidate.stop() }
                        runCatching { candidate.release() }
                        return null
                    }
                    val read = try {
                        candidate.read(probeBuffer, 0, probeBuffer.size, AudioRecord.READ_NON_BLOCKING)
                    } catch (_: Throwable) {
                        AudioRecord.ERROR_DEAD_OBJECT
                    }
                    if (read > 0) {
                        val aligned = alignToFrame(read, channels)
                        System.out.println("Ses kaynagi dogrulandi: source=$source, kanal=$channels, rate=$chosenRate (ilk okuma=$read)")
                        return OpenedRecord(candidate, chosenRate, channels, probeBuffer.copyOf(aligned), aligned)
                    } else if (read < 0) {
                        errorCount++
                        if (read == AudioRecord.ERROR_DEAD_OBJECT || errorCount >= MAX_CONSECUTIVE_READ_ERRORS) {
                            System.out.println("Kaynak $source (kanal=$channels) okuma hatasi verdi (read=$read), sonraki deneniyor")
                            break
                        }
                    }
                    Thread.sleep(EMPTY_READ_SLEEP_MS)
                }

                System.out.println("Kaynak $source (kanal=$channels) yoklama suresinde veri uretmedi, sonraki deneniyor")
                runCatching { candidate.stop() }
                runCatching { candidate.release() }
            } catch (t: Throwable) {
                System.out.println("Kaynak $source (kanal=$channels) acilamadi: ${t.message}")
                runCatching { candidate?.stop() }
                runCatching { candidate?.release() }
            }
        }
        return null
    }

    private fun startStopWatchdog(source: AudioRecord, stopFile: File, parentPid: Int): Thread {
        val watchdog = Thread({
            try {
                while (!stopRequested.get()) {
                    val parentGone = parentPid > 0 && !File("/proc/$parentPid").exists()
                    if (stopFile.exists() || parentGone) {
                        stopRequested.set(true)
                        try {
                            source.stop()
                        } catch (_: Throwable) {
                        }
                        break
                    }
                    Thread.sleep(STOP_POLL_MS)
                }
            } catch (_: InterruptedException) {
            } catch (_: Throwable) {
            }
        }, "RootAudioRecorderWatchdog")
        watchdog.isDaemon = true
        watchdog.start()
        return watchdog
    }

    private class Finalizer(private val outputFile: File, private val stopFile: File) {
        @Volatile
        var record: AudioRecord? = null

        @Volatile
        var fos: FileOutputStream? = null

        @Volatile
        var sampleRate: Int = DEFAULT_SAMPLE_RATE

        @Volatile
        var channels: Int = 1

        @Volatile
        var headerFailed = false

        private val done = AtomicBoolean(false)

        fun finalizeRecording() {
            if (!done.compareAndSet(false, true)) return
            stopRequested.set(true)
            try {
                fos?.flush()
            } catch (_: Throwable) {
            }
            try {
                fos?.fd?.sync()
            } catch (_: Throwable) {
            }
            try {
                fos?.close()
            } catch (_: Throwable) {
            }
            try {
                record?.stop()
            } catch (_: Throwable) {
            }
            try {
                record?.release()
            } catch (_: Throwable) {
            }
            try {
                updateWavHeader(outputFile, sampleRate, channels)
            } catch (t: Throwable) {
                headerFailed = true
                t.printStackTrace(System.err)
            }
            try {
                if (outputFile.exists()) {
                    Os.chmod(outputFile.absolutePath, WORLD_READ_WRITE)
                }
            } catch (_: Throwable) {
            }
            try {
                if (stopFile.exists()) stopFile.delete()
            } catch (_: Throwable) {
            }
        }
    }
}

private fun updateWavHeader(wavFile: File, sampleRate: Int, channelCount: Int) {
    if (!wavFile.exists() || wavFile.length() < 44) return

    val channels = channelCount.coerceIn(1, 2)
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

    RandomAccessFile(wavFile, "rw").use { raf ->
        raf.seek(0)
        raf.write(header)
    }
}
