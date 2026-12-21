package id.rovadap.core.scanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioParserTest {

    @Test
    fun parseFlacStreamInfo_readsSampleRateBitDepthAndDuration() {
        val temp = File.createTempFile("test_flac", ".flac")
        temp.deleteOnExit()

        // Construct minimal fLaC + STREAMINFO header (96kHz, 24-bit, 2ch, 960000 samples = 10s)
        val bytes = ByteArray(42)
        bytes[0] = 'f'.code.toByte()
        bytes[1] = 'L'.code.toByte()
        bytes[2] = 'a'.code.toByte()
        bytes[3] = 'C'.code.toByte()
        bytes[4] = 0x80.toByte() // last-metadata-block=1, type=0 (STREAMINFO)
        bytes[7] = 34 // block length

        val sampleRate = 96000
        val channelsMinus1 = 1 // 2 ch
        val bitsMinus1 = 23 // 24-bit
        val totalSamples = 960000L

        bytes[18] = ((sampleRate ushr 12) and 0xFF).toByte()
        bytes[19] = ((sampleRate ushr 4) and 0xFF).toByte()
        bytes[20] = (((sampleRate and 0x0F) shl 4) or (channelsMinus1 shl 1) or (bitsMinus1 ushr 4)).toByte()
        bytes[21] = (((bitsMinus1 and 0x0F) shl 4) or ((totalSamples ushr 32).toInt() and 0x0F)).toByte()
        bytes[22] = ((totalSamples ushr 24) and 0xFF).toByte()
        bytes[23] = ((totalSamples ushr 16) and 0xFF).toByte()
        bytes[24] = ((totalSamples ushr 8) and 0xFF).toByte()
        bytes[25] = (totalSamples and 0xFF).toByte()

        temp.writeBytes(bytes)

        val meta = RandomAccessFile(temp, "r").use { raf ->
            AudioFileHeaderParser.parseFlacStreamInfo(raf, temp.length())
        }
        assertNotNull(meta)
        assertEquals("FLAC", meta!!.format)
        assertEquals(96000, meta.sampleRateHz)
        assertEquals(24, meta.bitDepth)
        assertEquals(2, meta.channels)
        assertEquals(10000L, meta.durationMs)
    }

    @Test
    fun parseWavHeader_readsPcm24Bit48kHz() {
        val temp = File.createTempFile("test_wav", ".wav")
        temp.deleteOnExit()

        val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray())
        buf.putInt(36 + 288000)
        buf.put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray())
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(2) // channels
        buf.putInt(48000) // sampleRate
        buf.putInt(48000 * 2 * 3) // byteRate = 288000
        buf.putShort(6) // blockAlign
        buf.putShort(24) // bitsPerSample
        buf.put("data".toByteArray())
        buf.putInt(288000) // 1 second

        temp.writeBytes(buf.array())

        val meta = RandomAccessFile(temp, "r").use { raf ->
            AudioFileHeaderParser.parseWavHeader(raf)
        }
        assertNotNull(meta)
        assertEquals("WAV", meta!!.format)
        assertEquals(48000, meta.sampleRateHz)
        assertEquals(24, meta.bitDepth)
        assertEquals(2304, meta.bitrateKbps)
        assertEquals(1000L, meta.durationMs)
    }

    @Test
    fun parseCueTimestamp_convertsMinutesSecondsFramesToMs() {
        // 03:20:37 -> 200_000 ms + (37*1000/75 = 493 ms) = 200493 ms
        assertEquals(200493L, CueSheetParser.parseCueTimestampMs("03:20:37"))
    }

    @Test
    fun extractReplayGainFromHeaderBytes_parsesTrackAndAlbumTags() {
        val fakeVorbisHeader = (
            "REPLAYGAIN_TRACK_GAIN=-6.45 dB\u0000" +
                "REPLAYGAIN_ALBUM_GAIN=-5.10 dB\u0000" +
                "REPLAYGAIN_TRACK_PEAK=0.981234\u0000" +
                "REPLAYGAIN_ALBUM_PEAK=0.995000"
            ).toByteArray(Charsets.ISO_8859_1)

        val tags = AudioFileHeaderParser.extractReplayGainFromHeaderBytes(fakeVorbisHeader)
        assertEquals(-6.45f, tags.trackGainDb!!, 0.001f)
        assertEquals(-5.10f, tags.albumGainDb!!, 0.001f)
        assertEquals(0.981234f, tags.trackPeak!!, 0.0001f)
        assertEquals(0.995000f, tags.albumPeak!!, 0.0001f)
    }

    @Test
    fun extractReplayGainFromId3v2Utf16Txxx_parsesTrackGain() {
        val payloadStr = "REPLAYGAIN_TRACK_GAIN\u0000-7.25 dB"
        val utf16Payload = payloadStr.toByteArray(Charsets.UTF_16) // includes BOM
        val frameSize = 1 + utf16Payload.size
        val tagSize = 10 + frameSize

        val bytes = ByteArray(10 + tagSize)
        bytes[0] = 'I'.code.toByte()
        bytes[1] = 'D'.code.toByte()
        bytes[2] = '3'.code.toByte()
        bytes[3] = 3 // ID3v2.3
        bytes[6] = ((tagSize ushr 21) and 0x7F).toByte()
        bytes[7] = ((tagSize ushr 14) and 0x7F).toByte()
        bytes[8] = ((tagSize ushr 7) and 0x7F).toByte()
        bytes[9] = (tagSize and 0x7F).toByte()

        // Frame "TXXX"
        bytes[10] = 'T'.code.toByte()
        bytes[11] = 'X'.code.toByte()
        bytes[12] = 'X'.code.toByte()
        bytes[13] = 'X'.code.toByte()
        bytes[14] = ((frameSize ushr 24) and 0xFF).toByte()
        bytes[15] = ((frameSize ushr 16) and 0xFF).toByte()
        bytes[16] = ((frameSize ushr 8) and 0xFF).toByte()
        bytes[17] = (frameSize and 0xFF).toByte()
        bytes[20] = 1 // UTF-16 encoding byte
        System.arraycopy(utf16Payload, 0, bytes, 21, utf16Payload.size)

        val tags = AudioFileHeaderParser.extractReplayGainFromHeaderBytes(bytes)
        assertEquals(-7.25f, tags.trackGainDb!!, 0.001f)
    }
}
