package com.ktarxhun.logsu.ui.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * Stereo PCM16 akışında Sol (Sen / Mikrofon) ve Sağ (Karşı Taraf / Dahili Ses) kanallarını
 * bağımsız olarak açıp kapatabilen ve kanal başına ses seviyesi (gain) uygulayan AudioProcessor.
 * Yalnızca tek bir kanal seçiliyse o kanalı hem sol hem sağ çıkışa vererek mono hoparlörde ve
 * kulaklıkta tam ses sağlar. Mono eski kayıtlarda tek kanal sol (Sen) kabul edilir.
 *
 * `leftGain` / `rightGain` arayüzden gelen 0f..1.5f aralığında kanal sesidir (varsayılan 1.0).
 * Geriye dönük `boostEnabled` (eski %150 artırma) gain ile çarpımsal olarak katmanlanır; bu sayede
 * mevcut birim testleri (varsayılan gain 1.0 ile) aynen korunur.
 */
@OptIn(UnstableApi::class)
class StereoChannelControlAudioProcessor : BaseAudioProcessor() {

    @Volatile
    var leftEnabled: Boolean = true

    @Volatile
    var rightEnabled: Boolean = true

    @Volatile
    var boostEnabled: Boolean = false

    /** Sol (Sen) kanal sesi: 0f (sessiz) .. 1.5f (artirilmis). */
    @Volatile
    var leftGain: Float = 1.0f

    /** Sag (Karsi Taraf) kanal sesi: 0f (sessiz) .. 1.5f (artirilmis). */
    @Volatile
    var rightGain: Float = 1.0f

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT ||
            (inputAudioFormat.channelCount != 1 && inputAudioFormat.channelCount != 2)
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val channels = inputAudioFormat.channelCount
        val boostGain = if (boostEnabled) 1.5f else 1.0f
        val effL = boostGain * leftGain.coerceIn(0f, 1.5f)
        val effR = boostGain * rightGain.coerceIn(0f, 1.5f)
        val lOn = leftEnabled
        val rOn = rightEnabled

        val outBuffer = replaceOutputBuffer(remaining)

        if (channels == 1) {
            while (inputBuffer.remaining() >= 2) {
                val raw = inputBuffer.short
                if (!lOn) {
                    outBuffer.putShort(0.toShort())
                } else {
                    val sample = raw.toFloat() * effL
                    outBuffer.putShort(sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
                }
            }
        } else {
            while (inputBuffer.remaining() >= 4) {
                val rawL = inputBuffer.short.toFloat()
                val rawR = inputBuffer.short.toFloat()

                val outL: Float
                val outR: Float
                when {
                    lOn && rOn -> {
                        outL = rawL * effL
                        outR = rawR * effR
                    }
                    lOn && !rOn -> {
                        val s = rawL * effL
                        outL = s
                        outR = s
                    }
                    !lOn && rOn -> {
                        val s = rawR * effR
                        outL = s
                        outR = s
                    }
                    else -> {
                        outL = 0f
                        outR = 0f
                    }
                }

                outBuffer.putShort(outL.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
                outBuffer.putShort(outR.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
            }
        }

        outBuffer.flip()
    }
}
