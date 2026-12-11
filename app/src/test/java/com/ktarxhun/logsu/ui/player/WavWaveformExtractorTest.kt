package com.ktarxhun.logsu.ui.player

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [WavWaveformExtractor] dalga formu cikarimi ve dual-mono tespiti testleri.
 * Dual-mono = stereo (2 kanal) olmasina ragmen iki kanalin birebir ayni olmasi; bu durumda
 * oynatici yaniltici "Sen/Karsi Taraf" ayrimi yerine tek ses kutusu gosterir.
 */
class WavWaveformExtractorTest {

    /** 16-bit PCM WAV yazar. [samples] mono'da tek ornek/cerceve, stereo'da L,R serpistirilmis. */
    private fun writeWav(channels: Int, samples: IntArray): File {
        val file = File.createTempFile("logsu-wf-test", ".wav")
        val sampleRate = 16000
        val payloadBytes = samples.size * 2
        val byteRate = sampleRate * channels * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + payloadBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort((channels * 2).toShort())
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(payloadBytes)
        }.array()
        val body = ByteBuffer.allocate(payloadBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) body.putShort(s.toShort())
        FileOutputStream(file).use { out ->
            out.write(header)
            out.write(body.array())
        }
        return file
    }

    @Test
    fun detectsDualMonoWhenStereoChannelsAreIdentical() {
        val frames = 800
        val samples = IntArray(frames * 2)
        for (f in 0 until frames) {
            val v = ((f % 200) - 100) * 100
            samples[f * 2] = v      // L
            samples[f * 2 + 1] = v  // R birebir ayni
        }
        val wav = writeWav(channels = 2, samples = samples)
        try {
            val wf = WavWaveformExtractor.extract(wav)
            assertNotNull(wf)
            assertEquals(2, wf!!.channels)
            assertNotNull(wf.right)
            assertTrue("Birebir ayni iki kanal dual-mono sayilmali", wf.channelsIdentical)
        } finally {
            wav.delete()
        }
    }

    @Test
    fun detectsRealStereoWhenChannelsDiffer() {
        val frames = 800
        val samples = IntArray(frames * 2)
        for (f in 0 until frames) {
            val v = ((f % 200) - 100) * 100
            samples[f * 2] = v           // L
            samples[f * 2 + 1] = -v + 1  // R farkli (hicbir cercevede L ile esit degil)
        }
        val wav = writeWav(channels = 2, samples = samples)
        try {
            val wf = WavWaveformExtractor.extract(wav)
            assertNotNull(wf)
            assertEquals(2, wf!!.channels)
            assertNotNull(wf.right)
            assertFalse("Farkli kanallar dual-mono sayilmamali", wf.channelsIdentical)
        } finally {
            wav.delete()
        }
    }

    @Test
    fun monoRecordingIsNeverDualMono() {
        val samples = IntArray(800) { f -> ((f % 200) - 100) * 100 }
        val wav = writeWav(channels = 1, samples = samples)
        try {
            val wf = WavWaveformExtractor.extract(wav)
            assertNotNull(wf)
            assertEquals(1, wf!!.channels)
            assertNull(wf.right)
            assertFalse(wf.channelsIdentical)
        } finally {
            wav.delete()
        }
    }
}
