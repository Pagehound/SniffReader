package codes.noli.sniffreader.data

import androidx.datastore.preferences.core.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.BookLookupEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.Unsent
import codes.noli.sniffreader.data.pagehound.NativeCatalog
import codes.noli.sniffreader.data.pagehound.NativeMedia
import codes.noli.sniffreader.data.pagehound.NativePositions
import codes.noli.sniffreader.data.pagehound.PagehoundCatalog
import codes.noli.sniffreader.data.pagehound.PagehoundClient
import codes.noli.sniffreader.data.pagehound.PagehoundJournal
import codes.noli.sniffreader.data.pagehound.PagehoundSession
import codes.noli.sniffreader.data.pagehound.PagehoundStore
import codes.noli.sniffreader.data.pagehound.jsonObject
import codes.noli.sniffreader.data.pagehound.long
import codes.noli.sniffreader.data.pagehound.patch
import codes.noli.sniffreader.data.pagehound.str
import codes.noli.sniffreader.data.pagehound.strings
import codes.noli.sniffreader.data.remote.CwaClient
import codes.noli.sniffreader.data.remote.CwaWeb
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Real Room projection and outbox, with a folder alongside a synthetic offline account. */
@RunWith(AndroidJUnit4::class)
class NativeShelfEditsTest {
    private val h = Harness()
    private val accounts = AccountStore(h.accountData, PlainBox, nativeOnly = true)
    private val http = OkHttpClient.Builder().addInterceptor { error("An offline edit tried the network") }.build()
    private val client = PagehoundClient(http, h.accountData, PlainBox)
    private val store = PagehoundStore(h.db, client)
    private val dao = h.db.pagehound()
    private val catalog = NativeCatalog(h.db, client, h.files, NativeMedia(h.db, client, accounts, h.files),
        NativePositions(h.db, client, store, accounts, h.queue)).also { it.store = store }
    private val cwa = CwaClient(http)
    private val web = CwaWeb(http, h.logins)
    private val details = Details(h.dao, accounts, cwa, web, h.queue::sendChanges).also { it.native(h.db, client, catalog) }
    private val shelves = Collections(h.dao, cwa, web, accounts, h.queue::sendChanges).also { it.native(h.db, client, catalog) }
    private val session = PagehoundSession("https://example.invalid", "dev", "u", "instance", 3, "binding",
        download = true, analyze = false, manage = false, metadata = true)
    private lateinit var account: Account
    private val key get() = account.key
    private var id = 0L
    private val generation = "a".repeat(64)
    private val ebook = jsonObject("""{
        "id":"e","kind":"epub","library":"books","title":"Sea","author":"Ann","description":"Water",
        "genres":["Night, sky","Poetry"],"series":"Tides","number":"2","generation":"$generation",
        "metadataRevision":8,"place":{"revision":0,"finished":false,"spine":0,"paragraph":0}
    }""")
    private val shared = jsonObject("""{"id":"shared","name":"Everyone","shared":true,"revision":2,"items":["e"]}""")
    private val personal = jsonObject("""{"id":"mine","name":"Weekend","shared":false,"revision":5,"items":[]}""")
    private val snapshot = PagehoundCatalog("snapshot", listOf(jsonObject("""{"id":"books","name":"Books"}""")),
        listOf(ebook), listOf(shared, personal))

    private suspend fun login(s: PagehoundSession) {
        h.accountData.edit { it[PagehoundClient.SESSION] = Json.encodeToString(s) }
    }

    private suspend fun install() {
        store.install(session, snapshot) { catalog.project(account, session, it, snapshot.collections) }
    }

    private suspend fun entry() = dao.entry(session.binding, "e")!!
    private suspend fun pending() = dao.pending(session.binding)
    private suspend fun book() = libraryBooks(h.dao.library(key), h.dao.series(key)).single { it.bookId == id }

    @Before fun setUp() = runBlocking {
        accounts.useFolder("content://folder", "Folder")
        login(session)
        account = accounts.current()!!
        install()
        id = entry().bookId
        val series = h.dao.book(key, id)!!.seriesId
        h.dao.insertBook(BookEntity(key, 1, "file", "Folder", "folder", "Ann", null, 0, series, 19.0,
            fileSize = 100, downloadState = DownloadState.READY))
        h.dao.putBookLookup(BookLookupEntity(key, 1, "History", 1, false))
    }

    @After fun close() = h.close()

    @Test fun hiddenPagehoundGenresCannotQueueSharedEdits() = runBlocking {
        val original = book().tags
        for (label in listOf("Audiobook", "Audio books", "Children’s Audiobooks", "&#160;", "<br>")) {
            details.setGenre(id, label, true)
        }
        assertTrue(pending().isEmpty())
        assertEquals(original, book().tags)
        details.setGenre(1, "Audiobook", true)
        assertTrue("Audiobook" in h.dao.book(key, 1)!!.ownGenres.orEmpty())
        assertTrue(pending().isEmpty())
    }

    @Test fun cleanedGenreLabelsPreserveTheOriginalMetadataAcrossOfflineEdits() = runBlocking {
        val source = listOf("Night, sky", "&#160;", "Audiobook", "  Salt  &amp; Water ",
            "Science Fiction &amp; Fantasy, Growing Up & Facts of Life, Literature & Fiction")
        val imported = ebook.patch { put("genres", JsonArray(source.map(::JsonPrimitive))) }
        val current = snapshot.copy(items = listOf(imported))
        store.install(session, current) { catalog.project(account, session, it, current.collections) }
        val shown = listOf("Night, sky", "Salt & Water", "Science Fiction & Fantasy", "Growing Up & Facts of Life", "Literature & Fiction")
        assertEquals(shown, book().genres)
        assertTrue("Audiobook" in book().tags)
        assertTrue(pending().isEmpty())
        details.setGenre(id, "Horror", true)
        assertEquals(source + "Horror", pending().single().body.strings("genres"))
        details.setGenre(id, "Growing Up & Facts of Life", false)
        val kept = source.dropLast(1) + listOf("Science Fiction &amp; Fantasy, Literature & Fiction", "Horror")
        assertEquals(kept, pending().last().body.strings("genres"))
        details.setSeries(id, "Sea", 3.0)
        assertEquals(kept, pending().last().body.strings("genres"))
        store.install(session, current) { catalog.project(account, session, it, current.collections) }
        assertEquals(shown - "Growing Up & Facts of Life" + "Horror", book().genres)
        assertEquals(source, entry().confirmed.strings("genres"))
    }

    @Test fun `metadata preserves custom genres and confirmed data across repeated taps and a fresh catalog`() = runBlocking {
        assertEquals(listOf("Night, sky", "Poetry"), book().genres)
        details.setGenre(id, "Horror", true)
        details.setGenre(id, "Horror", true)
        assertEquals(listOf("Night, sky", "Poetry", "Horror"), pending().single().body.strings("genres"))
        details.setGenre(id, "Night, sky", false)
        details.setSeries(id, "River", 3.5)
        install()
        assertEquals("River", book().seriesName)
        assertEquals(3.5, book().seriesIndex!!, 0.0)
        assertEquals(listOf("Poetry", "Horror"), book().genres)
        assertEquals("Tides", entry().confirmed.str("series"))
        assertEquals("3.5", entry().json.str("number"))
        assertNull(h.dao.book(key, id)!!.ownGenres)
        assertNull(h.dao.book(key, id)!!.ownSeries)
        details.setSeries(id, null)
        val last = pending().last().body
        assertEquals("", last.str("series"))
        assertEquals("", last.str("number"))
        assertEquals("Water", last.str("description"))
        assertTrue(pending().all { it.kind == "metadata" && it.item == "e" && it.body.long("base") == 8L && it.body.str("generation") == generation })
        assertEquals(List(4) { key }, h.queue.changes)
    }

    @Test fun `private collection operations use opaque ids and revisions and read-only shelves reject every action`() = runBlocking {
        val all = h.dao.collections(key)
        val sharedId = all.single { it.shared }.id
        val mine = all.single { !it.shared }.id
        assertFalse(shelves.rename(sharedId, "New"))
        shelves.setBook(sharedId, id, false)
        shelves.delete(sharedId)
        assertTrue(pending().isEmpty())
        assertTrue(h.queue.changes.isEmpty())
        assertTrue(shelves.rename(mine, "  Late   nights "))
        shelves.setBook(mine, id, true)
        shelves.setBook(mine, id, true)
        assertEquals("Late nights", h.dao.collection(mine)!!.name)
        assertEquals(Unsent.NONE, h.dao.collectionBook(mine, id)!!.unsent)
        shelves.setBook(mine, id, false)
        assertNull(h.dao.collectionBook(mine, id))
        shelves.delete(mine)
        assertNull(h.dao.collection(mine))
        assertEquals(listOf("rename", "add", "remove", "delete"), pending().map { it.body.str("action") })
        assertTrue(pending().all { it.kind == "collection" && it.item == "mine" && it.body.long("base") == 5L })
        assertEquals(List(4) { key }, h.queue.changes)
    }

    @Test fun `creating from a book keeps same-named local and hosted collections separate`() = runBlocking {
        val local = shelves.create("Later", 1)!!
        assertTrue(local > 0)
        assertEquals(Unsent.NONE, h.dao.collectionBook(local, 1)!!.unsent)
        assertTrue(pending().isEmpty())
        val hosted = shelves.create("Later", id)!!
        assertTrue(hosted < 0)
        assertEquals(listOf("create", "add"), pending().map { it.body.str("action") })
        assertEquals("e", pending().last().body.str("member"))
        assertEquals(1, pending().map { it.item }.distinct().size)
        shelves.setBook(local, id, true)
        shelves.setBook(hosted, 1, true)
        install()
        assertEquals(listOf(1L), h.dao.collectionBooks(local).map { it.bookId })
        assertEquals(listOf(id), h.dao.collectionBooks(hosted).map { it.bookId })
        assertEquals(listOf(key), h.queue.changes)
    }

    @Test fun `standalone hosted audio can be edited until a join retires its display row`() = runBlocking {
        val hash = "b".repeat(64)
        val audio = jsonObject("""{
            "id":"a","kind":"audio","library":"books","title":"Sea","author":"Ann","genres":["Song"],
            "generation":"${NativeMedia.generation(listOf(hash))}","metadataRevision":3,
            "tracks":[{"seconds":30,"path":"/v1/files/1","sha256":"$hash","bytes":80}],
            "place":{"revision":0,"seconds":0.0,"finished":false}
        }""")
        val separate = snapshot.copy(items = listOf(ebook, audio))
        store.install(session, separate) { catalog.project(account, session, it, separate.collections) }
        val audioId = dao.entry(session.binding, "a")!!.bookId
        assertTrue(audioId < 0)
        details.setGenre(audioId, "Folk", true)
        val shelf = shelves.create("Music", audioId)!!
        assertEquals(listOf("Song", "Folk"), pending().first().body.strings("genres"))
        assertEquals("a", pending().last().body.str("member"))
        val joined = separate.copy(items = listOf(ebook.patch { put("pair", "a") }, audio.patch { put("pair", "e") }))
        store.install(session, joined) { catalog.project(account, session, it, joined.collections) }
        assertEquals(listOf(id), h.dao.collectionBooks(shelf).map { it.bookId })
        val before = pending()
        details.setSeries(audioId, "Stale")
        shelves.setBook(shelf, audioId, false)
        assertNull(shelves.create("Stale", audioId))
        assertEquals(before, pending())
        assertEquals(listOf(key, key), h.queue.changes)
    }

    @Test fun `bulk and folder edits stay local and stale legacy workers never contact either server`() = runBlocking {
        details.setGenre(1, "Poetry", true)
        details.renameGenre("Poetry", "Daylight")
        details.deleteGenre("History")
        details.setSeries(1, "River")
        val old = Account(h.cwa.url, "dev", "", "old", library = key)
        shelves.sync(old)
        assertTrue(details.send(old, setOf(1L)).isEmpty())
        details.settle(old, 0)
        assertEquals("Daylight", h.dao.book(key, 1)!!.ownGenres)
        assertEquals("River", h.dao.book(key, 1)!!.ownSeries)
        assertEquals(listOf("Night, sky", "Poetry"), book().genres)
        assertTrue(pending().isEmpty())
        assertTrue(h.queue.changes.isEmpty())
    }

    @Test fun `denied grant, switching account, stale generation and retiring a binding never fall back to local writes`() = runBlocking {
        val mine = h.dao.collections(key).single { !it.shared }.id
        login(session.copy(metadata = false))
        details.setGenre(id, "Poetry", false)
        login(session.copy(binding = "other"))
        details.setSeries(id, "Other")
        assertFalse(shelves.rename(mine, "Other"))
        login(session)
        dao.putJournal(PagehoundJournal(session.binding, "removing", ""))
        assertNull(shelves.create("New"))
        details.setSeries(id, "Retiring")
        dao.removeJournal(session.binding)
        val e = entry()
        dao.putEntries(listOf(e.copy(data = e.confirmed.patch { put("canEditMetadata", false) }.toString())))
        details.setSeries(id, "Denied")
        dao.putEntries(listOf(e.copy(data = e.confirmed.patch { put("generation", "b".repeat(64)) }.toString())))
        details.setSeries(id, "Replaced")
        assertNull(shelves.create("No empty collection", id))
        dao.retire(session.binding)
        details.setSeries(id, "Removed")
        shelves.setBook(mine, id, true)
        assertNull(h.dao.collectionBook(mine, id))
        assertNull(h.dao.book(key, id)!!.ownSeries)
        assertNull(h.dao.book(key, id)!!.ownGenres)
        assertTrue(pending().isEmpty())
        assertTrue(h.queue.changes.isEmpty())
    }

    @Test fun `a refresh while waiting for a receipt cannot rebase old fields onto a newer revision`() = runBlocking {
        details.setSeries(id, "River")
        val queued = pending().single()
        val incoming = ebook.patch { put("metadataRevision", 9); put("description", "Edited elsewhere") }
        store.install(session, snapshot.copy(items = listOf(incoming))) { catalog.project(account, session, it, snapshot.collections) }
        details.setGenre(id, "Horror", true)
        assertEquals("Edited elsewhere", entry().confirmed.str("description"))
        assertEquals(queued.payload, pending().single().payload)
        assertEquals(listOf(key), h.queue.changes)
    }

    @Test fun `a newer collection revision cannot be used for a change based on stale membership`() = runBlocking {
        val mine = h.dao.collections(key).single { !it.shared }.id
        shelves.setBook(mine, id, true)
        val before = pending().single()
        val remote = personal.patch { put("revision", 6); put("name", "Renamed remotely") }
        val fresh = snapshot.copy(collections = listOf(shared, remote))
        store.install(session, fresh) { catalog.project(account, session, it, fresh.collections) }
        assertFalse(shelves.rename(mine, "Rename from a stale shelf"))
        assertEquals(before.payload, pending().single().payload)
        assertEquals(listOf(key), h.queue.changes)
    }

    @Test fun `an account change during an edit rolls back the entire transaction`() = runBlocking {
        h.dao.beforeOwnGenres = { login(session.copy(binding = "other")) }
        details.setGenre(1, "Horror", true)
        assertNull(h.dao.book(key, 1)!!.ownGenres)
        assertTrue(h.queue.changes.isEmpty())
    }

    @Test fun `held edits remain reviewable and block only their own target`() = runBlocking {
        details.setSeries(id, "Changed")
        val held = pending().single().copy(error = "Review")
        dao.update(held)
        details.setGenre(id, "Horror", true)
        assertEquals(listOf(held), pending())
        val mine = h.dao.collections(key).single { !it.shared }.id
        shelves.setBook(mine, id, true)
        dao.update(pending().last().copy(error = "Review"))
        assertFalse(shelves.rename(mine, "Skip the conflict"))
        assertEquals(2, pending().size)
        assertEquals(listOf(key, key), h.queue.changes)
    }
}
