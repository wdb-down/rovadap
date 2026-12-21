package id.rovadap.core.audio.device

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import id.rovadap.core.model.AudioOutputPath
import id.rovadap.core.model.AudioOutputRouteInfo
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure descriptor extracted from Android AudioDeviceInfo for unit-testable routing detection.
 */
data class OutputDeviceDescriptor(
    val type: Int,
    val productName: String?,
    val sampleRates: IntArray = intArrayOf(),
    val encodings: IntArray = intArrayOf()
)

sealed interface UsbDacEvent {
    data class Connected(val deviceName: String, val summary: String) : UsbDacEvent
    data object Disconnected : UsbDacEvent
}

object AudioDeviceInfoMapper {

    fun mapDescriptors(devices: List<OutputDeviceDescriptor>): AudioOutputRouteInfo {
        var usbDevice: OutputDeviceDescriptor? = null
        var wiredDevice: OutputDeviceDescriptor? = null
        var bluetoothDevice: OutputDeviceDescriptor? = null
        var speakerDevice: OutputDeviceDescriptor? = null

        for (device in devices) {
            when (device.type) {
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_ACCESSORY -> {
                    if (usbDevice == null) usbDevice = device
                }

                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_LINE_ANALOG -> {
                    if (wiredDevice == null) wiredDevice = device
                }

                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_HEARING_AID -> {
                    if (bluetoothDevice == null) bluetoothDevice = device
                }

                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> {
                    if (speakerDevice == null) speakerDevice = device
                }
            }
        }

        return when {
            usbDevice != null -> toRouteInfo(AudioOutputPath.USB_DAC, usbDevice, isUsbDac = true)
            wiredDevice != null -> toRouteInfo(AudioOutputPath.WIRED_HEADSET_35MM, wiredDevice, isUsbDac = false)
            bluetoothDevice != null -> toRouteInfo(AudioOutputPath.BLUETOOTH, bluetoothDevice, isUsbDac = false)
            speakerDevice != null -> toRouteInfo(AudioOutputPath.SPEAKER, speakerDevice, isUsbDac = false)
            else -> AudioOutputRouteInfo(AudioOutputPath.UNKNOWN)
        }
    }

    private fun toRouteInfo(
        path: AudioOutputPath,
        device: OutputDeviceDescriptor,
        isUsbDac: Boolean
    ): AudioOutputRouteInfo {
        val cleanName = device.productName?.trim()?.takeIf { it.isNotBlank() }
        val rates = device.sampleRates.filter { it > 0 }.distinct().sorted()
        val supportsFloat = device.encodings.any { it == AudioFormat.ENCODING_PCM_FLOAT }
        val supports24 = device.encodings.any {
            it == AudioFormat.ENCODING_PCM_24BIT_PACKED || it == AudioFormat.ENCODING_PCM_32BIT
        }
        return AudioOutputRouteInfo(
            outputPath = path,
            deviceName = cleanName,
            isUsbDac = isUsbDac,
            supportedSampleRates = rates,
            supportsFloatPcm = supportsFloat,
            supports24BitPcm = supports24
        )
    }

    fun isUsbType(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY
    }
}

/**
 * Monitors active audio output hardware routes (3.5mm jack, external USB OTG DAC,
 * Bluetooth, or speaker) with USB DAC hotplug events.
 */
class AudioOutputMonitor(context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val _routeInfo = MutableStateFlow(detectCurrentRouteInfo())
    val routeInfo: StateFlow<AudioOutputRouteInfo> = _routeInfo.asStateFlow()

    private val _outputPath = MutableStateFlow(_routeInfo.value.outputPath)
    val outputPath: StateFlow<AudioOutputPath> = _outputPath.asStateFlow()

    private val _usbDacEvents = MutableSharedFlow<UsbDacEvent>(extraBufferCapacity = 4)
    val usbDacEvents: SharedFlow<UsbDacEvent> = _usbDacEvents.asSharedFlow()

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            val prevWasUsb = _routeInfo.value.isUsbDac
            val updated = refreshRouteInfo()
            val addedUsb = addedDevices.firstOrNull { AudioDeviceInfoMapper.isUsbType(it.type) }
            if (addedUsb != null || (!prevWasUsb && updated.isUsbDac)) {
                val name = updated.deviceName ?: "USB Audio DAC"
                val maxRate = updated.supportedSampleRates.maxOrNull()?.let { "${it / 1000}kHz" } ?: "Hi-Res"
                _usbDacEvents.tryEmit(UsbDacEvent.Connected(name, maxRate))
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            val removedUsb = removedDevices.any { AudioDeviceInfoMapper.isUsbType(it.type) }
            val updated = refreshRouteInfo()
            if (removedUsb && !updated.isUsbDac) {
                _usbDacEvents.tryEmit(UsbDacEvent.Disconnected)
            }
        }
    }

    fun start() {
        refreshRouteInfo()
        audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
    }

    fun stop() {
        try {
            audioManager.unregisterAudioDeviceCallback(callback)
        } catch (_: Throwable) {
        }
    }

    fun refresh(): AudioOutputPath = refreshRouteInfo().outputPath

    fun refreshRouteInfo(): AudioOutputRouteInfo {
        val current = detectCurrentRouteInfo()
        _routeInfo.value = current
        _outputPath.value = current.outputPath
        return current
    }

    private fun detectCurrentRouteInfo(): AudioOutputRouteInfo {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val descriptors = devices.map { d ->
            val enc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) d.encodings else intArrayOf()
            OutputDeviceDescriptor(
                type = d.type,
                productName = d.productName?.toString(),
                sampleRates = d.sampleRates,
                encodings = enc
            )
        }
        return AudioDeviceInfoMapper.mapDescriptors(descriptors)
    }
}
