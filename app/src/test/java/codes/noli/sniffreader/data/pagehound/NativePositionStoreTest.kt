package codes.noli.sniffreader.data.pagehound

import androidx.datastore.preferences.core.edit
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.Harness
import codes.noli.sniffreader.data.ListeningSync
import codes.noli.sniffreader.data.OpenAt
import codes.noli.sniffreader.data.PlainBox
import codes.noli.sniffreader.data.ProgressSync
import codes.noli.sniffreader.data.PushResult
import codes.noli.sniffreader.data.account.AbsAccountStore
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.account.LibraryPrefs
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.ReadingStateEntity
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.TieEntity
import codes.noli.sniffreader.data.remote.AbsClient
import codes.noli.sniffreader.data.remote.CwaClient
import codes.noli.sniffreader.domain.OnePlace
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.ProgressState
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.ServerRecord
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.security.MessageDigest

/** Real transactions, no transport. Every change here is made by a synthetic dev account. */
@RunWith(AndroidJUnit4::class)
class NativePositionStoreTest {
    private val h = Harness()
    private var respond: ((JsonObject) -> String)? = null
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val answer = respond ?: throw AssertionError("Unexpected request")
        check(request.url.encodedPath == "/v1/change")
        val body = okio.Buffer().also { request.body!!.writeTo(it) }
        okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
            .code(200).message("fixture").body(answer(jsonObject(body.readUtf8())).toResponseBody()).build()
    }.build()
    private val accountStore = AccountStore(h.accountData, PlainBox, nativeOnly = true)
    private val cache = AbsAccountStore(h.accountData, PlainBox, nativeOnly = true)
    private val client = PagehoundClient(http, h.accountData, PlainBox)
    private val store = PagehoundStore(h.db, client)
    private val dao = h.db.pagehound()
    private val positions = NativePositions(h.db, client, store, accountStore, h.queue)
    private val progress = ProgressSync(h.dao, CwaClient(http), accountStore, h.queue::push).also { it.native = positions }
    private val listening = ListeningSync(h.audio, AbsClient(http, cache), accountStore, cache, progress, h.queue::pushListening, { true })
        .also { it.native = positions }
    private val s = PagehoundSession("https://fixture.invalid", "dev", "dev", "test", 1, "binding", true, false, false, false)
    private lateinit var a: Account
    private val book = PAGEHOUND_IDS + 1
    private val voice = "ph:${-PAGEHOUND_IDS - 2}"
    private val text = jsonObject("""{"id":"e","library":"books","kind":"epub","title":"Once","generation":"words",
        "pair":"a","pairRevision":5,"follow":"ask","followRevision":9,"mapId":"map","bookmarksRevision":0,
        "place":{"spine":0,"paragraph":0,"revision":1,"finished":false}}""")
    private val sound = jsonObject("""{"id":"a","library":"books","kind":"audio","title":"Once","generation":"tracks",
        "pair":"e","pairRevision":5,"follow":"ask","followRevision":9,"mapId":"map","bookmarksRevision":0,
        "place":{"seconds":150.0,"revision":7,"finished":false},
        "tracks":[{"seconds":100.0,"sha256":"first"},{"seconds":200.0,"sha256":"second"}]}""")

    private fun page(total: Double) = Place("""{"href":"book.xhtml","type":"application/xhtml+xml","locations":{"progression":$total}}""", 1, total)
    private fun bookRow(id: Long) = BookEntity(a.key, id, "ebook-$id", "Once", "Once", "dev", null, 0, downloadState = DownloadState.READY)
    private suspend fun pending() = dao.pending(s.binding)
    private suspend fun heard() = listening.state(a.key, voice)
    private suspend fun read() = h.dao.state(a.key, book)!!.toState()

    @Before fun setup() = runBlocking {
        h.accountData.edit {
            LibraryPrefs.make(it)
            it[PagehoundClient.SESSION] = Json.encodeToString(s)
        }
        a = accountStore.current()!!
        h.dao.insertBook(bookRow(book))
        val proof = MessageDigest.getInstance("SHA-256").digest("map".toByteArray()).toHexString()
        h.audio.insert(RecordingEntity(a.key, voice, book, "Once", "dev", "dev", null, "", null, null, null,
            300.0, "", "", 0, 0, 0, audio = DownloadState.READY, proof = Proof.PROVEN, proofOf = "pagehound1:text:$proof:stamp:payload"))
        install()
    }

    @After fun cleanup() = h.close()

    private suspend fun install(ebook: JsonObject = text, audio: JsonObject = sound) {
        val catalog = PagehoundCatalog("snapshot", listOf(jsonObject("""{"id":"books"}""")), listOf(ebook, audio))
        store.install(s, catalog) { entries -> entries.forEach { positions.merge(a, s, it) } }
    }

    @Test fun `direct turns and manual rewinds survive install while voice turns create no operation`() = runBlocking {
        val open = progress.open(book, this)!!
        open.landed(open.target.value!!, page(0.0))
        assertTrue(open.follow())
        open.report(page(0.3))
        assertEquals(page(0.3), open.visible())
        open.stop()
        assertTrue(pending().isEmpty())
        assertTrue(open.turn())
        open.report(page(0.6))
        open.stop()
        val saved = pending().single().body
        assertEquals(1L, saved.long("base"))
        assertEquals(7L, saved.long("otherBase"))
        assertEquals("read", saved.str("action"))
        assertTrue(open.turn())
        open.report(page(0.2))
        open.close()
        assertEquals("rewind", pending().last().body.str("action"))
        install()
        assertEquals(.2, read().totalProgression, 0.0)
        assertEquals(1L, dao.byBook(s.binding, book)!!.confirmed.revision("place"))
        assertTrue(h.queue.pushes.isEmpty())
    }

    @Test fun `a failed companion write rolls back both position and operation`() = runBlocking {
        val before = read()
        val companion = ProgressSync.Alongside(save = { _, _ -> throw IOException("disk full") })
        assertFalse(progress.markUnread(book, companion))
        assertEquals(before, read())
        assertTrue(pending().isEmpty())
        progress.change(a, book, audio = ProgressSync.Alongside(save = { _, _ -> })) { OnePlace.follow(it, page(.4)) }
        assertEquals(.4, read().totalProgression, 0.0)
        assertTrue(pending().isEmpty())
    }

    @Test fun `a catalog arriving between tap and report cannot supply the base for that tap`() = runBlocking {
        val open = progress.open(book, this)!!
        open.landed(open.target.value!!, page(0.0))
        assertTrue(open.turn())
        val remote = NativeAnchors.page(page(.7), "words", null).patch { put("revision", 2) }
        install(ebook = text.patch { put("place", remote) })
        open.report(page(.4))
        open.close()
        assertEquals(1L, pending().single().body.long("base"))
        assertEquals(.4, read().totalProgression, 0.0)
        assertEquals(2L, dao.byBook(s.binding, book)!!.confirmed.revision("place"))
    }

    @Test fun `a follow already in a receipt is projected even if the next catalog repeats it`() = runBlocking {
        val moved = NativeAnchors.page(page(.45), "words", null).patch { put("revision", 2) }
        val refreshed = text.patch { put("place", moved) }
        val previous = dao.byBook(s.binding, book)!!
        dao.putEntries(listOf(previous.copy(data = refreshed.toString())))
        install(ebook = refreshed)
        assertEquals(.45, read().totalProgression, 0.0)
        assertFalse(read().dirty)
        assertTrue(pending().isEmpty())
    }

    @Test fun `explicit paired marks queue once and a natural finish leaves the page to Pagehound`() = runBlocking {
        listening.markUnread(book)
        assertEquals("reset", pending().single().body.str("action"))
        assertEquals(ReadStatus.NOT_STARTED, heard().status)
        install()
        assertEquals(ReadStatus.NOT_STARTED, heard().status)
        val end = listening.heard(voice, 300.0, heard().localRevision)!!
        assertEquals(ReadStatus.FINISHED, end.status)
        assertEquals(ReadStatus.NOT_STARTED, read().status)
        assertEquals("complete", pending().last().body.str("action"))
        assertEquals(2, pending().size)
    }

    @Test fun `the first direct page survives repeated remote follows completion restart and offline return`() = runBlocking {
        val original = NativeAnchors.page(page(.25), "words", null).patch { put("revision", 2); put("finished", false) }
        val previous = buildJsonObject {
            put("place", original)
            put("otherPlace", sound.obj("place")!!)
            put("tied", true)
        }
        suspend fun follow(n: Int, finished: Boolean = false): JsonObject {
            val current = NativeAnchors.page(page(.5 + n / 20.0), "words", null).patch {
                put("revision", n); put("finished", finished)
            }
            return text.patch { put("previous", previous); put("place", current) }
        }
        install(follow(3))
        val first = positions.returnPlaces(book).single()
        install(follow(4))
        assertFalse(positions.restore(first))
        val ended = follow(5, finished = true)
        val heardEnd = sound.patch {
            put("place", jsonObject("""{"revision":9,"seconds":300,"finished":true}"""))
        }
        install(ended, heardEnd)
        assertEquals(ReadStatus.FINISHED, read().status)
        val restarted = NativePositions(h.db, client, store, accountStore, h.queue)
        progress.native = restarted
        listening.native = restarted
        val shown = restarted.returnPlaces(book).single()
        assertEquals(original, shown.snapshot.obj("place"))
        assertTrue(restarted.restore(shown))
        assertFalse(restarted.restore(shown))
        assertEquals(.25, read().totalProgression, 0.0)
        assertEquals(ReadStatus.READING, read().status)
        assertEquals(150.0, heard().seconds!!, 0.0)
        val op = pending().single()
        assertEquals("restore", op.wire.str("action"))
        assertEquals(2L, op.wire.long("previousRevision"))
        assertEquals(5L, op.wire.long("base"))
        assertEquals(9L, op.wire.long("otherBase"))
        assertFalse("_otherRestore" in op.wire)
        install(ended, heardEnd)
        assertTrue(restarted.returnPlaces(book).isEmpty())
        assertEquals(.25, read().totalProgression, 0.0)
        assertEquals(150.0, heard().seconds!!, 0.0)
        val newer = sound.patch { put("place", jsonObject("""{"revision":10,"seconds":70,"finished":false}""")) }
        install(ended, newer)
        assertEquals(70.0, heard().seconds!!, 0.0)
        assertEquals(ReadStatus.FINISHED, read().status)
        assertTrue(restarted.resolve(restarted.conflicts().single(), useDevice = true))
        val reviewed = pending().single().wire
        assertEquals("rewind", reviewed.str("action"))
        assertEquals("", reviewed.str("mapId"))
        assertEquals(70.0, heard().seconds!!, 0.0)
        assertEquals(.25, read().totalProgression, 0.0)
    }

    @Test fun `audio return is separate and the promoted receipt removes the previous place`() = runBlocking {
        val displaced = sound.patch {
            put("place", jsonObject("""{"revision":9,"seconds":201.5,"finished":false}"""))
            put("previous", buildJsonObject { put("place", sound.obj("place")!!) })
        }
        install(audio = displaced)
        val option = positions.returnPlaces(book).single()
        assertTrue(option.audio)
        val before = read()
        assertTrue(positions.restore(option))
        assertEquals(150.0, heard().seconds!!, 0.0)
        assertEquals(before, read())
        val op = pending().single()
        assertEquals("a", op.item)
        assertEquals(7L, op.wire.long("previousRevision"))
        val receipt = jsonObject("""{"place":{"seconds":150.0,"revision":10},"revision":10,"previous":null}""")
        val promoted = displaced.applyChange(op, op.item, receipt)
        assertNull(promoted.obj("previous"))
        assertEquals(10L, promoted.revision("place"))
    }

    @Test fun `a follow receipt exposes the return action even before a catalog refresh`() = runBlocking {
        val original = sound.obj("place")!!
        val open = progress.open(book, this)!!
        open.landed(open.target.value!!, page(0.0))
        assertTrue(open.turn())
        open.report(page(.45))
        open.close()
        val op = pending().single()
        val receipt = jsonObject("""{"otherPlace":{"seconds":185.0,"revision":8},
            "otherRevision":8,"otherPrevious":{"place":$original}}""")
        assertEquals(original, sound.applyChange(op, "a", receipt).obj("previous")?.obj("place"))
    }

    @Test fun `Back to your page after tied natural completion restores both positions with one receipt`() = runBlocking {
        val original = NativeAnchors.page(page(.52), "words", null).patch { put("revision", 3); put("finished", false) }
        val start = text.patch { put("place", original); put("tied", true) }
        install(start, sound.patch { put("tied", true) })
        val open = progress.open(book, this)!!
        open.landed(open.target.value!!, page(.52))
        assertTrue(positions.beginAlong(book, shown(), explicit = true))
        val end = listening.heard(voice, 300.0, heard().localRevision)!!
        assertEquals(ReadStatus.FINISHED, end.status)
        assertEquals("complete", pending().single().body.str("action"))
        assertTrue(positions.returnPlaces(book, finishing = true).isEmpty())
        val previous = buildJsonObject {
            put("place", original); put("otherPlace", sound.obj("place")!!); put("tied", true)
        }
        val finalPage = original.patch { put("revision", 4); put("finished", true) }
        val finalAudio = jsonObject("""{"seconds":300,"finished":true,"revision":8}""")
        val here = original.patch { put("revision", 5) }
        val time = sound.obj("place")!!.patch { put("revision", 9) }
        val moves = mutableListOf<JsonObject>()
        respond = { fields ->
            moves.add(fields)
            when (fields.str("action")) {
                "complete" -> """{"revision":8,"place":$finalAudio,"otherRevision":4,"otherPlace":$finalPage,
                    "previous":null,"otherPrevious":$previous,"tied":false}"""
                "restore" -> """{"revision":5,"place":$here,"otherRevision":9,"otherPlace":$time,
                    "previous":null,"otherPrevious":null,"tied":true}"""
                else -> error("Unexpected move")
            }
        }
        assertEquals(1, store.flush(s))
        install(text.patch { put("place", finalPage); put("previous", previous) }, sound.patch { put("place", finalAudio) })
        val option = positions.returnPlaces(book, finishing = true).single()
        assertFalse(positions.restore(option))
        open.close()
        assertTrue(positions.restore(option))
        assertEquals(1, store.flush(s))
        assertEquals(listOf("complete", "restore"), moves.map { it.str("action") })
        assertEquals(4L, moves.last().long("base"))
        assertEquals(8L, moves.last().long("otherBase"))
        assertTrue(pending().isEmpty())
        assertTrue(positions.returnPlaces(book).isEmpty())
        assertTrue(dao.entry(s.binding, "a")!!.confirmed.bool("tied"))
        assertEquals(9L, dao.entry(s.binding, "a")!!.confirmed.revision("place"))
        val again = progress.open(book, this)!!
        assertEquals(.52, read().totalProgression, 0.0)
        assertEquals(150.0, heard().seconds!!, 0.0)
        assertEquals(ReadStatus.READING, read().status)
        assertEquals(ReadStatus.READING, heard().status)
        again.close()
        assertTrue(pending().isEmpty())
    }

    private suspend fun shown() = NativePositions.alongStamp(s,
        dao.entry(s.binding, "e")!!.json, dao.entry(s.binding, "a")!!.json, h.audio.recording(a.key, voice)!!.proofOf)

    @Test fun `only an explicit choice can retie two established keep together places`() = runBlocking {
        fun together(row: JsonObject) = row.patch { put("follow", "together") }
        install(together(text), together(sound))
        assertTrue(positions.beginAlong(book, shown(), explicit = false))
        listening.heard(voice, 162.5, heard().localRevision)
        assertFalse(pending().single().body.bool("consent"))
        positions.endAlong()
        val first = shown()
        listening.heard(voice, 170.0, heard().localRevision)
        assertFalse(positions.beginAlong(book, first, explicit = true))
        assertTrue(positions.beginAlong(book, shown(), explicit = true))
        listening.heard(voice, 70.5, heard().localRevision)
        val choice = pending().last().body
        assertTrue(choice.bool("consent"))
        assertEquals("rewind", choice.str("action"))
        assertEquals(7L, choice.long("base"))
        assertEquals(1L, choice.long("otherBase"))
        assertEquals("map", choice.str("mapId"))
        assertEquals(5L, choice.long("pairRevision"))
        assertEquals(9L, choice.long("followRevision"))
        positions.endAlong()
        listening.heard(voice, 90.0, heard().localRevision)
        assertFalse(pending().last().body.bool("consent"))
    }

    @Test fun `changing either revision pair map or preference invalidates the displayed choice`() = runBlocking {
        val before = shown()
        assertFalse(positions.beginAlong(book, null, explicit = true))
        for ((page, audio) in listOf(
            text.patch { put("place", text.obj("place")!!.patch { put("revision", 2) }) } to sound,
            text to sound.patch { put("place", sound.obj("place")!!.patch { put("revision", 8) }) },
            text.patch { put("pairRevision", 6) } to sound,
            text to sound.patch { put("pairRevision", 6) },
            text.patch { put("mapId", "new") } to sound.patch { put("mapId", "new") },
            text.patch { put("followRevision", 10) } to sound.patch { put("followRevision", 10) },
        )) {
            install()
            assertTrue(positions.beginAlong(book, before, explicit = true))
            install(page, audio)
            assertFalse(positions.hasConsent(book))
            assertFalse(positions.beginAlong(book, before, explicit = true))
        }
    }

    @Test fun `a matching local receipt advances permission but an unrelated catalog never does`() = runBlocking {
        assertTrue(positions.beginAlong(book, shown(), explicit = true))
        listening.heard(voice, 162.5, heard().localRevision)
        val op = pending().single()
        val page = text.patch { put("place", text.obj("place")!!.patch { put("revision", 2) }) }
        val audio = sound.patch { put("place", sound.obj("place")!!.patch { put("revision", 8) }) }
        dao.remove(s.binding, op.id)
        store.onPlaceReceipt!!.invoke(op, jsonObject("""{"revision":8,"otherRevision":2}"""))
        install(page, audio)
        assertTrue(positions.hasConsent(book))
        install(page.patch { put("place", page.obj("place")!!.patch { put("revision", 3) }) }, audio)
        assertFalse(positions.hasConsent(book))
        listening.heard(voice, 175.0, heard().localRevision)
        assertFalse(pending().single().body.bool("consent"))
    }

    @Test fun `consent follows only this read along session through offline saves`() = runBlocking {
        assertTrue(positions.beginAlong(book, shown(), explicit = false))
        val start = listening.started(voice, 300.0)!!
        assertTrue(pending().isEmpty())
        val move = listening.heard(voice, 162.5, start.state.localRevision)!!
        val operation = pending().single().body
        assertTrue(operation.bool("consent"))
        assertEquals(62.5, operation.obj("anchor")!!.num("offset"), 0.0)
        assertEquals("map", operation.str("mapId"))
        positions.endAlong()
        listening.heard(voice, 92.0, move.localRevision)
        val next = pending().last().body
        assertFalse(next.bool("consent"))
        assertEquals("rewind", next.str("action"))
        assertTrue(h.queue.listening.isEmpty())
    }

    @Test fun `offline Prologue rewind is visible even at the same revision and resolved once`() = runBlocking {
        val held = sound.patch {
            put("held", buildJsonArray { add(jsonObject("""{"id":"rewind","seconds":12.0,"revision":4,"updated":1}""")) })
        }
        install(audio = held)
        assertEquals(150.0, heard().seconds!!, 0.0)
        assertTrue(positions.hasConflict(book))
        assertFalse(positions.beginAlong(book, shown(), explicit = false))
        val shown = positions.conflicts().single()
        assertEquals("rewind", shown.id)
        assertTrue(shown.server.contains("0:00:12"))
        assertTrue(positions.resolve(shown, false))
        assertFalse(positions.resolve(shown, true))
        val op = pending().single()
        assertEquals("resolve", op.kind)
        assertEquals(7L, op.body.long("base"))
        assertEquals("accept", op.body.str("choice"))
        assertTrue(positions.hasConflict(book)) // Only a receipt and refreshed snapshot retire the hold.
    }

    @Test fun `a stale device answer cannot overwrite a newer server candidate`() = runBlocking {
        listening.heard(voice, 70.5, heard().localRevision)
        dao.update(pending().single().copy(error = "Changed"))
        fun remote(rev: Long) = sound.patch { put("place", buildJsonObject { put("seconds", 94.0); put("revision", rev) }) }
        install(audio = remote(8))
        val shown = positions.conflicts().single()
        install(audio = remote(9))
        assertFalse(positions.resolve(shown, true))
        assertEquals(70.5, heard().seconds!!, 0.0)
        assertTrue(positions.resolve(positions.conflicts().single(), false))
        assertEquals(94.0, heard().seconds!!, 0.0)
        assertTrue(pending().isEmpty())
    }

    @Test fun `bookmark management never moves progress and revoked marks cannot be replayed`() = runBlocking {
        val before = heard()
        val page = read()
        assertTrue(positions.addPage(book, page(.4)))
        assertTrue(positions.addAudio(voice, 182.5))
        val marks = positions.bookmarks(book)
        assertEquals(2, marks.size)
        assertTrue(positions.remove(marks.single { it.itemId == null }))
        assertEquals(page, read())
        assertEquals(before, heard())
        assertFalse(pending().any { it.kind == "place" })
        val mark = marks.single { it.itemId != null }
        assertTrue(positions.go(mark))
        assertEquals(182.5, heard().seconds!!, 0.0)
        assertNull(listening.playing)
        h.db.withTransaction { dao.retire(s.binding) }
        assertTrue(positions.bookmarks(book).isEmpty())
        assertFalse(positions.go(mark))
        assertFalse(positions.remove(mark))
    }

    private suspend fun action(scope: ProgressScope, action: ProgressAction, id: Long = book) =
        positions.progressOptions(id)!!.choices().single { it.scope == scope && it.action == action }

    private suspend fun supported(mode: String = "together") {
        val anchor = NativeAnchors.page(page(.45), "words", null).patch {
            put("revision", 2); put("finished", false); put("updated", 1234)
        }
        install(text.patch {
            put("progressActionsV1", true); put("place", anchor); put("tied", true); put("follow", mode)
        }, sound.patch {
            put("progressActionsV1", true); put("tied", true); put("follow", mode)
            put("place", sound.obj("place")!!.patch { put("seconds", 150.125); put("updated", 2345); put("revision", 8) })
        })
    }

    @Test fun manualMarksKeepExactPlacesAndTieAcrossOfflineReopen() = runBlocking {
        supported()
        val original = dao.entry(s.binding, "e")!!.confirmed.obj("place")!!
        val heardBefore = heard()
        assertTrue(positions.changeProgress(action(ProgressScope.EBOOK, ProgressAction.FINISH)))
        val queued = pending().single()
        assertEquals("progress", queued.kind)
        assertEquals("finish", queued.wire.str("action"))
        assertFalse(queued.wire.bool("both"))
        assertTrue("both" in queued.wire)
        assertEquals(2L, queued.wire.long("base"))
        assertEquals(8L, queued.wire.long("otherBase"))
        assertEquals("tracks", queued.wire.str("otherGeneration"))
        assertEquals(5L, queued.wire.long("pairRevision"))
        assertFalse("anchor" in queued.wire)
        assertEquals(heardBefore, heard())
        val entry = dao.entry(s.binding, "e")!!.json
        assertTrue(entry.bool("tied"))
        val place = entry.obj("place")!!
        assertTrue(place.bool("manual"))
        assertEquals(original.obj("anchor"), place.obj("anchor"))
        assertEquals(1234L, place.long("updated"))
        supported()
        val open = progress.open(book, this)!!
        assertEquals(ReadStatus.FINISHED, read().status)
        assertEquals(OpenAt.Local(page(.45).locatorJson, .45), open.target.value!!.at)
        open.close()
        assertTrue(positions.changeProgress(action(ProgressScope.EBOOK, ProgressAction.UNFINISHED)))
        assertEquals(ReadStatus.READING, read().status)
        assertEquals(.45, read().totalProgression, 0.0)
        assertEquals(heardBefore, heard())
        assertTrue(positions.changeProgress(action(ProgressScope.AUDIOBOOK, ProgressAction.FINISH)))
        assertNull(listening.heard(voice, 160.0, heardBefore.localRevision))
        assertEquals(150.125, heard().seconds!!, 0.0)
        assertEquals(150.125, listening.started(voice, 300.0)!!.at, 0.0)
        listening.playing = null
        assertTrue(positions.changeProgress(action(ProgressScope.AUDIOBOOK, ProgressAction.UNFINISHED)))
        assertFalse(heard().isDone)
        assertEquals(150.125, heard().seconds!!, 0.0)
        assertEquals(4, pending().size)
    }

    @Test fun explicitBothKeepsPlacesAndLostReceiptReplaysOriginalId() = runBlocking {
        supported("ask")
        assertTrue(positions.changeProgress(action(ProgressScope.BOTH, ProgressAction.FINISH)))
        val op = pending().single()
        assertTrue(op.wire.bool("both"))
        assertEquals(.45, read().totalProgression, 0.0)
        assertEquals(150.125, heard().seconds!!, 0.0)
        val page = dao.entry(s.binding, "e")!!.confirmed.obj("place")!!.patch {
            put("revision", 3); put("finished", true); put("manual", true)
        }
        val recording = dao.entry(s.binding, "a")!!.confirmed.obj("place")!!.patch {
            put("revision", 9); put("finished", true); put("manual", true)
        }
        respond = { assertEquals(op.wire, it); throw IOException("receipt lost") }
        assertTrue(runCatching { store.flush(s) }.exceptionOrNull() is IOException)
        assertTrue(pending().single().attempted)
        respond = {
            assertEquals(op.wire, it)
            """{"revision":3,"place":$page,"otherRevision":9,"otherPlace":$recording,"tied":true}"""
        }
        assertEquals(1, store.flush(s))
        assertTrue(pending().isEmpty())
        assertEquals(page, dao.entry(s.binding, "e")!!.confirmed.obj("place"))
        assertEquals(recording, dao.entry(s.binding, "a")!!.confirmed.obj("place"))
        val reopened = progress.open(book, this)!!
        assertEquals(OpenAt.Local(page(.45).locatorJson, .45), reopened.target.value!!.at)
        reopened.close()
        assertEquals(150.125, listening.started(voice, 300.0)!!.at, 0.0)
        listening.playing = null
    }

    @Test fun singleResetKeepsCompanionAndBookmarksWhileNaturalEndReplaysFromZero() = runBlocking {
        supported("apart")
        assertTrue(positions.addPage(book, page(.1)))
        val companion = read()
        assertTrue(positions.changeProgress(action(ProgressScope.AUDIOBOOK, ProgressAction.RESET)))
        val reset = pending().last()
        assertEquals("a", reset.item)
        assertEquals("reset", reset.wire.str("action"))
        assertFalse(reset.wire.bool("both"))
        assertEquals(companion, read())
        assertEquals(0.0, heard().seconds!!, 0.0)
        assertEquals(1, positions.bookmarks(book).size)
        listening.heard(voice, 300.0, heard().localRevision)
        assertEquals("complete", pending().last().wire.str("action"))
        assertEquals("place", pending().last().kind)
        assertTrue(positions.changeProgress(action(ProgressScope.AUDIOBOOK, ProgressAction.UNFINISHED)))
        assertEquals(300.0, heard().seconds!!, 0.0)
        assertEquals(0.0, listening.started(voice, 300.0)!!.at, 0.0)
        listening.playing = null
    }

    @Test fun downgradeHoldsSingleResetAndNeverReissuesItAsLegacyPairedReset() = runBlocking {
        supported()
        val choice = action(ProgressScope.AUDIOBOOK, ProgressAction.RESET)
        assertTrue(positions.changeProgress(choice))
        install()
        val op = pending().single()
        assertEquals("progress", op.kind)
        assertTrue(op.error != null)
        assertEquals(0, store.flush(s))
        assertFalse(positions.changeProgress(choice))
        assertEquals(150.0, heard().seconds!!, 0.0)
        assertTrue(runCatching { store.resolve(s.binding, op.id, true) }.isFailure)
        store.resolve(s.binding, op.id, false)
        val only = positions.progressOptions(book)!!.choices().single()
        assertEquals(ProgressScope.BOTH, only.scope)
        assertEquals(ProgressAction.RESET, only.action)
        assertTrue(positions.changeProgress(only))
        assertEquals("place", pending().single().kind)
        assertEquals("reset", pending().single().wire.str("action"))
    }

    @Test fun aNaturalAudioFinishAloneCannotSatisfyARequestForBoth() = runBlocking {
        supported("apart")
        val start = listening.started(voice, 300.0)!!
        val checkpoint = ProgressCheckpoint(action(ProgressScope.BOTH, ProgressAction.FINISH))
        listening.heard(voice, 295.0, start.state.localRevision, checkpoint)!!
        listening.playing = null
        assertFalse(checkpoint.finishedNaturally)
        assertNull(checkpoint.saved)
        assertEquals(ReadStatus.READING, read().status)
        assertEquals(ReadStatus.FINISHED, heard().status)
        assertEquals("complete", pending().single().wire.str("action"))
    }

    @Test fun onlyTheReceiptForTheFinalListenCanAdvanceTheResetConfirmation() = runBlocking {
        supported("apart")
        val start = listening.started(voice, 300.0)!!
        val checkpoint = ProgressCheckpoint(action(ProgressScope.EBOOK, ProgressAction.RESET))
        listening.heard(voice, 157.875, start.state.localRevision, checkpoint)!!
        listening.playing = null
        listening.send(voice)
        val question = checkNotNull(checkpoint.saved)
        val listen = pending().single()
        assertEquals(listen.id, question.shown.pendingListen)
        respond = { """{"revision":9}""" }
        assertEquals(1, store.flush(s))
        val acknowledged = positions.progressOptions(book)!!
        assertEquals(listen.id, acknowledged.acceptedListen)
        assertTrue(question.current(acknowledged) != null)
        assertNull(question.current(acknowledged.copy(acceptedListen = "another listen")))
        assertTrue(positions.changeProgress(question))
        assertEquals(9L, pending().single().wire.long("otherBase"))
        assertEquals(157.875, heard().seconds!!, 0.0)
    }

    @Test fun aNewerPageCannotBeAbsorbedByTheFinalPlayerSave() = runBlocking {
        supported("apart")
        val start = listening.started(voice, 300.0)!!
        val shown = action(ProgressScope.BOTH, ProgressAction.FINISH)
        val left = dao.entry(s.binding, "e")!!.confirmed
        val right = dao.entry(s.binding, "a")!!.confirmed
        install(left.patch { put("place", left.obj("place")!!.patch { put("revision", 3) }) }, right)
        val checkpoint = ProgressCheckpoint(shown)
        listening.heard(voice, 157.875, start.state.localRevision, checkpoint)!!
        listening.playing = null
        assertNull(checkpoint.saved)
        assertFalse(positions.changeProgress(shown))
        assertEquals("listen", pending().single().wire.str("action"))
        assertEquals(157.875, heard().seconds!!, 0.0)
    }

    @Test fun stalePairOrPositionCannotBeRetargeted() = runBlocking {
        supported()
        val shown = action(ProgressScope.BOTH, ProgressAction.RESET)
        val left = dao.entry(s.binding, "e")!!.confirmed
        val right = dao.entry(s.binding, "a")!!.confirmed
        install(left.patch { put("pairRevision", 6) }, right)
        assertFalse(positions.changeProgress(shown))
        assertTrue(pending().isEmpty())
        val current = action(ProgressScope.EBOOK, ProgressAction.RESET)
        assertTrue(positions.changeProgress(current))
        install(left.patch { put("pairRevision", 6) }, right.patch {
            put("place", right.obj("place")!!.patch { put("revision", 9); put("seconds", 88.0) })
        })
        assertTrue(pending().single().error != null)
        assertEquals(88.0, heard().seconds!!, 0.0)
        assertEquals(ReadStatus.READING, read().status)
        assertEquals(0, store.flush(s))
    }

    @Test fun oldStandaloneRecordingOffersOnlyItsOwnResetAndKeepsTheLegacyWireShape() = runBlocking {
        install(JsonObject(text - "pair"), JsonObject(sound - "pair"))
        val id = voice.removePrefix("ph:").toLong()
        h.dao.insertBook(bookRow(id).copy(hasText = false))
        h.audio.setBook(a.key, voice, id, separated = false)
        val option = positions.progressOptions(id)!!.choices().single()
        assertEquals(ProgressScope.AUDIOBOOK, option.scope)
        assertEquals(ProgressAction.RESET, option.action)
        assertTrue(positions.changeProgress(option))
        val op = pending().single()
        assertEquals("place", op.kind)
        assertNull(op.other)
        assertEquals("first", op.wire.obj("anchor")!!.str("sha256"))
        assertEquals(0.0, op.wire.num("seconds"), 0.0)
        assertFalse("both" in op.wire)
    }

    @Test fun standaloneEbookUsesNoCompanionAndTheNextTurnSupersedesItsManualMark() = runBlocking {
        h.audio.deleteRecording(a.key, voice)
        supported()
        val standalone = JsonObject(dao.entry(s.binding, "e")!!.confirmed - "pair")
        val other = JsonObject(dao.entry(s.binding, "a")!!.confirmed - "pair")
        install(standalone, other)
        val choices = positions.progressOptions(book)!!.choices()
        assertTrue(choices.all { it.scope == ProgressScope.EBOOK })
        assertTrue(positions.changeProgress(choices.single { it.action == ProgressAction.FINISH }))
        val mark = pending().single()
        assertNull(mark.other)
        assertFalse(mark.wire.bool("both"))
        assertFalse("otherGeneration" in mark.wire || "otherBase" in mark.wire)
        val open = progress.open(book, this)!!
        open.landed(open.target.value!!, page(.45))
        assertTrue(open.turn())
        open.report(page(.55))
        open.close()
        assertEquals("read", pending().last().wire.str("action"))
        assertFalse(pending().last().wire.bool("finished"))
        assertFalse(dao.entry(s.binding, "e")!!.json.obj("place")!!.bool("manual"))
        assertEquals(ReadStatus.READING, read().status)
        assertEquals(.55, read().totalProgression, 0.0)
    }

    @Test fun localPairPreservesTimeTieAndBookmarksWithoutCreatingServerOperations() = runBlocking {
        h.dao.insertBook(bookRow(18))
        val item = "folder:local"
        h.audio.insert(h.audio.recording(a.key, voice)!!.copy(itemId = item, bookId = 18))
        val page = ProgressState(page(.31).locatorJson, 1, .31, ReadStatus.READING)
        h.dao.saveState(ReadingStateEntity.of(a.key, 18, page))
        val before = listening.heard(item, 40.125, 0)!!
        h.audio.upsertTie(TieEntity(a.key, item, page.localRevision, before.localRevision, 118, 40.125))
        assertTrue(positions.addPage(18, page(.42)))
        assertTrue(positions.changeProgress(action(ProgressScope.BOTH, ProgressAction.FINISH, 18)))
        val done = listening.state(a.key, item)
        assertEquals(40.125, done.seconds!!, 0.0)
        assertEquals(ReadStatus.FINISHED, done.status)
        assertEquals(done.localRevision, h.audio.tie(a.key, item)!!.audioRevision)
        assertTrue(positions.changeProgress(action(ProgressScope.AUDIOBOOK, ProgressAction.UNFINISHED, 18)))
        assertEquals(40.125, listening.state(a.key, item).seconds!!, 0.0)
        assertEquals(ReadStatus.FINISHED, h.dao.state(a.key, 18)!!.status)
        assertTrue(positions.changeProgress(action(ProgressScope.EBOOK, ProgressAction.RESET, 18)))
        assertEquals(40.125, listening.state(a.key, item).seconds!!, 0.0)
        assertEquals(1, positions.bookmarks(18).size)
        assertTrue(pending().isEmpty())
    }

    @Test fun localBookPreservesItsExactLocatorAndNeverQueuesAnOperation() = runBlocking {
        h.dao.insertBook(bookRow(17))
        h.dao.saveState(ReadingStateEntity.of(a.key, 17, ProgressState(
            page(.27).locatorJson, 1, .27, ReadStatus.READING)))
        assertTrue(positions.changeProgress(action(ProgressScope.EBOOK, ProgressAction.FINISH, 17)))
        val reopened = progress.open(17, this)!!
        assertEquals(OpenAt.Local(page(.27).locatorJson, .27), reopened.target.value!!.at)
        reopened.close()
        assertTrue(positions.changeProgress(action(ProgressScope.EBOOK, ProgressAction.UNFINISHED, 17)))
        assertEquals(.27, h.dao.state(a.key, 17)!!.totalProgression, 0.0)
        assertTrue(positions.changeProgress(action(ProgressScope.EBOOK, ProgressAction.RESET, 17)))
        assertNull(h.dao.state(a.key, 17)!!.locatorJson)
        assertTrue(pending().isEmpty())
    }

    @Test fun localManualFinishSurvivesReopenButOnlyUntilANewActualTurn() = runBlocking {
        h.dao.insertBook(bookRow(17))
        h.dao.saveState(ReadingStateEntity.of(a.key, 17, ProgressState(
            page(.27).locatorJson, 1, .27, ReadStatus.READING)))
        assertTrue(positions.changeProgress(action(ProgressScope.EBOOK, ProgressAction.FINISH, 17)))
        val opened = progress.open(17, this)!!
        opened.landed(opened.target.value!!, page(.27))
        opened.report(page(.27))
        opened.close()
        assertEquals(ReadStatus.FINISHED, h.dao.state(a.key, 17)!!.status)
        val resumed = progress.open(17, this)!!
        resumed.landed(resumed.target.value!!, page(.27))
        assertTrue(resumed.turn())
        resumed.report(page(.35))
        resumed.close()
        val next = h.dao.state(a.key, 17)!!
        assertEquals(ReadStatus.READING, next.status)
        assertEquals(page(.35).locatorJson, next.locatorJson)
        assertFalse(next.markPending)
        assertTrue(pending().isEmpty())
    }

    @Test fun `a legacy baseline opens offline and a folder bookmark stays local`() = runBlocking {
        val only = ServerRecord("/body/DocFragment[5]/body/p[2]", .3, null, null)
        h.dao.insertBook(bookRow(17))
        val old = ReadingStateEntity.of(a.key, 17, ProgressState(baseline = only))
        h.dao.saveState(old)
        val open = progress.open(17, this)!!
        assertEquals(OpenAt.Server(only), open.target.value!!.at)
        open.close()
        assertEquals(old, h.dao.state(a.key, 17))
        h.dao.saveState(old.copy(markPending = true, dirty = true))
        val reset = progress.open(17, this)!!
        assertEquals(OpenAt.Beginning, reset.target.value!!.at)
        reset.close()
        assertEquals(PushResult.NOTHING_TO_SEND, progress.push(a.key, 17))
        listening.ask("legacy")
        assertEquals(PushResult.NOTHING_TO_SEND, listening.push(a.key, "legacy"))
        assertTrue(positions.addPage(17, page(.3)))
        assertFalse(positions.bookmarks(17).single().hosted)
        assertTrue(pending().isEmpty())
    }
}
