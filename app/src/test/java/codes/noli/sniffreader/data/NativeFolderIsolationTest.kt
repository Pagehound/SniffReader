package codes.noli.sniffreader.data

import androidx.datastore.preferences.core.edit
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.epub.ReadiumEpubReader
import codes.noli.sniffreader.data.epub.contentOf
import codes.noli.sniffreader.data.folder.AudioScan
import codes.noli.sniffreader.data.folder.FolderLibrary
import codes.noli.sniffreader.data.folder.IndexedBook
import codes.noli.sniffreader.data.folder.Opened
import codes.noli.sniffreader.data.folder.folderIds
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.CollectionBookEntity
import codes.noli.sniffreader.data.local.CollectionEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.ListeningStateEntity
import codes.noli.sniffreader.data.local.ReadingStateEntity
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.SeriesEntity
import codes.noli.sniffreader.data.local.Unsent
import codes.noli.sniffreader.data.pagehound.LocalPreferences
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.pagehound.PagehoundClient
import codes.noli.sniffreader.data.pagehound.PagehoundEntry
import codes.noli.sniffreader.data.pagehound.PagehoundSession
import codes.noli.sniffreader.data.pagehound.PagehoundStore
import codes.noli.sniffreader.data.pagehound.long
import codes.noli.sniffreader.data.pagehound.str
import codes.noli.sniffreader.data.remote.CwaClient
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.domain.FolderBook
import codes.noli.sniffreader.domain.FolderTrack
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.TrackTags
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** One v11 account key, two folder grants and a native binding. All media and remote items are synthetic. */
@RunWith(AndroidJUnit4::class)
class NativeFolderIsolationTest {
    private val h = Harness()
    private val accounts = AccountStore(h.accountData, PlainBox, nativeOnly = true)
    private val offline = OkHttpClient.Builder().addInterceptor { error("Unexpected network request") }.build()
    private val client = PagehoundClient(offline, h.accountData, PlainBox)
    private val native = h.db.pagehound()
    private val covers = Covers(h.dao, CwaClient(offline), h.files)
    private val recordings = Recordings(h.db, h.dao, h.audio, h.absClient, accounts, h.absAccounts, covers,
        h.files, h.progress, h.listening, h.sounds, h.voice, h.queue).also { it.store = PagehoundStore(h.db, client) }
    private val folder = FolderLibrary(h.dao, accounts, h.folder, h.files, covers,
        ReadiumEpubReader(ApplicationProvider.getApplicationContext()), h.progress, recordings::partFrom, recordings::parting, db = h.db)
    private val grant = "tree:Books"
    private val binding = "dev-binding"
    private val hosted = PAGEHOUND_IDS + 5
    private val narration = "ph:${-hosted}"
    private lateinit var account: Account
    private val key get() = account.key

    @Before fun start() = runBlocking {
        h.accounts.save("https://legacy.invalid", "dev", "test")
        h.absAccounts.save(h.abs.url, "dev", "test", "test")
        accounts.useFolder(grant, h.folder.keep(grant)!!)
        accounts.chooseAudio(grant, "Books")
        val session = PagehoundSession("https://example.invalid", "dev", "u", "i", 1, binding, true, false, false, false)
        h.accountData.edit { it[PagehoundClient.SESSION] = Json.encodeToString(session) }
        account = accounts.current()!!
    }

    @After fun close() = h.close()

    private fun book(id: Long, title: String) = BookEntity(key, id, "id-$id", title, title, "Ann Author", null,
        0, detailsAt = 1, hasText = id > 0, downloadState = if (id > 0) DownloadState.READY else DownloadState.ABSENT)

    private fun recording(id: String, display: Long, title: String) = RecordingEntity(key, id, display, title,
        "Ann Author", "", null, "", null, null, null, 100.0, "", "", 1, 1, 1, audio = DownloadState.READY)

    private suspend fun scan(title: String): String {
        val book = FolderBook(listOf(FolderTrack("Ann Author - $title.m4b", "track-$title", 10, TrackTags(100000))), "Books")
        assertTrue(recordings.updateFolder(account, AudioScan(listOf(IndexedBook(book))), accounts.audioFolder.first()))
        return book.itemId
    }

    private suspend fun ebook(title: String): Long {
        h.folder.put("$title.epub", epub(title))
        assertEquals(SyncResult.OK, folder.check(account, thorough = true))
        return h.dao.files(key).single { it.path == "$title.epub" }.bookId!!
    }

    private fun entry(id: Long, follow: String = "apart", revision: Int = 2) = PagehoundEntry(binding,
        "item-$id", id, """{"generation":"edition","pairRevision":1,"follow":"$follow","followRevision":$revision,"canDownload":true}""")

    @Test fun scansAndRemovalRespectEditionOwnershipEvenWithIdenticalBytes() = runBlocking {
        val original = h.folder.put("Sea.epub", epub("Sea", series = "Private"))
        val same = contentOf(original)
        val other = listOf(1L, 7L, PAGEHOUND_IDS - 1, hosted).map { id ->
            book(id, "Sea").copy(partialMd5 = same.md5, fileSize = same.size, epubFile = h.files.epub(account, id).apply { writeText("kept") }.path)
        }
        h.dao.upsertBooks(other)
        val unrelated = SeriesEntity(key, 99, "Server", "server")
        h.dao.upsertSeries(listOf(unrelated))
        val orphan = ReadingStateEntity(key, 2L, "unresolved", .2, ReadStatus.READING)
        val pages = other.map { ReadingStateEntity(key, it.bookId, "page", .5, ReadStatus.READING, dirty = true) } + orphan
        for (place in pages) h.dao.upsertState(place)
        val copies = other.map { h.files.copy(account, it.bookId, same).apply { writeText("kept") } }
        assertEquals(SyncResult.OK, folder.check(account, true))
        val local = h.dao.folderIds(key).single()
        assertTrue(local in 1L until PAGEHOUND_IDS && other.none { it.bookId == local })
        assertNull(h.dao.state(key, local))
        assertSame(Opened.Unreadable, folder.open(account, hosted))
        val copy = (folder.open(account, local) as Opened.Ready).file
        h.dao.upsertState(ReadingStateEntity(key, local, "local"))
        native.putLocal(LocalPreferences(key, "ebook:$local", """{"rating":2}"""))
        val shelf = h.dao.insertCollection(CollectionEntity(accountKey = key, name = "Private"))
        for (id in listOf(7L, local)) h.dao.putCollectionBook(CollectionBookEntity(shelf, id, Unsent.ADD))
        val audio = scan("Sea")
        val heard = ListeningStateEntity(key, audio, 73.0, ReadStatus.READING)
        h.audio.upsertState(heard)
        h.voice.on = audio
        assertFalse(folder.remove(account))
        assertEquals(local, h.audio.recording(key, audio)!!.bookId)
        assertTrue(copy.exists())
        h.voice.on = null
        assertTrue(folder.remove(account))
        assertTrue(original.exists())
        assertFalse(copy.exists())
        assertTrue(h.dao.files(key).isEmpty())
        assertEquals(listOf(unrelated), h.dao.series(key))
        assertNull(h.dao.book(key, local))
        assertNull(h.dao.state(key, local))
        assertNull(native.local(key, "ebook:$local"))
        assertEquals(grant, accounts.audioFolder.first()?.uri)
        assertEquals(setOf(grant), h.folder.kept)
        assertTrue(h.audio.recording(key, audio)!!.bookId < 0)
        assertEquals(heard, h.audio.state(key, audio))
        assertNotNull(h.dao.collectionBook(shelf, 7L))
        assertNull(h.dao.collectionBook(shelf, local))
        assertTrue(copies.all { it.readText() == "kept" })
        for (b in other) {
            assertEquals(b, h.dao.book(key, b.bookId))
            assertEquals("kept", h.files.epub(account, b.bookId).readText())
        }
        for (place in pages) assertEquals(place, h.dao.state(key, place.bookId))
        assertNotEquals(local, ebook("Sea"))
    }

    @Test fun staleGrantsCannotOverwriteTheCurrentFolderOrDetachItsPair() = runBlocking {
        val id = ebook("Sea")
        val item = scan("Sea")
        val pair = h.audio.recording(key, item)!!
        val previous = accounts.audioFolder.first()
        accounts.chooseAudio(grant, "Books")
        assertFalse(recordings.updateFolder(account, AudioScan(), previous))
        assertEquals(pair, h.audio.recording(key, item))
        accounts.useFolder(grant, "Books")
        assertFalse(folder.remove(account))
        assertEquals(SyncResult.SIGNED_OUT, folder.check(account, true))
        assertEquals(setOf(id), h.dao.folderIds(key))
        assertEquals(pair, h.audio.recording(key, item))
    }

    @Test fun onlyFolderInputsCanMatchByNameAndSeparationIsSticky() = runBlocking {
        h.dao.upsertBooks(listOf(book(1, "Sea"), book(hosted, "Sea"), book(-1, "Sound"), book(-hosted, "Sound")))
        val legacy = recording("legacy", -1, "Sound")
        val remote = recording(narration, -hosted, "Sound")
        h.audio.insert(legacy)
        h.audio.insert(remote)
        val song = scan("Sea")
        assertEquals(-2L, h.audio.recording(key, song)!!.bookId)
        val local = ebook("Sound")
        recordings.arrange(account)
        assertNull(h.audio.recordingOf(key, local))
        assertEquals(legacy, h.audio.recording(key, legacy.itemId))
        assertEquals(remote, h.audio.recording(key, narration))
        assertFalse(recordings.joinLocal(1, song))
        assertFalse(recordings.joinLocal(local, legacy.itemId))
        val sea = ebook("Sea")
        recordings.arrange(account)
        assertEquals(song, h.audio.recordingOf(key, sea)?.itemId)
        recordings.separate(sea)
        recordings.arrange(account)
        assertTrue(h.audio.recording(key, song)!!.separated)
        assertTrue(recordings.joinLocal(local, song))
        h.folder.file("Sound.epub").delete()
        assertEquals(SyncResult.OK, folder.check(account, true))
        recordings.arrange(account)
        assertNull(h.audio.recordingOf(key, sea))
        assertEquals(local, ebook("Sound"))
        recordings.arrange(account)
        assertEquals(song, h.audio.recordingOf(key, local)?.itemId)
    }

    @Test fun mixedChoiceRequiresAcknowledgedSuspensionAndRestoresLocalRecordingOnSignOut() = runBlocking {
        val song = scan("Sea")
        val old = h.audio.recording(key, song)!!.bookId
        h.dao.insertBook(book(hosted, "Sea"))
        native.putEntries(listOf(entry(hosted, "ask", 1)))
        val read = ReadingStateEntity(key, hosted, "p", .1, ReadStatus.READING)
        val heard = ListeningStateEntity(key, song, 100.0, ReadStatus.FINISHED)
        h.dao.upsertState(read)
        h.audio.upsertState(heard)
        repeat(2) { assertFalse(recordings.joinLocal(hosted, song)) }
        val change = native.pending(binding).single()
        assertEquals("follow", change.kind)
        assertEquals("apart", change.body.str("mode"))
        assertEquals(1L, change.body.long("base"))
        assertEquals(1L, change.body.long("pairRevision"))
        assertFalse(song in change.payload)
        assertEquals(old, h.audio.recording(key, song)!!.bookId)
        native.remove(binding, change.id)
        native.putEntries(listOf(entry(hosted)))
        assertTrue(recordings.joinLocal(hosted, song))
        assertTrue(recordings.mixedAllowed(h.audio.recording(key, song)!!))
        assertEquals(DownloadState.GONE, h.dao.book(key, old)?.downloadState)
        h.db.withTransaction { MixedLinks.reconcile(h.db, account, emptyList()) }
        assertEquals(old, h.audio.recording(key, song)!!.bookId)
        assertEquals(DownloadState.ABSENT, h.dao.book(key, old)?.downloadState)
        assertEquals(read, h.dao.state(key, hosted))
        assertEquals(heard, h.audio.state(key, song))
        assertTrue(native.pending(binding).isEmpty())
    }

    @Test fun mixedHostedRecordingRetainsItsIdAndCollectionThroughRefreshAndSeparation() = runBlocking {
        val local = ebook("Sea")
        val remote = entry(-hosted)
        h.dao.insertBook(book(-hosted, "Sea"))
        h.audio.insert(recording(narration, -hosted, "Sea"))
        native.putEntries(listOf(remote))
        h.dao.insertCollection(CollectionEntity(-10, key, "Server"))
        h.dao.putCollectionBook(CollectionBookEntity(-10, -hosted, Unsent.NONE))
        assertTrue(recordings.joinLocal(local, narration))
        assertEquals(mapOf(remote.item to local), h.db.withTransaction { MixedLinks.reconcile(h.db, account, listOf(remote)) })
        assertNotNull(h.dao.collectionBook(-10, local))
        assertTrue(recordings.mixedAllowed(h.audio.recording(key, narration)!!))
        recordings.separate(local)
        assertEquals(-hosted, h.audio.recording(key, narration)!!.bookId)
        assertNotNull(h.dao.collectionBook(-10, -hosted))
        assertTrue(recordings.joinLocal(local, narration))
        val newer = entry(-hosted, revision = 3)
        native.putEntries(listOf(newer))
        assertFalse(recordings.mixedAllowed(h.audio.recording(key, narration)!!))
        h.db.withTransaction { MixedLinks.reconcile(h.db, account, listOf(newer)) }
        assertEquals(-hosted, h.audio.recording(key, narration)!!.bookId)
        assertTrue(native.pending(binding).isEmpty())
    }

    @Test fun noLegacyTrafficOrHostedTitleLookupsEvenWithTheSameAuthor() = runBlocking {
        assertTrue(runCatching { recordings.check(h.abs.url, "dev", "test") }.exceptionOrNull() is ServerException.NoPermission)
        assertEquals(SyncResult.SIGNED_OUT, recordings.sync())
        assertTrue(h.abs.requests.isEmpty())
        h.dao.upsertBooks(listOf(book(1, "Legacy"), book(hosted, "Hosted"), book(-hosted, "Server audio")))
        h.audio.insert(recording(narration, -hosted, "Server audio"))
        ebook("Local")
        scan("Local audio")
        var allowed = false
        val lookups = Lookups(h.dao, h.openLibrary.client(), accounts, h.files, pause = 0, allowed = { allowed })
        lookups.run(account)
        assertTrue(h.openLibrary.requests.isEmpty())
        allowed = true
        lookups.run(account)
        assertEquals(setOf("/search.json Local", "/search.json Local audio"), h.openLibrary.asked.toSet())
        assertTrue(h.cwa.requests.isEmpty())
    }
}
