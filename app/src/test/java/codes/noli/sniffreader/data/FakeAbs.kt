package codes.noli.sniffreader.data

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** An Audiobookshelf in memory. What it does with places is taken line by line from the source of 2.39.0, its odd habits included. */
class FakeAbs {
    data class Item(val id: String, val title: String, val author: String = "Ann Author", val series: String? = null, val number: String? = null, val seconds: Double = 1000.0, val narrator: String = "Nora Voice",
        val genres: List<String> = emptyList(), val updatedAt: Long = 1, val missing: Boolean = false, val tracks: Int = 1, val ino: String = "11", val chapters: Int = 4, val language: String? = "English")

    class Place(var seconds: Double, var finished: Boolean, var at: Long)

    val items = java.util.Collections.synchronizedMap(LinkedHashMap<String, Item>())
    fun add(vararg i: Item) = i.forEach { items[it.id] = it }
    /** By user and recording. */
    val places = ConcurrentHashMap<String, Place>()
    val users = mutableMapOf("dev" to "pw", "her" to "pw2")
    var ways = listOf("local")
    /** The server's clock. */
    @Volatile var clock = 1_800_000_000_000
    @Volatile var token = "access-0"; private set
    @Volatile var refresh = "refresh-0"; private set
    private var made = 0
    val requests = CopyOnWriteArrayList<String>()
    val patches = CopyOnWriteArrayList<JSONObject>()
    var logins = 0; var refused = 0; var refreshes = 0
    @Volatile var override: (RecordedRequest) -> MockResponse? = { null }
    /** Does what's asked, and then the connection breaks before the answer. */
    @Volatile var lose: (RecordedRequest) -> Boolean = { false }
    /** An hour is over. */
    fun expire() { token = "access-${++made}" }
    /** 30 days are over. */
    fun expireRefresh() { refresh = "refresh-${++made}" }
    fun count(prefix: String) = requests.count { it.startsWith(prefix) }
    @Volatile var isUsed = false; private set

    val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += "${request.method} ${request.target}"
                override(request)?.let { return it }
                val r = answer(request)
                return if (lose(request)) MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build() else r
            }
        }
        start(); isUsed = true
    }
    val url get() = server.url("/").toString().trimEnd('/')
    fun place(id: String, user: String = "dev") = places["$user/$id"]
    /** Her phone. */
    fun elsewhere(id: String, seconds: Double, finished: Boolean = false, at: Long = clock) { places["dev/$id"] = Place(seconds, finished, at) }

    private var user = "dev"
    private fun tokens(): MockResponse { token = "access-${++made}"; refresh = "refresh-$made"
        return json(JSONObject().put("user", JSONObject().put("accessToken", token).put("refreshToken", refresh))) }

    private fun answer(r: RecordedRequest): MockResponse {
        val path = r.url.encodedPath
        if (path == "/status") return json(JSONObject().put("app", "audiobookshelf").put("serverVersion", "2.39.0").put("isInit", true).put("authMethods", JSONArray(ways)))
        if (path == "/login") {
            logins++
            val b = JSONObject(r.body!!.utf8())
            val name = b.getString("username").lowercase()
            if (users[name] != b.getString("password")) { refused++; return MockResponse(401, body = "Unauthorized") }
            user = name
            return if (r.headers["x-return-tokens"] == "true") tokens() else json(JSONObject().put("user", JSONObject()))
        }
        if (path == "/auth/refresh") { refreshes++; return if (r.headers["x-refresh-token"] == refresh) tokens() else MockResponse(401, body = """{"error":"Invalid refresh token"}""") }
        if (r.headers["Authorization"] != "Bearer $token") return MockResponse(401, body = "Unauthorized")
        return when {
            path == "/api/libraries" -> json(JSONObject("""{"libraries":[{"id":"L1","name":"Audiobooks","mediaType":"book"},{"id":"P","name":"Podcasts","mediaType":"podcast"}]}"""))
            path == "/api/libraries/L1/items" -> json(JSONObject().put("results", JSONArray(items.values.map(::minified))).put("total", items.size))
            path == "/api/items/batch/get" -> {
                val ids = JSONObject(r.body!!.utf8()).getJSONArray("libraryItemIds")
                if (ids.length() == 0) MockResponse(403, body = "Invalid payload") else json(JSONObject().put("libraryItems", JSONArray((0 until ids.length()).mapNotNull { items[ids.getString(it)] }.map(::full))))
            }
            path.endsWith("/cover") -> MockResponse(404)
            "/file/" in path -> file(r)
            path == "/api/me/progress" -> json(JSONObject().put("mediaProgress", JSONArray(places.entries.filter { it.key.startsWith("$user/") }.map { place(it.key.substringAfter('/'), it.value) })))
            path.startsWith("/api/me/progress/") -> {
                val id = path.substringAfterLast('/')
                if (r.method == "PATCH") { patch(id, JSONObject(r.body!!.utf8())); MockResponse(200, body = "OK") }
                else places["$user/$id"]?.let { json(place(id, it)) } ?: MockResponse(404)
            }
            else -> MockResponse(404)
        }
    }

    /** Bytes sent, by file. */
    val sent = ConcurrentHashMap<String, Int>()
    /** In ranges, like the real one. Every byte says where it is. */
    private fun file(r: RecordedRequest): MockResponse {
        val ino = r.url.encodedPath.substringAfterLast('/')
        val (from, to) = r.headers["Range"]?.removePrefix("bytes=")?.split('-')?.let { it[0].toInt() to (it.getOrNull(1)?.toIntOrNull() ?: (SIZE - 1)).coerceAtMost(SIZE - 1) } ?: (0 to SIZE - 1)
        sent.merge(ino, to - from + 1, Int::plus)
        val bytes = Buffer().write(ByteArray(to - from + 1) { (from + it).toByte() })
        return MockResponse.Builder().code(if (r.headers["Range"] == null) 200 else 206).addHeader("Accept-Ranges", "bytes").addHeader("Content-Range", "bytes $from-$to/$SIZE").body(bytes).build()
    }

    /** User.createUpdateMediaProgressFromPayload and MediaProgress.applyProgressUpdate. */
    private fun patch(id: String, b: JSONObject) {
        patches += b
        val length = items[id]!!.seconds
        val old = places["$user/$id"]
        if (old == null) { // A new record always gets the present time.
            val seconds = b.optDouble("currentTime", 0.0)
            places["$user/$id"] = Place(seconds, b.optBoolean("isFinished") || seconds > 0 && length - seconds < 10, clock)
            return
        }
        var time: Double? = if (b.has("currentTime")) b.getDouble("currentTime") else null
        val before = old.seconds
        if (b.has("isFinished")) {
            if (!b.getBoolean("isFinished") && old.finished) { old.seconds = 0.0; time = null }
            old.finished = b.getBoolean("isFinished")
        }
        if (time != null) old.seconds = time
        val end = length - old.seconds < 10
        if (!old.finished && end) old.finished = true else if (old.finished && old.seconds != before && !end) old.finished = false
        old.at = b.optLong("lastUpdate").takeIf { it != 0L } ?: clock
    }

    private fun place(id: String, p: Place) = JSONObject().put("libraryItemId", id).put("episodeId", JSONObject.NULL).put("currentTime", p.seconds).put("isFinished", p.finished).put("lastUpdate", p.at).put("duration", items[id]?.seconds ?: 0.0)

    private fun about(i: Item) = JSONObject().put("id", i.id).put("libraryId", "L1").put("addedAt", 500L).put("updatedAt", i.updatedAt).put("isMissing", i.missing).put("isInvalid", false).put("mediaType", "book")
    private fun minified(i: Item) = about(i).put("media", JSONObject().put("numTracks", i.tracks).put("duration", i.seconds).put("metadata", JSONObject().put("title", i.title)))
    private fun full(i: Item) = about(i).put("media", JSONObject().put("metadata", JSONObject().put("title", i.title).put("authors", JSONArray(i.author.split(", ").map { JSONObject().put("id", it).put("name", it) }))
        .put("narrators", JSONArray(listOf(i.narrator))).put("series", JSONArray(listOfNotNull(i.series?.let { JSONObject().put("id", "s").put("name", it).put("sequence", i.number ?: JSONObject.NULL) })))
        .put("genres", JSONArray(i.genres)).put("description", "<p>About ${i.title}</p>").put("descriptionPlain", "About ${i.title}").put("language", i.language ?: JSONObject.NULL))
        .put("chapters", JSONArray((0 until i.chapters).map { JSONObject().put("id", it).put("start", it * i.seconds / i.chapters).put("end", (it + 1) * i.seconds / i.chapters).put("title", "Chapter ${it + 1}") }))
        .put("tracks", JSONArray((0 until i.tracks).map { JSONObject().put("index", it + 1).put("ino", "${i.ino}$it").put("duration", i.seconds / i.tracks).put("metadata", JSONObject().put("size", SIZE)) })))

    private fun json(o: JSONObject) = MockResponse.Builder().addHeader("Content-Type", "application/json").body(Buffer().writeUtf8(o.toString())).build()

    companion object { const val SIZE = 50_000 }
}
