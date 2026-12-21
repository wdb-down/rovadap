package id.rovadap.core.audio.pipeline

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PcmFrameTrimmerTest {

    @Test
    fun multiBufferSequence_trimsDelayAndPaddingWithoutDuplicationOrDrift() {
        val trimmer = PcmFrameTrimmer()
        val bytesPerFrame = 4
        val delayFrames = 3
        val paddingFrames = 5
        trimmer.reset(bytesPerFrame, delayFrames, paddingFrames)

        // Generate 50 sequential frames [0..49] split into uneven buffers
        val totalFrames = 50
        val chunkSizes = intArrayOf(2, 4, 7, 3, 10, 6, 8, 5, 5) // sum = 50
        val emittedFrames = mutableListOf<Int>()

        var nextFrame = 0
        for (chunk in chunkSizes) {
            val buf = ByteBuffer.allocateDirect(chunk * bytesPerFrame).order(ByteOrder.nativeOrder())
            repeat(chunk) {
                buf.putInt(nextFrame++)
            }
            buf.flip()

            val out = trimmer.process(buf)
            assertEquals("Input buffer must be completely consumed", 0, buf.remaining())
            if (out != null) {
                while (out.remaining() >= bytesPerFrame) {
                    emittedFrames += out.getInt()
                }
                assertEquals(0, out.remaining())
            }
        }

        // Expected emitted frames: [delayFrames .. totalFrames - paddingFrames - 1] = [3..44] (42 frames)
        val expected = (delayFrames until (totalFrames - paddingFrames)).toList()
        assertEquals(expected, emittedFrames)
    }

    @Test
    fun track1EndDropsPadding_track2StartsWithoutStaleFrames() {
        val trimmer = PcmFrameTrimmer()
        val bytesPerFrame = 4

        // Track 1: frames [0..19] with 2 delay frames and 4 padding frames.
        trimmer.reset(bytesPerFrame, encoderDelayFrames = 2, encoderPaddingFrames = 4)
        val track1 = ByteBuffer.allocateDirect(20 * bytesPerFrame).order(ByteOrder.nativeOrder())
        for (i in 0 until 20) track1.putInt(i)
        track1.flip()
        val track1Out = mutableListOf<Int>()
        trimmer.process(track1)?.let { out ->
            while (out.remaining() >= bytesPerFrame) track1Out += out.getInt()
        }
        assertEquals((2 until 16).toList(), track1Out)

        // Track 1 ends: the held padding frames [16..19] must be dropped, not emitted into track 2.
        trimmer.finishTrack()

        // Track 2 starts without encoder delay/padding.
        trimmer.reset(bytesPerFrame, encoderDelayFrames = 0, encoderPaddingFrames = 0)
        val track2 = ByteBuffer.allocateDirect(4 * bytesPerFrame).order(ByteOrder.nativeOrder())
        for (i in 100 until 104) track2.putInt(i)
        track2.flip()
        val track2Out = mutableListOf<Int>()
        trimmer.process(track2)?.let { out ->
            while (out.remaining() >= bytesPerFrame) track2Out += out.getInt()
        }
        assertEquals(listOf(100, 101, 102, 103), track2Out)
    }
}
