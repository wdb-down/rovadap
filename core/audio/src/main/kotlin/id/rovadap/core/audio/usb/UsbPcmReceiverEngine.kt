package id.rovadap.core.audio.usb

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import id.rovadap.core.audio.device.AudioOutputMonitor
import id.rovadap.core.audio.pipeline.DspEngineHolder
import id.rovadap.core.audio.pipeline.FloatDspKernel
import id.rovadap.core.model.AudioOutputRouteInfo
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Lossless PCM receiver engine for Micro-USB + `adb reverse`.
 *
 * Primary transport: Unix Abstract Socket `localabstract:rovadap_pcm` (AF_UNIX),
 * which bypasses Android's restricted-networking eBPF firewall (scrcpy-style).
 * Fallback: TCP loopback 127.0.0.1:<port> when LocalSocket is unavailable or
 * the user explicitly selects TCP mode.
 *
 * Reads the 16-byte "RDAP" handshake, buffers PCM into a zero-allocation
 * [PcmJitterRingBuffer], processes audio through the shared [FloatDspKernel],
 * and writes to [AudioTrack].
 */
class UsbPcmReceiverEngine(
    private val outputMonitor: AudioOutputMonitor,
    private val dspKernel: FloatDspKernel = DspEngineHolder.usbReceiverDspKernel,
    private val onStateUpdated: (UsbReceiverUiState) -> Unit,
    private val onStreamStarted: () -> Unit
) {
    @Volatile
    private var running = false

    @Volatile
    private var streamActive = false

    @Volatile
    private var currentPort = UsbPcmProtocol.DEFAULT_PORT

    @Volatile
    private var currentProfile = UsbLatencyProfile.BALANCED

    @Volatile
    private var activeConnection: UsbPcmConnection? = null

    @Volatile
    private var activeRingBuffer: PcmJitterRingBuffer? = null

    private var netThread: Thread? = null

    fun start(port: Int, profile: UsbLatencyProfile) {
        currentPort = port.coerceIn(1024, 65535)
        currentProfile = profile
        if (running) return

        running = true
        outputMonitor.start()
        netThread = thread(start = true, name = "RovaDAP-UsbNet") {
            runReconnectLoop()
        }
    }

    fun updateLatencyProfile(profile: UsbLatencyProfile) {
        currentProfile = profile
        activeRingBuffer?.setLatencyProfile(profile)
    }

    fun stop() {
        running = false
        streamActive = false
        closeActiveConnection()
        try {
            netThread?.join(1500L)
        } catch (_: InterruptedException) {
        }
        netThread = null
        outputMonitor.stop()
        publishIdleState(lastError = null)
    }

    private fun runReconnectLoop() {
        val handshakeBuf = ByteArray(UsbPcmProtocol.HEADER_SIZE_BYTES)
        val loopbackAddr = InetAddress.getByAddress(
            UsbPcmProtocol.LOOPBACK_HOST,
            byteArrayOf(127, 0, 0, 1)
        )
        var lastConnError: String? = null
        Log.d(TAG, "Net loop started port=$currentPort profile=$currentProfile")

        while (running) {
            publishWaitingState(lastError = lastConnError)
            var connection: UsbPcmConnection? = null
            try {
                // Primary: Unix Abstract Socket (bypasses restricted networking firewall)
                connection = tryConnectLocalAbstract()
                if (connection == null) {
                    // Fallback: TCP loopback
                    connection = tryConnectTcp(loopbackAddr)
                }
                activeConnection = connection
                Log.d(TAG, "Connected via ${connection.transportLabel}; reading handshake")

                val input = connection.inputStream
                connection.setSoTimeout(HANDSHAKE_READ_TIMEOUT_MS)
                readFully(input, handshakeBuf, UsbPcmProtocol.HEADER_SIZE_BYTES)
                val header = UsbPcmProtocol.parseHeader(handshakeBuf)
                Log.i(TAG, "Handshake parsed: $header")

                lastConnError = null
                connection.setSoTimeout(STREAM_READ_TIMEOUT_MS)
                streamSession(input, header)
                Log.d(TAG, "Stream session ended cleanly")
            } catch (t: Throwable) {
                if (running) {
                    val msg = "${t.javaClass.simpleName}: ${t.message}".take(100)
                    lastConnError = msg
                    Log.w(TAG, "Connection/stream error on port $currentPort: $msg", t)
                    publishWaitingState(lastError = msg)
                }
            } finally {
                streamActive = false
                connection?.close()
                if (activeConnection === connection) {
                    activeConnection = null
                }
            }

            if (running) {
                sleepInterruptibly(RECONNECT_DELAY_MS)
            }
        }
        Log.d(TAG, "Net loop stopped")
    }

    private fun tryConnectLocalAbstract(): UsbPcmConnection? {
        return try {
            val socket = LocalSocket()
            socket.connect(
                LocalSocketAddress(LOCAL_ABSTRACT_NAME, LocalSocketAddress.Namespace.ABSTRACT)
            )
            UsbPcmConnection.Local(socket)
        } catch (t: Throwable) {
            Log.d(TAG, "LocalSocket connect failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    private fun tryConnectTcp(loopbackAddr: InetAddress): UsbPcmConnection {
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.soTimeout = HANDSHAKE_READ_TIMEOUT_MS
        socket.connect(
            InetSocketAddress(loopbackAddr, currentPort),
            CONNECT_TIMEOUT_MS
        )
        return UsbPcmConnection.Tcp(socket)
    }

    private fun streamSession(input: InputStream, header: UsbPcmHeader) {
        onStreamStarted()
        dspKernel.configure(header.sampleRateHz, header.channels)

        val ringBuffer = PcmJitterRingBuffer(
            sampleRateHz = header.sampleRateHz,
            channels = header.channels,
            initialProfile = currentProfile
        )
        activeRingBuffer = ringBuffer
        streamActive = true

        val audioThread = thread(start = true, name = "RovaDAP-UsbAudio") {
            runAudioOutputLoop(header, ringBuffer)
        }

        val netChunkFrames = 512
        val bytesPerFrame = header.bytesPerFrame()
        val readBuf = ByteArray(netChunkFrames * bytesPerFrame)
        val floatScratch = FloatArray(netChunkFrames * header.channels)
        var carryBytes = 0

        try {
            while (running && streamActive) {
                val read = input.read(readBuf, carryBytes, readBuf.size - carryBytes)
                if (read < 0) break

                val totalBytes = carryBytes + read
                val fullFrames = totalBytes / bytesPerFrame
                val remainder = totalBytes - fullFrames * bytesPerFrame

                if (fullFrames > 0) {
                    UsbPcmProtocol.decodeSamplesToFloat(
                        src = readBuf,
                        srcOffset = 0,
                        dst = floatScratch,
                        dstOffset = 0,
                        sampleCount = fullFrames * header.channels,
                        encoding = header.encoding
                    )
                    ringBuffer.writeFrames(floatScratch, fullFrames)
                }

                if (remainder > 0) {
                    System.arraycopy(readBuf, fullFrames * bytesPerFrame, readBuf, 0, remainder)
                }
                carryBytes = remainder
            }
        } finally {
            streamActive = false
            try {
                audioThread.join(1500L)
            } catch (_: InterruptedException) {
            }
            activeRingBuffer = null
        }
    }

    private fun runAudioOutputLoop(header: UsbPcmHeader, ringBuffer: PcmJitterRingBuffer) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }

        // Prime jitter buffer up to target latency before opening playback
        val primeDeadlineMs = SystemClock.elapsedRealtime() + 200L
        while (running && streamActive &&
            ringBuffer.availableFrames() < ringBuffer.targetFrames() &&
            SystemClock.elapsedRealtime() < primeDeadlineMs
        ) {
            try {
                Thread.sleep(5L)
            } catch (_: InterruptedException) {
                break
            }
        }

        val opened = openAudioTrack(header.sampleRateHz, header.channels, currentProfile)
        if (opened == null) {
            streamActive = false
            publishWaitingState("AudioTrack init failed (${header.sampleRateHz} Hz)")
            return
        }

        val (track, use16BitOutput, trackBufferFrames) = opened
        Log.i(
            TAG,
            "AudioTrack opened: sr=${header.sampleRateHz} ch=${header.channels} 16bit=$use16BitOutput bufFrames=$trackBufferFrames"
        )
        val trackLatencyMs = if (header.sampleRateHz > 0) {
            ((trackBufferFrames * 1000L) / header.sampleRateHz).toInt()
        } else {
            0
        }
        val chunkFrames = if (currentProfile == UsbLatencyProfile.LOW) 256 else 512
        val totalSamples = chunkFrames * header.channels
        val audioFloatBuf = FloatArray(totalSamples)
        val audioShortBuf = if (use16BitOutput) ShortArray(totalSamples) else null
        val outputEncLabel = if (use16BitOutput) "PCM 16-BIT TPDF" else "PCM 32-BIT FLOAT"

        var lastTelemetryMs = 0L

        try {
            track.play()
            while (running && streamActive) {
                ringBuffer.readFrames(audioFloatBuf, chunkFrames)
                dspKernel.processInterleavedFloatInPlace(audioFloatBuf, chunkFrames, header.channels)

                val writeResult = if (audioShortBuf != null) {
                    for (i in 0 until totalSamples) {
                        audioShortBuf[i] = dspKernel.floatToPcm16Tpdf(audioFloatBuf[i])
                    }
                    track.write(audioShortBuf, 0, totalSamples, AudioTrack.WRITE_BLOCKING)
                } else {
                    track.write(audioFloatBuf, 0, totalSamples, AudioTrack.WRITE_BLOCKING)
                }

                if (writeResult < 0) {
                    break
                }

                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs - lastTelemetryMs >= TELEMETRY_INTERVAL_MS) {
                    lastTelemetryMs = nowMs
                    val route = outputMonitor.refreshRouteInfo()
                    val bufMs = ringBuffer.bufferedMs()
                    onStateUpdated(
                        UsbReceiverUiState(
                            status = UsbReceiverStatus.STREAMING_LIVE,
                            port = currentPort,
                            sampleRateHz = header.sampleRateHz,
                            channels = header.channels,
                            inputEncodingLabel = header.encoding.hudLabel,
                            outputEncodingLabel = outputEncLabel,
                            bitrateKbps = header.bitrateKbps(),
                            latencyProfile = currentProfile,
                            bufferedMs = bufMs,
                            estimatedLatencyMs = bufMs + trackLatencyMs,
                            underrunCount = ringBuffer.underrunCount + track.underrunCount,
                            driftTrimmedFrames = ringBuffer.driftTrimmedFrames,
                            outputPath = route.outputPath,
                            outputPathLabel = route.displayLabel(),
                            isDspBypassed = DspEngineHolder.dspConfig.value.bypass,
                            lastError = null
                        )
                    )
                }
            }
        } finally {
            try {
                track.pause()
                track.flush()
            } catch (_: Throwable) {
            }
            try {
                track.release()
            } catch (_: Throwable) {
            }
        }
    }

    private data class OpenedTrack(
        val track: AudioTrack,
        val use16BitOutput: Boolean,
        val bufferFrames: Int
    )

    private fun openAudioTrack(
        sampleRateHz: Int,
        channels: Int,
        profile: UsbLatencyProfile
    ): OpenedTrack? {
        val channelMask = channelMaskForCount(channels)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        buildTrackForEncoding(
            sampleRateHz = sampleRateHz,
            channels = channels,
            channelMask = channelMask,
            encoding = AudioFormat.ENCODING_PCM_FLOAT,
            bytesPerSample = 4,
            attrs = attrs,
            profile = profile
        )?.let { (track, bufFrames) ->
            return OpenedTrack(track, use16BitOutput = false, bufferFrames = bufFrames)
        }

        buildTrackForEncoding(
            sampleRateHz = sampleRateHz,
            channels = channels,
            channelMask = channelMask,
            encoding = AudioFormat.ENCODING_PCM_16BIT,
            bytesPerSample = 2,
            attrs = attrs,
            profile = profile
        )?.let { (track, bufFrames) ->
            return OpenedTrack(track, use16BitOutput = true, bufferFrames = bufFrames)
        }

        return null
    }

    private fun buildTrackForEncoding(
        sampleRateHz: Int,
        channels: Int,
        channelMask: Int,
        encoding: Int,
        bytesPerSample: Int,
        attrs: AudioAttributes,
        profile: UsbLatencyProfile
    ): Pair<AudioTrack, Int>? {
        val minBuf = AudioTrack.getMinBufferSize(sampleRateHz, channelMask, encoding)
        if (minBuf <= 0) return null

        val frameSize = channels * bytesPerSample
        val desiredFrames = if (profile == UsbLatencyProfile.LOW) 1024 else 2048
        val targetBytes = maxOf(minBuf, desiredFrames * frameSize)
        val alignedBytes = ((targetBytes + frameSize - 1) / frameSize) * frameSize

        return try {
            val format = AudioFormat.Builder()
                .setSampleRate(sampleRateHz)
                .setChannelMask(channelMask)
                .setEncoding(encoding)
                .build()
            val builder = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(alignedBytes)
                .setSessionId(AudioManager.AUDIO_SESSION_ID_GENERATE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val perfMode = if (profile == UsbLatencyProfile.LOW) {
                    AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
                } else {
                    AudioTrack.PERFORMANCE_MODE_NONE
                }
                builder.setPerformanceMode(perfMode)
            }
            val track = builder.build()
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                null
            } else {
                track to (alignedBytes / frameSize)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun channelMaskForCount(channels: Int): Int {
        return when (channels) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            4 -> AudioFormat.CHANNEL_OUT_QUAD
            6 -> AudioFormat.CHANNEL_OUT_5POINT1
            8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
            else -> AudioFormat.CHANNEL_OUT_STEREO
        }
    }

    private fun readFully(input: InputStream, dst: ByteArray, length: Int) {
        var offset = 0
        while (offset < length) {
            val n = input.read(dst, offset, length - offset)
            if (n < 0) throw EOFException("Unexpected EOF while reading handshake")
            offset += n
        }
    }

    private fun publishWaitingState(lastError: String?) {
        val route: AudioOutputRouteInfo = outputMonitor.refreshRouteInfo()
        onStateUpdated(
            UsbReceiverUiState(
                status = UsbReceiverStatus.WAITING_FOR_PC,
                port = currentPort,
                latencyProfile = currentProfile,
                outputPath = route.outputPath,
                outputPathLabel = route.displayLabel(),
                isDspBypassed = DspEngineHolder.dspConfig.value.bypass,
                lastError = lastError
            )
        )
    }

    private fun publishIdleState(lastError: String?) {
        val route: AudioOutputRouteInfo = outputMonitor.refreshRouteInfo()
        onStateUpdated(
            UsbReceiverUiState(
                status = UsbReceiverStatus.OFF,
                port = currentPort,
                latencyProfile = currentProfile,
                outputPath = route.outputPath,
                outputPathLabel = route.displayLabel(),
                isDspBypassed = DspEngineHolder.dspConfig.value.bypass,
                lastError = lastError
            )
        )
    }

    private fun closeActiveConnection() {
        closeConnectionQuietly(activeConnection)
        activeConnection = null
    }

    private fun closeConnectionQuietly(connection: UsbPcmConnection?) {
        try {
            connection?.close()
        } catch (_: Throwable) {
        }
    }

    private fun sleepInterruptibly(totalMs: Long) {
        var remaining = totalMs
        while (running && remaining > 0L) {
            val step = minOf(200L, remaining)
            try {
                Thread.sleep(step)
            } catch (_: InterruptedException) {
                return
            }
            remaining -= step
        }
    }

    /**
     * Sealed wrapper so the engine can treat LocalSocket (AF_UNIX) and
     * TCP Socket uniformly for input stream, timeout, and close.
     */
    private sealed class UsbPcmConnection {
        abstract val inputStream: InputStream
        abstract val transportLabel: String
        abstract fun setSoTimeout(timeoutMs: Int)
        abstract fun close()

        class Local(val socket: LocalSocket) : UsbPcmConnection() {
            override val inputStream: InputStream get() = socket.inputStream
            override val transportLabel: String get() = "LocalSocket(AF_UNIX)"
            override fun setSoTimeout(timeoutMs: Int) {
                try { socket.soTimeout = timeoutMs } catch (_: Throwable) {}
            }
            override fun close() {
                try { socket.close() } catch (_: Throwable) {}
            }
        }

        class Tcp(val socket: Socket) : UsbPcmConnection() {
            override val inputStream: InputStream get() = socket.getInputStream()
            override val transportLabel: String get() = "TCP(127.0.0.1)"
            override fun setSoTimeout(timeoutMs: Int) {
                try { socket.soTimeout = timeoutMs } catch (_: Throwable) {}
            }
            override fun close() {
                try { socket.close() } catch (_: Throwable) {}
            }
        }
    }

    companion object {
        private const val TAG = "UsbPcmReceiverEngine"
        private const val LOCAL_ABSTRACT_NAME = "rovadap_pcm"
        private const val CONNECT_TIMEOUT_MS = 1500
        private const val HANDSHAKE_READ_TIMEOUT_MS = 3000
        private const val STREAM_READ_TIMEOUT_MS = 4000
        private const val RECONNECT_DELAY_MS = 1000L
        private const val TELEMETRY_INTERVAL_MS = 180L
    }
}