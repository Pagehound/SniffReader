package codes.noli.sniffreader.data.pagehound

import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.Harness
import codes.noli.sniffreader.data.PlainBox
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.ListeningStateEntity
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.Sound
import codes.noli.sniffreader.domain.sharedLevels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real session, Room and disk with a made-up recording. */
@RunWith(AndroidJUnit4::class)
class NativeWaveformsTest {
    private val h = Harness()
    private val accounts = AccountStore(h.accountData, PlainBox, nativeOnly = true)
    private val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val tls = HandshakeCertificates.Builder().heldCertificate(certificate).addTrustedCertificate(certificate.certificate).build()
    private val http = OkHttpClient.Builder().sslSocketFactory(tls.sslSocketFactory(), tls.trustManager).build()
    private val client = PagehoundClient(http, h.accountData, PlainBox)
    private val dao = h.db.pagehound()
    private val server = MockWebServer()
    private val asked = CopyOnWriteArrayList<String>()
    @Volatile private var reply: (String) -> MockResponse = { MockResponse(404) }
    private lateinit var account: Account
    private lateinit var session: PagehoundSession
    private lateinit var waves: NativeWaveforms

    private val first = "a".repeat(64)
    private val second = "b".repeat(64)
    private val sound = -PAGEHOUND_IDS - 2
    private val other = -PAGEHOUND_IDS - 3

    @Before fun start() = runBlocking {
        server.useHttps(tls.sslSocketFactory())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (val path = request.target) {
                "/v1/info" -> MockResponse(200, body = """{"product":"Pagehound","version":1,"instance":"fixture","generation":1}""")
                "/v1/session" -> MockResponse(200, body = """{"username":"dev","userId":"u1","instance":"fixture","generation":1,"preview":true,"accessToken":"preview"}""")
                "/v1/activate" -> MockResponse(200, body = """{"username":"dev","userId":"u1","instance":"fixture","generation":1,"accessToken":"synthetic","refreshToken":"refresh"}""")
                "/v1/logout" -> MockResponse(204)
                else -> { asked += path; reply(path) }
            }
        }
        server.start()
        // No download permission: a waveform doesn't need it.
        session = client.signIn(server.url("/").toString(), "dev", "fixture")
        client.activate(session)
        account = accounts.current()!!
        waves = restarted()
        dao.putEntries(listOf(entry(sound), entry(other)))
        recording(sound, DownloadState.READY)
        recording(other, DownloadState.ABSENT)
        reply = { ok(json(if (it.endsWith("$other")) second else first)) }
    }

    @After fun stop() { server.close(); h.close() }

    private fun restarted() = NativeWaveforms(h.db, client, accounts, h.files)
    private fun entry(id: Long, generation: String = if (id == sound) first else second, path: String? = "/v1/waveforms/item$id") =
        PagehoundEntry(session.binding, "item$id", id, buildJsonObject {
            put("id", "item$id"); put("kind", "audio"); put("generation", generation)
            if (path == null) put("waveform", JsonNull) else put("waveform", path)
        }.toString())
    /** Shown with an ebook, whose id must never be mistaken for the recording's. */
    private suspend fun recording(id: Long, state: DownloadState) = h.audio.insert(RecordingEntity(account.key, "ph:$id", PAGEHOUND_IDS + 1,
        "Tide", "Ann", "Reader", null, "", null, null, null, 500.0, "", "", 1, 1, 1, audio = state))
    private fun json(generation: String, levels: ByteArray = sharedLevels(), change: (Map<String, Any?>) -> Map<String, Any?> = { it }) =
        change(mapOf("version" to 1, "item" to "x", "generation" to generation, "seconds" to 500.0, "bucketMs" to 500, "floorDb" to -60.0,
            "count" to levels.size, "levels" to Base64.getEncoder().encodeToString(levels)))
            .entries.joinToString(",", "{", "}") { (k, v) -> "\"$k\":" + if (v is String) "\"$v\"" else "$v" }
    private fun ok(body: String) = MockResponse(200, body = body)
    private suspend fun ref(id: Long = sound, online: Boolean = true) = NativeWaveforms.ref("ph:$id", dao.byBook(session.binding, id)!!.confirmed, online)!!
    private fun file(id: Long = sound, generation: String = first) = h.files.waveform(account, id, generation)
    private fun left() = File(file().parent!!).list().orEmpty().toList()

    @Test fun `one request is enough for this and every later start, also offline`() = runBlocking {
        waves.load(ref())
        val shape = waves.shapes.value.getValue("ph:$sound")
        assertEquals(Sound.bars(sharedLevels()), shape.bars)
        waves.load(ref())
        val later = restarted()
        later.load(ref(online = false))
        assertEquals(shape, later.shapes.value["ph:$sound"])
        assertEquals(listOf("/v1/waveforms/item$sound"), asked)
        assertEquals(listOf(file().name), left())
        // Offline without a copy there's nothing to show, and nothing is asked.
        later.load(ref(other, online = false))
        assertNull(later.shapes.value["ph:$other"])
        assertEquals(1, asked.size)
    }

    @Test fun `an expired login shows what is here and fetches the rest after signing in again`() = runBlocking {
        waves.load(ref())
        server.dispatcher.let { before ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = if (request.target == "/v1/refresh" || "waveforms" in request.target) MockResponse(401) else before.dispatch(request)
            }
            waves.load(ref(other))
            assertTrue(client.current()!!.expired)
            val later = restarted()
            later.load(ref())
            assertNotNull(later.shapes.value["ph:$sound"])
            server.dispatcher = before
            client.activate(client.signIn(server.url("/").toString(), "dev", "fixture"))
            later.load(ref(other))
            assertNotNull(later.shapes.value["ph:$other"])
        }
    }

    @Test fun `only an exact reply is drawn or kept`() = runBlocking {
        val good = json(first)
        val levels = Base64.getEncoder().encodeToString(sharedLevels())
        val bad = listOf(
            json(second), json(first) { it + ("version" to 2) }, json(first) { it + ("version" to "1") }, json(first) { it + ("count" to 999) },
            json(first, ByteArray(0)), json(first) { it + ("levels" to levels.trimEnd('=')) }, json(first) { it + ("levels" to "*" + levels.drop(1)) },
            json(first) { it - "levels" }, json(first) { it - "count" }, "[]", "not json",
        )
        assertTrue(levels.endsWith("="))
        for (body in bad) {
            reply = { ok(body) }
            waves.load(ref())
            assertTrue(body.take(80), waves.shapes.value.isEmpty() && left().isEmpty())
        }
        for (code in listOf(404, 403, 500, 302)) {
            reply = { MockResponse(code) }
            waves.load(ref())
            assertTrue(waves.shapes.value.isEmpty() && left().isEmpty())
        }
        // A damaged copy is replaced, and offline it's only dropped.
        file().writeText(good.dropLast(9))
        waves.load(ref(online = false))
        assertTrue(waves.shapes.value.isEmpty() && left().isEmpty())
        file().writeText(good.dropLast(9))
        reply = { ok(good) }
        waves.load(ref())
        assertNotNull(waves.shapes.value["ph:$sound"])
        assertTrue(file().length() > 1000)
    }

    @Test fun `an older server or a strange path asks for nothing`() = runBlocking {
        for (value in listOf("""{}""", """{"waveform":null}""", """{"waveform":{}}""", """{"waveform":""}""")) {
            assertNull(NativeWaveforms.ref("ph:$sound", JsonObject(jsonObject(value) + entry(sound).json.filterKeys { it == "generation" })))
        }
        for (path in listOf("https://example.org/v1/waveforms/1", "/web/1", "/v1/../private")) {
            dao.putEntries(listOf(entry(sound, path = path)))
            waves.load(ref())
        }
        assertTrue(asked.isEmpty() && waves.shapes.value.isEmpty())
    }

    @Test fun `a new version replaces the old copy`() = runBlocking {
        waves.load(ref())
        dao.putEntries(listOf(entry(sound, second)))
        reply = { ok(json(second)) }
        waves.load(ref())
        assertEquals(second, waves.shapes.value["ph:$sound"]?.generation)
        assertEquals(listOf(file(generation = second).name), left())
        waves.remove(account, sound)
        assertTrue(left().isEmpty() && waves.shapes.value.isEmpty())
    }

    /** What happens while the server is still answering. */
    private fun during(change: suspend () -> Unit) = runBlocking {
        val began = CountDownLatch(1)
        val go = CountDownLatch(1)
        reply = { began.countDown(); go.await(20, TimeUnit.SECONDS); ok(json(first)) }
        val loading = async(Dispatchers.IO) { waves.load(ref()) }
        withContext(Dispatchers.IO) { assertTrue(began.await(20, TimeUnit.SECONDS)) }
        change()
        go.countDown()
        loading.await()
        assertTrue(left().isEmpty() && waves.shapes.value.isEmpty())
    }
    @Test fun `a replaced recording leaves nothing behind`() = during { dao.putEntries(listOf(entry(sound, second))) }
    @Test fun `a withdrawn recording leaves nothing behind`() = during { dao.retire(session.binding) }
    @Test fun `signing out leaves nothing behind`() = during { client.signOut(session) }
    @Test fun `a sign-out that has only begun leaves nothing behind`() = during { dao.putJournal(PagehoundJournal(session.binding, "removing", "")) }

    @Test fun `downloads take theirs along even after it was shown without room`() = runBlocking {
        h.freeBytes = 0
        waves.keep()
        assertTrue(asked.isEmpty())
        waves.load(ref())
        assertNotNull(waves.shapes.value["ph:$sound"])
        assertTrue(left().isEmpty())
        h.freeBytes = Long.MAX_VALUE
        waves.keep()
        waves.keep()
        assertEquals(List(2) { "/v1/waveforms/item$sound" }, asked)
        val later = restarted()
        later.load(ref(online = false))
        assertNotNull(later.shapes.value["ph:$sound"])
    }

    @Test fun `a book in progress takes its own along too but one she only finished or never began does not`() = runBlocking {
        h.audio.changeAudio(account.key, "ph:$sound", DownloadState.READY, DownloadState.ABSENT)
        for ((status, count) in listOf(ReadStatus.NOT_STARTED to 0, ReadStatus.FINISHED to 0, ReadStatus.READING to 1)) {
            h.audio.upsertState(ListeningStateEntity(account.key, "ph:$other", 30.0, status))
            waves.keep()
            assertEquals(count, asked.size)
        }
        assertTrue(file(other, second).isFile)
        val later = restarted()
        later.load(ref(other, online = false))
        assertNotNull(later.shapes.value["ph:$other"])
    }

    @Test fun `a background copy fills in what a visible request missed`() = runBlocking {
        reply = { MockResponse(503) }
        waves.load(ref())
        assertTrue(waves.shapes.value.isEmpty())
        reply = { ok(json(first)) }
        waves.keep()
        assertNotNull(waves.shapes.value["ph:$sound"])
    }

    @Test fun `a book on the screen is not fetched twice`() = runBlocking {
        val began = CountDownLatch(1)
        val go = CountDownLatch(1)
        reply = { began.countDown(); go.await(20, TimeUnit.SECONDS); ok(json(first)) }
        val visible = async(Dispatchers.IO) { waves.load(ref()) }
        withContext(Dispatchers.IO) { assertTrue(began.await(20, TimeUnit.SECONDS)) }
        val pass = async(Dispatchers.IO) { waves.keep() }
        kotlinx.coroutines.delay(300)
        go.countDown()
        visible.await(); pass.await()
        assertEquals(1, asked.size)
    }

    @Test fun `the screen's thread neither waits nor reads`() {
        val screen = java.util.concurrent.Executors.newSingleThreadExecutor()
        val used = CopyOnWriteArrayList<Thread>()
        h.whenAskedForRoom = { used += Thread.currentThread(); Long.MAX_VALUE }
        try {
            val own = screen.submit<Thread> { Thread.currentThread() }.get()
            runBlocking(screen.asCoroutineDispatcher()) { waves.load(ref()) }
            assertTrue(used.isNotEmpty() && own !in used)
        } finally { screen.shutdown() }
    }

    @Test fun `a refusal is not repeated and an outage ends the pass`() = runBlocking {
        h.audio.changeAudio(account.key, "ph:$other", DownloadState.ABSENT, DownloadState.READY)
        reply = { MockResponse(404) }
        waves.keep()
        assertEquals(2, asked.size)
        waves.keep()
        assertEquals(2, asked.size)
        dao.putEntries(listOf(entry(sound, second), entry(other, first)))
        reply = { MockResponse(503) }
        waves.keep()
        assertEquals(3, asked.size)
    }

    @Test fun `a download that ends during a pass is not missed`() = runBlocking {
        val began = CountDownLatch(1)
        val go = CountDownLatch(1)
        reply = { if (it.endsWith("$sound")) { began.countDown(); go.await(20, TimeUnit.SECONDS) }; ok(json(if (it.endsWith("$sound")) first else second)) }
        val pass = async(Dispatchers.IO) { waves.keep() }
        withContext(Dispatchers.IO) { assertTrue(began.await(20, TimeUnit.SECONDS)) }
        h.audio.changeAudio(account.key, "ph:$other", DownloadState.ABSENT, DownloadState.READY)
        val next = async(Dispatchers.IO) { waves.keep() }
        go.countDown()
        pass.await(); next.await()
        assertTrue(file(other, second).isFile)
        assertEquals(2, asked.size)
    }
}
