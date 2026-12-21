package id.rovadap.core.online

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class OnlineCategoryTest {

    private val client = InnertubeClient()

    private fun twoRow(title: String, subtitle: String, browseId: String): JSONObject =
        JSONObject().put(
            "musicTwoRowItemRenderer",
            JSONObject()
                .put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", title))))
                .put("subtitle", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", subtitle))))
                .put("navigationEndpoint", JSONObject().put("browseEndpoint", JSONObject().put("browseId", browseId)))
        )

    private fun browseJson(vararg shelfTitles: String): String {
        val shelves = JSONArray()
        for ((s, title) in shelfTitles.withIndex()) {
            shelves.put(
                JSONObject().put(
                    "musicCarouselShelfRenderer",
                    JSONObject()
                        .put(
                            "header",
                            JSONObject().put(
                                "musicCarouselShelfBasicHeaderRenderer",
                                JSONObject().put(
                                    "title",
                                    JSONObject().put("runs", JSONArray().put(JSONObject().put("text", title)))
                                )
                            )
                        )
                        .put(
                            "contents",
                            JSONArray()
                                .put(twoRow("Album $s-1", "Artist • 2026", "MPREb_${s}_1"))
                                .put(twoRow("Album $s-2", "Artist • 2025", "MPREb_${s}_2"))
                        )
                )
            )
        }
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
                                    JSONObject().put("contents", shelves)
                                )
                            )
                        )
                    )
                )
            )
        ).toString()
    }

    @Test
    fun parseBrowsePayloadsForNewReleasesAndCharts() {
        val newReleases = client.parseHomeJson(browseJson("New releases", "Trending now"))
        assertEquals(2, newReleases.shelves.size)
        assertEquals("New releases", newReleases.shelves[0].title)
        assertEquals("MPREb_0_1", newReleases.shelves[0].items[0].browseId)
        assertEquals(ShelfItemType.ALBUM, newReleases.shelves[0].items[0].type)

        val charts = client.parseHomeJson(browseJson("Charts", "Top 50"))
        assertEquals(2, charts.shelves.size)
        assertEquals("Charts", charts.shelves[0].title)
        assertTrue(charts.shelves[0].items.isNotEmpty())
    }

    @Test
    fun newReleasesFallbackPicksMatchingShelfFromExplore() {
        val explore = OnlineHomeResult(
            listOf(
                OnlineHomeShelf("Trending now", listOf(OnlineShelfItem(ShelfItemType.ALBUM, "A", browseId = "MPREb_1"))),
                OnlineHomeShelf("New releases", listOf(OnlineShelfItem(ShelfItemType.ALBUM, "B", browseId = "MPREb_2")))
            )
        )
        val picked = client.pickNewReleases(explore)
        assertEquals(1, picked.shelves.size)
        assertEquals("New releases", picked.shelves[0].title)

        val rilisBaru = OnlineHomeResult(
            listOf(OnlineHomeShelf("Rilis baru", listOf(OnlineShelfItem(ShelfItemType.ALBUM, "C", browseId = "MPREb_3"))))
        )
        assertEquals("Rilis baru", client.pickNewReleases(rilisBaru).shelves[0].title)

        val noMatch = OnlineHomeResult(
            listOf(OnlineHomeShelf("Trending now", listOf(OnlineShelfItem(ShelfItemType.ALBUM, "A", browseId = "MPREb_1"))))
        )
        val fallback = client.pickNewReleases(noMatch)
        assertEquals(1, fallback.shelves.size)
        assertEquals("Trending now", fallback.shelves[0].title)

        assertTrue(client.pickNewReleases(OnlineHomeResult(emptyList())).shelves.isEmpty())
    }

    @Test
    fun repositoryRoutesEachCategoryAndCachesPerTab() {
        val homeCalls = AtomicInteger(0)
        val newCalls = AtomicInteger(0)
        val chartCalls = AtomicInteger(0)
        val repo = OnlineBrowseRepository(
            maxEntries = 6,
            nowMs = { 1_000L },
            homeFetcher = {
                homeCalls.incrementAndGet()
                OnlineHomeResult(listOf(OnlineHomeShelf("Semua", listOf(OnlineShelfItem(ShelfItemType.SONG, "S", videoId = "v1")))))
            },
            albumFetcher = { null },
            artistFetcher = { null },
            newReleasesFetcher = {
                newCalls.incrementAndGet()
                OnlineHomeResult(listOf(OnlineHomeShelf("New releases", listOf(OnlineShelfItem(ShelfItemType.ALBUM, "N", browseId = "MPREb_N")))))
            },
            chartsFetcher = {
                chartCalls.incrementAndGet()
                OnlineHomeResult(listOf(OnlineHomeShelf("Charts", listOf(OnlineShelfItem(ShelfItemType.SONG, "C", videoId = "vC")))))
            }
        )

        assertEquals("Semua", repo.home(category = OnlineBrowseRepository.CATEGORY_HOME).shelves[0].title)
        assertEquals("New releases", repo.home(category = OnlineBrowseRepository.CATEGORY_NEW_RELEASES).shelves[0].title)
        assertEquals("Charts", repo.home(category = OnlineBrowseRepository.CATEGORY_CHARTS).shelves[0].title)
        assertEquals(1, homeCalls.get())
        assertEquals(1, newCalls.get())
        assertEquals(1, chartCalls.get())

        // Switching tabs reuses per-tab cache instantly.
        repo.home(category = OnlineBrowseRepository.CATEGORY_NEW_RELEASES)
        repo.home(category = OnlineBrowseRepository.CATEGORY_CHARTS)
        repo.home(category = OnlineBrowseRepository.CATEGORY_HOME)
        assertEquals(1, homeCalls.get())
        assertEquals(1, newCalls.get())
        assertEquals(1, chartCalls.get())

        assertNotNull(repo.cachedHome(OnlineBrowseRepository.CATEGORY_HOME))
        assertNotNull(repo.cachedHome(OnlineBrowseRepository.CATEGORY_NEW_RELEASES))
        assertNotNull(repo.cachedHome(OnlineBrowseRepository.CATEGORY_CHARTS))

        // Force refresh only reloads the selected tab.
        repo.home(forceRefresh = true, category = OnlineBrowseRepository.CATEGORY_CHARTS)
        assertEquals(1, homeCalls.get())
        assertEquals(1, newCalls.get())
        assertEquals(2, chartCalls.get())

        repo.clear()
        assertNull(repo.cachedHome(OnlineBrowseRepository.CATEGORY_HOME))
        assertNull(repo.cachedHome(OnlineBrowseRepository.CATEGORY_NEW_RELEASES))
        assertNull(repo.cachedHome(OnlineBrowseRepository.CATEGORY_CHARTS))
    }

    @Test
    fun categoryIdsMatchYoutubeMusicBrowseIds() {
        assertEquals("FEmusic_home", OnlineBrowseRepository.CATEGORY_HOME)
        assertEquals("FEmusic_new_releases", OnlineBrowseRepository.CATEGORY_NEW_RELEASES)
        assertEquals("FEmusic_charts", OnlineBrowseRepository.CATEGORY_CHARTS)
    }
}
