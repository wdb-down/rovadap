package id.rovadap.core.audio.pipeline

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Zero-allocation gapless PCM frame trimmer for encoderDelay (leading frames)
 * and encoderPadding (trailing frames). Emits into a single contiguous staging
 * ByteBuffer so downstream AudioProcessor.queueInput() is called at most once
 * per handleBuffer() pass.
 */
internal class PcmFrameTrimmer {

    private var bytesPerFrame: Int = 0
    private var trimStartBytesRemaining: Int = 0
    private var holdCapacity: Int = 0

    private var tailBytes: ByteArray = ByteArray(0)
    private var tailSize: Int = 0
    private var stagingOut: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())

    fun reset(bytesPerFrame: Int, encoderDelayFrames: Int, encoderPaddingFrames: Int) {
        this.bytesPerFrame = bytesPerFrame
        this.trimStartBytesRemaining = encoderDelayFrames.coerceAtLeast(0) * bytesPerFrame
        this.holdCapacity = encoderPaddingFrames.coerceAtLeast(0) * bytesPerFrame
        this.tailSize = 0
        if (tailBytes.size < holdCapacity) {
            tailBytes = ByteArray(holdCapacity)
        }
    }

    fun clearPending() {
        tailSize = 0
    }

    /**
     * Drops the trailing encoder-padding frames held back for the track that just
     * ended and clears any pending leading-delay trim. Must be called at a track
     * boundary so held padding never leaks into the first frames of the next track.
     */
    fun finishTrack() {
        tailSize = 0
        trimStartBytesRemaining = 0
    }

    /**
     * Trims leading encoderDelay and holds back trailing encoderPadding frames.
     * Returns a ByteBuffer ready for reading (or null if all bytes were trimmed/held),
     * consuming [input] completely.
     */
    fun process(input: ByteBuffer): ByteBuffer? {
        if (trimStartBytesRemaining > 0 && input.hasRemaining()) {
            val skip = minOf(trimStartBytesRemaining, input.remaining())
            input.position(input.position() + skip)
            trimStartBytesRemaining -= skip
        }
        if (!input.hasRemaining()) return null

        if (holdCapacity <= 0) {
            return input
        }

        val inBytes = input.remaining()
        val totalAvailable = tailSize + inBytes
        if (totalAvailable <= holdCapacity) {
            input.get(tailBytes, tailSize, inBytes)
            tailSize += inBytes
            return null
        }

        val bytesToEmit = totalAvailable - holdCapacity
        ensureStagingCapacity(bytesToEmit)
        stagingOut.clear()

        if (bytesToEmit <= tailSize) {
            stagingOut.put(tailBytes, 0, bytesToEmit)
            val remain = tailSize - bytesToEmit
            if (remain > 0) {
                System.arraycopy(tailBytes, bytesToEmit, tailBytes, 0, remain)
            }
            input.get(tailBytes, remain, inBytes)
            tailSize = holdCapacity
        } else {
            if (tailSize > 0) {
                stagingOut.put(tailBytes, 0, tailSize)
            }
            val emitFromInput = bytesToEmit - tailSize
            val savedLimit = input.limit()
            input.limit(input.position() + emitFromInput)
            stagingOut.put(input)
            input.limit(savedLimit)

            input.get(tailBytes, 0, holdCapacity)
            tailSize = holdCapacity
        }

        stagingOut.flip()
        return stagingOut
    }

    private fun ensureStagingCapacity(requiredBytes: Int) {
        if (stagingOut.capacity() < requiredBytes) {
            stagingOut = ByteBuffer.allocateDirect(requiredBytes).order(ByteOrder.nativeOrder())
        }
    }
}
