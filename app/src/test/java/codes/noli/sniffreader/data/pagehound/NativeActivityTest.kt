package codes.noli.sniffreader.data.pagehound

import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.Harness
import codes.noli.sniffreader.data.PlainBox
import codes.noli.sniffreader.data.SyncResult
import codes.noli.sniffreader.domain.WaveformRetry
import codes.noli.sniffreader.domain.WaveformStatus
import codes.noli.sniffreader.domain.WaveformWork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Real session, TLS and Room. A tick is a twentieth of a second instead of ten. */
@RunWith(AndroidJUnit4::class)
class NativeActivityTest {
    private val h = Harness()
    private val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val tls = HandshakeCertificates.Builder().heldCertificate(certificate).addTrustedCertificate(certificate.certificate).build()
    private val http = OkHttpClient.Builder().sslSocketFactory(tls.sslSocketFactory(), tls.trustManager).build()
    private val client = PagehoundClient(http, h.accountData, PlainBox)
    private val dao = h.db.pagehound()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val online = MutableStateFlow(true)
    private val asked = AtomicInteger()
    private val sent = CopyOnWriteArrayList<String>()
    private val syncs = AtomicInteger()
    @Volatile private var reply: () -> MockResponse = { ok(1, 3, 2, "b") }
    @Volatile private var rights = """"analyze":true,"nativeManage":true"""
    @Volatile private var manage: () -> Unit = {}
    @Volatile private var synced: Long? = null
    @Volatile private var sync: suspend () -> SyncResult = { SyncResult.OK }
    private lateinit var session: PagehoundSession
    private lateinit var activity: NativeActivity
    private val tick = 50L

    private fun ok(ready: Int, total: Int, waiting: Int, current: String? = null, more: String = "") = MockResponse(200, body =
        """{"jobs":[],"waveforms":{"ready":$ready,"total":$total,"waiting":$waiting,"current":${current?.let { "\"$it\"" }},"secondsLeft":60,"resting":false,
            "failed":[],"retrying":[],"unavailable":[]$more}}""")

    @Before fun start() = runBlocking {
        server.useHttps(tls.sslSocketFactory())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.target) {
                "/v1/info" -> MockResponse(200, body = """{"product":"Pagehound","version":1,"instance":"fixture","generation":1}""")
                "/v1/session" -> MockResponse(200, body = """{"username":"dev","userId":"u1","instance":"fixture","generation":1,"preview":true,"accessToken":"preview",$rights}""")
                "/v1/activate" -> MockResponse(200, body = """{"username":"dev","userId":"u1","instance":"fixture","generation":1,"accessToken":"a","refreshToken":"r",$rights}""")
                "/v1/activity" -> { asked.incrementAndGet(); reply() }
                "/v1/manage" -> { sent += request.body!!.utf8(); manage(); if (sent.size == 1) MockResponse(200, body = """{"changed":true}""") else MockResponse(503) }
                else -> MockResponse(204)
            }
        }
        server.start()
        login()
        shelf("a" to true, "b" to false, "c" to false)
        activity = NativeActivity(h.db, client, scope, online, { synced }, { syncs.incrementAndGet(); sync() }, tick = tick)
    }
    @After fun stop() { scope.cancel(); server.close(); h.close() }

    private suspend fun login() {
        session = client.signIn(server.url("/").toString(), "dev", "fixture")
        client.activate(session)
    }
    private suspend fun shelf(vararg recordings: Pair<String, Boolean>, version: Char = 'a') = dao.putEntries(recordings.map { (id, measured) ->
        PagehoundEntry(session.binding, id, -PAGEHOUND_IDS - id[0].code, buildJsonObject {
            put("id", id); put("kind", "audio"); put("generation", version.toString().repeat(64))
            if (measured) put("waveform", "/v1/waveforms/$id")
        }.toString())
    })
    private fun known() = activity.retry.value?.copy(attempt = 0)
    private fun hold(recording: String? = null) = scope.launch { activity.watch(recording) }
    private suspend fun until(what: String, done: () -> Boolean) = try { withTimeout(10_000) { while (!done()) delay(5) } }
        catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("$what: ${asked.get()} asked, ${syncs.get()} syncs, ${activity.status.value}") }
    /** Long enough for several more requests, if there were any. */
    private suspend fun quiet(count: AtomicInteger) { delay(3 * tick); val n = count.get(); delay(8 * tick); assertEquals(n, count.get()) }

    @Test fun `it reads exactly what the server says`() {
        fun read(more: String) = runCatching { NativeActivity.status(jsonObject("""{"waveforms":{"ready":13,"total":47,"waiting":33,$more}}""")) }
        assertEquals(WaveformStatus(13, 47, 33, "a", 1140, true, mapOf("b" to 1798740000000), listOf("c"), setOf("d")),
            read(""""current":"a","secondsLeft":1140,"resting":true,"failed":[{"item":"b","retryAt":1798740000000}],"retrying":["c"],"unavailable":["d"]""").getOrThrow())
        assertEquals(WaveformStatus(13, 47, 33), read(""""current":null,"secondsLeft":null,"resting":false,"failed":[],"retrying":[],"unavailable":[]""").getOrThrow())
        assertNull(NativeActivity.status(jsonObject("""{"jobs":[]}""")))
        assertTrue(read(""""failed":[{"item":"b"}],"retrying":[],"unavailable":[]""").isFailure)
        assertTrue(read(""""failed":[],"retrying":[4],"unavailable":[]""").isFailure)
    }

    @Test fun `it asks only while a screen looks and once for all of them`() = runBlocking {
        quiet(asked)
        assertEquals(0, asked.get())
        val one = hold(); val two = hold("b")
        until("polling") { asked.get() >= 4 }
        val before = asked.get(); val began = System.nanoTime()
        until("more") { asked.get() >= before + 5 }
        assertTrue("two screens, one request", System.nanoTime() - began > 4 * tick * 1_000_000)
        one.cancelAndJoin(); two.cancelAndJoin()
        quiet(asked)
        // What's known stays for the next screen.
        assertEquals("b", activity.status.value?.current)
    }

    @Test fun `nothing left or only resting ends it until somebody asks again`() = runBlocking {
        for (settled in listOf({ ok(1, 3, 0) }, { ok(1, 3, 2, more = ""","resting":true""") })) {
            reply = settled
            val n = asked.get()
            val screen = hold()
            until("first") { asked.get() > n }
            quiet(asked)
            val again = asked.get()
            val another = hold()
            until("a new screen") { asked.get() > again }
            quiet(asked)
            val shelved = asked.get()
            shelf("a" to true, "b" to false, version = if (again % 2 == 0) 'c' else 'd')
            until("another shelf") { asked.get() > shelved }
            screen.cancelAndJoin(); another.cancelAndJoin()
        }
        // The one being drawn still counts while the rest waits for its hours.
        reply = { ok(1, 3, 2, "b") }
        val screen = hold()
        val n = asked.get()
        until("drawing") { asked.get() > n + 3 }
        screen.cancelAndJoin()
    }

    @Test fun `an older server is asked once for each screen`() = runBlocking {
        for (old in listOf({ MockResponse(404) }, { MockResponse(200, body = """{"jobs":[]}""") }, { MockResponse(200, body = """{"waveforms":{"ready":"x"}}""") })) {
            reply = old
            val n = asked.get()
            val screen = hold()
            until("asked") { asked.get() > n }
            quiet(asked)
            assertNull(activity.status.value)
            screen.cancelAndJoin()
        }
    }

    @Test fun `a lost reply keeps what is known and offline or signed out does not`() = runBlocking {
        val screen = hold()
        until("known") { activity.status.value != null }
        reply = { MockResponse(503) }
        val n = asked.get()
        until("retries") { asked.get() > n + 2 }
        assertEquals("b", activity.status.value?.current)
        online.value = false
        until("offline") { activity.status.value == null }
        quiet(asked)
        reply = { ok(1, 3, 2, "b") }
        online.value = true
        until("back") { activity.status.value != null }
        client.signOut(session)
        until("signed out") { activity.status.value == null }
        quiet(asked)
        screen.cancelAndJoin()
    }

    @Test fun `one that finished before anyone looked is fetched at once and only once`() = runBlocking {
        reply = { ok(3, 3, 0) }
        synced = System.currentTimeMillis()
        val screen = hold("b")
        until("sync") { syncs.get() == 1 }
        // The shelf didn't change, so there's no use in asking for the same again.
        quiet(syncs)
        // The same number, but another version of a recording.
        shelf("a" to true, "b" to false, "c" to false, version = 'e')
        until("replacement") { syncs.get() == 2 }
        sync = { shelf("a" to true, "b" to true, "c" to true, version = 'f'); SyncResult.OK }
        shelf("a" to true, "b" to false, "c" to false, version = 'f')
        until("arrives") { syncs.get() == 3 }
        quiet(syncs)
        screen.cancelAndJoin()
    }

    @Test fun `the book that is open does not wait for the minute, another one does`() = runBlocking {
        val open = hold("b")
        until("drawing") { activity.status.value?.current == "b" }
        quiet(syncs)
        assertEquals(0, syncs.get())
        synced = System.currentTimeMillis() + 60_000
        sync = { shelf("a" to true, "b" to true, "c" to false); SyncResult.OK }
        reply = { ok(2, 4, 2, "d") }
        until("its own") { syncs.get() == 1 }
        quiet(syncs)
        reply = { ok(3, 4, 1, "x") }
        until("news") { activity.status.value?.ready == 3 }
        quiet(syncs)
        assertEquals(1, syncs.get())
        synced = 0
        until("a minute later") { syncs.get() == 2 }
        open.cancelAndJoin()
    }

    @Test fun `it can finish without the count going up, but not by failing`() = runBlocking {
        val open = hold("b")
        until("drawing") { activity.status.value?.current == "b" }
        reply = { MockResponse(200, body = """{"waveforms":{"ready":1,"total":3,"waiting":1,"failed":[{"item":"b","retryAt":5}],"retrying":[],"unavailable":[]}}""") }
        until("failed") { activity.status.value?.failed?.isNotEmpty() == true }
        quiet(syncs)
        assertEquals(0, syncs.get())
        reply = { ok(1, 3, 1) }
        until("left") { syncs.get() == 1 }
        open.cancelAndJoin()
    }

    @Test fun `a sync that fails backs off and never asks a resting server`() = runBlocking {
        sync = { SyncResult.OFFLINE }
        reply = { ok(3, 3, 2, more = ""","resting":true""") }
        val screen = hold()
        until("first") { syncs.get() >= 1 }
        val n = asked.get(); val began = System.nanoTime()
        until("again") { syncs.get() >= 4 }
        assertTrue(System.nanoTime() - began > 5 * tick * 1_000_000)
        assertEquals(n, asked.get())
        sync = { SyncResult.SIGN_IN_AGAIN }
        delay(8 * tick)
        quiet(syncs)
        screen.cancelAndJoin()
    }

    @Test fun `a sync goes on after the screen that needed it is gone`() = runBlocking {
        val go = kotlinx.coroutines.CompletableDeferred<Unit>()
        val finished = AtomicInteger()
        sync = { go.await(); finished.incrementAndGet(); SyncResult.OK }
        reply = { ok(3, 3, 0) }
        val screen = hold("b")
        until("sync") { syncs.get() == 1 }
        screen.cancelAndJoin()
        go.complete(Unit)
        until("finished") { finished.get() == 1 }
    }

    @Test fun `one that is too long is asked about once until it is replaced`() = runBlocking {
        reply = { MockResponse(200, body = """{"waveforms":{"ready":1,"total":2,"waiting":1,"failed":[],"retrying":[],"unavailable":["b"]}}""") }
        val screen = hold("b")
        until("known") { activity.status.value != null }
        quiet(asked)
        reply = { ok(1, 3, 2, "b") }
        shelf("a" to true, "b" to false, "c" to false, version = 'e')
        until("shorter") { activity.status.value?.current == "b" }
        screen.cancelAndJoin()
    }

    @Test fun `it is not sent twice however often the screen is opened before there is an answer`() = runBlocking {
        val go = java.util.concurrent.CountDownLatch(1)
        sent += "an earlier one, so that this one is lost"
        val screen = hold()
        until("known") { activity.status.value != null }
        // A request that's already on its way says nothing about what comes after it.
        reply = { go.await(10, java.util.concurrent.TimeUnit.SECONDS); ok(1, 3, 2, "b") }
        val n = asked.get()
        until("on its way") { asked.get() > n }
        activity.tryAgain("b")
        until("lost") { activity.retry.value?.lost == true }
        screen.cancelAndJoin()
        val again = hold()
        for (i in 1..3) { activity.tryAgain("b"); activity.tryAgain(WaveformWork.ALL); delay(tick) }
        assertEquals(WaveformRetry("b", busy = true, lost = true), known())
        assertEquals(2, sent.size)
        go.countDown()
        until("answered") { activity.retry.value?.busy == false }
        activity.tryAgain("b")
        until("sent") { sent.size == 3 }
        // Nobody waits for the answer of a login that's gone.
        client.signOut(session)
        until("signed out") { activity.retry.value == null }
        again.cancelAndJoin()
    }

    @Test fun `a late answer to the last login leaves the next one's retry alone`() = runBlocking {
        val first = java.util.concurrent.CountDownLatch(1); val second = java.util.concurrent.CountDownLatch(1)
        manage = { (if (sent.size == 1) first else second).await(10, java.util.concurrent.TimeUnit.SECONDS) }
        val screen = hold()
        activity.tryAgain("b")
        until("first") { sent.size == 1 }
        client.signOut(session)
        until("signed out") { activity.retry.value == null }
        login()
        until("another login") { activity.status.value != null }
        activity.tryAgain("c")
        until("second") { sent.size == 2 }
        val mine = activity.retry.value
        first.countDown()
        delay(8 * tick)
        assertEquals(mine, activity.retry.value)
        assertEquals(WaveformRetry("c"), known())
        second.countDown()
        until("its own answer") { known() == WaveformRetry("c", busy = false, lost = true) }
        screen.cancelAndJoin()
    }

    @Test fun `trying again names one book or none and says if it did not arrive`() = runBlocking {
        reply = { ok(1, 3, 0) }
        val screen = hold()
        until("first") { asked.get() > 0 }
        quiet(asked)
        val n = asked.get()
        activity.tryAgain("b")
        until("asks at once") { asked.get() > n }
        until("done") { known() == WaveformRetry("b", busy = false) }
        activity.tryAgain(WaveformWork.ALL)
        until("lost") { known() == WaveformRetry("", busy = false, lost = true) }
        assertEquals(listOf("""{"area":"activity","action":"retry-waveforms","values":{"item":"b"}}""", """{"area":"activity","action":"retry-waveforms"}"""), sent)
        screen.cancelAndJoin()
        for (less in listOf(""""analyze":true""", """"nativeManage":true""")) {
            rights = less
            login()
            assertFalse(client.current()!!.canRetryWaveforms)
            until("another login") { activity.retry.value == null }
            activity.tryAgain("b")
            until("refused") { activity.retry.value == null }
        }
        assertEquals(2, sent.size)
    }
}
