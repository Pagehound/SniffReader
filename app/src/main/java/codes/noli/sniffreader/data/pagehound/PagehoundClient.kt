package codes.noli.sniffreader.data.pagehound

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import codes.noli.sniffreader.data.account.LibraryPrefs
import codes.noli.sniffreader.data.account.LegacyOwner
import codes.noli.sniffreader.data.account.SecretBox
import codes.noli.sniffreader.data.remote.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.UUID

/** Public identity only. A second login replaces [login] but keeps the same library binding. */
@Serializable
data class PagehoundSession(
    val server: String,
    val username: String,
    val userId: String,
    val instance: String,
    val generation: Long,
    val binding: String,
    val download: Boolean,
    val analyze: Boolean,
    val manage: Boolean,
    val metadata: Boolean,
    val markRead: Boolean = false,
    val finishRevision: Long = 0L,
    val expired: Boolean = false,
    val login: String = UUID.randomUUID().toString(),
    val privateLibrariesV1: Boolean = false,
    val uploadOptions: UploadOptions? = null,
    /** This login may send management requests. Older ones need a fresh sign-in. */
    val nativeManage: Boolean = false,
) {
    internal fun sameAccount(s: PagehoundSession) =
        server == s.server && instance == s.instance && generation == s.generation && userId == s.userId

    internal fun allows(s: PagehoundSession?) =
        s != null && sameAccount(s) && s.binding == binding && s.login == login && privateLibrariesV1 == s.privateLibrariesV1 && !s.expired

    override fun toString() = "PagehoundSession(active=${!expired})"
}

data class PagehoundCatalog(
    val snapshot: String,
    val libraries: List<JsonObject>,
    val items: List<JsonObject>,
    val collections: List<JsonObject> = emptyList(),
    /** Grants actually observed with this snapshot, including any change since sign-in. */
    val account: PagehoundSession? = null,
)

private const val PRIVATE_LIBRARIES = "privateLibrariesV1"
private val capabilities = JsonArray(listOf(JsonPrimitive(PRIVATE_LIBRARIES)))
private const val JSON_LIMIT = 1024L * 1024L
private const val DISCOVERY_FAILURE = "This server needs a version of Pagehound with the native reader API."
private class Tokens(val s: PagehoundSession, val access: String, val refresh: String) {
    val issued = System.nanoTime()
}

/**
 * All authenticated requests, including Media3 ranges, use the same rotating session.
 * No legacy password, web session, permissive redirect or fallback to HTTP.
 */
class PagehoundClient(
    http: OkHttpClient,
    private val prefs: DataStore<Preferences>,
    private val box: SecretBox,
) {
    companion object {
        val SESSION = stringPreferencesKey("pagehound.session")
        private val REFRESH = stringPreferencesKey("pagehound.refresh")
        private val JSON = "application/json; charset=utf-8".toMediaType()
        fun sessionOf(p: Preferences): PagehoundSession? =
            p[SESSION]?.let { Json.decodeFromString<PagehoundSession>(it) }
    }

    val session: Flow<PagehoundSession?> = prefs.data.map(::sessionOf).distinctUntilChanged()
    suspend fun current(): PagehoundSession? = session.first()
    internal suspend fun canReadLegacy(key: String, s: PagehoundSession) = LegacyOwner.mayRead(prefs.data.first(), key, s)

    private val lock = Mutex()
    private var preview: Tokens? = null
    private var active: Tokens? = null
    // Read synchronously at input time, even before DataStore has loaded on a cold start.
    // Only a new activation changes this identity. Token refresh keeps it stable.
    @Volatile internal var activation = Any()
        private set
    private val direct = http.newBuilder().followRedirects(false).followSslRedirects(false)
        .cache(null).cookieJar(CookieJar.NO_COOKIES).retryOnConnectionFailure(false).build()
    val signedIn: OkHttpClient = direct.newBuilder().addInterceptor(::authorize).build()

    /** Discover the protocol before sending her password. The preview never becomes a worker session on its own. */
    suspend fun signIn(server: String, username: String, password: String): PagehoundSession = withContext(Dispatchers.IO) {
        val value = server.trim()
        val address = (if ("://" in value) value else "https://$value").toHttpUrlOrNull()
        if (address == null || !address.isHttps || address.query != null || address.fragment != null ||
            address.username.isNotEmpty() || address.password.isNotEmpty()) {
            throw PagehoundError(0, "Use the HTTPS address of your Pagehound server.")
        }
        val base = address.toString().trimEnd('/')
        val info = try {
            direct.newCall(Request.Builder().url("$base/v1/info").build()).await().readObject(JSON_LIMIT)
        } catch (e: PagehoundError) {
            if (e.code in listOf(0, 404, 405)) throw PagehoundError(e.code, DISCOVERY_FAILURE)
            throw e
        }
        if (info.str("product") != "Pagehound" || info.long("version") != 1L) throw PagehoundError(0, DISCOVERY_FAILURE)
        val instance = info.text("instance")
        val generation = info.integer("generation")
        val request = post("$base/v1/session", buildJsonObject {
            put("username", username.trim())
            put("password", password)
            put("preview", true)
            if (info.bool(PRIVATE_LIBRARIES)) put("capabilities", capabilities)
        })
        val reply = try {
            direct.newCall(request).await().readObject(JSON_LIMIT)
        } catch (e: PagehoundError) {
            if (e.code == 401) throw PagehoundError(401, "Check your Pagehound username and password.")
            throw e
        }
        val session = PagehoundSession(
            base, reply.text("username"), reply.text("userId"), instance, generation, UUID.randomUUID().toString(),
            reply.bool("download"), reply.bool("analyze"), reply.bool("manage"), reply.bool("metadata"),
            privateLibrariesV1 = info.bool(PRIVATE_LIBRARIES),
        )
        if (!reply.bool("preview")) throw PagehoundError(0, DISCOVERY_FAILURE)
        val tokens = Tokens(account(session, reply), reply.text("accessToken"), "")
        lock.withLock {
            val prior = current()
            if (prior != null && !session.sameAccount(prior)) {
                revoke(tokens)
                throw PagehoundError(409, "Sign in to the same Pagehound account or sign out first.")
            }
            val candidate = session.copy(binding = prior?.binding ?: session.binding)
            preview?.let { revoke(it) }
            val identity = tokens.s.copy(binding = candidate.binding)
            preview = Tokens(identity, tokens.access, tokens.refresh)
            identity
        }
    }

    /** Call only once a migration decision has been made. Never resurrect a preview after logout. */
    suspend fun activate(s: PagehoundSession) = withContext(Dispatchers.IO) {
        lock.withLock {
            val t = preview?.takeIf { s.allows(it.s) && fresh(it) } ?: throw PagehoundError(401)
            val prior = current()
            if (prior != null && (!s.sameAccount(prior) || prior.binding != s.binding)) throw PagehoundError(409)
            val request = post("${s.server}/v1/activate", buildJsonObject {}).newBuilder()
                .header("Authorization", "Bearer ${t.access}").build()
            val upgraded = tokens(s, direct.newCall(request).execute().readObject(JSON_LIMIT))
            try {
                activation = Any()
                save(upgraded)
            } catch (e: Exception) {
                revoke(upgraded)
                throw e
            } finally {
                preview = null
            }
        }
    }

    suspend fun discard(s: PagehoundSession) = withContext(Dispatchers.IO + NonCancellable) {
        val old = lock.withLock { preview?.takeIf { it.s.login == s.login }?.also { preview = null } }
        old?.let { revoke(it) }
    }

    suspend fun signOut(s: PagehoundSession) = withContext(Dispatchers.IO + NonCancellable) {
        val old = lock.withLock {
            val current = current()?.takeIf { s.binding == it.binding && s.login == it.login } ?: return@withLock emptyList()
            val access = if (current.expired) null else try { active ?: refresh(current) } catch (_: IOException) { null }
            prefs.edit { p ->
                if (sessionOf(p)?.login == s.login) {
                    p.remove(SESSION)
                    p.remove(REFRESH)
                }
            }
            active = null
            listOfNotNull(access, preview).also { preview = null }
        }
        old.forEach(::revoke)
    }

    private fun revoke(t: Tokens) {
        val request = post("${t.s.server}/v1/logout", buildJsonObject {}).newBuilder()
            .header("Authorization", "Bearer ${t.access}").build()
        try {
            val call = direct.newCall(request)
            call.timeout().timeout(4, java.util.concurrent.TimeUnit.SECONDS)
            call.execute().close()
        } catch (_: IOException) {
            // Offline sign-out still forgets the local keys.
        }
    }

    private fun tokens(s: PagehoundSession, o: JsonObject): Tokens =
        Tokens(account(s, o), o.text("accessToken"), o.text("refreshToken"))

    private fun account(s: PagehoundSession, o: JsonObject): PagehoundSession {
        if (o.text("userId") != s.userId || o.text("instance") != s.instance ||
            o.integer("generation") != s.generation) throw PagehoundError(409, "The server or account has changed.")
        if (s.privateLibrariesV1 != o.bool(PRIVATE_LIBRARIES)) invalidReply()
        return s.copy(username = o.text("username"), download = o.bool("download"), analyze = o.bool("analyze"),
            manage = o.bool("manage"), metadata = o.bool("metadata"),
            markRead = o.bool("markRead"), finishRevision = o.long("finishRevision"),
            uploadOptions = UploadOptions.from(o, s.privateLibrariesV1), nativeManage = o.bool("nativeManage"))
    }

    /** Null means this login predates device registration and needs a fresh sign-in. */
    internal suspend fun negotiate(s: PagehoundSession): PagehoundSession? = withContext(Dispatchers.IO) {
        if (s.privateLibrariesV1) return@withContext s
        val info = direct.newCall(Request.Builder().url("${s.server}/v1/info").build()).await().readObject(JSON_LIMIT)
        if (info.str("product") != "Pagehound" || info.long("version") != 1L ||
            info.text("instance") != s.instance || info.integer("generation") != s.generation) throw PagehoundError(409)
        if (!info.bool(PRIVATE_LIBRARIES)) return@withContext s
        val reply = try {
            request(s, "/v1/session/capabilities", buildJsonObject { put("capabilities", capabilities) })
        } catch (e: PagehoundError) {
            // A denied upgrade is specific to this endpoint. Keep the existing login and offline shelf.
            if (e.code != 403) throw e
            return@withContext null
        }
        updateAccount(s, account(s.copy(privateLibrariesV1 = true), reply))
    }

    internal suspend fun permissions(s: PagehoundSession): PagehoundSession =
        updateAccount(s, account(s, get(s, "/v1/me").readObject(JSON_LIMIT)))

    private suspend fun updateAccount(s: PagehoundSession, next: PagehoundSession) = lock.withLock {
        prefs.edit { p ->
            if (!s.allows(sessionOf(p))) throw PagehoundError(401)
            p[SESSION] = Json.encodeToString(next)
        }
        active = active?.let { Tokens(next, it.access, it.refresh) }
        next
    }

    private suspend fun save(t: Tokens) {
        val sealed = box.seal(t.refresh)
        prefs.edit { p ->
            LibraryPrefs.make(p)
            p[SESSION] = Json.encodeToString(t.s)
            p[REFRESH] = sealed
        }
        active = t
    }

    private suspend fun expire(s: PagehoundSession): Nothing {
        if (active?.s?.login == s.login) active = null
        prefs.edit { p ->
            if (sessionOf(p)?.login == s.login) {
                p[SESSION] = Json.encodeToString(s.copy(expired = true))
                p.remove(REFRESH)
            }
        }
        throw PagehoundError(401)
    }

    // Synchronous HTTP here avoids waiting for a free OkHttp dispatcher slot while all slots are refreshing.
    private suspend fun refresh(s: PagehoundSession): Tokens {
        val prefsNow = prefs.data.first()
        if (!s.allows(sessionOf(prefsNow))) throw PagehoundError(401)
        val key = try { prefsNow[REFRESH]?.let(box::open) } catch (_: Exception) { null } ?: expire(s)
        val request = post("${s.server}/v1/refresh", buildJsonObject { put("refreshToken", key) })
        val t = try {
            val response = direct.newCall(request).execute().readObject(JSON_LIMIT)
            // An earlier opt-in may have committed just before its reply was lost.
            tokens(if (response.bool(PRIVATE_LIBRARIES)) s.copy(privateLibrariesV1 = true) else s, response)
        } catch (e: PagehoundError) {
            if (e.code in listOf(400, 401, 403, 409)) expire(s)
            throw e
        }
        save(t)
        return t
    }

    private suspend fun access(s: PagehoundSession, used: String? = null): Tokens = lock.withLock {
        val latest = current()?.takeIf(s::allows) ?: throw PagehoundError(401)
        active?.takeIf { latest.allows(it.s) && it.access != used } ?: refresh(latest)
    }

    private fun authorize(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val s = runBlocking { current() } ?: throw PagehoundError(401)
        // A delayed interaction belongs to the exact login that generated it.
        val expected = request.tag(PagehoundSession::class.java)
        if (expected != null && !expected.allows(s)) throw PagehoundError(401)
        val url = request.url
        val base = s.server.toHttpUrlOrNull() ?: throw PagehoundError(401)
        if (url.fragment != s.binding || !sameOrigin(url, base)) throw PagehoundError(401)
        fun send(token: Tokens) = chain.proceed(request.newBuilder().header("Authorization", "Bearer ${token.access}").build())
        val first = runBlocking { access(s) }
        if (!s.allows(first.s)) throw PagehoundError(409)
        var r = send(first)
        if (r.code == 401) {
            r.close()
            val next = runBlocking { access(s, first.access) }
            if (!s.allows(next.s)) throw PagehoundError(409)
            r = send(next)
            if (r.code == 401) {
                r.close()
                runBlocking { lock.withLock { if (active === next) expire(next.s) } }
                throw PagehoundError(401)
            }
        }
        if (!s.allows(runBlocking { current() })) {
            r.close()
            throw PagehoundError(401)
        }
        return r
    }

    private fun sameOrigin(url: HttpUrl, base: HttpUrl) =
        url.isHttps && url.host == base.host && url.port == base.port &&
            url.username.isEmpty() && url.password.isEmpty() &&
            url.encodedPath.startsWith(base.encodedPath.trimEnd('/') + "/v1/")

    /** Media3 retains the binding fragment locally. It never goes on the wire. */
    fun url(s: PagehoundSession, path: String): String {
        if (!path.startsWith("/v1/") || '#' in path || '\\' in path) invalidReply()
        val address = (s.server + path).toHttpUrlOrNull() ?: invalidReply()
        val base = s.server.toHttpUrlOrNull() ?: invalidReply()
        if (!sameOrigin(address, base)) invalidReply()
        return address.newBuilder().fragment(s.binding).build().toString()
    }

    suspend fun get(s: PagehoundSession, path: String): Response =
        signedIn.newCall(Request.Builder().url(url(s, path)).tag(PagehoundSession::class.java, s).build()).await()

    internal suspend fun request(s: PagehoundSession, path: String, body: JsonObject? = null): JsonObject {
        val request = if (body == null) Request.Builder().url(url(s, path)) else post(url(s, path), body).newBuilder()
        return signedIn.newCall(request.tag(PagehoundSession::class.java, s).build()).await().readObject(JSON_LIMIT)
    }

    internal suspend fun send(s: PagehoundSession, path: String, bytes: ByteArray? = null, size: Int = 0): JsonObject? {
        val request = Request.Builder().url(url(s, path)).tag(PagehoundSession::class.java, s)
            .post((bytes ?: ByteArray(0)).toRequestBody(null, 0, size)).build()
        val reply = signedIn.newCall(request).await()
        if (reply.code == 204) return reply.use { null }
        if (bytes != null) reply.use { throw PagehoundError(it.code) }
        return reply.readObject(JSON_LIMIT)
    }

    internal suspend fun reportActivity(s: PagehoundSession) {
        if (!s.allows(current())) return
        val request = Request.Builder().url(url(s, "/v1/session/activity"))
            .tag(PagehoundSession::class.java, s)
            .post(ByteArray(0).toRequestBody()).build()
        // The shared interceptor handles rotation. Older servers may return 404 or 405.
        signedIn.newCall(request).await().use { }
    }

    private suspend fun readCatalog(s: PagehoundSession, path: String): JsonObject {
        val t = lock.withLock { preview?.takeIf { s.allows(it.s) } }
        val response = if (t == null) {
            if (!s.allows(current())) throw PagehoundError(401)
            get(s, path)
        } else {
            if (!fresh(t)) throw PagehoundError(401)
            val request = Request.Builder().url(url(s, path)).header("Authorization", "Bearer ${t.access}").build()
            direct.newCall(request).await()
        }
        return response.readObject(8 * JSON_LIMIT)
    }

    private fun fresh(t: Tokens) = System.nanoTime() - t.issued < 10L * 60 * 1_000_000_000

    suspend fun catalog(s: PagehoundSession): PagehoundCatalog = catalog(s, null)

    internal suspend fun catalog(s: PagehoundSession, prior: PagehoundCatalog?): PagehoundCatalog = withContext(Dispatchers.IO) {
        try {
            walk(s, prior)
        } catch (e: PagehoundError) {
            if (e.code != 409 && e.code != 410 && !(e.code == 403 && prior != null)) throw e
            walk(s, null)
        }
    }

    /** A delta consists of complete edition replacements, tombstones and a complete collection list. */
    private suspend fun walk(s: PagehoundSession, prior: PagehoundCatalog?): PagehoundCatalog {
        val items = prior?.items.orEmpty().associateByTo(linkedMapOf()) { it.text("id") }
        val ids = hashSetOf<String>()
        val cursors = hashSetOf<String>()
        var cursor = ""
        var first: JsonObject? = null
        var pageAccount: PagehoundSession? = null
        do {
            val q = listOfNotNull(
                prior?.let { "since=" + java.net.URLEncoder.encode(it.snapshot, "UTF-8") },
                cursor.takeIf { it.isNotEmpty() }?.let { "cursor=" + java.net.URLEncoder.encode(it, "UTF-8") },
            ).joinToString("&").let { if (it.isEmpty()) "" else "?$it" }
            val result = readCatalog(s, "/v1/catalog$q")
            val grants = account(s, result)
            if (first == null) {
                if (prior != null && (prior.libraries != result.array("libraries") ||
                        prior.items.any { it.supportsProgress() != result.supportsProgress() ||
                            it.bool("canDownload") != grants.download ||
                            it.bool("canEditMetadata") != grants.metadata || it.bool("canAnalyze") != grants.analyze ||
                            it.bool("canManage") != grants.manage })) {
                    // Stream URLs, originals and maps have different grants. Replace all of them together.
                    throw PagehoundError(410)
                }
                first = result
                pageAccount = grants
            }
            if (grants != pageAccount || result["libraries"] != first["libraries"] ||
                result.text("snapshot") != first.text("snapshot")) throw PagehoundError(409)
            if (!result.containsKey("cursor")) invalidReply()
            cursor = if (result["cursor"] == JsonNull) "" else result.text("cursor")
            if (!cursors.add(cursor)) invalidReply()
            for (item in result.array("items")) {
                if (!ids.add(item.text("id")) || item.text("kind") !in setOf("epub", "audio")) invalidReply()
                item.text("generation")
                item.libraryId(s)
                for (track in item.array("tracks")) {
                    // Stream-only readers get the EPUB's identity for matching but no file endpoint.
                    if (!grants.download && item.str("kind") == "epub" && track["path"] == JsonPrimitive("")) continue
                    url(s, track.text("path"))
                }
                item.str("cover").takeIf { it.isNotEmpty() }?.let { url(s, it) }
                items[item.text("id")] = item
            }
            if (prior != null) {
                val removed = result["removed"] as? JsonArray ?: invalidReply()
                val gone = result.strings("removed")
                if (removed.size != gone.size) invalidReply()
                for (id in gone) {
                    if (!ids.add(id)) invalidReply()
                    items.remove(id)
                }
            }
        } while (cursor.isNotEmpty())
        val root = first
        val result = PagehoundCatalog(root.text("snapshot"), root.array("libraries"), items.values.toList(), root.array("collections"), pageAccount)
        for ((id, item) in items) {
            val mate = item.str("pair").takeIf(String::isNotEmpty) ?: continue
            val paired = items[mate]
            if (paired == null || paired.str("pair") != id || paired.str("kind") == item.str("kind")) {
                if (prior != null) throw PagehoundError(410)
                invalidReply()
            }
        }
        lock.withLock {
            val grants = result.account ?: invalidReply()
            val t = preview
            if (t == null || !s.allows(t.s) || !fresh(t)) {
                val current = current()?.takeIf(s::allows) ?: throw PagehoundError(401)
                if (grants != current) prefs.edit { p ->
                    if (!s.allows(sessionOf(p))) throw PagehoundError(401)
                    p[SESSION] = Json.encodeToString(grants)
                }
            }
        }
        return result
    }

    suspend fun map(s: PagehoundSession, item: String): JsonObject = withContext(Dispatchers.IO) {
        val path = HttpUrl.Builder().scheme("https").host("localhost")
            .addPathSegment("v1").addPathSegment("maps").addPathSegment(item).build().encodedPath
        val result = get(s, path).readObject(32 * JSON_LIMIT)
        if (result.text("id") != item || result.integer("version") != 1L) invalidReply()
        result
    }

    internal suspend fun change(s: PagehoundSession, body: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        if (!s.allows(current())) throw PagehoundError(401)
        request(s, "/v1/change", body)
    }

    private fun post(url: String, body: JsonObject) = Request.Builder().url(url)
        .post(body.toString().toRequestBody(JSON)).build()

    private fun Response.readObject(max: Long): JsonObject = use { r ->
        if (!r.isSuccessful) throw PagehoundError(r.code)
        if (r.body.contentLength() > max || r.body.source().request(max + 1)) invalidReply()
        jsonObject(r.body.string())
    }
}
