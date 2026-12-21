package id.rovadap.core.audio.pipeline

import id.rovadap.core.model.CrossfeedLevel
import id.rovadap.core.model.DspConfig
import kotlin.math.pow

/**
 * Lock-free immutable DSP snapshot published from UI/control thread and consumed
 * without allocations in the audio processing thread.
 */
class DspParameterSnapshot(
    val version: Long,
    val sampleRateHz: Int,
    val bypass: Boolean,
    val limiterEnabled: Boolean,
    val preampLinear: Float,
    val crossfeedEnabled: Boolean,
    val crossfeedAmount: Float,
    val crossfeedCutoffHz: Double,
    val leftBalanceGain: Float,
    val rightBalanceGain: Float,
    val bandEnabled: BooleanArray,
    val b0: DoubleArray,
    val b1: DoubleArray,
    val b2: DoubleArray,
    val a1: DoubleArray,
    val a2: DoubleArray
) {
    companion object {
        const val MAX_BANDS = 10

        fun fromConfig(
            version: Long,
            config: DspConfig,
            sampleRateHz: Int,
            trackReplayGainDb: Float? = null,
            trackPeak: Float? = null
        ): DspParameterSnapshot {
            val effPreampDb = config.effectivePreampDb(trackReplayGainDb, trackPeak)
            val preampLinear = if (config.bypass) 1.0f else 10.0.pow(effPreampDb / 20.0).toFloat()

            // Stereo balance: attenuate opposite side smoothly without boosting above 0 dB
            val bal = if (config.bypass) 0.0f else config.stereoBalance.coerceIn(-1.0f, 1.0f)
            val leftBal = if (bal > 0.0f) 1.0f - bal else 1.0f
            val rightBal = if (bal < 0.0f) 1.0f + bal else 1.0f

            val bandEnabled = BooleanArray(MAX_BANDS)
            val b0 = DoubleArray(MAX_BANDS) { 1.0 }
            val b1 = DoubleArray(MAX_BANDS)
            val b2 = DoubleArray(MAX_BANDS)
            val a1 = DoubleArray(MAX_BANDS)
            val a2 = DoubleArray(MAX_BANDS)

            if (!config.bypass) {
                for (i in 0 until minOf(MAX_BANDS, config.bands.size)) {
                    val band = config.bands[i]
                    val coeffs = BiquadCoefficients.compute(band, sampleRateHz)
                    val isUnity = coeffs.b0 == 1.0 && coeffs.b1 == 0.0 && coeffs.b2 == 0.0 &&
                        coeffs.a1 == 0.0 && coeffs.a2 == 0.0
                    bandEnabled[i] = !isUnity
                    b0[i] = coeffs.b0
                    b1[i] = coeffs.b1
                    b2[i] = coeffs.b2
                    a1[i] = coeffs.a1
                    a2[i] = coeffs.a2
                }
            }

            val cfLevel = if (config.bypass) CrossfeedLevel.OFF else config.crossfeedLevel

            return DspParameterSnapshot(
                version = version,
                sampleRateHz = sampleRateHz,
                bypass = config.bypass,
                limiterEnabled = !config.bypass && config.limiterEnabled,
                preampLinear = preampLinear,
                crossfeedEnabled = cfLevel != CrossfeedLevel.OFF,
                crossfeedAmount = cfLevel.amount,
                crossfeedCutoffHz = cfLevel.cutoffHz,
                leftBalanceGain = leftBal,
                rightBalanceGain = rightBal,
                bandEnabled = bandEnabled,
                b0 = b0,
                b1 = b1,
                b2 = b2,
                a1 = a1,
                a2 = a2
            )
        }
    }
}
