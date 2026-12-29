package codes.noli.sniffreader.data

import androidx.datastore.preferences.core.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.ServerListening
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Where she is in a recording, against a server that behaves like Audiobookshelf 2.39.0. */
@RunWith(AndroidJUnit4::class)
class ListeningSyncTest {
    private val cwa = FakeCwa().apply { add(FakeCwa.Book(1, "First")) }
    private val h = Harness(cwa)
    private val abs = h.abs.apply { add(FakeAbs.Item("one", "First"), FakeAbs.Item("solo", "Alone")) }
    private var revision = 0L

    @Before fun ready() = runBlocking { h.signInAndSync(); h.runDownloads(); h.addAudiobooks(); Unit }
    @After fun close() = h.close()

    private suspend fun start(id: String) { revision = h.begin(id) }
    private suspend fun hear(id: String, at: Double): Boolean = h.listening.heard(id, at, revision)?.also { revision = it.localRevision } != null
    private suspend fun push(id: String) = h.listening.push(h.key, id)
    private suspend fun book(id: Long = 1) = h.library.library.first { it.books != null }.books!!.first { it.bookId == id }
    private suspend fun alone() = h.library.library.first { it.books != null }.books!!.first { it.title == "Alone" }

    @Test fun `what she hears here arrives there`() = runBlocking {
        start("one"); assertTrue(hear("one", 120.0))
        assertEquals(PushResult.SENT, push("one")); assertEquals(120.0, abs.place("one")!!.seconds, 0.0); assertFalse(h.heard("one").dirty)
        assertEquals(1000.0, abs.patches.last().getDouble("duration"), 0.0); assertEquals(.12, abs.patches.last().getDouble("progress"), 1e-9)
        assertEquals(PushResult.NOTHING_TO_SEND, push("one")); assertEquals(1, abs.patches.size)
        assertEquals(ReadStatus.READING, book().status); assertEquals(.12, book().progress, 1e-9)
    }

    @Test fun `what she hears on her phone arrives here with the next sync`() = runBlocking {
        abs.elsewhere("one", 400.0); h.recordings.sync()
        assertEquals(400.0, h.heard("one").seconds!!, 0.0)
        abs.elsewhere("one", 450.0); h.recordings.sync(); assertEquals(450.0, h.heard("one").seconds!!, 0.0)
    }

    @Test fun `both have gone on, so she's asked, and either answer works`() = runBlocking {
        start("one"); hear("one", 100.0); push("one")
        hear("one", 200.0); abs.elsewhere("one", 600.0)
        assertEquals(PushResult.NOTHING_TO_SEND, push("one")); assertEquals(600.0, abs.place("one")!!.seconds, 0.0)
        val shown = h.heard("one").conflict!!; assertEquals(600.0, shown.seconds, 0.0)
        assertNull(h.listening.answer("one", ServerListening(1.0, false), true)) // Not the one she was shown.
        assertEquals(200.0, h.listening.answer("one", shown, there = false)!!.seconds!!, 0.0)
        assertEquals(PushResult.SENT, push("one")); assertEquals(200.0, abs.place("one")!!.seconds, 0.0)
        abs.elsewhere("one", 700.0); revision = h.heard("one").localRevision; hear("one", 210.0); push("one")
        assertEquals(700.0, h.listening.answer("one", h.heard("one").conflict!!, there = true)!!.seconds!!, 0.0)
        assertEquals(PushResult.NOTHING_TO_SEND, push("one")); assertFalse(hear("one", 220.0)) // The player is where it was before.
    }

    @Test fun `a lost answer isn't taken for another device`() = runBlocking {
        start("one"); hear("one", 100.0); push("one"); hear("one", 200.0)
        abs.lose = { it.method == "PATCH" }; assertEquals(PushResult.RETRY, push("one")); abs.lose = { false }
        assertEquals(200.0, abs.place("one")!!.seconds, 0.0)
        hear("one", 260.0); assertEquals(PushResult.SENT, push("one")); assertNull(h.heard("one").conflict); assertEquals(260.0, abs.place("one")!!.seconds, 0.0)
        // The same for the very first one, and for a finish.
        start("solo"); hear("solo", 50.0); abs.lose = { it.method == "PATCH" }; push("solo"); abs.lose = { false }
        assertEquals(PushResult.NOTHING_TO_SEND, push("solo")); assertFalse(h.heard("solo").dirty)
        hear("solo", 995.0); abs.lose = { it.method == "PATCH" }; push("solo"); abs.lose = { false }
        push("solo"); assertTrue(abs.place("solo")!!.finished); assertFalse(h.heard("solo").dirty); assertNull(h.heard("solo").conflict)
    }

    @Test fun `heard to the end, the book is read, unless she wants it otherwise`() = runBlocking {
        start("one"); hear("one", 992.0)
        assertEquals(ReadStatus.FINISHED, h.heard("one").status); assertEquals(ReadStatus.FINISHED, book().status); assertTrue(h.dao.state(h.key, 1)!!.markPending)
        push("one"); assertTrue(abs.place("one")!!.finished)
        // Playing on through the credits doesn't take it back.
        assertTrue(hear("one", 999.0)); assertEquals(ReadStatus.FINISHED, h.heard("one").status)
        h.settings.update { it.copy(listening = it.listening.copy(finishes = false)) }
        h.listening.markUnread(1); start("one"); hear("one", 992.0)
        assertEquals(ReadStatus.FINISHED, h.heard("one").status); assertEquals(ReadStatus.NOT_STARTED, book().status)
    }

    @Test fun `finished on the phone finishes only a book she hasn't begun here`() = runBlocking {
        abs.elsewhere("one", 1000.0, finished = true); h.recordings.sync()
        assertEquals(ReadStatus.FINISHED, book().status); assertFalse(h.dao.state(h.key, 1)!!.markPending); assertNull(h.dao.state(h.key, 1)!!.finishedAt)
        // Signed in on a new device, with 37% on the Calibre server: that place wins, whichever comes first.
        val md5 = h.dao.book(h.key, 1)!!.partialMd5!!
        cwa.progress["dev/$md5"] = org.json.JSONObject().put("document", md5).put("progress", "/body/DocFragment[1]").put("percentage", .37).put("device_id", "KO").put("timestamp", 1)
        h.progress.push(h.key, 1); assertEquals(.37, book().progress, 1e-9); assertEquals(ReadStatus.READING, book().status)
        h.recordings.sync(); assertEquals(ReadStatus.READING, book().status)
    }

    @Test fun `marks count for page and audio, and reach both servers`() = runBlocking {
        start("one"); hear("one", 300.0); push("one")
        h.listening.markFinished(1)
        assertEquals(ReadStatus.FINISHED, book().status); assertEquals(ReadStatus.FINISHED, h.heard("one").status); assertTrue(h.dao.state(h.key, 1)!!.markPending)
        push("one"); assertTrue(abs.place("one")!!.finished)
        h.listening.markUnread(1); push("one")
        assertEquals(ReadStatus.NOT_STARTED, book().status); assertEquals(0.0, abs.place("one")!!.seconds, 0.0); assertFalse(abs.place("one")!!.finished)
        assertFalse(hear("one", 310.0)) // What the player still says is from before the mark.
        val id = alone().bookId
        h.listening.markFinished(id); assertEquals(ReadStatus.FINISHED, alone().status); push("solo"); assertTrue(abs.place("solo")!!.finished)
    }

    @Test fun `a mark that can't be saved for one is saved for neither`() = runBlocking {
        start("one"); hear("one", 300.0)
        h.dao.beforeSave = { throw java.io.IOException("disk full") }; h.listening.markFinished(1); h.dao.beforeSave = {}
        assertEquals(ReadStatus.READING, h.heard("one").status); assertEquals(300.0, h.heard("one").seconds!!, 0.0)
    }

    @Test fun `heard again it stays finished, also when it goes on elsewhere`() = runBlocking {
        val id = alone().bookId; h.listening.markFinished(id); push("solo")
        start("solo"); hear("solo", 10.0); assertEquals(ReadStatus.FINISHED, alone().status); assertEquals(PushResult.SENT, push("solo")); assertFalse(abs.place("solo")!!.finished)
        abs.elsewhere("solo", 500.0); h.recordings.sync(); assertEquals(ReadStatus.FINISHED, alone().status); assertEquals(500.0, h.heard("solo").seconds!!, 0.0)
        h.listening.markUnread(id); push("solo"); assertEquals(ReadStatus.NOT_STARTED, alone().status)
    }

    @Test fun `a finish taken back at the very same second`() = runBlocking {
        start("one"); hear("one", 300.0); push("one"); h.listening.markFinished(1); push("one"); assertEquals(300.0, abs.place("one")!!.seconds, 0.0)
        start("one"); hear("one", 300.0); push("one")
        assertFalse(abs.place("one")!!.finished); assertFalse(h.heard("one").dirty)
    }

    @Test fun `while it plays nothing moves it, and the question waits`() = runBlocking {
        start("one"); hear("one", 100.0); push("one"); h.listening.playing = "one"
        abs.elsewhere("one", 600.0); h.recordings.sync()
        assertEquals(100.0, h.heard("one").seconds!!, 0.0); assertEquals(600.0, h.heard("one").conflict!!.seconds, 0.0); assertTrue(hear("one", 110.0))
    }

    @Test fun `a list from before a push undoes nothing`() = runBlocking {
        start("one"); hear("one", 100.0); push("one"); hear("one", 200.0)
        // The list is on its way when 200 is sent.
        abs.override = { r -> if (r.target == "/api/me/progress") { abs.override = { null }; val old = """{"mediaProgress":[{"libraryItemId":"one","currentTime":100,"isFinished":false,"lastUpdate":1}]}"""; runBlocking { push("one") }; MockResponse(body = old) } else null }
        h.listening.askAll(h.accounts.current()!!, h.absAccounts.current()!!)
        assertEquals(200.0, h.heard("one").seconds!!, 0.0); assertEquals(200.0, h.heard("one").lastServer!!.seconds, 0.0); assertNull(h.heard("one").conflict)
    }

    @Test fun `what was begun in her name never goes out in another's`() = runBlocking {
        val dev = h.absAccounts.current()!!
        h.library.removeAudiobooks(); h.addAudiobooks("her", "pw2"); abs.requests.clear()
        for (ask in listOf<suspend () -> Unit>({ h.absClient.send(dev, "one", codes.noli.sniffreader.domain.ListeningPatch(700.0, null), 1000.0) }, { h.absClient.places(dev) }))
            try { ask(); throw AssertionError("it was sent") } catch (e: codes.noli.sniffreader.data.remote.ServerException) {}
        val file = okhttp3.Request.Builder().url(h.absClient.file(dev, "one", "110")).build()
        try { h.absClient.signedIn.newCall(file).execute().close(); throw AssertionError("it was sent") } catch (e: java.io.IOException) {}
        assertTrue(abs.requests.isEmpty()); assertNull(abs.place("one", "her")); assertFalse(h.absAccounts.isRefused(h.absAccounts.current()!!))
        h.absClient.signedIn.newCall(okhttp3.Request.Builder().url(h.absClient.file(h.absAccounts.current()!!, "one", "110")).build()).execute().use { assertTrue(it.isSuccessful) }
    }

    @Test fun `a list from the middle of a push undoes nothing`() = runBlocking {
        start("one"); hear("one", 100.0); push("one"); hear("one", 900.0)
        var sync: Job? = null
        // The push has begun, but the server hasn't got it yet when it's asked for all places.
        abs.override = { r -> if (r.method == "PATCH") { abs.override = { null }; val before = abs.count("GET /api/me/progress")
            sync = CoroutineScope(Dispatchers.IO).launch { h.listening.askAll(h.accounts.current()!!, h.absAccounts.current()!!) }
            while (abs.requests.count { it == "GET /api/me/progress" } == 0 && abs.count("GET /api/me/progress") <= before + 3) Thread.sleep(5); Thread.sleep(200) }; null }
        abs.requests.clear(); assertEquals(PushResult.SENT, push("one")); sync!!.join()
        assertEquals(900.0, h.heard("one").seconds!!, 0.0); assertEquals(900.0, h.heard("one").lastServer!!.seconds, 0.0)
    }

    @Test fun `a list from before she opened the book undoes nothing`() = runBlocking {
        start("one"); hear("one", 100.0); push("one")
        abs.override = { r -> if (r.target == "/api/me/progress") { abs.override = { null }; val old = """{"mediaProgress":[{"libraryItemId":"one","currentTime":100,"isFinished":false,"lastUpdate":1}]}"""
            abs.elsewhere("one", 900.0); runBlocking { h.listening.ask("one") }; MockResponse(body = old) } else null }
        h.listening.askAll(h.accounts.current()!!, h.absAccounts.current()!!)
        assertEquals(900.0, h.heard("one").seconds!!, 0.0)
    }

    @Test fun `the start is the place that counts at that moment, and none is just taken after it`() = runBlocking {
        abs.elsewhere("one", 100.0); h.recordings.sync(); abs.elsewhere("one", 900.0); h.recordings.sync()
        val s = h.listening.started("one", 1000.0)!!; assertEquals(900.0, s.at, 0.0); assertEquals("one", h.listening.playing)
        abs.elsewhere("one", 300.0); h.listening.ask("one") // It arrives while the player gets ready.
        assertEquals(900.0, h.heard("one").seconds!!, 0.0); assertEquals(300.0, h.heard("one").conflict!!.seconds, 0.0)
        assertNull(h.listening.started("nobody", 10.0)); assertNull(h.listening.playing)
    }

    @Test fun `the end is saved for the book too, or for neither`() = runBlocking {
        start("one"); hear("one", 500.0)
        h.dao.beforeSave = { throw java.io.IOException("disk full") }
        assertTrue(runCatching { hear("one", 995.0) }.isFailure); assertEquals(ReadStatus.READING, h.heard("one").status)
        h.dao.beforeSave = {}; assertTrue(hear("one", 995.0)); assertEquals(ReadStatus.FINISHED, h.heard("one").status); assertEquals(ReadStatus.FINISHED, h.dao.state(h.key, 1)!!.status)
        assertTrue(hear("one", 996.0)); assertEquals(1, h.dao.state(h.key, 1)!!.localRevision.toInt()) // Once.
    }

    @Test fun `a server whose clock is hours off, and one that doesn't answer`() = runBlocking {
        abs.clock -= 7_200_000; start("one"); hear("one", 100.0); assertEquals(PushResult.SENT, push("one"))
        abs.clock += 14_400_000; hear("one", 200.0); assertEquals(PushResult.SENT, push("one")); assertEquals(200.0, abs.place("one")!!.seconds, 0.0)
        hear("one", 300.0); abs.override = { MockResponse(503) }; assertEquals(PushResult.RETRY, push("one")); assertTrue(h.heard("one").dirty)
        abs.override = { null }; assertEquals(PushResult.SENT, push("one"))
    }

    @Test fun `an old time that couldn't be given is given later`() = runBlocking {
        start("one"); hear("one", 100.0); h.listening.save(h.key, "one", h.heard("one").copy(onlyFollowed = true))
        var n = 0; abs.override = { r -> if (r.method == "PATCH" && ++n in 2..3) MockResponse(503) else null }
        assertEquals(PushResult.RETRY, push("one")); assertTrue(h.heard("one").backdate); assertEquals(PushResult.RETRY, push("one")); assertTrue(h.heard("one").backdate)
        push("one"); assertFalse(h.heard("one").backdate); assertTrue(abs.place("one")!!.at < 10_000_000)
    }

    @Test fun `a mark for the book doesn't touch a recording that has just been separated`() = runBlocking {
        start("one"); hear("one", 100.0)
        h.dao.beforeSave = { h.dao.beforeSave = {}; h.audio.setBook(h.key, "one", -99, true) }
        h.listening.markFinished(1); assertEquals(ReadStatus.READING, h.heard("one").status)
    }

    @Test fun `a password that can't be read any more is never sent, and nobody is locked out`() = runBlocking {
        h.accountData.edit { it.remove(codes.noli.sniffreader.data.account.AbsAccountStore.PASSWORD) }
        abs.expire(); abs.expireRefresh(); val before = abs.logins
        repeat(3) { assertEquals(SyncResult.SIGN_IN_AGAIN, h.recordings.sync()) }; assertEquals(before, abs.logins)
    }

    @Test fun `a server that has https now wants her to sign in again, and gets no password on the way`() = runBlocking {
        val host = okhttp3.HttpUrl.Builder().scheme("https").host(abs.server.hostName).port(9).build().toString()
        abs.override = { MockResponse.Builder().code(301).addHeader("Location", host + it.target.drop(1)).build() }
        assertEquals(SyncResult.SIGN_IN_AGAIN, h.recordings.sync()); assertTrue(h.absAccounts.isRefused(h.absAccounts.current()!!))
        // The same after a restart, when it begins with the refresh token.
        abs.override = { null }; h.addAudiobooks(); h.absClient.forget(); abs.override = { MockResponse.Builder().code(308).addHeader("Location", host + it.target.drop(1)).build() }
        assertEquals(SyncResult.SIGN_IN_AGAIN, h.recordings.sync()); assertTrue(h.absAccounts.isRefused(h.absAccounts.current()!!))
        // Another machine answers in its place.
        val other = mockwebserver3.MockWebServer().apply { start() }
        abs.override = { MockResponse.Builder().code(307).addHeader("Location", other.url(it.target).toString()).build() }
        try { h.absClient.login(abs.url, "dev", "pw"); throw AssertionError("signed in") } catch (e: codes.noli.sniffreader.data.remote.ServerException) {}
        assertEquals(0, other.requestCount); other.close()
    }

    @Test fun `with the password refused she listens on, and all of it goes out later`() = runBlocking {
        abs.users["dev"] = "new"; abs.expire(); abs.expireRefresh()
        start("one"); hear("one", 100.0); assertEquals(PushResult.DROPPED, push("one")); assertTrue(hear("one", 200.0)); push("one"); assertEquals(1, abs.refused)
        h.addAudiobooks(password = "new"); assertTrue("one" in h.queue.listening); assertEquals(PushResult.SENT, push("one")); assertEquals(200.0, abs.place("one")!!.seconds, 0.0)
    }
}
