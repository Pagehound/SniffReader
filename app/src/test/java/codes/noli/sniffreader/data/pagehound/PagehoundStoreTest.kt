package codes.noli.sniffreader.data.pagehound

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import codes.noli.sniffreader.data.Harness
import codes.noli.sniffreader.data.PlainBox
import codes.noli.sniffreader.data.account.LibraryPrefs
import codes.noli.sniffreader.data.local.SniffDb
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class PagehoundUpgradeTest {
    @Test fun `upgrading v11 adds empty Pagehound tables without losing an offline shelf`() {
        val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), SniffDb::class.java)
        helper.createDatabase("native", 11).use { db ->
            db.execSQL("""INSERT INTO reading_state(accountKey,bookId,locatorJson,totalProgression,status,dirty,
                markPending,localRevision,hydrated,lastServer_progress,conflictServer_progress)
                VALUES('dev',12,NULL,0.5,'READING',1,0,8,1,'legacy last','competing')""")
            db.execSQL("""INSERT INTO listening_state(accountKey,itemId,seconds,status,wasFinished,dirty,
                markPending,onlyFollowed,localRevision,hydrated,backdate)
                VALUES('dev','track',123.25,'READING',0,1,0,0,9,1,0)""")
            db.execSQL("INSERT INTO heard VALUES ('dev','track','text',4,1,X'0102')")
            db.execSQL("""INSERT INTO books(accountKey,bookId,uuid,title,sortTitle,authors,addedAt,epubFile,downloadState)
                VALUES('dev',12,'local','Title','title','Writer',1,'kept.epub','READY')""")
        }
        helper.runMigrationsAndValidate("native", 12, true).use { db ->
            db.query("""SELECT epubFile,lastServer_progress,conflictServer_progress,seconds,hex(words)
                FROM books JOIN reading_state USING(accountKey,bookId)
                JOIN listening_state USING(accountKey) JOIN heard USING(accountKey,itemId)""").use {
                assertTrue(it.moveToFirst())
                assertEquals("kept.epub", it.getString(0))
                assertEquals("legacy last", it.getString(1))
                assertEquals("competing", it.getString(2))
                assertEquals(123.25, it.getDouble(3), 0.0)
                assertEquals("0102", it.getString(4))
            }
            db.query("SELECT count(*) FROM pagehound_changes").use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
        }
    }

    @Test fun `upgrading v12 forgets only which catalog it had`() {
        val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), SniffDb::class.java)
        helper.createDatabase("waveforms", 12).use { db ->
            db.execSQL("INSERT INTO pagehound_snapshot VALUES('dev','s9','[]',77)")
            db.execSQL("INSERT INTO pagehound_entries VALUES('dev','a',-5,'{\"id\":\"a\"}','{\"rating\":4}',1)")
            db.execSQL("""INSERT INTO pagehound_changes(sequence,id,binding,item,other,kind,payload,attempted,error)
                VALUES(3,'op','dev','a',NULL,'rating','{"stars":4}',1,NULL)""")
        }
        helper.runMigrationsAndValidate("waveforms", 13, true).use { db ->
            db.query("""SELECT snapshot, libraries, checkedAt, data, pendingData, payload, attempted FROM pagehound_snapshot
                JOIN pagehound_entries USING(binding) JOIN pagehound_changes USING(binding,item)""").use {
                assertTrue(it.moveToFirst())
                assertEquals(listOf("", "[]", "77", "{\"id\":\"a\"}", "{\"rating\":4}", "{\"stars\":4}", "1"), List(7, it::getString))
            }
        }
    }
}

/** Synthetic account and real TLS, DataStore and Room. No CWA/ABS process or reader credentials. */
@RunWith(AndroidJUnit4::class)
class PagehoundStoreTest {
    private val h = Harness()
    private val dao = h.db.pagehound()
    private val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val tls = HandshakeCertificates.Builder().heldCertificate(cert).addTrustedCertificate(cert.certificate).build()
    private val server = MockWebServer()
    private val http = OkHttpClient.Builder().sslSocketFactory(tls.sslSocketFactory(), tls.trustManager).build()
    private val client = PagehoundClient(http, h.accountData, PlainBox)
    private val store = PagehoundStore(h.db, client)
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val writes = CopyOnWriteArrayList<JsonObject>()
    private val info = """"product":"Pagehound","version":1,"instance":"fixture","generation":2"""
    private val grants = """$info,"userId":"dev-id","username":"dev","download":true,"analyze":true,
        "libraries":[{"id":"one","name":"Stories"},{"id":"two","name":"Voices"}]"""
    private val ebook = """{"id":"e","kind":"epub","library":"one","generation":"text","pair":"a","pairRevision":12,
        "rating":2,"ratingRevision":4,"bookmarksRevision":6,"place":{"revision":9,"spine":0},
        "follow":"ask","followRevision":7,"mapId":"v1","tracks":[{"path":"/v1/files/e/0"}]}"""
    private val audio = """{"id":"a","kind":"audio","library":"two","generation":"voice","pair":"e","pairRevision":13,
        "rating":2,"ratingRevision":5,"bookmarksRevision":0,"place":{"revision":10,"seconds":5},
        "follow":"ask","followRevision":7,"mapId":"v1","tracks":[{"path":"/v1/files/a/0"}]}"""
    private val full = """{$grants,"cursor":null,"snapshot":"s1","items":[$ebook,$audio],"collections":[]}"""
    private val address get() = server.url("/").toString()
    private val empty = jsonObject("{}")
    @Volatile private var respond: (RecordedRequest) -> MockResponse? = { null }

    @Before fun setUp() {
        server.useHttps(tls.sslSocketFactory())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                if (request.target == "/v1/change") writes += jsonObject(request.body!!.utf8())
                return respond(request) ?: when (request.target) {
                    "/v1/info" -> ok("{$info}")
                    "/v1/session" -> ok("""{$grants,"preview":true,"accessToken":"preview-key","refreshToken":null}""")
                    "/v1/activate" -> ok("""{$grants,"accessToken":"first-key","refreshToken":"initial-refresh"}""")
                    "/v1/refresh" -> ok("""{$grants,"accessToken":"second-key","refreshToken":"rotated-refresh"}""")
                    "/v1/catalog" -> ok(full)
                    "/v1/logout" -> MockResponse(204)
                    else -> MockResponse(404)
                }
            }
        }
        server.start()
    }

    private fun ok(body: String) = MockResponse(200, body = body)
    @After fun tearDown() {
        server.close()
        h.close()
    }

    private suspend fun preview() = client.signIn(address, "dev", "password-fixture")
    private suspend fun install(): PagehoundSession {
        val s = preview()
        val snapshot = client.catalog(s)
        client.activate(s)
        store.install(s, snapshot)
        return s
    }

    private suspend fun failure(code: Int, action: suspend () -> Unit) {
        try {
            action()
            fail("Expected Pagehound to reject this request")
        } catch (e: PagehoundError) {
            assertEquals(code, e.code)
        }
    }

    @Test fun `after the upgrade one whole catalog brings earlier waveforms and keeps a pending edit`() = runBlocking {
        val s = install()
        store.enqueue(s.binding, "e", "rating", buildJsonObject { put("stars", 5) })
        val before = checkNotNull(dao.snapshot(s.binding))
        dao.putSnapshot(before.copy(snapshot = ""))
        requests.clear()
        respond = { if (it.target.startsWith("/v1/catalog")) MockResponse(503) else null }
        failure(503) { store.catalog(s) }
        // Until it works, everything is as it was.
        assertEquals(before.libraries, dao.snapshot(s.binding)?.libraries)
        assertEquals(5L, dao.entry(s.binding, "e")!!.json.long("rating"))
        val measured = audio.dropLast(1) + ""","waveform":"/v1/waveforms/a"}"""
        respond = { if (it.target == "/v1/catalog") ok(full.replace(audio, measured)) else null }
        store.install(s, store.catalog(s))
        assertEquals(listOf("/v1/catalog", "/v1/catalog"), requests.map { it.target })
        assertEquals("/v1/waveforms/a", dao.entry(s.binding, "a")!!.confirmed.str("waveform"))
        assertEquals(5L, dao.entry(s.binding, "e")!!.json.long("rating"))
        assertEquals(1, dao.pending(s.binding).size)
        requests.clear()
        respond = { if (it.target == "/v1/catalog?since=s1") ok("""{$grants,"cursor":null,"snapshot":"s2","items":[],"removed":[],"collections":[]}""") else null }
        store.catalog(s)
        assertEquals(listOf("/v1/catalog?since=s1"), requests.map { it.target })
    }

    @Test fun `foreground use rotates once and never reports for a preview or replacement login`() = runBlocking {
        val p = preview()
        client.reportActivity(p)
        assertFalse(requests.any { it.target == "/v1/session/activity" })
        client.activate(p)
        val activation = client.activation
        requests.clear()
        respond = {
            when {
                it.target != "/v1/session/activity" -> null
                it.headers["Authorization"] == "Bearer first-key" -> MockResponse(401)
                else -> ok("""{"ok":true}""")
            }
        }
        client.reportActivity(p)
        assertEquals(listOf("/v1/session/activity", "/v1/refresh", "/v1/session/activity"), requests.map { it.target })
        assertEquals("Bearer second-key", requests.last().headers["Authorization"])
        assertEquals("POST", requests.last().method)
        assertEquals(0L, requests.last().bodySize)
        assertSame(activation, client.activation)
        for (status in listOf(404, 405, 503)) {
            respond = { MockResponse(status) }
            client.reportActivity(p)
            assertEquals(p, client.current())
        }
        respond = { null }
        val replacement = preview()
        client.activate(replacement)
        assertNotSame(activation, client.activation)
        requests.clear()
        client.reportActivity(p)
        assertTrue(requests.isEmpty())
        assertEquals(replacement, client.current())
    }

    @Test fun `only explicit activation makes a token durable and grants a library`() = runBlocking {
        failure(0) { client.signIn(address.replace("https:", "http:"), "dev", "fixture") }
        assertTrue(requests.isEmpty())
        respond = { ok("""{"product":"another service","version":1}""") }
        failure(0) { preview() }
        assertEquals(listOf("/v1/info"), requests.map { it.target })
        respond = { null }
        val discarded = preview()
        client.discard(discarded)
        failure(401) { client.activate(discarded) }
        val s = preview()
        client.catalog(s)
        assertEquals("Bearer preview-key", requests.last().headers["Authorization"])
        assertNull(client.current())
        assertTrue(h.accountData.data.first().asMap().isEmpty())
        failure(401) { client.change(s, empty) }
        client.activate(s)
        val saved = h.accountData.data.first()
        assertNotNull(saved[LibraryPrefs.KEY])
        assertEquals(s, PagehoundClient.sessionOf(saved))
        for (sensitive in listOf("password-fixture", "first-key", "initial-refresh", "preview-key")) {
            assertFalse(saved.asMap().values.joinToString().contains(sensitive))
        }
        assertTrue(saved.asMap().values.contains(PlainBox.seal("initial-refresh")))
        failure(0) { client.url(s, "https://example.org/v1/file") }
        failure(0) { client.url(s, "/v1/../../private") }
        respond = { MockResponse.Builder().code(302).addHeader("Location", "/elsewhere").build() }
        failure(302) { client.catalog(s) }
        assertFalse(requests.any { it.target == "/elsewhere" })
        client.signOut(s)
        assertNull(client.current())
    }

    @Test fun `concurrent reads refresh once and expiry keeps local work and original account binding`() = runBlocking {
        val s = install()
        val id = store.enqueue(s.binding, "e", "rating", jsonObject("""{"stars":5}"""))
        respond = {
            if (it.target == "/v1/catalog" && it.headers["Authorization"] == "Bearer first-key") MockResponse(401)
            else null
        }
        List(8) { async { client.catalog(s) } }.awaitAll()
        assertEquals(1, requests.count { it.target == "/v1/refresh" })
        assertTrue(h.accountData.data.first().asMap().values.contains(PlainBox.seal("rotated-refresh")))
        respond = { MockResponse(401) }
        failure(401) { client.catalog(s) }
        assertTrue(client.current()!!.expired)
        assertNotNull(dao.change(s.binding, id))
        respond = { if (it.target == "/v1/session") ok("""{$grants,"preview":true,"accessToken":"preview"}""".replace("dev-id","other")) else null }
        failure(409) { preview() }
        respond = { null }
        val replacement = preview()
        assertEquals(s.binding, replacement.binding)
        client.activate(replacement)
        assertFalse(client.current()!!.expired)
        failure(401) { store.flush(s) }
        assertNotNull(dao.change(replacement.binding, id))
    }

    @Test fun `a comparison gets the new place without installing it or walking a moving full catalog`() = runBlocking {
        val s = install()
        val changed = audio.replace("\"seconds\":5", "\"seconds\":8").replace("\"revision\":10", "\"revision\":11")
        respond = {
            if (it.target == "/v1/catalog?since=s1") ok("""{$grants,"snapshot":"s2","items":[$changed],"collections":[],"cursor":null,"removed":[]}""")
            else MockResponse(410)
        }
        val fresh = store.catalog(s)
        assertEquals("s2", fresh.snapshot)
        assertEquals(2, fresh.items.size)
        assertEquals(8L, fresh.items.single { it.str("id") == "a" }.obj("place")!!.long("seconds"))
        assertEquals(5L, dao.entry(s.binding, "a")!!.confirmed.obj("place")!!.long("seconds"))
        assertEquals("s1", dao.snapshot(s.binding)!!.snapshot)
    }

    @Test fun `paged delta uses confirmed rows and a failed install leaves the previous projection intact`() = runBlocking {
        val s = install()
        val before = dao.entry(s.binding, "e")!!
        val audiobook = dao.entry(s.binding, "a")!!
        assertTrue(before.bookId >= PAGEHOUND_IDS && audiobook.bookId <= -PAGEHOUND_IDS)
        assertEquals("Voices", audiobook.json.str("libraryName"))
        store.enqueue(s.binding, "e", "rating", jsonObject("""{"stars":4}"""))
        respond = {
            when (it.target) {
                "/v1/catalog?since=s1" -> ok("""{$grants,"snapshot":"s2","items":[],"collections":[],"cursor":"next","removed":[]}""")
                "/v1/catalog?since=s1&cursor=next" -> ok("""{$grants,"snapshot":"s2","items":[$audio],"cursor":null,"removed":[]}""")
                else -> null
            }
        }
        val delta = store.catalog(s)
        assertEquals(2, delta.items.size)
        try {
            store.install(s, delta) {
                assertEquals("s1", dao.snapshot(s.binding)!!.snapshot)
                throw IOException("projection interrupted")
            }
            fail("Failed install committed")
        } catch (_: IOException) {
            assertEquals("s1", dao.snapshot(s.binding)!!.snapshot)
        }
        store.install(s, delta)
        val updated = dao.entry(s.binding, "e")!!
        assertEquals(before.bookId, updated.bookId)
        assertEquals(2L, updated.confirmed.long("rating"))
        assertEquals(4L, updated.json.long("rating"))
        respond = { if (it.target.contains("since=s2")) MockResponse(410) else null }
        assertEquals("s1", store.catalog(s).snapshot)
        respond = { ok("""{$grants,"snapshot":"s3","items":[],"collections":[],"cursor":null,"removed":["a","e"]}""") }
        store.install(s, store.catalog(s))
        assertTrue(dao.entries(s.binding).isEmpty())
        assertNotNull(dao.pending(s.binding).single().error)
        store.install(s, delta)
        assertEquals(audiobook.audioId, dao.entry(s.binding, "a")!!.audioId)
        dao.putJournal(PagehoundJournal(s.binding, "removing", ""))
        store.clear(s.binding)
        assertNotNull(dao.journal(s.binding))
        respond = { null }
        client.signOut(s)
        val newSession = install()
        assertNotEquals(s.binding, newSession.binding)
        assertNotEquals(audiobook.audioId, dao.entry(newSession.binding, "a")!!.audioId)
    }

    @Test fun `loss of download permission replaces every endpoint and permits only the missing EPUB path`() = runBlocking {
        val s = install()
        val streamOnly = full.replace(""""download":true""", """"download":false""")
            .replace("/v1/files/e/0", "").replace("/v1/files/a/0", "/v1/playback/a/0")
        respond = { ok(streamOnly) }
        val snapshot = store.catalog(s)
        assertEquals(listOf("/v1/catalog?since=s1", "/v1/catalog"), requests.takeLast(2).map { it.target })
        store.install(s, snapshot)
        assertFalse(dao.entry(s.binding, "e")!!.json.bool("canDownload"))
        assertEquals("", dao.entry(s.binding, "e")!!.json.objects("tracks").single().str("path"))
        assertEquals("/v1/playback/a/0", dao.entry(s.binding, "a")!!.json.objects("tracks").single().str("path"))
        respond = { ok(streamOnly.replace("/v1/playback/a/0", "")) }
        failure(0) { client.catalog(s) }
        respond = { ok(full.replace("/v1/files/e/0", "")) }
        failure(0) { client.catalog(s) }
    }

    @Test fun `a conflict holds only dependent edits and a retry uses a fresh id and confirmed bases`() = runBlocking {
        val s = install()
        val held = store.enqueue(s.binding, "e", "rating", jsonObject("""{"stars":5}"""))
        store.enqueue(s.binding, "a", "rating", jsonObject("""{"stars":0}"""))
        assertEquals(0L, dao.entry(s.binding, "e")!!.json.long("rating"))
        val mark = store.enqueue(s.binding, "e", "bookmark", jsonObject("""{"spine":2,"paragraph":8}"""))
        assertEquals(mark, dao.entry(s.binding, "e")!!.json.objects("bookmarks").single().str("id"))
        store.enqueue(s.binding, "e", "unbookmark", jsonObject("""{"bookmark":"$mark"}"""))
        respond = { if (writes.size == 1) MockResponse(409) else ok("""{"revision":${writes.size + 5}}""") }
        assertEquals(2, store.flush(s))
        assertEquals(listOf("rating","bookmark","unbookmark"), writes.map { it.str("kind") })
        assertEquals(listOf(4L, 6L, 7L), writes.map { it.long("base") })
        assertNotNull(dao.change(s.binding, held)!!.error)
        assertTrue(dao.entry(s.binding, "e")!!.json.objects("bookmarks").isEmpty())
        respond = { null }
        val fresh = client.catalog(s)
        store.install(s, fresh.copy(items = fresh.items.map { it.patch { put("ratingRevision", 15) } }))
        store.resolve(s.binding, held, true)
        respond = { if (writes.size == 4) ok("""{"revision":16,"otherRevision":17}""") else ok("""{"revision":18,"otherRevision":19}""") }
        assertEquals(2, store.flush(s))
        assertNotEquals(held, writes[3].str("id"))
        assertEquals(15L, writes[3].long("base"))
        assertTrue(dao.pending(s.binding).isEmpty())
    }

    @Test fun `place conflict preserves the latest direct rewind and explicit server choice clears that chain`() = runBlocking {
        val s = install()
        suspend fun heard(seconds: Int) = store.enqueue(s.binding, "a", "place", jsonObject("""{"seconds":$seconds}"""))
        val first = heard(40)
        heard(11)
        respond = { MockResponse(409) }
        assertEquals(0, store.flush(s))
        assertEquals(11L, dao.entry(s.binding, "a")!!.json.obj("place")!!.long("seconds"))
        assertEquals(5L, dao.entry(s.binding, "a")!!.confirmed.obj("place")!!.long("seconds"))
        store.resolve(s.binding, first, false)
        assertEquals(5L, dao.entry(s.binding, "a")!!.json.obj("place")!!.long("seconds"))
        assertTrue(dao.pending(s.binding).isEmpty())
    }

    @Test fun `read listen and read again chain actual follow receipts in both directions`() = runBlocking {
        val s = install()
        store.enqueue(s.binding, "e", "place", jsonObject("""{"spine":1}"""))
        store.enqueue(s.binding, "a", "place", jsonObject("""{"seconds":50,"consent":true}"""))
        store.enqueue(s.binding, "e", "place", jsonObject("""{"spine":2}"""))
        respond = {
            when (writes.size) {
                1 -> ok("""{"revision":11,"otherRevision":12}""")
                2 -> ok("""{"revision":13,"otherRevision":null}""")
                else -> ok("""{"revision":14}""")
            }
        }
        assertEquals(3, store.flush(s))
        assertEquals(listOf(9L, 12L, 11L), writes.map { it.long("base") })
        assertEquals(listOf(10L, 11L, 13L), writes.map { it.long("otherBase") })
        assertEquals(listOf(false, true, false), writes.map { it.bool("consent") })
        assertTrue(writes.all { it.str("mapId") == "v1" && it.long("followRevision") == 7L })
    }

    @Test fun `receipts can tie an unchanged destination and explicitly untie a moved one`() = runBlocking {
        val s = install()
        store.enqueue(s.binding, "a", "place", jsonObject("""{"action":"listen","seconds":5,"consent":true}"""))
        respond = { ok("""{"revision":10,"place":{"revision":10,"seconds":5},"tied":true}""") }
        assertEquals(1, store.flush(s))
        assertTrue(dao.entries(s.binding).all { it.confirmed.bool("tied") })
        store.enqueue(s.binding, "a", "place", jsonObject("""{"action":"listen","seconds":6,"consent":true}"""))
        respond = { ok("""{"revision":11,"otherRevision":10,"otherPlace":{"revision":10,"spine":1},"tied":false}""") }
        assertEquals(1, store.flush(s))
        assertTrue(dao.entries(s.binding).none { it.confirmed.bool("tied") })
    }

    @Test fun `replay checks the provisional parent and never sends the derived move`() = runBlocking {
        val s = install()
        val parent = store.enqueue(s.binding, "e", "place", jsonObject(
            """{"action":"read","spine":1,"_follow":{"place":{"seconds":25.0}}}"""))
        val child = store.enqueue(s.binding, "a", "place", jsonObject(
            """{"action":"listen","seconds":50,"_parent":"$parent","_follow":{"place":{"anchor":{"word":10}}}}"""))
        store.enqueue(s.binding, "e", "place", jsonObject("""{"action":"read","spine":2,"_parent":"$child"}"""))
        respond = {
            when (writes.size) {
                1 -> ok("""{"revision":11,"otherRevision":12,"otherPlace":{"revision":12,"seconds":25.0}}""")
                2 -> ok("""{"revision":13,"otherRevision":14,"otherPlace":{"revision":14,"anchor":{"word":10}}}""")
                else -> ok("""{"revision":15}""")
            }
        }
        assertEquals(3, store.flush(s))
        assertEquals(listOf("read", "listen", "read"), writes.map { it.str("action") })
        assertEquals(listOf(9L, 12L, 14L), writes.map { it.long("base") })
        assertEquals(listOf(10L, 11L, 13L), writes.map { it.long("otherBase") })
        assertTrue(writes.all { "_follow" !in it && "_parent" !in it })
        assertTrue(dao.pending(s.binding).isEmpty())
    }

    @Test fun `discarding a parent never authorizes a listen begun at its provisional destination`() = runBlocking {
        val s = install()
        val parent = store.enqueue(s.binding, "e", "place", jsonObject(
            """{"action":"read","spine":1,"_follow":{"place":{"seconds":25.0}}}"""))
        store.enqueue(s.binding, "a", "place", jsonObject("""{"action":"listen","seconds":75,"_parent":"$parent"}"""))
        respond = { MockResponse(409) }
        assertEquals(0, store.flush(s))
        store.resolve(s.binding, parent, false)
        val child = dao.pending(s.binding).single()
        assertNotNull(child.error)
        assertEquals(75L, child.body.long("seconds"))
        assertEquals(0, store.flush(s))
        assertEquals(1, writes.size)
    }

    @Test fun `a different destination on the receipt holds a dependent rewind for review`() = runBlocking {
        val s = install()
        val parent = store.enqueue(s.binding, "e", "place", jsonObject(
            """{"action":"read","spine":1,"_follow":{"place":{"seconds":25.0}}}"""))
        store.enqueue(s.binding, "a", "place", jsonObject(
            """{"action":"rewind","seconds":7,"_parent":"$parent","_follow":{"place":{"anchor":{"word":10}}}}"""))
        respond = { ok("""{"revision":11,"otherRevision":12,"otherPlace":{"revision":12,"seconds":41.0}}""") }
        assertEquals(1, store.flush(s))
        val held = dao.pending(s.binding).single()
        assertNotNull(held.error)
        assertEquals(7.0, held.wire.num("seconds"), 0.0)
        assertEquals(41.0, dao.entry(s.binding, "a")!!.confirmed.obj("place")!!.num("seconds"), 0.0)
        assertEquals(0, store.flush(s))
        store.resolve(s.binding, held.id, true)
        val reviewed = dao.pending(s.binding).single()
        assertEquals(12L, reviewed.body.long("base"))
        assertFalse("_follow" in reviewed.body || "_parent" in reviewed.body)
        assertEquals(1, writes.size)
    }

    @Test fun `an unsent start is dropped but a lost response needs its original receipt before cancellation`() = runBlocking {
        val s = install()
        suspend fun job(action: String) = store.enqueue(s.binding, "e", "analysis", jsonObject("""{"action":"$action"}"""))
        job("start")
        job("cancel")
        assertTrue(dao.pending(s.binding).isEmpty())
        job("start")
        respond = { MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build() }
        try { store.flush(s); fail("no receipt") } catch (_: IOException) { }
        assertTrue(dao.pending(s.binding).single().attempted)
        job("cancel")
        assertEquals("cancel", dao.entry(s.binding, "e")!!.json.str("analysisPending"))
        respond = {
            if (writes.size == 2) ok("""{"revision":15,"otherRevision":15,"job":"actual"}""")
            else ok("""{"revision":16,"otherRevision":16,"job":"actual"}""")
        }
        assertEquals(2, PagehoundStore(h.db, client).flush(s))
        assertEquals(writes[0], writes[1])
        assertEquals("actual", writes.last().str("job"))
        assertEquals(15L, writes.last().long("base"))
    }

    @Test fun `collection edits use prior receipts and local folder marks never enter the hosted queue`() = runBlocking {
        val s = install()
        for (action in listOf("create","add","rename","remove")) {
            store.enqueue(s.binding, "shelf", "collection", jsonObject("""{"action":"$action"}"""), 0)
        }
        store.local("folder", "audio", "bookmark", jsonObject("""{"seconds":98.5}"""))
        store.local("folder", "audio", "rating", jsonObject("""{"stars":4}"""))
        assertEquals(4, dao.pending(s.binding).size)
        respond = { ok("""{"revision":${writes.size}}""") }
        assertEquals(4, store.flush(s))
        assertEquals(listOf(0L, 1L, 2L, 3L), writes.map { it.long("base") })
        store.clear(s.binding)
        val preferences = dao.local("folder", "audio")!!.json
        assertEquals(4L, preferences.long("rating"))
        assertEquals(98.5, preferences.objects("bookmarks").single().num("seconds"), 0.0)
        assertTrue(writes.all { it.str("generation") == "2" })
    }

    @Test fun `recovering an old receipt after sign in cannot regress a newer catalog or replay a revoked mark`() = runBlocking {
        val s = install()
        val snapshot = client.catalog(s)
        store.enqueue(s.binding, "e", "rating", jsonObject("""{"stars":1}"""))
        respond = { MockResponse(503) }
        failure(503) { store.flush(s) }
        val updated = snapshot.items.map { it.patch { put("ratingRevision", 18); put("rating", 5) } }
        store.install(s, snapshot.copy(items = updated))
        respond = { ok("""{"revision":11,"otherRevision":12}""") }
        assertEquals(1, store.flush(s))
        assertEquals(5L, dao.entry(s.binding, "a")!!.json.long("rating"))
        assertEquals(18L, dao.entry(s.binding, "e")!!.confirmed.long("ratingRevision"))
        val mark = store.enqueue(s.binding, "a", "bookmark", jsonObject("""{"seconds":25}"""))
        respond = { MockResponse(503) }
        failure(503) { store.flush(s) }
        store.install(s, snapshot.copy(items = emptyList()))
        assertNotNull(dao.change(s.binding, mark)!!.error)
        assertEquals(0, store.flush(s))
        assertEquals(3, writes.size)
    }

    @Test fun `retrying a rejected import rebinds its second half through restart and the first receipt`() = runBlocking {
        val s = install()
        val snapshot = client.catalog(s)
        val emptyPlaces = snapshot.copy(items = snapshot.items.map { it.patch { put("place", jsonObject("""{"revision":0}""")) } })
        store.install(s, emptyPlaces)
        val first = store.enqueue(s.binding, "e", "import", jsonObject("""{"hold":true,"spine":1}"""))
        val second = store.enqueue(s.binding, "a", "import", jsonObject("""{"hold":false,"seconds":14}"""))
        respond = { MockResponse(409) }
        assertEquals(0, store.flush(s))
        assertEquals(first, dao.change(s.binding, second)!!.body.str("holdId"))
        // Only the ebook changed on the server. Review the replacement against its new base.
        store.install(s, emptyPlaces.copy(items = listOf(snapshot.items.first { it.str("id") == "e" },
            emptyPlaces.items.first { it.str("id") == "a" })))
        store.resolve(s.binding, first, true)
        val retry = dao.pending(s.binding).first()
        assertNotEquals(first, retry.id)
        assertEquals(retry.id, dao.change(s.binding, second)!!.body.str("holdId"))
        respond = {
            if (writes.last().str("id") == retry.id) ok("""{"revision":10,"migrationHold":{"id":"${retry.id}","first":"e"}}""")
            else if (writes.last().str("holdId") == retry.id) ok("""{"revision":1}""")
            else MockResponse(409)
        }
        assertEquals(2, PagehoundStore(h.db, client).flush(s))
        assertEquals(listOf(first, retry.id, second), writes.map { it.str("id") })
        assertEquals(9L, writes[1].long("base"))
        assertEquals(10L, writes.last().long("otherBase"))
        assertEquals(0L, writes.last().long("base"))
        assertTrue(dao.pending(s.binding).isEmpty())
        assertTrue(dao.entries(s.binding).none { it.confirmed.bool("migrationHeld") })
    }

    @Test fun `discarding the first import keeps the other place for separate explicit review`() = runBlocking {
        val s = install()
        val first = store.enqueue(s.binding, "a", "import", jsonObject("""{"hold":true,"seconds":14}"""))
        val second = store.enqueue(s.binding, "e", "import", jsonObject("""{"hold":false,"spine":2}"""))
        respond = { MockResponse(409) }
        assertEquals(0, store.flush(s))
        store.resolve(s.binding, first, false)
        val remaining = dao.pending(s.binding).single()
        assertEquals(second, remaining.id)
        assertNotNull(remaining.error)
        assertFalse("holdId" in remaining.body)
        assertEquals(0, store.flush(s))
        assertEquals(1, writes.size)
        store.resolve(s.binding, second, true)
        respond = { ok("""{"revision":10}""") }
        assertEquals(1, store.flush(s))
        assertFalse("holdId" in writes.last())
        assertEquals(2L, writes.last().long("spine"))
        assertEquals("replace", writes.last().str("action"))
        assertTrue(writes.last().bool("confirmed"))
    }

    @Test fun `a discarded import cannot take over a hold opened on another device`() = runBlocking {
        val s = install()
        val snapshot = client.catalog(s)
        val first = store.enqueue(s.binding, "e", "import", jsonObject("""{"hold":true,"spine":2}"""))
        val second = store.enqueue(s.binding, "a", "import", jsonObject("""{"hold":false,"seconds":14}"""))
        respond = { MockResponse(409) }
        assertEquals(0, store.flush(s))
        store.install(s, snapshot.copy(items = snapshot.items.map { it.patch {
            put("migrationHeld", true)
            put("migrationHold", jsonObject("""{"id":"elsewhere","first":"e"}"""))
        } }))
        store.resolve(s.binding, first, false)
        store.resolve(s.binding, second, true)
        assertEquals(0, store.flush(s))
        assertFalse("holdId" in writes.last())
        store.resolve(s.binding, writes.last().str("id"), false)
        assertTrue(dao.pending(s.binding).isEmpty())
        assertEquals("elsewhere", interruptedImports(dao.entries(s.binding), emptyList()).single().id)
    }

    @Test fun `retrying a bookmark rebinds the unsent removal and its revision without resurrecting the mark`() = runBlocking {
        val s = install()
        val snapshot = client.catalog(s)
        val mark = store.enqueue(s.binding, "e", "bookmark", jsonObject("""{"spine":1,"paragraph":2}"""))
        val removal = store.enqueue(s.binding, "e", "unbookmark", jsonObject("""{"bookmark":"$mark"}"""))
        respond = { MockResponse(409) }
        assertEquals(0, store.flush(s))
        store.install(s, snapshot.copy(items = snapshot.items.map { it.patch { put("bookmarksRevision", 9) } }))
        store.resolve(s.binding, mark, true)
        val retry = dao.pending(s.binding).first().id
        assertNotEquals(mark, retry)
        assertEquals(retry, dao.change(s.binding, removal)!!.body.str("bookmark"))
        assertTrue(dao.entry(s.binding, "e")!!.json.objects("bookmarks").isEmpty())
        respond = {
            if (writes.last().str("id") == retry) ok("""{"revision":10,"bookmark":"$retry"}""")
            else if (writes.last().str("bookmark") == retry) ok("""{"revision":11,"bookmark":"$retry"}""")
            else MockResponse(409)
        }
        assertEquals(2, PagehoundStore(h.db, client).flush(s))
        assertEquals(listOf(mark, retry, removal), writes.map { it.str("id") })
        assertEquals(listOf(6L, 9L, 10L), writes.map { it.long("base") })
        assertTrue(dao.entry(s.binding, "e")!!.confirmed.objects("bookmarks").isEmpty())
        assertTrue(dao.pending(s.binding).isEmpty())
    }

    @Test fun `discarding a rejected bookmark drops only the removal of that bookmark`() = runBlocking {
        val s = install()
        val mark = store.enqueue(s.binding, "e", "bookmark", jsonObject("""{"spine":1,"paragraph":2}"""))
        store.enqueue(s.binding, "e", "unbookmark", jsonObject("""{"bookmark":"$mark"}"""))
        val unrelated = store.enqueue(s.binding, "e", "unbookmark", jsonObject("""{"bookmark":"existing"}"""))
        respond = { MockResponse(409) }
        assertEquals(0, store.flush(s))
        store.resolve(s.binding, mark, false)
        assertEquals(unrelated, dao.pending(s.binding).single().id)
    }

    @Test fun `declining the second migration releases the first hold without advancing either place`() = runBlocking {
        val s = install()
        val fresh = client.catalog(s)
        store.install(s, fresh.copy(items = fresh.items.map { it.patch { put("place", jsonObject("""{"revision":0}""")) } }))
        store.enqueue(s.binding, "e", "import", jsonObject("""{"hold":true,"spine":1,"paragraph":2}"""))
        val second = store.enqueue(s.binding, "a", "import", jsonObject("""{"hold":false,"seconds":14}"""))
        respond = { if (writes.size == 1) ok("""{"revision":1}""") else MockResponse(409) }
        assertEquals(1, store.flush(s))
        assertEquals(1L, writes.last().long("otherBase"))
        store.install(s, fresh.copy(items = fresh.items.map { it.patch { put("migrationHeld", true) } }))
        store.resolve(s.binding, second, false)
        val release = dao.pending(s.binding).single().body
        assertEquals("release", release.str("action"))
        assertEquals(10L, release.long("base"))
        assertEquals(9L, release.long("otherBase"))
        assertFalse("seconds" in release)
        respond = { ok("""{"revision":10}""") }
        assertEquals(1, store.flush(s))
        assertEquals(5L, dao.entry(s.binding, "a")!!.json.obj("place")!!.long("seconds"))
        assertTrue(dao.entries(s.binding).none { it.json.bool("migrationHeld") })
    }

    @Test fun `a new login can release a discarded half import without moving either place`() = runBlocking {
        val s = install()
        val first = store.enqueue(s.binding, "e", "import", jsonObject("""{"hold":true,"spine":1}"""))
        store.enqueue(s.binding, "a", "import", jsonObject("""{"hold":false,"seconds":14}"""))
        assertEquals(first, dao.pending(s.binding).last().body.str("holdId"))
        respond = { if (it.target != "/v1/change") null else if (writes.size == 1)
            ok("""{"revision":10,"migrationHold":{"id":"$first","first":"e"}}""") else MockResponse(409) }
        assertEquals(1, store.flush(s))
        assertTrue(interruptedImports(dao.entries(s.binding), dao.pending(s.binding)).isEmpty())
        val stranded = dao.entries(s.binding).map { it.confirmed }
        store.clear(s.binding)
        client.signOut(s)
        val back = install()
        val snapshot = client.catalog(back)
        store.install(back, snapshot.copy(items = stranded))
        val hold = interruptedImports(dao.entries(back.binding), dao.pending(back.binding)).single()
        store.install(back, snapshot)
        failure(409) { store.endImport(h.db, back.binding, hold) }
        store.install(back, snapshot.copy(items = stranded))
        store.endImport(h.db, back.binding, hold)
        failure(409) { store.endImport(h.db, back.binding, hold) }
        val op = dao.pending(back.binding).single().body
        assertEquals("release", op.str("action"))
        assertEquals(first, op.str("holdId"))
        assertEquals(10L, op.long("otherBase"))
        assertFalse("seconds" in op || "spine" in op)
        respond = { ok("""{"revision":10}""") }
        assertEquals(1, store.flush(back))
        assertTrue(dao.entries(back.binding).none { it.confirmed.bool("migrationHeld") })
        assertEquals(5L, dao.entry(back.binding, "a")!!.json.obj("place")!!.long("seconds"))
    }

    @Test fun `reviewing an edit after separation rebuilds the pair but refuses a different original`() = runBlocking {
        val s = install()
        val fresh = client.catalog(s)
        val rating = store.enqueue(s.binding, "e", "rating", jsonObject("""{"stars":4}"""))
        val separated = fresh.copy(items = fresh.items.map { it.patch { put("pair", ""); put("pairRevision", 21) } })
        store.install(s, separated)
        assertNotNull(dao.change(s.binding, rating)?.error)
        store.resolve(s.binding, rating, true)
        val next = dao.pending(s.binding).single()
        assertNull(next.other)
        assertFalse("otherGeneration" in next.body)
        assertEquals(21L, next.body.long("pairRevision"))
        store.install(s, separated.copy(items = separated.items.map { it.patch { put("generation", "replacement") } }))
        failure(409) { store.resolve(s.binding, next.id, true) }
        store.resolve(s.binding, next.id, false)
        val place = store.enqueue(s.binding, "a", "place", jsonObject("""{"seconds":1}"""))
        store.install(s, fresh.copy(items = emptyList()))
        assertNotNull(dao.change(s.binding, place)?.error)
        store.resolve(s.binding, place, false)
        assertTrue(dao.pending(s.binding).isEmpty())
    }
}
