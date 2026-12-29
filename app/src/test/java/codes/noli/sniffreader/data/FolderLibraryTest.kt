package codes.noli.sniffreader.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.account.Session
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.ReadStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Finding the books in her folder, again and again. Places, genres and collections exist only here, so nothing may get lost. */
@RunWith(AndroidJUnit4::class)
class FolderLibraryTest {
    private val h = Harness()
    private val f = h.folder
    @After fun close() { assertEquals("no server is ever asked", emptyList<String>(), h.cwa.requests.toList()); h.close() }

    private suspend fun library() = h.library.library.first { it.books != null }
    private suspend fun books() = library().books!!.sortedBy { it.title }
    private suspend fun titles() = books().map { it.title }
    private suspend fun book(title: String): LibraryBook = books().first { it.title == title }
    private suspend fun start(tree: String = "tree:Books"): SyncResult { assertTrue(h.library.useFolder(tree)); return h.library.sync() }
    private suspend fun check(): SyncResult { h.now += 61_000; return h.library.sync() }
    /** Her tap on the line under "Library". */
    private suspend fun tap() { h.now += 61_000; h.library.syncNow() }
    private suspend fun account() = h.accounts.current()!!
    private suspend fun row(id: Long) = h.dao.book(account().key, id)!!
    /** She reads up to here. */
    private suspend fun read(title: String, to: Double) { val id = book(title).bookId; h.progress.change(account(), id) { codes.noli.sniffreader.domain.ProgressRules.localSave(it, Place("""{"at":$to}""", 1, to)) } }
    private suspend fun place(title: String) = book(title).let { it.status to it.progress }
    private val half = ReadStatus.READING to 0.5

    @Test fun `the first check finds every book, also below, and says what's in it`() = runBlocking {
        h.settings.update { it.copy(openLibrary = true) }
        f.put("Drift.epub", epub("Drift", "Leo Grove", series = "Drift", number = 1.0, tags = listOf("Science Fiction, Classics"), description = "<p>Sand &amp; <b>stone</b></p><p>More</p>"))
        f.put("Austen/Emma (3)/Emma - Jane Austen.EPUB", epub("Emma", "Jane Austen")); f.put("Austen/cover.jpg", byteArrayOf(1)); f.put("notes.txt", byteArrayOf(1)); f.put("untitled thing.epub", epub("", null))
        assertEquals(SyncResult.OK, start()); assertEquals(listOf("Drift", "Emma", "untitled thing"), titles())
        val d = book("Drift"); assertEquals(listOf("Leo Grove"), d.authors); assertEquals("Drift" to 1.0, d.seriesName to d.seriesIndex); assertEquals(listOf("Science Fiction", "Classics"), d.genres); assertEquals("Sand & stone\n\nMore", d.description)
        assertTrue(d.downloaded); assertFalse(d.absent); assertEquals(1_700_000_000_000, d.addedAt)
        val l = library(); assertTrue("${l.line}", l.line is SyncLine.UpToDate); assertFalse(l.unsent); assertEquals(emptyList<String>(), l.unreadable); assertEquals(1, h.queue.lookups)
        assertEquals(0, h.queue.pushes.size + h.queue.changes.size + h.queue.takeDownloads().size + h.queue.hourly); assertFalse(h.files.temporary(account()).exists())
    }

    @Test fun `files nobody touched aren't opened again`() = runBlocking {
        for (i in 1..4) f.put("$i.epub", epub("Book $i")); start(); assertEquals(4, h.reads); f.samples = 0; f.copies.clear()
        assertEquals(SyncResult.OK, check()); assertEquals(4, h.reads); assertEquals(0, f.samples); assertEquals(emptyList<String>(), f.copies)
        f.put("5.epub", epub("Book 5")); check(); assertEquals(5, h.reads); assertEquals(5, books().size)
        tap(); assertEquals("her tap samples them all", 6, f.samples); assertEquals(5, h.reads)
    }

    @Test fun `without a time from Android they're sampled, but not opened`() = runBlocking {
        f.noStamps = true; f.put("a.epub", epub("A")); start(); read("A", .5); f.samples = 0; check(); assertEquals(1, f.samples); assertEquals(1, h.reads); assertEquals(half, place("A"))
    }

    @Test fun `moved, renamed, renumbered and swapped files keep their places`() = runBlocking {
        for (i in 1..5) f.put("0$i.epub", epub("Vol $i", id = "same for all", chapters = listOf("a.xhtml" to (1..i * 40).joinToString(" ")))); start(); read("Vol 2", .5); read("Vol 3", .25); read("Vol 4", .75); val ids = books().associate { it.title to it.bookId }
        // A new one goes in at 2, so everything after it moves up. And 1 and 5 swap names.
        f.move("05.epub", "x"); f.move("04.epub", "sub/05.epub"); f.move("03.epub", "04.epub"); f.move("02.epub", "03.epub"); f.move("01.epub", "07.epub"); f.move("x", "01.epub"); f.put("02.epub", epub("Vol 1a", id = "same for all"))
        check(); assertEquals(listOf("Vol 1", "Vol 1a", "Vol 2", "Vol 3", "Vol 4", "Vol 5"), titles()); assertEquals(half, place("Vol 2")); assertEquals(.25, place("Vol 3").second, 0.0); assertEquals(.75, place("Vol 4").second, 0.0)
        for ((t, id) in ids) assertEquals(t, id, book(t).bookId); assertEquals("only the new one was opened", 6, h.reads)
    }

    @Test fun `two copies are one book, and it stays while one of them does`() = runBlocking {
        val e = epub("Twice"); f.put("a.epub", e); f.put("b/a.epub", e, time = 1_600_000_000_000); start(); assertEquals(listOf("Twice"), titles()); assertEquals("read once", 1, h.reads); read("Twice", .5)
        check(); assertEquals(1, h.reads); f.file("a.epub").delete(); check(); assertEquals(half, place("Twice")); f.put("c.epub", e); check(); assertEquals(1, books().size); assertEquals(1, h.reads)
    }

    @Test fun `the first of two copies can't be copied, so the second is read`() = runBlocking {
        val e = epub("Twice"); f.put("a.epub", e); f.put("b.epub", e); f.uncopied += "a.epub"; assertEquals(SyncResult.PARTLY, start()); assertEquals(listOf("Twice"), titles()); f.uncopied.clear(); assertEquals(SyncResult.OK, check()); assertEquals(1, h.reads)
    }

    @Test fun `a file that's gone hides its book, and everything comes back with it`() = runBlocking {
        val e = epub("Gone", series = "S", number = 2.0); f.put("a/gone.epub", e); f.put("stays.epub", epub("Stays", series = "S", number = 1.0)); start(); read("Gone", .5); val id = book("Gone").bookId
        h.details.setGenre(id, "Horror", true); h.details.setSeries(book("Stays").bookId, "Mine", 7.0); val c = h.collections.create("Favourites")!!; h.collections.setBook(c, id, true)
        f.move("a/gone.epub", "../outside.epub"); check(); assertEquals(listOf("Stays"), titles()); assertEquals(DownloadState.GONE, row(id).downloadState); assertEquals(0, library().collections.single().books.size)
        check(); assertEquals(listOf("Stays"), titles()); f.move("../outside.epub", "a/gone.epub"); check()
        val b = book("Gone"); assertEquals(id, b.bookId); assertEquals(half, place("Gone")); assertEquals(listOf("Horror"), b.genres); assertEquals("S" to 2.0, b.seriesName to b.seriesIndex); assertEquals(listOf("Gone"), library().collections.single().books.map { it.title }); assertEquals("Mine", book("Stays").seriesName)
        assertEquals("not even opened again", 2, h.reads)
    }

    @Test fun `it comes back under another name, too, and as another edition`() = runBlocking {
        f.put("old.epub", epub("Back", id = "")); start(); read("Back", .5); f.file("old.epub").delete(); f.put("other.epub", epub("Other")); check(); assertEquals(listOf("Other"), titles())
        f.put("new/name.epub", epub("Back", id = "", tags = listOf("Poetry"))); check(); assertEquals(half, place("Back")); assertEquals(listOf("Poetry"), book("Back").genres); assertEquals(2, books().size)
    }

    @Test fun `exported again by Calibre, with a corrected title`() = runBlocking {
        val text = listOf("a.xhtml" to "Once.", "b.xhtml" to "The end."); f.put("Teh Book.epub", epub("Teh Book", "A. Author", id = "urn:1", series = "S", number = 2.0, chapters = text)); f.put("x.epub", epub("X")); start(); read("Teh Book", .5); f.file("Teh Book.epub").delete(); f.put("The Book.epub", epub("The Book", "Ann Author", id = "urn:2", series = "S", number = 3.0, chapters = text)); check()
        assertEquals(listOf("The Book", "X"), titles()); assertEquals(half, place("The Book")); assertEquals(3.0, book("The Book").seriesIndex!!, 0.0)
    }

    @Test fun `the next volume with the same identifier doesn't take over the last one's place`() = runBlocking {
        f.put("1.epub", epub("Vol 1", id = "all")); start(); read("Vol 1", .5); h.progress.markFinished(book("Vol 1").bookId, h.now); h.details.setGenre(book("Vol 1").bookId, "Horror", true); f.file("1.epub").delete(); f.put("x.epub", epub("X")); check()
        f.put("2.epub", epub("Vol 2", id = "all")); check(); assertEquals(ReadStatus.NOT_STARTED, place("Vol 2").first); assertEquals(emptyList<String>(), book("Vol 2").genres); f.put("1.epub", epub("Vol 1", id = "all")); check(); assertEquals(ReadStatus.FINISHED, place("Vol 1").first); assertEquals(listOf("Horror"), book("Vol 1").genres)
        // One takes the place of the other, all at once.
        f.file("2.epub").delete(); f.put("1.epub", epub("Vol 3", id = "all"), time = 1_700_000_100_000); check(); assertEquals(listOf("Vol 3", "X"), titles()); assertEquals(ReadStatus.NOT_STARTED, place("Vol 3").first)
    }

    @Test fun `a file replaced between looking at it and reading it`() = runBlocking {
        val e = epub("A", tags = listOf("Poetry")); f.put("a.epub", epub("A")); start(); read("A", .5); f.put("a.epub", e, time = 1_700_000_100_000); f.put("a2.epub", e)
        f.beforeCopy = { if (it == "a.epub") { f.beforeCopy = {}; f.put("a.epub", epub("Someone else's", "Else"), time = 1_700_000_200_000) } }
        assertEquals(SyncResult.PARTLY, check()); assertEquals("the copy that stayed is still her book", listOf(half), books().filter { it.title == "A" }.map { it.status to it.progress }); assertEquals(SyncResult.OK, check()); assertEquals(listOf("A", "Someone else's"), titles()); assertEquals(half, place("A")); assertEquals(ReadStatus.NOT_STARTED, place("Someone else's").first)
    }

    @Test fun `a new file replaced while it's looked at, with a copy that stays`() = runBlocking {
        val e = epub("New"); start(); f.put("a.epub", e); f.put("b.epub", e); f.beforeCopy = { if (it == "a.epub") { f.beforeCopy = {}; f.put("a.epub", epub("Other", "Else")) } }
        check(); assertEquals(listOf("New"), titles()); assertEquals("only the one that stayed", listOf("b.epub"), h.dao.files(account().key).map { it.path }); check(); assertEquals(listOf("New", "Other"), titles())
    }

    @Test fun `she finishes one volume and copies the next one over it in one go`() = runBlocking {
        f.put("1.epub", epub("Vol 1", id = "all")); start(); read("Vol 1", .5); h.progress.markFinished(book("Vol 1").bookId, h.now); f.file("1.epub").delete(); f.put("2.epub", epub("Vol 2", id = "all")); check(); assertEquals(listOf("Vol 2"), titles()); assertEquals(ReadStatus.NOT_STARTED, place("Vol 2").first)
    }

    @Test fun `long titles stay whole`() = runBlocking {
        val t = "The World's Finest Assassin Gets Reincarnated in Another World as an Aristocrat, Vol. "; f.put("1.epub", epub(t + 1, id = "1")); f.put("2.epub", epub(t + 2, id = "2")); start(); assertEquals(listOf(t + 1, t + 2), titles())
    }

    @Test fun `a page that didn't fit on a full disk is saved by the next check`() = runBlocking {
        f.put("a.epub", epub("A")); start(); val id = book("A").bookId; val o = h.progress.open(id, this)!!; o.landed(o.target.value!!, Place("""{"at":0}""", 1, .1)); h.dao.beforeSave = { throw java.io.IOException("full") }; assertTrue(o.turn()); o.report(Place("""{"at":0.5}""", 1, .5)); o.close(); assertEquals(ReadStatus.NOT_STARTED, place("A").first); h.dao.beforeSave = {}; check(); assertEquals(half, place("A"))
    }

    @Test fun `something unexpected doesn't look like all is well`() = runBlocking {
        f.put("a.epub", epub("A")); start(); f.beforeList = { throw IllegalStateException("?") }; assertEquals(SyncResult.FAILED, check()); assertEquals(SyncLine.FolderUnreadable, library().line); f.beforeList = {}; f.unreadable = true; check(); f.unreadable = false; f.beforeList = { throw IllegalStateException("?") }; h.freeBytes = 1000; check(); assertEquals(SyncLine.NoSpace, library().line); h.freeBytes = Long.MAX_VALUE; f.beforeList = {}; check(); assertTrue(library().line is SyncLine.UpToDate)
    }

    @Test fun `the pages of comics are all alike, but not their pictures`() = runBlocking {
        val pages = listOf("1.xhtml" to "<img src='1.jpg'/>", "2.xhtml" to "<img src='2.jpg'/>"); f.put("c.epub", epub("Comic 1", id = "a", chapters = pages, extra = mapOf("1.jpg" to "cat", "2.jpg" to "dog"))); start(); read("Comic 1", .5)
        f.put("c.epub", epub("Comic 2", id = "b", chapters = pages, extra = mapOf("1.jpg" to "cow", "2.jpg" to "pig")), time = 1_700_000_100_000); check(); assertEquals(listOf("Comic 2"), titles()); assertEquals(ReadStatus.NOT_STARTED, place("Comic 2").first)
    }

    @Test fun `a corrected title and another cover`() = runBlocking {
        val text = listOf("a.xhtml" to "Once."); f.put("a.epub", epub("Teh A", id = "", chapters = text, cover = "old")); start(); read("Teh A", .5); f.file("a.epub").delete(); f.put("b.epub", epub("The A", "Someone", id = "new", chapters = text, cover = "new one")); check(); assertEquals(listOf("The A"), titles()); assertEquals(half, place("The A"))
    }

    @Test fun `another book under the same name is another book`() = runBlocking {
        f.put("book.epub", epub("First", "One")); start(); read("First", .5); f.put("book.epub", epub("Second", "Two"), time = 1_700_000_100_000); check(); assertEquals(listOf("Second"), titles()); assertEquals(ReadStatus.NOT_STARTED, place("Second").first)
        f.put("again.epub", epub("First", "One")); check(); assertEquals(half, place("First"))
    }

    @Test fun `only the number changed, and no sample shows it`() = runBlocking {
        // The samples are at 0, 1, 4, 16, 64 KB. What's between them isn't seen, but the time is.
        val a = epub("Long", series = "S", number = 2.0, chapters = listOf("a.xhtml" to (1..400).joinToString(" ") { "word$it" })); start(); f.put("l.epub", a); check(); read("Long", .5); val before = codes.noli.sniffreader.data.epub.contentOf(f.file("l.epub"))
        val at = String(a, Charsets.ISO_8859_1).indexOf("PK", 3000); val b = a.copyOf(); if (at in 3000..4000) b[at + 10] = (b[at + 10] + 1).toByte()
        f.put("l.epub", b, time = 1_700_000_200_000); assertEquals("nothing to see", before, codes.noli.sniffreader.data.epub.contentOf(f.file("l.epub"))); val n = h.reads; check(); assertEquals("so it's read again", n + 1, h.reads); assertEquals(half, place("Long")); check(); assertEquals(n + 1, h.reads)
    }

    @Test fun `a part that can't be read hides nothing and gives nothing away`() = runBlocking {
        f.put("sub/a.epub", epub("A", id = "")); f.put("b.epub", epub("B")); start(); read("A", .5)
        f.failed = listOf("sub"); f.put("copy of a.epub", epub("A", id = "", tags = listOf("Poetry"))); f.file("b.epub").delete()
        assertEquals(SyncResult.PARTLY, check()); assertEquals(SyncLine.FolderPartly, library().line); assertEquals("the new edition doesn't get her place", listOf(ReadStatus.READING, ReadStatus.NOT_STARTED), books().filter { it.title == "A" }.sortedBy { it.bookId }.map { it.status }); assertTrue("B" in titles())
        f.failed = emptyList(); assertEquals(SyncResult.OK, check()); assertEquals(2, books().filter { it.title == "A" }.size); assertFalse("B" in titles()); assertEquals(half, books().first { it.title == "A" && it.status == ReadStatus.READING }.let { it.status to it.progress })
    }

    @Test fun `a listed file that can't be read just now hides nothing`() = runBlocking {
        f.put("a.epub", epub("A")); f.put("b.epub", epub("B")); start(); read("A", .5); f.put("a.epub", epub("A", tags = listOf("Poetry")), time = 1_700_000_100_000); f.unsampled += "a.epub"; f.file("b.epub").delete()
        assertEquals(SyncResult.PARTLY, check()); assertEquals(listOf("A", "B"), titles()); f.unsampled.clear(); f.uncopied += "a.epub"; assertEquals(SyncResult.PARTLY, check()); assertEquals(listOf("A", "B"), titles()); assertEquals(emptyList<String>(), library().unreadable)
        f.uncopied.clear(); assertEquals(SyncResult.OK, check()); assertEquals(listOf("A"), titles()); assertEquals(half, place("A")); assertEquals(listOf("Poetry"), book("A").genres)
    }

    @Test fun `no answer, no permission, and an empty folder`() = runBlocking {
        f.put("a.epub", epub("A")); start(); f.unreadable = true; h.freeBytes = 1000; assertEquals(SyncResult.UNREADABLE, check()); assertEquals(SyncLine.FolderUnreadable, library().line); h.freeBytes = Long.MAX_VALUE; assertEquals(listOf("A"), titles())
        f.unreadable = false; f.file("a.epub").renameTo(f.file("a.txt")); assertEquals(SyncResult.EMPTY, check()); assertEquals(SyncLine.FolderEmpty, library().line); assertEquals("they stay", listOf("A"), titles()); f.file("a.txt").renameTo(f.file("a.epub")); assertEquals(SyncResult.OK, check())
        f.gone = true; assertEquals(SyncResult.SIGN_IN_AGAIN, check()); assertEquals(SyncLine.ChooseFolder, library().line); assertEquals(listOf("A"), titles()); assertTrue((h.accounts.session.first() as Session.SignedIn).expired)
        f.gone = false; assertEquals(SyncResult.OK, start()); assertTrue(library().line is SyncLine.UpToDate); assertEquals(1, books().size); assertEquals(1, h.reads)
    }

    @Test fun `an empty folder from the start, and one with only locked books`() = runBlocking {
        assertEquals(SyncResult.OK, start()); assertEquals(0, books().size); assertTrue(library().line is SyncLine.UpToDate)
        f.put("locked.epub", epub("L", extra = mapOf("META-INF/encryption.xml" to """<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#"><enc:EncryptedData><enc:EncryptionMethod Algorithm="http://www.w3.org/2001/04/xmlenc#aes128-cbc"/></enc:EncryptedData></encryption>""")))
        f.put("fonts.epub", epub("Fonts", extra = mapOf("META-INF/encryption.xml" to """<encryption xmlns:enc="http://www.w3.org/2001/04/xmlenc#"><enc:EncryptedData><enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/></enc:EncryptedData></encryption>""")))
        check(); assertEquals("scrambled fonts are fine", listOf("Fonts"), titles()); assertEquals(listOf("locked.epub"), library().unreadable)
    }

    @Test fun `a damaged file is tried once, and again when she asks or it changes`() = runBlocking {
        f.put("bad.epub", "no zip at all".toByteArray()); f.put("half.epub", epub("Half").copyOf(300)); f.put("percent.epub", epub("Percent", chapters = listOf("50% off.xhtml" to "x"))); f.put("ok.epub", epub("Ok")); start()
        assertEquals(listOf("Ok"), titles()); assertEquals(listOf("bad.epub", "half.epub", "percent.epub"), library().unreadable); assertTrue(library().line is SyncLine.UpToDate); val n = h.reads; check(); assertEquals(n, h.reads); tap(); assertEquals(n + 3, h.reads)
        f.put("half.epub", epub("Half"), time = 1_700_000_100_000); check(); assertEquals(listOf("Half", "Ok"), titles()); f.file("bad.epub").delete(); f.file("percent.epub").delete(); check(); assertEquals(emptyList<String>(), library().unreadable)
    }

    @Test fun `caught halfway through a copy over USB, her book stays and keeps its place`() = runBlocking {
        f.put("a.epub", epub("A", id = "")); f.put("b.epub", epub("B")); start(); read("A", .5); f.put("a.epub", epub("A corrected", id = "").copyOf(400), time = 1_700_000_100_000); check(); assertEquals(listOf("A", "B"), titles()); assertEquals(listOf("a.epub"), library().unreadable)
        f.put("a.epub", epub("A", id = "", tags = listOf("Poetry")), time = 1_700_000_200_000); check(); assertEquals(half, place("A")); assertEquals(2, books().size); assertEquals(emptyList<String>(), library().unreadable)
    }

    @Test fun `no room on the device`() = runBlocking {
        f.put("a.epub", epub("A")); start(); read("A", .5); f.put("a.epub", epub("A", tags = listOf("Poetry")), time = 1_700_000_100_000); f.put("b.epub", epub("B")); h.freeBytes = 1000
        assertEquals(SyncResult.NO_SPACE, check()); assertEquals(SyncLine.NoSpace, library().line); assertEquals(listOf("A"), titles()); h.freeBytes = Long.MAX_VALUE; assertEquals(SyncResult.OK, check()); assertEquals(listOf("A", "B"), titles()); assertEquals(half, place("A"))
    }

    @Test fun `what she changes during a check isn't undone by it`() = runBlocking {
        f.put("a.epub", epub("A", series = "S", number = 1.0)); f.put("b.epub", epub("B")); start(); val a = book("A").bookId; f.put("a.epub", epub("A", series = "S", number = 2.0, tags = listOf("Poetry")), time = 1_700_000_100_000); val n = h.reads
        h.beforeRead = { if (it == n + 1) { h.details.setGenre(a, "Horror", true); h.details.setSeries(a, "Mine", 5.0); h.library.openFile(a); read("A", .5) } }
        check(); val b = book("A"); assertEquals(listOf("Horror"), b.genres); assertEquals("Mine" to 5.0, b.seriesName to b.seriesIndex); assertEquals(h.now, b.lastOpenedAt); assertEquals(half, place("A"))
    }

    @Test fun `closed in the middle, the next check goes on`() = runBlocking {
        for (i in 1..6) f.put("$i.epub", epub("Book $i")); h.library.useFolder("tree:Books"); h.beforeRead = { h.now += 6_000; if (it == 4) throw kotlinx.coroutines.CancellationException("closed") }
        runCatching { h.library.sync() }; assertEquals("a first group was saved", 1, books().size); h.beforeRead = {}; check(); assertEquals(6, books().size); assertEquals("and wasn't read again", 4 + 5, h.reads); assertEquals(6, books().map { it.bookId }.distinct().size)
    }

    @Test fun `groups come after 5 seconds and then every 30`() = runBlocking {
        for (i in 10..30) f.put("$i.epub", epub("Book $i")); h.library.useFolder("tree:Books"); val seen = ArrayList<Pair<Int, SyncLine>>(); h.beforeRead = { h.now += 2_000; library().let { l -> if (seen.lastOrNull()?.first != l.books!!.size) seen += l.books.size to l.line } }
        h.library.sync(); assertEquals(listOf(0, 3, 18), seen.map { it.first }); assertEquals(SyncLine.Adding(4, 21), seen[1].second); assertEquals(21, books().size)
    }

    @Test fun `another folder keeps everything`() = runBlocking {
        f.put("a.epub", epub("A")); f.put("b.epub", epub("B", id = "", series = "S")); start(); read("A", .5); read("B", .25); val c = h.collections.create("Mine")!!; h.collections.setBook(c, book("A").bookId, true); val device = account().deviceId
        // The same names, sizes and times, but the other way round.
        f.put("b.epub", epub("A"), tree = "tree:Other"); f.put("new/b.epub", epub("B", id = "", series = "S", number = 3.0), tree = "tree:Other"); f.put("a.epub", epub("C"), tree = "tree:Other")
        assertEquals(SyncResult.OK, start("tree:Other")); assertEquals(listOf("A", "B", "C"), titles()); assertEquals(half, place("A")); assertEquals(.25, place("B").second, 0.0); assertEquals(ReadStatus.NOT_STARTED, place("C").first); assertEquals(listOf("A"), library().collections.single().books.map { it.title })
        assertEquals(device, account().deviceId); assertEquals("Other", account().tree!!.name); assertEquals("the old permission is given back", setOf("tree:Other"), f.kept.toSet()); assertTrue(h.dao.files(account().key).all { it.tree == "tree:Other" })
        start(); assertEquals(listOf("A", "B"), titles()); start("tree:Other"); assertEquals(listOf("A", "B", "C"), titles()); assertEquals(half, place("A"))
    }

    @Test fun `she chooses another folder while the first is still being read`() = runBlocking {
        for (i in 1..3) f.put("$i.epub", epub("Book $i")); f.put("o.epub", epub("Other"), tree = "tree:Other"); h.library.useFolder("tree:Books"); h.beforeRead = { if (it == 2) h.library.useFolder("tree:Other") }
        assertEquals(SyncResult.SIGNED_OUT, h.library.sync()); assertEquals(0, books().size); assertEquals(SyncResult.OK, h.library.sync()); assertEquals(listOf("Other"), titles())
        assertFalse("nobody can keep it", h.library.useFolder("tree:Nowhere")); assertEquals("Other", account().tree!!.name)
    }

    @Test fun `choosing another folder while the first is listed still gets it checked`() = runBlocking {
        f.put("a.epub", epub("A")); f.put("o.epub", epub("Other"), tree = "tree:Other"); h.library.useFolder("tree:Books"); f.beforeList = { f.beforeList = {}; h.library.useFolder("tree:Other") }; h.library.syncIfStale(); h.library.syncIfStale(); assertEquals(listOf("Other"), titles())
        val n = f.samples; h.beforeRead = { h.now += 120_000 }; f.put("p.epub", epub("P"), tree = "tree:Other"); h.now += 61_000; h.library.syncIfStale(); val m = f.samples; h.library.syncIfStale(); assertTrue(m > n); assertEquals("not twice in a row", m, f.samples)
    }

    @Test fun `another folder chosen before the first one is even listed`() = runBlocking {
        f.put("a.epub", epub("A")); f.put("o.epub", epub("Other"), tree = "tree:Other"); start(); h.now += 61_000; f.beforeList = { f.beforeList = {}; h.library.useFolder("tree:Other"); f.kept -= "tree:Books" }; h.library.syncIfStale()
        assertFalse("the new one isn't gone", library().line == SyncLine.ChooseFolder); h.library.syncIfStale(); assertEquals(listOf("Other"), titles()); assertTrue(library().line is SyncLine.UpToDate)
    }

    @Test fun `and to another and back again, right before the last save`() = runBlocking {
        f.put("a.epub", epub("A")); f.put("b.epub", epub("B")); f.put("o.epub", epub("Other"), tree = "tree:Other"); start(); f.file("b.epub").renameTo(f.file("b.txt")); f.put("c.epub", epub("C"))
        val n = h.reads; h.beforeRead = { if (it == n + 1) { h.library.useFolder("tree:Other"); h.library.useFolder("tree:Books") } }; assertEquals("too late, even for the same folder", SyncResult.SIGNED_OUT, check()); assertEquals(listOf("A", "B"), titles()); assertEquals(SyncResult.OK, h.library.sync()); assertEquals(listOf("A", "C"), titles())
    }

    @Test fun `stopping forgets everything but her files`() = runBlocking {
        f.put("a.epub", epub("A")); start(); read("A", .5); h.collections.create("Mine"); assertTrue(h.library.openFile(book("A").bookId) is OpenFile.Ready); val dir = h.files.temporary(account()).parentFile!!; h.library.signOut()
        assertNull(h.accounts.current()); assertEquals(emptySet<String>(), f.kept.toSet()); assertTrue(f.file("a.epub").exists()); assertFalse(dir.exists()); start(); assertEquals(ReadStatus.NOT_STARTED, place("A").first); assertEquals(0, library().collections.size)
    }

    @Test fun `stopping was cut off, and the next start finishes it`() = runBlocking {
        f.put("a.epub", epub("A")); start(); read("A", .5); h.accounts.clear() // The app died right after this.
        start(); assertEquals(listOf("A"), titles()); assertEquals(ReadStatus.NOT_STARTED, place("A").first)
    }

    @Test fun `collections, genres and series work, and are never waiting to be sent`() = runBlocking {
        f.put("a.epub", epub("A", tags = listOf("Poetry"))); f.put("b.epub", epub("B")); start(); val a = book("A").bookId; val c = h.collections.create("One")!!; h.collections.setBook(c, a, true); h.collections.rename(c, "Two"); assertEquals("Two" to listOf("A"), library().collections.single().let { it.name to it.books.map { b -> b.title } })
        h.details.renameGenre("Poetry", "Verse"); h.details.setSeries(a, "New"); h.details.setSeries(book("B").bookId, "New"); check(); assertEquals(listOf("Verse"), book("A").genres); assertEquals(listOf(1.0, 2.0), books().map { it.seriesIndex }); assertFalse(library().unsent)
        h.collections.setBook(c, a, false); assertEquals(0, library().collections.single().books.size); h.collections.delete(c); assertEquals(0, h.dao.collections(account().key).size); assertEquals(0, h.queue.changes.size)
    }

    @Test fun `what a server's book can do, a folder's can't`() = runBlocking {
        f.put("a.epub", epub("A")); start(); val id = book("A").bookId; h.library.removeFromDevice(id); h.library.getBook(id); h.library.downloadAgain(id); h.settings.update { it.copy(autoDownload = codes.noli.sniffreader.domain.AutoDownload.OFF) }; h.library.applyDownloadSetting(); assertTrue(book("A").downloaded); assertEquals(0, h.queue.takeDownloads().size)
        h.progress.markFinished(id, h.now); assertEquals(ReadStatus.FINISHED, place("A").first); h.progress.markUnread(id); assertEquals(ReadStatus.NOT_STARTED, place("A").first); assertEquals(PushResult.NOTHING_TO_SEND, h.progress.push(account().key, id)); assertEquals(0, h.queue.pushes.size); assertTrue(library().line is SyncLine.UpToDate)
    }

    @Test fun `offline changes nothing`() = runBlocking {
        h.online.value = false; f.put("a.epub", epub("A")); assertEquals(SyncResult.OK, start()); assertTrue(library().line is SyncLine.UpToDate); val began = System.currentTimeMillis(); val open = h.progress.open(book("A").bookId, this)!!; assertTrue("nobody is waited for", System.currentTimeMillis() - began < 900); assertNotNull(open.target.value); open.close()
    }

    @Test fun `genres and photos are looked up, until she turns it off`() = runBlocking {
        f.put("a.epub", epub("A")); f.put("b.epub", epub("B")); h.openLibrary.works += listOf(FakeOpenLibrary.Work("A", "A", "Ann Author", listOf("Horror")), FakeOpenLibrary.Work("B", "A", "Ann Author", listOf("Horror"))); start(); h.settings.update { it.copy(openLibrary = false) }
        assertFalse(h.lookups.wanted(account())); h.lookups.run(account()); assertEquals(emptyList<String>(), book("A").genres); h.settings.update { it.copy(openLibrary = true) }; assertTrue(h.lookups.wanted(account())); h.lookups.run(account()); assertEquals(listOf("Horror"), book("A").genres); check(); assertEquals(listOf("Horror"), book("A").genres)
    }

    @Test fun `from a server to a folder`() = runBlocking {
        val s = Harness(); try {
            s.cwa.add(FakeCwa.Book(1, "Server")); s.signInAndSync(); assertEquals(1, s.library.library.first { it.books != null }.books!!.size); s.folder.put("a.epub", epub("A")); s.library.useFolder("tree:Books"); s.library.sync(); assertEquals(listOf("A"), s.library.library.first { it.books != null }.books!!.map { it.title })
            s.library.signOut(); s.signInAndSync(); assertEquals(listOf("Server"), s.library.library.first { it.books != null }.books!!.map { it.title }); assertNull(s.accounts.current()!!.tree); assertEquals(emptySet<String>(), s.folder.kept.toSet())
        } finally { s.close() }
    }
}
