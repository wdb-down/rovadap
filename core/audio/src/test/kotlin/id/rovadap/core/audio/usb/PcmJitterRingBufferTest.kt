package id.rovadap.core.audio.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmJitterRingBufferTest {

    @Test
    fun writeAndRead_sequentialWrapAroundPreservesExactSamples() {
        val buf = PcmJitterRingBuffer(sampleRateHz = 48000, channels = 2, initialProfile = UsbLatencyProfile.STABLE)
        val totalFrames = 1200
        val src = FloatArray(totalFrames * 2) { idx -> (idx + 1) * 0.0001f }

        // Write in chunks and read across wrap-around boundary multiple times
        val readDst = FloatArray(400 * 2)
        var readSeq = 0
        for (round in 0 until 25) {
            val chunk = FloatArray(400 * 2) { i -> ((round * 400 * 2) + i) * 0.0001f }
            buf.writeFrames(chunk, 400)
            val got = buf.readFrames(readDst, 400)
            assertEquals(400, got)
            for (i in readDst.indices) {
                val expected = ((readSeq * 400 * 2) + i) * 0.0001f
                assertEquals(expected, readDst[i], 0.0f)
            }
            readSeq++
        }
        assertEquals(0L, buf.underrunCount)
        assertEquals(0L, buf.driftTrimmedFrames)
    }

    @Test
    fun readFrames_onEmptyBuffer_outputsSilenceAndIncrementsUnderrun() {
        val buf = PcmJitterRingBuffer(sampleRateHz = 48000, channels = 2, initialProfile = UsbLatencyProfile.LOW)
        val dst = FloatArray(256 * 2) { 0.99f }

        val realRead = buf.readFrames(dst, 256)
        assertEquals(0, realRead)
        assertEquals(1L, buf.underrunCount)
        for (sample in dst) {
            assertEquals(0.0f, sample, 0.0f)
        }
    }

    @Test
    fun clockDriftGuard_trimsOldestFramesWhenExceedingTargetPlus60Ms() {
        val buf = PcmJitterRingBuffer(sampleRateHz = 48000, channels = 2, initialProfile = UsbLatencyProfile.LOW)
        // LOW = 60 ms = 2880 frames; margin = 60 ms = 2880 frames; max before trim = 5760 frames
        // Write 6500 frames in chunks with tagged values (frame index)
        val chunkFrames = 1000
        var nextFrameId = 0
        val tmp = FloatArray(chunkFrames * 2)
        for (c in 0 until 7) {
            val count = if (c == 6) 500 else chunkFrames
            for (f in 0 until count) {
                val v = nextFrameId.toFloat()
                tmp[f * 2] = v
                tmp[f * 2 + 1] = -v
                nextFrameId++
            }
            buf.writeFrames(tmp, count)
        }

        // After exceeding 5760 frames, buffer must have trimmed oldest down to <= target + 60 ms
        assertTrue("Expected driftTrimmedFrames > 0, got ${buf.driftTrimmedFrames}", buf.driftTrimmedFrames > 0L)
        assertTrue(
            "Buffered frames (${buf.availableFrames()}) must stay bounded <= ${buf.maxBeforeDriftTrimFrames()}",
            buf.availableFrames() <= buf.maxBeforeDriftTrimFrames()
        )

        val out = FloatArray(2 * 2)
        buf.readFrames(out, 2)
        assertTrue("Oldest frames must have been dropped; first read frame=${out[0]}", out[0] > 0f)
    }
}
