package codes.noli.sniffreader.data.remote

import codes.noli.sniffreader.domain.isFolderAudio
import codes.noli.sniffreader.BuildConfig
import codes.noli.sniffreader.data.account.AbsAccount
import codes.noli.sniffreader.data.account.AbsAccountStore
import codes.noli.sniffreader.domain.AudioChapter
import codes.noli.sniffreader.domain.AudioFile
import codes.noli.sniffreader.domain.ListeningPatch
import codes.noli.sniffreader.domain.ServerListening
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/** An entry of the server's list, before its chapters and files are asked for. */
data class ListedRecording(val itemId: String, val updatedAt: Long, /** False: missing, invalid, or without audio. */ val usable: Boolean)

/** Everything the server says about a recording. */
data class ServerRecording(val itemId: String, val title: String, val authors: List<String>, val narrators: List<String>, val description: String?, val genres: List<String>,
    val series: String?, val number: Double?, val language: String?, val seconds: Double, val chapters: List<AudioChapter>, val files: List<AudioFile>, val addedAt: Long, val updatedAt: Long)

/** The password isn't accepted any more, or nobody is signed in. */
class RefusedException : IOException("Audiobookshelf doesn't accept the password")

/**
 * Audiobookshelf, as of 2.39.0.
 *
 * 40 refused logins lock everybody out of the server for ten minutes. So there's one place that renews the sign-in, one
 * at a time for the lists, the player and the ear together, and a refused password is never tried twice.
 */
class AbsClient(private val http: OkHttpClient, private val accounts: AbsAccountStore) {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; coerceInputValues = true; isLenient = true }

    /** For whatever asks as her: adds the token, and renews it when an hour is over. Its trouble is a [RefusedException]. */
    val signedIn: OkHttpClient = http.newBuilder().addInterceptor(::withToken).build()

    /** For passwords and refresh tokens: they never follow a redirect to somewhere else. */
    private val strict = http.newBuilder().followRedirects(false).build()

    class Tokens(val access: String, val refresh: String)

    /** The access token, and whose it is. It lives for an hour, so it's never saved. */
    @Volatile private var access: Pair<String, String>? = null
    private val renewing = Mutex()

    // ---- signing in ----

    /** Where to sign in. Throws [ServerException.NoPasswordLogin] when that only works on a web page. No password is sent. */
    suspend fun entrance(server: String): String {
        val address = entrance(http, server, "/status")
        val status = decode<Status>(io { http.newCall(request("$address/status".toHttpUrlOrNull()!!).build()).await().use { if (it.isSuccessful) it.body.string() else throw ServerException.BadStatus(it.code) } })
        if (status.app != "audiobookshelf") throw ServerException.BadAnswer("not an Audiobookshelf")
        if (status.authMethods != null && "local" !in status.authMethods) throw ServerException.NoPasswordLogin()
        return address
    }

    /** Throws [ServerException.Unauthorized] when the password is wrong. */
    suspend fun login(server: String, username: String, password: String): Tokens = io { askToLogin(server, username, password) }

    /** She has signed in. */
    fun use(account: AbsAccount, tokens: Tokens) { access = account.id to tokens.access }
    /** And out. */
    fun forget() { access = null }

    private fun askToLogin(server: String, username: String, password: String): Tokens {
        val body = buildJsonObject { put("username", username); put("password", password) }
        val url = "$server/login".toHttpUrlOrNull() ?: throw ServerException.BadAnswer("not a server address")
        return strict.newCall(request(url).header("x-return-tokens", "true").post(body.toString().toRequestBody(JSON)).build()).execute().use(::tokens)
    }

    /** It has https now. Signing in again finds the new address. */
    private fun Response.isSecureNow() = request.url.let { from -> !from.isHttps && redirect(from)?.let { it.isHttps && it.host == from.host } == true }

    private fun tokens(r: Response): Tokens {
        if (r.code == 401 || r.isSecureNow()) throw ServerException.Unauthorized()
        if (!r.isSuccessful) throw ServerException.BadStatus(r.code)
        val user = decode<Login>(r.body.string()).user
        return Tokens(user.accessToken ?: throw ServerException.BadAnswer("a login without a token"), user.refreshToken ?: throw ServerException.BadAnswer("a login without a token"))
    }

    private fun withToken(chain: Interceptor.Chain): Response {
        val account = runBlocking { accounts.current() } ?: throw RefusedException()
        val url = chain.request().url
        // Hers from the start to the end: if she has signed out since, it mustn't go out in someone else's name.
        if ((chain.request().tag(AbsAccount::class.java)?.id ?: url.fragment) != account.id) throw IOException("another account is signed in")
        val base = account.server.toHttpUrlOrNull()
        if (base == null || url.scheme != base.scheme || url.host != base.host || url.port != base.port) throw IOException("an address of another server")
        fun ask(token: String) = chain.proceed(chain.request().newBuilder().header("Authorization", "Bearer $token").header("User-Agent", AGENT).build())
        val token = access?.takeIf { it.first == account.id }?.second ?: runBlocking { renew(account, null) }
        val r = ask(token)
        if (r.code != 401) return r
        r.close()
        return ask(runBlocking { renew(account, token) })
    }

    /** A token in place of [used]. Someone else may have fetched one in the meantime. */
    private suspend fun renew(account: AbsAccount, used: String?): String = renewing.withLock {
        access?.takeIf { it.first == account.id && it.second != used }?.let { return@withLock it.second }
        if (accounts.isRefused(account)) throw RefusedException()
        val fresh = try {
            accounts.refresh(account)?.let(accountRefresh(account)) ?: askToLogin(account.server, account.username, account.password)
        } catch (e: ServerException.Unauthorized) {
            accounts.setRefused(account)
            throw RefusedException()
        } catch (e: ServerException) { throw IOException(e.message, e) }
        accounts.setRefresh(account, fresh.refresh)
        access = account.id to fresh.access
        fresh.access
    }

    /** Null when it's refused: it's 30 days old, or its answer got lost the last time. Then there's still the password, once. */
    private fun accountRefresh(account: AbsAccount): (String) -> Tokens? = { token ->
        strict.newCall(request("${account.server}/auth/refresh".toHttpUrlOrNull()!!).header("x-refresh-token", token).post("{}".toRequestBody(JSON)).build()).execute()
            .use { if (it.code in listOf(400, 401, 403)) null else tokens(it) }
    }

    // ---- the library ----

    /** Every recording there is, also those that can't be heard right now. */
    suspend fun list(account: AbsAccount): List<ListedRecording> =
        get<Libraries>(account, "/api/libraries").libraries.filter { it.mediaType == "book" }.flatMap { l ->
            get<Items>(account, "/api/libraries/${l.id}/items?minified=1&limit=0").results.filterNot { it.id.isFolderAudio }.map { i ->
                ListedRecording(i.id, i.updatedAt, !i.isMissing && !i.isInvalid && (i.media?.numTracks ?: 0) > 0 && (i.media?.duration ?: 0.0) > 0)
            }
        }

    /** Never for none: the server refuses an empty list. */
    suspend fun details(account: AbsAccount, ids: List<String>): List<ServerRecording> {
        require(ids.none { it.isFolderAudio })
        val body = buildJsonObject { put("libraryItemIds", JsonArray(ids.map(::JsonPrimitive))) }
        return decode<Batch>(call(account, "/api/items/batch/get") { post(body.toString().toRequestBody(JSON)) }).libraryItems.filterNot { it.id.isFolderAudio }.mapNotNull { i ->
            val m = i.media ?: return@mapNotNull null
            val about = m.metadata
            var start = 0.0
            val files = m.tracks.map { t -> AudioFile(t.ino, t.duration, t.metadata?.size ?: 0, start).also { start += t.duration } }
            if (files.isEmpty() || start <= 0) return@mapNotNull null
            val series = about.series.firstOrNull()
            ServerRecording(i.id, about.title?.trim().orEmpty().ifEmpty { "Untitled" }, about.authors.map { it.name.trim() }, about.narrators.map { it.trim() }, (about.descriptionPlain ?: about.description)?.trim()?.ifEmpty { null },
                about.genres.map { it.trim() }.filter { it.isNotEmpty() }, series?.name?.trim()?.ifEmpty { null }, series?.sequence?.trim()?.toDoubleOrNull(), about.language?.trim()?.ifEmpty { null }, start,
                m.chapters.sortedBy { it.start }.map { AudioChapter(it.start, it.title.orEmpty()) }, files, i.addedAt, i.updatedAt)
        }
    }

    private fun serverId(id: String) = id.also { require(!it.isFolderAudio) }

    /** Null when it has none. */
    suspend fun cover(account: AbsAccount, itemId: String): ByteArray? = answer(account, "/api/items/${serverId(itemId)}/cover?width=600&format=jpeg").use { r ->
        if (r.code == 404) null else if (r.isSuccessful) io { r.body.bytes() } else throw ServerException.BadStatus(r.code)
    }

    /** Where a file of a recording can be read, in ranges. For [signedIn]: what follows the # stays here, and says whose request it is. */
    fun file(account: AbsAccount, itemId: String, ino: String) = "${account.server}/api/items/${serverId(itemId)}/file/$ino#${account.id}"

    // ---- places ----

    /** All of hers, by recording. One that isn't in here has none. */
    suspend fun places(account: AbsAccount): Map<String, ServerListening> =
        get<Places>(account, "/api/me/progress").mediaProgress.filter { it.episodeId == null && it.libraryItemId != null && !it.libraryItemId.isFolderAudio }.associate { it.libraryItemId!! to it.toServer() }

    suspend fun place(account: AbsAccount, itemId: String): ServerListening? = answer(account, "/api/me/progress/${serverId(itemId)}").use { r ->
        if (r.code == 404) null else if (r.isSuccessful) decode<Place>(io { r.body.string() }).toServer() else throw ServerException.BadStatus(r.code)
    }

    suspend fun send(account: AbsAccount, itemId: String, p: ListeningPatch, length: Double) {
        val body = buildJsonObject {
            p.finished?.let { put("isFinished", it) }
            p.seconds?.let { put("currentTime", it); put("duration", length); put("progress", (it / length).coerceIn(0.0, 1.0)) }
            p.at?.let { put("lastUpdate", it) }
        }
        call(account, "/api/me/progress/${serverId(itemId)}") { patch(body.toString().toRequestBody(JSON)) }
    }

    // ---- requests ----

    private suspend inline fun <reified T> get(account: AbsAccount, path: String): T = decode(call(account, path))

    private suspend fun call(account: AbsAccount, path: String, build: Request.Builder.() -> Unit = {}): String =
        answer(account, path, build).use { r -> if (r.isSuccessful) io { r.body.string() } else throw ServerException.BadStatus(r.code) }

    private suspend fun answer(account: AbsAccount, path: String, build: Request.Builder.() -> Unit = {}): Response {
        val url = (account.server + path).toHttpUrlOrNull() ?: throw ServerException.BadAnswer("not a server address")
        try {
            val r = io { signedIn.newCall(request(url).apply(build).tag(AbsAccount::class.java, account).build()).apply { timeout().timeout(LIMIT, TimeUnit.SECONDS) }.await() }
            if (r.isSecureNow()) { r.close(); accounts.setRefused(account); throw ServerException.Unauthorized() }
            return r
        } catch (e: ServerException.Unreachable) {
            val why = generateSequence<Throwable>(e.why) { it.cause }
            if (why.any { it is RefusedException }) throw ServerException.Unauthorized()
            throw why.firstNotNullOfOrNull { it as? ServerException } ?: e // Renewing the sign-in got an answer, only not a good one.
        }
    }

    private fun request(url: HttpUrl) = Request.Builder().url(url).header("User-Agent", AGENT)

    private inline fun <reified T> decode(text: String): T = try { json.decodeFromString<T>(text) } catch (e: IllegalArgumentException) { throw ServerException.BadAnswer("not JSON we know", e) }

    @Serializable private class Status(val app: String? = null, val authMethods: List<String>? = null)
    @Serializable private class Login(val user: User)
    @Serializable private class User(val accessToken: String? = null, val refreshToken: String? = null)
    @Serializable private class Libraries(val libraries: List<AbsLibrary>)
    @Serializable private class AbsLibrary(val id: String, val mediaType: String? = null)
    @Serializable private class Items(val results: List<Item>)
    @Serializable private class Item(val id: String, val addedAt: Long = 0, val updatedAt: Long = 0, val isMissing: Boolean = false, val isInvalid: Boolean = false, val media: MinifiedMedia? = null)
    @Serializable private class MinifiedMedia(val numTracks: Int = 0, val duration: Double? = null)
    @Serializable private class Batch(val libraryItems: List<FullItem>)
    @Serializable private class FullItem(val id: String, val addedAt: Long = 0, val updatedAt: Long = 0, val media: Media? = null)
    @Serializable private class Media(val metadata: Metadata, val chapters: List<Chapter> = emptyList(), val tracks: List<Track> = emptyList())
    @Serializable private class Metadata(val title: String? = null, val authors: List<Named> = emptyList(), val narrators: List<String> = emptyList(), val series: List<InSeries> = emptyList(),
        val genres: List<String> = emptyList(), val description: String? = null, val descriptionPlain: String? = null, val language: String? = null)
    @Serializable private class Named(val name: String)
    @Serializable private class InSeries(val name: String, val sequence: String? = null)
    @Serializable private class Chapter(val start: Double, val title: String? = null)
    @Serializable private class Track(val ino: String, val duration: Double = 0.0, val metadata: FileFacts? = null)
    @Serializable private class FileFacts(val size: Long = 0)
    @Serializable private class Places(val mediaProgress: List<Place>)
    @Serializable private class Place(val libraryItemId: String? = null, val episodeId: String? = null, val currentTime: Double? = null, val isFinished: Boolean = false, val lastUpdate: Long? = null) {
        fun toServer() = ServerListening(currentTime ?: 0.0, isFinished, lastUpdate)
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        val AGENT = "SniffReader/${BuildConfig.VERSION_NAME}"
        const val LIMIT = 45L
    }
}
