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

private const val SAMPLE_RATE = 44100
private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
private const val READ_BUFFER_SAMPLES = 2048
private const val EMPTY_READ_SLEEP_MS = 20L
private const val STOP_POLL_MS = 250L
private const val WORLD_READ_WRITE = 438 // 0666
private const val GSM_PRIMARY_PROBE_MS = 2500L
private const val FALLBACK_PROBE_MS = 1200L
private const val MAX_CONSECUTIVE_READ_ERRORS = 15

/** Stop dosyasi gorulunce ya da SIGTERM alininca dongunun kirilmasi icin ortak bayrak. */
private val stopRequested = AtomicBoolean(false)

/**
 * Root (app_process) altinda calisan, Context gerektirmeyen cagri ve ortam sesi kaydedici.
 * Uygulama UID'si yerine UID 0 ile AudioRecord actigi icin Android 14/15 arka plan
 * mikrofon kisitlarindan (App op 27, setSilenced) ve CAPTURE_AUDIO_OUTPUT izin
 * sinirindan bagimsiz olarak VOICE_CALL / VOICE_COMMUNICATION / MIC kaynaklarini
 * kullanabilir. Bir kaynak gercek veri uretmezse (ornek: VoIP sirasinda VOICE_CALL)
 * UID 0 icinde siradaki kaynaga otomatik gecer.
 *
 * Kullanim: RootAudioRecorder <outputWav> <stopFile> <parentPid> [mode: gsm|voip|ambient] [tag]
 * Cikis kodlari: 0 basarili, 1 kayit hatasi, 2 arguman hatasi, 3 ses kaynagi yok.
 */
object RootAudioRecorder {
    const val FATAL_PREFIX = "FATAL:"

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 3) {
            System.err.println("$FATAL_PREFIX Kullanim: RootAudioRecorder <outputWav> <stopFile> <parentPid> [mode] [tag]")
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

            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AUDIO_FORMAT
            )
            val bufferSizeBytes = if (minBuffer > 0) minBuffer.coerceAtLeast(4096) * 2 else 16384

            val candidateSources = sourcesForMode(mode)
            val sampleBuffer = ShortArray(READ_BUFFER_SAMPLES)
            val byteBuffer = ByteArray(READ_BUFFER_SAMPLES * 2)

            val opened = openProducingRecord(candidateSources, bufferSizeBytes, sampleBuffer, stopFile, parentPid)
            if (opened == null) {
                if (!stopRequested.get() && !stopFile.exists()) {
                    System.err.println("$FATAL_PREFIX Hicbir ses kaynagi veri uretemedi (mode=$mode)")
                    exitCode = 3
                }
            } else {
                val (source, initialSamples, initialCount) = opened
                finalizer.record = source

                val out = FileOutputStream(outputFile)
                finalizer.fos = out
                out.write(ByteArray(44))
                try {
                    Os.chmod(outputFile.absolutePath, WORLD_READ_WRITE)
                } catch (_: Throwable) {
                }

                // Ilk dogrulanmis PCM blogunu hemen diske yaz ve flush et; uygulama sureci >44 bayti aninda gorur.
                if (initialCount > 0) {
                    writeSamples(out, initialSamples, initialCount, byteBuffer)
                    out.flush()
                }

                watchdog = startStopWatchdog(source, stopFile, parentPid)

                var loggedWaiting = false
                var consecutiveErrors = 0

                while (!stopRequested.get()) {
                    if (stopFile.exists()) break
                    if (parentPid > 0 && !File("/proc/$parentPid").exists()) {
                        System.out.println("Ust surec kapandi, kayit sonlandiriliyor")
                        break
                    }

                    val read = try {
                        source.read(sampleBuffer, 0, sampleBuffer.size, AudioRecord.READ_NON_BLOCKING)
                    } catch (t: Throwable) {
                        if (stopRequested.get()) break
                        -1
                    }

                    if (read > 0) {
                        loggedWaiting = false
                        consecutiveErrors = 0
                        writeSamples(out, sampleBuffer, read, byteBuffer)
                    } else if (read < 0) {
                        if (stopRequested.get()) break
                        consecutiveErrors++
                        if (consecutiveErrors >= MAX_CONSECUTIVE_READ_ERRORS) {
                            System.err.println("$FATAL_PREFIX Ses okuma hatasi (read=$read, tekrar=$consecutiveErrors)")
                            break
                        }
                        Thread.sleep(EMPTY_READ_SLEEP_MS)
                    } else {
                        if (!loggedWaiting) {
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

    private fun sourcesForMode(mode: String): IntArray = when (mode) {
        "voip" -> intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_CALL
        )
        "ambient" -> intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.DEFAULT
        )
        else -> intArrayOf(
            MediaRecorder.AudioSource.VOICE_CALL,
            MediaRecorder.AudioSource.VOICE_DOWNLINK,
            MediaRecorder.AudioSource.VOICE_UPLINK,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC
        )
    }

    /**
     * Aday ses kaynaklarini sirayla acar ve kisa bir yoklama penceresinde gercekten PCM ornegi
     * (read > 0) ureten ilk kaynagi dondurur. Boylece VoIP sirasinda VOICE_CALL acilip hic
     * veri uretmezse veya hata donerse ayni UID 0 sureci icinde calisan kaynaga gecilir.
     */
    @SuppressLint("MissingPermission")
    private fun openProducingRecord(
        sources: IntArray,
        bufferSize: Int,
        probeBuffer: ShortArray,
        stopFile: File,
        parentPid: Int
    ): Triple<AudioRecord, ShortArray, Int>? {
        for ((index, source) in sources.withIndex()) {
            if (stopRequested.get() || stopFile.exists()) return null
            if (parentPid > 0 && !File("/proc/$parentPid").exists()) return null

            var candidate: AudioRecord? = null
            try {
                candidate = AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AUDIO_FORMAT,
                    bufferSize
                )
                if (candidate.state != AudioRecord.STATE_INITIALIZED) {
                    candidate.release()
                    continue
                }
                candidate.startRecording()
                if (candidate.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    runCatching { candidate.stop() }
                    candidate.release()
                    continue
                }

                val probeBudgetMs = if (index == 0 && source == MediaRecorder.AudioSource.VOICE_CALL) {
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
                        -1
                    }
                    if (read > 0) {
                        System.out.println("Ses kaynagi dogrulandi: $source (ilk okuma=$read)")
                        return Triple(candidate, probeBuffer.copyOf(read), read)
                    } else if (read < 0) {
                        errorCount++
                        if (errorCount >= 8) {
                            System.out.println("Kaynak $source okuma hatasi verdi (read=$read), sonraki deneniyor")
                            break
                        }
                    }
                    Thread.sleep(EMPTY_READ_SLEEP_MS)
                }

                System.out.println("Kaynak $source yoklama suresinde veri uretmedi, sonraki deneniyor")
                runCatching { candidate.stop() }
                runCatching { candidate.release() }
            } catch (t: Throwable) {
                System.out.println("Kaynak $source acilamadi: ${t.message}")
                runCatching { candidate?.stop() }
                runCatching { candidate?.release() }
            }
        }
        return null
    }

    /**
     * Bloklayan bir read varsa stop dosyasi gorunene kadar bekler ve okumayi serbest birakir.
     */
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

    /**
     * Dosya akisini kapatir ve son WAV basligini yazar. Normal cikis ve SIGTERM
     * (shutdown hook) yollarinda yalnizca bir kez calisir.
     */
    private class Finalizer(private val outputFile: File, private val stopFile: File) {
        @Volatile
        var record: AudioRecord? = null

        @Volatile
        var fos: FileOutputStream? = null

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
                updateWavHeader(outputFile)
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

private fun updateWavHeader(wavFile: File) {
    if (!wavFile.exists() || wavFile.length() < 44) return

    val channels = 1
    val totalAudioLen = wavFile.length() - 44
    val totalDataLen = totalAudioLen + 36
    val byteRate = SAMPLE_RATE * channels * 2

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
    header[24] = (SAMPLE_RATE and 0xff).toByte()
    header[25] = ((SAMPLE_RATE shr 8) and 0xff).toByte()
    header[26] = ((SAMPLE_RATE shr 16) and 0xff).toByte()
    header[27] = ((SAMPLE_RATE shr 24) and 0xff).toByte()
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
