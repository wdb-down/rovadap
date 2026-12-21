package id.rovadap.core.audio.pipeline

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import id.rovadap.core.model.DspConfig
import id.rovadap.core.model.PipelineOutputMode
import java.nio.ByteBuffer

/**
 * Zero-allocation 32-bit IEEE float AudioProcessor backed by [FloatDspKernel].
 *
 * Exact pipeline order when DSP is active:
 *   Input PCM (32-bit float)
 *     -> ReplayGain + Pre-Amp Gain
 *     -> 10-Band Parametric EQ (Biquad IIR Transposed Direct Form II, 64-bit Double)
 *     -> Crossfeed (BS2B-style low-pass cross-channel, optional)
 *     -> Stereo Balance (L/R attenuation)
 *     -> Soft Limiter (tanh soft-knee above -0.5 dBFS)
 *     -> Output (32-bit Float, 24-bit TPDF Packed, or 16-bit TPDF Dither)
 *
 * When Master DSP Bypass = ON, all processing blocks are skipped for bit-transparent output.
 */
@OptIn(UnstableApi::class)
class AudiophileFloatAudioProcessor : BaseAudioProcessor() {

    internal val kernel = FloatDspKernel(useReplayGain = true)

    @Volatile
    private var requestedOutputEncoding: Int = C.ENCODING_PCM_FLOAT

    @Volatile
    var isFloatPipelineActive: Boolean = false
        private set

    @Volatile
    var activeOutputMode: PipelineOutputMode = PipelineOutputMode.FLOAT_32BIT
        private set

    // Pre-allocated frame scratch buffer for multi-channel processing (up to 8 ch)
    private val frameSamples = FloatArray(FloatDspKernel.MAX_CHANNELS)

    fun setRequestedOutputEncoding(encoding: Int) {
        requestedOutputEncoding = when (encoding) {
            C.ENCODING_PCM_16BIT -> C.ENCODING_PCM_16BIT
            C.ENCODING_PCM_24BIT -> C.ENCODING_PCM_24BIT
            else -> C.ENCODING_PCM_FLOAT
        }
    }

    fun updateDspConfig(config: DspConfig) {
        kernel.updateDspConfig(config)
    }

    fun updateTrackReplayGain(trackGainDb: Float?, trackPeak: Float?) {
        kernel.updateTrackReplayGain(trackGainDb, trackPeak)
    }

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val encoding = inputAudioFormat.encoding
        if ((encoding != C.ENCODING_PCM_16BIT &&
                encoding != C.ENCODING_PCM_24BIT &&
                encoding != C.ENCODING_PCM_32BIT &&
                encoding != C.ENCODING_PCM_FLOAT) ||
            inputAudioFormat.channelCount !in 1..FloatDspKernel.MAX_CHANNELS
        ) {
            isFloatPipelineActive = false
            throw UnhandledAudioFormatException(inputAudioFormat)
        }

        kernel.configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)

        isFloatPipelineActive = true
        val outEncoding = requestedOutputEncoding
        activeOutputMode = when (outEncoding) {
            C.ENCODING_PCM_24BIT -> PipelineOutputMode.DIRECT_PCM_24BIT
            C.ENCODING_PCM_16BIT -> PipelineOutputMode.PCM_16BIT_TPDF
            else -> PipelineOutputMode.FLOAT_32BIT
        }

        return AudioFormat(
            inputAudioFormat.sampleRate,
            inputAudioFormat.channelCount,
            outEncoding
        )
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val inEncoding = inputAudioFormat.encoding
        val channels = inputAudioFormat.channelCount
        val bytesPerInputSample = when (inEncoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
            else -> return
        }

        val frameBytesIn = bytesPerInputSample * channels
        val frameCount = remaining / frameBytesIn
        if (frameCount <= 0) return

        val outEncoding = outputAudioFormat.encoding
        val outBytesPerSample = when (outEncoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            else -> 4
        }
        val outBuffer = replaceOutputBuffer(frameCount * channels * outBytesPerSample)

        kernel.pollPendingSnapshot()

        // Fast bit-transparent path when DSP Bypass = ON
        if (kernel.isBypassed) {
            if (remaining == frameCount * frameBytesIn &&
                ((outEncoding == C.ENCODING_PCM_FLOAT && inEncoding == C.ENCODING_PCM_FLOAT) ||
                    (outEncoding == C.ENCODING_PCM_24BIT && inEncoding == C.ENCODING_PCM_24BIT))
            ) {
                outBuffer.put(inputBuffer)
                outBuffer.flip()
                return
            }
            for (frame in 0 until frameCount) {
                for (ch in 0 until channels) {
                    val sample = readSampleAsFloat(inputBuffer, inEncoding)
                    writeOutputSample(outBuffer, sample, outEncoding)
                }
            }
            outBuffer.flip()
            return
        }

        for (frame in 0 until frameCount) {
            for (ch in 0 until channels) {
                frameSamples[ch] = readSampleAsFloat(inputBuffer, inEncoding)
            }
            kernel.processFrameInPlace(frameSamples, channels)
            for (ch in 0 until channels) {
                writeOutputSample(outBuffer, frameSamples[ch], outEncoding)
            }
        }

        outBuffer.flip()
    }

    override fun onFlush() {
        kernel.onFlush()
    }

    /**
     * Explicitly prepares the processor for the first frames of a new track after
     * an end-of-stream was queued. BaseAudioProcessor.flush() resets the internal
     * inputEnded flag and drops any stale output reference, then onFlush() resets
     * the DSP kernel streaming state.
     */
    fun prepareForNextTrack() {
        if (isActive) {
            flush()
        } else {
            kernel.onFlush()
        }
    }

    override fun onReset() {
        kernel.onReset()
        isFloatPipelineActive = false
    }

    private fun readSampleAsFloat(buf: ByteBuffer, encoding: Int): Float {
        return when (encoding) {
            C.ENCODING_PCM_16BIT -> buf.getShort() / 32768.0f
            C.ENCODING_PCM_24BIT -> {
                val b0 = buf.get().toInt() and 0xFF
                val b1 = buf.get().toInt() and 0xFF
                val b2 = buf.get().toInt()
                val intSample = (b2 shl 16) or (b1 shl 8) or b0
                intSample / 8388608.0f
            }
            C.ENCODING_PCM_32BIT -> (buf.getInt().toDouble() / 2147483648.0).toFloat()
            C.ENCODING_PCM_FLOAT -> buf.getFloat()
            else -> 0.0f
        }
    }

    private fun writeOutputSample(outBuffer: ByteBuffer, sample: Float, outEncoding: Int) {
        when (outEncoding) {
            C.ENCODING_PCM_16BIT -> outBuffer.putShort(kernel.floatToPcm16Tpdf(sample))
            C.ENCODING_PCM_24BIT -> kernel.writePcm24TpdfLittleEndian(outBuffer, sample)
            else -> outBuffer.putFloat(sample)
        }
    }

    companion object {
        const val MAX_BANDS = FloatDspKernel.MAX_BANDS
        const val MAX_CHANNELS = FloatDspKernel.MAX_CHANNELS
    }
}
