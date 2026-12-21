package id.rovadap.core.audio.pipeline

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import id.rovadap.core.model.CrossfeedLevel
import id.rovadap.core.model.DspConfig
import id.rovadap.core.model.DspDefaults
import id.rovadap.core.model.EqBandConfig
import id.rovadap.core.model.EqFilterType
import id.rovadap.core.model.PipelineOutputMode
import id.rovadap.core.model.ReplayGainMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

@OptIn(UnstableApi::class)
class AudiophileFloatAudioProcessorTest {

    @Test
    fun bypassMode_outputsBitTransparentFloatSamplesIdenticalToInput() {
        val processor = AudiophileFloatAudioProcessor()
        val bands = DspDefaults.defaultBands(floatArrayOf(12f, 8f, -6f, 0f, 0f, 10f, 0f, 0f, 0f, 0f))
        processor.updateDspConfig(
            DspConfig(
                bypass = true,
                preampDb = 9.0f,
                crossfeedLevel = CrossfeedLevel.HIGH,
                stereoBalance = -0.8f,
                bands = bands
            )
        )
        processor.setRequestedOutputEncoding(C.ENCODING_PCM_FLOAT)
        processor.configure(AudioFormat(44100, 2, C.ENCODING_PCM_FLOAT))
        processor.flush()

        val samples = floatArrayOf(0.123456f, -0.654321f, 0.9999f, -1.0f, 0.0f, 0.42f)
        val input = ByteBuffer.allocateDirect(samples.size * 4).order(ByteOrder.nativeOrder())
        samples.forEach { input.putFloat(it) }
        input.flip()

        processor.queueInput(input)
        val out = processor.output
        assertEquals(samples.size * 4, out.remaining())
        for (expected in samples) {
            assertEquals(expected, out.getFloat(), 0.0f)
        }
    }

    @Test
    fun pcm16BitInput_convertsCleanlyTo32BitFloat() {
        val processor = AudiophileFloatAudioProcessor()
        processor.updateDspConfig(DspConfig(bypass = true))
        processor.setRequestedOutputEncoding(C.ENCODING_PCM_FLOAT)
        val outFormat = processor.configure(AudioFormat(44100, 2, C.ENCODING_PCM_16BIT))
        processor.flush()

        assertEquals(C.ENCODING_PCM_FLOAT, outFormat.encoding)
        assertEquals(PipelineOutputMode.FLOAT_32BIT, processor.activeOutputMode)
        assertTrue(processor.isFloatPipelineActive)

        val input = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        input.putShort(16384)
        input.putShort((-16384).toShort())
        input.flip()

        processor.queueInput(input)
        val out = processor.output
        assertEquals(8, out.remaining())
        assertEquals(0.5f, out.getFloat(), 0.0001f)
        assertEquals(-0.5f, out.getFloat(), 0.0001f)
    }

    @Test
    fun pcm24BitInput_tpdf16BitFallbackOutputsBoundedDitheredShorts() {
        val processor = AudiophileFloatAudioProcessor()
        processor.updateDspConfig(DspConfig(bypass = true))
        processor.setRequestedOutputEncoding(C.ENCODING_PCM_16BIT)
        val outFormat = processor.configure(AudioFormat(96000, 2, C.ENCODING_PCM_24BIT))
        processor.flush()

        assertEquals(C.ENCODING_PCM_16BIT, outFormat.encoding)
        assertEquals(PipelineOutputMode.PCM_16BIT_TPDF, processor.activeOutputMode)

        val input = ByteBuffer.allocateDirect(6).order(ByteOrder.nativeOrder())
        input.put(0x00).put(0x00).put(0x40) // +0.5
        input.put(0x00).put(0x00).put(0xC0.toByte()) // -0.5
        input.flip()

        processor.queueInput(input)
        val out = processor.output
        assertEquals(4, out.remaining())
        val l = out.getShort().toInt()
        val r = out.getShort().toInt()
        assertTrue("Expected ~16384, got $l", l in 16381..16387)
        assertTrue("Expected ~-16384, got $r", r in -16387..-16381)
    }

    @Test
    fun biquadPeakingBoostAndCut_alterSineAmplitudeWithoutNaNOrInfinity() {
        val boostRms = run1kHzSineThroughSingleBand(gainDb = 12.0f, preampDb = 0.0f, limiter = false)
        val flatRms = run1kHzSineThroughSingleBand(gainDb = 0.0f, preampDb = 0.0f, limiter = false)
        val cutRms = run1kHzSineThroughSingleBand(gainDb = -12.0f, preampDb = 0.0f, limiter = false)

        assertTrue("Boost RMS ($boostRms) must exceed flat RMS ($flatRms)", boostRms > flatRms * 2.5)
        assertTrue("Cut RMS ($cutRms) must be below flat RMS ($flatRms)", cutRms < flatRms * 0.4)
    }

    @Test
    fun softLimiter_keepsExcessiveOverdriveWithinMinusOneToPlusOne() {
        val processor = AudiophileFloatAudioProcessor()
        val bands = DspDefaults.defaultBands().toMutableList()
        bands[5] = EqBandConfig(
            index = 5,
            frequencyHz = 1000.0,
            gainDb = 12.0f,
            q = 1.41f,
            filterType = EqFilterType.PEAKING,
            enabled = true
        )
        processor.updateDspConfig(
            DspConfig(
                bypass = false,
                preampDb = 12.0f,
                autoPreamp = false,
                limiterEnabled = true,
                replayGainMode = ReplayGainMode.OFF,
                bands = bands
            )
        )
        processor.setRequestedOutputEncoding(C.ENCODING_PCM_FLOAT)
        processor.configure(AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT))
        processor.flush()

        val frames = 1024
        val input = ByteBuffer.allocateDirect(frames * 2 * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) {
            val s = (0.9 * sin(2.0 * PI * 1000.0 * i / 48000.0)).toFloat()
            input.putFloat(s)
            input.putFloat(s)
        }
        input.flip()

        processor.queueInput(input)
        val out = processor.output
        var maxPeak = 0.0f
        while (out.hasRemaining()) {
            val v = out.getFloat()
            assertFalse("Sample must not be NaN", v.isNaN())
            assertFalse("Sample must not be Infinite", v.isInfinite())
            val av = abs(v)
            if (av > maxPeak) maxPeak = av
        }
        assertTrue("Soft limiter must clamp overdrive <= 1.0f, got $maxPeak", maxPeak <= 1.0f)
    }

    @Test
    fun pcm24BitPackedOutput_littleEndianAndTpdfDither_accurateWithoutOverflow() {
        val processor = AudiophileFloatAudioProcessor()
        processor.updateDspConfig(
            DspConfig(
                bypass = false,
                preampDb = 0.0f,
                autoPreamp = false,
                limiterEnabled = true,
                replayGainMode = ReplayGainMode.OFF
            )
        )
        processor.setRequestedOutputEncoding(C.ENCODING_PCM_24BIT)
        val outFormat = processor.configure(AudioFormat(44100, 2, C.ENCODING_PCM_FLOAT))
        processor.flush()

        assertEquals(C.ENCODING_PCM_24BIT, outFormat.encoding)
        assertEquals(PipelineOutputMode.DIRECT_PCM_24BIT, processor.activeOutputMode)
        assertTrue(processor.isFloatPipelineActive)

        val samples = floatArrayOf(0.5f, -0.5f, 0.0f, 1.5f, -1.5f, Float.NaN)
        val input = ByteBuffer.allocateDirect(samples.size * 4).order(ByteOrder.nativeOrder())
        samples.forEach { input.putFloat(it) }
        input.flip()

        processor.queueInput(input)
        val out = processor.output
        assertEquals(samples.size * 3, out.remaining())

        fun readInt24Le(): Int {
            val b0 = out.get().toInt() and 0xFF
            val b1 = out.get().toInt() and 0xFF
            val b2 = out.get().toInt()
            return (b2 shl 16) or (b1 shl 8) or b0
        }

        val posHalf = readInt24Le()
        val negHalf = readInt24Le()
        val zero = readInt24Le()
        val posOver = readInt24Le()
        val negOver = readInt24Le()
        val nanGuarded = readInt24Le()

        assertTrue("Expected ~4194304, got $posHalf", posHalf in 4194300..4194308)
        assertTrue("Expected ~-4194304, got $negHalf", negHalf in -4194308..-4194300)
        assertTrue("Expected dither around 0, got $zero", zero in -2..2)
        assertTrue("Positive overdrive must clamp within 24-bit signed range, got $posOver", posOver in 8000000..8388607)
        assertTrue("Negative overdrive must clamp within 24-bit signed range, got $negOver", negOver in -8388608..-8000000)
        assertTrue("NaN sample must clamp safely near 0, got $nanGuarded", nanGuarded in -2..2)
    }

    @Test
    fun pcm24BitBypass_outputsBitExact24BitLittleEndian() {
        val processor = AudiophileFloatAudioProcessor()
        processor.updateDspConfig(DspConfig(bypass = true))
        processor.setRequestedOutputEncoding(C.ENCODING_PCM_24BIT)
        val outFormat = processor.configure(AudioFormat(44100, 2, C.ENCODING_PCM_24BIT))
        processor.flush()

        assertEquals(C.ENCODING_PCM_24BIT, outFormat.encoding)
        assertEquals(PipelineOutputMode.DIRECT_PCM_24BIT, processor.activeOutputMode)

        val rawBytes = byteArrayOf(0x12, 0x34, 0x56, 0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte())
        val input = ByteBuffer.allocateDirect(rawBytes.size).order(ByteOrder.nativeOrder())
        input.put(rawBytes)
        input.flip()

        processor.queueInput(input)
        val out = processor.output
        assertEquals(rawBytes.size, out.remaining())
        val actual = ByteArray(rawBytes.size)
        out.get(actual)
        assertTrue(rawBytes.contentEquals(actual))
    }

    @Test
    fun pcm24BitPackedOutput_zeroAllocationAfterWarmup() {
        val processor = AudiophileFloatAudioProcessor()
        val bands = DspDefaults.defaultBands(floatArrayOf(3f, 0f, -2f, 0f, 0f, 4f, 0f, 0f, 0f, 0f))
        processor.updateDspConfig(DspConfig(bypass = false, bands = bands))
        processor.setRequestedOutputEncoding(C.ENCODING_PCM_24BIT)
        processor.configure(AudioFormat(44100, 2, C.ENCODING_PCM_FLOAT))
        processor.flush()

        val frames = 512
        val input = ByteBuffer.allocateDirect(frames * 2 * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until frames * 2) {
            input.putFloat(0.25f * sin(2.0 * PI * i / 64.0).toFloat())
        }

        // Warmup call allocates the internal direct output buffer once
        input.position(0)
        processor.queueInput(input)
        val warmupOut = processor.output
        val warmupCapacity = warmupOut.capacity()

        val allocationBeanAndMethod = runCatching {
            val mf = Class.forName("java.lang.management.ManagementFactory")
            val bean = mf.getMethod("getThreadMXBean").invoke(null)
            val method = bean.javaClass.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
            method.isAccessible = true
            bean to method
        }.getOrNull()

        val tid = Thread.currentThread().id
        val beforeBytes = (allocationBeanAndMethod?.let { (bean, method) ->
            method.invoke(bean, tid) as? Long
        }) ?: -1L

        for (iter in 0 until 20) {
            input.position(0)
            processor.queueInput(input)
            val out = processor.output
            assertTrue("Expected BaseAudioProcessor to reuse direct ByteBuffer", out === warmupOut)
            assertEquals(warmupCapacity, out.capacity())
            assertEquals(frames * 2 * 3, out.remaining())
        }

        val afterBytes = (allocationBeanAndMethod?.let { (bean, method) ->
            method.invoke(bean, tid) as? Long
        }) ?: -1L
        if (beforeBytes >= 0L && afterBytes >= 0L) {
            assertEquals("Expected zero heap allocations in queueInput hot loop", 0L, afterBytes - beforeBytes)
        }
    }

    @Test
    fun floatDspKernel_parityWithAudiophileProcessor_producesIdenticalOutput() {
        val bands = DspDefaults.defaultBands(floatArrayOf(4.5f, 2.0f, -3.0f, 0f, 1.5f, 3.0f, 0f, -2.0f, 1.0f, 0f))
        val cfg = DspConfig(
            bypass = false,
            preampDb = -2.0f,
            autoPreamp = false,
            limiterEnabled = true,
            crossfeedLevel = CrossfeedLevel.LOW,
            stereoBalance = -0.2f,
            replayGainMode = ReplayGainMode.OFF,
            bands = bands
        )

        val processor = AudiophileFloatAudioProcessor()
        processor.updateDspConfig(cfg)
        processor.setRequestedOutputEncoding(C.ENCODING_PCM_FLOAT)
        processor.configure(AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT))
        processor.flush()

        val kernel = FloatDspKernel(useReplayGain = false)
        kernel.updateDspConfig(cfg)
        kernel.configure(sampleRateHz = 48000, channelCount = 2)

        val frames = 512
        val inputBuf = ByteBuffer.allocateDirect(frames * 2 * 4).order(ByteOrder.nativeOrder())
        val kernelSamples = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val l = (0.45 * sin(2.0 * PI * 440.0 * i / 48000.0)).toFloat()
            val r = (0.35 * sin(2.0 * PI * 1200.0 * i / 48000.0)).toFloat()
            inputBuf.putFloat(l)
            inputBuf.putFloat(r)
            kernelSamples[i * 2] = l
            kernelSamples[i * 2 + 1] = r
        }
        inputBuf.flip()

        processor.queueInput(inputBuf)
        val processorOut = processor.output
        kernel.processInterleavedFloatInPlace(kernelSamples, frames, 2)

        assertEquals(frames * 2 * 4, processorOut.remaining())
        for (i in 0 until frames * 2) {
            assertEquals("Mismatch at sample $i", processorOut.getFloat(), kernelSamples[i], 0.0f)
        }
    }

    @Test
    fun biquadUnityForZeroGainPeaking() {
        val coeffs = BiquadCoefficients.compute(
            EqBandConfig(0, 1000.0, gainDb = 0.0f, q = 1.41f, filterType = EqFilterType.PEAKING),
            44100
        )
        assertEquals(1.0, coeffs.b0, 1e-12)
        assertEquals(0.0, coeffs.b1, 1e-12)
        assertEquals(0.0, coeffs.b2, 1e-12)
        assertEquals(0.0, coeffs.a1, 1e-12)
        assertEquals(0.0, coeffs.a2, 1e-12)
    }

    @Test
    fun track1Eof_thenNextTrackStart_resetsEndedStateAndOutputsOnlyTrack2Samples() {
        val processor = AudiophileFloatAudioProcessor()
        processor.updateDspConfig(DspConfig(bypass = true))
        processor.setRequestedOutputEncoding(C.ENCODING_PCM_FLOAT)
        processor.configure(AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT))
        processor.flush()

        // Track 1: two stereo frames.
        val track1 = ByteBuffer.allocateDirect(2 * 2 * 4).order(ByteOrder.nativeOrder())
        track1.putFloat(0.25f).putFloat(-0.25f)
        track1.putFloat(0.5f).putFloat(-0.5f)
        track1.flip()
        processor.queueInput(track1)
        val track1Out = processor.output
        assertEquals(16, track1Out.remaining())
        track1Out.position(track1Out.limit())

        // Track 1 reaches EOS and is fully drained.
        processor.queueEndOfStream()
        assertTrue(processor.isEnded)
        assertFalse(processor.output.hasRemaining())

        // Track boundary reset used by AudiophileAudioSink before track 2 frames.
        processor.prepareForNextTrack()
        assertFalse(processor.isEnded)

        // Track 2: one stereo frame. Output must contain only track 2 samples.
        val track2 = ByteBuffer.allocateDirect(2 * 4).order(ByteOrder.nativeOrder())
        track2.putFloat(0.75f).putFloat(-0.75f)
        track2.flip()
        processor.queueInput(track2)
        val track2Out = processor.output
        assertEquals(8, track2Out.remaining())
        assertEquals(0.75f, track2Out.getFloat(), 0.0f)
        assertEquals(-0.75f, track2Out.getFloat(), 0.0f)
        assertFalse(track2Out.hasRemaining())
    }

    private fun run1kHzSineThroughSingleBand(gainDb: Float, preampDb: Float, limiter: Boolean): Double {
        val processor = AudiophileFloatAudioProcessor()
        val bands = DspDefaults.defaultBands().toMutableList()
        bands[5] = EqBandConfig(5, 1000.0, gainDb = gainDb, q = 1.41f, filterType = EqFilterType.PEAKING)
        processor.updateDspConfig(
            DspConfig(
                bypass = false,
                preampDb = preampDb,
                autoPreamp = false,
                limiterEnabled = limiter,
                replayGainMode = ReplayGainMode.OFF,
                bands = bands
            )
        )
        processor.setRequestedOutputEncoding(C.ENCODING_PCM_FLOAT)
        processor.configure(AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT))
        processor.flush()

        val frames = 1024
        val input = ByteBuffer.allocateDirect(frames * 2 * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) {
            val s = (0.2 * sin(2.0 * PI * 1000.0 * i / 48000.0)).toFloat()
            input.putFloat(s)
            input.putFloat(s)
        }
        input.flip()

        processor.queueInput(input)
        val out = processor.output
        var sumSq = 0.0
        var count = 0
        while (out.hasRemaining()) {
            val v = out.getFloat()
            assertFalse(v.isNaN())
            assertFalse(v.isInfinite())
            sumSq += v * v
            count++
        }
        return sqrt(sumSq / count)
    }
}
