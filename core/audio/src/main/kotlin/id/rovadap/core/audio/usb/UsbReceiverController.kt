package id.rovadap.core.audio.usb

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import id.rovadap.core.model.AudioOutputPath
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class UsbReceiverStatus(val label: String) {
    OFF("OFF"),
    WAITING_FOR_PC("Waiting for PC"),
    STREAMING_LIVE("STREAMING LIVE")
}

data class UsbReceiverUiState(
    val status: UsbReceiverStatus = UsbReceiverStatus.OFF,
    val port: Int = UsbPcmProtocol.DEFAULT_PORT,
    val sampleRateHz: Int = 0,
    val channels: Int = 2,
    val inputEncodingLabel: String = "--",
    val outputEncodingLabel: String = "--",
    val bitrateKbps: Int = 0,
    val latencyProfile: UsbLatencyProfile = UsbLatencyProfile.BALANCED,
    val bufferedMs: Int = 0,
    val estimatedLatencyMs: Int = 0,
    val underrunCount: Long = 0L,
    val driftTrimmedFrames: Long = 0L,
    val outputPath: AudioOutputPath = AudioOutputPath.UNKNOWN,
    val outputPathLabel: String = AudioOutputPath.UNKNOWN.label,
    val isDspBypassed: Boolean = false,
    val lastError: String? = null
) {
    fun isRunning(): Boolean = status != UsbReceiverStatus.OFF

    fun formattedSampleRate(): String {
        if (sampleRateHz <= 0) return "-- kHz"
        val khz = sampleRateHz / 1000.0
        return String.format(java.util.Locale.US, "%.1f kHz", khz)
    }

    fun formattedBitrate(): String = if (bitrateKbps > 0) "$bitrateKbps kbps" else "-- kbps"
}

/**
 * Process-wide singleton bridge coordinating UI, [UsbPcmReceiverService], and mutual
 * exclusivity with [id.rovadap.core.audio.service.PlaybackService].
 */
object UsbReceiverController {

    private const val PREFS_NAME = "rovadap_usb_receiver"
    private const val KEY_PORT = "usb_receiver_port"
    private const val KEY_LATENCY_PROFILE = "usb_receiver_latency_profile"

    private val _state = MutableStateFlow(UsbReceiverUiState())
    val state: StateFlow<UsbReceiverUiState> = _state.asStateFlow()

    @Volatile
    var onUsbReceiverStartingOrStreaming: (() -> Unit)? = null

    fun loadSavedPort(context: Context): Int {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getInt(KEY_PORT, UsbPcmProtocol.DEFAULT_PORT).coerceIn(1024, 65535)
    }

    fun savePort(context: Context, port: Int) {
        val safePort = port.coerceIn(1024, 65535)
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_PORT, safePort)
            .apply()
        _state.value = _state.value.copy(port = safePort)
    }

    fun loadSavedLatencyProfile(context: Context): UsbLatencyProfile {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return UsbLatencyProfile.fromNameOrDefault(prefs.getString(KEY_LATENCY_PROFILE, null))
    }

    fun setLatencyProfile(context: Context, profile: UsbLatencyProfile) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LATENCY_PROFILE, profile.name)
            .apply()
        _state.value = _state.value.copy(latencyProfile = profile)
        UsbPcmReceiverService.updateLatencyProfile(profile)
    }

    fun syncPreferences(context: Context) {
        val port = loadSavedPort(context)
        val profile = loadSavedLatencyProfile(context)
        _state.value = _state.value.copy(port = port, latencyProfile = profile)
    }

    fun start(context: Context) {
        syncPreferences(context)
        onUsbReceiverStartingOrStreaming?.invoke()
        val intent = Intent(context.applicationContext, UsbPcmReceiverService::class.java).apply {
            action = UsbPcmReceiverService.ACTION_START
            putExtra(UsbPcmReceiverService.EXTRA_PORT, _state.value.port)
            putExtra(UsbPcmReceiverService.EXTRA_PROFILE, _state.value.latencyProfile.name)
        }
        ContextCompat.startForegroundService(context.applicationContext, intent)
    }

    fun stop(context: Context) {
        val intent = Intent(context.applicationContext, UsbPcmReceiverService::class.java).apply {
            action = UsbPcmReceiverService.ACTION_STOP
        }
        context.applicationContext.startService(intent)
    }

    fun stopIfActive(context: Context) {
        if (_state.value.isRunning()) {
            stop(context)
        }
    }

    internal fun publishState(newState: UsbReceiverUiState) {
        _state.value = newState
    }
}
