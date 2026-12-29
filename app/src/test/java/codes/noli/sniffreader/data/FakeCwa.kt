package codes.noli.sniffreader.data

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okio.Buffer
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A CWA server in memory, answering in the shapes captured from the real one (titles and ids are made up). */
class FakeCwa(pageSize: Int = 60, tls: okhttp3.tls.HandshakeCertificates? = null) {
    data class Book(val id: Long, val title: String, val author: String = "Ann Author", val index: Double = 1.0, val modified: String = "2026-12-20 03:13:29+00:00", val tags: List<String> = emptyList())

    val books = LinkedHashMap<Long, Book>()
    val series = LinkedHashMap<Long, Pair<String, List<Long>>>()
    val finished = CopyOnWriteArrayList<Long>()

    /** Collections, on CWA's web pages. Numbers of deleted ones are given out again, as SQLite does. */
    class Shelf(val owner: String, var name: String, val public: Boolean = false, val books: MutableList<Long> = CopyOnWriteArrayList())
    val shelves = java.util.Collections.synchronizedMap(LinkedHashMap<Long, Shelf>())
    @Volatile var session: String? = null // One at a time is enough here. Null: everyone is signed out.
    var logins = 0
    fun shelf(name: String) = shelves.values.filter { it.name == name }
    fun addShelf(s: Shelf): Long = ((shelves.keys.maxOrNull() ?: 0) + 1).also { shelves[it] = s }
    val writes get() = requests.filter { it.startsWith("POST /shelf") }
    /** KOSync records by user and partial MD5. */
    val progress = ConcurrentHashMap<String, JSONObject>()
    val users = mutableMapOf("dev" to "pw", "her" to "pw2")
    /** Path to response override, checked first. */
    /** Raw entries added to the first catalog page, for books CWA lists without an EPUB. */
    var extraEntries = ""
    @Volatile var coverBytes: ByteArray? = null
    @Volatile var override: (RecordedRequest) -> MockResponse? = { null }
    /** Does what's asked, and then the connection breaks before the answer. OkHttp may send it again by itself. */
    @Volatile var lose: (RecordedRequest) -> Boolean = { false }
    val requests = CopyOnWriteArrayList<String>()

    val server = MockWebServer().apply {
        if (tls != null) useHttps(tls.sslSocketFactory())
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += "${request.method} ${request.target}"
                override(request)?.let { return it }
                web(request)?.let { return if (lose(request)) noConnection() else it }
                val user = users.entries.firstOrNull { basicAuth(request)?.let { (u, p) -> u.equals(it.key, ignoreCase = true) && p == it.value } == true }?.key
                    ?: return MockResponse(401)
                return answer(user, request, pageSize)
            }
        }
        start()
    }
    val url get() = server.url("/").toString().trimEnd('/')
    fun count(prefix: String) = requests.count { it.startsWith(prefix) }
    fun add(vararg b: Book) = b.forEach { books[it.id] = it }

    private fun answer(user: String, r: RecordedRequest, pageSize: Int): MockResponse {
        val path = r.url.encodedPath
        val last = path.trimEnd('/').substringAfterLast('/')
        return when {
            path == "/opds" -> xml(feed("", null))
            path == "/opds/new" -> {
                val offset = r.url.queryParameter("offset")?.toInt() ?: 0
                val page = books.values.sortedByDescending { it.id }.drop(offset).take(pageSize)
                xml(feed(page.joinToString("", transform = ::entry) + (if (offset == 0) extraEntries else ""), if (offset + pageSize < books.size) "/opds/new?offset=${offset + pageSize}" else null))
            }
            path == "/opds/category/letter/00" -> xml(feed(books.values.flatMap { it.tags }.distinct().mapIndexed { i, t -> "<entry><title>${t.replace("&", "&amp;")}</title><id>/opds/category/$i</id><link rel=\"subsection\" type=\"application/atom+xml;profile=opds-catalog\" href=\"/opds/category/$i\"/></entry>" }.joinToString(""), null))
            path == "/opds/shelfindex" -> xml(feed(shelves.entries.filter { it.value.public || it.value.owner == user }.joinToString("") { (id, s) ->
                "<entry><title>${s.name.replace("&", "&amp;")}${if (s.public) " (Public)" else ""}</title><id>/opds/shelf/$id</id><link rel=\"subsection\" type=\"application/atom+xml;profile=opds-catalog\" href=\"/opds/shelf/$id\"/></entry>" }, null))
            path.startsWith("/opds/shelf/") -> xml(feed(shelves[last.toLong()]?.books.orEmpty().mapNotNull { books[it] }.joinToString("", transform = ::entry), null))
            path == "/opds/readbooks" -> xml(feed(finished.mapNotNull { books[it] }.joinToString("", transform = ::entry), null))
            path == "/opds/series/letter/00" -> xml(feed(series.entries.joinToString("") { (id, s) ->
                "<entry><title>${s.first}</title><id>/opds/series/$id</id><link rel=\"subsection\" type=\"application/atom+xml;profile=opds-catalog\" href=\"/opds/series/$id\"/></entry>" }, null))
            path.startsWith("/opds/series/") -> xml(feed(series[last.toLong()]!!.second.mapNotNull { books[it] }.joinToString("", transform = ::entry), null))
            path.startsWith("/ajax/book/") -> books[last.removePrefix("uuid-").toLong()]?.let {
                MockResponse(body = """{"title":"x","series":null,"series_index":${it.index},"application_id":${it.id},"last_modified":"${it.modified}","tags":${org.json.JSONArray(it.tags)}}""") } ?: MockResponse(404)
            path.startsWith("/opds/cover/") -> coverBytes?.let { MockResponse.Builder().body(Buffer().write(it)).build() } ?: MockResponse(404)
            path.startsWith("/opds/download/") -> books[path.split('/')[3].toLong()]?.let { MockResponse.Builder().body(Buffer().write(epub(it))).build() } ?: MockResponse(404)
            path == "/kosync/syncs/progress" && r.method == "PUT" -> {
                val j = JSONObject(r.body!!.utf8())
                progress["$user/${j.getString("document")}"] = j.put("timestamp", 1_797_000_000)
                MockResponse(body = """{"document":"${j.getString("document")}","timestamp":1797000000}""")
            }
            path.startsWith("/kosync/syncs/progress/") -> MockResponse(body = (progress["$user/$last"] ?: JSONObject()).toString())
            else -> MockResponse(404)
        }
    }

    /** Who has the Edit permission, and every change they made. Each one makes the real server rewrite the book's file. */
    var editors = setOf("dev")
    val edits = CopyOnWriteArrayList<String>()
    /** As CWA does it: a name is looked up with ILIKE, and when it's found in another spelling, it's renamed for every book. */
    private fun edit(id: Long, what: String, value: String): MockResponse {
        val b = books[id] ?: return MockResponse(500)
        edits += "$id $what=$value"
        fun matches(name: String, typed: String) = Regex(Regex.escape(typed).replace("%", "\\E.*\\Q").replace("_", "\\E.\\Q"), RegexOption.IGNORE_CASE).matches(name)
        when (what) {
            "tags" -> {
                val new = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                for (n in new - b.tags.toSet()) for (o in books.values.toList()) books[o.id] = o.copy(tags = o.tags.map { if (matches(it, n)) n else it })
                books[id] = books[id]!!.copy(tags = new)
            }
            "series" -> {
                val old = series.entries.firstOrNull { matches(it.value.first, value) }
                for ((k, v) in series.entries.toList()) if (id in v.second) { val left = v.second - id; if (left.isEmpty() && k != old?.key) series.remove(k) else series[k] = v.first to left }
                if (value.isNotEmpty()) { val k = old?.key ?: ((series.keys.maxOrNull() ?: 0) + 1); series[k] = value to (series[k]?.second.orEmpty() + id) }
            }
            "series_index" -> if (value.isNotEmpty()) books[id] = b.copy(index = value.toDouble())
        }
        return MockResponse(body = """{"success": true, "newValue": "x"}""")
    }

    private fun web(r: RecordedRequest): MockResponse? {
        val path = r.url.encodedPath
        if (path != "/login" && !path.startsWith("/shelf/") && !path.startsWith("/ajax/editbooks/")) return null
        fun page(token: String) = MockResponse(body = "<!DOCTYPE html><html><form><input type=\"hidden\" name=\"csrf_token\" value=\"$token\"/></form></html>")
        fun to(where: String) = MockResponse.Builder().code(302).addHeader("Location", where)
        val form = r.body?.utf8().orEmpty().split('&').filter { '=' in it }.associate { it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        if (path == "/login") {
            if (r.method == "GET") return page("before")
            logins++
            val user = form["username"]?.lowercase()
            if (form["csrf_token"] != "before" || users[user] == null || users[user] != form["password"]) return MockResponse(body = "<html>Wrong Username or Password</html>")
            session = "$user-$logins"
            return to("/").addHeader("Set-Cookie", "session=$session; Path=/; HttpOnly").build()
        }
        val user = session?.takeIf { "session=$it" in r.headers["Cookie"].orEmpty() }?.substringBefore('-')
        if (r.method == "GET") return if (user == null) to("/login?next=x").build() else page("token-$session")
        if (user == null || form["csrf_token"] != "token-$session") return MockResponse(400, body = "<!DOCTYPE html><html class=\"http-error\"></html>")
        if (path.startsWith("/ajax/editbooks/")) return if (user !in editors) MockResponse(403) else edit(form["pk"]!!.toLong(), path.substringAfterLast('/'), form["value"].orEmpty())
        val (what, id) = path.removePrefix("/shelf/").split('/').let { it[0] to it.getOrNull(1)?.toLong() }
        val shelf = id?.let { shelves[it] }?.takeIf { it.owner == user }
        val name = form["title"].orEmpty()
        fun taken() = shelves.any { (i, s) -> i != id && s.owner == user && !s.public && s.name == name }
        return when (what) {
            "create" -> if (taken()) MockResponse(body = "<html>already exists</html>") else to("/shelf/${addShelf(Shelf(user, name))}").build()
            "edit" -> if (shelf == null) to("/").build() else if (taken()) MockResponse(body = "<html>already exists</html>") else { shelf.name = name; to("/shelf/$id").build() }
            "delete" -> { if (shelf != null) shelves.remove(id); to("/").build() }
            else -> {
                val book = path.substringAfterLast('/').toLong()
                when {
                    id?.let { shelves[it] } == null -> MockResponse(400, body = "Invalid shelf specified")
                    shelf == null -> MockResponse(403, body = "Sorry you are not allowed")
                    what == "remove" -> if (shelf.books.remove(book)) MockResponse(204) else MockResponse(410, body = "Book already removed from shelf")
                    book in shelf.books -> MockResponse(400, body = "Book is already part of the shelf: ${shelf.name}")
                    books[book] == null -> MockResponse(400, body = "$book is a invalid Book Id. Could not be added to Shelf")
                    else -> { shelf.books += book; MockResponse(204) }
                }
            }
        }
    }

    private fun basicAuth(r: RecordedRequest): Pair<String, String>? = r.headers["Authorization"]?.removePrefix("Basic ")
        ?.let { String(java.util.Base64.getDecoder().decode(it)) }?.let { it.substringBefore(':') to it.substringAfter(':') }

    private fun xml(body: String) = MockResponse.Builder().addHeader("Content-Type", "application/atom+xml").body(body).build()

    private fun feed(entries: String, next: String?) = """<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom" xmlns:dc="http://purl.org/dc/terms/" xmlns:dcterms="http://purl.org/dc/terms/">
          <id>urn:uuid:2853dacf-0000-0000-0000-000000000000</id><updated>2026-12-22T05:14:03+00:00</updated>
          <link rel="self" href="/opds/new?" type="application/atom+xml;profile=opds-catalog;type=feed;kind=navigation"/>
          ${next?.let { "<link rel=\"next\" title=\"Next\" href=\"$it\" type=\"application/atom+xml;profile=opds-catalog;type=feed;kind=navigation\"/>" }.orEmpty()}
          <link type="application/atom+xml" rel="search" title="Search" href="/opds/search/{searchTerms}" />
          <title>Calibre-Web Automated</title><author><name>Calibre-Web Automated</name></author>$entries</feed>"""

    private fun entry(b: Book) = """<entry><title>${b.title}</title><id>urn:uuid:uuid-${b.id}</id><updated>2026-12-20T03:13:${"%02d".format(b.id % 60)}+00:00</updated>
        <author><name>${b.author}</name></author><published>101-01-01T00:00:00+00:00</published><dcterms:language>eng</dcterms:language>
        <summary>About ${b.title}</summary>
        <link type="image/jpeg" href="/opds/cover/${b.id}" rel="http://opds-spec.org/image"/>
        <link type="image/jpeg" href="/opds/cover/${b.id}" rel="http://opds-spec.org/image/thumbnail"/>
        <link rel="http://opds-spec.org/acquisition" href="/opds/download/${b.id}/epub/" length="1442" mtime="2026-12-20T03:13:16+00:00" type="application/epub+zip"/></entry>"""

    companion object {
        /** A small valid EPUB, a different one per book. Chapter 2 is linear="no". */
        fun epub(b: Book): ByteArray = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                fun put(name: String, text: String) { z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry() }
                val mime = "application/epub+zip".toByteArray()
                z.putNextEntry(ZipEntry("mimetype").apply { method = ZipEntry.STORED; size = mime.size.toLong(); crc = java.util.zip.CRC32().apply { update(mime) }.value })
                z.write(mime); z.closeEntry()
                put("META-INF/container.xml", """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
                put("OEBPS/content.opf", """<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">b${b.id}</dc:identifier><dc:title>${b.title}</dc:title><dc:language>en</dc:language><meta name="calibre:series_index" content="${b.index}"/></metadata>
                    <manifest><item id="c1" href="ch%201.xhtml" media-type="application/xhtml+xml"/><item id="c2" href="notes.xhtml" media-type="application/xhtml+xml"/><item id="c3" href="ch3.xhtml" media-type="application/xhtml+xml"/></manifest>
                    <spine><itemref idref="c1"/><itemref idref="c2" linear="no"/><itemref idref="missing"/><itemref idref="c3"/></spine></package>""")
                for (c in listOf("ch 1", "notes", "ch3")) put("OEBPS/$c.xhtml", """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>$c</title></head><body><p>${"${b.title} $c. ".repeat(200)}</p></body></html>""")
            }
        }.toByteArray()

        fun noConnection(): MockResponse = MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()

        fun dropPartway(): MockResponse = MockResponse.Builder().body(Buffer().write(ByteArray(50_000)))
            .onResponseBody(SocketEffect.CloseSocket()).build()
    }
}
