package id.rovadap.core.audio.device

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import id.rovadap.core.model.AudioOutputPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioDeviceInfoMapperTest {

    @Test
    fun mapsExternalUsbDacWithHighestPriorityAndCapabilities() {
        val devices = listOf(
            OutputDeviceDescriptor(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Redmi 4A"),
            OutputDeviceDescriptor(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, "Wired"),
            OutputDeviceDescriptor(
                type = AudioDeviceInfo.TYPE_USB_DEVICE,
                productName = "FiiO KA1 USB DAC",
                sampleRates = intArrayOf(44100, 48000, 96000, 192000),
                encodings = intArrayOf(AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_FLOAT)
            )
        )

        val route = AudioDeviceInfoMapper.mapDescriptors(devices)
        assertEquals(AudioOutputPath.USB_DAC, route.outputPath)
        assertTrue(route.isUsbDac)
        assertEquals("FiiO KA1 USB DAC", route.deviceName)
        assertEquals(listOf(44100, 48000, 96000, 192000), route.supportedSampleRates)
        assertTrue(route.supportsFloatPcm)
        assertEquals("USB DAC: FiiO KA1 USB DAC", route.displayLabel())
    }

    @Test
    fun maps35mmWiredJackWhenNoUsbDacPresent() {
        val devices = listOf(
            OutputDeviceDescriptor(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Speaker"),
            OutputDeviceDescriptor(AudioDeviceInfo.TYPE_WIRED_HEADSET, "Headset")
        )

        val route = AudioDeviceInfoMapper.mapDescriptors(devices)
        assertEquals(AudioOutputPath.WIRED_HEADSET_35MM, route.outputPath)
        assertFalse(route.isUsbDac)
        assertEquals("3.5mm Wired Jack", route.displayLabel())
    }
}
