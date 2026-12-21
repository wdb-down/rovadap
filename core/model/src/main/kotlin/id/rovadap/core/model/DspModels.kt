package id.rovadap.core.model

enum class EqFilterType(val label: String) {
    PEAKING("Peaking"),
    LOW_SHELF("Low Shelf"),
    HIGH_SHELF("High Shelf"),
    LOW_PASS("Low Pass"),
    HIGH_PASS("High Pass")
}

enum class ReplayGainMode(val label: String) {
    OFF("Off"),
    TRACK("Track"),
    ALBUM("Album")
}

enum class CrossfeedLevel(val label: String, val amount: Float, val cutoffHz: Double) {
    OFF("Off", 0.0f, 700.0),
    LOW("Low", 0.22f, 700.0),
    MEDIUM("Medium", 0.36f, 680.0),
    HIGH("High", 0.52f, 650.0)
}

data class EqBandConfig(
    val index: Int,
    val frequencyHz: Double,
    val gainDb: Float = 0.0f,
    val q: Float = 1.41f,
    val filterType: EqFilterType = EqFilterType.PEAKING,
    val enabled: Boolean = true
)

data class DspConfig(
    val presetName: String = "Flat",
    val bypass: Boolean = false,
    val preampDb: Float = 0.0f,
    val autoPreamp: Boolean = true,
    val limiterEnabled: Boolean = true,
    val replayGainMode: ReplayGainMode = ReplayGainMode.TRACK,
    val replayGainFallbackDb: Float = 0.0f,
    val stereoBalance: Float = 0.0f,
    val crossfeedLevel: CrossfeedLevel = CrossfeedLevel.OFF,
    val bands: List<EqBandConfig> = DspDefaults.defaultBands()
) {
    /**
     * Computes effective preamp in dB including auto-preamp headroom compensation
     * and ReplayGain (with fallback gain when track lacks ReplayGain tags).
     */
    fun effectivePreampDb(trackReplayGainDb: Float? = null, trackPeak: Float? = null): Float {
        if (bypass) return 0.0f
        var totalDb = preampDb.coerceIn(-12.0f, 12.0f)

        if (autoPreamp) {
            var maxBoost = 0.0f
            for (band in bands) {
                if (band.enabled && band.filterType != EqFilterType.LOW_PASS && band.filterType != EqFilterType.HIGH_PASS) {
                    if (band.gainDb > maxBoost) {
                        maxBoost = band.gainDb
                    }
                }
            }
            if (maxBoost > 0.0f) {
                totalDb -= maxBoost
            }
        }

        if (replayGainMode != ReplayGainMode.OFF) {
            var rgDb = (trackReplayGainDb ?: replayGainFallbackDb).coerceIn(-18.0f, 12.0f)
            if (trackReplayGainDb != null && trackPeak != null && trackPeak > 0.0f) {
                val maxSafeDb = (-20.0 * kotlin.math.log10(trackPeak.toDouble())).toFloat()
                if (rgDb > maxSafeDb) {
                    rgDb = maxSafeDb
                }
            }
            totalDb += rgDb
        }

        return totalDb.coerceIn(-24.0f, 12.0f)
    }
}

data class EqPreset(
    val name: String,
    val isBuiltIn: Boolean,
    val config: DspConfig
)

object DspDefaults {

    val DEFAULT_FREQUENCIES = doubleArrayOf(
        31.0, 62.0, 125.0, 250.0, 500.0,
        1000.0, 2000.0, 4000.0, 8000.0, 16000.0
    )

    fun defaultBands(gainsDb: FloatArray? = null): List<EqBandConfig> {
        return List(DEFAULT_FREQUENCIES.size) { index ->
            val type = when (index) {
                0 -> EqFilterType.LOW_SHELF
                9 -> EqFilterType.HIGH_SHELF
                else -> EqFilterType.PEAKING
            }
            val q = if (type == EqFilterType.PEAKING) 1.41f else 0.707f
            EqBandConfig(
                index = index,
                frequencyHz = DEFAULT_FREQUENCIES[index],
                gainDb = gainsDb?.getOrNull(index) ?: 0.0f,
                q = q,
                filterType = type,
                enabled = true
            )
        }
    }

    fun builtInPresets(): List<EqPreset> = listOf(
        EqPreset(
            name = "Flat",
            isBuiltIn = true,
            config = DspConfig(presetName = "Flat", bands = defaultBands())
        ),
        EqPreset(
            name = "Vocal Clarity",
            isBuiltIn = true,
            config = DspConfig(
                presetName = "Vocal Clarity",
                bands = defaultBands(floatArrayOf(-1.5f, -1.0f, 0.0f, 1.0f, 2.0f, 3.0f, 2.5f, 1.5f, 0.5f, 0.0f))
            )
        ),
        EqPreset(
            name = "Warm Bass",
            isBuiltIn = true,
            config = DspConfig(
                presetName = "Warm Bass",
                bands = defaultBands(floatArrayOf(4.0f, 3.0f, 1.5f, 0.5f, 0.0f, -0.5f, 0.0f, 0.5f, 1.0f, 0.5f))
            )
        ),
        EqPreset(
            name = "V-Shape",
            isBuiltIn = true,
            config = DspConfig(
                presetName = "V-Shape",
                bands = defaultBands(floatArrayOf(4.5f, 3.5f, 1.5f, -1.0f, -2.0f, -1.5f, 0.5f, 2.5f, 3.5f, 3.0f))
            )
        ),
        EqPreset(
            name = "IEM Harman-ish",
            isBuiltIn = true,
            config = DspConfig(
                presetName = "IEM Harman-ish",
                crossfeedLevel = CrossfeedLevel.LOW,
                bands = defaultBands(floatArrayOf(3.5f, 2.5f, 0.5f, -1.0f, -0.5f, 0.5f, 2.0f, 2.5f, 1.0f, 1.0f))
            )
        )
    )
}
