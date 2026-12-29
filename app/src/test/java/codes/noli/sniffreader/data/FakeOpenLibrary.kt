package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.remote.OpenLibrary
import codes.noli.sniffreader.data.remote.defaultHttpClient
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/** Open Library, as far as we use it. */
class FakeOpenLibrary {
    class Work(val title: String, val key: String, val author: String, val subjects: List<String> = emptyList(), val editions: Int = 1)
    val works = CopyOnWriteArrayList<Work>()
    /** Author key to other names and photo id. */
    val people = HashMap<String, Pair<List<String>, Long?>>()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    val asked get() = requests.map { it.url.encodedPath + (it.url.queryParameter("title")?.let { t -> " $t" } ?: "") }
    @Volatile var override: (RecordedRequest) -> MockResponse? = { null }
    val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                override(request)?.let { return it }
                val path = request.url.encodedPath
                return when {
                    path == "/search.json" -> MockResponse(body = JSONObject().put("docs", JSONArray(works.filter { w -> request.url.queryParameter("title")!!.lowercase().split(' ').all { it in w.title.lowercase() } }.map { w ->
                        JSONObject().put("title", w.title).put("author_key", JSONArray(listOf(w.key))).put("author_name", JSONArray(listOf(w.author))).put("subject", JSONArray(w.subjects)).put("edition_count", w.editions)
                    })).toString())
                    path.startsWith("/authors/") -> people[path.substringAfterLast('/').removeSuffix(".json")].let { p -> MockResponse(body = JSONObject().put("name", "x").put("alternate_names", JSONArray(p?.first.orEmpty())).put("photos", JSONArray(listOfNotNull(p?.second))).toString()) }
                    path.startsWith("/a/id/") -> MockResponse.Builder().body(Buffer().write(picture)).build()
                    else -> MockResponse(404)
                }
            }
        }
        start()
    }
    private val picture = java.io.ByteArrayOutputStream().also { android.graphics.Bitmap.createBitmap(200, 240, android.graphics.Bitmap.Config.ARGB_8888).compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
    fun client() = server.url("/").toString().trimEnd('/').let { OpenLibrary(defaultHttpClient(), it, it) }
}
