package id.rovadap.core.audio.pipeline

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor.AudioFormat as ProcessorAudioFormat
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import id.rovadap.core.audio.device.AudioDeviceInfoMapper
import id.rovadap.core.audio.device.OutputDeviceDescriptor
import id.rovadap.core.model.AudioOutputPath
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Custom AudioSink wrapper around DefaultAudioSink that ensures:
 * 1. Full-precision 16/24/32-bit/float PCM reaches AudiophileFloatAudioProcessor BEFORE
 *    DefaultAudioSink's internal ToInt16PcmAudioProcessor / ToFloatPcmAudioProcessor.
 * 2. When USB 24-bit Output is enabled and the active output route is a USB Audio / USB DAC
 *    device supporting ENCODING_PCM_24BIT_PACKED, opens an explicit AudioTrack with
 *    AudioFormat.ENCODING_PCM_24BIT_PACKED.
 * 3. For 3.5mm wired jack, speaker, Bluetooth, or if USB 24-bit is unsupported/fails,
 *    automatically uses DefaultAudioSink (MIXER 32-BIT FLOAT -> MIXER 16-BIT TPDF).
 * 4. Gapless encoderDelay / encoderPadding frame trimming runs cleanly before the DSP.
 */
@OptIn(UnstableApi::class)
class AudiophileAudioSink(
    context: Context?,
    private val delegate: AudioSink,
    private val processor: AudiophileFloatAudioProcessor,
    private val isDirectPcmPreferred: () -> Boolean = { true }
) : ForwardingAudioSink(delegate) {

    private enum class ActiveMode {
        NONE,
        DIRECT_PCM_24BIT,
        DELEGATE
    }

    private data class SinkConfigureRequest(
        val inputFormat: Format,
        val specifiedBufferSize: Int,
        val outputChannels: IntArray?
    )

    private val audioManager by lazy {
        context?.applicationContext?.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    private var listener: AudioSink.Listener? = null
    private var activeMode: ActiveMode = ActiveMode.NONE
    private var processingActive = false
    private var pendingProcessedBuffer: ByteBuffer? = null
    private val trimmer = PcmFrameTrimmer()

    private var currentAudioAttributes: AudioAttributes = AudioAttributes.DEFAULT
    private var audioSessionId: Int = C.AUDIO_SESSION_ID_UNSET
    private var auxEffectInfo: AuxEffectInfo = AuxEffectInfo(AuxEffectInfo.NO_AUX_EFFECT_ID, 0f)
    private var preferredDevice: AudioDeviceInfo? = null
    private var playbackParameters: PlaybackParameters = PlaybackParameters.DEFAULT
    private var skipSilenceEnabled: Boolean = false
    private var volume: Float = 1.0f

    // Direct 24-bit AudioTrack state
    private var directTrack: AudioTrack? = null
    private var directSampleRate: Int = 0
    private var directChannelCount: Int = 0
    private var directChannelConfig: Int = 0
    private var directBufferSizeBytes: Int = 0
    private var directOutputFrameSize: Int = 0
    private var directInputFormat: Format? = null
    private var directPlaying: Boolean = false
    private var isPlaying: Boolean = false
    private var handledEndOfStream: Boolean = false
    private var stoppedForEndOfStream: Boolean = false
    private var notifiedTrackInitialized: Boolean = false

    private var submittedFrames: Long = 0L
    private var writtenBytes: Long = 0L
    private var writtenFrames: Long = 0L
    private var startMediaTimeUs: Long = 0L
    private var startMediaTimeUsNeedsInit: Boolean = true
    private var startMediaTimeUsNeedsSync: Boolean = false
    private var lastRawHeadPosition: Long = 0L
    private var headPositionWrapCount: Long = 0L
    private var lastUnderrunCount: Int = 0
    private var lastFeedElapsedMs: Long = 0L
    private val audioTimestamp = AudioTimestamp()

    private var pendingConfigureAfterDrain: SinkConfigureRequest? = null
    private var delegateEndOfStreamTriggeredForDrain: Boolean = false
    private var processorEosQueued: Boolean = false
    private var delegateEosTriggered: Boolean = false

    override fun setListener(listener: AudioSink.Listener) {
        this.listener = listener
        delegate.setListener(listener)
    }

    override fun setAudioAttributes(audioAttributes: AudioAttributes) {
        val changed = this.currentAudioAttributes != audioAttributes
        this.currentAudioAttributes = audioAttributes
        delegate.setAudioAttributes(audioAttributes)
        if (changed && activeMode == ActiveMode.DIRECT_PCM_24BIT) {
            releaseDirectTrack(notifyReleased = true)
            activeMode = ActiveMode.NONE
            DspEngineHolder.isDirectPcm24BitActive = false
            DspEngineHolder.notifyPipelineChanged()
        }
    }

    override fun getAudioAttributes(): AudioAttributes = currentAudioAttributes

    override fun setAudioSessionId(audioSessionId: Int) {
        val changed = this.audioSessionId != audioSessionId
        this.audioSessionId = audioSessionId
        delegate.setAudioSessionId(audioSessionId)
        if (changed && activeMode == ActiveMode.DIRECT_PCM_24BIT) {
            releaseDirectTrack(notifyReleased = true)
            activeMode = ActiveMode.NONE
            DspEngineHolder.isDirectPcm24BitActive = false
            DspEngineHolder.notifyPipelineChanged()
        }
    }

    override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) {
        this.auxEffectInfo = auxEffectInfo
        delegate.setAuxEffectInfo(auxEffectInfo)
    }

    override fun setPreferredDevice(audioDeviceInfo: AudioDeviceInfo?) {
        this.preferredDevice = audioDeviceInfo
        delegate.setPreferredDevice(audioDeviceInfo)
        directTrack?.setPreferredDevice(audioDeviceInfo)
    }

    override fun setVolume(volume: Float) {
        this.volume = volume
        delegate.setVolume(volume)
        directTrack?.setVolume(volume)
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        this.playbackParameters = playbackParameters
        delegate.setPlaybackParameters(playbackParameters)
    }

    override fun getPlaybackParameters(): PlaybackParameters {
        return if (activeMode == ActiveMode.DIRECT_PCM_24BIT) {
            PlaybackParameters.DEFAULT
        } else {
            delegate.getPlaybackParameters()
        }
    }

    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
        this.skipSilenceEnabled = skipSilenceEnabled
        delegate.setSkipSilenceEnabled(skipSilenceEnabled)
    }

    override fun getSkipSilenceEnabled(): Boolean {
        return if (activeMode == ActiveMode.DIRECT_PCM_24BIT) {
            false
        } else {
            delegate.getSkipSilenceEnabled()
        }
    }

    override fun configure(
        inputFormat: Format,
        specifiedBufferSize: Int,
        outputChannels: IntArray?
    ) {
        val request = SinkConfigureRequest(inputFormat, specifiedBufferSize, outputChannels)
        if (activeMode == ActiveMode.DIRECT_PCM_24BIT && directTrack != null) {
            val wantDirect = canUseDirect24Bit(inputFormat)
            if (wantDirect &&
                inputFormat.sampleRate == directSampleRate &&
                inputFormat.channelCount == directChannelCount
            ) {
                // Gapless same-format track transition: reuse the AudioTrack but clear
                // all per-track end-of-stream/drain flags before the next track's frames.
                pendingConfigureAfterDrain = null
                delegateEndOfStreamTriggeredForDrain = false
                configureDirectProcessorAndTrimmer(inputFormat)
                handledEndOfStream = false
                stoppedForEndOfStream = false
                startMediaTimeUsNeedsSync = true
                if (directPlaying) {
                    val track = directTrack
                    if (track != null && track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        try {
                            track.play()
                        } catch (_: Throwable) {
                        }
                    }
                }
                return
            }
            if (hasPendingData()) {
                pendingConfigureAfterDrain = request
                return
            }
            releaseDirectTrack(notifyReleased = true)
        } else if (activeMode == ActiveMode.DELEGATE && delegate.hasPendingData()) {
            pendingConfigureAfterDrain = request
            delegateEndOfStreamTriggeredForDrain = false
            return
        }

        pendingConfigureAfterDrain = null
        delegateEndOfStreamTriggeredForDrain = false
        applyConfigure(request)
    }

    private fun applyConfigure(request: SinkConfigureRequest) {
        val inputFormat = request.inputFormat
        pendingProcessedBuffer = null
        processorEosQueued = false
        delegateEosTriggered = false
        delegateEndOfStreamTriggeredForDrain = false
        trimmer.finishTrack()

        val isSupportedLinearPcm = MimeTypes.AUDIO_RAW == inputFormat.sampleMimeType &&
            (inputFormat.pcmEncoding == C.ENCODING_PCM_16BIT ||
                inputFormat.pcmEncoding == C.ENCODING_PCM_24BIT ||
                inputFormat.pcmEncoding == C.ENCODING_PCM_32BIT ||
                inputFormat.pcmEncoding == C.ENCODING_PCM_FLOAT)

        if (!isSupportedLinearPcm) {
            releaseDirectTrack(notifyReleased = true)
            processingActive = false
            activeMode = ActiveMode.DELEGATE
            DspEngineHolder.isDirectPcm24BitActive = false
            delegate.configure(inputFormat, request.specifiedBufferSize, request.outputChannels)
            if (isPlaying) delegate.play()
            DspEngineHolder.notifyPipelineChanged()
            return
        }

        if (canUseDirect24Bit(inputFormat) && tryOpenDirect24BitTrack(inputFormat, request.specifiedBufferSize)) {
            configureDirectProcessorAndTrimmer(inputFormat)
            activeMode = ActiveMode.DIRECT_PCM_24BIT
            DspEngineHolder.isDirectPcm24BitActive = true
            DspEngineHolder.notifyPipelineChanged()
            return
        }

        configureDelegateFallback(inputFormat, request.specifiedBufferSize, request.outputChannels)
        DspEngineHolder.notifyPipelineChanged()
    }

    private fun configureDirectProcessorAndTrimmer(inputFormat: Format) {
        processingActive = true
        directInputFormat = inputFormat
        val bytesPerFrame = Util.getPcmFrameSize(inputFormat.pcmEncoding, inputFormat.channelCount)
        trimmer.reset(
            bytesPerFrame = bytesPerFrame,
            encoderDelayFrames = inputFormat.encoderDelay,
            encoderPaddingFrames = inputFormat.encoderPadding
        )
        val processorInFormat = ProcessorAudioFormat(
            inputFormat.sampleRate,
            inputFormat.channelCount,
            inputFormat.pcmEncoding
        )
        processor.setRequestedOutputEncoding(C.ENCODING_PCM_24BIT)
        processor.configure(processorInFormat)
        processor.flush()
        processorEosQueued = false
    }

    private fun configureDelegateFallback(
        inputFormat: Format,
        specifiedBufferSize: Int,
        outputChannels: IntArray?
    ) {
        releaseDirectTrack(notifyReleased = true)
        processingActive = true
        activeMode = ActiveMode.DELEGATE
        DspEngineHolder.isDirectPcm24BitActive = false

        val bytesPerFrame = Util.getPcmFrameSize(inputFormat.pcmEncoding, inputFormat.channelCount)
        trimmer.reset(
            bytesPerFrame = bytesPerFrame,
            encoderDelayFrames = inputFormat.encoderDelay,
            encoderPaddingFrames = inputFormat.encoderPadding
        )
        val processorInFormat = ProcessorAudioFormat(
            inputFormat.sampleRate,
            inputFormat.channelCount,
            inputFormat.pcmEncoding
        )
        processorEosQueued = false

        val floatFormat = inputFormat.buildUpon()
            .setPcmEncoding(C.ENCODING_PCM_FLOAT)
            .setEncoderDelay(0)
            .setEncoderPadding(0)
            .build()

        var configured = false
        if (delegate.supportsFormat(floatFormat)) {
            try {
                processor.setRequestedOutputEncoding(C.ENCODING_PCM_FLOAT)
                processor.configure(processorInFormat)
                processor.flush()
                delegate.configure(floatFormat, specifiedBufferSize, outputChannels)
                configured = true
            } catch (_: AudioSink.ConfigurationException) {
                configured = false
            }
        }

        if (!configured) {
            val pcm16Format = inputFormat.buildUpon()
                .setPcmEncoding(C.ENCODING_PCM_16BIT)
                .setEncoderDelay(0)
                .setEncoderPadding(0)
                .build()
            processor.setRequestedOutputEncoding(C.ENCODING_PCM_16BIT)
            processor.configure(processorInFormat)
            processor.flush()
            delegate.configure(pcm16Format, specifiedBufferSize, outputChannels)
        }
        if (isPlaying) delegate.play()
        DspEngineHolder.notifyPipelineChanged()
    }

    private fun canUseDirect24Bit(inputFormat: Format): Boolean {
        if (!isDirectPcmPreferred()) return false
        if (playbackParameters != PlaybackParameters.DEFAULT || skipSilenceEnabled) return false
        if (MimeTypes.AUDIO_RAW != inputFormat.sampleMimeType) return false
        if (inputFormat.sampleRate <= 0 || inputFormat.channelCount <= 0) return false
        val usbDevice = findActiveUsbDacDevice() ?: return false
        val channelConfig = Util.getAudioTrackChannelConfig(inputFormat.channelCount)
        if (channelConfig == android.media.AudioFormat.CHANNEL_INVALID) return false
        val minBuf = AudioTrack.getMinBufferSize(
            inputFormat.sampleRate,
            channelConfig,
            android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED
        )
        if (minBuf <= 0) return false
        return isDirect24BitSupported(inputFormat.sampleRate, channelConfig) ||
            usbDeviceSupports24BitPacked(usbDevice, inputFormat.sampleRate)
    }

    private fun findActiveUsbDacDevice(): AudioDeviceInfo? {
        val pref = preferredDevice
        if (pref != null) {
            return if (isUsbDacDeviceType(pref.type)) pref else null
        }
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
        val route = AudioDeviceInfoMapper.mapDescriptors(descriptors)
        if (route.outputPath != AudioOutputPath.USB_DAC) return null
        return devices.firstOrNull { isUsbDacDeviceType(it.type) }
    }

    private fun isUsbDacDeviceType(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET
    }

    private fun usbDeviceSupports24BitPacked(device: AudioDeviceInfo, sampleRateHz: Int): Boolean {
        val has24BitPacked = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            device.encodings.any { it == android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED }
        } else {
            false
        }
        if (!has24BitPacked) return false
        val rates = device.sampleRates
        return rates.isEmpty() || rates.any { it == sampleRateHz }
    }

    private fun isDirect24BitSupported(sampleRateHz: Int, channelMask: Int): Boolean {
        return try {
            val androidFormat = android.media.AudioFormat.Builder()
                .setSampleRate(sampleRateHz)
                .setChannelMask(channelMask)
                .setEncoding(android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED)
                .build()
            val androidAttrs = toAndroidAudioAttributes(currentAudioAttributes)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                AudioManager.getDirectPlaybackSupport(androidFormat, androidAttrs) !=
                    AudioManager.DIRECT_PLAYBACK_NOT_SUPPORTED
            } else {
                @Suppress("DEPRECATION")
                AudioTrack.isDirectPlaybackSupported(androidFormat, androidAttrs)
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun tryOpenDirect24BitTrack(inputFormat: Format, specifiedBufferSize: Int): Boolean {
        val sampleRate = inputFormat.sampleRate
        val channelCount = inputFormat.channelCount
        val channelConfig = Util.getAudioTrackChannelConfig(channelCount)
        if (channelConfig == android.media.AudioFormat.CHANNEL_INVALID) return false

        val outputFrameSize = 3 * channelCount
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            channelConfig,
            android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED
        )
        if (minBuf <= 0) return false

        val desiredBytes = ((sampleRate.toLong() * DIRECT_BUFFER_DURATION_US) / C.MICROS_PER_SECOND).toInt() *
            outputFrameSize
        val rawBuf = if (specifiedBufferSize != Format.NO_VALUE && specifiedBufferSize > minBuf) {
            specifiedBufferSize
        } else {
            maxOf(minBuf, desiredBytes)
        }
        val alignedBuf = ((rawBuf + outputFrameSize - 1) / outputFrameSize) * outputFrameSize

        return try {
            val androidFormat = android.media.AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(channelConfig)
                .setEncoding(android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED)
                .build()
            val androidAttrs = toAndroidAudioAttributes(currentAudioAttributes)
            val builder = AudioTrack.Builder()
                .setAudioAttributes(androidAttrs)
                .setAudioFormat(androidFormat)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(alignedBuf)
            if (audioSessionId != C.AUDIO_SESSION_ID_UNSET) {
                builder.setSessionId(audioSessionId)
            }
            val track = builder.build()
            if (track.state != AudioTrack.STATE_INITIALIZED ||
                track.format.encoding != android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED
            ) {
                track.release()
                return false
            }
            preferredDevice?.let { track.setPreferredDevice(it) }
            track.setVolume(volume)
            if (directPlaying) {
                track.play()
            }

            directTrack = track
            directSampleRate = sampleRate
            directChannelCount = channelCount
            directChannelConfig = channelConfig
            directBufferSizeBytes = alignedBuf
            directOutputFrameSize = outputFrameSize
            resetDirectPositionState()
            lastUnderrunCount = track.underrunCount
            lastFeedElapsedMs = SystemClock.elapsedRealtime()
            notifiedTrackInitialized = true
            listener?.onAudioTrackInitialized(buildDirectAudioTrackConfig())
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun buildDirectAudioTrackConfig(): AudioSink.AudioTrackConfig {
        return AudioSink.AudioTrackConfig(
            /* encoding = */ C.ENCODING_PCM_24BIT,
            /* sampleRate = */ directSampleRate,
            /* channelConfig = */ directChannelConfig,
            /* tunneling = */ false,
            /* offload = */ false,
            /* bufferSize = */ directBufferSizeBytes
        )
    }

    private fun resetDirectPositionState() {
        submittedFrames = 0L
        writtenBytes = 0L
        writtenFrames = 0L
        startMediaTimeUs = 0L
        startMediaTimeUsNeedsInit = true
        startMediaTimeUsNeedsSync = false
        lastRawHeadPosition = 0L
        headPositionWrapCount = 0L
        handledEndOfStream = false
        stoppedForEndOfStream = false
    }

    private fun releaseDirectTrack(notifyReleased: Boolean) {
        val track = directTrack ?: return
        directTrack = null
        try {
            track.pause()
            track.flush()
        } catch (_: Throwable) {
        }
        try {
            track.release()
        } catch (_: Throwable) {
        }
        if (notifyReleased && notifiedTrackInitialized) {
            notifiedTrackInitialized = false
            listener?.onAudioTrackReleased(buildDirectAudioTrackConfig())
        }
        directInputFormat = null
        resetDirectPositionState()
    }

    override fun play() {
        isPlaying = true
        directPlaying = true
        if (activeMode == ActiveMode.DIRECT_PCM_24BIT) {
            directTrack?.let { track ->
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play()
                }
            }
        } else {
            delegate.play()
        }
    }

    override fun pause() {
        isPlaying = false
        directPlaying = false
        if (activeMode == ActiveMode.DIRECT_PCM_24BIT) {
            directTrack?.let { track ->
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
            }
        } else {
            delegate.pause()
        }
    }

    override fun handleDiscontinuity() {
        // ExoPlayer calls this on the first sample of a new stream/track. Discard the
        // previous track's held padding and reset the shared processor's EOS state so
        // the new track never plays stale frames or re-enters a draining state.
        pendingProcessedBuffer = null
        trimmer.finishTrack()
        if (processingActive) {
            processor.prepareForNextTrack()
        }
        processorEosQueued = false
        if (activeMode == ActiveMode.DIRECT_PCM_24BIT) {
            handledEndOfStream = false
            stoppedForEndOfStream = false
            startMediaTimeUsNeedsSync = true
        } else {
            delegate.handleDiscontinuity()
            if (isPlaying) delegate.play()
        }
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int
    ): Boolean {
        val pending = pendingConfigureAfterDrain
        if (pending != null) {
            if (activeMode == ActiveMode.DIRECT_PCM_24BIT) {
                playPendingDirectData()
                if (hasPendingData()) return false
                releaseDirectTrack(notifyReleased = true)
            } else if (activeMode == ActiveMode.DELEGATE) {
                if (!delegateEndOfStreamTriggeredForDrain) {
                    delegate.playToEndOfStream()
                    delegateEndOfStreamTriggeredForDrain = true
                }
                if (delegate.hasPendingData()) return false
                delegate.reset()
                if (isPlaying) delegate.play()
            }
            pendingConfigureAfterDrain = null
            delegateEndOfStreamTriggeredForDrain = false
            delegateEosTriggered = false
            applyConfigure(pending)
        }

        // A new stream started without configure/flush after the sink reached EOS.
        // DefaultAudioSink leaves its AudioTrack stopped in that state (a new track only
        // plays after a manual pause/play), and our processor still has inputEnded set.
        // Flush both sides cleanly so the next track starts immediately.
        if (processorEosQueued || delegateEosTriggered) {
            pendingProcessedBuffer = null
            trimmer.finishTrack()
            if (activeMode == ActiveMode.DIRECT_PCM_24BIT) {
                if (processingActive) processor.prepareForNextTrack()
                processorEosQueued = false
                handledEndOfStream = false
                stoppedForEndOfStream = false
                startMediaTimeUsNeedsSync = true
            } else if (activeMode == ActiveMode.DELEGATE) {
                if (delegateEosTriggered) {
                    delegate.flush()
                    delegateEosTriggered = false
                    if (isPlaying) delegate.play()
                }
                if (processingActive) processor.prepareForNextTrack()
                processorEosQueued = false
            }
        }

        if (!processingActive) {
            return delegate.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }

        if (activeMode == ActiveMode.DIRECT_PCM_24BIT) {
            return handleDirectBuffer(buffer, presentationTimeUs)
        }

        var out = pendingProcessedBuffer
        if (out == null || !out.hasRemaining()) {
            if (buffer.hasRemaining()) {
                val trimmed = trimmer.process(buffer)
                if (trimmed != null && trimmed.hasRemaining()) {
                    processor.queueInput(trimmed)
                    out = processor.output
                } else {
                    out = null
                }
            } else {
                out = null
            }
            pendingProcessedBuffer = out
        }

        if (out == null || !out.hasRemaining()) {
            pendingProcessedBuffer = null
            return true
        }

        val consumed = delegate.handleBuffer(out, presentationTimeUs, encodedAccessUnitCount)
        if (!out.hasRemaining()) {
            pendingProcessedBuffer = null
        }
        return consumed && !buffer.hasRemaining()
    }

    private fun handleDirectBuffer(buffer: ByteBuffer, presentationTimeUs: Long): Boolean {
        val track = directTrack
        if (track == null) {
            val fmt = directInputFormat
            if (fmt != null) {
                configureDelegateFallback(fmt, Format.NO_VALUE, null)
                return handleBuffer(buffer, presentationTimeUs, 1)
            }
            return false
        }

        if (startMediaTimeUsNeedsInit) {
            startMediaTimeUs = maxOf(0L, presentationTimeUs)
            startMediaTimeUsNeedsInit = false
            startMediaTimeUsNeedsSync = false
        } else if (buffer.hasRemaining() && (pendingProcessedBuffer == null || !pendingProcessedBuffer!!.hasRemaining())) {
            val expectedUs = startMediaTimeUs +
                (submittedFrames * C.MICROS_PER_SECOND) / directSampleRate.coerceAtLeast(1)
            if (!startMediaTimeUsNeedsSync && abs(expectedUs - presentationTimeUs) > 200_000L) {
                listener?.onAudioSinkError(
                    AudioSink.UnexpectedDiscontinuityException(presentationTimeUs, expectedUs)
                )
                startMediaTimeUsNeedsSync = true
            }
            if (startMediaTimeUsNeedsSync) {
                val adjustmentUs = presentationTimeUs - expectedUs
                startMediaTimeUs += adjustmentUs
                startMediaTimeUsNeedsSync = false
                if (adjustmentUs != 0L) {
                    listener?.onPositionDiscontinuity()
                }
            }
        }

        var out = pendingProcessedBuffer
        if (out == null || !out.hasRemaining()) {
            if (buffer.hasRemaining()) {
                val inputFmt = directInputFormat
                val inBytesPerFrame = if (inputFmt != null) {
                    Util.getPcmFrameSize(inputFmt.pcmEncoding, inputFmt.channelCount)
                } else {
                    0
                }
                val trimmed = trimmer.process(buffer)
                if (trimmed != null && trimmed.hasRemaining()) {
                    if (inBytesPerFrame > 0) {
                        submittedFrames += trimmed.remaining() / inBytesPerFrame
                    }
                    processor.queueInput(trimmed)
                    out = processor.output
                } else {
                    out = null
                }
            } else {
                out = null
            }
            pendingProcessedBuffer = out
        }

        if (out == null || !out.hasRemaining()) {
            pendingProcessedBuffer = null
            return true
        }

        val written = writeNonBlockingDirect(track, out)
        if (written < 0) {
            val fmt = directInputFormat
            if (written == AudioTrack.ERROR_DEAD_OBJECT && fmt != null && writtenBytes == 0L) {
                configureDelegateFallback(fmt, Format.NO_VALUE, null)
                return false
            }
            throw AudioSink.WriteException(
                written,
                directInputFormat ?: Format.Builder().build(),
                /* isRecoverable = */ written == AudioTrack.ERROR_DEAD_OBJECT
            )
        }

        if (!out.hasRemaining()) {
            pendingProcessedBuffer = null
        }
        return !out.hasRemaining() && !buffer.hasRemaining()
    }

    private fun writeNonBlockingDirect(track: AudioTrack, out: ByteBuffer): Int {
        if (directPlaying && track.playState != AudioTrack.PLAYSTATE_PLAYING) {
            track.play()
        }
        val bytesBefore = out.remaining()
        val result = track.write(out, bytesBefore, AudioTrack.WRITE_NON_BLOCKING)
        val nowMs = SystemClock.elapsedRealtime()
        if (result < 0) {
            return result
        }
        if (result > 0) {
            writtenBytes += result
            if (directOutputFrameSize > 0) {
                writtenFrames = writtenBytes / directOutputFrameSize
            }
            lastFeedElapsedMs = nowMs
        }
        checkDirectUnderrun(track, nowMs)
        return result
    }

    private fun checkDirectUnderrun(track: AudioTrack, nowMs: Long) {
        val currentUnderruns = track.underrunCount
        if (currentUnderruns > lastUnderrunCount) {
            lastUnderrunCount = currentUnderruns
            val bufferMs = if (directSampleRate > 0 && directOutputFrameSize > 0) {
                ((directBufferSizeBytes / directOutputFrameSize) * 1000L) / directSampleRate
            } else {
                0L
            }
            val elapsedSinceFeed = (nowMs - lastFeedElapsedMs).coerceAtLeast(0L)
            listener?.onUnderrun(directBufferSizeBytes, bufferMs, elapsedSinceFeed)
        }
    }

    override fun playToEndOfStream() {
        // Trailing encoder-padding frames still held by the trimmer belong to the ended
        // track; drop them so they are never emitted as the start of the next track.
        trimmer.finishTrack()
        if (activeMode == ActiveMode.DIRECT_PCM_24BIT) {
            if (handledEndOfStream) return
            if (processingActive && !processorEosQueued) {
                processor.queueEndOfStream()
                processorEosQueued = true
            }
            handledEndOfStream = true
            playPendingDirectData()
            return
        }
        if (processingActive && !processorEosQueued) {
            processor.queueEndOfStream()
            processorEosQueued = true
        }
        delegateEosTriggered = true
        delegate.playToEndOfStream()
    }

    private fun playPendingDirectData() {
        val track = directTrack ?: return
        val pending = pendingProcessedBuffer
        if (pending != null && pending.hasRemaining()) {
            writeNonBlockingDirect(track, pending)
            if (!pending.hasRemaining()) {
                pendingProcessedBuffer = null
            }
        }
        val procOut = processor.output
        if (pendingProcessedBuffer == null && procOut.hasRemaining()) {
            pendingProcessedBuffer = procOut
            writeNonBlockingDirect(track, procOut)
            if (!procOut.hasRemaining()) {
                pendingProcessedBuffer = null
            }
        }
        if (!stoppedForEndOfStream && pendingProcessedBuffer == null && writtenFrames > 0L) {
            try {
                track.stop()
            } catch (_: Throwable) {
            }
            stoppedForEndOfStream = true
        }
    }

    override fun isEnded(): Boolean {
        if (pendingProcessedBuffer?.hasRemaining() == true) return false
        return if (activeMode == ActiveMode.DIRECT_PCM_24BIT) {
            handledEndOfStream && !hasPendingData()
        } else {
            delegate.isEnded()
        }
    }

    override fun hasPendingData(): Boolean {
        if (pendingProcessedBuffer?.hasRemaining() == true) return true
        if (activeMode == ActiveMode.DIRECT_PCM_24BIT) {
            val track = directTrack ?: return false
            if (writtenFrames <= 0L) return false
            val headFrames = getPlaybackHeadFrames(track)
            return headFrames < writtenFrames
        }
        return delegate.hasPendingData()
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (activeMode != ActiveMode.DIRECT_PCM_24BIT) {
            return delegate.getCurrentPositionUs(sourceEnded)
        }
        val track = directTrack ?: return AudioSink.CURRENT_POSITION_NOT_SET
        if (startMediaTimeUsNeedsInit || directSampleRate <= 0) {
            return AudioSink.CURRENT_POSITION_NOT_SET
        }
        val headFrames = getPlaybackHeadFrames(track)
        val playedFrames = if (track.getTimestamp(audioTimestamp) && audioTimestamp.framePosition >= 0L) {
            val elapsedNs = if (directPlaying && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                (System.nanoTime() - audioTimestamp.nanoTime).coerceAtLeast(0L)
            } else {
                0L
            }
            val tsFrames = audioTimestamp.framePosition + (elapsedNs * directSampleRate) / 1_000_000_000L
            if (abs(tsFrames - headFrames) <= directSampleRate) tsFrames else headFrames
        } else {
            headFrames
        }
        val clampedFrames = playedFrames.coerceIn(0L, writtenFrames)
        val playedUs = (clampedFrames * C.MICROS_PER_SECOND) / directSampleRate
        return startMediaTimeUs + playedUs
    }

    private fun getPlaybackHeadFrames(track: AudioTrack): Long {
        val raw = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        if (lastRawHeadPosition > raw && (lastRawHeadPosition - raw) > (1L shl 31)) {
            headPositionWrapCount++
        }
        lastRawHeadPosition = raw
        return raw + (headPositionWrapCount shl 32)
    }

    override fun flush() {
        pendingProcessedBuffer = null
        trimmer.clearPending()
        processorEosQueued = false
        delegateEosTriggered = false
        delegateEndOfStreamTriggeredForDrain = false
        if (processingActive) {
            processor.flush()
        }
        if (activeMode == ActiveMode.DIRECT_PCM_24BIT) {
            directTrack?.let { track ->
                try {
                    track.pause()
                    track.flush()
                    lastUnderrunCount = track.underrunCount
                } catch (_: Throwable) {
                }
            }
            resetDirectPositionState()
            val pending = pendingConfigureAfterDrain
            if (pending != null) {
                pendingConfigureAfterDrain = null
                delegateEndOfStreamTriggeredForDrain = false
                releaseDirectTrack(notifyReleased = true)
                applyConfigure(pending)
            }
        } else {
            pendingConfigureAfterDrain = null
            delegateEndOfStreamTriggeredForDrain = false
            delegate.flush()
            if (isPlaying) delegate.play()
        }
    }

    override fun reset() {
        pendingProcessedBuffer = null
        pendingConfigureAfterDrain = null
        delegateEndOfStreamTriggeredForDrain = false
        processorEosQueued = false
        delegateEosTriggered = false
        trimmer.clearPending()
        processingActive = false
        directPlaying = false
        isPlaying = false
        DspEngineHolder.isDirectPcm24BitActive = false
        releaseDirectTrack(notifyReleased = true)
        activeMode = ActiveMode.NONE
        processor.reset()
        delegate.reset()
        DspEngineHolder.notifyPipelineChanged()
    }

    override fun release() {
        reset()
        delegate.release()
    }

    private fun toAndroidAudioAttributes(attrs: AudioAttributes): android.media.AudioAttributes {
        val media3Attrs = attrs.audioAttributesV21.audioAttributes
        return android.media.AudioAttributes.Builder()
            .setUsage(media3Attrs.usage)
            .setContentType(media3Attrs.contentType)
            .setFlags(media3Attrs.flags)
            .build()
    }

    companion object {
        private const val DIRECT_BUFFER_DURATION_US = 500_000L
    }
}
