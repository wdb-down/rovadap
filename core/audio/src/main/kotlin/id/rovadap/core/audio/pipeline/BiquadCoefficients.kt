package id.rovadap.core.audio.pipeline

import id.rovadap.core.model.EqBandConfig
import id.rovadap.core.model.EqFilterType
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 64-bit double precision normalized biquad filter coefficients (a0 normalized to 1.0).
 */
data class BiquadCoefficients(
    val b0: Double = 1.0,
    val b1: Double = 0.0,
    val b2: Double = 0.0,
    val a1: Double = 0.0,
    val a2: Double = 0.0
) {
    companion object {
        val UNITY = BiquadCoefficients()

        /**
         * Computes Robert Bristow-Johnson Audio EQ Cookbook biquad coefficients in 64-bit Double.
         */
        fun compute(band: EqBandConfig, sampleRateHz: Int): BiquadCoefficients {
            if (!band.enabled || sampleRateHz <= 0) return UNITY

            val isShelfOrPeak = band.filterType == EqFilterType.PEAKING ||
                band.filterType == EqFilterType.LOW_SHELF ||
                band.filterType == EqFilterType.HIGH_SHELF
            if (isShelfOrPeak && kotlin.math.abs(band.gainDb) < 0.01f) {
                return UNITY
            }

            val fs = sampleRateHz.toDouble()
            val nyquistSafeMax = fs * 0.485
            val f0 = band.frequencyHz.coerceIn(15.0, nyquistSafeMax)
            val q = band.q.toDouble().coerceIn(0.2, 12.0)
            val gainDb = band.gainDb.toDouble().coerceIn(-18.0, 18.0)

            val w0 = 2.0 * PI * f0 / fs
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val alpha = sinW0 / (2.0 * q)
            val a = 10.0.pow(gainDb / 40.0)

            val b0: Double
            val b1: Double
            val b2: Double
            val a0: Double
            val a1: Double
            val a2: Double

            when (band.filterType) {
                EqFilterType.PEAKING -> {
                    b0 = 1.0 + alpha * a
                    b1 = -2.0 * cosW0
                    b2 = 1.0 - alpha * a
                    a0 = 1.0 + alpha / a
                    a1 = -2.0 * cosW0
                    a2 = 1.0 - alpha / a
                }

                EqFilterType.LOW_SHELF -> {
                    val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
                    val aPlus1 = a + 1.0
                    val aMinus1 = a - 1.0
                    b0 = a * (aPlus1 - aMinus1 * cosW0 + twoSqrtAAlpha)
                    b1 = 2.0 * a * (aMinus1 - aPlus1 * cosW0)
                    b2 = a * (aPlus1 - aMinus1 * cosW0 - twoSqrtAAlpha)
                    a0 = aPlus1 + aMinus1 * cosW0 + twoSqrtAAlpha
                    a1 = -2.0 * (aMinus1 + aPlus1 * cosW0)
                    a2 = aPlus1 + aMinus1 * cosW0 - twoSqrtAAlpha
                }

                EqFilterType.HIGH_SHELF -> {
                    val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
                    val aPlus1 = a + 1.0
                    val aMinus1 = a - 1.0
                    b0 = a * (aPlus1 + aMinus1 * cosW0 + twoSqrtAAlpha)
                    b1 = -2.0 * a * (aMinus1 + aPlus1 * cosW0)
                    b2 = a * (aPlus1 + aMinus1 * cosW0 - twoSqrtAAlpha)
                    a0 = aPlus1 - aMinus1 * cosW0 + twoSqrtAAlpha
                    a1 = 2.0 * (aMinus1 - aPlus1 * cosW0)
                    a2 = aPlus1 - aMinus1 * cosW0 - twoSqrtAAlpha
                }

                EqFilterType.LOW_PASS -> {
                    b0 = (1.0 - cosW0) * 0.5
                    b1 = 1.0 - cosW0
                    b2 = (1.0 - cosW0) * 0.5
                    a0 = 1.0 + alpha
                    a1 = -2.0 * cosW0
                    a2 = 1.0 - alpha
                }

                EqFilterType.HIGH_PASS -> {
                    b0 = (1.0 + cosW0) * 0.5
                    b1 = -(1.0 + cosW0)
                    b2 = (1.0 + cosW0) * 0.5
                    a0 = 1.0 + alpha
                    a1 = -2.0 * cosW0
                    a2 = 1.0 - alpha
                }
            }

            if (kotlin.math.abs(a0) < 1e-12) return UNITY
            val invA0 = 1.0 / a0
            return BiquadCoefficients(
                b0 = b0 * invA0,
                b1 = b1 * invA0,
                b2 = b2 * invA0,
                a1 = a1 * invA0,
                a2 = a2 * invA0
            )
        }
    }
}
