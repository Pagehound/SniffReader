package codes.noli.sniffreader.data.pagehound

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.SyncLine
import codes.noli.sniffreader.data.SyncResult
import codes.noli.sniffreader.listen.AudioStore
import codes.noli.sniffreader.listen.Voice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import codes.noli.sniffreader.data.Harness
import codes.noli.sniffreader.data.PlainBox
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PrivateLibrariesTest {
    private val h = Harness(nativeOnly = true)
    private val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val tls = HandshakeCertificates.Builder().heldCertificate(cert).addTrustedCertificate(cert.certificate).build()
    private val server = MockWebServer()
    private val http = OkHttpClient.Builder().sslSocketFactory(tls.sslSocketFactory(), tls.trustManager).build()
    private val client = PagehoundClient(http, h.accountData, PlainBox)
    private val dao = h.db.pagehound()
    private val store = PagehoundStore(h.db, client)
    private val service = Publishing(h.db, client)
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()
    private val identity = """"product":"Pagehound","version":1,"instance":"sample","generation":1"""
    private val shared = Destination("home", "Household", false)
    private val own = Destination("mine", "Private", true)
    private val libs = """[{"id":"home","name":"Household","visibility":"shared"},{"id":"mine","name":"Private","visibility":"private"}]"""
    private val options = """"upload":true,"uploadOptions":{"enabled":true,"destinations":$libs,"usedBytes":50,"quotaBytes":500,"defaultPrivate":false}"""
    private val ebook = """{"id":"e","kind":"epub","title":"Coast","generation":"t","library":"mine","libraryId":"mine",
        "visibility":"private","audienceRevision":1,"tracks":[],"pair":"a","pairRevision":7}"""
    private val audio = """{"id":"a","kind":"audio","generation":"v","library":"home","visibility":"shared",
        "audienceRevision":0,"tracks":[],"pair":"e","pairRevision":8}"""
    private val checked = """"files":["coast.epub"],"library":"mine","title":"Coast","author":"Sam","restoring":false,"existing":null"""
    private val suggested = """{"decisionId":"choice",$checked,"match":{"item":"a","library":"home","name":"Household",
        "title":"Coast","kind":"audio","author":"Sam","duplicate":false}}"""
    private val share = """{"decisionId":"move","library":"home","name":"Household","action":"share","canConfirm":true,
        "editions":[{"item":"e","kind":"epub","audienceRevision":1,"status":"ready"}]}"""
    @Volatile private var advertised = true
    @Volatile private var opted = false
    @Volatile private var intercept: (String) -> MockResponse? = { null }
    private val account get() = """$identity,"userId":"u","username":"reader","download":true,"metadata":true,"privateLibrariesV1":$opted,"libraries":""" +
        if (opted) "$libs,$options" else """[{"id":"home","name":"Household"}]"""
    private fun page(items: String, cursor: String = "null", removed: String = "[]") =
        """{$account,"snapshot":"live","collections":[],"cursor":$cursor,"removed":$removed,"items":[$items]}"""
    private fun ok(body: String) = MockResponse(200, body = body)
    @Before fun start() {
        server.useHttps(tls.sslSocketFactory())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body?.utf8().orEmpty()
                val path = request.target
                requests += path to body
                intercept(path)?.let { return it }
                when (path) {
                    "/v1/session", "/v1/session/capabilities" -> opted = body.contains("privateLibrariesV1")
                }
                return when (path) {
                    "/v1/info" -> ok("""{$identity,"privateLibrariesV1":$advertised}""")
                    "/v1/session" -> ok("""{$account,"preview":true,"accessToken":"preview"}""")
                    "/v1/session/capabilities", "/v1/me" -> ok("{$account}")
                    "/v1/activate", "/v1/refresh" -> ok("""{$account,"accessToken":"active","refreshToken":"next"}""")
                    "/v1/catalog" -> ok(page(if (opted) "$ebook,$audio" else audio.replace(""""pair":"e"""",""""pair":null""")))
                    "/v1/catalog?since=live" -> ok(page(""))
                    "/v1/uploads" -> ok("""{"id":"staged"}""")
                    "/v1/uploads/staged/chunk/0", "/v1/uploads/staged/cancel" -> MockResponse(204)
                    "/v1/uploads/staged/check" -> ok("{$checked}")
                    "/v1/uploads/staged/review" -> ok(suggested)
                    "/v1/uploads/staged/publish" -> ok("""{"item":"e"}""")
                    "/v1/sharing/e" -> ok("""{"actions":["share","delete_private"]}""")
                    "/v1/sharing/preview" -> ok(share)
                    "/v1/sharing/confirm" -> ok("""{"action":"share","library":"home","items":["e"],"skipped":[]}""")
                    else -> MockResponse(404)
                }
            }
        }
        server.start()
    }
    @After fun stop() { server.close(); h.close() }

    private suspend fun install(): PagehoundSession {
        val s = client.signIn(server.url("/").toString(), "reader", "test")
        val page = client.catalog(s)
        client.activate(s)
        store.install(s, page)
        return s
    }

    @Test fun namedLibrariesComeFromThisLoginsCatalogEvenWhenEmpty() = runBlocking {
        val s = install()
        val snapshot = checkNotNull(dao.snapshot(s.binding))
        assertEquals(mapOf("home" to "Household"), snapshot.sharedLibraries(s))
        assertTrue(snapshot.sharedLibraries(s.copy(login = "other")).isEmpty())
        assertTrue(snapshot.sharedLibraries(s.copy(binding = "other")).isEmpty())
        assertTrue(snapshot.sharedLibraries(s.copy(privateLibrariesV1 = false)).isEmpty())
        val old = snapshot.copy(libraries = """[{"id":"empty","name":"No books yet"}]""")
        assertEquals(mapOf("empty" to "No books yet"), old.sharedLibraries(s.copy(privateLibrariesV1 = false)))
        assertTrue(old.sharedLibraries(s).isEmpty())
    }

    @Test fun oldServerDoesNotReplayAnUncertainPublish() = runBlocking {
        advertised = false
        intercept = { path -> when (path) {
            "/v1/session" -> ok("""{$account,"upload":true,"preview":true,"accessToken":"preview"}""")
            "/v1/activate" -> ok("""{$account,"upload":true,"accessToken":"active","refreshToken":"next"}""")
            "/v1/uploads/staged/publish" -> MockResponse(503)
            else -> null
        } }
        val s = install()
        val draft = Draft("staged", listOf("coast.epub"), jsonObject("{$checked}"))
        suspend fun publish() = service.legacyPublish(s, draft, shared, "Coast", "Sam")
        assertTrue(runCatching { publish() }.exceptionOrNull() is IOException)
        val restarted = Publishing(h.db, client)
        val pending = checkNotNull(restarted.pending(s))
        assertTrue(pending.legacy)
        assertTrue(runCatching { restarted.confirm(s, pending) }.isFailure)
        assertTrue(runCatching { publish() }.isFailure)
        assertTrue(runCatching { restarted.checkLegacy(s, pending) { false } }.isFailure)
        assertEquals(pending, restarted.pending(s))
        restarted.checkLegacy(s, pending) { true }
        assertNull(restarted.pending(s))
        assertEquals(1, requests.count { it.first.endsWith("/publish") })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun reconnectAndHostedRetryKeepARealFolderFailureVisible() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sounds = AudioStore(context, h.root.resolve("audio"), h.audio, h.absClient, h.accounts, h.absAccounts,
            h.files, h.dao, h.queue) { h.settings.listening().auto }
        val voice = Voice(context, this, h.dao, h.audio, h.accounts, h.absAccounts, h.listening, sounds, h.settings)
        val positions = NativePositions(h.db, client, store, h.accounts, h.queue)
        val media = NativeMedia(h.db, client, h.accounts, h.files)
        val catalog = NativeCatalog(h.db, client, h.files, media, positions).also { it.store = store }
        val library = PagehoundLibrary(h.db, h.accounts, client, store, catalog,
            LegacyImport(h.db, h.files, store), positions, sounds, voice, h.queue) {}
        h.library.native = library
        advertised = false
        val old = install()
        assertTrue(h.library.useFolder("tree:Books"))
        advertised = true
        intercept = { if (it == "/v1/session/capabilities") MockResponse(403) else null }
        assertEquals(SyncResult.SIGN_IN_AGAIN, h.library.sync())
        assertEquals(SyncLine.SignInAgain, h.library.library.first().line)
        val hash = "a".repeat(64)
        val track = jsonObject("""{"path":"/v1/files/1","seconds":20,"bytes":100,"sha256":"$hash"}""")
        val start = jsonObject("""{"revision":0,"seconds":0,"finished":false}""")
        val text = JsonObject(jsonObject(ebook) + ("place" to start))
        val recording = kotlinx.serialization.json.buildJsonObject {
            jsonObject(audio).forEach { (key, value) -> put(key, value) }
            put("place", start)
            put("tracks", kotlinx.serialization.json.JsonArray(listOf(track)))
            put("generation", NativeMedia.generation(listOf(hash)))
        }
        intercept = { if (it == "/v1/catalog") ok(page("$text,$recording")) else null }
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            library.connect(library.preview(old.server, "reader", "test"))
        } finally {
            Dispatchers.resetMain()
        }
        assertTrue(client.current()!!.privateLibrariesEnabled)
        assertEquals(old.binding, client.current()!!.binding)
        assertNotEquals(SyncLine.SignInAgain, h.library.library.first().line)
        h.folder.unreadable = true
        intercept = { if (it.startsWith("/v1/catalog")) MockResponse(503) else null }
        assertEquals(SyncResult.FAILED, h.library.sync())
        assertEquals(SyncLine.PagehoundFailed, h.library.library.first().line)
        intercept = { null }
        // What a sync begins finds the lock free, so it can never hold up a sign-out.
        var free = false
        library.synced = { free = runBlocking { kotlinx.coroutines.withTimeoutOrNull(5_000) { library.recover(); true } } == true }
        assertEquals(SyncResult.OK, h.library.syncHosted(old.binding))
        assertTrue(free)
        assertEquals(SyncLine.FolderUnreadable, h.library.library.first().line)

        // A second failed request shouldn't hide a retry in progress or a full disk.
        h.folder.unreadable = false
        h.folder.put("local.epub", codes.noli.sniffreader.data.epub("Local"))
        h.freeBytes = 1000
        server.close()
        assertEquals(SyncResult.OFFLINE, h.library.syncHosted(old.binding))
        assertEquals(SyncLine.Offline, h.library.library.first().line)
        h.folder.beforeList = { assertEquals(SyncLine.Checking, h.library.library.first().line) }
        assertEquals(SyncResult.OFFLINE, h.library.sync())
        assertEquals(SyncLine.NoSpace, h.library.library.first().line)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun signingOutDoesNotWaitForAWaveform() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sounds = AudioStore(context, h.root.resolve("audio"), h.audio, h.absClient, h.accounts, h.absAccounts,
            h.files, h.dao, h.queue) { h.settings.listening().auto }
        val voice = Voice(context, this, h.dao, h.audio, h.accounts, h.absAccounts, h.listening, sounds, h.settings)
        val positions = NativePositions(h.db, client, store, h.accounts, h.queue)
        val waves = NativeWaveforms(h.db, client, h.accounts, h.files)
        val catalog = NativeCatalog(h.db, client, h.files, NativeMedia(h.db, client, h.accounts, h.files), positions)
            .also { it.store = store; it.removeWaveforms = waves::remove }
        val library = PagehoundLibrary(h.db, h.accounts, client, store, catalog,
            LegacyImport(h.db, h.files, store), positions, sounds, voice, h.queue) {}
        val s = install()
        val account = checkNotNull(h.accounts.current())
        val generation = "a".repeat(64)
        val entry = checkNotNull(dao.entry(s.binding, "a"))
        dao.putEntries(listOf(entry.copy(data = JsonObject(entry.confirmed + jsonObject("""{"generation":"$generation","waveform":"/v1/waveforms/a"}""")).toString())))
        h.audio.insert(codes.noli.sniffreader.data.local.RecordingEntity(account.key, entry.audioId, entry.bookId, "Coast", "", "", null, "", null, null, null,
            1.0, "", "", 1, 1, 1, audio = codes.noli.sniffreader.data.local.DownloadState.READY))
        val began = java.util.concurrent.CountDownLatch(1)
        val go = java.util.concurrent.CountDownLatch(1)
        intercept = { path ->
            if (path != "/v1/waveforms/a") null
            else { began.countDown(); go.await(20, java.util.concurrent.TimeUnit.SECONDS); ok("""{"version":1,"generation":"$generation","count":3,"levels":"AQID"}""") }
        }
        val pass = async(Dispatchers.IO) { waves.keep() }
        kotlinx.coroutines.withContext(Dispatchers.IO) { assertTrue(began.await(20, java.util.concurrent.TimeUnit.SECONDS)) }
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            assertEquals(true, kotlinx.coroutines.withTimeoutOrNull(10_000) { library.signOut(discard = true) })
        } finally {
            Dispatchers.resetMain()
            go.countDown()
        }
        pass.await()
        assertTrue(waves.shapes.value.isEmpty())
        assertFalse(h.files.waveform(account, entry.bookId, generation).exists())
    }

    @Test fun preDeviceLoginCanReconnectWithoutDiscardingTheOfflineShelf() = runBlocking {
        advertised = false
        val old = install()
        val place = store.enqueue(old.binding, "a", "place", jsonObject("""{"seconds":5}"""))
        val book = checkNotNull(dao.entry(old.binding, "a"))
        advertised = true
        intercept = { if (it == "/v1/session/capabilities") MockResponse(403) else null }
        assertNull(client.negotiate(old))
        assertEquals(old, client.current())
        assertEquals(book, dao.entry(old.binding, "a"))
        assertNotNull(dao.change(old.binding, place))
        val fresh = install()
        assertEquals(old.binding, fresh.binding)
        assertNotEquals(old.login, fresh.login)
        assertTrue(fresh.privateLibrariesEnabled)
        assertEquals(book.bookId, dao.entry(fresh.binding, "a")!!.bookId)
        assertNotNull(dao.change(fresh.binding, place))
    }

    @Test fun onlyForbiddenCapabilityUpgradeAsksForAnotherLogin() = runBlocking {
        advertised = false
        val old = install()
        advertised = true
        intercept = { if (it == "/v1/info") MockResponse(403) else null }
        assertEquals(403, (runCatching { client.negotiate(old) }.exceptionOrNull() as PagehoundError).code)
        intercept = { if (it == "/v1/session/capabilities") MockResponse(503) else null }
        assertEquals(503, (runCatching { client.negotiate(old) }.exceptionOrNull() as PagehoundError).code)
        assertEquals(old, client.current())
    }

    @Test fun upgradeDiscardsOldCursorAndHoldsOldEditsWithoutLosingPlaces() = runBlocking {
        advertised = false
        val old = install()
        assertFalse(requests.single { it.first == "/v1/session" }.second.contains("capabilities"))
        assertEquals(old, client.negotiate(old))
        assertFalse(requests.any { it.first.contains("capabilities") })
        val id = dao.entry(old.binding, "a")!!.bookId
        val note = store.enqueue(old.binding, "a", "bookmark", jsonObject("""{"seconds":3}"""))
        val place = store.enqueue(old.binding, "a", "place", jsonObject("""{"seconds":5}"""))
        advertised = true
        val current = checkNotNull(client.negotiate(old))
        assertTrue(current.privateLibrariesV1)
        assertEquals(old.login, current.login)
        assertEquals(old.binding, current.binding)
        assertEquals(current, client.current())
        assertEquals(listOf("privateLibrariesV1"), jsonObject(requests.last().second).strings("capabilities"))
        store.install(current, store.catalog(current))
        assertEquals("/v1/catalog", requests.last().first)
        assertEquals(id, dao.entry(current.binding, "a")!!.bookId)
        assertNull(dao.change(current.binding, note)!!.error)
        assertNotNull(dao.change(current.binding, place)!!.error)
        assertTrue(runCatching { store.catalog(old) }.isFailure)
        val restarted = PagehoundClient(http, h.accountData, PlainBox)
        val fresh = PagehoundStore(h.db, restarted).catalog(current)
        assertEquals("/v1/catalog?since=live", requests.last().first)
        assertTrue(restarted.current()!!.privateLibrariesV1)
        assertEquals(2, fresh.items.size)
    }

    @Test fun revocationWhilePagingReplacesAllStagedRowsAndNeverOverlaysTheMissingEdition() = runBlocking {
        val s = install()
        val id = store.enqueue(s.binding, "a", "place", jsonObject("""{"seconds":5}"""))
        intercept = { path -> when (path) {
            "/v1/catalog?since=live" -> ok(page(ebook.replace("Coast","Staged"), "\"next\""))
            "/v1/catalog?since=live&cursor=next" -> MockResponse(410)
            "/v1/catalog" -> ok(page(ebook.replace(""""pair":"a"""",""""pair":null""")))
            else -> null
        } }
        store.install(s, store.catalog(s))
        assertEquals("Coast", dao.entries(s.binding).single().json.str("title"))
        assertNotNull(dao.change(s.binding, id)!!.error)
        assertEquals(0, store.flush(s))
        assertFalse(requests.any { it.first == "/v1/change" })
    }

    @Test fun promotionRetainsThePlaceAndPairButCannotPublishPrivateMetadata() = runBlocking {
        val s = install()
        val key = s.binding
        val old = dao.entry(key, "e")!!
        val place = store.enqueue(key, "a", "place", jsonObject("""{"seconds":11}"""))
        val edit = store.enqueue(key, "e", "metadata", jsonObject("""{"title":"Confidential"}"""))
        val split = store.enqueue(key, "e", "separate", jsonObject("""{"other":"a"}"""))
        assertEquals(0L, dao.change(key, split)!!.wire.integer("otherAudienceRevision"))
        assertEquals(1L, dao.change(key, edit)!!.wire.integer("audienceRevision"))
        val before = dao.change(key, place)!!
        assertFalse("audienceRevision" in before.wire)
        val original = client.catalog(s)
        val promoted = original.items.map {
            if (it.str("id") == "a") it else it.patch {
                put("visibility", "shared"); put("library", "home"); put("libraryId", "home"); put("audienceRevision", 2)
            }
        }
        store.install(s, original.copy(items = promoted))
        assertEquals(before, dao.change(key, place))
        assertNotNull(dao.change(key, edit)!!.error)
        assertNotNull(dao.change(key, split)!!.error)
        val now = dao.entry(key, "e")!!
        assertEquals("Coast", now.json.str("title"))
        assertEquals(old.bookId, now.bookId)
        assertEquals(old.json.str("_mapLibrary"), now.json.str("_mapLibrary"))
        assertEquals("a", now.json.str("pair"))
    }

    @Test fun changedDestinationUsesTheSameDraftAndAReviewedSharePreservesThePrivateRequest() = runBlocking {
        val s = install()
        val draft = service.stage(s, own, listOf(UploadFile("coast.epub", 4) { "book".byteInputStream() })) {}
        intercept = { path -> if (path.endsWith("/review"))
            ok("""{"decisionId":"direct",${checked.replace("mine", "home")},"match":null}""") else null }
        val direct = service.review(s, draft, shared, "Coast", "Sam")
        assertEquals("home", uploadDecision(direct, shared, "publish", "Add").body.str("library"))
        intercept = { null }
        val final = service.review(s, direct, own, "Coast", "Sam")
        val share = uploadDecision(final, own, "share", "Share with Household")
        assertEquals("mine", share.body.str("library"))
        assertEquals("choice", share.body.str("decisionId"))
        assertEquals("share", share.body.str("action"))
        val duplicate = final.copy(details = jsonObject(suggested.replace("""duplicate":false""", """duplicate":true""")))
        assertTrue(runCatching { uploadDecision(duplicate, own, "share", "Share") }.isFailure)
        assertEquals("open_shared", uploadDecision(duplicate, own, "open_shared", "Open").body.str("action"))
        service.cancel(s, final.id)
        assertEquals(1, requests.count { "/chunk/" in it.first })
        assertEquals(1, requests.count { it.first.endsWith("/cancel") })
        assertFalse(requests.any { it.first.endsWith("/publish") })
    }

    @Test fun destinationRevocationAndRenameCannotRetargetAStagedBook() = runBlocking {
        val s = install()
        val draft = service.stage(s, own, listOf(UploadFile("coast.epub", 4) { "book".byteInputStream() })) {}
        val paused = account.replace(options, """"upload":true,"uploadOptions":{"defaultPrivate":true,
            "usedBytes":50,"quotaBytes":500,"enabled":true,
            "destinations":[{"id":"home","name":"Household","visibility":"shared"}]}""")
        intercept = { path -> when {
            path == "/v1/me" -> ok("{$paused}")
            path.endsWith("/review") -> ok("""{"decisionId":"move",${checked.replace("mine", "home")},
                "destination":{"id":"home","name":"Different audience","visibility":"shared"}}""")
            else -> null
        } }
        val options = client.permissions(s).uploadOptions!!
        assertEquals(listOf(shared), options.destinations)
        assertNull(options.initial(false, null))
        assertNull(options.initial(false, "Household"))
        assertNull(options.initial(false, "Gone"))
        for (destination in listOf(own, shared)) {
            val error = runCatching { service.review(s, draft, destination, "Coast", "Sam") }.exceptionOrNull()
            assertEquals(403, (error as PagehoundError).code)
        }
        assertEquals(1, requests.count { it.first.endsWith("/review") })
        assertFalse(requests.any { it.first.endsWith("/publish") })
        assertNull(service.pending(s))
    }

    @Test fun reviewCannotMoveAnOfflineFinishOrResetToAnotherCompanion() = runBlocking {
        val s = install()
        val before = client.catalog(s)
        val replacement = jsonObject(audio).patch { put("id", "new"); put("pairRevision", 33) }
        val old = jsonObject(audio).patch { put("pair", "") }
        for (action in listOf("finish", "reset")) {
            store.install(s, before)
            val id = store.enqueue(s.binding, "e", "place", jsonObject("""{"action":"$action"}"""))
            val current = jsonObject(ebook).patch { put("pair", "new"); put("pairRevision", 44) }
            store.install(s, before.copy(items = listOf(current, old, replacement)))
            val held = dao.change(s.binding, id)!!
            assertNotNull(held.error)
            assertEquals("a", held.other)
            assertFalse(held.sameDestination(dao.entry(s.binding, "e"), dao.entry(s.binding, "new")))
            assertEquals(409, (runCatching { store.resolve(s.binding, id, true) }.exceptionOrNull() as PagehoundError).code)
            assertEquals(held, dao.change(s.binding, id))
            assertEquals(0, store.flush(s))
            store.resolve(s.binding, id, false)
        }
        assertFalse(requests.any { it.first == "/v1/change" })
    }

    @Test fun freshSingleEditionWritesDoNotInventACompanionOrFollowItOnReturn() = runBlocking {
        val s = install()
        val pair = client.catalog(s)
        val audible = jsonObject(audio).patch { put("pair", "") }
        store.install(s, pair.copy(items = listOf(audible)))
        val ids = listOf(
            store.enqueue(s.binding, "a", "place", jsonObject("""{"seconds":5}""")),
            store.enqueue(s.binding, "a", "rating", jsonObject("""{"stars":4}""")),
        )
        for (id in ids) {
            val op = dao.change(s.binding, id)!!
            assertNull(op.other)
            assertFalse("otherBase" in op.wire || "otherGeneration" in op.wire)
        }
        store.install(s, pair)
        for (id in ids) assertNotNull(dao.change(s.binding, id)!!.error)
        assertEquals(0, store.flush(s))
        assertFalse(requests.any { it.first == "/v1/change" })
    }

    @Test fun undoingAnOfflineSplitRejoinsTheSamePrivateAndSharedEditionsImmediately() = runBlocking {
        val s = install()
        val fields = jsonObject("""{"other":"a"}""")
        store.enqueue(s.binding, "e", "separate", fields)
        assertTrue(dao.entry(s.binding, "a")!!.json.str("pair").isEmpty())
        val undo = store.enqueue(s.binding, "e", "join", fields)
        assertFalse(dao.change(s.binding, undo)!!.replacesPair)
        assertEquals("e", dao.entry(s.binding, "a")!!.json.str("pair"))
        assertEquals("a", dao.entry(s.binding, "e")!!.json.str("pair"))
        assertFalse(requests.any { it.first == "/v1/change" })
    }

    @Test fun duplicateMoveBackDoesNotMaskAStaleReview() = runBlocking {
        val s = install()
        intercept = { path -> if (path == "/v1/sharing/preview") MockResponse(409) else null }
        val conflict = runCatching { service.preview(s, listOf("a"), "move_back", null) }.exceptionOrNull()
        assertTrue(conflict is AlreadyPrivate)
        val stale = runCatching { service.preview(s, listOf("e"), "share", shared) }.exceptionOrNull()
        assertEquals(409, (stale as PagehoundError).code)
        assertNull(service.pending(s))
    }

    @Test fun personalReplacementWaitsForAllAffectedCompanionsAndDoesNotRetargetPendingPlaces() = runBlocking {
        val s = install()
        val before = client.catalog(s)
        val next = jsonObject(ebook).patch { put("id", "next"); put("pair", "") }
        store.install(s, before.copy(items = before.items + next))
        val id = store.enqueue(s.binding, "next", "join", jsonObject("""{"other":"a","otherBase":8}"""))
        val op = dao.change(s.binding, id)!!
        assertTrue(op.replacesPair)
        assertFalse("_replacePair" in op.wire)
        assertEquals(1L, op.wire.integer("audienceRevision"))
        assertEquals(0L, op.wire.integer("otherAudienceRevision"))
        assertEquals("e", dao.entry(s.binding, "a")!!.json.str("pair"))
        assertEquals("", dao.entry(s.binding, "next")!!.json.str("pair"))
        val place = store.enqueue(s.binding, "a", "place", jsonObject("""{"action":"finish"}"""))
        intercept = { path -> if (path == "/v1/change") ok("""{"revision":13,"otherRevision":14}""") else null }
        assertEquals(1, store.flush(s))
        assertEquals("e", dao.entry(s.binding, "a")!!.confirmed.str("pair"))
        store.install(s, before.copy(items = listOf(jsonObject(ebook).patch { put("pair", "") },
            jsonObject(audio).patch { put("pair", "next"); put("pairRevision", 14) },
            next.patch { put("pair", "a"); put("pairRevision", 13) })))
        assertNotNull(dao.change(s.binding, place)!!.error)
        assertEquals(0, store.flush(s))
    }

    @Test fun analysisNeedsBothAudienceRevisionsEvenWhenThePairIsUnchanged() = runBlocking {
        val s = install()
        val before = client.catalog(s)
        val id = store.enqueue(s.binding, "a", "analysis", jsonObject("""{"action":"start"}"""))
        val wire = dao.change(s.binding, id)!!.wire
        assertEquals(0L, wire.integer("audienceRevision"))
        assertEquals(1L, wire.integer("otherAudienceRevision"))
        val promoted = jsonObject(ebook).patch {
            put("visibility", "shared"); put("library", "home"); put("libraryId", "home"); put("audienceRevision", 2)
        }
        store.install(s, before.copy(items = listOf(promoted, jsonObject(audio))))
        assertNotNull(dao.change(s.binding, id)!!.error)
        assertEquals(0, store.flush(s))
    }

    @Test fun negotiationBeforeActivationKeepsContributionButHidesPrivateActions() = runBlocking {
        val s = install()
        val disabled = account.replace(options, """"upload":true,"uploadOptions":{"enabled":false,
            "defaultPrivate":false,"usedBytes":0,"destinations":[{"id":"home","name":"Household","visibility":"shared"}]}""")
        intercept = { if (it == "/v1/me") ok("{$disabled}") else null }
        val live = client.permissions(s)
        assertTrue(live.privateLibrariesV1)
        assertFalse(live.privateLibrariesEnabled)
        assertEquals(shared, live.uploadOptions!!.initial(false, null))
        assertTrue(runCatching { service.actions(s, "e") }.isFailure)
        assertFalse(requests.any { it.first.contains("/v1/sharing/") })
    }

    @Test fun readableSharedDuplicateIsOfferedToAPrivateOnlyUploader() = runBlocking {
        val s = install()
        assertTrue(s.privateLibrariesEnabled)
        val onlyPrivate = account.replace(options, """"upload":true,"uploadOptions":{"enabled":true,
            "defaultPrivate":true,"usedBytes":0,"destinations":[{"id":"mine","name":"Private","visibility":"private"}]}""")
        var duplicate = true
        intercept = { path -> when {
            path == "/v1/me" -> ok("{$onlyPrivate}")
            path.endsWith("/review") -> ok(if (duplicate) suggested.replace("false}", "true}") else suggested)
            else -> null
        } }
        val live = client.permissions(s)
        assertTrue(live.privateLibrariesEnabled)
        assertEquals(listOf(own), live.uploadOptions!!.destinations)
        val draft = service.stage(live, own, listOf(UploadFile("coast.epub", 4) { "book".byteInputStream() })) {}
        val review = service.review(live, draft, own, " Coast ", " Sam ")
        val metadata = jsonObject(requests.last().second)
        assertEquals("Coast", metadata.str("title"))
        assertEquals("Sam", metadata.str("author"))
        for (action in listOf("keep_private", "open_shared"))
            assertEquals(action, uploadDecision(review, own, action, action).body.str("action"))
        assertTrue(runCatching { uploadDecision(review, own, "share", "Share") }.isFailure)
        duplicate = false
        assertTrue(runCatching { service.review(live, draft, own, "Coast", "Sam") }.isFailure)
        assertFalse(requests.any { it.first.endsWith("/publish") })
    }

    @Test fun privateUploadAndShareRecoverOnlyByExactExplicitRetry() = runBlocking {
        val s = install()
        assertEquals(shared, s.uploadOptions!!.initial(false, null))
        assertEquals(own, s.uploadOptions.initial(true, null))
        val draft = service.stage(s, own, listOf(UploadFile("coast.epub", 4) { "book".byteInputStream() })) {}
        val review = service.review(s, draft, own, "Coast", "Sam")
        assertTrue(runCatching { uploadDecision(review, shared, "publish", "Publish") }.isFailure)
        assertTrue(runCatching { uploadDecision(review, own, "open_shared", "Open") }.isFailure)
        val keep = uploadDecision(review, own, "keep_private", "Keep private")
        intercept = { if (it.endsWith("/publish")) MockResponse(503) else null }
        assertTrue(runCatching { service.confirm(s, keep) }.exceptionOrNull() is IOException)
        val restarted = Publishing(h.db, client)
        assertEquals(keep, restarted.pending(s))
        assertNull(restarted.pending(s.copy(login = "other")))
        assertTrue(runCatching { restarted.confirm(s, uploadDecision(review, own, "share", "Share")) }.isFailure)
        intercept = { null }
        assertEquals("e", restarted.confirm(s, keep))
        assertEquals(listOf(keep.body.toString(), keep.body.toString()), requests.filter { it.first.endsWith("/publish") }.map { it.second })
        assertNull(restarted.pending(s))
        assertTrue("share" in restarted.actions(s, "e"))
        val move = sharingDecision(restarted.preview(s, listOf("e"), "share", shared), "Share with Household")
        intercept = { if (it.endsWith("/confirm")) MockResponse(409) else null }
        assertTrue(runCatching { restarted.confirm(s, move) }.isFailure)
        assertNull(restarted.pending(s))
        assertEquals(1, requests.count { it.first.endsWith("/confirm") })
    }
}
