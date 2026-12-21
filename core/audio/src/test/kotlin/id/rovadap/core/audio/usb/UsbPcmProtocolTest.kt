package id.rovadap.core.audio.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbPcmProtocolTest {

    @Test
    fun parseHeader_validHeaderForAllEncodings_parsesExactValues() {
        for (enc in listOf(UsbPcmEncoding.PCM_S16LE, UsbPcmEncoding.PCM_S24LE, UsbPcmEncoding.PCM_F32LE)) {
            val raw = UsbPcmProtocol.encodeHeader(sampleRateHz = 48000, channels = 2, encoding = enc)
            assertEquals(16, raw.size)
            val parsed = UsbPcmProtocol.parseHeader(raw)
            assertEquals(1, parsed.version)
            assertEquals(2, parsed.channels)
            assertEquals(48000, parsed.sampleRateHz)
            assertEquals(enc, parsed.encoding)
            assertEquals(2 * enc.bytesPerSample, parsed.bytesPerFrame())
        }
        val f32 = UsbPcmProtocol.parseHeader(
            UsbPcmProtocol.encodeHeader(sampleRateHz = 48000, channels = 2, encoding = UsbPcmEncoding.PCM_F32LE)
        )
        assertEquals(3072, f32.bitrateKbps())
    }

    @Test(expected = IllegalArgumentException::class)
    fun parseHeader_invalidMagic_throws() {
        val raw = UsbPcmProtocol.encodeHeader(sampleRateHz = 48000, channels = 2)
        raw[0] = 'X'.code.toByte()
        UsbPcmProtocol.parseHeader(raw)
    }

    @Test(expected = IllegalArgumentException::class)
    fun parseHeader_truncatedBuffer_throws() {
        UsbPcmProtocol.parseHeader(ByteArray(12))
    }

    @Test(expected = IllegalArgumentException::class)
    fun parseHeader_unknownEncoding_throws() {
        val raw = UsbPcmProtocol.encodeHeader(sampleRateHz = 48000, channels = 2)
        raw[12] = 99
        UsbPcmProtocol.parseHeader(raw)
    }

    @Test
    fun decodeSamplesToFloat_handlesS16S24AndF32LittleEndian() {
        // S16LE: +16384 (0x4000) and -16384 (0xC000)
        val s16Bytes = byteArrayOf(0x00, 0x40, 0x00, 0xC0.toByte())
        val dst = FloatArray(2)
        UsbPcmProtocol.decodeSamplesToFloat(s16Bytes, 0, dst, 0, 2, UsbPcmEncoding.PCM_S16LE)
        assertEquals(0.5f, dst[0], 0.0001f)
        assertEquals(-0.5f, dst[1], 0.0001f)

        // S24LE: +4194304 (0x400000) and -4194304 (0xC00000)
        val s24Bytes = byteArrayOf(0x00, 0x00, 0x40, 0x00, 0x00, 0xC0.toByte())
        UsbPcmProtocol.decodeSamplesToFloat(s24Bytes, 0, dst, 0, 2, UsbPcmEncoding.PCM_S24LE)
        assertEquals(0.5f, dst[0], 0.00001f)
        assertEquals(-0.5f, dst[1], 0.00001f)

        // F32LE: +0.25f and -0.75f
        val b0 = 0.25f.toBits()
        val b1 = (-0.75f).toBits()
        val f32Bytes = byteArrayOf(
            (b0 and 0xFF).toByte(), ((b0 ushr 8) and 0xFF).toByte(),
            ((b0 ushr 16) and 0xFF).toByte(), ((b0 ushr 24) and 0xFF).toByte(),
            (b1 and 0xFF).toByte(), ((b1 ushr 8) and 0xFF).toByte(),
            ((b1 ushr 16) and 0xFF).toByte(), ((b1 ushr 24) and 0xFF).toByte()
        )
        UsbPcmProtocol.decodeSamplesToFloat(f32Bytes, 0, dst, 0, 2, UsbPcmEncoding.PCM_F32LE)
        assertTrue(dst[0] == 0.25f && dst[1] == -0.75f)
    }
}
