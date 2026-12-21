package id.rovadap.core.audio.usb

import java.util.Arrays

enum class UsbLatencyProfile(val targetMs: Int, val label: String) {
    LOW(60, "Low 60ms"),
    BALANCED(100, "Balanced 100ms"),
    STABLE(160, "Stable 160ms");

    companion object {
        fun fromNameOrDefault(name: String?): UsbLatencyProfile {
            return entries.firstOrNull { it.name == name } ?: BALANCED
        }
    }
}

/**
 * Zero-allocation primitive circular buffer for interleaved float PCM frames with
 * jitter buffering and clock-drift guard.
 *
 * Capacity is ~500 ms. When buffered frames exceed `target + 60 ms`, oldest frames
 * are trimmed cleanly down to `target` so PC vs PM8916 clock skew never accumulates
 * multi-second latency. On underrun, fills output with 0.0f silence and increments
 * [underrunCount].
 */
class PcmJitterRingBuffer(
    val sampleRateHz: Int,
    val channels: Int,
    initialProfile: UsbLatencyProfile = UsbLatencyProfile.BALANCED,
    capacityMs: Int = DEFAULT_CAPACITY_MS
) {
    private val lock = Any()

    val capacityFrames: Int = ((sampleRateHz.toLong() * capacityMs) / 1000L)
        .toInt()
        .coerceAtLeast(1024)

    private val storage = FloatArray(capacityFrames * channels)

    private var writePosFrames: Int = 0
    private var readPosFrames: Int = 0
    private var bufferedFrames: Int = 0

    @Volatile
    private var profile: UsbLatencyProfile = initialProfile

    var underrunCount: Long = 0L
        private set

    var driftTrimmedFrames: Long = 0L
        private set

    fun setLatencyProfile(newProfile: UsbLatencyProfile) {
        synchronized(lock) {
            profile = newProfile
        }
    }

    fun targetFrames(): Int {
        val target = ((sampleRateHz.toLong() * profile.targetMs) / 1000L).toInt()
        return target.coerceIn(64, capacityFrames - 1)
    }

    fun maxBeforeDriftTrimFrames(): Int {
        val margin = ((sampleRateHz.toLong() * DRIFT_MARGIN_MS) / 1000L).toInt()
        return (targetFrames() + margin).coerceAtMost(capacityFrames)
    }

    fun availableFrames(): Int = synchronized(lock) { bufferedFrames }

    fun bufferedMs(): Int {
        val frames = availableFrames()
        if (sampleRateHz <= 0) return 0
        return ((frames * 1000L) / sampleRateHz).toInt()
    }

    fun clear() {
        synchronized(lock) {
            writePosFrames = 0
            readPosFrames = 0
            bufferedFrames = 0
            underrunCount = 0L
            driftTrimmedFrames = 0L
        }
    }

    /**
     * Writes [frameCount] interleaved frames from [src] (starting at frame 0) into the ring buffer.
     * Applies hard-capacity wrap protection and clock-drift trimming above `target + 60 ms`.
     */
    fun writeFrames(src: FloatArray, frameCount: Int, srcFrameOffset: Int = 0) {
        if (frameCount <= 0) return
        synchronized(lock) {
            var incomingFrames = frameCount
            var inputFrameOffset = srcFrameOffset
            if (incomingFrames > capacityFrames) {
                val skip = incomingFrames - capacityFrames
                inputFrameOffset += skip
                incomingFrames = capacityFrames
                driftTrimmedFrames += skip
            }

            val overflow = bufferedFrames + incomingFrames - capacityFrames
            if (overflow > 0) {
                readPosFrames = (readPosFrames + overflow) % capacityFrames
                bufferedFrames -= overflow
                driftTrimmedFrames += overflow
            }

            val firstChunkFrames = minOf(incomingFrames, capacityFrames - writePosFrames)
            val secondChunkFrames = incomingFrames - firstChunkFrames

            System.arraycopy(
                src,
                inputFrameOffset * channels,
                storage,
                writePosFrames * channels,
                firstChunkFrames * channels
            )
            if (secondChunkFrames > 0) {
                System.arraycopy(
                    src,
                    (inputFrameOffset + firstChunkFrames) * channels,
                    storage,
                    0,
                    secondChunkFrames * channels
                )
            }

            writePosFrames = (writePosFrames + incomingFrames) % capacityFrames
            bufferedFrames += incomingFrames

            val maxAllowed = maxBeforeDriftTrimFrames()
            if (bufferedFrames > maxAllowed) {
                val target = targetFrames()
                val trim = bufferedFrames - target
                if (trim > 0) {
                    readPosFrames = (readPosFrames + trim) % capacityFrames
                    bufferedFrames -= trim
                    driftTrimmedFrames += trim
                }
            }
        }
    }

    /**
     * Reads [frameCount] interleaved frames into [dst] starting at index 0.
     * If fewer than [frameCount] frames are available, fills the tail with 0.0f silence
     * and increments [underrunCount]. Returns the number of non-silence frames actually read.
     */
    fun readFrames(dst: FloatArray, frameCount: Int): Int {
        if (frameCount <= 0) return 0
        synchronized(lock) {
            val toRead = minOf(frameCount, bufferedFrames)
            if (toRead > 0) {
                val firstChunkFrames = minOf(toRead, capacityFrames - readPosFrames)
                val secondChunkFrames = toRead - firstChunkFrames

                System.arraycopy(
                    storage,
                    readPosFrames * channels,
                    dst,
                    0,
                    firstChunkFrames * channels
                )
                if (secondChunkFrames > 0) {
                    System.arraycopy(
                        storage,
                        0,
                        dst,
                        firstChunkFrames * channels,
                        secondChunkFrames * channels
                    )
                }

                readPosFrames = (readPosFrames + toRead) % capacityFrames
                bufferedFrames -= toRead
            }

            if (toRead < frameCount) {
                Arrays.fill(dst, toRead * channels, frameCount * channels, 0.0f)
                underrunCount++
            }
            return toRead
        }
    }

    companion object {
        const val DEFAULT_CAPACITY_MS = 500
        const val DRIFT_MARGIN_MS = 60
    }
}
