package codes.noli.sniffreader.data.pagehound

import androidx.datastore.preferences.core.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.Ahead
import codes.noli.sniffreader.data.Arranged
import codes.noli.sniffreader.data.BookWords
import codes.noli.sniffreader.data.Ears
import codes.noli.sniffreader.data.Harness
import codes.noli.sniffreader.data.ListeningSync
import codes.noli.sniffreader.data.PlainBox
import codes.noli.sniffreader.data.ProgressSync
import codes.noli.sniffreader.data.Texts
import codes.noli.sniffreader.data.Together
import codes.noli.sniffreader.data.account.AbsAccountStore
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.account.LibraryPrefs
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.target
import codes.noli.sniffreader.data.remote.AbsClient
import codes.noli.sniffreader.data.remote.CwaClient
import codes.noli.sniffreader.domain.AnalysisAction
import codes.noli.sniffreader.domain.AnalysisMode
import codes.noli.sniffreader.domain.BookText
import codes.noli.sniffreader.domain.ChapterSpot
import codes.noli.sniffreader.domain.ChapterText
import codes.noli.sniffreader.domain.Follow
import codes.noli.sniffreader.domain.FollowedPages
import codes.noli.sniffreader.domain.FollowedVoice
import codes.noli.sniffreader.domain.Following
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.ProgressRules
import codes.noli.sniffreader.domain.ServerRecord
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.data.ListeningPoint
import codes.noli.sniffreader.data.OpenAt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic equivalents of the Pagehound text.rs token vectors and catalog.rs block boundary. */
@RunWith(AndroidJUnit4::class)
class NativeMapsTest {
    private val h = Harness()
    private val s = PagehoundSession("https://maps.invalid", "dev", "dev", "instance", 1, "binding", true, false, false, false)
    private val accounts = AccountStore(h.accountData, PlainBox, nativeOnly = true)
    private lateinit var account: Account
    private val id = PAGEHOUND_IDS + 1
    private val book = BookText(listOf("Élaine’s coﬀee 27, don't! a’b’c.", "",
        ChapterText.Chapter("<html><body><p>Mo<em>on</em></p><p>rise<br/>now</p></body></html>").plain))
    private val ebookGeneration = "d02f2d523b21e1eb4d578a3798421a63dd699d0ed3c9ab0269e6f259cba29180"
    private val audioGeneration = "40e2d2e83a9b126bd8ae5b1432ffcf02a9b8ce501040c3cd909b413ddee43f22"
    private val one = "8f069c03782498b4ace57fbc5afe0de203799548c7870a5ca275c7cb64826b73"
    private val two = "93b1e021c52a814a8c137910c91ea1b93bb2f150dcbce9f70a9a88237cd8e3d8"
    private val tracks = """[{"sha256":"$one","bytes":524289,"seconds":10.25,"offset":0},
        {"sha256":"$two","bytes":5,"seconds":37.5,"offset":10.25}]"""
    private val map = """{"id":"good","version":1,"ebook":"e","audio":"a",
        "ebookGeneration":"$ebookGeneration","audioGeneration":"$audioGeneration","tracks":$tracks,
        "spine":[{"words":6,"sha256":"8328cc774afaff96cfffc9fdc4ff6e72666b7787ab32f5b8d30241663887c6b1"},
        {"words":0,"sha256":"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"},
        {"words":3,"sha256":"4741657fdd8d78f21588fd55d6e980aa89186c0930ec344fd690dc084c89dfd3"}],
        "anchors":[[500,0,0,0],[900,1,0,0],[1400,3,0,0],[10250,6,2,0],[11100,7,2,1],[12400,8,2,2]],
        "gaps":[[0,500],[1401,10250],[12401,47750]]}"""
    private val common = """"pairRevision":7,"follow":"ask","followRevision":3,"library":"public","mapId":"good","canDownload":true"""
    private val ebook = PagehoundEntry(s.binding, "e", id,
        """{$common,"id":"e","kind":"epub","pair":"a","generation":"$ebookGeneration",
        "tracks":[{"bytes":4,"sha256":"84539294cb773e110a0bc7d1ce7ec9adf46c7e508bced0bb69c5495d198be8a3"}]}""")
    private val audio = PagehoundEntry(s.binding, "a", -id - 1,
        """{$common,"id":"a","kind":"audio","pair":"e","generation":"$audioGeneration",
        "tracks":${tracks.replace("{", """{"path":"/v1/files/a/1",""")}}""")

    @Volatile private var reply = map
    @Volatile private var status = 200
    private var downloads = 0
    private val client = PagehoundClient(OkHttpClient.Builder().addInterceptor { chain ->
        if (chain.request().url.encodedPath == "/v1/change") return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("receipt").code(200)
                .body("""{"revision":10}""".toResponseBody()).build()
        check(chain.request().url.encodedPath.startsWith("/v1/maps/"))
        downloads++
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("fixture").code(status)
            .body(reply.toResponseBody()).build()
    }.build(), h.accountData, PlainBox)
    private var stamp: String? = "cached"
    private var audioChecks = 0
    private var afterText: suspend () -> Unit = {}
    private fun maps() = NativeMaps(h.db, client, accounts, h.files, { afterText(); book }, { audioChecks++; "cached" }, { stamp })
        .also { it.canInstall = { true } }
    private val maps = maps()
    private val ears = Ears { _, _, _ -> error("Hosted media reached speech recognition") }
    private val texts = object : Texts {
        override suspend fun <T> of(bookId: Long, use: suspend (BookWords) -> T): T? = error("Unexpected local analysis")
    }
    private val together = Together(h.dao, h.audio, accounts, h.progress, h.listening, ears, texts,
        { Places.TOGETHER }, h.queue::push).also { it.native = maps }
    private suspend fun recording() = h.audio.recording(account.key, audio.audioId)!!

    private suspend fun session(value: PagehoundSession) {
        h.accountData.edit { p ->
            LibraryPrefs.make(p)
            p[PagehoundClient.SESSION] = Json.encodeToString(PagehoundSession.serializer(), value)
        }
    }

    @Before fun setUp() = runBlocking {
        session(s)
        account = accounts.current()!!
        h.db.pagehound().putEntries(listOf(ebook, audio))
        h.files.epub(account, id).writeText("epub")
        h.dao.insertBook(BookEntity(account.key, id, "e", "Fixture", "fixture", "Dev", null, 1,
            lastModified = ebookGeneration, downloadState = DownloadState.READY))
        h.audio.insert(RecordingEntity(account.key, audio.audioId, id, "Fixture", "Dev", "Reader", null,
            "", null, null, "fr", 47.75, "", NativeMedia.files(audio), 1, 1, 1, audio = DownloadState.READY,
            analysisMode = AnalysisMode.REQUESTED))
    }
    @After fun close() = h.close()

    /** Use the installed, fingerprinted map, with both transports unavailable after installation. */
    private inner class Offline {
        private val offline = OkHttpClient.Builder().addInterceptor { error("Unexpected legacy request") }.build()
        private val abs = AbsAccountStore(h.accountData, PlainBox, nativeOnly = true)
        private val dao = h.db.pagehound()
        private val store = PagehoundStore(h.db, client)
        private val words = object : BookWords {
            override val text = book
            override val checksum = "fixture"
            override suspend fun word(place: Place) = jsonObject(place.locatorJson).long("index").toInt()
            override suspend fun place(word: Int) = Place(
                """{"href":"book.xhtml","index":$word,"text":{"highlight":"word $word"}}""",
                book.chapterOf(word) + 1, word / 10.0)
            override suspend fun spot(word: Int) = error("unused")
            override suspend fun word(record: ServerRecord) = error("unused")
            override suspend fun words(chapter: Int, first: ChapterSpot?, last: ChapterSpot?) = IntRange.EMPTY
        }
        private fun positions() = NativePositions(h.db, client, store, accounts, h.queue).also {
            it.maps = maps
            it.texts = object : Texts {
                override suspend fun <T> of(bookId: Long, use: suspend (BookWords) -> T) = use(words)
            }
        }
        var places = positions()
        val progress = ProgressSync(h.dao, CwaClient(offline), accounts, h.queue::push).also { it.native = places }
        val listening = ListeningSync(h.audio, AbsClient(offline, abs), accounts, abs, progress, h.queue::pushListening, { true })
            .also { it.native = places }
        val pair = Together(h.dao, h.audio, accounts, progress, listening, ears, places.texts!!,
            { Places.APART }, h.queue::push).also { it.native = maps }

        fun restart() {
            places = positions()
            progress.native = places
            listening.native = places
        }

        suspend fun catalog(
            reading: Int = 1, listening: Int = 4, seconds: Double = 0.5,
            tied: Boolean = true, preference: String = "together", mapId: String = "good",
            pageTime: Long = 0, audioTime: Long = 0, manual: Boolean = false,
        ) {
            fun row(e: PagehoundEntry, place: String) = e.confirmed.patch {
                if (manual) put("progressActionsV1", true)
                put("follow", preference)
                put("tied", tied)
                put("mapId", mapId)
                put("place", jsonObject(place))
            }
            val rows = listOf(
                row(ebook, """{"revision":$reading,"updated":$pageTime,"spine":0,"paragraph":0,"finished":false}"""),
                row(audio, """{"revision":$listening,"updated":$audioTime,"seconds":$seconds,"finished":false}"""),
            )
            store.install(s, PagehoundCatalog("fixture", listOf(jsonObject("""{"id":"public"}""")), rows)) { entries ->
                for (entry in entries) places.merge(account, s, entry)
            }
        }

        suspend fun entry(item: String) = dao.entry(s.binding, item)!!
        suspend fun pending() = dao.pending(s.binding)
        suspend fun heard() = listening.state(account.key, audio.audioId)
        suspend fun read(word: Int) {
            val target = words.place(word)
            checkNotNull(progress.change(account, id, action = "read", bookmark = target) { ProgressRules.localSave(it, target) })
        }

        suspend fun listen(seconds: Double) {
            val start = listening.started(audio.audioId, 47.75)!!
            checkNotNull(listening.heard(audio.audioId, seconds, start.state.localRevision))
            listening.playing = null
            listening.send(audio.audioId)
        }

        suspend fun flush() = store.flush(s)

        suspend fun checkRead(word: Int?, player: Boolean = false) = coroutineScope {
            val open = progress.open(id, this)!!
            val original = open.target.value
            val page = h.dao.state(account.key, id)
            val sound = heard()
            val changes = pending()
            pair.openPassage(open, audio.audioId, player)
            if (word == null) assertEquals(original, open.target.value)
            else {
                val expected = words.place(word)
                assertEquals(OpenAt.Local(expected.locatorJson, expected.totalProgression), open.target.value!!.at)
                open.landed(open.target.value!!, expected)
                open.report(expected)
            }
            open.close()
            assertEquals(page, h.dao.state(account.key, id))
            assertEquals(sound, heard())
            assertEquals(changes, pending())
            assertFalse(places.hasConsent(id))
        }

        suspend fun openAt(word: Int) {
            assertTrue(places.prepare(account, id))
            assertEquals(words.place(word).locatorJson, h.dao.state(account.key, id)!!.locatorJson)
        }
    }

    @Test fun `Read shows the latest spoken passage on first and repeat opens without saving it`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog(reading = 0, seconds = 10.25, tied = false, preference = "ask")
            checkRead(6)
            restart()
            checkRead(6)
            read(1)
            checkRead(null)
            checkRead(6, player = true)
            listen(11.1)
            checkRead(7)
            checkRead(7)
            read(3)
            checkRead(null)
        }
    }

    @Test fun `a new listen after marking unread counts but a newer remote page fences an offline listen`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog(seconds = 0.5, tied = false, preference = "ask")
            listening.markUnread(id)
            checkRead(null, player = true)
            listen(10.25)
            checkRead(6)
            catalog(reading = 2, seconds = 0.5, tied = false, preference = "ask", pageTime = 500)
            checkRead(null)
        }
    }

    @Test fun `a pending listen cannot outrank a later page from another device`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog(tied = false, preference = "ask")
            listen(10.25)
            checkRead(6)
            catalog(reading = 2, tied = false, preference = "ask", pageTime = 500)
            checkRead(null)
        }
    }

    @Test fun `Read from a live player beats a pending page projection before the next checkpoint`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog(seconds = 10.25)
            val start = listening.started(audio.audioId, 47.75)!!
            read(1)
            assertTrue(entry("a").json.obj("place")!!.bool("derived"))
            val reader = progress.open(id, this@runBlocking)!!
            assertNull(pair.openPassage(reader, audio.audioId, true))
            pair.openPassage(reader, audio.audioId, true) {
                ListeningPoint(11.1, start.state.localRevision, live = true)
            }
            assertEquals(7L, jsonObject(reader.listeningPage!!.locatorJson).long("index"))
            reader.close()
            listening.playing = null
        }
    }

    @Test fun `a live checkpoint during opening uses the new verified playhead`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog(seconds = 10.25, tied = false, preference = "ask", pageTime = 200, audioTime = 100)
            checkRead(null)
            val reader = progress.open(id, this@runBlocking)!!
            var calls = 0
            val passage = pair.openPassage(reader, audio.audioId, false) {
                if (++calls == 2) listen(11.1)
                ListeningPoint(heard().seconds!!, heard().localRevision, live = true)
            }
            assertEquals(11.1, passage!!.point.second, 0.0)
            assertEquals(7L, jsonObject(reader.listeningPage!!.locatorJson).long("index"))
            reader.close()
        }
    }

    @Test fun `remote direct places and compact acknowledgments use the last actual format`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog(seconds = 10.25, tied = false, preference = "ask", pageTime = 200, audioTime = 100)
            checkRead(null)
            catalog(listening = 5, seconds = 11.1, tied = false, preference = "ask", pageTime = 200, audioTime = 300)
            checkRead(7)
            read(1)
            assertEquals(1, flush())
            checkRead(null)
            listen(10.25)
            assertEquals(1, flush())
            restart()
            checkRead(6)
        }
    }

    @Test fun `Read can fetch streamed timings but never crosses a gap or a separate preference`() = runBlocking {
        h.audio.setAudio(account.key, audio.audioId, DownloadState.ABSENT)
        stamp = null
        with(Offline()) {
            catalog(reading = 0, seconds = 10.25, tied = false, preference = "ask")
            checkRead(null)
            afterText = { kotlinx.coroutines.delay(2_100) }
            pair.prepareReading(id, audio.audioId, false, this@runBlocking)
            checkRead(6)
            assertEquals(1, downloads)
            assertEquals(DownloadState.ABSENT, recording().audio)
            catalog(listening = 5, seconds = 4.0, tied = false, preference = "ask")
            checkRead(null, player = true)
            catalog(listening = 6, seconds = 11.1, tied = false, preference = "apart")
            checkRead(null, player = true)
        }
    }

    @Test fun `offline read listen read follows verified anchors and replays only three direct actions`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog()
            read(1)
            assertEquals(.9, heard().seconds!!, 0.0)
            assertTrue(heard().onlyFollowed)
            assertEquals(.5, heard().lastServer!!.seconds, 0.0)
            assertEquals(.5, entry("a").confirmed.obj("place")!!.num("seconds"), 0.0)
            assertEquals(Arranged.DONE, pair.arrange(id))
            restart()
            listen(10.25)
            assertEquals(6L, entry("e").json.obj("place")!!.obj("anchor")!!.long("word"))
            assertTrue(entry("e").json.obj("place")!!.bool("derived"))
            restart()
            openAt(6)
            read(7)
            assertEquals(11.1, heard().seconds!!, 0.0)
            assertEquals(.5, entry("a").confirmed.obj("place")!!.num("seconds"), 0.0)
            val moves = pending()
            assertEquals(listOf("read", "listen", "read"), moves.map { it.body.str("action") })
            assertEquals(listOf("", moves[0].id, moves[1].id), moves.map { it.body.str("_parent") })
            assertEquals(listOf(1L, 6L, 7L), moves.map { it.body.obj("_follow")!!.long("word") })
            for (move in moves) {
                assertEquals(1L, move.body.obj("_follow")!!.long("reading"))
                assertEquals(4L, move.body.obj("_follow")!!.long("listening"))
                assertFalse("_follow" in move.wire || "_parent" in move.wire || move.wire.bool("consent"))
            }
            assertEquals(1, downloads)
        }
    }

    @Test fun finalCheckpointUpdatesBothRevisionsBeforeMarkingATiedPair() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog(manual = true)
            read(1)
            val start = listening.started(audio.audioId, 47.75)!!
            val shown = places.progressOptions(id)!!.choices().single {
                it.scope == ProgressScope.BOTH && it.action == ProgressAction.FINISH
            }
            val checkpoint = ProgressCheckpoint(shown)
            val saved = listening.heard(audio.audioId, 10.25, start.state.localRevision, checkpoint)!!
            listening.playing = null
            val current = checkNotNull(checkpoint.saved)
            assertEquals(saved.localRevision, current.audio!!.localRevision)
            assertTrue(current.page!!.localRevision > shown.page!!.localRevision)
            assertTrue(entry("e").json.obj("place")!!.bool("derived"))
            assertFalse(places.changeProgress(shown))
            assertTrue(places.changeProgress(current))
            assertEquals(10.25, heard().seconds!!, 0.0)
            assertEquals(6L, entry("e").json.obj("place")!!.obj("anchor")!!.long("word"))
            assertEquals(listOf("read", "listen", "finish"), pending().map { it.body.str("action") })
        }
    }

    @Test fun ebookOnlyResetUsesTheFinalFollowAndKeepsTheSavedListeningPosition() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog(manual = true)
            read(1)
            val start = listening.started(audio.audioId, 47.75)!!
            val shown = places.progressOptions(id)!!.choices().single {
                it.scope == ProgressScope.EBOOK && it.action == ProgressAction.RESET
            }
            val checkpoint = ProgressCheckpoint(shown)
            listening.heard(audio.audioId, 10.25, start.state.localRevision, checkpoint)!!
            listening.playing = null
            listening.send(audio.audioId)
            val prepared = checkNotNull(checkpoint.saved)
            assertTrue(prepared.page!!.localRevision > shown.page!!.localRevision)
            assertTrue(places.changeProgress(prepared))
            assertEquals(10.25, heard().seconds!!, 0.0)
            assertEquals("e", pending().last().item)
            assertFalse(pending().last().wire.bool("both"))
        }
    }

    @Test fun `concurrent listening invalidates a preview without discarding either direct candidate`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog()
            read(1)
            listen(10.25)
            openAt(6)
            read(7)
            catalog(listening = 5, seconds = 35.0, tied = false)
            assertTrue(places.hasConflict(id))
            assertEquals(3, pending().size)
            checkRead(null, player = true)
            assertTrue(pending().first().error != null)
            assertEquals(35.0, entry("a").confirmed.obj("place")!!.num("seconds"), 0.0)
            assertEquals(10.25, heard().seconds!!, 0.0)
            assertFalse(heard().onlyFollowed)
            assertFalse(entry("a").json.bool("tied"))
            openAt(7)
        }
    }

    @Test fun `only verified ties and untouched destinations can follow without consent`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog(tied = false)
            read(1)
            assertEquals(.5, heard().seconds!!, 0.0)
            assertNull(pending().single().body.obj("_follow"))
        }
    }

    @Test fun `an untouched destination can follow but map changes withdraw the preview`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog(listening = 0, seconds = 0.0, tied = false)
            read(1)
            assertEquals(.9, heard().seconds!!, 0.0)
            catalog(listening = 0, seconds = 0.0, tied = false, mapId = "replacement")
            assertNull(heard().seconds)
            assertTrue(places.hasConflict(id))
            openAt(1)
        }
    }

    @Test fun `lost audio after restart withdraws the preview and preserves the original operation`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog()
            read(1)
            val saved = pending().single()
            assertEquals(.9, heard().seconds!!, 0.0)
            restart()
            stamp = null
            val start = listening.started(audio.audioId, 47.75)!!
            assertEquals(.5, start.at, 0.0)
            assertFalse(entry("a").json.bool("tied"))
            assertEquals(saved, pending().single())
        }
    }

    @Test fun `a map anchor in the final fifteen seconds cannot move or finish the audio`() = runBlocking {
        reply = map.replace("12400", "40000").replace("[12401,47750]", "[11101,40000],[40001,47750]")
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog()
            read(8)
            assertEquals(.5, heard().seconds!!, 0.0)
            assertNull(pending().single().body.obj("_follow"))
        }
    }

    @Test fun `an explicit together start re-ties only at an exact mapped word`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog(tied = false)
            val shown = NativePositions.alongStamp(s, entry("e").json, entry("a").json, recording().proofOf)
            assertTrue(places.beginAlong(id, shown, explicit = true))
            listen(10.25)
            val move = pending().single()
            assertTrue(move.wire.bool("consent"))
            assertTrue(entry("e").json.bool("tied"))
            assertTrue(entry("a").json.bool("tied"))
            openAt(6)
            assertEquals(1, pending().size)
        }
    }

    @Test fun `ask starts following only after the two offline places have been confirmed`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog(preference = "ask")
            read(1)
            assertEquals(.5, heard().seconds!!, 0.0)
            assertNull(pending().single().body.obj("_follow"))
            val shown = NativePositions.alongStamp(s, entry("e").json, entry("a").json, recording().proofOf)
            assertTrue(places.beginAlong(id, shown, explicit = true))
            listen(10.25)
            openAt(6)
            assertTrue(pending().last().wire.bool("consent"))
        }
    }

    @Test fun `a listening checkpoint in a map gap cannot advance the page`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        with(Offline()) {
            catalog()
            listen(4.0)
            assertNull(pending().single().body.obj("_follow"))
            assertFalse(entry("e").json.obj("place")!!.bool("derived"))
        }
    }

    @Test fun `Rust MobileIndex and the reader skip the same unmapped script and restart chapter numbering`() = runBlocking {
        val text = BookText(listOf("Café’s ONE 42\u2029二\u2029after", "It’s 2"))
        val fixture = map.substringBefore("\"spine\"") + """
            "spine":[{"words":4,"sha256":"86671fd3f7225ab2dcb5ee26ef5bcde91561e7493555227b2bf6ceb185ac1973"},
            {"words":2,"sha256":"6effe1dfa4fe8853f55b5c6d6f684bdc2ef0237cab451d72e0562342e7de73cc"}],
            "anchors":[[1000,0,0,0],[2000,1,0,0],[3000,3,0,2],[10250,4,1,0]],
            "gaps":[[0,1000],[3001,10250],[10251,47750]]}"""
        val known = MapVerifier(ebook.json, audio.json, 47.75, text).verify(fixture.byteInputStream()).known()
        assertEquals(3, known.wordAt(3.0))
        assertEquals(3, known.wordAt(3.0004))
        assertNull(known.wordAt(3.0006))
        assertNull(known.wordAt(3.001))
        assertEquals(4, known.wordAt(10.2496))
        assertEquals(4, known.wordAt(10.25))
    }

    @Test fun `a hosted recording uses only the verified map and never starts local work`() = runBlocking {
        assertEquals(one, NativeMedia.digest(524289, ByteArray(524289) { 17 }.inputStream()))
        assertEquals(two, NativeMedia.digest(5, "synth".byteInputStream()))
        val ahead = Ahead(h.dao, h.audio, accounts, ears, texts, { Places.TOGETHER }, { false }, together).also { it.native = maps }
        assertFalse(ahead.change(recording().target, AnalysisAction.START))
        assertFalse(ahead.isDue(true))
        assertTrue(together.prove(id))
        assertEquals(Proof.UNKNOWN, recording().proof)
        assertNull(together.known(id))
        assertNull(together.spoken(id, 0.5))
        assertTrue(maps.install(account, s, ebook))
        assertEquals(Proof.PROVEN, recording().proof)
        assertEquals(0, recording().firstWord)
        assertEquals(0.5, recording().firstSecond)
        assertTrue(together.isProven(id))
        assertEquals(Places.ASK, together.look(id)?.places)
        assertEquals(Arranged.DONE, together.arrange(id))
        assertNull(together.spoken(id, 0.5))
        assertEquals(Ahead.End.DONE, ahead.run(1000, true).end)
        val known = together.known(id)!!
        assertNull(known.wordAt(0.0))
        assertEquals(0, known.wordAt(.5))
        assertNull(known.secondOf(2))
        assertNull(known.wordNear(2.0))
        assertNull(known.wordAt(10.1))
        assertEquals(6, known.wordAt(10.25))
        assertEquals(10.25, known.secondOf(6))
        assertNull(known.wordAt(13.0))
        assertFalse(known.current())
        maps.hasConsent = { true }
        assertTrue(known.current())
        maps.canFollow = { false }
        assertFalse(known.current())
        assertNull(h.dao.state(account.key, id))
        assertNull(h.audio.state(account.key, audio.audioId))
        assertNull(h.audio.tie(account.key, audio.audioId))
    }

    @Test fun `an interrupted replacement and stale login leave the old map intact across restart`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        val old = recording()
        assertTrue(maps.install(account, s, ebook))
        assertEquals(1, downloads)
        fun PagehoundEntry.replace() = copy(data = data.replace("good", "new"))
        h.db.pagehound().putEntries(listOf(ebook.replace(), audio.replace()))
        reply = map.take(50)
        assertFalse(maps.install(account, s, ebook.replace()))
        assertEquals(old, recording())
        assertEquals(6, maps().match(account, old)?.known?.wordAt(10.25))
        val offline = Offline()
        with(offline) {
            catalog(preference = "ask", mapId = "new")
            restart()
            maps.hasConsent = places::hasConsent
            val stamp = NativePositions.alongStamp(s, entry("e").json, entry("a").json, old.proofOf)
            assertTrue(places.beginAlong(id, stamp, explicit = true))
            assertTrue(maps.prepare(account, id))
            assertEquals(old.proofOf, recording().proofOf)
            assertTrue(places.hasConsent(id))
            assertTrue(maps.permitted(id, maps.match(account, old)!!))
            listen(10.25)
            val move = pending().single().wire
            assertFalse(move.bool("consent"))
            assertEquals("", move.str("mapId"))
            assertFalse(entry("e").json.obj("place")!!.bool("derived"))
        }
        val replacement = offline.entry("e")
        reply = map.replace("good", "new").replace("10250", "10300")
        afterText = { session(s.copy(login = "other")) }
        assertFalse(maps.install(account, s, replacement))
        assertEquals(old, recording())
        afterText = {}
        session(s)
        assertTrue(maps.install(account, s, replacement))
        assertTrue(NativeMaps.installed(recording(), "new"))
        assertFalse(offline.places.hasConsent(id))
        assertEquals(10.3, together.known(id)?.secondOf(6))
        assertNull(maps.match(account, old))
    }

    @Test fun `download and power readiness are independent and a committed map retires the work`() = runBlocking {
        val off = codes.noli.sniffreader.data.AnalysisPower(false, false)
        val gentle = off.copy(allowOnBattery = true)
        assertTrue(off.copy(pluggedIn = true).permitsVerification)
        maps.canInstall = { off.permitsVerification }
        assertEquals(listOf(id), maps.waiting(account, s).map { it.bookId })
        assertFalse(maps.install(account, s, ebook))
        assertEquals(0, downloads)
        val r = recording()
        h.audio.setAudio(account.key, r.itemId, DownloadState.GONE)
        assertTrue(maps.waiting(account, s).isEmpty())
        h.audio.setAudio(account.key, r.itemId, DownloadState.READY)
        maps.canInstall = { gentle.permitsVerification }
        assertTrue(maps.install(account, s, maps.waiting(account, s).single()))
        assertTrue(maps.waiting(account, s).isEmpty())
        assertEquals(1, downloads)
    }

    @Test fun `read along verifies the EPUB and streamed playlist on demand and leaves consent to the reader`() = runBlocking {
        h.audio.setAudio(account.key, audio.audioId, DownloadState.ABSENT)
        stamp = null
        assertTrue(maps.waiting(account, s).isEmpty())
        assertFalse(maps.install(account, s, ebook))
        assertEquals(0, downloads)
        maps.canInstall = { false }
        assertTrue(maps.prepare(account, id))
        assertEquals(DownloadState.ABSENT, recording().audio)
        assertNull(h.dao.state(account.key, id))
        assertNull(h.audio.state(account.key, audio.audioId))
        assertNull(h.audio.tie(account.key, audio.audioId))
        assertTrue(maps().prepare(account, id))
        assertEquals(1, downloads)
        assertEquals(0, audioChecks)
        with(Offline()) {
            catalog(preference = "ask")
            maps.hasConsent = places::hasConsent
            val known = pair.known(id)!!
            assertFalse(known.current())
            val shown = NativePositions.alongStamp(s, entry("e").json, entry("a").json, recording().proofOf)
            assertTrue(places.beginAlong(id, shown, explicit = true))
            assertTrue(known.current())
            assertNull(known.wordAt(4.0))
            listen(10.25)
            openAt(6)
            assertTrue(pending().single().wire.bool("consent"))
            places.endAlong()
            assertFalse(known.current())
        }
    }

    @Test fun `a verified download preserves active streaming consent and works offline without a second map`() = runBlocking {
        h.audio.setAudio(account.key, audio.audioId, DownloadState.WAITING)
        assertTrue(maps.prepare(account, id))
        val stream = recording()
        val media = NativeMedia(h.db, client, accounts, h.files)
        with(Offline()) {
            catalog(preference = "ask")
            maps.hasConsent = places::hasConsent
            val known = pair.known(id)!!
            val shown = NativePositions.alongStamp(s, entry("e").json, entry("a").json, stream.proofOf)
            assertTrue(places.beginAlong(id, shown, explicit = true))
            assertTrue(known.current())
            assertFalse(media.finish(stream, DownloadState.READY, null))
            assertTrue(media.finish(stream, DownloadState.READY, stamp))
            assertEquals(stream.proofOf, recording().proofOf)
            assertTrue(places.hasConsent(id))
            assertTrue(known.current())
            assertTrue(maps.waiting(account, s).isEmpty())
            status = 503
            assertTrue(maps().prepare(account, id))
            assertEquals(1, downloads)
            assertEquals(0, audioChecks)
            stamp = "replaced"
            assertFalse(known.current())
            assertFalse(places.hasConsent(id))
            assertEquals(listOf(id), maps.waiting(account, s).map { it.bookId })
        }
    }

    @Test fun `a verified download can finish while the reader checks the timing file`() = runBlocking {
        h.audio.setAudio(account.key, audio.audioId, DownloadState.WAITING)
        afterText = {
            val media = NativeMedia(h.db, client, accounts, h.files)
            assertTrue(media.finish(recording(), DownloadState.READY, stamp))
        }
        assertTrue(maps.prepare(account, id))
        assertTrue(together.isProven(id))
        assertEquals(1, downloads)
        assertEquals(0, audioChecks)
    }

    @Test fun `streamed cues cannot vouch for an unverified download even with a stale recording`() = runBlocking {
        maps.canInstall = { false }
        h.audio.setAudio(account.key, audio.audioId, DownloadState.WAITING)
        assertTrue(maps.prepare(account, id))
        val stream = recording()
        val match = maps.match(account, stream)!!
        assertTrue(NativeMaps.installed(stream, "good"))
        h.audio.setAudio(account.key, audio.audioId, DownloadState.READY)
        assertFalse(maps.still(account, stream, match))
        assertNull(maps.match(account, stream))
        assertNull(maps.match(account, recording()))
        assertEquals(listOf(id), maps.waiting(account, s).map { it.bookId })
        stamp = null
        assertFalse(maps.prepare(account, id))
        assertEquals(1, downloads)
        stamp = "cached"
        assertTrue(maps.prepare(account, id))
        assertEquals(2, audioChecks)
        assertTrue(together.isProven(id))
        assertFalse(stream.proofOf == recording().proofOf)
        h.audio.setAudio(account.key, audio.audioId, DownloadState.ABSENT)
        assertFalse(NativeMaps.installed(recording(), "good"))
        assertFalse(together.isProven(id))
    }

    @Test fun `a streaming proof requires a live grant and the exact local text and remote tracks`() = runBlocking {
        h.audio.setAudio(account.key, audio.audioId, DownloadState.ABSENT)
        val epub = h.files.epub(account, id)
        epub.writeText("fake")
        assertFalse(maps.prepare(account, id))
        assertEquals(0, downloads)
        epub.writeText("epub")
        reply = map.replace(one, two)
        assertFalse(maps.prepare(account, id))
        assertEquals(Proof.UNKNOWN, recording().proof)
        reply = map
        assertTrue(maps.prepare(account, id))
        val match = maps.match(account, recording())!!
        for (changed in listOf(s.copy(download = false), s.copy(expired = true))) {
            session(changed)
            assertFalse(maps.prepare(account, id))
            assertFalse(maps.still(account, recording(), match))
        }
        session(s)
        for (changed in listOf(audio.data.replace("true", "false"), audio.data.replace("524289", "524290"))) {
            h.db.pagehound().putEntries(listOf(audio.copy(data = changed)))
            assertFalse(maps.prepare(account, id))
            assertNull(maps.match(account, recording()))
            assertFalse(maps.still(account, recording(), match))
        }
        assertEquals(2, downloads)
    }

    @Test fun `a superseded foreground request cannot publish a streaming proof`() = runBlocking {
        h.audio.setAudio(account.key, audio.audioId, DownloadState.ABSENT)
        afterText = { session(s.copy(login = "new login")) }
        assertFalse(maps.prepare(account, id))
        session(s)
        afterText = { h.db.pagehound().putEntries(listOf(audio.copy(data = audio.data.replace("true", "false")))) }
        assertFalse(maps.prepare(account, id))
        h.db.pagehound().putEntries(listOf(audio))
        afterText = { h.audio.setAudio(account.key, audio.audioId, DownloadState.READY) }
        assertFalse(maps.prepare(account, id))
        assertEquals(Proof.UNKNOWN, recording().proof)
        assertNull(recording().firstWord)
        assertEquals(3, downloads)
    }

    @Test fun `a tap still requires the ebook and an active pair without a pending job change`() = runBlocking {
        h.audio.setAudio(account.key, audio.audioId, DownloadState.ABSENT)
        h.dao.setDownloadState(account.key, id, DownloadState.ABSENT)
        assertFalse(maps.prepare(account, id))
        h.dao.setDownloadState(account.key, id, DownloadState.READY)
        val catalog = h.db.pagehound()
        catalog.putJournal(PagehoundJournal(s.binding, "removing", "{}"))
        assertFalse(maps.prepare(account, id))
        catalog.removeJournal(s.binding)
        catalog.putEntries(listOf(ebook.copy(pendingData = ebook.data.replace("ask", "apart"))))
        assertFalse(maps.prepare(account, id))
        catalog.putEntries(listOf(ebook.copy(pendingData = ebook.data.dropLast(1) + ""","analysisPending":"cancel"}""")))
        assertFalse(maps.prepare(account, id))
        assertEquals(0, downloads)
        assertEquals(Proof.UNKNOWN, recording().proof)
    }

    @Test fun `a canceled tap releases staging and a worker and tap share one map`() = runBlocking {
        h.audio.setAudio(account.key, audio.audioId, DownloadState.ABSENT)
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        afterText = { entered.complete(Unit); resume.await() }
        val first = async { maps.prepare(account, id) }
        withTimeout(10_000) { entered.await() }
        first.cancelAndJoin()
        assertEquals(Proof.UNKNOWN, recording().proof)
        assertTrue(h.files.epub(account, id).parentFile!!.resolve("$id.maps").listFiles()!!.isEmpty())
        h.audio.setAudio(account.key, audio.audioId, DownloadState.READY)
        val checking = CompletableDeferred<Unit>()
        afterText = { checking.complete(Unit); resume.await() }
        val worker = async { maps.install(account, s, ebook) }
        withTimeout(10_000) { checking.await() }
        val tap = async { maps.prepare(account, id) }
        resume.complete(Unit)
        assertTrue(worker.await())
        assertTrue(tap.await())
        assertEquals(2, downloads)
        assertEquals(1, audioChecks)
    }

    @Test fun `budget media and permission changes prevent activation or reuse`() = runBlocking {
        maps.canInstall = { false }
        assertFalse(maps.install(account, s, ebook))
        maps.canInstall = { true }
        h.freeBytes = 1024
        assertFalse(maps.install(account, s, ebook))
        h.freeBytes = Long.MAX_VALUE
        stamp = null
        assertFalse(maps.install(account, s, ebook))
        assertEquals(0, downloads)
        stamp = "cached"
        afterText = { stamp = "replaced" }
        assertFalse(maps.install(account, s, ebook))
        assertEquals(Proof.UNKNOWN, recording().proof)
        stamp = "cached"
        afterText = {}
        assertTrue(maps.install(account, s, ebook))
        val known = together.known(id)!!
        val match = maps.match(account, recording())!!
        assertTrue(maps.still(account, recording(), match))
        stamp = "new"
        assertFalse(maps.still(account, recording(), match))
        assertFalse(together.isProven(id))
        stamp = "cached"
        h.db.pagehound().putEntries(listOf(ebook.copy(data = ebook.data.replace("true", "false"))))
        assertFalse(together.isProven(id))
        h.db.pagehound().putEntries(listOf(ebook.copy(data = ebook.data.replace("Revision\":7", "Revision\":8"))))
        assertFalse(together.isProven(id))
        h.db.pagehound().putEntries(listOf(ebook))
        h.files.epub(account, id).writeText("modified")
        assertFalse(together.isProven(id))
        assertFalse(maps.install(account, s, ebook))
        maps.remove(account, id)
        assertNull(known.wordAt(.5))
    }

    @Test fun `a changed job or denied replacement cannot publish stale cues`() = runBlocking {
        afterText = {
            h.db.pagehound().putEntries(listOf(ebook.copy(pendingData = ebook.data.dropLast(1) + ""","analysisPending":"cancel"}""")))
        }
        assertFalse(maps.install(account, s, ebook))
        assertEquals(Proof.UNKNOWN, recording().proof)
        afterText = {}
        h.db.pagehound().putEntries(listOf(ebook))
        assertTrue(maps.install(account, s, ebook))
        val known = together.known(id)!!
        val latest = ebook.copy(data = ebook.data.replace("good", "again"))
        h.db.pagehound().putEntries(listOf(latest, audio.copy(data = audio.data.replace("good", "again"))))
        status = 403
        assertFalse(maps.install(account, s, latest))
        assertNull(known.wordAt(1.0))
        assertEquals(Proof.UNKNOWN, recording().proof)
        assertNull(recording().firstWord)
    }

    @Test fun `the durable checksum rejects truncated and altered payloads`() = runBlocking {
        assertTrue(maps.install(account, s, ebook))
        val r = recording()
        val file = h.files.epub(account, id).parentFile!!.resolve("$id.maps").resolve(r.proofOf!!.substringAfterLast(':'))
        val bytes = file.readBytes()
        file.writeBytes(bytes.copyOf(bytes.size - 1))
        assertNull(maps().match(account, r))
        file.writeBytes(bytes.also { it[7] = 1 })
        assertNull(maps().match(account, r))
        assertTrue(maps.install(account, s, ebook))
        assertEquals(0, together.known(id)?.wordAt(.5))
    }

    @Test fun `reject mismatched content reading order timing and malformed anchors`() = runBlocking {
        for (broken in listOf(
            map.replace("\"version\":1", "\"version\":2"), map.replace("good", "stale"),
            map.replace(ebookGeneration, audioGeneration), map.replace(audioGeneration, ebookGeneration),
            map.replace(one, two), map.replace("524289", "524288"), map.replace("37.5,", "37.4,"),
            map.replace("\"offset\":10.25", "\"offset\":10.5"), map.replace("8328cc", "8328cd"),
            map.replace("\"words\":0", "\"words\":1"), map.replace("900,1", "400,1"),
            map.replace("1400,3", "1400,1"), map.replace("10250,6,2", "10250,6,0"),
            map.replace("900,1", "500,1"), map.replace("12400,8", "47750,8"),
            map.replace("10250,6,2", "10250,2147483648,2"), map.replace("1400,3", "1400,-1"),
            map.replace("10250,6", "10250.2,6"), map.replace("12400,8", "50000,8"),
            map.replace("1401,10250", "1000,10250"), map.replace("12401,47750", "9900,47750"),
            map.replace("12401,47750", "13000,13000"), map.substringBefore(",\n        \"gaps\"") + "}",
        )) {
            assertFalse(broken == map)
            reply = broken
            assertFalse(broken, maps.install(account, s, ebook))
            assertEquals(Proof.UNKNOWN, recording().proof)
        }
    }

    @Test fun `mixed work requires an explicit acknowledged selection even with both originals`() = runBlocking {
        val r = recording()
        val local = r.copy(itemId = "folder:a", bookId = 10)
        val mixed = r.copy(bookId = 10)
        assertTrue(maps.deviceOwned(local))
        assertFalse(maps.deviceOwned(mixed))
        assertFalse(maps.deviceOwned(r.copy(itemId = "folder:a")))
        maps.mixedAllowed = { it == mixed }
        assertTrue(maps.deviceOwned(mixed))
        assertFalse(maps.deviceOwned(r))
    }

    @Test fun `voice waits through a dramatization then resumes on the verified page without sampling`() {
        val known = runBlocking { MapVerifier(ebook.json, audio.json, 47.75, book).verify(map.byteInputStream()).known() }
        val voice = object : FollowedVoice {
            override val isOn = true
            override var position = 0.0
            override val speed = 1f
        }
        var shown = 0..5
        val turns = mutableListOf<Int>()
        val pages = object : FollowedPages {
            override suspend fun words() = shown
            override suspend fun next(): Boolean = error("Cannot infer a turn")
            override suspend fun go(word: Int): Boolean { turns += word; shown = 6..8; return true }
            override suspend fun arrived(word: Int, second: Double) = Unit
        }
        class Done : RuntimeException()
        lateinit var follow: Follow
        follow = Follow(pages, voice, { _, _ -> error("Cannot sample a hosted recording") }, 8, beforehand = known, wait = {
            if (voice.position in 2.0..10.0) {
                assertEquals(Following.UNSURE, follow.state.value)
                assertNull(follow.word())
                assertFalse(follow.isOn(voice.position))
                assertTrue(turns.isEmpty())
            }
            voice.position += it / 1000.0
            if (voice.position > 14) throw Done()
        })
        try { runBlocking { follow.run() } } catch (_: Done) {}
        assertEquals(listOf(6), turns)
    }
}
