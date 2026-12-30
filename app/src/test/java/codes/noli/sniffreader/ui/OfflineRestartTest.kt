package codes.noli.sniffreader.ui

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.testing.WorkManagerTestInitHelper
import codes.noli.sniffreader.AppContainer
import codes.noli.sniffreader.data.Harness
import codes.noli.sniffreader.data.LibraryFiles
import codes.noli.sniffreader.data.PlainBox
import codes.noli.sniffreader.data.Settings
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.account.Session
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.data.pagehound.NativeCatalog
import codes.noli.sniffreader.data.pagehound.NativeMedia
import codes.noli.sniffreader.data.pagehound.NativePositions
import codes.noli.sniffreader.data.pagehound.NativeWaveforms
import codes.noli.sniffreader.data.pagehound.PagehoundClient
import codes.noli.sniffreader.data.pagehound.PagehoundStore
import codes.noli.sniffreader.domain.Choice
import codes.noli.sniffreader.domain.sharedLevels
import codes.noli.sniffreader.listen.Playing
import java.io.File
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The first run leaves its database, settings and files behind. Then the server is gone, and the real app starts on them. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w412dp-h824dp-port-notnight-320dpi")
class OfflineRestartTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val titles = listOf("Downloaded", "Only shown", "Never measured")

    private fun generation(i: Int) = NativeMedia.generation(listOf("$i".repeat(64)))
    /** The second one is streamed beside an ebook that's here. Without a connection Home only has what can be opened. */
    private val ebook = """{"id":"e1","kind":"epub","library":"one","title":"${titles[1]}","author":"Dev Writer","added":1800000000001,
        "generation":"${NativeMedia.generation(listOf("e".repeat(64)))}","pair":"r1","pairRevision":1,"follow":"ask","followRevision":0,
        "tracks":[{"path":"/v1/files/e1/1","bytes":100,"sha256":"${"e".repeat(64)}"}],
        "place":{"revision":0,"finished":false},"canDownload":true}"""
    private fun edition(i: Int) = """{"id":"r$i","kind":"audio","library":"one","title":"${titles[i]}","author":"Dev Writer","added":180000000000$i,
        "generation":"${generation(i)}","pair":${if (i == 1) "\"e1\"" else "null"},"pairRevision":${if (i == 1) 1 else 0},"follow":"ask","followRevision":0,"waveform":${if (i == 2) "null" else "\"/v1/waveforms/r$i\""},
        "tracks":[{"path":"/v1/files/r$i/1","seconds":500,"bytes":100,"sha256":"${"$i".repeat(64)}"}],"chapters":[],
        "place":{"revision":1,"seconds":200,"finished":false,"updated":1800000000000},"canDownload":true}"""

    /** Everything a run of the app writes, by the same classes, in the same places. */
    private fun firstRun() = runBlocking {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val tls = HandshakeCertificates.Builder().heldCertificate(certificate).addTrustedCertificate(certificate.certificate).build()
        val asked = CopyOnWriteArrayList<String>()
        val who = """"username":"dev","userId":"u1","instance":"fixture","generation":1,"download":true"""
        val server = MockWebServer().apply {
            useHttps(tls.sslSocketFactory())
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.target
                    asked += path
                    return MockResponse(200, body = when {
                        path == "/v1/info" -> """{"product":"Pagehound","version":1,"instance":"fixture","generation":1}"""
                        path == "/v1/session" -> """{$who,"preview":true,"accessToken":"preview"}"""
                        path == "/v1/activate" -> """{$who,"accessToken":"a","refreshToken":"r"}"""
                        path == "/v1/catalog" -> """{$who,"libraries":[{"id":"one","name":"Shelf"}],"cursor":null,"snapshot":"s","collections":[],"items":[$ebook,${titles.indices.joinToString { edition(it) }}]}"""
                        "/v1/waveforms/" in path -> """{"version":1,"generation":"${generation(path.last().digitToInt())}","count":1000,"levels":"${Base64.getEncoder().encodeToString(sharedLevels())}"}"""
                        else -> return MockResponse(404)
                    })
                }
            }
            start()
        }
        val scope = CoroutineScope(Dispatchers.IO + Job())
        val data = PreferenceDataStoreFactory.create(scope = scope) { File(context.filesDir, "datastore/account.preferences_pb") }
        val db = Room.databaseBuilder(context, SniffDb::class.java, "library.db").build()
        val files = LibraryFiles(File(context.filesDir, "library")) { Long.MAX_VALUE }
        val client = PagehoundClient(OkHttpClient.Builder().sslSocketFactory(tls.sslSocketFactory(), tls.trustManager).build(), data, PlainBox)
        val accounts = AccountStore(data, PlainBox, nativeOnly = true)
        val store = PagehoundStore(db, client)
        val other = Harness()
        val catalog = NativeCatalog(db, client, files, NativeMedia(db, client, accounts, files), NativePositions(db, client, store, accounts, other.queue)).also { it.store = store }
        val session = client.signIn(server.url("/").toString(), "dev", "fixture")
        client.activate(session)
        val account = accounts.current()!!
        val page = store.catalog(session)
        store.install(session, page) { catalog.project(account, session, it, page.collections) }
        val waves = NativeWaveforms(db, client, accounts, files)
        val entries = db.pagehound().entries(session.binding).associateBy { it.item }
        // The one she only looks at. The other is downloaded, and never on a screen.
        waves.load(NativeWaveforms.ref(entries.getValue("r1").audioId, entries.getValue("r1").confirmed)!!)
        for (id in listOf("r0", "r2")) db.audio().setChoice(account.key, entries.getValue(id).audioId, Choice.WANTED, DownloadState.READY)
        db.library().setChoice(account.key, entries.getValue("e1").bookId, Choice.WANTED, DownloadState.READY)
        assertEquals(listOf("/v1/waveforms/r1"), asked.filter { "waveforms" in it })
        waves.keep()
        assertEquals(setOf("/v1/waveforms/r0", "/v1/waveforms/r1"), asked.filter { "waveforms" in it }.toSet())
        other.close()
        db.close()
        scope.coroutineContext.job.let { it.cancel(); it.join() }
        server.close()
    }

    /** How high the bars are, where there's a waveform on the screen. An even line has only one height. */
    private fun heights(): List<Int> {
        val bars = SemanticsMatcher("a waveform") { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo).let { p -> p != null && p != ProgressBarRangeInfo.Indeterminate } }
        rule.waitForIdle()
        val box = rule.onNode(bars, useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        val b = rule.runOnUiThread {
            val view = rule.activity.window.decorView
            val all = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(all))
            Bitmap.createBitmap(all, box.left.toInt(), box.top.toInt(), box.width.toInt(), box.height.toInt())
        }
        return (0 until 96).map { i ->
            val x = ((i + .5f) * b.width / 96).toInt()
            (0 until b.height).count { y -> b.getPixel(x, y) and 0xFF < 200 }
        }
    }

    @Test fun homeAndThePlayerKeepTheirWaveformsWithoutAConnection() {
        firstRun()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        shadowOf(context.getSystemService(ConnectivityManager::class.java)).setDefaultNetworkActive(false)
        shadowOf(context.getSystemService(ConnectivityManager::class.java)).clearAllNetworks()
        shadowOf(context.getSystemService(ConnectivityManager::class.java)).setActiveNetworkInfo(null)
        val app = AppContainer(context)
        val start = runBlocking { withTimeout(20_000) {
            app.initialized.await()
            assertEquals(false, app.online.first())
            val library = app.library.library.first { it.books?.size == 3 }
            MainState(app.accounts.session.first() as Session.SignedIn, library, Settings(), 2, online = false, hosted = app.pagehound.current())
        } }
        val books = start.library.books!!.associateBy { it.title }
        var state by mutableStateOf(start)
        var audio by mutableStateOf(AudioState())
        rule.setContent { SrTheme { key(state) { MainScreen(state, SignInState(), "1", true, MainActions(), audio = audio, app = app) } } }
        for (title in titles) {
            val book = books.getValue(title)
            assertEquals(title != "Only shown", book.audio!!.here)
            val even = title == "Never measured"
            val playing = Playing(book.audio!!.itemId, book.bookId, title, book.authors, emptyList(), null, emptyList(), 500.0, at = 200.0)
            fun shown(where: String, next: AudioState): List<Int> {
                // The book she was in last is the one on Home.
                rule.runOnIdle { audio = next; state = start.copy(library = start.library.copy(books = listOf(book)), now = state.now + 1) }
                rule.waitUntil("$title: $where", 10_000) { runCatching { (heights().distinct().size > 5) != even }.getOrDefault(false) }
                return heights()
            }
            // Whichever comes first has to read it from the disk.
            val order = listOf("home" to AudioState(), "player" to AudioState(playing, open = book.bookId))
            val (home, player) = (if (title == "Only shown") order.reversed() else order).associate { (where, next) -> where to shown(where, next) }
                .let { it.getValue("home") to it.getValue("player") }
            // The same shape on both, except where the playhead stands. The card is 44 dp high and the player 48 on a phone.
            for (i in 0 until 96) if (i !in 37..39) assertEquals("$title, bar $i", home[i] / 88.0, player[i] / 96.0, .05)
        }
        app.scope.cancel()
        app.db.close()
    }
}
