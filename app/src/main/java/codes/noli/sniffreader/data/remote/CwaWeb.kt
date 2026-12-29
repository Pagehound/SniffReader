package codes.noli.sniffreader.data.remote

import codes.noli.sniffreader.BuildConfig
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** What became of a change. DONE also when the server already had it that way. */
enum class ChangeResult { DONE, /** The collection or book isn't there any more. */ GONE, /** The server won't have it, now or on a second try. */ REFUSED }

/**
 * Remembers web logins on disk. CWA allows an account 3 a minute and 40 a day, and Boox closes apps all the time, so
 * each start may need a new one.
 */
interface LoginLog {
    /** Asked right before a login, and counts it. False when it would be too many. */
    suspend fun take(): Boolean
    suspend fun failed()
    /** In the last hour, for whatever reason. Trying on and on would lock the account out for the day. */
    suspend fun failedLately(): Boolean
    /** This account may not change books. Asking again would use up a login each time, so it's tried once a day. */
    suspend fun mayNotEdit()
    suspend fun mayNotEditToday(): Boolean
    suspend fun forgetFailure()
}

/**
 * The few things CWA only offers on its web pages: changing collections. It needs a web login instead of Basic auth.
 * The session stays in memory and is used again, because CWA allows an account 3 logins a minute and 40 a day.
 */
class CwaWeb(base: OkHttpClient, private val logins: LoginLog, private val now: () -> Long = System::currentTimeMillis) {
    private val cookies = object : CookieJar {
        private val all = ConcurrentHashMap<String, Cookie>()
        override fun loadForRequest(url: HttpUrl) = all.values.filter { it.matches(url) && it.expiresAt > now() }
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = cookies.forEach { all[it.name] = it }
        fun clear() = all.clear()
    }
    // A redirect is the answer here: to the new collection, or to the login page.
    private val http = base.newBuilder().cookieJar(cookies).followRedirects(false).build()
    private val one = Mutex()
    @Volatile private var signedIn: String? = null
    /** Goes up when the password may have changed. A login with the old one that's still on its way then says nothing about the new one. */
    @Volatile private var era = 0
    private var token = ""

    /** The new collection's id. Null when she already has one with this name. */
    suspend fun createCollection(account: Account, name: String): Long? =
        change(account, "/shelf/create", "title" to name).let { r -> NEW.find(r.location)?.groupValues?.get(1)?.toLong() ?: if (r.code == 200) null else throw unexpected(r) }

    suspend fun renameCollection(account: Account, id: Long, name: String): ChangeResult = change(account, "/shelf/edit/$id", "title" to name).let { r ->
        when { r.code == 302 && NEW.containsMatchIn(r.location) -> ChangeResult.DONE; r.code == 302 -> ChangeResult.GONE; r.code == 200 -> ChangeResult.REFUSED; r.code == 404 -> ChangeResult.GONE; else -> throw unexpected(r) }
    }

    /** The answer is the same whether it worked or not. Look at the list afterwards. */
    suspend fun deleteCollection(account: Account, id: Long) { change(account, "/shelf/delete/$id") }

    suspend fun addToCollection(account: Account, id: Long, bookId: Long): ChangeResult = change(account, "/shelf/add/$id/$bookId", quick = true).let { r ->
        when { r.code == 204 || r.code == 400 && "already part" in r.body -> ChangeResult.DONE; r.code == 403 -> ChangeResult.REFUSED; r.code == 400 && "nvalid" in r.body -> ChangeResult.GONE; else -> throw unexpected(r) }
    }

    suspend fun removeFromCollection(account: Account, id: Long, bookId: Long): ChangeResult = change(account, "/shelf/remove/$id/$bookId", quick = true).let { r ->
        when { r.code == 204 || r.code == 410 -> ChangeResult.DONE; r.code == 403 -> ChangeResult.REFUSED; r.code == 400 && "nvalid" in r.body -> ChangeResult.GONE; else -> throw unexpected(r) }
    }

    /** Changes one thing about a book, for everyone: "tags" (the whole list), "series" or "series_index". The server also rewrites the book's file each time. */
    suspend fun editBook(account: Account, bookId: Long, what: String, value: String) {
        if (logins.mayNotEditToday()) throw ServerException.NoPermission()
        val r = change(account, "/ajax/editbooks/$what", "pk" to "$bookId", "value" to value, quick = true)
        if (r.code == 403) { logins.mayNotEdit(); throw ServerException.NoPermission() }
        if (r.code != 200 || !Regex(""""success":\s*true""").containsMatchIn(r.body)) throw unexpected(r)
    }

    suspend fun forgetLogin() { era++; signedIn = null; cookies.clear(); logins.forgetFailure() }

    private class Reply(val code: Int, val location: String, val body: String)
    private fun unexpected(r: Reply) = ServerException.BadAnswer("an answer we don't know: ${r.code}")

    /** Sends one form. When the session has ended, logs in and sends it once more. */
    private suspend fun change(account: Account, path: String, vararg form: Pair<String, String>, quick: Boolean = false): Reply = one.withLock {
        val began = era
        val fresh = signedIn != who(account)
        if (fresh) signIn(account)
        val first = send(account, path, form.toMap(), quick)
        if (!first.sessionEnded()) return@withLock first
        if (fresh) throw refuse("a new session didn't count", began)
        if (began != era) throw ServerException.NoWebLogin("the account changed meanwhile")
        signIn(account)
        send(account, path, form.toMap(), quick).also { if (it.sessionEnded()) throw refuse("a new session didn't count", began) }
    }

    private fun who(account: Account) = account.source + account.password

    /** Trying on and on would lock the account out for the day, so this waits an hour, whatever went wrong. */
    private suspend fun refuse(why: String, began: Int): ServerException {
        signedIn = null
        if (began == era) logins.failed()
        return ServerException.NoWebLogin(why)
    }

    /** Flask answers 400 with a whole page when the token is no good, and sends her to the login page when the login is. */
    private fun Reply.sessionEnded() = code == 400 && "<html" in body || code == 302 && "/login" in location || code == 401

    private suspend fun signIn(account: Account) {
        val began = era
        signedIn = null
        if (logins.failedLately()) throw ServerException.NoWebLogin("it didn't work a while ago")
        cookies.clear()
        token = TOKEN.find(send(account, "/login", null).body)?.groupValues?.get(1) ?: throw refuse("a login page without a token", began)
        if (!logins.take()) throw ServerException.NoWebLogin("too many lately")
        val r = send(account, "/login", mapOf("username" to account.username, "password" to account.password, "next" to "/"))
        if (r.code != 302 || "/login" in r.location) throw refuse("it was refused", began)
        // The login starts a new session, with a new token.
        token = TOKEN.find(send(account, "/shelf/create", null).body)?.groupValues?.get(1) ?: throw refuse("a page without a token", began)
        if (began != era) throw ServerException.NoWebLogin("the account changed meanwhile")
        signedIn = who(account)
        SrLog.i("web", "signed in for changes")
    }

    private suspend fun send(account: Account, path: String, form: Map<String, String>?, quick: Boolean = false): Reply = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(account.server + path).header("User-Agent", "SniffReader/${BuildConfig.VERSION_NAME}").header("Referer", account.server + "/")
        if (form != null) request.post(FormBody.Builder().apply { form.forEach { (k, v) -> add(k, v) }; add("csrf_token", token) }.build()).header("X-CSRFToken", token)
        if (quick) request.header("X-Requested-With", "XMLHttpRequest")
        try {
            http.newCall(request.build()).await().use { Reply(it.code, it.header("Location").orEmpty(), it.body.string()) }
        } catch (e: IOException) { throw ServerException.Unreachable(e) }
    }

    private companion object {
        val TOKEN = Regex("""name="csrf_token"[^>]*value="([^"]+)"""")
        val NEW = Regex("""/shelf/(\d+)$""")
    }
}
