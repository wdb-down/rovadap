package id.rovadap.core.audio.pipeline

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import id.rovadap.core.model.DspConfig
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.round
import kotlin.math.tanh

/**
 * Shared zero-allocation 32-bit IEEE float DSP kernel used by both local Media3 playback
 * (AudiophileFloatAudioProcessor) and the PC USB Audio Receiver engine.
 *
 * Processing order when not bypassed:
 *   Input float -> Pre-Amp (+ optional ReplayGain) -> 10-Band TDF-II EQ
 *   -> Crossfeed -> Stereo Balance -> Soft Limiter (-0.5 dBFS)
 */
@OptIn(UnstableApi::class)
class FloatDspKernel(
    private val useReplayGain: Boolean = true
) {
    private val snapshotVersion = AtomicLong(1L)
    private val pendingSnapshot = AtomicReference<DspParameterSnapshot?>(null)

    @Volatile
    private var currentConfig: DspConfig = DspConfig()

    @Volatile
    private var currentTrackReplayGainDb: Float? = null

    @Volatile
    private var currentTrackPeak: Float? = null

    @Volatile
    private var configuredSampleRateHz: Int = 44100

    private val z1 = DoubleArray(MAX_BANDS * MAX_CHANNELS)
    private val z2 = DoubleArray(MAX_BANDS * MAX_CHANNELS)

    private val curB0 = DoubleArray(MAX_BANDS) { 1.0 }
    private val curB1 = DoubleArray(MAX_BANDS)
    private val curB2 = DoubleArray(MAX_BANDS)
    private val curA1 = DoubleArray(MAX_BANDS)
    private val curA2 = DoubleArray(MAX_BANDS)

    private val stepB0 = DoubleArray(MAX_BANDS)
    private val stepB1 = DoubleArray(MAX_BANDS)
    private val stepB2 = DoubleArray(MAX_BANDS)
    private val stepA1 = DoubleArray(MAX_BANDS)
    private val stepA2 = DoubleArray(MAX_BANDS)
    private val activeBands = BooleanArray(MAX_BANDS)

    private var curPreampLinear: Float = 1.0f
    private var curLeftBalance: Float = 1.0f
    private var curRightBalance: Float = 1.0f
    private var curCrossfeedAmount: Float = 0.0f

    private var stepPreampLinear: Float = 0.0f
    private var stepLeftBalance: Float = 0.0f
    private var stepRightBalance: Float = 0.0f
    private var stepCrossfeedAmount: Float = 0.0f

    private var curLimiterEnabled: Boolean = true
    private var curCrossfeedEnabled: Boolean = false

    @Volatile
    var isBypassed: Boolean = false
        private set

    private var anyBandActive: Boolean = false
    private var appliedVersion: Long = 0L
    private var rampSamplesRemaining: Int = 0
    private var rampTotalSamples: Int = 256

    private var crossfeedLpCoeff: Double = 0.90
    private var crossfeedLpL: Double = 0.0
    private var crossfeedLpR: Double = 0.0

    // Allocation-free xorshift32 PRNG for TPDF dithering
    private var ditherSeed: Int = 0x13579BDF

    fun updateDspConfig(config: DspConfig) {
        currentConfig = config
        publishSnapshot()
    }

    fun updateTrackReplayGain(trackGainDb: Float?, trackPeak: Float?) {
        if (!useReplayGain) return
        currentTrackReplayGainDb = trackGainDb
        currentTrackPeak = trackPeak
        publishSnapshot()
    }

    private fun publishSnapshot() {
        val sr = configuredSampleRateHz.takeIf { it > 0 } ?: 44100
        val version = snapshotVersion.incrementAndGet()
        val snap = DspParameterSnapshot.fromConfig(
            version = version,
            config = currentConfig,
            sampleRateHz = sr,
            trackReplayGainDb = if (useReplayGain) currentTrackReplayGainDb else null,
            trackPeak = if (useReplayGain) currentTrackPeak else null
        )
        pendingSnapshot.set(snap)
    }

    fun configure(sampleRateHz: Int, channelCount: Int) {
        require(channelCount in 1..MAX_CHANNELS) {
            "Unsupported channel count: $channelCount"
        }
        val sampleRateChanged = configuredSampleRateHz != sampleRateHz
        configuredSampleRateHz = sampleRateHz
        rampTotalSamples = (configuredSampleRateHz / 200).coerceIn(64, 1024)

        if (sampleRateChanged) {
            clearFilterStates()
        }

        val snap = DspParameterSnapshot.fromConfig(
            version = snapshotVersion.incrementAndGet(),
            config = currentConfig,
            sampleRateHz = configuredSampleRateHz,
            trackReplayGainDb = if (useReplayGain) currentTrackReplayGainDb else null,
            trackPeak = if (useReplayGain) currentTrackPeak else null
        )
        pendingSnapshot.set(snap)
        snapImmediatelyToSnapshot(snap)
    }

    fun onFlush() {
        clearFilterStates()
        pendingSnapshot.get()?.let { snapImmediatelyToSnapshot(it) }
    }

    fun onReset() {
        clearFilterStates()
        appliedVersion = 0L
    }

    private fun clearFilterStates() {
        z1.fill(0.0)
        z2.fill(0.0)
        crossfeedLpL = 0.0
        crossfeedLpR = 0.0
    }

    fun pollPendingSnapshot() {
        val latestSnap = pendingSnapshot.get()
        if (latestSnap != null && latestSnap.version != appliedVersion) {
            if (latestSnap.bypass) {
                snapImmediatelyToSnapshot(latestSnap)
            } else {
                beginSmoothRampTo(latestSnap)
            }
        }
    }

    /**
     * Processes one frame of interleaved floats stored at [frameSamples[0 until channels]] in-place.
     * Call [pollPendingSnapshot] once at the start of each audio buffer before looping frames.
     */
    fun processFrameInPlace(frameSamples: FloatArray, channels: Int) {
        if (isBypassed) return
        processFrameInternal(frameSamples, 0, channels)
    }

    /**
     * Processes an entire interleaved float buffer [samples] of [frameCount] frames in-place,
     * with zero heap allocations.
     */
    fun processInterleavedFloatInPlace(samples: FloatArray, frameCount: Int, channels: Int) {
        pollPendingSnapshot()
        if (isBypassed || frameCount <= 0 || channels <= 0) return
        var offset = 0
        for (frame in 0 until frameCount) {
            processFrameInternal(samples, offset, channels)
            offset += channels
        }
    }

    private fun processFrameInternal(samples: FloatArray, offset: Int, channels: Int) {
        if (rampSamplesRemaining > 0) {
            advanceRampStep()
        }

        // 1. Pre-Amp (+ ReplayGain when enabled)
        val preamp = curPreampLinear
        for (ch in 0 until channels) {
            samples[offset + ch] *= preamp
        }

        // 2. 10-Band Parametric EQ (Biquad IIR Transposed Direct Form II)
        if (anyBandActive) {
            for (ch in 0 until channels) {
                var sample = samples[offset + ch].toDouble()
                val chBase = ch * MAX_BANDS
                for (b in 0 until MAX_BANDS) {
                    if (!activeBands[b]) continue
                    val stateIdx = chBase + b
                    val y = curB0[b] * sample + z1[stateIdx]
                    z1[stateIdx] = curB1[b] * sample - curA1[b] * y + z2[stateIdx]
                    z2[stateIdx] = curB2[b] * sample - curA2[b] * y
                    sample = y
                }
                samples[offset + ch] = sample.toFloat()
            }
        }

        // 3. Crossfeed (BS2B-style low-pass cross-channel, stereo only)
        if (curCrossfeedEnabled && channels == 2 && curCrossfeedAmount > 0.001f) {
            val l = samples[offset].toDouble()
            val r = samples[offset + 1].toDouble()
            val oneMinusCoeff = 1.0 - crossfeedLpCoeff
            crossfeedLpL = crossfeedLpCoeff * crossfeedLpL + oneMinusCoeff * l
            crossfeedLpR = crossfeedLpCoeff * crossfeedLpR + oneMinusCoeff * r

            val cf = curCrossfeedAmount.toDouble()
            val direct = 1.0 - 0.35 * cf
            samples[offset] = (l * direct + crossfeedLpR * cf * 0.70).toFloat()
            samples[offset + 1] = (r * direct + crossfeedLpL * cf * 0.70).toFloat()
        }

        // 4. Stereo Balance (L/R attenuation)
        if (channels >= 2 && (curLeftBalance != 1.0f || curRightBalance != 1.0f)) {
            samples[offset] *= curLeftBalance
            samples[offset + 1] *= curRightBalance
        }

        // 5. Soft Limiter (tanh soft-knee above -0.5 dBFS)
        if (curLimiterEnabled) {
            for (ch in 0 until channels) {
                samples[offset + ch] = softLimit(samples[offset + ch])
            }
        }
    }

    fun writePcm24TpdfLittleEndian(outBuffer: ByteBuffer, sample: Float) {
        val safeSample = if (sample.isFinite()) sample.toDouble() else 0.0
        val r1 = nextUniformUnit().toDouble()
        val r2 = nextUniformUnit().toDouble()
        val dither = r1 - r2
        val scaled = safeSample * 8388607.0 + dither
        val clamped = scaled.coerceIn(-8388608.0, 8388607.0)
        val int24 = round(clamped).toInt().coerceIn(-8388608, 8388607)
        outBuffer.put((int24 and 0xFF).toByte())
        outBuffer.put(((int24 ushr 8) and 0xFF).toByte())
        outBuffer.put(((int24 ushr 16) and 0xFF).toByte())
    }

    fun floatToPcm16Tpdf(sample: Float): Short {
        val safeSample = if (sample.isFinite()) sample else 0.0f
        val r1 = nextUniformUnit()
        val r2 = nextUniformUnit()
        val dither = r1 - r2
        val scaled = safeSample * 32767.0f + dither
        val clamped = scaled.coerceIn(-32768.0f, 32767.0f)
        return round(clamped).toInt().toShort()
    }

    private fun softLimit(x: Float): Float {
        val ax = abs(x)
        if (ax <= LIMITER_THRESHOLD) return x
        val excess = (ax - LIMITER_THRESHOLD) / LIMITER_HEADROOM
        val limited = LIMITER_THRESHOLD + LIMITER_HEADROOM * tanh(excess.toDouble()).toFloat()
        return if (x >= 0.0f) limited else -limited
    }

    private fun nextUniformUnit(): Float {
        var x = ditherSeed
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        ditherSeed = x
        return (x ushr 8) * (1.0f / 16777216.0f)
    }

    private fun beginSmoothRampTo(snap: DspParameterSnapshot) {
        appliedVersion = snap.version
        curLimiterEnabled = snap.limiterEnabled
        curCrossfeedEnabled = snap.crossfeedEnabled
        isBypassed = snap.bypass
        crossfeedLpCoeff = exp(-2.0 * PI * snap.crossfeedCutoffHz / configuredSampleRateHz.coerceAtLeast(8000))

        val n = rampTotalSamples
        val invN = 1.0 / n.toDouble()
        val invNf = 1.0f / n.toFloat()

        stepPreampLinear = (snap.preampLinear - curPreampLinear) * invNf
        stepLeftBalance = (snap.leftBalanceGain - curLeftBalance) * invNf
        stepRightBalance = (snap.rightBalanceGain - curRightBalance) * invNf
        stepCrossfeedAmount = (snap.crossfeedAmount - curCrossfeedAmount) * invNf

        var hasActiveBand = false
        for (b in 0 until MAX_BANDS) {
            val active = snap.bandEnabled[b] ||
                (curB0[b] != 1.0 || curB1[b] != 0.0 || curB2[b] != 0.0 || curA1[b] != 0.0 || curA2[b] != 0.0)
            activeBands[b] = active
            if (active) hasActiveBand = true
            stepB0[b] = (snap.b0[b] - curB0[b]) * invN
            stepB1[b] = (snap.b1[b] - curB1[b]) * invN
            stepB2[b] = (snap.b2[b] - curB2[b]) * invN
            stepA1[b] = (snap.a1[b] - curA1[b]) * invN
            stepA2[b] = (snap.a2[b] - curA2[b]) * invN
        }
        anyBandActive = hasActiveBand
        rampSamplesRemaining = n
    }

    private fun advanceRampStep() {
        curPreampLinear += stepPreampLinear
        curLeftBalance += stepLeftBalance
        curRightBalance += stepRightBalance
        curCrossfeedAmount += stepCrossfeedAmount

        if (anyBandActive) {
            for (b in 0 until MAX_BANDS) {
                if (!activeBands[b]) continue
                curB0[b] += stepB0[b]
                curB1[b] += stepB1[b]
                curB2[b] += stepB2[b]
                curA1[b] += stepA1[b]
                curA2[b] += stepA2[b]
            }
        }

        rampSamplesRemaining--
        if (rampSamplesRemaining == 0) {
            pendingSnapshot.get()?.let { snap ->
                if (snap.version == appliedVersion) {
                    curPreampLinear = snap.preampLinear
                    curLeftBalance = snap.leftBalanceGain
                    curRightBalance = snap.rightBalanceGain
                    curCrossfeedAmount = snap.crossfeedAmount
                    var hasActive = false
                    for (b in 0 until MAX_BANDS) {
                        activeBands[b] = snap.bandEnabled[b]
                        if (snap.bandEnabled[b]) hasActive = true
                        curB0[b] = snap.b0[b]
                        curB1[b] = snap.b1[b]
                        curB2[b] = snap.b2[b]
                        curA1[b] = snap.a1[b]
                        curA2[b] = snap.a2[b]
                    }
                    anyBandActive = hasActive
                }
            }
        }
    }

    private fun snapImmediatelyToSnapshot(snap: DspParameterSnapshot) {
        appliedVersion = snap.version
        rampSamplesRemaining = 0
        curPreampLinear = snap.preampLinear
        curLeftBalance = snap.leftBalanceGain
        curRightBalance = snap.rightBalanceGain
        curCrossfeedAmount = snap.crossfeedAmount
        curLimiterEnabled = snap.limiterEnabled
        curCrossfeedEnabled = snap.crossfeedEnabled
        isBypassed = snap.bypass
        crossfeedLpCoeff = exp(-2.0 * PI * snap.crossfeedCutoffHz / configuredSampleRateHz.coerceAtLeast(8000))

        var hasActive = false
        for (b in 0 until MAX_BANDS) {
            activeBands[b] = snap.bandEnabled[b]
            if (snap.bandEnabled[b]) hasActive = true
            curB0[b] = snap.b0[b]
            curB1[b] = snap.b1[b]
            curB2[b] = snap.b2[b]
            curA1[b] = snap.a1[b]
            curA2[b] = snap.a2[b]
        }
        anyBandActive = hasActive
    }

    companion object {
        const val MAX_BANDS = DspParameterSnapshot.MAX_BANDS
        const val MAX_CHANNELS = 8
        private const val LIMITER_THRESHOLD = 0.94406f // -0.5 dBFS
        private const val LIMITER_CEILING = 0.9990f
        private const val LIMITER_HEADROOM = LIMITER_CEILING - LIMITER_THRESHOLD
    }
}
