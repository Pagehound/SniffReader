package codes.noli.sniffreader.data.pagehound

import androidx.datastore.preferences.core.edit
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.Covers
import codes.noli.sniffreader.data.EditionAliases
import codes.noli.sniffreader.data.Harness
import codes.noli.sniffreader.data.PlainBox
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.libraryBooks
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.CollectionBookEntity
import codes.noli.sniffreader.data.local.CollectionEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.ReadingStateEntity
import codes.noli.sniffreader.data.local.SeriesEntity
import codes.noli.sniffreader.data.local.TieEntity
import codes.noli.sniffreader.data.local.Unsent
import codes.noli.sniffreader.data.remote.CwaClient
import codes.noli.sniffreader.data.shelfCopies
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.Choice
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.ReadStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeCatalogTest {
    private val h = Harness()
    private val session = PagehoundSession("https://catalog.invalid", "dev", "user", "instance", 7, "binding",
        download = true, analyze = true, manage = false, metadata = true)
    private val accounts = AccountStore(h.accountData, PlainBox, nativeOnly = true)
    private val offline = OkHttpClient.Builder().addInterceptor { error("unexpected network request") }.build()
    private val client = PagehoundClient(offline, h.accountData, PlainBox)
    private val store = PagehoundStore(h.db, client)
    private val native = h.db.pagehound()
    private val media = NativeMedia(h.db, client, accounts, h.files)
    private val positions = NativePositions(h.db, client, store, accounts, h.queue)
    private val removedMaps = mutableListOf<Long>()
    private val removedWaveforms = mutableListOf<Long>()
    private val catalog = NativeCatalog(h.db, client, h.files, media, positions).also {
        it.store = store
        it.removeMap = { _, id -> removedMaps.add(id) }
        it.removeWaveforms = { _, id -> removedWaveforms.add(id) }
    }
    private lateinit var account: Account
    private val key get() = account.key

    @Before fun signIn() = runBlocking {
        h.accountData.edit { it[PagehoundClient.SESSION] = Json.encodeToString(session) }
        account = accounts.current()!!
    }

    @After fun close() = h.close()

    private fun edition(
        id: String, book: Long, mate: String? = null, version: Char = 'a',
        download: Boolean = true, editable: Boolean = true, revision: Long = 1,
    ): PagehoundEntry {
        val audio = book < 0
        val hashes = listOf(version.toString().repeat(64), "c".repeat(64))
        val generation = NativeMedia.generation(hashes)
        return PagehoundEntry(session.binding, id, book, """{
            "id":"$id","kind":"${if (audio) "audio" else "epub"}","library":"${if (audio) "spoken" else "text"}",
            "title":"The Orchard","author":"Dev Writer","description":"A test edition","series":"Seasons",
            "number":"2.5","genres":["Fantasy"],"narrators":["Dev Reader"],"added":1800000000000,
            "generation":"$generation","pair":${mate?.let { "\"$it\"" } ?: "null"},"pairRevision":$revision,
            "tracks":[{"path":"/v1/files/1","seconds":20.5,"bytes":118,"sha256":"${hashes[0]}"},
                      {"path":"/v1/files/2","seconds":42.5,"bytes":294,"sha256":"${hashes[1]}"}],
            "chapters":[{"title":"I","start":0,"end":20.5},{"title":"II","start":20.5,"end":63}],
            "place":{"revision":5,"seconds":28.5,"spine":1,"paragraph":7,"finished":false,"updated":10},
            "canDownload":$download,"canEditMetadata":$editable,"metadataRevision":2
        }""")
    }

    private val text = edition("text", PAGEHOUND_IDS + 1, "audio")
    private val audio = edition("audio", -PAGEHOUND_IDS - 2, "text")
    private val another = edition("second", -PAGEHOUND_IDS - 3)
    private val shelf = jsonObject("""{"id":"s1","name":"Rainy day","revision":4,"shared":false,"items":["text","audio"]}""")

    /** Reproduce the install callback boundary. During projection the mapping still describes the old shelf. */
    private suspend fun install(vararg entries: PagehoundEntry, shelves: List<JsonObject> = listOf(shelf)) = h.db.withTransaction {
        catalog.project(account, session, entries.toList(), shelves)
        native.retire(session.binding)
        native.putEntries(entries.toList())
        native.putSnapshot(PagehoundSnapshot(session.binding, "test", "[]", 1))
    }

    private suspend fun books() = libraryBooks(h.dao.library(key), h.dao.series(key)).associateBy { it.bookId }

    @Test fun shelfAliasesAreScopedToTheActiveLibraryAndRetireWithTheEdition() = runBlocking {
        val original = BookEntity(key, 5, "00000000-1234-4abc-9199-333333333333", "Old title", "old", "A. Writer", null, 1)
        h.dao.insertBook(original)
        val generation = text.json.str("generation")
        val digest = "6399f7be22df0d3a5159368197d7cbf95196c1ba7c6997887f2534ba386f02c8"
        val data = text.confirmed.patch {
            put("aliases", Json.parseToJsonElement("""[{"source":"ebook-copy-v1","id":"$generation:$digest"}]"""))
        }
        install(text.copy(data = data.toString()), audio)
        val links = native.observeCopyAliases(session.binding)
        assertTrue(native.observeCopyAliases("another-binding").first().isEmpty())
        val rows = h.dao.library(key)
        val books = libraryBooks(rows, h.dao.series(key))
        val aliases = EditionAliases.from(links.first())
        assertEquals(mapOf(5L to text.bookId), shelfCopies(books, rows, aliases).parent)
        install(shelves = emptyList())
        assertTrue(links.first().isEmpty())
        assertEquals(original, h.dao.book(key, 5))
    }

    @Test fun copiesOfAnEbookAreReadFromTheStoredCatalog() = runBlocking {
        fun edition(item: String, bookId: Long, copies: String?) = text.copy(item = item, bookId = bookId,
            data = text.confirmed.patch {
                put("id", item)
                put("pair", "")
                if (copies != null) put("copies", Json.parseToJsonElement(copies))
            }.toString())
        val links = native.observeCopyAliases(session.binding)
        val id = text.bookId + 20
        suspend fun titles(vararg rows: PagehoundEntry): Int {
            install(*rows)
            val library = h.dao.library(key)
            val books = libraryBooks(library, h.dao.series(key))
            return shelfCopies(books, library, EditionAliases.from(links.first())).titles(books).size
        }
        // A catalog saved before the server sent copies, then a delta for just one side.
        assertEquals(2, titles(edition("one", id, null), edition("two", id + 1, null)))
        assertTrue(links.first().isEmpty())
        assertEquals(2, titles(edition("one", id, "[]"), edition("two", id + 1, "[]")))
        assertTrue(links.first().isEmpty())
        assertEquals(1, titles(edition("one", id, null), edition("two", id + 1, """["one"]""")))
        assertEquals(1, titles(edition("one", id, """["two","elsewhere"]"""), edition("two", id + 1, """["one"]""")))
    }

    @Test fun restoredLibraryKeepsBothDownloadDecisionsAndStableEditionIds() = runBlocking {
        val libraries = listOf(jsonObject("""{"id":"spoken","name":"Audio"}"""), jsonObject("""{"id":"text","name":"Books"}"""))
        val snapshot = PagehoundCatalog("one", libraries, listOf(text.json, audio.json), listOf(shelf))
        suspend fun sync(data: PagehoundCatalog) {
            store.install(session, data) { catalog.project(account, session, it, data.collections) }
        }
        sync(snapshot)
        h.dao.setChoice(key, text.bookId, Choice.REMOVED, DownloadState.ABSENT)
        h.dao.setOpened(key, text.bookId, 321L)
        h.audio.setChoice(key, audio.audioId, Choice.WANTED, DownloadState.READY)
        sync(snapshot.copy(snapshot = "revoked", items = emptyList(), collections = emptyList()))
        assertTrue(books().isEmpty())
        assertTrue(h.dao.collections(key).isEmpty())
        sync(snapshot.copy(snapshot = "restored", items = snapshot.items.reversed()))
        val restored = h.dao.book(key, text.bookId)!!
        assertEquals(Choice.REMOVED, restored.choice)
        assertEquals(321L, restored.lastOpenedAt)
        val recording = h.audio.recording(key, audio.audioId)!!
        assertEquals(Choice.WANTED, recording.choice)
        assertEquals(DownloadState.ABSENT, recording.audio)
        assertEquals(setOf(text.bookId), books().keys)
    }

    @Test fun explicitPairOnlyAndBothPlaceMergesSeeTheNewRows() = runBlocking {
        install(audio, another, text)
        val books = books()
        assertEquals(setOf(text.bookId, another.bookId), books.keys)
        val pair = books.getValue(text.bookId)
        assertEquals("orchard", pair.sortTitle)
        assertEquals(listOf("Dev Writer"), pair.authors)
        assertEquals(listOf("Fantasy"), pair.tags)
        assertEquals("Seasons", pair.seriesName)
        assertEquals(2.5, pair.seriesIndex!!, 0.0)
        assertEquals(pair.seriesId, books.getValue(another.bookId).seriesId)
        assertFalse(books.getValue(another.bookId).hasText)
        val sound = pair.audio!!
        assertEquals(audio.audioId, sound.itemId)
        assertEquals(listOf("Dev Reader"), sound.narrators)
        assertEquals(listOf("I", "II"), sound.chapters.map { it.title })
        val recording = h.audio.recording(key, audio.audioId)!!
        assertEquals(63.0, recording.seconds, 0.0)
        assertEquals(listOf(0.0, 20.5), AudioText.files(recording.files).map { it.start })
        assertEquals(28.5, h.audio.state(key, audio.audioId)!!.seconds!!, 0.0)
        assertEquals(ReadStatus.READING, h.dao.state(key, text.bookId)!!.status)
        assertEquals(listOf(text.bookId), h.dao.observeCollections(key).first().map { it.bookId })
        assertEquals(0, h.dao.observeUnsent(key).first())
    }

    @Test fun optimisticSplitAndJoinRestoreMembershipAndKeepLocalListening() = runBlocking {
        install(text, audio)
        val row = h.dao.collections(key).single()
        h.audio.setChoice(key, audio.audioId, Choice.WANTED, DownloadState.READY)
        val state = h.audio.state(key, audio.audioId)!!
        h.db.withTransaction {
            store.enqueue(session.binding, text.item, "separate", buildJsonObject { put("other", audio.item) })
            catalog.reproject(account, session)
        }
        assertEquals(setOf(text.bookId, audio.bookId), books().keys)
        assertEquals(setOf(text.bookId, audio.bookId), h.dao.collectionBooks(row.id).map { it.bookId }.toSet())
        assertEquals(DownloadState.READY, h.audio.recording(key, audio.audioId)!!.audio)
        h.db.withTransaction {
            store.enqueue(session.binding, text.item, "join", buildJsonObject { put("other", audio.item) })
            catalog.reproject(account, session)
        }
        assertEquals(setOf(text.bookId), books().keys)
        assertEquals(listOf(text.bookId), h.dao.collectionBooks(row.id).map { it.bookId })
        assertEquals(state, h.audio.state(key, audio.audioId))
    }

    @Test fun aShareKeepsBothDownloadsAndTheTieButInvalidatesOnlyTheMovedArtwork() = runBlocking {
        val mine = text.copy(data = text.confirmed.patch {
            put("visibility", "private"); put("audienceRevision", 1); put("cover", "/v1/covers/text")
        }.toString())
        install(mine, audio)
        val epub = h.files.epub(account, text.bookId).apply { writeText("original bytes") }
        val art = h.files.catalogCover(account, text.bookId, "old").apply { writeText("private cover") }
        h.dao.setChoice(key, text.bookId, Choice.WANTED, DownloadState.READY)
        h.dao.setFile(key, text.bookId, epub.path, "original", 5)
        h.dao.setCover(key, text.bookId, art.path)
        h.audio.setChoice(key, audio.audioId, Choice.WANTED, DownloadState.READY)
        h.audio.putProof(key, audio.audioId, text.bookId, Proof.PROVEN, "verified")
        val tie = TieEntity(key, audio.audioId, 1, 2, 15, 0.7)
        h.audio.upsertTie(tie)
        val promoted = mine.copy(data = mine.confirmed.patch {
            put("visibility", "shared"); put("audienceRevision", 2); put("library", "spoken")
        }.toString())
        install(promoted, audio)
        assertEquals("original bytes", epub.readText())
        assertFalse(art.exists())
        assertNull(h.dao.book(key, text.bookId)!!.coverFile)
        assertEquals(DownloadState.READY, h.dao.book(key, text.bookId)!!.downloadState)
        assertEquals(DownloadState.READY, h.audio.recording(key, audio.audioId)!!.audio)
        assertEquals(Proof.PROVEN, h.audio.recording(key, audio.audioId)!!.proof)
        assertEquals(tie, h.audio.tie(key, audio.audioId))
        assertTrue(removedMaps.isEmpty())

        val negotiated = session.copy(privateLibrariesV1 = true)
        h.accountData.edit { it[PagehoundClient.SESSION] = Json.encodeToString(negotiated) }
        assertFalse(catalog.edit(store, account, negotiated, text.bookId, series = "Private series", audience = 1))
        assertTrue(native.pending(session.binding).isEmpty())
        assertTrue(catalog.edit(store, account, negotiated, text.bookId, series = "Shared series", audience = 2))
        assertEquals(2L, native.pending(session.binding).single().wire.integer("audienceRevision"))
    }

    @Test fun refreshPreservesChoicesAndProofButReplacementsAndLostGrantsDiscardCopies() = runBlocking {
        install(text, audio)
        val epub = h.files.epub(account, text.bookId).apply { writeText("version one") }
        h.dao.setChoice(key, text.bookId, Choice.WANTED, DownloadState.READY)
        h.dao.setFile(key, text.bookId, epub.path, "original", 5)
        h.dao.setOpened(key, text.bookId, 1234)
        h.audio.setChoice(key, audio.audioId, Choice.WANTED, DownloadState.READY)
        h.audio.putProof(key, audio.audioId, text.bookId, Proof.PROVEN, "verified")
        h.audio.setFirst(key, audio.audioId, text.bookId, 15, 0.7)
        val tie = TieEntity(key, audio.audioId, 1, 2, 15, 0.7)
        h.audio.upsertTie(tie)
        val recording = h.audio.recording(key, audio.audioId)
        val book = h.dao.book(key, text.bookId)
        install(audio, text)
        assertEquals(book, h.dao.book(key, text.bookId))
        assertEquals(recording, h.audio.recording(key, audio.audioId))
        assertEquals(tie, h.audio.tie(key, audio.audioId))
        assertTrue(epub.isFile)
        assertTrue(removedMaps.isEmpty())

        val next = edition("text", text.bookId, "audio", version = 'b')
        install(next, audio)
        assertFalse(epub.exists())
        assertNull(h.dao.book(key, text.bookId)!!.partialMd5)
        assertEquals(DownloadState.WAITING, h.dao.book(key, text.bookId)!!.downloadState)
        assertEquals(1234L, h.dao.book(key, text.bookId)!!.lastOpenedAt)
        assertEquals(Proof.UNKNOWN, h.audio.recording(key, audio.audioId)!!.proof)
        assertNull(h.audio.tie(key, audio.audioId))
        assertEquals(listOf(text.bookId), removedMaps)
        assertEquals(DownloadState.READY, h.audio.recording(key, audio.audioId)!!.audio)

        val part = h.files.part(account, text.bookId).apply { writeText("interrupted") }
        install(edition("text", text.bookId, "audio", version = 'b', download = false),
            edition("audio", audio.bookId, "text", download = false))
        assertFalse(part.exists())
        assertEquals(DownloadState.ABSENT, h.dao.book(key, text.bookId)!!.downloadState)
        assertEquals(DownloadState.ABSENT, h.audio.recording(key, audio.audioId)!!.audio)
        assertEquals(Choice.WANTED, h.audio.recording(key, audio.audioId)!!.choice)
    }

    @Test fun waveformsLeaveWithTheirOwnRecording() = runBlocking {
        install(text, audio, another)
        install(edition("text", text.bookId, "audio", version = 'b'), audio, another)
        assertTrue(removedWaveforms.isEmpty())
        val replaced = edition("audio", audio.bookId, "text", version = 'b')
        install(text, replaced, another)
        assertEquals(listOf(audio.bookId), removedWaveforms)
        install(text, replaced)
        assertEquals(listOf(audio.bookId, another.bookId), removedWaveforms)
        catalog.clear(account, session)
        assertTrue(removedWaveforms.drop(2).contains(audio.bookId) && removedWaveforms.none { it > 0 })
    }

    @Test fun lostGrantRetainsPlacesUntilSignOutAndNeverDropsFolderOrLegacyRows() = runBlocking {
        val local = BookEntity(key, 6, "folder", "Local", "local", "Writer", null, 5,
            seriesId = 4, ownGenres = "Chosen", downloadState = DownloadState.READY)
        val place = ReadingStateEntity(key, 6, "local place", dirty = true)
        val legacy = CollectionEntity(10, key, "Old", serverId = 8, serverName = "Old shelf")
        val member = CollectionBookEntity(legacy.id, 6, Unsent.ADD)
        h.dao.insertBook(local)
        h.dao.upsertSeries(listOf(SeriesEntity(key, 4, "Seasons", "seasons")))
        h.dao.upsertState(place)
        h.dao.insertCollection(legacy)
        h.dao.putCollectionBook(member)
        val copy = h.files.epub(account, 6).apply { writeText("local") }
        install(text, audio)
        val sound = h.audio.state(key, audio.audioId)!!
        install(edition("text", text.bookId))
        assertNull(h.audio.recording(key, audio.audioId))
        assertEquals(sound, h.audio.state(key, audio.audioId))
        assertTrue(text.bookId in removedMaps)
        install(shelves = emptyList())
        assertNotNull(h.dao.state(key, text.bookId))
        assertEquals(setOf(6L), books().keys)
        catalog.clear(account, session)
        assertNull(h.dao.state(key, text.bookId))
        assertNull(h.audio.state(key, audio.audioId))
        assertEquals(local, h.dao.books(key).single())
        assertEquals(place, h.dao.state(key, 6))
        assertEquals(legacy, h.dao.collections(key).single())
        assertEquals(member, h.dao.collectionBooks(legacy.id).single())
        assertEquals("local", copy.readText())
    }

    @Test fun cachedCoversRemainSeparateAndSignOutCleansOnlyThisBindingsArt() = runBlocking {
        val textArt = text.copy(data = text.json.patch { put("cover", "/v1/covers/text") }.toString())
        val soundArt = audio.copy(data = audio.json.patch { put("cover", "/v1/covers/audio") }.toString())
        install(textArt, soundArt)
        val other = h.files.audioCover(account, "folder:dev", 1L).apply { writeText("local") }
        fun prepared(e: PagehoundEntry) = h.files.catalogCover(account, e.bookId,
            e.json.str("generation") + "/" + e.json.str("cover")).apply { writeText("cached") }
        val portrait = prepared(textArt)
        val square = prepared(soundArt)
        catalog.covers = Covers(h.dao, CwaClient(offline), h.files)
        catalog.refreshArt(account, session)
        assertEquals(portrait.path, h.dao.book(key, text.bookId)!!.coverFile)
        assertEquals(square.path, h.audio.recording(key, audio.audioId)!!.coverFile)
        catalog.clear(account.copy(server = "changed", library = key), session)
        assertFalse(square.exists())
        assertFalse(portrait.exists())
        assertTrue(other.exists())
    }

    @Test fun failedInstallLeavesTheLastCompleteShelfAndDownloads() = runBlocking {
        install(text, audio)
        val epub = h.files.epub(account, text.bookId).apply { writeText("kept") }
        val before = books()
        val wrong = audio.copy(data = JsonObject(audio.json - "place").toString())
        try {
            install(wrong, shelves = emptyList())
            throw AssertionError("incomplete place accepted")
        } catch (_: PagehoundError) {
            // A bad late row rolls the entire snapshot back.
        }
        assertEquals(before, books())
        assertEquals("kept", epub.readText())
        assertEquals("Rainy day", h.dao.collections(key).single().name)
    }

    @Test fun collectionActionsAreScopedAndReplayedOverTheServerMembership() = runBlocking {
        val shared = jsonObject("""{"id":"public","name":"Shared","revision":1,"shared":true,"items":[]}""")
        install(text, audio, another, shelves = listOf(shelf, shared))
        val old = h.dao.collections(key).first { !it.shared }
        val public = h.dao.collections(key).first { it.shared }
        assertTrue(old.id < 0)
        assertFalse(catalog.rename(account, session, public.id, "Mine"))
        assertFalse(catalog.delete(account, session, public.id))
        assertFalse(catalog.setBook(account, session, public.id, text.bookId, true))
        assertNull(catalog.create(account, session, "Bad", 123))
        assertTrue(native.pending(session.binding).isEmpty())
        val made = catalog.create(account, session, "Weekend", another.bookId)!!
        assertTrue(catalog.rename(account, session, old.id, "Clouds"))
        assertTrue(catalog.setBook(account, session, old.id, text.bookId, false))
        install(another, text, audio, shelves = listOf(shelf, shared))
        assertEquals("Clouds", h.dao.collection(old.id)!!.name)
        assertTrue(h.dao.collectionBooks(old.id).isEmpty())
        assertEquals(another.bookId, h.dao.collectionBooks(made).single().bookId)
        assertEquals(setOf("text", "audio"), native.pending(session.binding).filter { it.body.str("action") == "remove" }
            .map { it.body.str("member") }.toSet())
        assertTrue(native.pending(session.binding).all { it.kind == "collection" })
    }

    @Test fun acknowledgedCreateSurvivesLostRefreshAndKeepsItsRemainingAdd() = runBlocking {
        install(another, shelves = emptyList())
        val id = catalog.create(account, session, "Selected", another.bookId)!!
        val operations = native.pending(session.binding)
        val create = operations.first()
        val receipt = buildJsonObject { put("revision", 8) }
        h.db.withTransaction {
            native.acknowledgeCollection(create, receipt)
            native.remove(session.binding, create.id)
            native.update(operations.last().after(create, receipt))
            catalog.reproject(account, session)
        }
        assertEquals("Selected", h.dao.collection(id)!!.name)
        assertEquals(another.bookId, h.dao.collectionBooks(id).single().bookId)
        assertTrue(catalog.rename(account, session, id, "Next"))
        assertEquals(8L, native.pending(session.binding).last().body.long("base"))
    }

    @Test fun anUnacknowledgedRenameCannotCarryOldMembershipOverAnotherDevicesRevision() = runBlocking {
        install(text, audio)
        val id = h.dao.collections(key).single().id
        assertTrue(catalog.rename(account, session, id, "Pending"))
        val newer = shelf.patch { put("revision", 9) }
        install(text, audio, shelves = listOf(newer))
        assertFalse(catalog.setBook(account, session, id, text.bookId, false))
        assertEquals(4L, native.pending(session.binding).single().body.long("base"))
        assertEquals(listOf(text.bookId), h.dao.collectionBooks(id).map { it.bookId })
    }

    @Test fun recreatedCollectionAndDeniedMetadataRejectStaleActions() = runBlocking {
        val denied = edition("text", text.bookId, editable = false)
        install(denied)
        val id = h.dao.collections(key).single().id
        install(denied, shelves = emptyList())
        install(denied)
        assertNotEquals(id, h.dao.collections(key).single().id)
        assertFalse(catalog.rename(account, session, id, "Stale"))
        assertFalse(catalog.edit(store, account, session, text.bookId, series = "Denied"))
        assertTrue(native.pending(session.binding).isEmpty())
        install(edition("text", text.bookId))
        assertTrue(catalog.edit(store, account, session, text.bookId, series = "New", number = 3.5))
        assertEquals("New", books().getValue(text.bookId).seriesName)
        assertEquals("Seasons", native.byBook(session.binding, text.bookId)!!.confirmed.str("series"))
    }
}
