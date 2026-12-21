package id.rovadap.core.online

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class OnlineAuthAndThumbnailTest {

    // ------------------------------------------------------------ Auth helper

    @Test
    fun sapisidHash_MatchesStandardSha1Format() {
        // SHA-1 input uses SPACES: sha1("1700000000 abc123 https://music.youtube.com")
        val expected = "597a8411c1c01f9c14cea84b6ec377b76d93be6e"
        assertEquals(expected, YouTubeAuthHelper.sha1Hex("1700000000 abc123 https://music.youtube.com"))
        assertEquals("1700000000_$expected", YouTubeAuthHelper.sapisidHash("abc123", 1700000000L))
        // Must NOT use the old underscore-separated input.
        assertFalse(expected == YouTubeAuthHelper.sha1Hex("1700000000_abc123_https://music.youtube.com"))
    }

    @Test
    fun extractSapisid_PrefersSapisidThenFallback() {
        val cookie = "SID=aaa; SAPISID=real_sapisid; HSID=bbb; __Secure-3PAPISID=fallback; PREF=xyz"
        assertEquals("real_sapisid", YouTubeAuthHelper.extractSapisid(cookie))
        assertEquals(
            "fallback",
            YouTubeAuthHelper.extractSapisid("SID=aaa; __Secure-3PAPISID=fallback; PREF=xyz")
        )
        assertEquals("", YouTubeAuthHelper.extractSapisid("SID=aaa; PREF=xyz"))
    }

    @Test
    fun buildAuthHeaders_HasWebAuthFields() {
        val headers = YouTubeAuthHelper.buildAuthHeaders(
            cookie = "SAPISID=abc123; __Secure-3PAPISID=xyz",
            sapisid = "abc123",
            unixSec = 1700000000L
        )
        assertEquals(
            "SAPISIDHASH 1700000000_597a8411c1c01f9c14cea84b6ec377b76d93be6e",
            headers["Authorization"]
        )
        assertEquals("SAPISID=abc123; __Secure-3PAPISID=xyz", headers["Cookie"])
        assertEquals("https://music.youtube.com", headers["X-Origin"])
        assertEquals("https://music.youtube.com", headers["Origin"])
        assertEquals("https://music.youtube.com/", headers["Referer"])
        assertEquals("0", headers["X-Goog-AuthUser"])
        assertEquals("1", headers["X-Goog-Api-Format-Version"])
    }

    @Test
    fun normalizeCookieInput_StripsPrefixAndNewlines() {
        assertEquals(
            "SAPISID=abc; PREF=1",
            YouTubeAuthHelper.normalizeCookieInput("Cookie: SAPISID=abc;\nPREF=1")
        )
    }

    // ------------------------------------------------------------ Player guest-only

    @Test
    fun playerHeaders_NeverContainCookieOrAuthorization() {
        val auth = YouTubeAuth("SAPISID=abc123; __Secure-3PAPISID=xyz", "abc123")
        val client = InnertubeClient(authProvider = { auth })

        val playerHeaders = client.buildPlayerHeadersForTest(InnertubeClient.WEB_REMIX_PROFILE)
        assertFalse(playerHeaders.containsKey("Cookie"))
        assertFalse(playerHeaders.containsKey("Authorization"))
        assertFalse(playerHeaders.values.any { it.contains("SAPISIDHASH") })

        val webHeaders = client.buildWebHeadersForTest(InnertubeClient.WEB_REMIX_PROFILE)
        assertTrue(webHeaders["Authorization"]?.startsWith("SAPISIDHASH ") == true)
        assertEquals(auth.cookie, webHeaders["Cookie"])
        assertEquals("https://music.youtube.com", webHeaders["X-Origin"])
        assertEquals("0", webHeaders["X-Goog-AuthUser"])
        assertEquals("67", playerHeaders["X-YouTube-Client-Name"])
    }

    @Test
    fun playerBody_HasContentCheckAndRacyCheckOkForEveryClient() {
        val client = InnertubeClient(authProvider = { null })
        val profiles = InnertubeClient.STREAM_CLIENTS +
            listOf(InnertubeClient.EMBEDDED_PROFILE, InnertubeClient.AGE_GATE_AUTH_PROFILE)
        for (profile in profiles) {
            val body = client.buildPlayerRequestBody("dQw4w9WgXcQ", profile)
            assertTrue("contentCheckOk missing for ${profile.key}", body.optBoolean("contentCheckOk", false))
            assertTrue("racyCheckOk missing for ${profile.key}", body.optBoolean("racyCheckOk", false))
            assertEquals("dQw4w9WgXcQ", body.optString("videoId"))
        }
    }

    @Test
    fun embeddedProfile_UsesVersion2Client85AndThirdPartyEmbed() {
        val embedded = InnertubeClient.EMBEDDED_PROFILE
        assertEquals("TVHTML5_SIMPLY_EMBEDDED_PLAYER", embedded.clientName)
        assertEquals("2.0", embedded.clientVersion)
        assertEquals("85", embedded.clientId)
        val client = InnertubeClient(authProvider = { null })
        val body = client.buildPlayerRequestBody("abc", embedded)
        val thirdParty = body.optJSONObject("context")?.optJSONObject("thirdParty")
        assertEquals("https://www.youtube.com/", thirdParty?.optString("embedUrl"))
        val headers = client.buildPlayerHeadersForTest(embedded)
        assertEquals("85", headers["X-YouTube-Client-Name"])
        assertFalse(headers.containsKey("Cookie"))
        assertFalse(headers.containsKey("Authorization"))
    }

    @Test
    fun ageGateStatus_Detection() {
        val client = InnertubeClient(authProvider = { null })
        assertTrue(client.isAgeGateStatusForTest("LOGIN_REQUIRED"))
        assertTrue(client.isAgeGateStatusForTest("AGE_CHECK_REQUIRED"))
        assertTrue(client.isAgeGateStatusForTest("CONTENT_CHECK_REQUIRED"))
        assertFalse(client.isAgeGateStatusForTest("OK"))
        assertFalse(client.isAgeGateStatusForTest("ERROR"))
        assertFalse(client.isAgeGateStatusForTest("UNPLAYABLE"))
    }

    @Test
    fun ageGateAuthHeaders_IncludeSapisidHashCookieAndOrigin() {
        val auth = YouTubeAuth("SAPISID=abc123; __Secure-3PAPISID=xyz", "abc123")
        val client = InnertubeClient(authProvider = { auth })
        val headers = client.buildAgeGateAuthHeadersForTest(auth)
        assertEquals("WEB_CREATOR", client.ageGateAuthClientKey())
        assertEquals("62", headers["X-YouTube-Client-Name"])
        assertTrue(headers["Authorization"]?.startsWith("SAPISIDHASH ") == true)
        assertEquals(auth.cookie, headers["Cookie"])
        assertEquals("https://www.youtube.com", headers["X-Origin"])
        assertEquals("0", headers["X-Goog-AuthUser"])
        // Auth headers never leak into the normal guest player path.
        for (profile in InnertubeClient.STREAM_CLIENTS) {
            val normal = client.buildPlayerHeadersForTest(profile)
            assertFalse(normal.containsKey("Cookie"))
            assertFalse(normal.containsKey("Authorization"))
        }
    }

    @Test
    fun webHeaders_GuestModeHasNoAuth() {
        val client = InnertubeClient(authProvider = { null })
        val webHeaders = client.buildWebHeadersForTest(InnertubeClient.WEB_REMIX_PROFILE)
        assertFalse(webHeaders.containsKey("Cookie"))
        assertFalse(webHeaders.containsKey("Authorization"))
    }

    // ------------------------------------------------------------ Thumbnails

    private fun twoRowWithThumb(
        title: String,
        browseId: String,
        thumbnailRendererKey: String,
        thumbWidths: List<Pair<Int, String>>
    ): JSONObject {
        val thumbs = JSONArray()
        for ((w, url) in thumbWidths) {
            thumbs.put(JSONObject().put("url", url).put("width", w).put("height", w))
        }
        val thumbContainer = JSONObject().put(
            "musicThumbnailRenderer",
            JSONObject().put("thumbnail", JSONObject().put("thumbnails", thumbs))
        )
        return JSONObject().put(
            "musicTwoRowItemRenderer",
            JSONObject()
                .put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", title))))
                .put("subtitle", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Artist"))))
                .put(thumbnailRendererKey, thumbContainer)
                .put(
                    "navigationEndpoint",
                    JSONObject().put("browseEndpoint", JSONObject().put("browseId", browseId))
                )
        )
    }

    private fun homeJson(vararg items: JSONObject): String {
        val contents = JSONArray()
        for (it in items) contents.put(it)
        val shelf = JSONObject().put(
            "musicCarouselShelfRenderer",
            JSONObject()
                .put(
                    "header",
                    JSONObject().put(
                        "musicCarouselShelfBasicHeaderRenderer",
                        JSONObject().put(
                            "title",
                            JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Shelf")))
                        )
                    )
                )
                .put("contents", contents)
        )
        return JSONObject().put(
            "contents",
            JSONObject().put("contents", JSONArray().put(shelf))
        ).toString()
    }

    @Test
    fun parseHome_ExtractsThumbnailRendererVariantsAndPicksMediumSize() {
        val client = InnertubeClient()
        val json = homeJson(
            // musicTwoRowItemRenderer real shape
            twoRowWithThumb(
                "Album A", "MPREb_A", "thumbnailRenderer",
                listOf(544 to "https://yt3.googleusercontent.com/a=w544-h544", 226 to "https://yt3.googleusercontent.com/a=w226-h226")
            ),
            // thumbnail.musicThumbnailRenderer.thumbnail.thumbnails
            twoRowWithThumb(
                "Album B", "MPREb_B", "thumbnail",
                listOf(120 to "https://yt3.googleusercontent.com/b=w120-h120", 240 to "https://yt3.googleusercontent.com/b=w240-h240")
            ),
            // direct thumbnail.thumbnails
            JSONObject().put(
                "musicTwoRowItemRenderer",
                JSONObject()
                    .put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Album C"))))
                    .put(
                        "thumbnail",
                        JSONObject().put("thumbnails", JSONArray()
                            .put(JSONObject().put("url", "https://i.ytimg.com/c/hqdefault.jpg").put("width", 480))
                            .put(JSONObject().put("url", "https://i.ytimg.com/c/mqdefault.jpg").put("width", 180)))
                    )
                    .put(
                        "navigationEndpoint",
                        JSONObject().put("browseEndpoint", JSONObject().put("browseId", "MPREb_C"))
                    )
            )
        )
        val home = client.parseHomeJson(json)
        val items = home.shelves[0].items
        assertEquals(3, items.size)
        assertEquals("https://yt3.googleusercontent.com/a=w226-h226", items[0].thumbnailUrl)
        assertEquals("https://yt3.googleusercontent.com/b=w240-h240", items[1].thumbnailUrl)
        assertEquals("https://i.ytimg.com/c/mqdefault.jpg", items[2].thumbnailUrl)
        assertTrue(items.all { it.thumbnailUrl.startsWith("https://") })
    }

    // ------------------------------------------------------------ Liked playlists

    @Test
    fun parseLikedPlaylists_ExtractsPlaylistsAndLikedMusic() {
        val client = InnertubeClient()
        val json = homeJson(
            twoRowWithThumb("Liked Music", "VLLM", "thumbnailRenderer", listOf(226 to "https://yt3.googleusercontent.com/lm=w226-h226")),
            twoRowWithThumb("My Playlist", "VLPLabc123", "thumbnailRenderer", listOf(226 to "https://yt3.googleusercontent.com/pl=w226-h226")),
            // Duplicate should be removed
            twoRowWithThumb("My Playlist", "VLPLabc123", "thumbnailRenderer", listOf(226 to "https://yt3.googleusercontent.com/pl=w226-h226"))
        )
        val items = client.parseLikedPlaylistsJson(json)
        assertEquals(2, items.size)
        assertEquals("Liked Music", items[0].title)
        assertEquals(ShelfItemType.PLAYLIST, items[0].type)
        assertEquals("LM", items[0].playlistId)
        assertEquals("https://yt3.googleusercontent.com/lm=w226-h226", items[0].thumbnailUrl)
        assertEquals("My Playlist", items[1].title)
        assertEquals("PLabc123", items[1].playlistId)
        assertNotNull(items[1].thumbnailUrl.takeIf { it.isNotBlank() })
    }

    @Test
    fun parseLikedPlaylists_ReadsGridRendererItemsAndSkipsNewPlaylistCard() {
        val client = InnertubeClient()
        // "New playlist" action card has no valid playlist browseId and must be skipped.
        val newPlaylistCard = JSONObject().put(
            "musicTwoRowItemRenderer",
            JSONObject()
                .put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "New playlist"))))
                .put("subtitle", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Create"))))
                .put("navigationEndpoint", JSONObject().put("browseEndpoint", JSONObject().put("browseId", "")))
        )
        val gridItems = JSONArray()
            .put(newPlaylistCard)
            .put(twoRowWithThumb("Liked Music", "VLLM", "thumbnailRenderer", listOf(226 to "https://yt3.googleusercontent.com/lm=w226-h226")))
            .put(twoRowWithThumb("My Playlist", "VLPLgrid123", "thumbnailRenderer", listOf(226 to "https://yt3.googleusercontent.com/pl=w226-h226")))
        val grid = JSONObject().put("gridRenderer", JSONObject().put("items", gridItems))
        val json = JSONObject()
            .put(
                "contents",
                JSONObject().put(
                    "singleColumnBrowseResultsRenderer",
                    JSONObject().put(
                        "tabs",
                        JSONArray().put(
                            JSONObject().put(
                                "tabRenderer",
                                JSONObject().put("content", grid)
                            )
                        )
                    )
                )
            ).toString()
        val items = client.parseLikedPlaylistsJson(json)
        assertEquals(2, items.size)
        assertEquals("Liked Music", items[0].title)
        assertEquals("VLLM", items[0].browseId)
        assertEquals("LM", items[0].playlistId)
        assertEquals("My Playlist", items[1].title)
        assertEquals("VLPLgrid123", items[1].browseId)
        assertEquals("PLgrid123", items[1].playlistId)
        assertTrue(items.all { it.type == ShelfItemType.PLAYLIST })
    }

    @Test
    fun repository_LibraryCategoryRoutesToLikedPlaylists() {
        val likedCalls = AtomicInteger(0)
        val repo = OnlineBrowseRepository(
            homeFetcher = { OnlineHomeResult(emptyList()) },
            albumFetcher = { null },
            artistFetcher = { null },
            newReleasesFetcher = { OnlineHomeResult(emptyList()) },
            chartsFetcher = { OnlineHomeResult(emptyList()) },
            likedPlaylistsFetcher = {
                likedCalls.incrementAndGet()
                OnlineHomeResult(
                    listOf(
                        OnlineHomeShelf(
                            "Pustaka",
                            listOf(OnlineShelfItem(ShelfItemType.PLAYLIST, "Liked Music", browseId = "VLLM", playlistId = "LM"))
                        )
                    )
                )
            }
        )
        val result = repo.home(category = OnlineBrowseRepository.CATEGORY_LIBRARY)
        assertEquals("Liked Music", result.shelves[0].items[0].title)
        assertEquals(1, likedCalls.get())
        repo.home(category = OnlineBrowseRepository.CATEGORY_LIBRARY)
        assertEquals(1, likedCalls.get())
        assertEquals("FEmusic_liked_playlists", OnlineBrowseRepository.CATEGORY_LIBRARY)
    }
}
