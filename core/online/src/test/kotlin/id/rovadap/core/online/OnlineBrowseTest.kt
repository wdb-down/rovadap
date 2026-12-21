package id.rovadap.core.online

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class OnlineBrowseTest {

    private val client = InnertubeClient()

    // ------------------------------------------------------------ Fixtures

    private fun thumb(url: String, width: Int = 120): JSONObject =
        JSONObject().put("thumbnail", JSONObject().put("thumbnails", JSONArray().put(
            JSONObject().put("url", url).put("width", width)
        )))

    private fun twoRow(title: String, subtitle: String, browseId: String = "", videoId: String = ""): JSONObject {
        val nav = if (browseId.isNotBlank()) {
            JSONObject().put("browseEndpoint", JSONObject().put("browseId", browseId))
        } else {
            JSONObject().put("watchEndpoint", JSONObject().put("videoId", videoId))
        }
        return JSONObject().put(
            "musicTwoRowItemRenderer",
            JSONObject()
                .put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", title))))
                .put("subtitle", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", subtitle))))
                .put("thumbnail", JSONObject().put("musicThumbnailRenderer", thumb("https://img/$title.jpg", 500).optJSONObject("thumbnail")))
                .put("navigationEndpoint", nav)
        )
    }

    private fun responsive(
        title: String,
        subtitle: String,
        videoId: String,
        thumbUrl: String = "https://img/t.jpg"
    ): JSONObject {
        val flex = JSONArray()
            .put(
                JSONObject().put(
                    "musicResponsiveListItemFlexColumnRenderer",
                    JSONObject().put("text", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", title))))
                )
            )
            .put(
                JSONObject().put(
                    "musicResponsiveListItemFlexColumnRenderer",
                    JSONObject().put("text", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", subtitle))))
                )
            )
        return JSONObject().put(
            "musicResponsiveListItemRenderer",
            JSONObject()
                .put("flexColumns", flex)
                .put("thumbnail", JSONObject().put("musicThumbnailRenderer", thumb(thumbUrl, 120).optJSONObject("thumbnail")))
                .put(
                    "overlay",
                    JSONObject().put(
                        "musicItemThumbnailOverlayRenderer",
                        JSONObject().put(
                            "content",
                            JSONObject().put(
                                "musicPlayButtonRenderer",
                                JSONObject().put(
                                    "playNavigationEndpoint",
                                    JSONObject().put("watchEndpoint", JSONObject().put("videoId", videoId))
                                )
                            )
                        )
                    )
                )
        )
    }

    private fun homeJson(shelfCount: Int = 7, itemsPerShelf: Int = 15): String {
        val shelves = JSONArray()
        for (s in 0 until shelfCount) {
            val items = JSONArray()
            for (i in 0 until itemsPerShelf) {
                items.put(
                    when (i % 3) {
                        0 -> twoRow("Album $s-$i", "Artist $i • Album • 2024", browseId = "MPREb_${s}_$i")
                        1 -> twoRow("Artist $s-$i", "Artist", browseId = "UC${s}_$i")
                        else -> responsive("Song $s-$i", "Artist $i • Album • 3:10", videoId = "vid_${s}_$i")
                    }
                )
            }
            shelves.put(
                JSONObject().put(
                    "musicCarouselShelfRenderer",
                    JSONObject()
                        .put(
                            "header",
                            JSONObject().put(
                                "musicCarouselShelfBasicHeaderRenderer",
                                JSONObject().put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Shelf $s"))))
                            )
                        )
                        .put("contents", items)
                )
            )
        }
        val sectionContents = JSONArray()
        for (i in 0 until shelves.length()) sectionContents.put(shelves.get(i))
        sectionContents.put(
            JSONObject().put(
                "continuationItemRenderer",
                JSONObject().put(
                    "continuationEndpoint",
                    JSONObject().put(
                        "continuationCommand",
                        JSONObject().put("token", "TOKEN123")
                    )
                )
            )
        )
        return JSONObject().put(
            "contents",
            JSONObject().put(
                "singleColumnBrowseResultsRenderer",
                JSONObject().put(
                    "tabs",
                    JSONArray().put(
                        JSONObject().put(
                            "tabRenderer",
                            JSONObject().put(
                                "content",
                                JSONObject().put(
                                    "sectionListRenderer",
                                    JSONObject().put("contents", sectionContents)
                                )
                            )
                        )
                    )
                )
            )
        ).toString()
    }

    private fun albumJson(): String {
        val header = JSONObject()
            .put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "My Album"))))
            .put(
                "subtitle",
                JSONObject().put(
                    "runs",
                    JSONArray()
                        .put(JSONObject().put("text", "My Artist"))
                        .put(JSONObject().put("text", " • "))
                        .put(JSONObject().put("text", "Album"))
                        .put(JSONObject().put("text", " • "))
                        .put(JSONObject().put("text", "2021"))
                )
            )
            .put(
                "thumbnail",
                JSONObject().put(
                    "musicThumbnailRenderer",
                    JSONObject().put(
                        "thumbnail",
                        JSONObject().put(
                            "thumbnails",
                            JSONArray()
                                .put(JSONObject().put("url", "https://img/small.jpg").put("width", 60))
                                .put(JSONObject().put("url", "https://img/large.jpg").put("width", 544))
                        )
                    )
                )
            )
            .put(
                "buttons",
                JSONArray().put(
                    JSONObject().put(
                        "musicPlayButtonRenderer",
                        JSONObject().put(
                            "playNavigationEndpoint",
                            JSONObject().put("watchEndpoint", JSONObject().put("playlistId", "OLAK5uy_ABC123"))
                        )
                    )
                )
            )
        val shelf = JSONObject().put(
            "musicShelfRenderer",
            JSONObject().put(
                "contents",
                JSONArray()
                    .put(responsive("Track One", "My Artist • My Album • 3:20", "vid1", "https://img/t1.jpg"))
                    .put(responsive("Track Two", "My Artist • My Album • 4:05", "vid2", "https://img/t2.jpg"))
                    .put(responsive("Track One (dup)", "My Artist • My Album • 3:20", "vid1"))
            )
        )
        val sectionContents = JSONArray()
            .put(JSONObject().put("musicResponsiveHeaderRenderer", header))
            .put(shelf)
        return JSONObject().put(
            "contents",
            JSONObject().put(
                "twoColumnBrowseResultsRenderer",
                JSONObject().put(
                    "tabs",
                    JSONArray().put(
                        JSONObject().put(
                            "tabRenderer",
                            JSONObject().put(
                                "content",
                                JSONObject().put(
                                    "sectionListRenderer",
                                    JSONObject().put("contents", sectionContents)
                                )
                            )
                        )
                    )
                )
            )
        ).toString()
    }

    private fun artistJson(): String {
        val header = JSONObject()
            .put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Artist X"))))
            .put("description", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "A short bio about Artist X."))))
            .put(
                "thumbnail",
                JSONObject().put(
                    "musicThumbnailRenderer",
                    JSONObject().put(
                        "thumbnail",
                        JSONObject().put(
                            "thumbnails",
                            JSONArray().put(JSONObject().put("url", "https://img/artist.jpg").put("width", 500))
                        )
                    )
                )
            )
            .put(
                "buttons",
                JSONArray().put(
                    JSONObject().put(
                        "musicPlayButtonRenderer",
                        JSONObject().put(
                            "playNavigationEndpoint",
                            JSONObject().put("watchPlaylistEndpoint", JSONObject().put("playlistId", "RDEM12345"))
                        )
                    )
                )
            )
        val topSongsShelf = JSONObject().put(
            "musicShelfRenderer",
            JSONObject()
                .put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Top songs"))))
                .put(
                    "contents",
                    JSONArray()
                        .put(responsive("Hit One", "Artist X • Album A • 3:45", "song1"))
                        .put(responsive("Hit Two", "Artist X • Album B • 2:58", "song2"))
                )
        )
        val albumsCarousel = JSONObject().put(
            "musicCarouselShelfRenderer",
            JSONObject()
                .put(
                    "header",
                    JSONObject().put(
                        "musicCarouselShelfBasicHeaderRenderer",
                        JSONObject().put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Albums"))))
                    )
                )
                .put(
                    "contents",
                    JSONArray()
                        .put(twoRow("Album A", "2020", browseId = "MPREb_A1"))
                        .put(twoRow("Album B", "2022", browseId = "MPREb_B2"))
                        .put(twoRow("Album A", "2020", browseId = "MPREb_A1"))
                )
        )
        val sectionContents = JSONArray()
            .put(JSONObject().put("musicImmersiveHeaderRenderer", header))
            .put(topSongsShelf)
            .put(albumsCarousel)
        return JSONObject().put(
            "contents",
            JSONObject().put(
                "singleColumnBrowseResultsRenderer",
                JSONObject().put(
                    "tabs",
                    JSONArray().put(
                        JSONObject().put(
                            "tabRenderer",
                            JSONObject().put(
                                "content",
                                JSONObject().put(
                                    "sectionListRenderer",
                                    JSONObject().put("contents", sectionContents)
                                )
                            )
                        )
                    )
                )
            )
        ).toString()
    }

    private fun radioJson(): String {
        val panelItems = JSONArray()
            .put(
                JSONObject().put(
                    "playlistPanelVideoRenderer",
                    JSONObject()
                        .put("videoId", "seed1")
                        .put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Seed Song"))))
                        .put("longBylineText", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Artist S"))))
                        .put("lengthText", JSONObject().put("simpleText", "3:00"))
                        .put("thumbnail", JSONObject().put("thumbnails", JSONArray().put(JSONObject().put("url", "https://img/seed.jpg").put("width", 120))))
                )
            )
        for (i in 0 until 30) {
            panelItems.put(
                JSONObject().put(
                    "playlistPanelVideoRenderer",
                    JSONObject()
                        .put("videoId", "rel$i")
                        .put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Related $i"))))
                        .put(
                            "longBylineText",
                            JSONObject().put(
                                "runs",
                                JSONArray()
                                    .put(JSONObject().put("text", "Artist $i"))
                                    .put(JSONObject().put("text", " • "))
                                    .put(JSONObject().put("text", "Album"))
                            )
                        )
                        .put("lengthText", JSONObject().put("simpleText", "4:" + (10 + i % 40)))
                        .put("thumbnail", JSONObject().put("thumbnails", JSONArray().put(JSONObject().put("url", "https://img/r$i.jpg").put("width", 120))))
                )
            )
        }
        // duplicate of rel0
        panelItems.put(
            JSONObject().put(
                "playlistPanelVideoRenderer",
                JSONObject()
                    .put("videoId", "rel0")
                    .put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Related 0 dup"))))
                    .put("longBylineText", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Artist 0"))))
            )
        )
        // already in queue
        panelItems.put(
            JSONObject().put(
                "playlistPanelVideoRenderer",
                JSONObject()
                    .put("videoId", "existing1")
                    .put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Already Queued"))))
                    .put("longBylineText", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Artist E"))))
            )
        )
        return JSONObject().put(
            "contents",
            JSONObject().put(
                "singleColumnMusicWatchNextResultsRenderer",
                JSONObject().put(
                    "tabbedRenderer",
                    JSONObject().put(
                        "watchNextTabbedResultsRenderer",
                        JSONObject().put(
                            "tabs",
                            JSONArray().put(
                                JSONObject().put(
                                    "tabRenderer",
                                    JSONObject().put(
                                        "content",
                                        JSONObject().put(
                                            "musicQueueRenderer",
                                            JSONObject().put(
                                                "content",
                                                JSONObject().put(
                                                    "playlistPanelRenderer",
                                                    JSONObject().put("contents", panelItems)
                                                )
                                            )
                                        )
                                    )
                                )
                            )
                        )
                    )
                )
            )
        ).toString()
    }

    // ------------------------------------------------------------ Home tests

    @Test
    fun parseHome_shelvesCappedTo6And12Items() {
        val result = client.parseHomeJson(homeJson(7, 15))
        assertEquals(6, result.shelves.size)
        for (shelf in result.shelves) {
            assertEquals(12, shelf.items.size)
            assertTrue(shelf.title.startsWith("Shelf"))
        }
        assertEquals("TOKEN123", result.continuation)
        assertTrue(result.shelves[0].items.any { it.type == ShelfItemType.ALBUM && it.browseId.startsWith("MPREb_") })
        assertTrue(result.shelves[0].items.any { it.type == ShelfItemType.ARTIST && it.browseId.startsWith("UC") })
        assertTrue(result.shelves[0].items.any { it.type == ShelfItemType.SONG && it.videoId.startsWith("vid_") })
    }

    @Test
    fun parseHome_handlesMalformedOrChangedShapeSafely() {
        val empty = client.parseHomeJson("{}")
        assertTrue(empty.shelves.isEmpty())
        assertNull(empty.continuation)

        val broken = client.parseHomeJson("not-json")
        assertTrue(broken.shelves.isEmpty())
        assertNull(broken.continuation)

        val unknownShape = client.parseHomeJson(
            """{"contents":{"singleColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[{"musicCarouselShelfRenderer":{"header":{"musicCarouselShelfBasicHeaderRenderer":{"title":{"simpleText":"Weird"}}},"contents":[{"unknownRenderer":{}}]}}]}}}}]}}}"""
        )
        assertTrue(unknownShape.shelves.isEmpty())
    }

    @Test
    fun parseHome_skipsEmptyShelves() {
        val json = JSONObject().put(
            "contents",
            JSONObject().put(
                "sectionListRenderer",
                JSONObject().put(
                    "contents",
                    JSONArray()
                        .put(
                            JSONObject().put(
                                "musicCarouselShelfRenderer",
                                JSONObject()
                                    .put("header", JSONObject().put("musicCarouselShelfBasicHeaderRenderer", JSONObject().put("title", JSONObject().put("simpleText", "Empty"))))
                                    .put("contents", JSONArray())
                            )
                        )
                        .put(
                            JSONObject().put(
                                "musicShelfRenderer",
                                JSONObject()
                                    .put("title", JSONObject().put("simpleText", "Real"))
                                    .put("contents", JSONArray().put(responsive("One", "Art", "v1")))
                            )
                        )
                )
            )
        ).toString()
        val result = client.parseHomeJson(json)
        assertEquals(1, result.shelves.size)
        assertEquals("Real", result.shelves[0].title)
        assertEquals("v1", result.shelves[0].items[0].videoId)
    }

    @Test
    fun parseSearchShelfItems_prefersPrimaryNavigationEndpoint() {
        // Album row: subtitle run links to the artist (UC...), row nav links to the album (MPREb_...).
        val subtitleText = JSONObject().put(
            "runs",
            JSONArray()
                .put(JSONObject().put("text", "Album").put("navigationEndpoint", JSONObject().put("browseEndpoint", JSONObject().put("browseId", "UC_ARTIST"))))
                .put(JSONObject().put("text", " • System Of A Down • 2005"))
        )
        val flex = JSONArray()
            .put(
                JSONObject().put(
                    "musicResponsiveListItemFlexColumnRenderer",
                    JSONObject().put("text", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Mezmerize"))))
                )
            )
            .put(
                JSONObject().put(
                    "musicResponsiveListItemFlexColumnRenderer",
                    JSONObject().put("text", subtitleText)
                )
            )
        val row = JSONObject().put(
            "musicResponsiveListItemRenderer",
            JSONObject()
                .put("flexColumns", flex)
                .put("navigationEndpoint", JSONObject().put("browseEndpoint", JSONObject().put("browseId", "MPREb_ALBUM")))
        )
        val json = JSONObject().put(
            "contents",
            JSONObject().put(
                "sectionListRenderer",
                JSONObject().put("contents", JSONArray().put(JSONObject().put("musicShelfRenderer", JSONObject().put("contents", JSONArray().put(row)))))
            )
        )
        val items = client.parseSearchShelfItemsJson(json.toString())
        assertEquals(1, items.size)
        assertEquals(ShelfItemType.ALBUM, items[0].type)
        assertEquals("MPREb_ALBUM", items[0].browseId)
        assertEquals("Mezmerize", items[0].title)
    }

    // ------------------------------------------------------------ Album tests

    @Test
    fun parseAlbum_extractsHeaderAndTracks() {
        val album = client.parseAlbumJson(albumJson(), "MPREb_ALBUM")
        assertNotNull(album)
        album!!
        assertEquals("MPREb_ALBUM", album.browseId)
        assertEquals("My Album", album.title)
        assertEquals("My Artist", album.artist)
        assertEquals("2021", album.year)
        assertEquals("https://img/large.jpg", album.thumbnailUrl)
        assertEquals("OLAK5uy_ABC123", album.playlistId)
        assertEquals(2, album.tracks.size)
        assertEquals("vid1", album.tracks[0].videoId)
        assertEquals("Track One", album.tracks[0].title)
        assertEquals("My Artist", album.tracks[0].artist)
        assertEquals("My Album", album.tracks[0].album)
        assertEquals(200_000L, album.tracks[0].durationMs)
        assertEquals("https://img/t1.jpg", album.tracks[0].thumbnailUrl)
        assertEquals("vid2", album.tracks[1].videoId)
    }

    @Test
    fun parseAlbum_usesStraplineArtistAndIgnoresDurationSubtitle() {
        val header = JSONObject()
            .put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Mezmerize"))))
            .put("subtitle", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Album • 2005"))))
            .put("secondSubtitle", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "11 songs • 36 minutes"))))
            .put("straplineTextOne", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "System Of A Down"))))
        val trackRow = responsive("B.Y.O.B.", "", "v1")
        val shelf = JSONObject().put(
            "musicShelfRenderer",
            JSONObject().put("contents", JSONArray().put(trackRow))
        )
        val json = JSONObject()
            .put("contents", JSONObject().put("twoColumnBrowseResultsRenderer", JSONObject().put("tabs", JSONArray().put(JSONObject().put("tabRenderer", JSONObject().put("content", JSONObject().put("sectionListRenderer", JSONObject().put("contents", JSONArray().put(JSONObject().put("musicResponsiveHeaderRenderer", header)).put(shelf)))))))))
            .toString()
        val album = client.parseAlbumJson(json, "MPREb_X")
        assertNotNull(album)
        album!!
        assertEquals("System Of A Down", album.artist)
        assertEquals("2005", album.year)
        assertEquals(1, album.tracks.size)
        assertEquals("System Of A Down", album.tracks[0].artist)
        assertEquals("Mezmerize", album.tracks[0].album)
    }

    @Test
    fun parseSearchTracks_extractsArtistFromSubtitle() {
        val row = responsive("Revenga", "Song • System Of A Down • Mezmerize • 3:49", "v1")
        val json = JSONObject().put(
            "contents",
            JSONObject().put("sectionListRenderer", JSONObject().put("contents", JSONArray().put(JSONObject().put("musicShelfRenderer", JSONObject().put("contents", JSONArray().put(row))))))
        ).toString()
        val tracks = client.parseSearchJson(json)
        assertEquals(1, tracks.size)
        assertEquals("Revenga", tracks[0].title)
        assertEquals("System Of A Down", tracks[0].artist)
        assertEquals("Mezmerize", tracks[0].album)
        assertEquals(229_000L, tracks[0].durationMs)
    }

    @Test
    fun parseAlbum_invalidJsonReturnsNullSafely() {
        assertNull(client.parseAlbumJson("{}", "MPREb_X"))
        assertNull(client.parseAlbumJson("not-json", "MPREb_X"))
    }

    // ------------------------------------------------------------ Artist tests

    @Test
    fun parseArtist_extractsTopSongsAndAlbums() {
        val artist = client.parseArtistJson(artistJson(), "UC_ARTIST")
        assertNotNull(artist)
        artist!!
        assertEquals("Artist X", artist.name)
        assertEquals("A short bio about Artist X.", artist.description)
        assertEquals("https://img/artist.jpg", artist.thumbnailUrl)
        assertEquals("RDEM12345", artist.radioPlaylistId)
        assertEquals(2, artist.topSongs.size)
        assertEquals("song1", artist.topSongs[0].videoId)
        assertEquals("Hit One", artist.topSongs[0].title)
        assertEquals(2, artist.albums.size)
        assertEquals("MPREb_A1", artist.albums[0].browseId)
        assertEquals(ShelfItemType.ALBUM, artist.albums[0].type)
    }

    @Test
    fun parseArtist_invalidJsonReturnsNullSafely() {
        assertNull(client.parseArtistJson("{}", "UC_X"))
        assertNull(client.parseArtistJson("not-json", "UC_X"))
    }

    // ------------------------------------------------------------ Radio tests

    @Test
    fun parseRadio_filtersSeedExistingAndDuplicates() {
        val tracks = client.parseRadioJson(radioJson(), "seed1", setOf("existing1"))
        assertTrue(tracks.size in 15..20)
        assertFalse(tracks.any { it.videoId == "seed1" })
        assertFalse(tracks.any { it.videoId == "existing1" })
        assertEquals(tracks.size, tracks.map { it.videoId }.toSet().size)
        assertEquals("rel0", tracks[0].videoId)
        assertEquals("Related 0", tracks[0].title)
        assertEquals("Artist 0", tracks[0].artist)
        assertTrue(tracks[0].durationMs > 0L)
    }

    @Test
    fun parseRadio_respectsLimit() {
        val tracks = client.parseRadioJson(radioJson(), "seed1", emptySet(), limit = 15)
        assertEquals(15, tracks.size)
        val capped = client.parseRadioJson(radioJson(), "seed1", emptySet(), limit = 99)
        assertEquals(20, capped.size)
    }

    @Test
    fun parseRadio_badJsonReturnsEmpty() {
        assertTrue(client.parseRadioJson("not-json", "seed1").isEmpty())
        assertTrue(client.parseRadioJson("{}", "seed1").isEmpty())
    }

    // ------------------------------------------------------------ Repository cache tests

    @Test
    fun browseRepository_cachesHomeAndRespectsTtlAndForceRefresh() {
        var now = 1_000L
        val homeCalls = AtomicInteger(0)
        val repo = OnlineBrowseRepository(
            maxEntries = 4,
            ttlMs = 15 * 60 * 1000L,
            nowMs = { now },
            homeFetcher = {
                homeCalls.incrementAndGet()
                OnlineHomeResult(listOf(OnlineHomeShelf("S", listOf(OnlineShelfItem(ShelfItemType.SONG, "T", videoId = "v")))))
            },
            albumFetcher = { null },
            artistFetcher = { null }
        )
        assertEquals(1, repo.home().shelves.size)
        assertEquals(1, repo.home().shelves.size)
        assertEquals(1, homeCalls.get())
        assertNotNull(repo.cachedHome())

        repo.home(forceRefresh = true)
        assertEquals(2, homeCalls.get())

        now += 15 * 60 * 1000L + 1
        assertNull(repo.cachedHome())
        repo.home()
        assertEquals(3, homeCalls.get())
    }

    @Test
    fun browseRepository_cachesAlbumAndEvictsLruBeyondCapacity() {
        val albumCalls = AtomicInteger(0)
        val repo = OnlineBrowseRepository(
            maxEntries = 2,
            nowMs = { 500L },
            homeFetcher = { OnlineHomeResult(emptyList()) },
            albumFetcher = { id ->
                albumCalls.incrementAndGet()
                OnlineAlbumDetail(id, "Title $id", "Art", "2024", "", "", emptyList())
            },
            artistFetcher = { null }
        )
        assertNotNull(repo.album("MPREb_1"))
        assertNotNull(repo.album("MPREb_1"))
        assertEquals(1, albumCalls.get())
        assertNotNull(repo.album("MPREb_2"))
        assertEquals(2, albumCalls.get())
        // Touch MPREb_1 so MPREb_2 becomes LRU
        assertNotNull(repo.album("MPREb_1"))
        assertNotNull(repo.album("MPREb_3"))
        assertNull(repo.cachedAlbum("MPREb_2"))
        assertNotNull(repo.cachedAlbum("MPREb_1"))
        assertNotNull(repo.cachedAlbum("MPREb_3"))
    }

    @Test
    fun radioRepository_guardBlocksConcurrentDoubleFetchAndDedupes() {
        val calls = AtomicInteger(0)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val repo = OnlineRadioRepository(
            ttlMs = 10 * 60 * 1000L,
            nowMs = { 1_000L },
            fetcher = { seed, _, _ ->
                calls.incrementAndGet()
                started.countDown()
                release.await(2, TimeUnit.SECONDS)
                listOf(
                    OnlineTrack("a", "A", "Artist"),
                    OnlineTrack("a", "A duplicate", "Artist"),
                    OnlineTrack(seed, "Seed", "Artist"),
                    OnlineTrack("b", "B", "Artist")
                )
            }
        )
        var firstResult: List<OnlineTrack> = emptyList()
        val worker = Thread { firstResult = repo.fetchRadioTracks("seed1") }
        worker.start()
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertTrue(repo.isInFlight("seed1"))

        // Second concurrent call must be rejected by the single-flight guard.
        val second = repo.fetchRadioTracks("seed1")
        assertTrue(second.isEmpty())
        assertEquals(1, calls.get())

        release.countDown()
        worker.join(2_000L)
        assertFalse(repo.isInFlight("seed1"))
        assertEquals(listOf("a", "b"), firstResult.map { it.videoId })

        // Cached result is reused and filtered against existing queue ids.
        val filtered = repo.fetchRadioTracks("seed1", existingVideoIds = setOf("a"))
        assertEquals(listOf("b"), filtered.map { it.videoId })
        assertEquals(1, calls.get())

        // Guard can be acquired again after release.
        val guardedAgain = repo.fetchRadioTracks("seed2", existingVideoIds = setOf("a", "b"))
        assertTrue(guardedAgain.isEmpty())
        assertEquals(2, calls.get())
    }

    @Test
    fun radioRepository_fetcherFailureReturnsEmptyAndReleasesGuard() {
        val repo = OnlineRadioRepository(
            nowMs = { 1_000L },
            fetcher = { _, _, _ -> throw RuntimeException("boom") }
        )
        assertTrue(repo.fetchRadioTracks("seedX").isEmpty())
        assertFalse(repo.isInFlight("seedX"))
    }
}
