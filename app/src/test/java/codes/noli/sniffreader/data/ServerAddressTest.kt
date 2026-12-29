package codes.noli.sniffreader.data

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.Session
import codes.noli.sniffreader.data.account.isUnprotected
import codes.noli.sniffreader.data.account.leadsHome
import codes.noli.sniffreader.data.account.serverAddresses
import codes.noli.sniffreader.data.remote.CwaClient
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.data.remote.defaultHttpClient
import codes.noli.sniffreader.reader.RenderGuard
import codes.noli.sniffreader.ui.SignInFlow
import codes.noli.sniffreader.ui.SignInStage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import okhttp3.Headers.Companion.headersOf
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/** Servers with and without https. Her password never goes out before it's clear where to. */
@RunWith(AndroidJUnit4::class)
class ServerAddressTest {
    private val cwa = FakeCwa().apply { add(FakeCwa.Book(1, "First")) }
    /** The fake server says nothing at all to someone who tries https. A real one hangs up. */
    private val h = Harness(cwa, defaultHttpClient().newBuilder().readTimeout(3, java.util.concurrent.TimeUnit.SECONDS).build())
    /** Every request that carried a password, or could have. */
    private val passwords = CopyOnWriteArrayList<String>()
    @After fun close() = h.close()

    /** This server has https now, and sends everyone there. */
    private fun moves(to: String) { cwa.override = { r: RecordedRequest -> if (r.headers["Authorization"] != null || r.method == "POST") passwords += r.target; MockResponse(301, headersOf("Location", to + r.target)) } }
    private val secure get() = cwa.url.replaceFirst("http://", "https://")

    @Test fun `what she types, and where the app tries`() {
        for (public in listOf("ebook.example.com", "8.8.8.8:8083", "172.32.0.1", "100.128.0.1", "local.example.com", "192.168.1.example.com")) assertEquals("only with https", 1, serverAddresses(public).size)
        for (home in listOf("192.168.1.5:8083", "10.0.0.2", "172.16.3.4", "172.31.3.4", "100.100.1.1:8083", "169.254.1.1", "127.0.0.1", "nas", "nas:8083", "NAS.local", "books.lan:8083/cwa", "books.fritz.box", "cwa.home.arpa", "[fd00::1]:8083", "[fe80::1]"))
            assertEquals(home, listOf("https://", "http://"), serverAddresses(home).map { it.substringBefore("://") + "://" })
        assertEquals(listOf("https://nas:8083/cwa", "http://nas:8083/cwa"), serverAddresses(" nas:8083/cwa/ ")); assertEquals(listOf("http://192.168.1.5:8083"), serverAddresses("http://192.168.1.5:8083/")); assertEquals(listOf("https://nas"), serverAddresses("https://nas"))
        for (typo in listOf("", "htps://nas", "http://", "a b")) assertEquals(typo, emptyList<String>(), serverAddresses(typo))
    }

    @Test fun `she's told when her password would be readable on the way`() {
        for (yes in listOf("http://ebook.example.com", " http://8.8.8.8:8083", "http://192.168.1.5:8083", "HTTP://nas")) assertTrue(yes, isUnprotected(yes))
        for (no in listOf("ebook.example.com", "https://ebook.example.com", "HTTPS://nas", "https://192.168.1.5:8083", "https://http.example.com", "nas", "192.168.1.5", "http", "http://", "http:/", "")) assertFalse(no, isUnprotected(no))
    }

    @Test fun `a server at home without https, with and without typing http`() = runBlocking {
        val typed = cwa.url.removePrefix("http://"); h.library.signIn(typed, "dev", "pw"); assertEquals(cwa.url, h.accounts.current()!!.server); assertEquals(SyncResult.OK, h.library.sync()); assertEquals(1, h.dao.books(h.key).size)
        val device = h.accounts.current()!!.deviceId; h.library.signIn(cwa.url, "dev", "pw"); assertEquals("the same account", device, h.accounts.current()!!.deviceId); assertEquals(1, h.dao.books(h.key).size)
        assertThrows(ServerException.Unauthorized::class.java) { runBlocking { h.library.signIn(typed, "dev", "wrong") } }; Unit
    }

    @Test fun `a server that has https is used with it, and no password goes there without`() = runBlocking {
        moves(secure); assertEquals(secure, CwaClient(defaultHttpClient()).entrance(cwa.url)); assertThrows(ServerException.Unreachable::class.java) { runBlocking { h.library.signIn(cwa.url, "dev", "pw") } }; assertEquals(emptyList<String>(), passwords.toList()); assertEquals(Session.SignedOut, h.accounts.session.first())
        cwa.override = { MockResponse(301, headersOf("Location", "https://localhost:9/books/opds?x=1#y")) }; assertEquals("below a path", "https://localhost:9/books", CwaClient(defaultHttpClient()).entrance(cwa.url))
        val www = FakeCwa(); moves(www.url); assertEquals("no https there either", cwa.url, CwaClient(defaultHttpClient()).entrance(cwa.url))
        www.override = { r -> if (r.headers["Authorization"] != null) passwords += r.target; MockResponse(301, headersOf("Location", "https://www.example.com" + r.target)) }
        assertEquals("one step further", "https://www.example.com", assertThrows(ServerException.Elsewhere::class.java) { runBlocking { h.library.signIn(cwa.url, "dev", "pw") } }.address); assertEquals(emptyList<String>(), passwords.toList()); www.server.close()
        moves(cwa.url); assertEquals("round and round", cwa.url, CwaClient(defaultHttpClient()).entrance(cwa.url))
    }

    @Test fun `it has https under another name, so no password goes anywhere`() = runBlocking {
        val flow = SignInFlow(h.library); val home = cwa.url.removePrefix("http://")
        for ((to, says) in listOf("https://books.example.com" to "https://books.example.com", "https://books.example.com:8443" to "https://books.example.com:8443", "https://me:pw@books.example.com/cwa" to "https://books.example.com/cwa", "https://opds" to "https://opds", "https://[fd00::1]:8443" to "https://[fd00::1]:8443")) for (typed in listOf(home, cwa.url)) {
            moves(to); flow.connect(typed, "dev", "pw"); assertEquals("That server wants to be reached at $says. Type that address instead.", flow.state.value.error); assertEquals(SignInStage.IDLE, flow.state.value.stage)
        }
        for ((page, says) in listOf("/cwa/login" to "/cwa", "/welcome" to "")) { cwa.override = { MockResponse(302, headersOf("Location", secure + page)) }; assertEquals(secure + says, assertThrows(ServerException.Elsewhere::class.java) { runBlocking { CwaClient(defaultHttpClient()).entrance(cwa.url) } }.address) }
        cwa.override = { r -> if (r.headers["Authorization"] != null) passwords += r.target; MockResponse(302, headersOf("Location", "$secure/login")) }; assertThrows(ServerException.Elsewhere::class.java) { runBlocking { h.library.signIn(home, "dev", "pw") } }
        assertEquals(emptyList<String>(), passwords.toList()); assertEquals(Session.SignedOut, h.accounts.session.first())
    }

    @Test fun `a hotel's login page is no reason to sign in again`() = runBlocking {
        h.library.signIn(cwa.url, "dev", "pw"); h.library.sync(); moves("https://wifi.hotel.example.com"); h.now += 61_000; assertEquals(SyncResult.FAILED, h.library.sync()); assertFalse((h.accounts.session.first() as Session.SignedIn).expired)
    }

    /** The old address sends everyone to a server with https, on another port and below a path. */
    @Test fun `it moves to https, and the library, places and unsent page stay`() = runBlocking {
        val mine = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build(); val ca = HandshakeCertificates.Builder().heldCertificate(mine).addTrustedCertificate(mine.certificate).build()
        val new = FakeCwa(tls = ca).apply { add(FakeCwa.Book(1, "First")) }; val s = Harness(cwa, defaultHttpClient().newBuilder().sslSocketFactory(ca.sslSocketFactory(), ca.trustManager).build())
        try {
            s.library.signIn(cwa.url, "dev", "pw"); s.library.sync(); s.runDownloads(); val before = s.accounts.current()!!
            s.progress.change(before, 1) { codes.noli.sniffreader.domain.ProgressRules.localSave(it, codes.noli.sniffreader.domain.Place("{}", 1, .5)) }
            moves(new.url); s.now += 61_000; assertEquals(SyncResult.SIGN_IN_AGAIN, s.library.sync()); passwords.clear(); s.library.signIn(cwa.url, "DEV", "pw"); assertEquals("signing in asks first", emptyList<String>(), passwords.toList())
            val now = s.accounts.current()!!; assertEquals(new.url, now.server); assertEquals(before.key, now.key); assertEquals(before.deviceId, now.deviceId); assertEquals(.5, s.dao.state(now.key, 1)!!.totalProgression, 0.0); assertTrue(s.files.epub(now, 1).exists())
            cwa.requests.clear(); s.now += 61_000; assertEquals(SyncResult.OK, s.library.sync()); assertEquals(PushResult.SENT, s.progress.push(now.key, 1)); assertEquals("her page is on the new one", 1, new.count("PUT")); assertEquals("nobody asks the old one", 0, cwa.requests.size)
            s.accounts.setExpired(before); assertFalse("a late answer from the old address", (s.accounts.session.first() as Session.SignedIn).expired); assertFalse(s.accounts.isCurrent(before)); assertTrue(s.accounts.isCurrent(now))
            // Later she signs in once more, with the new address or the old one.
            for (typed in listOf(new.url, cwa.url)) { s.library.signIn(typed, "dev", "pw"); assertEquals(typed, before.key, s.accounts.current()!!.key); assertEquals(cwa.url, s.accounts.current()!!.origin); assertEquals(.5, s.dao.state(before.key, 1)!!.totalProgression, 0.0) }
            // Another address that nobody sent us to is anotthe library.
            val other = FakeCwa().apply { add(FakeCwa.Book(9, "Else")) }; s.library.signIn(other.url, "dev", "pw"); assertTrue(s.accounts.current()!!.key != before.key); assertNull(s.accounts.current()!!.origin); assertNull(s.dao.book(before.key, 1)); other.server.close()
        } finally { s.close(); new.server.close() }
    }

    /** The app itself says "type that address instead". Doing so must not cost her anything. */
    @Test fun `she types the address the app named, and everything stays`() = runBlocking {
        val mine = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build(); val ca = HandshakeCertificates.Builder().heldCertificate(mine).addTrustedCertificate(mine.certificate).build()
        for ((last, then) in listOf("/login" to "says it again", "/login" to "has trouble", "/login" to "is gone", "/opds" to "")) {
            val old = FakeCwa().apply { add(FakeCwa.Book(1, "First")) }; val new = FakeCwa(tls = ca).apply { add(FakeCwa.Book(1, "First")) }; val s = Harness(old, defaultHttpClient().newBuilder().sslSocketFactory(ca.sslSocketFactory(), ca.trustManager).build())
            try {
                s.library.signIn(old.url, "dev", "pw"); s.library.sync(); val before = s.accounts.current()!!; s.progress.change(before, 1) { codes.noli.sniffreader.domain.ProgressRules.localSave(it, codes.noli.sniffreader.domain.Place("{}", 1, .5)) }
                var asked = 0; val flow = SignInFlow(s.library)
                if (last == "/login") {
                    old.override = { MockResponse(302, headersOf("Location", new.url + last)) }; flow.connect(old.url, "dev", "pw"); assertEquals("That server wants to be reached at ${new.url}. Type that address instead.", flow.state.value.error); when (then) { "has trouble" -> old.override = { MockResponse(502) }; "is gone" -> old.server.close() }; flow.connect(new.url, "dev", "pw")
                } else {
                    // It says where to go once, and has a bad moment right after.
                    old.override = { if (asked++ == 0) MockResponse(301, headersOf("Location", new.url + last)) else MockResponse(500) }; flow.connect(old.url, "dev", "pw"); assertEquals("asked once", 1, asked)
                }
                assertNull(flow.state.value.error); val now = s.accounts.current()!!; assertEquals(new.url, now.server); assertEquals(before.key, now.key); assertEquals(old.url, now.origin); assertEquals(.5, s.dao.state(now.key, 1)!!.totalProgression, 0.0)
            } finally { s.close(); old.server.close(); new.server.close() }
        }
    }

    @Test fun `it gets https at the same address, and it's still the same library`() = runBlocking {
        h.library.signIn(cwa.url, "dev", "pw"); assertEquals(h.accounts.current()!!.key, Account(secure, "dev", "pw", "").key)
    }

    @Test fun `a name that only sounds like home gets no password without https`() = runBlocking {
        for (home in listOf("http://127.0.0.1", "http://localhost", "http://10.1.2.3:80", "http://100.100.1.1", "http://[fd00::1]", "http://[fe80::1]")) assertTrue(home, leadsHome(home))
        for (not in listOf("http://8.8.8.8", "http://172.32.0.1", "http://100.128.0.1", "http://[2001:4860:4860::8888]", "http://no-such-name.invalid", "nonsense")) assertFalse(not, leadsHome(not))
        // Nobody answers with https, and the name leads nowhere at home: no second try.
        assertThrows(ServerException.Unreachable::class.java) { runBlocking { h.library.signIn("no-such-name.home.arpa", "dev", "pw") } }; assertEquals(0, cwa.requests.size)
    }

    @Test fun `nothing goes from https to http by itself`() = runBlocking { assertFalse(defaultHttpClient().followSslRedirects) }

    @Test fun `what the sign-in page says`() = runBlocking {
        val flow = SignInFlow(h.library); suspend fun says(server: String): String? { flow.connect(server, "dev", "pw"); return flow.state.value.error }
        assertTrue(says("no-such-server.example.invalid")!!.endsWith("If it has no https, put http:// in front.")); assertTrue("a name at home that leads elsewhere", says("no-such-name.home.arpa")!!.endsWith("If it has no https, put http:// in front.")); assertTrue(says("http://localhost:9")!!.endsWith("Wi-Fi is on.")); assertTrue(says("localhost:9")!!.endsWith("Wi-Fi is on.")); assertEquals("There's no Calibre-Web library at that address.", says("a b")); assertTrue("no lookup on the main thread", says("192.168.1.500")!!.startsWith("That server can't be reached."))
    }

    @Test fun `a page of a book gets nothing from the internet, and only pictures when she allows it`() {
        var allowed = false; var clock = 1_000L; val waits = ArrayList<Long>(); var answer: WebResourceResponse? = null; val fromBook = ArrayList<String>(); val view = WebView(ApplicationProvider.getApplicationContext())
        val guard = RenderGuard(object : WebViewClient() { override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? { fromBook += request.url.toString(); return answer } }, { url, wait -> if (allowed) url.byteInputStream().also { waits += wait } else null }, {}, { clock })
        fun ask(url: String, accept: String?, how: String = "GET", main: Boolean = false) = guard.shouldInterceptRequest(view, object : WebResourceRequest { override fun getUrl() = Uri.parse(url); override fun isForMainFrame() = main; override fun isRedirect() = false; override fun hasGesture() = false; override fun getMethod() = how; override fun getRequestHeaders() = if (accept == null) emptyMap() else mapOf("Accept" to accept) })
        val picture = "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8"; assertFalse(Settings().internetPictures)
        for (url in listOf("https://a.example.com/1.png", "http://a.example.com/1.png")) { val r = ask(url, picture)!!; assertEquals(404, r.statusCode); assertEquals(0, r.data.readBytes().size) }
        allowed = true; val got = ask("https://a.example.com/1.png", picture)!!; assertEquals("https://a.example.com/1.png", got.data.reader().readText()); assertEquals("image/jpeg", got.mimeType)
        for (svg in listOf("svg.latex?x", "X.SVG", "media/math/render/svg/0a1b2c")) assertEquals(svg, "image/svg+xml", ask("https://a.example.com/$svg", picture)!!.mimeType)
        for (bitmap in listOf("thumb/a/a9/Foo.svg/220px-Foo.svg.png", "a.JPG", "a")) assertEquals(bitmap, "image/jpeg", ask("https://a.example.com/$bitmap", picture)!!.mimeType); waits.clear()
        // Every picture of a chapter has the same three seconds.
        clock += 2_000; ask("https://a.example.com/2.png", picture); clock += 1_000; ask("https://a.example.com/3.png", picture); clock += 1_000; guard.onPageFinished(view, null); assertEquals("only now, and nobody waits for it", "image/jpeg", ask("https://a.example.com/lazy.png", picture)!!.mimeType); ask("https://readium_package/next.xhtml", "text/html", main = true); fromBook.clear(); ask("https://a.example.com/4.png", picture); assertEquals("without time left it only shows if it's here", listOf(1_000L, 0L, 3_000L, 3_000L), waits.toList())
        assertEquals("without https", 404, ask("http://a.example.com/1.png", picture)!!.statusCode)
        for (accept in listOf("*/*", "text/css,*/*;q=0.1", "text/html,application/xhtml+xml,image/webp", null)) assertEquals("$accept", 404, ask("https://a.example.com/x", accept)!!.statusCode)
        for (r in listOf(ask("https://a.example.com/1.png", picture, how = "POST"), ask("https://a.example.com/1.png", picture, main = true))) assertEquals(404, r!!.statusCode)
        assertEquals("the book is asked for its own only", emptyList<String>(), fromBook); for (url in listOf("https://readium_package/c.xhtml", "https://readium_assets/r.js", "data:image/gif;base64,R0")) ask(url, picture); assertEquals(3, fromBook.size)
        for (url in listOf("http://readium_package/c.xhtml", "https://readium_package:8443/c.xhtml", "https://readium_assets:81/1.png")) assertEquals("the book's name, but not the book: $url", 404, ask(url, picture)!!.statusCode); assertEquals(3, fromBook.size); assertEquals("nothing there", 404, ask("https://readium_package/no.png", picture)!!.statusCode); assertNull(ask("data:image/gif;base64,R0", picture))
        answer = WebResourceResponse("application/xhtml+xml", "utf-8", null); assertTrue("no way out for scripts", ask("https://readium_package/c.xhtml", "text/html")!!.responseHeaders["Content-Security-Policy"]!!.startsWith("connect-src 'self'"))
    }

    @Test fun `her choice is kept`() = runBlocking { h.settings.update { it.copy(internetPictures = true) }; assertTrue(h.settings.settings.first().internetPictures); h.settings.update { it.copy(internetPictures = false) }; assertFalse(h.settings.settings.first().internetPictures) }
}
