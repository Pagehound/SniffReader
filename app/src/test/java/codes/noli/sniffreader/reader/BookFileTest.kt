package codes.noli.sniffreader.reader

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.FakeCwa
import codes.noli.sniffreader.domain.ServerRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class BookFileTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private fun file(bytes: ByteArray) = File.createTempFile("book", ".epub", context.cacheDir).apply { writeBytes(bytes) }
    private fun prepared(s: String) = Chapters.prepare(s.toByteArray()).decodeToString()

    @Test fun `open tags in the head are closed, and nothing else changes`() {
        assertEquals("""<html><head><meta charset="utf-8"/><link rel="x" href="a>b"/><meta name='a'/><title>T</title>${Chapters.EXTRAS}</head><body><meta x><p>é</p></body></html>""",
            prepared("""<html><head><meta charset="utf-8"><link rel="x" href="a>b"/><meta name='a'></meta><title>T</title></head><body><meta x><p>é</p></body></html>"""))
        assertEquals("<html><head>${Chapters.EXTRAS}</head><body/></html>", prepared("<html><head/><body/></html>"))
        assertEquals("<html><header>x</header><body/></html>", prepared("<html><header>x</header><body/></html>"))
    }

    @Test fun `text in another encoding survives`() {
        val latin = "<html><head></head><body>caf\u00e9</body></html>".toByteArray(Charsets.ISO_8859_1)
        assertEquals("caf\u00e9", Chapters.prepare(latin).toString(Charsets.ISO_8859_1).substringAfter("<body>").substringBefore("</body>"))
        val wide = "<html><head></head><body/></html>".toByteArray(Charsets.UTF_16)
        assertArrayEquals(wide, Chapters.prepare(wide))
    }

    @Test fun `chapters are counted the way KOReader does, spaces in names included`() = runBlocking {
        val book = BookFile.open(context, file(FakeCwa.epub(FakeCwa.Book(1, "First"))))!!
        assertEquals(listOf(1, 3), book.publication.readingOrder.indices.map { book.spineIndex(it) }) // Entry 2 is linear="no".
        val words = book.find(ServerRecord("/body/DocFragment[3]/body/p/text().6", 0.6, 1, "KO"))
        assertEquals(1, words.chapter); assertTrue(words.spot.quote!!.startsWith("ch3. First"))
        assertEquals(0, book.find(ServerRecord("/body/DocFragment[1]/body/p", 0.1, 1, "KO")).chapter)
        book.close()
    }

    /** Two files with three chapters in the first, one that goes on for a file more, and a second line for the same spot. */
    private fun several() = java.io.ByteArrayOutputStream().also { out ->
        java.util.zip.ZipOutputStream(out).use { z ->
            fun put(name: String, text: String) { z.putNextEntry(java.util.zip.ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry() }
            fun page(body: String) = "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>x</title></head><body>$body</body></html>"
            put("mimetype", "application/epub+zip"); put("META-INF/container.xml", """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles><rootfile full-path="o.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
            put("o.opf", """<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="i"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="i">x</dc:identifier><dc:title>T</dc:title><dc:language>en</dc:language></metadata>
                <manifest><item id="n" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>${(0..3).joinToString("") { """<item id="f$it" href="f$it.xhtml" media-type="application/xhtml+xml"/>""" }}</manifest><spine>${(0..3).joinToString("") { """<itemref idref="f$it"/>""" }}</spine></package>""")
            for (i in 0..3) put("f$i.xhtml", page("<h1 id=\"one\">a</h1><h1 id=\"two\">b</h1><h1 id=\"three\">c</h1>"))
            put("nav.xhtml", "<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\"><head><title>x</title></head><body><nav epub:type=\"toc\"><ol>" +
                listOf("f1.xhtml#one" to "One", "f1.xhtml#two" to "Two", "f1.xhtml#two" to "Two again", "f1.xhtml#three" to "Three", "f3.xhtml" to "Four").joinToString("") { (h, t) -> "<li><a href=\"$h\">$t</a></li>" } + "</ol></nav></body></html>")
        }
    }.toByteArray()

    @Test fun `several chapters in one file, and one in several files`() = runBlocking {
        val b = BookFile.open(context, file(several()))!!; fun name(i: Int?) = i?.let { b.contents[it].title }
        assertEquals(listOf("One", "Two", "Three"), b.entriesIn(1).map(::name)); assertEquals(null, b.entryBefore(1)); assertEquals("Three", name(b.entryBefore(2))); assertEquals(listOf("Four"), b.entriesIn(3).map(::name))
        fun beside(entry: String?, chapter: Int, by: Int) = b.beside(b.contents.indexOfFirst { it.title == entry }.takeIf { it >= 0 }, chapter, by)?.let { l -> "${b.chapterOf(l.href)}#${l.locations.fragments.firstOrNull().orEmpty()}" }
        assertEquals("1#two", beside("One", 1, 1)); assertEquals("1#three", beside("Two", 1, 1)); assertEquals("3#", beside("Three", 1, 1)); assertEquals("3#", beside("Three", 2, 1)); assertNull(beside("Four", 3, 1))
        assertEquals("1#one", beside("Two", 1, -1)); assertNull(beside("One", 1, -1)); assertEquals("1#three", beside("Four", 3, -1)); assertEquals("1#one", beside(null, 0, 1)); assertNull(beside(null, 0, -1))
        assertTrue("[\"a\\\"b\",null]" in Reading.passed(listOf("a\"b", null))); b.close()
    }

    @Test fun `a file that isn't a book is refused`() = runBlocking {
        assertNull(BookFile.open(context, file("no".toByteArray()))); assertNull(BookFile.open(context, File("/nowhere.epub")))
    }
}
