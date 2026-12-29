package codes.noli.sniffreader.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchTest {
    private var id = 0L
    private fun book(title: String, author: String, series: String? = null, number: Double? = null, genres: List<String> = emptyList(), about: String? = null, here: Boolean = true) =
        LibraryBook(++id, title, sortTitle(title), listOf(author), about, series?.hashCode()?.toLong(), series, number, downloaded = here, absent = !here, genres = genres)

    private val books = listOf(
        book("Throne of Flint", "Iris J. Gale", "Throne of Flint", 1.0, listOf("Fantasy")), book("Crown of Harbour Lights", "Iris J. Gale", "Throne of Flint", 2.0, listOf("Fantasy")),
        book("Heir of Mist", "Iris J. Gale", "Throne of Flint", 3.0, listOf("Fantasy")), book("The Messenger\u2019s Map", "Iris J. Gale", "Throne of Flint", 0.5),
        book("Fourth Lantern", "Mira Barron", "The Tidewater", 1.0, listOf("Romance")), book("Copper Moon", "Mira Barron", "The Tidewater", 2.0, listOf("Romance"), here = false),
        book("Threading Day", "Mira Barron", "The Tidewater", 3.5), book("The Iliad", "Homer", genres = listOf("Classics"), about = "They live and love under the walls of Troy."),
        book("Caf\u00e9 No\u00ebl", "Ann\u00e9 Bront\u00eb"), book("1984", "George Orwell"),
    )
    private val series = SeriesRules.shelves(books, emptyMap())
    private val index = SearchIndex(books, series, Shelves.authors(books, series))
    private fun titles(q: String) = index.find(q).books.map { it.title }

    @Test fun `by title, author, series and genre, while she's still typing`() {
        assertEquals(listOf("Heir of Mist"), titles("heir")); assertEquals("Fourth Lantern", titles("four").first())
        assertEquals(4, titles("gale").size); assertEquals(4, titles("thro").size); // Not Threading Day: that would be a typo.
        assertEquals(listOf("Threading Day"), titles("threding")); assertEquals(listOf("The Iliad"), titles("classics"))
        assertEquals(listOf("Throne of Flint"), titles("throne gale flint iris").take(1))
        assertTrue(titles("heir homer").isEmpty()) // Every word has to fit the same book.
    }

    @Test fun `a number is a place in a series, or part of a title`() {
        assertEquals(listOf("Heir of Mist"), titles("throne 3")); assertEquals(listOf("Threading Day"), titles("tidewater 3.5")); assertEquals(listOf("The Messenger\u2019s Map"), titles("0.5 gale"))
        assertEquals(listOf("1984"), titles("1984")); assertTrue(titles("3").isEmpty()); assertTrue(titles("throne 9").isEmpty())
    }

    @Test fun `typos, accents and apostrophes don't matter`() {
        for (q in listOf("trone", "thorne", "throen", "thrown")) assertEquals(q, 4, titles(q).size)
        assertEquals(listOf("The Messenger\u2019s Map"), titles("messengers map")); assertEquals(listOf("The Messenger\u2019s Map"), titles("mesenger's"))
        assertEquals(listOf("Caf\u00e9 No\u00ebl"), titles("cafe noel")); assertEquals(listOf("Caf\u00e9 No\u00ebl"), titles("bronte"))
        assertEquals(3, titles("barrn").size)
        assertTrue(titles("xyz").isEmpty()); assertTrue(titles("flt").isEmpty()) // Too short for a typo.
    }

    @Test fun `a blurb counts least, and without typos`() {
        assertEquals(listOf("The Iliad"), titles("troy")); assertTrue(titles("troi").isEmpty()); assertEquals(listOf("The Iliad"), titles("love"))
    }

    @Test fun `series and authors come first, with books that aren't here too`() {
        val f = index.find("tidewater"); assertEquals(listOf("The Tidewater"), f.series.map { it.name }); assertTrue(f.books.any { it.title == "Copper Moon" })
        assertEquals(listOf("Mira Barron"), index.find("mira").authors.map { it.name }); assertTrue(index.find("  ").isEmpty); assertTrue(index.find("?!").isEmpty)
        assertEquals("Throne of Flint", titles("throne of flint").first()) // The book itself before its series mates.
    }

    @Test fun `a thousand books are searched well within the budget`() {
        val many = (1..1000).map { book("The ${listOf("Crown", "Shadow", "River", "Glass", "Winter")[it % 5]} of House $it", "Author ${it % 90}", "Saga ${it % 120}", (it % 9).toDouble(), listOf("Fantasy"), "A long story about a house, a river and a winter that would not end. ".repeat(12)) }
        val s = SeriesRules.shelves(many, emptyMap()); val big = SearchIndex(many, s, Shelves.authors(many, s))
        big.find("warm up"); val from = System.nanoTime()
        repeat(20) { big.find("shadwo saga 4") }
        val ms = (System.nanoTime() - from) / 20 / 1_000_000; println("1000 books: $ms ms"); assertTrue("$ms ms", ms < 60)
    }
}
