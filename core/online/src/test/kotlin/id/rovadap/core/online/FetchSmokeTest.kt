package id.rovadap.core.online

import org.junit.Test

class FetchSmokeTest {
    @Test
    fun fetchResolvedUrl() {
        val client = InnertubeClient()
        client.ensureVisitorData()
        val stream = client.resolveStream("qOl7m52TQk8")!!
        println("SMOKE client=${stream.clientKey} ua=${stream.userAgent}")
        println("SMOKE url=${stream.url}")
        val conn = java.net.URL(stream.url).openConnection() as java.net.HttpURLConnection
        conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", stream.userAgent)
        conn.setRequestProperty("Range", "bytes=0-1023")
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        val code = conn.responseCode
        println("SMOKE fetch code=$code")
        println("SMOKE headers=${conn.headerFields}")
        conn.disconnect()
    }
}
