package codes.noli.sniffreader.data.remote

import codes.noli.sniffreader.BuildConfig
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.domain.ServerRecord
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.readium.r2.opds.OPDS1Parser
import org.readium.r2.shared.opds.Feed
import org.readium.r2.shared.util.Url
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Every way a server call can fail. */
sealed class ServerException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class Unauthorized : ServerException("wrong username or password")
    /** [onlyHttps]: she typed neither http nor https, and without https it wasn't tried. */
    class Unreachable(val why: IOException, val onlyHttps: Boolean = false) : ServerException("can't reach the server: ${why.javaClass.simpleName}", why)
    /** The Edit permission is missing. */
    class NoPermission : ServerException("this account may not change books")
    /** No session for the few things that need one. Nothing else is wrong. */
    class NoWebLogin(why: String) : ServerException("no web login: $why")
    /** An Audiobookshelf where one only signs in on a web page. */
    class NoPasswordLogin : ServerException("only sign-in on a web page")
    /** It has https, but under an address that nobody typed. No password goes to either of them. */
    class Elsewhere(val address: String) : ServerException("the server sends us to another address")
    class BadStatus(val code: Int) : ServerException("the server answered $code")
    class BadAnswer(what: String, cause: Throwable? = null) : ServerException("unexpected answer: $what", cause)
}

data class CatalogEntry(val bookId: Long, val uuid: String, val title: String, val authors: List<String>,
    val description: String?, val addedAt: Long)

/**
 * [skippedUuids] and [skippedIds] are books without an EPUB: not shown, but not gone either.
 * [complete] is false when an entry couldn't even be identified; then nothing may be deleted.
 */
data class Catalog(val entries: List<CatalogEntry>, val skippedUuids: Set<String>, val skippedIds: Set<Long>, val complete: Boolean)

data class SeriesFeed(val seriesId: Long, val name: String, val bookIds: List<Long>)

@Serializable
data class BookDetails(@SerialName("series_index") val seriesIndex: Double? = null,
    @SerialName("last_modified") val lastModified: String? = null, val tags: List<String> = emptyList())

/** [shared]: made by someone else, for everyone. She can read it but not change it. */
data class ServerCollection(val id: Long, val name: String, val shared: Boolean, val bookIds: List<Long>)

@Serializable
private data class KosyncRecord(val progress: String? = null, val percentage: Double? = null,
    val timestamp: Long? = null, @SerialName("device_id") val deviceId: String? = null)

@Serializable
private data class KosyncPut(val document: String, val progress: String, val percentage: Double, val device: String,
    @SerialName("device_id") val deviceId: String)

/** Never from https to http or back by itself: the one would send things unprotected, the other without her password. */
fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder().followSslRedirects(false)
    .connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()

/** Calibre-Web Automated over HTTP Basic: OPDS 1.2 feeds, /ajax/book, downloads, covers and KOSync. */
class CwaClient(private val http: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    /** See [entrance]. */
    suspend fun entrance(server: String): String = entrance(http, server, "/opds")

    /** Sign-in check: the account works and the server speaks OPDS. */
    suspend fun check(account: Account) { page(account, account.server + "/opds") }

    suspend fun catalog(account: Account): Catalog {
        val pages = walk(account, "/opds/new")
        val entries = ArrayList<CatalogEntry>()
        val skippedUuids = HashSet<String>()
        for (p in pages.flatMap { it.feed.publications }) {
            val uuid = p.metadata.identifier?.removePrefix("urn:uuid:") ?: throw ServerException.BadAnswer("a catalog entry without a uuid")
            val id = p.links.firstNotNullOfOrNull { EPUB_LINK.find(it.href.toString())?.groupValues?.get(1)?.toLong() }
            if (id == null) { skippedUuids += uuid; continue }
            entries += CatalogEntry(
                bookId = id,
                uuid = uuid,
                title = p.metadata.title?.trim().orEmpty().ifEmpty { "Untitled" },
                authors = p.metadata.authors.map { it.name.trim() },
                description = p.metadata.description?.trim()?.ifEmpty { null },
                addedAt = p.metadata.modified?.toEpochMilliseconds() ?: 0,
            )
        }
        // Readium lists a book without any file as navigation, and drops one that has no cover either.
        val withoutFile = pages.flatMap { it.feed.navigation }.map { bookId(it.href.toString()) }
        val skippedIds = withoutFile.filterNotNull().toSet()
        val complete = null !in withoutFile && pages.all { it.entryCount == it.feed.publications.size + it.feed.navigation.size }
        if (skippedUuids.isNotEmpty() || skippedIds.isNotEmpty() || !complete) {
            SrLog.w("sync", "books without an EPUB: ${skippedUuids.size + skippedIds.size}, every entry known: $complete")
        }
        return Catalog(entries.distinctBy { it.bookId }, skippedUuids, skippedIds, complete)
    }

    suspend fun series(account: Account): List<SeriesFeed> =
        walk(account, "/opds/series/letter/00").flatMap { it.feed.navigation }.mapNotNull { link ->
            val id = SERIES_ID.find(link.href.toString())?.groupValues?.get(1)?.toLong() ?: return@mapNotNull null
            SeriesFeed(id, link.title?.trim().orEmpty(), bookIds(walk(account, "/opds/series/$id")))
        }

    /** Every tag on the server, in its own spelling. */
    suspend fun tags(account: Account): List<String> = walk(account, "/opds/category/letter/00").flatMap { it.feed.navigation }.mapNotNull { it.title?.trim()?.ifEmpty { null } }

    /** Every collection she can see, with its books. */
    suspend fun collections(account: Account): List<ServerCollection> =
        walk(account, "/opds/shelfindex").flatMap { it.feed.navigation }.mapNotNull { link ->
            val id = SHELF_ID.find(link.href.toString())?.groupValues?.get(1)?.toLong() ?: return@mapNotNull null
            val title = link.title.orEmpty()
            // The feed has no other sign that a collection is shared.
            ServerCollection(id, title.removeSuffix(PUBLIC).trim(), title.endsWith(PUBLIC), bookIds(walk(account, "/opds/shelf/$id")))
        }

    suspend fun finishedBookIds(account: Account): List<Long> = bookIds(walk(account, "/opds/readbooks"))

    private fun bookIds(pages: List<Page>) =
        pages.flatMap { it.feed.publications.mapNotNull { p -> p.links.firstNotNullOfOrNull { bookId(it.href.toString()) } } }.distinct()

    suspend fun details(account: Account, uuid: String): BookDetails =
        decode { json.decodeFromString(text(account, "/ajax/book/$uuid")) }

    suspend fun cover(account: Account, bookId: Long): ByteArray =
        call(account, "/opds/cover/$bookId").use { io { it.body.bytes() } }

    /** Streams the EPUB to [dest]. A connection that drops partway throws. */
    suspend fun download(account: Account, bookId: Long, dest: File) {
        call(account, "/opds/download/$bookId/epub/").use { r ->
            io { dest.outputStream().use { out -> r.body.byteStream().copyTo(out); out.fd.sync() } }
        }
    }

    /** Null when CWA has no record: it answers 200 with exactly {}. Anything else incomplete is an error, never "no record". */
    suspend fun progress(account: Account, document: String): ServerRecord? {
        val body = call(account, "/kosync/syncs/progress/$document", limit = PROGRESS_LIMIT).use { io { it.body.string() } }
        return decode {
            if (json.decodeFromString<JsonObject>(body).isEmpty()) return@decode null
            val r = json.decodeFromString<KosyncRecord>(body)
            if (r.progress.isNullOrEmpty() || r.percentage == null || r.percentage !in 0.0..1.0) {
                throw ServerException.BadAnswer("an incomplete progress record")
            }
            ServerRecord(r.progress, r.percentage, r.timestamp, r.deviceId)
        }
    }

    suspend fun putProgress(account: Account, document: String, progress: String, percentage: Double) {
        val body = json.encodeToString(KosyncPut.serializer(), KosyncPut(document, progress, percentage, "Sniff Reader", account.deviceId))
        call(account, "/kosync/syncs/progress", limit = PROGRESS_LIMIT) { put(body.toRequestBody("application/json".toMediaType())) }.close()
    }

    /** A parsed feed page, and how many entries the server put in it. */
    private class Page(val feed: Feed, val entryCount: Int)

    /** Follows rel="next" to the end. Any failed page fails the whole walk. */
    private suspend fun walk(account: Account, path: String): List<Page> {
        val pages = ArrayList<Page>()
        val seen = HashSet<String>()
        var next: String? = account.server + path
        while (next != null) {
            if (!seen.add(next)) throw ServerException.BadAnswer("a feed that links back to itself")
            val page = page(account, next)
            pages += page
            next = page.feed.links.firstOrNull { "next" in it.rels }?.href?.toString()?.let { href ->
                account.server.toHttpUrlOrNull()?.resolve(href)?.toString() ?: throw ServerException.BadAnswer("a broken link to the next page")
            }
        }
        return pages
    }

    private suspend fun page(account: Account, url: String): Page {
        val bytes = call(account, url).use { io { it.body.bytes() } }
        return withContext(Dispatchers.Default) {
            val feed = try {
                OPDS1Parser.parse(bytes, Url("/opds")!!).feed
            } catch (e: Exception) {
                throw ServerException.BadAnswer("not a book feed", e)
            } ?: throw ServerException.BadAnswer("not a book feed")
            Page(feed, ENTRY.findAll(String(bytes)).count())
        }
    }

    private suspend fun text(account: Account, path: String): String = call(account, path).use { io { it.body.string() } }

    /** [target] is one of our own paths, or a full address taken from a feed. [limit]: seconds for the whole request. */
    private suspend fun call(account: Account, target: String, limit: Long = 0, build: Request.Builder.() -> Unit = {}): Response {
        if (account.password.isEmpty()) throw ServerException.Unauthorized() // It couldn't be decrypted. Ask her, not the server.
        val base = account.server.toHttpUrlOrNull() ?: throw ServerException.BadAnswer("not a server address")
        val url = (if (target.startsWith("/")) account.server + target else target).toHttpUrlOrNull()
        // Never send her password to another host.
        if (url == null || url.scheme != base.scheme || url.host != base.host || url.port != base.port) {
            throw ServerException.BadAnswer("a link to another server")
        }
        val request = Request.Builder().url(url).apply(build)
            .header("Authorization", Credentials.basic(account.username, account.password, Charsets.UTF_8))
            .header("User-Agent", "SniffReader/${BuildConfig.VERSION_NAME}")
            .build()
        val response = io { http.newCall(request).apply { timeout().timeout(limit, TimeUnit.SECONDS) }.await() }
        if (response.isSuccessful) return response
        response.close()
        // It has https now. Signing in again finds the new address.
        val moved = !base.isHttps && response.redirect(url)?.let { it.isHttps && it.host == url.host } == true
        throw if (response.code == 401 || moved) ServerException.Unauthorized() else ServerException.BadStatus(response.code)
    }

    private inline fun <T> decode(block: () -> T): T =
        try { block() } catch (e: IllegalArgumentException) { throw ServerException.BadAnswer("not JSON we know", e) }

    companion object {
        /** One book's requests wait for each other, so a trickling answer mustn't hold up the next one for long. */
        private const val PROGRESS_LIMIT = 45L
        private val ENTRY = Regex("<entry[\\s>]")
        private val EPUB_LINK = Regex("/opds/download/(\\d+)/epub(?:/|$)")
        private val BOOK_ID = Regex("/opds/(?:download|cover)/(\\d+)(?:/|$)")
        private val SHELF_ID = Regex("/opds/shelf/(\\d+)(?:[/?]|$)")
        private const val PUBLIC = " (Public)"
        private val SERIES_ID = Regex("/opds/series/(\\d+)(?:[/?]|$)")
        fun bookId(href: String): Long? = BOOK_ID.find(href)?.groupValues?.get(1)?.toLong()
    }
}

internal suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) {
    try { block() } catch (e: IOException) { throw ServerException.Unreachable(e) }
}

/** How many times a server may send us on while we ask where to sign in. */
private const val REDIRECTS = 5

/**
 * Where to sign in, asked at [page] before any password is sent. A server that has https sends whoever comes without to
 * the right address. Everyone else keeps the one they typed. Throws [ServerException.Elsewhere] when it leads to a place
 * we can't be sure about: then she has to type that one herself.
 */
internal suspend fun entrance(http: OkHttpClient, server: String, page: String): String {
    val url = (server + page).toHttpUrlOrNull() ?: throw ServerException.BadAnswer("not a server address")
    if (url.isHttps) return server
    val asking = http.newBuilder().followRedirects(false).build()
    var at: HttpUrl = url
    repeat(REDIRECTS) {
        val to = io { asking.newCall(Request.Builder().url(at).build()).await() }.use { it.redirect(at) } ?: return server
        at = to
        if (!to.isHttps) return@repeat // Perhaps the next one has it.
        val path = to.encodedPath.trimEnd('/')
        val same = path.endsWith(page)
        val base = if (same) path.removeSuffix(page) else if (path.endsWith("/login")) path.removeSuffix("/login") else ""
        val address = to.newBuilder().username("").password("").encodedPath("$base/")
            .query(null).fragment(null).build().toString().trimEnd('/')
        if (to.host != url.host || !same) throw ServerException.Elsewhere(address)
        return address
    }
    return server
}

internal fun Response.redirect(from: HttpUrl): HttpUrl? = if (isRedirect) header("Location")?.let(from::resolve) else null

internal suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resume(response) { _, r, _ -> r.close() } else response.close()
        }
    })
}
