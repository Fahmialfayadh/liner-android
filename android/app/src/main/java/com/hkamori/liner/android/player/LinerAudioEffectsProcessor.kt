package com.hkamori.liner.android.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Media3 AudioProcessor implementing a 10-band peaking equalizer (with anti-clipping preamp)
 * and a lightweight Schroeder/Freeverb-style stereo reverb.
 *
 * When EQ is disabled/flat and reverb is disabled, [isActive] returns false so ExoPlayer
 * bypasses processing with zero CPU overhead.
 */
@UnstableApi
class LinerAudioEffectsProcessor : BaseAudioProcessor() {

    companion object {
        val EQ_BANDS_HZ = floatArrayOf(
            32f, 64f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f,
        )
        private const val EQ_Q = 1.4f
        private const val EQ_MIN_DB = -12f
        private const val EQ_MAX_DB = 12f
        private const val MAX_CHANNELS = 8

        // Classic Freeverb-inspired comb & allpass delay lengths at 44.1 kHz
        private val COMB_TUNING_44100 = intArrayOf(1116, 1188, 1277, 1356)
        private val ALLPASS_TUNING_44100 = intArrayOf(556, 441)
        private const val STEREO_SPREAD_44100 = 23
        private const val REVERB_FEEDBACK = 0.82f
        private const val REVERB_DAMP = 0.35f
        private const val ALLPASS_FEEDBACK = 0.5f
    }

    @Volatile private var eqEnabled: Boolean = false
    @Volatile private var eqGainsDb: FloatArray = FloatArray(EQ_BANDS_HZ.size)
    @Volatile private var reverbEnabled: Boolean = false
    @Volatile private var reverbLevel: Float = 0.35f
    @Volatile private var paramsDirty: Boolean = true

    // Biquad coefficients per band (Direct Form II Transposed)
    private val b0 = FloatArray(EQ_BANDS_HZ.size)
    private val b1 = FloatArray(EQ_BANDS_HZ.size)
    private val b2 = FloatArray(EQ_BANDS_HZ.size)
    private val a1 = FloatArray(EQ_BANDS_HZ.size)
    private val a2 = FloatArray(EQ_BANDS_HZ.size)
    private val bandActive = BooleanArray(EQ_BANDS_HZ.size)
    private var preampLinear: Float = 1f
    private var anyEqBandActive: Boolean = false

    // Filter state: [channel * NUM_BANDS + band]
    private var z1 = FloatArray(MAX_CHANNELS * EQ_BANDS_HZ.size)
    private var z2 = FloatArray(MAX_CHANNELS * EQ_BANDS_HZ.size)

    // Reverb state per channel (allocated up to MAX_CHANNELS on configure)
    private var combBuffers: Array<Array<FloatArray>> = emptyArray()
    private var combIndices: Array<IntArray> = emptyArray()
    private var combFilterStore: Array<FloatArray> = emptyArray()
    private var allpassBuffers: Array<Array<FloatArray>> = emptyArray()
    private var allpassIndices: Array<IntArray> = emptyArray()

    private var activeEq: Boolean = false
    private var activeReverb: Boolean = false
    private var wetGain: Float = 0f
    private var dryGain: Float = 1f

    fun updateParams(
        eqEnabled: Boolean,
        eqGains: FloatArray,
        reverbEnabled: Boolean,
        reverbLevel: Float,
    ) {
        val nextGains = FloatArray(EQ_BANDS_HZ.size)
        for (i in EQ_BANDS_HZ.indices) {
            val g = if (i < eqGains.size && eqGains[i].isFinite()) eqGains[i] else 0f
            nextGains[i] = g.coerceIn(EQ_MIN_DB, EQ_MAX_DB)
        }
        this.eqEnabled = eqEnabled
        this.eqGainsDb = nextGains
        this.reverbEnabled = reverbEnabled
        this.reverbLevel = (if (reverbLevel.isFinite()) reverbLevel else 0.35f).coerceIn(0f, 1f)
        this.paramsDirty = true
    }

    override fun isActive(): Boolean {
        if (inputAudioFormat == AudioFormat.NOT_SET) return false
        val hasEq = eqEnabled && eqGainsDb.any { abs(it) >= 0.01f }
        val hasReverb = reverbEnabled && reverbLevel > 0.005f
        return hasEq || hasReverb
    }

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            return AudioFormat.NOT_SET
        }
        if (inputAudioFormat.channelCount <= 0 || inputAudioFormat.channelCount > MAX_CHANNELS) {
            return AudioFormat.NOT_SET
        }
        allocateReverbBuffers(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        paramsDirty = true
        return inputAudioFormat
    }

    override fun onFlush() {
        z1.fill(0f)
        z2.fill(0f)
        clearReverbBuffers()
    }

    override fun onReset() {
        z1.fill(0f)
        z2.fill(0f)
        combBuffers = emptyArray()
        combIndices = emptyArray()
        combFilterStore = emptyArray()
        allpassBuffers = emptyArray()
        allpassIndices = emptyArray()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        if (paramsDirty) {
            recomputeParams(inputAudioFormat.sampleRate)
        }

        val channels = inputAudioFormat.channelCount
        val remaining = inputBuffer.remaining()
        val out = replaceOutputBuffer(remaining)

        if (!activeEq && !activeReverb) {
            out.put(inputBuffer)
            out.flip()
            return
        }

        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) {
            val frames = remaining / (2 * channels)
            for (f in 0 until frames) {
                for (ch in 0 until channels) {
                    val raw = inputBuffer.getShort().toFloat() / 32768f
                    val processed = processSample(ch, raw)
                    val clamped = max(-1f, min(1f, processed))
                    val pcm = (clamped * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                    out.putShort(pcm)
                }
            }
        } else {
            val frames = remaining / (4 * channels)
            for (f in 0 until frames) {
                for (ch in 0 until channels) {
                    val raw = inputBuffer.getFloat()
                    val processed = processSample(ch, raw)
                    out.putFloat(max(-1f, min(1f, processed)))
                }
            }
        }

        out.flip()
    }

    private fun processSample(ch: Int, input: Float): Float {
        var sample = input

        if (activeEq) {
            sample *= preampLinear
            val base = ch * EQ_BANDS_HZ.size
            for (band in EQ_BANDS_HZ.indices) {
                if (!bandActive[band]) continue
                val idx = base + band
                val y = b0[band] * sample + z1[idx]
                z1[idx] = b1[band] * sample - a1[band] * y + z2[idx]
                z2[idx] = b2[band] * sample - a2[band] * y
                sample = y
            }
        }

        if (activeReverb && ch < combBuffers.size) {
            val combs = combBuffers[ch]
            val cIdx = combIndices[ch]
            val cStore = combFilterStore[ch]
            var wet = 0f
            val revIn = sample * 0.25f

            for (i in combs.indices) {
                val buf = combs[i]
                val idx = cIdx[i]
                val out = buf[idx]
                cStore[i] = out * (1f - REVERB_DAMP) + cStore[i] * REVERB_DAMP
                buf[idx] = revIn + cStore[i] * REVERB_FEEDBACK
                cIdx[i] = if (idx + 1 >= buf.size) 0 else idx + 1
                wet += out
            }

            val allpasses = allpassBuffers[ch]
            val aIdx = allpassIndices[ch]
            for (i in allpasses.indices) {
                val buf = allpasses[i]
                val idx = aIdx[i]
                val bufOut = buf[idx]
                val newOut = -wet + bufOut
                buf[idx] = wet + bufOut * ALLPASS_FEEDBACK
                aIdx[i] = if (idx + 1 >= buf.size) 0 else idx + 1
                wet = newOut
            }

            sample = sample * dryGain + wet * wetGain
        }

        return if (abs(sample) > 0.92f) tanh(sample) else sample
    }

    private fun recomputeParams(sampleRate: Int) {
        paramsDirty = false
        val sr = max(8000, sampleRate).toFloat()
        val gains = eqGainsDb

        var maxPositive = 0f
        var anyBand = false
        for (i in EQ_BANDS_HZ.indices) {
            val gainDb = gains[i]
            val freq = EQ_BANDS_HZ[i]
            if (!eqEnabled || abs(gainDb) < 0.01f || freq >= sr * 0.45f) {
                bandActive[i] = false
                continue
            }
            bandActive[i] = true
            anyBand = true
            if (gainDb > maxPositive) maxPositive = gainDb

            val a = 10.0.pow((gainDb / 40.0)).toFloat()
            val omega = (2.0 * PI * freq / sr).toFloat()
            val sn = sin(omega)
            val cs = cos(omega)
            val alpha = sn / (2f * EQ_Q)

            val b0Raw = 1f + alpha * a
            val b1Raw = -2f * cs
            val b2Raw = 1f - alpha * a
            val a0Raw = 1f + alpha / a
            val a1Raw = -2f * cs
            val a2Raw = 1f - alpha / a

            b0[i] = b0Raw / a0Raw
            b1[i] = b1Raw / a0Raw
            b2[i] = b2Raw / a0Raw
            a1[i] = a1Raw / a0Raw
            a2[i] = a2Raw / a0Raw
        }

        anyEqBandActive = anyBand
        activeEq = eqEnabled && anyBand
        preampLinear = if (activeEq && maxPositive > 0f) {
            10.0.pow((-maxPositive / 20.0)).toFloat()
        } else {
            1f
        }

        val lvl = reverbLevel
        activeReverb = reverbEnabled && lvl > 0.005f
        wetGain = lvl * 0.42f
        dryGain = 1f - lvl * 0.15f
    }

    private fun allocateReverbBuffers(sampleRate: Int, channels: Int) {
        val scale = max(8000, sampleRate) / 44100f
        combBuffers = Array(channels) { ch ->
            val spread = if (ch % 2 == 1) (STEREO_SPREAD_44100 * scale).roundToInt() else 0
            Array(COMB_TUNING_44100.size) { i ->
                val len = max(16, (COMB_TUNING_44100[i] * scale).roundToInt() + spread)
                FloatArray(len)
            }
        }
        combIndices = Array(channels) { IntArray(COMB_TUNING_44100.size) }
        combFilterStore = Array(channels) { FloatArray(COMB_TUNING_44100.size) }

        allpassBuffers = Array(channels) { ch ->
            val spread = if (ch % 2 == 1) (STEREO_SPREAD_44100 * scale).roundToInt() else 0
            Array(ALLPASS_TUNING_44100.size) { i ->
                val len = max(16, (ALLPASS_TUNING_44100[i] * scale).roundToInt() + spread)
                FloatArray(len)
            }
        }
        allpassIndices = Array(channels) { IntArray(ALLPASS_TUNING_44100.size) }
    }

    private fun clearReverbBuffers() {
        for (ch in combBuffers.indices) {
            for (buf in combBuffers[ch]) buf.fill(0f)
            combIndices[ch].fill(0)
            combFilterStore[ch].fill(0f)
        }
        for (ch in allpassBuffers.indices) {
            for (buf in allpassBuffers[ch]) buf.fill(0f)
            allpassIndices[ch].fill(0)
        }
    }
}
