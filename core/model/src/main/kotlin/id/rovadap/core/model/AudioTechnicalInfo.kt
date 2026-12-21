package id.rovadap.core.model

/**
 * Active physical or wireless audio output route detected via AudioManager.
 */
enum class AudioOutputPath(val label: String) {
    WIRED_HEADSET_35MM("3.5mm Wired Jack"),
    USB_DAC("USB Audio / DAC"),
    BLUETOOTH("Bluetooth Audio"),
    SPEAKER("Phone Speaker"),
    UNKNOWN("Audio Output")
}

/**
 * Detailed capability info for the currently routed physical audio output device.
 */
data class AudioOutputRouteInfo(
    val outputPath: AudioOutputPath = AudioOutputPath.UNKNOWN,
    val deviceName: String? = null,
    val isUsbDac: Boolean = false,
    val supportedSampleRates: List<Int> = emptyList(),
    val supportsFloatPcm: Boolean = false,
    val supports24BitPcm: Boolean = false
) {
    fun displayLabel(): String {
        val name = deviceName?.takeIf { it.isNotBlank() }
        return if (isUsbDac && name != null) {
            "USB DAC: $name"
        } else if (name != null && outputPath == AudioOutputPath.BLUETOOTH) {
            "BT: $name"
        } else {
            outputPath.label
        }
    }
}

/**
 * Output quantization mode negotiated between the 32-bit float DSP and AudioTrack.
 */
enum class PipelineOutputMode(val label: String) {
    DIRECT_PCM_24BIT("USB 24-BIT"),
    FLOAT_32BIT("MIXER 32-BIT FLOAT"),
    PCM_16BIT_TPDF("MIXER 16-BIT TPDF"),
    BYPASSED("BYPASSED")
}

/**
 * Real-time technical telemetry displayed on the audiophile player & DAP HUD screens.
 */
data class AudioTechnicalInfo(
    val format: String = "--",
    val sampleRateHz: Int = 0,
    val bitDepth: Int = 0,
    val bitrateKbps: Int = 0,
    val channels: Int = 2,
    val outputPath: AudioOutputPath = AudioOutputPath.UNKNOWN,
    val outputDeviceName: String? = null,
    val outputCapabilitiesSummary: String? = null,
    val is32BitFloatPipelineActive: Boolean = false,
    val pipelineOutputMode: PipelineOutputMode = PipelineOutputMode.FLOAT_32BIT,
    val isDspBypassed: Boolean = false,
    val isGaplessReady: Boolean = false,
    val sourceLabel: String = "LOCAL"
) {
    fun formattedSampleRate(): String {
        if (sampleRateHz <= 0) return "-- kHz"
        val khz = sampleRateHz / 1000.0
        return if (sampleRateHz % 1000 == 0) {
            "${sampleRateHz / 1000} kHz"
        } else {
            String.format(java.util.Locale.US, "%.1f kHz", khz)
        }
    }

    fun formattedBitDepth(): String {
        return when {
            bitDepth > 0 -> "$bitDepth-bit"
            format in LOSSY_FORMATS -> "Lossy"
            else -> "--"
        }
    }

    fun formattedBitrate(): String {
        return if (bitrateKbps > 0) "$bitrateKbps kbps" else "-- kbps"
    }

    fun formattedOutputLabel(): String {
        val name = outputDeviceName?.takeIf { it.isNotBlank() }
        return when {
            outputPath == AudioOutputPath.USB_DAC && name != null -> "USB DAC: $name"
            outputPath == AudioOutputPath.BLUETOOTH && name != null -> "BT: $name"
            else -> outputPath.label
        }
    }

    companion object {
        private val LOSSY_FORMATS = setOf("MP3", "OGG", "OPUS", "AAC", "M4A")
    }
}
