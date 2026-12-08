package com.ktarxhun.logsu.root

import com.ktarxhun.logsu.util.GalleryExporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioCaptureControllerTest {

    @Test
    fun ensureValidRootWavHeaderPreservesExisting16kHzHeader() {
        val file = File.createTempFile("logsu-root-16k", ".wav")
        try {
            val payloadBytes = 32000
            val sampleRate = 16000
            val byteRate = sampleRate * 2
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(36 + payloadBytes)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1)
                putShort(1)
                putInt(sampleRate)
                putInt(byteRate)
                putShort(2)
                putShort(16)
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(payloadBytes)
            }.array()
            FileOutputStream(file).use { out ->
                out.write(header)
                out.write(ByteArray(payloadBytes))
            }

            AudioCaptureController().ensureValidRootWavHeader(file)

            val info = GalleryExporter.readWavInfo(file)
            assertNotNull(info)
            assertEquals(16000, info!!.sampleRate)
            assertEquals(1, info.channels)
            assertEquals(payloadBytes.toLong(), info.dataSize)
        } finally {
            file.delete()
        }
    }

    @Test
    fun ensureValidRootWavHeaderRepairsZeroPlaceholderHeader() {
        val file = File.createTempFile("logsu-root-zero", ".wav")
        try {
            val payloadBytes = 16000
            FileOutputStream(file).use { out ->
                out.write(ByteArray(44))
                out.write(ByteArray(payloadBytes))
            }

            AudioCaptureController().ensureValidRootWavHeader(file, fallbackSampleRate = 16000)

            val info = GalleryExporter.readWavInfo(file)
            assertNotNull(info)
            assertEquals(16000, info!!.sampleRate)
            assertEquals(1, info.channels)
            assertEquals(payloadBytes.toLong(), info.dataSize)
        } finally {
            file.delete()
        }
    }
}
