package id.rovadap.core.online

class OnlineSearchRepository(
    private val client: InnertubeClient = InnertubeClient()
) {
    fun searchSongs(query: String): List<OnlineTrack> = client.search(query, "")
    fun searchAlbums(query: String): List<OnlineShelfItem> =
        client.searchShelfItems(query, "EgWKAQIYAWoKEAkQChAFEAMQBA%3D%3D")
    fun searchArtists(query: String): List<OnlineShelfItem> =
        client.searchShelfItems(query, "EgWKAQIgAWoKEAkQChAFEAMQBA%3D%3D")
}
