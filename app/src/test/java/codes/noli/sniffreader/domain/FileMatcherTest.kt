package codes.noli.sniffreader.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Whose file is it? Her place hangs on the answer. */
class FileMatcherTest {
    private fun content(n: Int) = Content("md5-$n", 1000L + n)
    private fun book(n: Long, title: String = "Title $n", author: String = "Author", id: String = "id-$n") = KnownBook(n, content(n.toInt()), id, title, author)
    private fun file(path: String, stamp: String? = "1:1", bookId: Long? = null, refused: Boolean = false, here: Boolean = true) = KnownFile(path, stamp, bookId, refused, here)
    private fun found(path: String, size: Long? = 1, time: Long? = 1) = FoundFile(path, path, size, time)
    private fun matcher(books: List<KnownBook>, files: List<KnownFile> = emptyList(), failed: List<String> = emptyList()) = FileMatcher(books, files, failed)

    @Test fun `unchanged is the same path, size and time, in the same folder`() {
        val m = matcher(listOf(book(1)), listOf(file("a.epub", bookId = 1), file("b.epub", stamp = null, bookId = 1), file("c.epub", bookId = 1, here = false)))
        assertNotNull(m.unchanged(found("a.epub"))); assertNull(m.unchanged(found("a.epub", time = 2))); assertNull(m.unchanged(found("a.epub", size = 2)))
        assertNull(m.unchanged(found("a.epub", size = null))); assertNull(m.unchanged(found("a.epub", time = null))); assertNull(m.unchanged(found("b.epub", size = null, time = null)))
        assertNull("another folder with the same names", m.unchanged(found("c.epub"))); assertNull(m.unchanged(found("new.epub")))
    }

    @Test fun `the content decides, whatever the files are called now`() {
        // 02 became 03 and 03 became 04. And two that swapped names.
        val m = matcher(listOf(book(2), book(3)), listOf(file("02.epub", bookId = 2), file("03.epub", bookId = 3)))
        assertEquals(2L, m.bySample(content(2))); assertEquals(3L, m.bySample(content(3))); assertNull(m.bySample(content(9)))
        assertEquals("a second copy", 2L, m.bySample(content(2))); assertEquals(setOf(2L, 3L), m.present)
    }

    @Test fun `the same chapters are the same book, whatever is written about it`() {
        fun m(vararg b: KnownBook) = matcher(b.toList(), listOf(file("a.epub", bookId = 1)))
        for (path in listOf("a.epub", "new.epub")) {
            assertEquals("corrected", 1L, m(book(1).copy(text = "t")).byWork(path, content(9), Work("new-id", "The Title", "Someone", "t")))
            assertNull("other chapters", m(book(1).copy(text = "t")).byWork(path, content(9), Work("id-1", "The Title", "Author", "u"))); assertNull("nothing known", m(book(1)).byWork(path, content(9), Work("id-1", "The Title", "Author")))
        }
        assertEquals("the text counts more than the place", 2L, m(book(1).copy(text = "t"), book(2).copy(text = "u")).byWork("a.epub", content(9), Work("", "Title 1", "Author", "u")))
        val twins = arrayOf(book(1, "A").copy(text = "t"), book(2, "B").copy(text = "t")); assertEquals("the one at its place", 1L, m(*twins).byWork("a.epub", content(9), Work("", "C", "", "t"))); assertNull("either could be it", m(*twins).byWork("b.epub", content(9), Work("", "C", "", "t")))
    }

    @Test fun `one identifier for all volumes proves nothing, however they're numbered`() {
        for ((old, new) in listOf("Vol 1" to "Vol 2", "Vol1" to "Vol2", "Vol I" to "Vol II", "Book Eleven" to "Book Twelve", "Teil zwei" to "Teil drei")) for (path in listOf("a.epub", "b.epub"))
            assertNull("$old, $new", matcher(listOf(book(1, old, id = "all").copy(text = "t")), listOf(file("a.epub", bookId = 1))).byWork(path, content(9), Work("all", new, "Author", "u")))
    }

    @Test fun `a new edition with other chapters`() {
        fun m(b: KnownBook = book(1)) = matcher(listOf(b.copy(text = "t")), listOf(file("a.epub", bookId = 1)))
        assertEquals("at its place", 1L, m().byWork("a.epub", content(9), Work("new-id", "title 1", " author ", "u"))); assertEquals("elsewhere", 1L, m().byWork("b.epub", content(9), Work("id-1", "Title 1", "Author", "u")))
        assertEquals("without an identifier", 1L, m(book(1, id = "")).byWork("b.epub", content(9), Work("x", "Title 1", "Author", "u"))); assertNull("another identifier elsewhere", m().byWork("b.epub", content(9), Work("id-7", "Title 1", "Author", "u")))
        assertNull("by someone else", m().byWork("a.epub", content(9), Work("new-id", "Title 1", "Someone", "u"))); assertNull("another book under the old name", m().byWork("a.epub", content(9), Work("x", "Y", "Z", "u")))
        assertNull("empty says nothing", m(book(1, "", "", "")).byWork("a.epub", content(9), Work("", "", "", "u")))
        assertNull("two could be it", matcher(listOf(book(1, "Same", id = ""), book(2, "Same", id = ""))).byWork("new.epub", content(9), Work("", "Same", "Author")))
    }

    @Test fun `a book that has its file is never given away`() {
        val m = matcher(listOf(book(1)), listOf(file("a.epub", bookId = 1))); m.claim(1)
        assertNull(m.byWork("b.epub", content(9), Work("id-1", "Title 1", "Author"))); assertNull(m.byWork("a.epub", content(9), Work("id-1", "Title 1", "Author")))
    }

    @Test fun `nor one whose file may be in a folder that can't be read just now`() {
        val same = Work("id-1", "Title 1", "Author")
        assertNull(matcher(listOf(book(1)), listOf(file("sub/a.epub", bookId = 1)), listOf("sub")).byWork("b.epub", content(9), same))
        assertNull("from the folder before", matcher(listOf(book(1)), listOf(file("a.epub", bookId = 1, here = false)), listOf("sub")).byWork("b.epub", content(9), same))
        assertEquals("sub2 isn't in sub", 1L, matcher(listOf(book(1)), listOf(file("sub2/a.epub", bookId = 1)), listOf("sub")).byWork("b.epub", content(9), same))
        assertEquals("from the folder before, with all of this one read", 1L, matcher(listOf(book(1)), listOf(file("a.epub", bookId = 1, here = false))).byWork("b.epub", content(9), same))
    }

    @Test fun `each new file sees what the ones before it have become`() {
        val m = matcher(listOf(book(1)))
        assertEquals(1L, m.byWork("x.epub", content(9), Work("id-1", "Title 1", "Author"))); assertNull("taken", m.byWork("y.epub", content(8), Work("id-1", "Title 1", "Author")))
        assertEquals("known by its new content", 1L, m.bySample(content(9))); m.added(KnownBook(5, content(5), "", "New", "N")); assertEquals(5L, m.bySample(content(5)))
    }
}
