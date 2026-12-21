package id.rovadap.core.audio.online

import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class OnlineDataSourceTest {

    @Test
    fun hybridScheme_routesOnlineAndLocalCorrectly() {
        assertTrue(HybridDataSource.isOnlineScheme("rovadap-ytm"))
        assertTrue(HybridDataSource.isOnlineScheme("http"))
        assertTrue(HybridDataSource.isOnlineScheme("https"))
        assertFalse(HybridDataSource.isOnlineScheme("file"))
        assertFalse(HybridDataSource.isOnlineScheme("content"))
        assertFalse(HybridDataSource.isOnlineScheme(null))
    }

    @Test
    fun openWith403Fallback_invalidatesCacheAndExcludesFailedClient() {
        val invalidated = mutableListOf<String>()
        val seenExcluded = mutableListOf<Set<String>>()
        val attemptsUa = mutableListOf<String>()

        val fakeResolver = object : OnlineStreamResolver {
            override fun resolveUrl(videoId: String): String? = resolveRequest(videoId)?.url

            override fun resolveRequest(
                videoId: String,
                excludedClients: Set<String>
            ): ResolvedStreamRequest? {
                seenExcluded.add(excludedClients.toSet())
                return if ("IOS_21_03_1" !in excludedClients) {
                    ResolvedStreamRequest(
                        url = "https://cdn.example/ios21",
                        userAgent = "com.google.ios.youtube/21.03.1",
                        clientKey = "IOS_21_03_1"
                    )
                } else {
                    ResolvedStreamRequest(
                        url = "https://cdn.example/vr143",
                        userAgent = "com.google.android.apps.youtube.vr.oculus/1.43.32",
                        clientKey = "ANDROID_VR_1_43_32"
                    )
                }
            }

            override fun invalidate(videoId: String) {
                invalidated.add(videoId)
            }
        }

        val result = OnlineResolvingHttpDataSource.openWith403Fallback(
            videoId = "Hgr5B2PxELM",
            resolver = fakeResolver,
            maxAttempts = 3,
            attemptOpen = { req ->
                attemptsUa.add(req.userAgent)
                if (req.clientKey == "IOS_21_03_1") {
                    throw IOException("403")
                }
                1024L
            },
            isHttp403 = { it.message == "403" }
        )

        assertEquals(1024L, result)
        assertEquals(listOf("Hgr5B2PxELM"), invalidated)
        assertEquals(
            listOf(emptySet(), setOf("IOS_21_03_1")),
            seenExcluded
        )
        assertEquals(
            listOf(
                "com.google.ios.youtube/21.03.1",
                "com.google.android.apps.youtube.vr.oculus/1.43.32"
            ),
            attemptsUa
        )
    }

    @Test(expected = IOException::class)
    fun openWith403Fallback_throwsCleanIoExceptionWhenUnresolved() {
        val emptyResolver = object : OnlineStreamResolver {
            override fun resolveUrl(videoId: String): String? = null
            override fun resolveRequest(
                videoId: String,
                excludedClients: Set<String>
            ): ResolvedStreamRequest? = null
        }

        OnlineResolvingHttpDataSource.openWith403Fallback(
            videoId = "missing",
            resolver = emptyResolver,
            attemptOpen = { 0L },
            isHttp403 = { false }
        )
    }

    @Test
    fun chunkedDataSource_detectsGoogleVideoAndParsesContentRange() {
        assertTrue(ChunkedDataSource.isGoogleVideoHost("https", "rr2---sn-htgx20capjpq-n0cl.googlevideo.com"))
        assertTrue(ChunkedDataSource.isGoogleVideoHost("https", "googlevideo.com"))
        assertFalse(ChunkedDataSource.isGoogleVideoHost("https", "example.com"))
        assertFalse(ChunkedDataSource.isGoogleVideoHost("rovadap-ytm", "googlevideo.com"))

        val total = ChunkedDataSource.parseContentRangeTotal(
            mapOf("Content-Range" to listOf("bytes 0-524287/3845123"))
        )
        assertEquals(3845123L, total)
        assertEquals(
            3845123L,
            ChunkedDataSource.parseFullContentLength(mapOf("Content-Length" to listOf("3845123")), 0L)
        )
    }

    @Test
    fun chunkedRangeState_crossesMultiChunkAndHandlesForwardBackwardSeek() {
        val backing = ByteArray(10) { idx -> (idx + 1).toByte() } // [1..10], chunkSize = 4
        val state = ChunkedRangeState(chunkSizeBytes = 4L)

        fun readAllFrom(startPos: Long): List<Byte> {
            state.start(startPosition = startPos, requestedLength = -1L)
            val wanted0 = state.nextPieceWanted()
            val len0 = minOf(wanted0, backing.size - state.position)
            state.onPieceOpened(len0, wanted0)
            val totalRemaining = state.applyInitialTotalLength(
                startPosition = startPos,
                contentRangeTotal = backing.size.toLong(),
                hintedTotal = null,
                fullResponseLength = null,
                firstPieceLength = len0
            )
            assertEquals(backing.size - startPos, totalRemaining)

            val out = mutableListOf<Byte>()
            while (state.remaining != 0L) {
                if (!state.pieceOpened) {
                    val w = state.nextPieceWanted()
                    val avail = (backing.size - state.position).coerceAtLeast(0L)
                    if (avail == 0L) break
                    val pLen = minOf(w, avail)
                    state.onPieceOpened(pLen, w)
                }
                val n = state.maxToRead(3)
                for (i in 0 until n) {
                    out.add(backing[(state.position + i).toInt()])
                }
                state.onBytesRead(n)
            }
            return out
        }

        // Full multi-chunk sequential read (chunks: 0..3, 4..7, 8..9)
        assertEquals(backing.toList(), readAllFrom(0L))
        // Forward seek into middle of chunk 1 (offset 6)
        assertEquals(backing.slice(6..9), readAllFrom(6L))
        // Backward seek into chunk 0 (offset 2)
        assertEquals(backing.slice(2..9), readAllFrom(2L))
    }

    private class FakeChunkServer(private val data: ByteArray) {
        var opens = 0
        var closes = 0
        private var pieceStart = 0
        private var pieceEnd = 0
        private var cursor = 0

        fun openPiece(position: Long, length: Long): Long {
            opens++
            pieceStart = position.toInt().coerceAtMost(data.size)
            pieceEnd = minOf(data.size, pieceStart + length.toInt())
            cursor = pieceStart
            return (pieceEnd - pieceStart).toLong()
        }

        fun readPiece(buffer: ByteArray, offset: Int, length: Int): Int {
            if (cursor >= pieceEnd) return C.RESULT_END_OF_INPUT
            val n = minOf(length, pieceEnd - cursor)
            System.arraycopy(data, cursor, buffer, offset, n)
            cursor += n
            return n
        }

        fun closePiece() {
            closes++
        }
    }

    private fun readAll(engine: ChunkedReadEngine, server: FakeChunkServer): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64)
        var guard = 0
        while (true) {
            val n = engine.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
            guard++
            assertTrue("Read loop did not terminate", guard < 1000)
        }
        return out.toByteArray()
    }

    @Test
    fun track1Eof_track2Start_chunkedEngineReadsCleanEofWithoutReopeningLastChunk() {
        val data = ByteArray(10) { i -> (i + 1).toByte() }
        val server = FakeChunkServer(data)
        val engine = ChunkedReadEngine(
            chunkSizeBytes = 4L,
            openPiece = server::openPiece,
            readPiece = server::readPiece,
            closePiece = server::closePiece
        )
        engine.begin(0L, -1L)
        val first = engine.openFirstPiece()
        engine.state.applyInitialTotalLength(0L, data.size.toLong(), null, null, first)

        val bytes = readAll(engine, server)
        assertTrue(data.contentEquals(bytes))
        assertEquals(3, server.opens)
        assertEquals(server.opens, server.closes)

        // Another read after EOF must return END immediately without opening anything.
        assertEquals(C.RESULT_END_OF_INPUT, engine.read(ByteArray(8), 0, 8))
        assertEquals(3, server.opens)
        engine.close()
    }

    @Test
    fun chunkedEngine_unknownTotalShortPieceEndsAtEofWithoutExtraOpen() {
        val data = ByteArray(5) { i -> (i + 10).toByte() }
        val server = FakeChunkServer(data)
        val engine = ChunkedReadEngine(
            chunkSizeBytes = 4L,
            openPiece = server::openPiece,
            readPiece = server::readPiece,
            closePiece = server::closePiece
        )
        engine.begin(0L, -1L)
        val first = engine.openFirstPiece()
        engine.state.applyInitialTotalLength(0L, null, null, null, first)

        val bytes = readAll(engine, server)
        assertTrue(data.contentEquals(bytes))
        // 4 bytes chunk + 1 byte final chunk, then clean EOF with no third open.
        assertEquals(2, server.opens)
        assertEquals(2, server.closes)
    }

    @Test
    fun chunkedEngine_earlyUpstreamEofMidChunkEndsCleanly() {
        // Server claims 10 bytes total but the connection ends after 6 bytes.
        val data = ByteArray(6) { i -> (i + 20).toByte() }
        var opens = 0
        var closes = 0
        var pieceEnd = 0
        var cursor = 0
        val engine = ChunkedReadEngine(
            chunkSizeBytes = 4L,
            openPiece = { pos, len ->
                opens++
                val start = pos.toInt().coerceAtMost(data.size)
                if (pos >= data.size) {
                    // Server accepts the range but closes immediately (no progress).
                    pieceEnd = data.size
                    cursor = data.size
                    4L
                } else {
                    pieceEnd = minOf(data.size, start + len.toInt())
                    cursor = start
                    (pieceEnd - start).toLong()
                }
            },
            readPiece = { buf, off, len ->
                if (cursor >= pieceEnd) {
                    C.RESULT_END_OF_INPUT
                } else {
                    val n = minOf(len, pieceEnd - cursor)
                    System.arraycopy(data, cursor, buf, off, n)
                    cursor += n
                    n
                }
            },
            closePiece = { closes++ }
        )
        engine.begin(0L, -1L)
        val first = engine.openFirstPiece()
        engine.state.applyInitialTotalLength(0L, 10L, null, null, first)

        val buf = ByteArray(4)
        val out = java.io.ByteArrayOutputStream()
        var guard = 0
        while (true) {
            val n = engine.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
            guard++
            assertTrue("Read loop did not terminate", guard < 1000)
        }
        assertTrue(data.contentEquals(out.toByteArray()))
        // Pieces: 0..3, 4..5 (short/early EOF), then one range open at EOF with no progress -> END.
        assertEquals(3, opens)
        assertEquals(opens, closes)
    }

    private class StubDataSource : DataSource {
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long = C.LENGTH_UNSET.toLong()
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = C.RESULT_END_OF_INPUT
        override fun getUri() = null
        override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()
        override fun close() = Unit
    }

    @Test
    fun dataSourceFactories_createIsolatedInstancesPerStream() {
        val httpFactory = object : DataSource.Factory {
            override fun createDataSource(): DataSource = StubDataSource()
        }
        val chunkedFactory = ChunkedDataSource.Factory(httpFactory)
        val chunkA = chunkedFactory.createDataSource()
        val chunkB = chunkedFactory.createDataSource()
        assertNotSame(chunkA, chunkB)

        val resolvingFactory = OnlineResolvingHttpDataSource.Factory(chunkedFactory)
        val resA = resolvingFactory.createDataSource()
        val resB = resolvingFactory.createDataSource()
        assertNotSame(resA, resB)
    }
}
