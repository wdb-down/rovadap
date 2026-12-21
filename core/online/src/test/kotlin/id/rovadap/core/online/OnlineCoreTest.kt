package id.rovadap.core.online

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class OnlineCoreTest {

    @Test
    fun selectBest_prefersItag251() {
        val cands = listOf(
            mapOf("itag" to 140, "mimeType" to "audio/mp4", "bitrate" to 128000, "url" to "u140"),
            mapOf("itag" to 251, "mimeType" to "audio/webm", "bitrate" to 160000, "url" to "u251")
        )
        val best = OnlineStreamResolver.selectBest(cands)
        assertNotNull(best)
        assertEquals(251, best!!["itag"])
    }

    @Test
    fun selectBest_fallsBackTo140() {
        val cands = listOf(
            mapOf("itag" to 140, "mimeType" to "audio/mp4", "bitrate" to 128000, "url" to "u140")
        )
        val best = OnlineStreamResolver.selectBest(cands)
        assertNotNull(best)
        assertEquals(140, best!!["itag"])
    }

    @Test
    fun selectBest_emptyReturnsNull() {
        assertNull(OnlineStreamResolver.selectBest(emptyList()))
    }

    @Test
    fun expiryCache_roundtrip() {
        val resolver = OnlineStreamResolver()
        val stream = ResolvedStream("http://x", "audio/webm", 160, 251, OnlineStreamResolver.expiryFromNow(1000))
        resolver.store("v1", stream)
        assertNotNull(resolver.cached("v1"))
        // expired
        val expired = ResolvedStream("http://x", "audio/webm", 160, 251, System.currentTimeMillis() - 1)
        resolver.store("v2", expired)
        assertNull(resolver.cached("v2"))
    }

    @Test
    fun networkGuard_evaluate() {
        assertEquals(NetworkStatus.NO_INTERNET, OnlineNetworkGuard.evaluate(false, true))
        assertEquals(NetworkStatus.BLOCKED, OnlineNetworkGuard.evaluate(true, false))
        assertEquals(NetworkStatus.BLOCKED, OnlineNetworkGuard.evaluate(true, true, RuntimeException("x")))
        assertEquals(NetworkStatus.OK, OnlineNetworkGuard.evaluate(true, true))
    }

    @Test
    fun parseSearch_extractsTracks() {
        val json = """
        {
          "contents": {
            "tabbedSearchResultsRenderer": {
              "tabs": [{
                "tabRenderer": {
                  "content": {
                    "sectionListRenderer": {
                      "contents": [{
                        "musicShelfRenderer": {
                          "contents": [{
                            "musicResponsiveListItemRenderer": {
                              "flexColumns": [
                                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Song Title"}]}}},
                                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Artist Name"}]}}}
                              ],
                              "thumbnail": {"musicThumbnailRenderer":{"thumbnail":{"thumbnails":[{"url":"http://img/1.jpg","width":120}]}}},
                              "overlay": {"musicItemThumbnailOverlayRenderer":{"content":{"musicPlayButtonRenderer":{"playNavigationEndpoint":{"watchEndpoint":{"videoId":"abc123"}}}}}}
                            }
                          }]
                        }
                      }]
                    }
                  }
                }
              }]
            }
          }
        }
        """.trimIndent()
        val client = InnertubeClient()
        val tracks = client.parseSearchJson(json)
        assertTrue(tracks.isNotEmpty())
        assertEquals("abc123", tracks[0].videoId)
        assertEquals("Song Title", tracks[0].title)
    }

    @Test
    fun parsePlayer_returnsNullWhenNotPlayable() {
        val json = """
        {
          "playabilityStatus": { "status": "LOGIN_REQUIRED", "reason": "Sign in to confirm you're not a bot" },
          "streamingData": { "adaptiveFormats": [] }
        }
        """.trimIndent()
        val client = InnertubeClient()
        assertNull(client.parsePlayerJson(json, "vid1"))
    }

    @Test
    fun parsePlayer_returnsStreamWhenOk() {
        val json = """
        {
          "playabilityStatus": { "status": "OK" },
          "streamingData": {
            "adaptiveFormats": [
              { "itag": 251, "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 160000, "contentLength": "5093144", "url": "https://example.com/audio.webm" },
              { "itag": 140, "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 128000, "contentLength": "4639638", "url": "https://example.com/audio.m4a" }
            ]
          }
        }
        """.trimIndent()
        val client = InnertubeClient()
        val stream = client.parsePlayerJson(json, "vid1")
        assertNotNull(stream)
        assertEquals(251, stream!!.itag)
        assertEquals("audio/webm", stream.mimeType)
        assertEquals(5093144L, stream.contentLength)
        assertTrue(stream.url.startsWith("https://"))
    }

    @Test
    fun parsePlayer_returnsNullWhenOnlyCipher() {
        val json = """
        {
          "playabilityStatus": { "status": "OK" },
          "streamingData": {
            "adaptiveFormats": [
              { "itag": 251, "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 160000, "signatureCipher": "s=abc&sp=sig&url=https://example.com/x" }
            ]
          }
        }
        """.trimIndent()
        val client = InnertubeClient()
        assertNull(client.parsePlayerJson(json, "vid1"))
    }

    @Test
    fun clientHeaders_matchClientProfileUserAgentAndIds() {
        val client = InnertubeClient()
        val iosProfile = InnertubeClient.STREAM_CLIENTS.first { it.key == "IOS_21_03_1" }
        val iosHeaders = client.buildClientHeaders(iosProfile)
        assertEquals(iosProfile.userAgent, iosHeaders["User-Agent"])
        assertEquals("5", iosHeaders["X-YouTube-Client-Name"])
        assertEquals("21.03.1", iosHeaders["X-YouTube-Client-Version"])
        assertEquals("1", iosHeaders["X-Goog-Api-Format-Version"])

        val vrProfile = InnertubeClient.STREAM_CLIENTS.first { it.key == "ANDROID_VR_1_43_32" }
        val vrBody = client.buildPlayerRequestBody("Hgr5B2PxELM", vrProfile)
        val clientJson = vrBody.getJSONObject("context").getJSONObject("client")
        assertEquals("ANDROID_VR", clientJson.getString("clientName"))
        assertEquals("1.43.32", clientJson.getString("clientVersion"))
        assertEquals(32, clientJson.getInt("androidSdkVersion"))
    }

    @Test
    fun streamResolverImpl_invalidatesAndExcludesFailedClient() {
        val cache = OnlineStreamResolver()
        cache.store(
            "vid1",
            ResolvedStream(
                url = "https://stale.example/stream",
                mimeType = "audio/webm",
                bitrateKbps = 160,
                itag = 251,
                expiresAtMs = OnlineStreamResolver.expiryFromNow(),
                userAgent = "com.google.ios.youtube/21.03.1",
                clientKey = "IOS_21_03_1"
            )
        )
        val impl = OnlineStreamResolverImpl(cache = cache)
        val cachedReq = impl.resolveRequest("vid1")
        assertNotNull(cachedReq)
        assertEquals("com.google.ios.youtube/21.03.1", cachedReq!!.userAgent)
        assertEquals("IOS_21_03_1", cachedReq.clientKey)

        impl.invalidate("vid1")
        assertNull(cache.cached("vid1"))
    }

    @Test
    fun parseVisitorDataFromHtml_extractsTokenSafely() {
        val client = InnertubeClient()
        val html = """<script>ytcfg.set({"INNERTUBE_CONTEXT":{"client":{"visitorData":"Cgs5MWstdHJIWUdWQSj-nIrZBjIKCgJJRBIEGgAgS0gB"}}});</script>"""
        assertEquals(
            "Cgs5MWstdHJIWUdWQSj-nIrZBjIKCgJJRBIEGgAgS0gB",
            client.parseVisitorDataFromHtml(html)
        )
        assertNull(client.parseVisitorDataFromHtml("<html>no token</html>"))
    }

    @Test
    fun visitorData_validation_rejectsLongAndInvalid() {
        val client = InnertubeClient()
        val longStr = "a".repeat(450)
        assertFalse(InnertubeClient.isValidVisitorData(longStr))
        assertFalse(client.isValidVisitorData(longStr))
        assertFalse(InnertubeClient.isValidVisitorData(""))
        assertFalse(InnertubeClient.isValidVisitorData("short"))
        assertTrue(InnertubeClient.isValidVisitorData("Cgs5MWstdHJIWUdWQSj-nIrZBjIKCgJJRBIEGgAgS0gB"))
    }

    @Test
    fun hostSelection_youtubeClientsUseYoutubeHost() {
        val client = InnertubeClient()
        val vr = InnertubeClient.STREAM_CLIENTS.first { it.key == "ANDROID_VR_1_65_10" }
        assertEquals("https://www.youtube.com", client.hostForClient(vr))
        assertEquals("https://www.youtube.com", InnertubeClient.hostForClient(vr))
        val ios = InnertubeClient.STREAM_CLIENTS.first { it.key == "IOS_21_03_1" }
        assertEquals("https://www.youtube.com", client.hostForClient(ios))
        val music = InnertubeClient.STREAM_CLIENTS.first { it.key == "ANDROID_MUSIC_6_37_50" }
        assertEquals("https://music.youtube.com", client.hostForClient(music))
        assertTrue(client.playerEndpoint(vr, "vid1").contains("/youtubei/v1/player"))
    }

    @Test
    fun streamClients_prioritizeVisionOs() {
        assertEquals("VISIONOS_1_02", InnertubeClient.STREAM_CLIENTS.first().key)
        assertTrue(InnertubeClient.STREAM_CLIENTS.any { it.key == "ANDROID_VR_1_65_10" })
    }
}