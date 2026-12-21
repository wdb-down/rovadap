package id.rovadap.core.audio.usb

enum class UsbPcmEncoding(
    val code: Int,
    val bytesPerSample: Int,
    val hudLabel: String
) {
    PCM_S16LE(code = 1, bytesPerSample = 2, hudLabel = "16-BIT"),
    PCM_S24LE(code = 2, bytesPerSample = 3, hudLabel = "24-BIT"),
    PCM_F32LE(code = 3, bytesPerSample = 4, hudLabel = "32-BIT FLOAT");

    companion object {
        fun fromCode(code: Int): UsbPcmEncoding? = entries.firstOrNull { it.code == code }
    }
}

data class UsbPcmHeader(
    val version: Int,
    val channels: Int,
    val sampleRateHz: Int,
    val encoding: UsbPcmEncoding,
    val reserved: Int = 0
) {
    fun bytesPerFrame(): Int = channels * encoding.bytesPerSample

    fun bitrateKbps(): Int = (sampleRateHz.toLong() * channels * encoding.bytesPerSample * 8L / 1000L).toInt()
}

/**
 * 16-byte little-endian binary handshake + zero-allocation interleaved PCM decoder
 * for PC -> Android USB audio streaming over TCP loopback (`adb reverse`).
 */
object UsbPcmProtocol {

    const val DEFAULT_PORT = 48210
    const val LOOPBACK_HOST = "127.0.0.1"
    const val HEADER_SIZE_BYTES = 16
    const val PROTOCOL_VERSION = 1

    private const val MAGIC_0: Byte = 'R'.code.toByte()
    private const val MAGIC_1: Byte = 'D'.code.toByte()
    private const val MAGIC_2: Byte = 'A'.code.toByte()
    private const val MAGIC_3: Byte = 'P'.code.toByte()

    fun parseHeader(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): UsbPcmHeader {
        require(offset >= 0 && length >= HEADER_SIZE_BYTES && offset + length <= bytes.size) {
            "Header requires at least $HEADER_SIZE_BYTES bytes (got $length)"
        }
        require(
            bytes[offset] == MAGIC_0 &&
                bytes[offset + 1] == MAGIC_1 &&
                bytes[offset + 2] == MAGIC_2 &&
                bytes[offset + 3] == MAGIC_3
        ) {
            "Invalid magic header (expected RDAP)"
        }

        val version = readUInt16LE(bytes, offset + 4)
        require(version == PROTOCOL_VERSION) {
            "Unsupported protocol version: $version"
        }

        val channels = readUInt16LE(bytes, offset + 6)
        require(channels in 1..8) {
            "Unsupported channel count: $channels"
        }

        val sampleRate = readUInt32LE(bytes, offset + 8)
        require(sampleRate in 8000L..384_000L) {
            "Unsupported sample rate: $sampleRate"
        }

        val encodingCode = readUInt16LE(bytes, offset + 12)
        val encoding = UsbPcmEncoding.fromCode(encodingCode)
            ?: throw IllegalArgumentException("Unsupported PCM encoding code: $encodingCode")

        val reserved = readUInt16LE(bytes, offset + 14)

        return UsbPcmHeader(
            version = version,
            channels = channels,
            sampleRateHz = sampleRate.toInt(),
            encoding = encoding,
            reserved = reserved
        )
    }

    fun encodeHeader(
        sampleRateHz: Int,
        channels: Int = 2,
        encoding: UsbPcmEncoding = UsbPcmEncoding.PCM_F32LE,
        version: Int = PROTOCOL_VERSION,
        reserved: Int = 0
    ): ByteArray {
        val out = ByteArray(HEADER_SIZE_BYTES)
        out[0] = MAGIC_0
        out[1] = MAGIC_1
        out[2] = MAGIC_2
        out[3] = MAGIC_3
        writeUInt16LE(out, 4, version)
        writeUInt16LE(out, 6, channels)
        writeUInt32LE(out, 8, sampleRateHz.toLong())
        writeUInt16LE(out, 12, encoding.code)
        writeUInt16LE(out, 14, reserved)
        return out
    }

    /**
     * Decodes [sampleCount] interleaved PCM samples from [src] (little-endian) into [dst] float array
     * with zero heap allocations.
     */
    fun decodeSamplesToFloat(
        src: ByteArray,
        srcOffset: Int,
        dst: FloatArray,
        dstOffset: Int,
        sampleCount: Int,
        encoding: UsbPcmEncoding
    ) {
        var s = srcOffset
        var d = dstOffset
        when (encoding) {
            UsbPcmEncoding.PCM_S16LE -> {
                for (i in 0 until sampleCount) {
                    val lo = src[s].toInt() and 0xFF
                    val hi = src[s + 1].toInt()
                    val v = ((hi shl 8) or lo).toShort()
                    dst[d++] = v / 32768.0f
                    s += 2
                }
            }
            UsbPcmEncoding.PCM_S24LE -> {
                for (i in 0 until sampleCount) {
                    val b0 = src[s].toInt() and 0xFF
                    val b1 = src[s + 1].toInt() and 0xFF
                    val b2 = src[s + 2].toInt()
                    val v = (b2 shl 16) or (b1 shl 8) or b0
                    dst[d++] = v / 8388608.0f
                    s += 3
                }
            }
            UsbPcmEncoding.PCM_F32LE -> {
                for (i in 0 until sampleCount) {
                    val b0 = src[s].toInt() and 0xFF
                    val b1 = (src[s + 1].toInt() and 0xFF) shl 8
                    val b2 = (src[s + 2].toInt() and 0xFF) shl 16
                    val b3 = (src[s + 3].toInt() and 0xFF) shl 24
                    dst[d++] = Float.fromBits(b0 or b1 or b2 or b3)
                    s += 4
                }
            }
        }
    }

    private fun readUInt16LE(buf: ByteArray, off: Int): Int {
        return (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)
    }

    private fun readUInt32LE(buf: ByteArray, off: Int): Long {
        return (buf[off].toLong() and 0xFFL) or
            ((buf[off + 1].toLong() and 0xFFL) shl 8) or
            ((buf[off + 2].toLong() and 0xFFL) shl 16) or
            ((buf[off + 3].toLong() and 0xFFL) shl 24)
    }

    private fun writeUInt16LE(buf: ByteArray, off: Int, value: Int) {
        buf[off] = (value and 0xFF).toByte()
        buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun writeUInt32LE(buf: ByteArray, off: Int, value: Long) {
        buf[off] = (value and 0xFFL).toByte()
        buf[off + 1] = ((value ushr 8) and 0xFFL).toByte()
        buf[off + 2] = ((value ushr 16) and 0xFFL).toByte()
        buf[off + 3] = ((value ushr 24) and 0xFFL).toByte()
    }
}
