package id.rovadap.core.audio.online

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener

/**
 * Pure range state machine for chunked HTTP reads so multi-chunk transitions,
 * forward/backward seeks, and `Content-Range` total-length reporting share one
 * verified code path and are directly unit-testable on the JVM.
 */
internal class ChunkedRangeState(
    private val chunkSizeBytes: Long
) {
    var position: Long = 0L
        private set
    var remaining: Long = -1L
        private set
    var pieceLeft: Long = 0L
        private set
    var pieceBytesRead: Long = 0L
        private set
    var pieceOpened: Boolean = false
        private set

    fun start(startPosition: Long, requestedLength: Long) {
        position = startPosition
        remaining = requestedLength
        pieceLeft = 0L
        pieceBytesRead = 0L
        pieceOpened = false
    }

    fun nextPieceWanted(): Long {
        return if (remaining < 0L) chunkSizeBytes else minOf(chunkSizeBytes, remaining)
    }

    fun onPieceOpened(pieceLength: Long, wantedLength: Long) {
        pieceOpened = true
        pieceBytesRead = 0L
        val effectiveLength = if (pieceLength < 0L) wantedLength else pieceLength
        // Unknown total length: a piece shorter than requested marks the true EOF, so
        // remaining counts down to zero and the last chunk is never re-opened.
        if (remaining < 0L && effectiveLength < wantedLength) {
            remaining = effectiveLength
        }
        val available = if (remaining >= 0L) remaining else wantedLength
        pieceLeft = minOf(effectiveLength, available).coerceAtLeast(0L)
    }

    fun applyInitialTotalLength(
        startPosition: Long,
        contentRangeTotal: Long?,
        hintedTotal: Long?,
        fullResponseLength: Long?,
        firstPieceLength: Long
    ): Long {
        val total = contentRangeTotal ?: hintedTotal ?: fullResponseLength
        val available = when {
            total != null -> (total - startPosition).coerceAtLeast(0L)
            firstPieceLength >= 0L && firstPieceLength < chunkSizeBytes -> firstPieceLength
            else -> -1L
        }
        if (available >= 0L) {
            remaining = if (remaining < 0L) available else minOf(remaining, available)
        }
        return remaining
    }

    fun maxToRead(requested: Int): Int {
        return if (pieceLeft < 0L) requested else minOf(requested.toLong(), pieceLeft).toInt()
    }

    /** Returns true when the current piece (or the known file length) is finished. */
    fun onBytesRead(count: Int): Boolean {
        position += count
        pieceBytesRead += count
        if (pieceLeft >= 0L) {
            pieceLeft = (pieceLeft - count).coerceAtLeast(0L)
        }
        if (remaining >= 0L) {
            remaining = (remaining - count).coerceAtLeast(0L)
        }
        if (pieceLeft == 0L || remaining == 0L) {
            pieceOpened = false
            pieceLeft = 0L
            return true // piece finished, close upstream
        }
        return false
    }

    /**
     * Returns true if the caller should open the next chunk; false if true EOF.
     * Unknown total length (-1) trusts the upstream EOF and never re-opens a chunk.
     */
    fun onUpstreamEof(): Boolean {
        val hadProgress = pieceBytesRead > 0L
        pieceOpened = false
        pieceLeft = 0L
        return hadProgress && remaining > 0L
    }

    fun markEof() {
        remaining = 0L
        pieceLeft = 0L
        pieceOpened = false
    }

    fun reset() {
        pieceOpened = false
        pieceLeft = 0L
        pieceBytesRead = 0L
        remaining = -1L
    }
}

/**
 * Chunked read loop isolated from Android networking so EOF and chunk transition
 * behavior can be unit-tested on the JVM. One instance belongs to exactly one stream.
 */
internal class ChunkedReadEngine(
    chunkSizeBytes: Long,
    private val openPiece: (position: Long, length: Long) -> Long,
    private val readPiece: (buffer: ByteArray, offset: Int, length: Int) -> Int,
    private val closePiece: () -> Unit
) {
    val state = ChunkedRangeState(chunkSizeBytes)

    fun begin(startPosition: Long, requestedLength: Long) {
        state.start(startPosition, requestedLength)
    }

    fun openFirstPiece(): Long {
        val wanted = state.nextPieceWanted()
        val pieceLength = openPiece(state.position, wanted)
        state.onPieceOpened(pieceLength, wanted)
        return state.pieceLeft
    }

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (true) {
            if (state.remaining == 0L) return C.RESULT_END_OF_INPUT
            if (!state.pieceOpened) {
                val wanted = state.nextPieceWanted()
                if (wanted <= 0L) return C.RESULT_END_OF_INPUT
                val pieceLength = try {
                    openPiece(state.position, wanted)
                } catch (e: HttpDataSource.InvalidResponseCodeException) {
                    if (e.responseCode == 416) {
                        state.markEof()
                        return C.RESULT_END_OF_INPUT
                    }
                    throw e
                }
                if (pieceLength == 0L) {
                    state.markEof()
                    return C.RESULT_END_OF_INPUT
                }
                state.onPieceOpened(pieceLength, wanted)
            }
            var toRead = state.maxToRead(length)
            if (state.remaining > 0L && toRead.toLong() > state.remaining) {
                toRead = state.remaining.toInt()
            }
            if (toRead <= 0) return C.RESULT_END_OF_INPUT
            val read = readPiece(buffer, offset, toRead)
            if (read == C.RESULT_END_OF_INPUT) {
                closePiece()
                if (state.onUpstreamEof()) continue
                return C.RESULT_END_OF_INPUT
            }
            if (read <= 0) {
                // Defensive: a non-positive read must end the stream cleanly, never re-open.
                closePiece()
                state.markEof()
                return C.RESULT_END_OF_INPUT
            }
            if (state.onBytesRead(read)) {
                closePiece()
            }
            return read
        }
    }

    fun close() {
        if (state.pieceOpened) {
            closePiece()
        }
        state.reset()
    }
}

/**
 * Splits `googlevideo.com` requests into bounded 1 MB `Range` chunks so CDN throttling
 * and unbounded-request 403s are avoided, while returning the full remaining file length
 * on [open] so `MatroskaExtractor` can seek immediately to any position.
 */
@UnstableApi
class ChunkedDataSource(
    private val upstream: DataSource,
    private val chunkSizeBytes: Long = CHUNK_BYTES
) : DataSource {

    class Factory(
        private val upstream: DataSource.Factory,
        private val chunkSizeBytes: Long = CHUNK_BYTES
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            ChunkedDataSource(upstream.createDataSource(), chunkSizeBytes)
    }

    private var spec: DataSpec? = null
    private var chunked = false
    private var passthroughOpened = false
    private val engine = ChunkedReadEngine(
        chunkSizeBytes = chunkSizeBytes,
        openPiece = { position, length -> openPieceAt(position, length) },
        readPiece = { buffer, offset, length -> upstream.read(buffer, offset, length) },
        closePiece = { upstream.close() }
    )

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        chunked = isGoogleVideoHost(dataSpec.uri.scheme, dataSpec.uri.host)
        if (!chunked) {
            passthroughOpened = true
            return upstream.open(dataSpec)
        }
        passthroughOpened = false
        engine.begin(dataSpec.position, dataSpec.length)
        val first = engine.openFirstPiece()
        val hintedTotal = (dataSpec.customData as? Long)?.takeIf { it > 0L }
        val rangeTotal = parseContentRangeTotal(upstream.responseHeaders)
        val fullLen = parseFullContentLength(upstream.responseHeaders, dataSpec.position)
        val totalRemaining = engine.state.applyInitialTotalLength(
            startPosition = dataSpec.position,
            contentRangeTotal = rangeTotal,
            hintedTotal = hintedTotal,
            fullResponseLength = fullLen,
            firstPieceLength = first
        )
        return if (totalRemaining < 0L) C.LENGTH_UNSET.toLong() else totalRemaining
    }

    private fun openPieceAt(position: Long, length: Long): Long {
        val piece = requireNotNull(spec).buildUpon()
            .setPosition(position)
            .setLength(length)
            .build()
        return upstream.open(piece)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!chunked) return upstream.read(buffer, offset, length)
        return engine.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = upstream.uri ?: spec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        try {
            if (passthroughOpened) {
                upstream.close()
            } else if (chunked) {
                engine.close()
            }
        } catch (_: Throwable) {
        } finally {
            passthroughOpened = false
            spec = null
            engine.state.reset()
        }
    }

    companion object {
        const val CHUNK_BYTES = 1024L * 1024L

        fun isGoogleVideoHost(scheme: String?, host: String?): Boolean {
            if (scheme != "https" && scheme != "http") return false
            val h = host.orEmpty().lowercase()
            return h == "googlevideo.com" || h.endsWith(".googlevideo.com")
        }

        fun parseContentRangeTotal(headers: Map<String, List<String>>): Long? {
            return headers.entries
                .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
                ?.value
                ?.firstOrNull()
                ?.substringAfterLast('/', "")
                ?.trim()
                ?.toLongOrNull()
        }

        internal fun parseFullContentLength(headers: Map<String, List<String>>, startPosition: Long): Long? {
            if (startPosition != 0L) return null
            val hasContentRange = headers.keys.any { it.equals("Content-Range", ignoreCase = true) }
            if (hasContentRange) return null
            return headers.entries
                .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
                ?.value
                ?.firstOrNull()
                ?.trim()
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
        }
    }
}
