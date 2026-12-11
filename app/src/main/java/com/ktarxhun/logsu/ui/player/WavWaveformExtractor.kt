package com.ktarxhun.logsu.ui.player

import android.util.Log
import com.ktarxhun.logsu.util.GalleryExporter
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs

/**
 * Bir PCM16 WAV dosyasindan kanal basina normalize (0f..1f) genlik zarfi (dalga formu) cikarir.
 * Stereo kayitlarda sol (Sen) ve sag (Karsi Taraf) kanallari ayri ayri; mono kayitlarda tek zarf.
 * Oynaticida iki ayri dalga kutusu cizmek ve mono eski kayitlarda tek kutu gostermek icin kullanilir.
 */
object WavWaveformExtractor {

    private const val TAG = "WavWaveformExtractor"
    private const val READ_BUFFER_BYTES = 64 * 1024

    data class Waveform(
        val channels: Int,
        /** Sol (Sen) kanal zarfi, 0f..1f, boyut = bucketCount. */
        val left: FloatArray,
        /** Sag (Karsi Taraf) kanal zarfi; mono kayitta null. */
        val right: FloatArray?,
        /**
         * Stereo (2 kanal) olmasina ragmen iki kanal orneklerinin birebir ayni olmasi (dual-mono).
         * Bazi cihazlarda ( or. Qualcomm HAL) VOICE_CALL stereo acilir ama iki kanala ayni karisik
         * ses verilir; taraflar ayrismaz. Bu durumda oynatici yaniltici "Sen/Karsi Taraf" ayrimi
         * yerine tek ses kutusu gosterir. Mono kayitta anlamsizdir (daima false).
         */
        val channelsIdentical: Boolean = false
    )

    /**
     * WAV dosyasini okuyup her kanal icin [bucketCount] adet tepe (peak) degeri uretir.
     * IO thread'inde cagrilmalidir. Basarisizsa null doner.
     */
    fun extract(file: File, bucketCount: Int = 180): Waveform? {
        val info = GalleryExporter.readWavInfo(file) ?: return null
        if (info.bitsPerSample != 16 || info.dataSize <= 0L) return null

        val channels = info.channels.coerceIn(1, 2)
        val bytesPerFrame = channels * 2
        val totalFrames = (info.dataSize / bytesPerFrame).coerceAtLeast(1L)
        val buckets = bucketCount.coerceIn(16, 1024)
        val framesPerBucket = (totalFrames.toDouble() / buckets).coerceAtLeast(1.0)

        val left = FloatArray(buckets)
        val right = if (channels == 2) FloatArray(buckets) else null
        // Stereo basla true; iki kanal arasinda tek bir fark gorulurse false'a duser (dual-mono tespiti).
        var channelsIdentical = channels == 2

        return try {
            FileInputStream(file).use { fis ->
                skipFully(fis, info.dataOffset)
                val buffer = ByteArray(READ_BUFFER_BYTES - (READ_BUFFER_BYTES % bytesPerFrame))
                var frameIndex = 0L
                var peakL = 0
                var peakR = 0
                var currentBucket = 0
                var framesInBucket = 0.0

                while (true) {
                    val read = fis.read(buffer)
                    if (read < bytesPerFrame) break
                    val frames = read / bytesPerFrame
                    for (f in 0 until frames) {
                        val base = f * bytesPerFrame
                        val l = ((buffer[base].toInt() and 0xFF) or (buffer[base + 1].toInt() shl 8))
                        val absL = abs(l)
                        if (absL > peakL) peakL = absL
                        if (channels == 2) {
                            val r = ((buffer[base + 2].toInt() and 0xFF) or (buffer[base + 3].toInt() shl 8))
                            val absR = abs(r)
                            if (absR > peakR) peakR = absR
                            if (channelsIdentical && l != r) channelsIdentical = false
                        }

                        frameIndex++
                        framesInBucket++
                        if (framesInBucket >= framesPerBucket && currentBucket < buckets) {
                            left[currentBucket] = (peakL / 32768f).coerceIn(0f, 1f)
                            right?.set(currentBucket, (peakR / 32768f).coerceIn(0f, 1f))
                            currentBucket++
                            peakL = 0
                            peakR = 0
                            framesInBucket -= framesPerBucket
                        }
                    }
                }
                // Son kismi (artik) son kovaya yaz.
                if (currentBucket < buckets) {
                    left[currentBucket] = (peakL / 32768f).coerceIn(0f, 1f)
                    right?.set(currentBucket, (peakR / 32768f).coerceIn(0f, 1f))
                }
            }
            Waveform(channels, left, right, channelsIdentical)
        } catch (e: Exception) {
            Log.e(TAG, "Dalga formu cikarilamadi", e)
            null
        }
    }

    private fun skipFully(fis: FileInputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        while (remaining > 0L) {
            val skipped = fis.skip(remaining)
            if (skipped <= 0L) {
                if (fis.read() < 0) break
                remaining--
            } else {
                remaining -= skipped
            }
        }
    }
}
