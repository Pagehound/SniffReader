package codes.noli.sniffreader.domain

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PlacesTest {
    private val chapter = """<?xml version="1.0" encoding="utf-8"?>
        <html xmlns="http://www.w3.org/1999/xhtml"><head><title>Skip me</title></head>
        <body class="x"><section><h1>One</h1>
        <p>First paragraph, short.</p>
        <p>Second <em>with emphasis</em> and then a good deal of text after it, long enough to quote from.</p>
        <div><img src="a.png"/></div>
        <p>Last&nbsp;one.</p></section></body></html>"""

    private fun find(xp: String) = ChapterText.find(chapter, Xpointer.parse(xp)!!)

    @Test fun `xpointers of every shape`() {
        assertEquals(Xpointer(37, listOf(Xpointer.Step("body", 1), Xpointer.Step("p", 31), Xpointer.Step("text()", 1)), 12), Xpointer.parse("/body/DocFragment[37]/body/p[31]/text().12"))
        assertEquals(Xpointer(6, emptyList(), 0), Xpointer.parse("/body/DocFragment[6].0"))
        assertEquals(Xpointer(6, emptyList(), 0), Xpointer.parse("/body/DocFragment[6]"))
        assertEquals(2, Xpointer.parse("/body/DocFragment[2]/body/section/p[2]/text()[2].9")!!.path.last().index)
        // A book with one chapter has no index at all.
        assertEquals(Xpointer(1, listOf(Xpointer.Step("body", 1), Xpointer.Step("p", 4), Xpointer.Step("text()", 1)), 7), Xpointer.parse("/body/DocFragment/body/p[4]/text().7"))
        for (bad in listOf("", "x", "/body/p[1]", "/body/DocFragment[a]", "/body/DocFragment[0]", "/body/DocFragment[99999999999]", "/body/DocFragment[1]/body/p[0]/text().1",
            "/body/DocFragment[1]/body/p[99999999999]/text().1", "/body/DocFragment[1]/body/p[2]/text().99999999999", "/body/DocFragment[1]x")) assertNull(bad, Xpointer.parse(bad))
    }

    @Test fun `text is found with a quote that stays inside its own piece of text`() {
        val s = find("/body/DocFragment[1]/body/section/p[2]/text()[2].5")!!
        assertEquals("then a good deal of text after it, long ", s.quote); assertEquals(" and ", s.before)
        assertEquals("body > section:nth-of-type(1) > p:nth-of-type(2)", s.css)
        assertEquals("with emphasis", find("/body/DocFragment[1]/body/section/p[2]/em/text().0")!!.quote)
        assertEquals("graph, short.", find("/body/DocFragment[1]/body/section/p[1]/text().10")!!.quote)
    }

    @Test fun `an element stands for its first text, and an image has only a position`() {
        assertEquals("One", find("/body/DocFragment[1]/body/section/h1")!!.quote)
        val image = find("/body/DocFragment[1]/body/section/div/img.0")!!
        assertNull(image.quote); assertEquals(true, image.progression in 0.7..0.95)
        val order = listOf("h1", "p[1]", "p[2]", "div", "p[3]").map { find("/body/DocFragment[1]/body/section/$it")!!.progression }
        assertEquals(order.sorted(), order)
    }

    @Test fun `what isn't there isn't found`() {
        for (xp in listOf("p[9]/text().0", "table/tr")) assertNull(find("/body/DocFragment[1]/body/section/$xp"))
        assertNull(ChapterText.find("not xml at all", Xpointer.parse("/body/DocFragment[1]/body/p")!!))
        assertNotNull(find("/body/DocFragment[1]/body/section/p[1]/text().9999"))
    }

    // KOReader offsets can cross element boundaries.
    private val messy = """<html xmlns="http://www.w3.org/1999/xhtml"><head/><body>
        <p>
          <i>The</i>
          <i>Odyssey</i> is a poem <b>and</b> <b>more</b> than that.</p>
        <p>Order of the
              Phoenix  may be found
            at number twelve.</p>
        <p>\u00a0</p>
        <p>After the gap.</p>
        <div>Loose words <br/>
          <p>Inside</p>
          and loose again <i>x</i> end</div>
        <p> </p></body></html>""".replace("\\u00a0", "\u00a0")

    private fun messy(xp: String) = ChapterText.find(messy, Xpointer.parse("/body/DocFragment[1]/body/$xp")!!)

    @Test fun `blank text between words counts, blank text around blocks doesn't`() {
        assertEquals("is a poem ", messy("p[1]/text()[2].0")!!.quote); assertEquals(" ", messy("p[1]/text()[2].0")!!.before)
        assertEquals("than that.", messy("p[1]/text()[4].1")!!.quote)
        assertEquals("and loose again ", messy("div/text()[2].0")!!.quote!!)
        assertEquals("end", messy("div/text()[3].1")!!.quote)
    }

    @Test fun `a run of spaces counts as one letter`() {
        assertEquals("Phoenix", messy("p[2]/text().13")!!.quote!!.take(7)); assertEquals("may be", messy("p[2]/text().21")!!.quote!!.take(6))
        assertEquals("twelve.", messy("p[2]/text().44")!!.quote)
    }

    @Test fun `line endings are the ones the page has`() {
        val s = ChapterText.find("<html><body><p>One two\r\nthree\rfour five</p></body></html>", Xpointer.parse("/body/DocFragment[1]/body/p/text().4")!!)!!
        assertEquals("two\nthree\nfour five", s.quote)
    }

    @Test fun `from an empty line the next words count, and at the chapter's end only the position`() {
        assertEquals("After the gap.", messy("p[3]/text().0")!!.quote); assertEquals("body > p:nth-of-type(4)", messy("p[3]/text().0")!!.css)
        assertEquals("After the gap.", messy("p[2]/text().9999")!!.quote)
        val end = messy("p[5]")!!; assertNull(end.quote); assertEquals(true, end.progression > 0.9)
    }

    @Test fun `a piece of text that isn't there leads to its paragraph, and a child number to nothing`() {
        assertEquals("First paragraph, short.", find("/body/DocFragment[1]/body/section/p[1]/text()[3].0")!!.quote)
        assertNull(find("/body/DocFragment[1]/body/section.4"))
        assertEquals("One", find("/body/DocFragment[1]/body/section.0")!!.quote)
    }

    @Test fun `a place in the book survives the trip to a percentage and back`() {
        val scale = BookScale(listOf(1, 30, 0, 12, 200))
        for (c in listOf(0, 1, 3, 4)) for (p in listOf(0.0, 0.001, 0.25, 0.5, 0.999, 1.0)) {
            assertEquals(p, scale.inChapter(c, scale.inBook(c, p)), 1e-9)
            if (p < 1) assertEquals(c, scale.chapterAt(scale.inBook(c, p) + 1e-12))
        }
        assertEquals(4, scale.chapterAt(1.0)); assertEquals(0.0, scale.inChapter(2, 0.5), 0.0)
        assertEquals(true, scale.inChapter(4, 0.98) < 1.0) // The cap lands a little early, never past the end.
        assertEquals(0, BookScale(emptyList()).chapterAt(0.5)); assertEquals(1.0, scale.inChapter(1, 0.9), 0.0)
    }

    @Test fun `records become places, counting linear=no spine entries`() = runBlocking {
        val spine = listOf("cover", "notes", "one", "two"); val chapters = listOf("cover", "one", "two")
        val scale = BookScale(listOf(1, 9, 10))
        suspend fun at(progress: String, percentage: Double) = Restore.target(ServerRecord(progress, percentage, null, null), spine, chapters, scale) { chapter }
        assertEquals(1, at("/body/DocFragment[3]/body/section/p[1]/text().0", 0.3).let { assertEquals("First paragraph, short.", it.spot.quote); it.chapter })
        val ours = at("/body/DocFragment[4]", scale.inBook(2, 0.37)); assertEquals(2, ours.chapter); assertEquals(0.37, ours.spot.progression, 1e-9); assertNull(ours.spot.quote)
        val broken = at("/body/DocFragment[3]/body/table", scale.inBook(1, 0.5)); assertEquals(1, broken.chapter); assertEquals(0.5, broken.spot.progression, 1e-9)
        val hidden = at("/body/DocFragment[2]/body/p", scale.inBook(2, 0.2)); assertEquals(2, hidden.chapter); assertEquals(0.2, hidden.spot.progression, 1e-9)
        assertEquals(1, at("garbage", scale.inBook(1, 0.1)).chapter); assertEquals(2, at("/body/DocFragment[99]", 1.0).chapter)
    }
}
