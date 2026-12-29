package codes.noli.sniffreader.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A chapter as one text, for the voice. */
class ChapterTextTest {
    private val xhtml = """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>No</title></head><body><h1>CHAPTER<br/>ONE</h1><p><span class="drop">H</span>e went<sup>12</sup> home.</p><p>And <em>then</em>, the end.</p><script>var x</script><div><p>And then</p></div></body></html>"""
    private val c = ChapterText.Chapter(xhtml)

    @Test fun `words don't run together where a paragraph or a line ends, and a big first letter stays with its word`() {
        assertEquals(listOf("chapter", "one", "he", "went", "12", "home", "and", "then", "the", "end", "and", "then"), Words.of(c.plain))
    }

    @Test fun `from a word to the page and back`() {
        val book = BookText(listOf(c.plain))
        for (word in 0 until book.size) {
            val offset = book.offsetOf(word); val spot = c.spot(offset)
            assertTrue(spot.quote!!, Words.of(spot.quote!!).first().first() == Words.of(c.plain.substring(offset)).first().first())
            assertTrue(spot.progression in 0.0..1.0)
        }
        val last = c.spot(book.offsetOf(10)); assertEquals("And then", last.quote); assertEquals("body > div:nth-of-type(1) > p:nth-of-type(1)", last.css)
        for (word in 0 until book.size) assertEquals(book.offsetOf(word), c.offset(c.spot(book.offsetOf(word))))
        // As the page says it: another path, and more words. "And then" is there twice, so the nearest one counts.
        assertEquals(book.offsetOf(10), c.offset(ChapterSpot(.9, "body > *:nth-child(5) > *:nth-child(1)", "And then", "")))
        assertEquals(c.plain.indexOf("ent"), c.offset(ChapterSpot(.1, null, "ent", "")))
        // Words that aren't there, or none: then only the position.
        assertEquals(0, c.offset(ChapterSpot(0.0, "body", "nothing like it", ""))); assertTrue(c.offset(ChapterSpot(.5)) in 10..45); assertTrue(c.offset(ChapterSpot(1.0)) > c.plain.length - 3)
    }

    /** A page can end in the middle of a line in italics. What the browser says of it is then only ".”", and there are forty of those. */
    @Test fun `the few letters after a word in italics are found where they are`() {
        val lines = (0 until 40).joinToString("") { n -> "<p>\u201cI said it to ${"abcdefghij"[n % 10]}${"klmn"[n / 10]} and <i>no</i>.\u201d</p>" + if (n % 7 == 0) "<p>${"words ".repeat(120)}</p>" else "" }
        val c = ChapterText.Chapter("<html><body>$lines</body></html>"); val text = BookText(listOf(c.plain))
        // As the page's script counts: all letters of the chapter that come before it, and all there are.
        val total = c.plain.count { it != ChapterText.BREAK }.toDouble(); var at = -1; var n = 0
        while (true) {
            at = c.plain.indexOf(".\u201d", at + 1); if (at < 0) break
            val before = c.plain.substring(0, at).count { it != ChapterText.BREAK }
            val offset = c.offset(ChapterSpot(before / total, "body", ".\u201d", "")); assertEquals("line $n", at, offset)
            assertEquals("no", Words.of(c.plain.substring(c.plain.substring(0, offset).trimEnd().length - 2, offset)).single()); assertEquals(c.plain.substring(0, at).let(Words::of).size - 1, text.wordBefore(0, offset + 2)); n++
        }
        assertEquals(40, n)
    }

    @Test fun `the same place in a chapter as the one KOReader's positions give`() {
        val there = ChapterText.find(xhtml, Xpointer.parse("/body/DocFragment[1]/body/p[2]/em/text().0")!!)!!
        assertEquals(there, c.spot(c.plain.indexOf("then")))
    }

    @Test fun `a chapter that can't be read has no words`() { for (bad in listOf("", "<html/>", "x")) ChapterText.Chapter(bad).let { assertEquals("", it.plain); assertEquals(0, it.offset(ChapterSpot(.5, "body", "x"))); assertEquals(ChapterSpot(0.0), it.spot(0)) } }
}
