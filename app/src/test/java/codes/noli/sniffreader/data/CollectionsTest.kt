package codes.noli.sniffreader.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.domain.BookCollection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Her collections, here and on the server. */
@RunWith(AndroidJUnit4::class)
class CollectionsTest {
    private val cwa = FakeCwa().apply { add(FakeCwa.Book(1, "First"), FakeCwa.Book(2, "Second"), FakeCwa.Book(3, "Third")) }
    private val h = Harness(cwa)

    @After fun close() = h.close()

    private suspend fun shown(): List<BookCollection> = h.library.library.first { it.books != null }.collections
    private suspend fun here() = shown().associate { it.name to it.books.map { b -> b.bookId } }
    private fun there() = cwa.shelves.values.associate { it.name to it.books.sorted() }
    private suspend fun id(name: String) = shown().first { it.name == name }.id
    private suspend fun sync() = h.library.sync()
    private suspend fun make(name: String, vararg books: Long): Long = h.collections.create(name)!!.also { id -> books.forEach { h.collections.setBook(id, it, true) } }
    private fun offline() { cwa.override = { FakeCwa.noConnection() } }
    private fun online() { cwa.override = { null } }

    @Test fun `made offline, it's here at once and on the server later, once`() = runBlocking {
        h.signInAndSync(); offline()
        make("  Beach   reads & more ", 1, 2); assertEquals(mapOf("Beach reads & more" to listOf(1L, 2L)), here()); assertTrue(h.queue.changes.isNotEmpty())
        assertEquals(SyncResult.OFFLINE, sync()); online(); assertEquals(SyncResult.OK, sync())
        assertEquals(mapOf("Beach reads & more" to listOf(1L, 2L)), there()); assertEquals(here(), there())
        val writes = cwa.writes.size; sync(); sync(); assertEquals(writes, cwa.writes.size); assertEquals(1, cwa.logins)
        assertEquals(listOf("Beach reads & more"), h.library.library.first { it.books != null }.books!!.first { it.bookId == 1L }.collections)
    }

    @Test fun `what changes on the server arrives here`() = runBlocking {
        h.signInAndSync(); val n = cwa.addShelf(FakeCwa.Shelf("dev", "Summer", books = mutableListOf(1, 3))); cwa.addShelf(FakeCwa.Shelf("her", "Hers alone"))
        sync(); assertEquals(mapOf("Summer" to listOf(1L, 3L)), here())
        cwa.shelves[n]!!.name = "Autumn"; cwa.shelves[n]!!.books.remove(1); cwa.shelves[n]!!.books.add(2); sync(); assertEquals(mapOf("Autumn" to listOf(2L, 3L)), here())
        cwa.shelves.remove(n); sync(); assertTrue(here().isEmpty()); assertTrue(cwa.writes.isEmpty())
    }

    @Test fun `rename, take a book out, delete`() = runBlocking {
        h.signInAndSync(); val b = make("Beach", 1, 2); make("Later", 3); sync()
        assertTrue(h.collections.rename(b, "Sun")); h.collections.setBook(b, 1, false); h.collections.delete(id("Later")); assertEquals(mapOf("Sun" to listOf(2L)), here())
        sync(); assertEquals(mapOf("Sun" to listOf(2L)), there()); assertEquals(there(), here())
        assertFalse(h.collections.rename(make("Other"), "sun")); assertEquals(b, h.collections.create("SUN")); assertNull(h.collections.create("  "))
    }

    private fun lose(path: String) { cwa.lose = { it.method == "POST" && it.target.startsWith(path) } }
    private fun answersAgain() { cwa.lose = { false } }

    @Test fun `the answer to a create gets lost - still only one`() = runBlocking {
        h.signInAndSync(); make("Beach", 1); lose("/shelf/create"); sync(); answersAgain()
        assertEquals(1, cwa.shelves.size); sync(); assertEquals(mapOf("Beach" to listOf(1L)), there()); assertEquals(there(), here())
    }

    @Test fun `the answer to a create gets lost, and she renames or deletes it before the next try`() = runBlocking {
        h.signInAndSync(); val b = make("Beach", 1); lose("/shelf/create"); sync(); answersAgain(); assertEquals(1, cwa.shelves.size)
        h.collections.rename(b, "Sun"); sync(); assertEquals(mapOf("Sun" to listOf(1L)), there()); assertEquals(there(), here())
        val c = make("Beach"); lose("/shelf/create"); sync(); answersAgain(); assertEquals(2, cwa.shelves.size)
        h.collections.delete(c); sync(); assertEquals(mapOf("Sun" to listOf(1L)), there()); assertEquals(there(), here())
    }

    @Test fun `the answer about a book gets lost, and she changes her mind`() = runBlocking {
        h.signInAndSync(); val b = make("Beach"); sync()
        for ((path, first) in listOf("add" to true, "remove" to false)) {
            h.collections.setBook(b, 1, !first); sync(); h.collections.setBook(b, 1, first); lose("/shelf/$path/"); sync(); answersAgain()
            val then = if (first) emptyList() else listOf(1L)
            h.collections.setBook(b, 1, !first); assertEquals(mapOf("Beach" to then), here()); sync(); assertEquals(mapOf("Beach" to then), there()); assertEquals(there(), here())
        }
    }

    @Test fun `the answer to a rename or a delete gets lost`() = runBlocking {
        h.signInAndSync(); val b = make("Beach", 1); sync(); h.collections.rename(b, "Sun"); lose("/shelf/edit/"); sync(); answersAgain(); sync(); assertEquals(mapOf("Sun" to listOf(1L)), there()); assertEquals(there(), here())
        h.collections.delete(b); lose("/shelf/delete/"); sync(); answersAgain(); sync(); assertTrue(there().isEmpty()); assertTrue(here().isEmpty())
    }

    @Test fun `made and deleted here before the server heard of it - one with that name there is left alone`() = runBlocking {
        h.signInAndSync(); offline(); h.collections.delete(make("Beach", 1)); online(); cwa.addShelf(FakeCwa.Shelf("dev", "Beach", books = mutableListOf(2)))
        sync(); assertEquals(mapOf("Beach" to listOf(2L)), there()); assertEquals(there(), here()); assertTrue(cwa.writes.isEmpty())
    }

    @Test fun `the only one deleted and made again, so the server gives out the same number`() = runBlocking {
        for (name in listOf("Beach", "Other")) for (lost in listOf(false, true)) {
            h.now += 61_000; h.signInAndSync(); val old = make("Beach", 1); sync(); val n = cwa.shelves.keys.single()
            h.collections.delete(old); make(name, 2); if (lost) lose("/shelf/add"); sync(); answersAgain(); assertEquals(n, cwa.shelves.keys.single())
            repeat(3) { sync(); assertEquals(mapOf(name to listOf(2L)), there()); assertEquals(there(), here()) }
            h.collections.delete(id(name)); sync(); assertTrue(there().isEmpty())
        }
    }

    @Test fun `the answer to a rename gets lost, and she goes on changing it`() = runBlocking {
        h.signInAndSync(); val b = make("A", 1); sync(); h.collections.rename(b, "B"); lose("/shelf/edit"); sync(); answersAgain(); assertEquals(setOf("B"), there().keys)
        h.collections.rename(b, "C"); h.collections.setBook(b, 2, true); sync(); assertEquals(mapOf("C" to listOf(1L, 2L)), there()); assertEquals(there(), here())
        h.collections.rename(b, "D"); lose("/shelf/edit"); sync(); answersAgain(); h.collections.rename(b, "C"); sync(); assertEquals(setOf("C"), there().keys); assertEquals(there(), here())
        h.collections.rename(b, "E"); lose("/shelf/edit"); sync(); answersAgain(); h.collections.delete(b); sync(); sync(); assertTrue(there().isEmpty()); assertTrue(here().isEmpty())
    }

    @Test fun `she deletes a new one just before it would be sent`() = runBlocking {
        h.signInAndSync(); val b = make("Gone"); make("Stays", 1)
        h.dao.hooksOff(); h.dao.beforeCollections = { if (it == 2) h.dao.updateCollection(h.dao.collection(b)!!.copy(deleted = true)) }
        assertEquals(SyncResult.OK, sync()); h.dao.hooksOff(); sync(); assertEquals(mapOf("Stays" to listOf(1L)), there()); assertEquals(there(), here())
    }

    @Test fun `an answer we don't know holds up only its own change`() = runBlocking {
        h.signInAndSync(); val a = make("A", 1); val b = make("B"); sync(); val (na, nb) = cwa.shelves.keys.toList()
        h.collections.rename(a, "A2"); h.collections.setBook(a, 2, true); h.collections.setBook(b, 1, true); h.collections.setBook(b, 3, true); make("New", 2)
        cwa.override = { r -> if (r.target == "/shelf/edit/$na" || r.target == "/shelf/add/$nb/1") MockResponse(500, body = "<html>invalid</html>") else null }
        assertEquals(SyncResult.OK, sync()); assertEquals(mapOf("A" to listOf(1L, 2L), "B" to listOf(3L), "New" to listOf(2L)), there()); assertEquals(listOf(1L, 3L), here()["B"]!!.sorted())
        online(); sync(); assertEquals(mapOf("A2" to listOf(1L, 2L), "B" to listOf(1L, 3L), "New" to listOf(2L)), there())
    }

    @Test fun `losing the connection here says nothing about the library`() = runBlocking {
        h.signInAndSync(); h.runDownloads(); h.library.sync(); make("A", 1); cwa.override = { r -> if (r.target == "/login") FakeCwa.noConnection() else null }
        assertEquals(SyncResult.OK, sync()); assertTrue(h.library.library.first { it.books != null }.line is SyncLine.UpToDate); assertTrue(h.library.library.first { it.books != null }.unsent)
        online(); h.now += 61_000; sync(); assertFalse(h.library.library.first { it.books != null }.unsent)
    }

    @Test fun `two swap their names, and three pass theirs on`() = runBlocking {
        h.signInAndSync(); val a = make("A", 1); val b = make("B", 2); val c = make("C", 3); sync()
        h.collections.rename(a, "x"); h.collections.rename(b, "A"); h.collections.rename(a, "B"); sync(); assertEquals(mapOf("B" to listOf(1L), "A" to listOf(2L), "C" to listOf(3L)), there()); assertEquals(there(), here())
        h.collections.rename(c, "D"); h.collections.rename(b, "C"); h.collections.rename(a, "A"); make("B"); sync(); assertEquals(mapOf("A" to listOf(1L), "C" to listOf(2L), "D" to listOf(3L), "B" to emptyList()), there()); assertEquals(there(), here())
        val writes = cwa.writes.size; sync(); assertEquals(writes, cwa.writes.size)
    }

    @Test fun `hers can't look like a shared one`() = runBlocking {
        h.signInAndSync(); make("Summer (Public) (public)", 1); assertEquals(setOf("Summer"), here().keys); assertNull(h.collections.create("(Public)")); assertTrue(h.collections.rename(id("Summer"), "Winter (Public)"))
        sync(); assertEquals(mapOf("Winter" to listOf(1L)), there()); assertFalse(shown().single().shared)
    }

    @Test fun `the app is killed while it takes over what the server says`() = runBlocking {
        h.signInAndSync(); val b = make("Beach"); make("Rest"); sync(); h.collections.setBook(b, 1, true); val n = cwa.shelves.entries.first { it.value.name == "Beach" }.key
        cwa.shelves[n] = FakeCwa.Shelf("dev", "Summer", books = mutableListOf(3)); h.dao.hooksOff(); h.dao.beforeCollectionBooks = { throw java.io.IOException("killed") }; sync(); h.dao.hooksOff()
        sync(); assertEquals(mapOf("Summer" to listOf(3L), "Rest" to emptyList()), there()); assertEquals(there(), here())
    }

    @Test fun `the number she gave up now belongs to a shared one with the same name`() = runBlocking {
        h.signInAndSync(); val b = make("Beach", 1); sync(); val n = cwa.shelves.keys.single(); h.collections.delete(b)
        cwa.shelves[n] = FakeCwa.Shelf("her", "Beach", public = true, books = mutableListOf(3)); sync(); assertEquals(mapOf("Beach" to listOf(3L)), here()); assertTrue(shown().single().shared); assertEquals(listOf(3L), cwa.shelves[n]!!.books)
    }

    @Test fun `a login that works and leads nowhere isn't tried again and again`() = runBlocking {
        h.signInAndSync(); make("A", 1); cwa.override = { r -> if (r.target == "/shelf/create" && r.method == "GET") MockResponse(500) else null }
        repeat(5) { sync(); h.now += 61_000 }; assertEquals(1, cwa.logins); online(); h.now += 60 * 60_000; sync(); assertEquals(2, cwa.logins); assertEquals(here(), there())
    }

    @Test fun `a refused login is remembered when the app is closed, until she signs in again`() = runBlocking {
        h.signInAndSync(); make("A", 1); cwa.override = { r -> if (r.target == "/login" && r.method == "POST") { cwa.logins++; MockResponse(body = "<html>no</html>") } else null }
        val account = h.accounts.current()!!; repeat(4) { runCatching { h.restarted().sync(account) }; h.now += 60_000 }; assertEquals(1, cwa.logins)
        online(); h.library.signIn(cwa.url, "dev", "pw"); sync(); assertEquals(mapOf("A" to listOf(1L)), there())
    }

    @Test fun `the old password is refused just after she typed the new one`() = runBlocking {
        h.signInAndSync(); make("A", 1); var once = true
        cwa.override = { r -> if (once && r.target == "/login" && r.method == "POST") { once = false; cwa.users["dev"] = "new"; runBlocking { h.library.signIn(cwa.url, "dev", "new") } }; null }
        val old = h.accounts.current()!!; runCatching { h.collections.sync(old) }; online(); assertFalse(h.logins.failedLately()); sync(); assertEquals(mapOf("A" to listOf(1L)), there())
    }

    @Test fun `a name that never left this device doesn't claim another one's collection`() = runBlocking {
        h.signInAndSync(); val b = make("Summer", 1); sync(); val n = cwa.shelves.keys.single(); h.collections.rename(b, "Holiday"); h.collections.delete(b)
        cwa.shelves[n] = FakeCwa.Shelf("dev", "Holiday", books = mutableListOf(3)); sync(); sync(); assertEquals(mapOf("Holiday" to listOf(3L)), there()); assertEquals(there(), here())
    }

    @Test fun `a create that never arrived, renamed, and that name is there already`() = runBlocking {
        h.signInAndSync(); val b = make("Beach", 1); cwa.override = { r -> if (r.target == "/login") FakeCwa.noConnection() else null }; sync(); online(); assertTrue(there().isEmpty())
        h.collections.rename(b, "Sun"); cwa.addShelf(FakeCwa.Shelf("dev", "Sun", books = mutableListOf(2))); sync(); assertEquals(mapOf("Sun" to listOf(1L, 2L)), there()); assertEquals(there(), here())
    }

    @Test fun `taking back a rename the server may have is a change that could get lost`() = runBlocking {
        suspend fun unsent() = h.library.library.first { it.books != null }.unsent
        h.signInAndSync(); val b = make("Summer"); sync(); assertFalse(unsent()); h.collections.rename(b, "Holiday"); lose("/shelf/edit"); sync(); answersAgain(); h.collections.rename(b, "Summer"); assertTrue(unsent())
        sync(); assertFalse(unsent()); assertEquals(setOf("Summer"), there().keys)
    }

    @Test fun `never more logins than the server allows`() = runBlocking {
        val times = ArrayList<Long>(); repeat(3 * 24 * 60) { if (h.logins.take()) times += h.now; h.now += 60_000 / 2 }
        assertTrue(times.all { t -> times.count { it in t..t + 60_000 } <= 3 && times.count { it in t until t + 24 * 60 * 60_000 } <= 20 }); assertTrue(times.size >= 20)
        h.now = 5; assertTrue(h.logins.take()) // The clock was set back: entries from the future don't count.
    }

    @Test fun `deleted and made again under the same name`() = runBlocking {
        h.signInAndSync(); val old = make("Beach", 1); make("Rest"); sync(); offline()
        h.collections.delete(old); make("Beach", 2); online(); sync()
        assertEquals(mapOf("Rest" to emptyList(), "Beach" to listOf(2L)), there()); assertEquals(there(), here())
    }

    @Test fun `a name moves from one to another`() = runBlocking {
        h.signInAndSync(); val a = make("A", 1); val b = make("B", 2); sync()
        h.collections.delete(a); h.collections.rename(b, "A"); sync(); assertEquals(mapOf("A" to listOf(2L)), there()); assertEquals(there(), here())
    }

    @Test fun `the server gave the number to another collection - that one is left alone`() = runBlocking {
        h.signInAndSync(); val b = make("Beach", 1); sync(); val n = cwa.shelves.keys.single()
        h.collections.delete(b); cwa.shelves.remove(n); assertEquals(n, cwa.addShelf(FakeCwa.Shelf("dev", "Summer", books = mutableListOf(3))))
        sync(); assertEquals(mapOf("Summer" to listOf(3L)), there()); assertEquals(there(), here())
    }

    @Test fun `one with the same name is there already - the two become one, and nothing is taken out`() = runBlocking {
        h.signInAndSync(); make("Beach", 1); cwa.addShelf(FakeCwa.Shelf("dev", "beach", books = mutableListOf(2)))
        sync(); assertEquals(mapOf("beach" to listOf(1L, 2L)), there()); assertEquals(there(), here())
    }

    @Test fun `a shared one can be read, and never changed`() = runBlocking {
        val n = cwa.addShelf(FakeCwa.Shelf("her", "Beach", public = true, books = mutableListOf(3))); h.signInAndSync(); assertEquals(mapOf("Beach" to listOf(3L)), here()); assertTrue(shown().single().shared)
        val s = id("Beach"); h.collections.setBook(s, 1, true); h.collections.delete(s); assertFalse(h.collections.rename(s, "X"))
        val own = make("Beach", 1); assertTrue(own != s); sync()
        assertEquals(listOf(3L), cwa.shelves[n]!!.books); assertEquals(2, cwa.shelf("Beach").size); assertEquals(listOf(false, true), shown().map { it.shared }.sorted())
    }

    @Test fun `a shared one with the same name arrives while hers still waits`() = runBlocking {
        h.signInAndSync(); offline(); make("Beach", 1); online(); val n = cwa.addShelf(FakeCwa.Shelf("her", "Beach", public = true, books = mutableListOf(3)))
        sync(); assertEquals(listOf(3L), cwa.shelves[n]!!.books); assertEquals(listOf(1L), cwa.shelf("Beach").single { !it.public }.books); assertEquals(listOf(false to listOf(1L), true to listOf(3L)), shown().map { it.shared to it.books.map { b -> b.bookId } }.sortedBy { it.first })
    }

    @Test fun `she changes her mind while the server is being told`() = runBlocking {
        h.signInAndSync(); val b = make("Beach"); sync()
        for ((path, first) in listOf("add" to true, "remove" to false)) {
            h.collections.setBook(b, 1, !first); sync(); h.collections.setBook(b, 1, first); val asked = CountDownLatch(1); val go = CountDownLatch(1)
            cwa.override = { r -> if (r.target.startsWith("/shelf/$path/") && asked.count > 0) { asked.countDown(); go.await(5, TimeUnit.SECONDS) }; null }
            val running = async(Dispatchers.IO) { sync() }; assertTrue(asked.await(5, TimeUnit.SECONDS)); h.collections.setBook(b, 1, !first); go.countDown(); running.await(); online()
            sync(); assertEquals(if (first) emptyList<Long>() else listOf(1L), there()["Beach"]); assertEquals(there(), here())
        }
    }

    @Test fun `one refused change doesn't hold up the others`() = runBlocking {
        h.signInAndSync(); make("Refused", 1); make("Fine", 2)
        cwa.override = { r -> if (r.target == "/shelf/create" && r.method == "POST" && "Refused" in r.body!!.utf8()) MockResponse(body = "<html>no</html>") else null }
        assertEquals(SyncResult.OK, sync()); assertEquals(mapOf("Fine" to listOf(2L)), there()); assertEquals(setOf("Refused", "Fine"), here().keys)
        online(); sync(); assertEquals(there(), here())
    }

    @Test fun `a book that left the library leaves its collections`() = runBlocking {
        h.signInAndSync(); val b = make("Beach", 1); h.collections.setBook(b, 99, true); sync(); assertEquals(mapOf("Beach" to listOf(1L)), there()); val n = cwa.writes.size; sync(); assertEquals(n, cwa.writes.size)
    }

    @Test fun `the session ends - it signs in again once and goes on`() = runBlocking {
        h.signInAndSync(); make("One"); sync(); cwa.session = null; make("Two", 1); sync()
        assertEquals(2, cwa.logins); assertEquals(mapOf("One" to emptyList(), "Two" to listOf(1L)), there())
    }

    @Test fun `a refused web login changes nothing else, and isn't tried again and again`() = runBlocking {
        h.signInAndSync(); make("Beach", 1); cwa.override = { r -> if (r.target == "/login" && r.method == "POST") { cwa.logins++; MockResponse(body = "<html>Please wait one minute before next login</html>") } else null }
        repeat(5) { assertEquals(SyncResult.OK, sync()) }; assertEquals(1, cwa.logins); assertEquals(mapOf("Beach" to listOf(1L)), here())
        online(); h.now += 61 * 60_000L; sync(); assertEquals(here(), there())
    }

    @Test fun `every account sends its own, and only its own`() = runBlocking {
        cwa.addShelf(FakeCwa.Shelf("dev", "Not hers", books = mutableListOf(2))); cwa.addShelf(FakeCwa.Shelf("her", "Hers", books = mutableListOf(1))); h.signInAndSync("her", "pw2"); assertEquals(mapOf("Hers" to listOf(1L)), here())
        h.collections.setBook(id("Hers"), 2, true); make("New", 3); sync(); assertEquals(mapOf("Not hers" to listOf(2L), "Hers" to listOf(1L, 2L), "New" to listOf(3L)), there()); assertEquals("her", cwa.shelf("New").single().owner)
    }

    @Test fun `signing out leaves nothing behind`() = runBlocking {
        h.signInAndSync(); make("Beach", 1); h.library.signOut(); h.signInAndSync(); assertTrue(here().isEmpty()); assertTrue(cwa.shelves.isEmpty())
    }
}
