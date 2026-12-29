package codes.noli.sniffreader.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class GenresTest {
    private fun book(id: Long, vararg tags: String, series: Long? = 1, own: List<String>? = null, found: List<String> = emptyList()) =
        LibraryBook(id, "B$id", "b$id", listOf("A"), seriesId = series, seriesName = series?.let { "S$it" }, seriesIndex = id.toDouble(), tags = tags.toList(), ownGenres = own, foundGenres = found)
    private fun genres(vararg b: LibraryBook) = Genres.fill(b.toList()).map { it.genres }

    @Test fun `the server's real tags`() {
        fun of(vararg t: String) = Genres.of(t.toList())
        assertEquals(listOf("Fantasy", "Romance", "Adventure"), of("Fiction", "Fantasy", "Epic", "Romance", "Action & Adventure", "Dragons & Mythical Creatures"))
        assertEquals(listOf("Fantasy", "Romance", "Short Stories"), of("Red Tower", "Mira Barron", "Romantasy", "Not Book Four", "Dragons", "short stories", "POVs", "lore", "Fantasy", "multi-pov"))
        assertEquals(listOf("Romance"), of("Adult", "Anthologies", "Contemporary", "Romance")); assertEquals(listOf("Paranormal", "Romance"), of("Jo J. Gale", "paranormal", "Harbour and Sea", "Romance"))
        assertEquals(emptyList<String>(), of("sort4", "\u00a0", "Sabotage", "")); assertEquals(listOf("Politics"), of("Revolution", "Guerrilla", "Anarchy", "Weapons"))
        assertEquals(listOf("Cozy", "Fantasy"), of("genre:Cozy", "Genre: cozy", "fantasy"))
        for (g in Genres.KNOWN) assertEquals(listOf(g), of(g))
    }

    @Test fun `her choice, then the server, then what was found, then the series`() {
        val mates = arrayOf(book(1, "Fantasy", "Romance"), book(2, "Fantasy"))
        assertEquals(listOf("Fantasy"), genres(*mates, book(3))[2]) // Half of the others say Romance: that isn't most of them.
        assertEquals(listOf("Horror", "Fantasy"), genres(*mates, book(3, found = listOf("Horror")))[2]); assertEquals(listOf("Mystery", "Fantasy"), genres(*mates, book(3, "Crime", found = listOf("Horror")))[2])
        assertEquals(listOf(listOf("Romance", "Fantasy"), listOf("Fantasy", "Romance"), listOf("Romance", "Fantasy")), genres(book(1, "Romance"), book(2, "Fantasy", "Romance"), book(3, "Romance", "Fantasy")))
        assertEquals(listOf("Cozy"), genres(*mates, book(3, "Crime", own = listOf("Cozy")))[2])
        assertEquals(emptyList<String>(), genres(*mates, book(3, "Crime", own = emptyList()))[2]) // Choosing none is a choice too.
        assertEquals(emptyList<String>(), genres(*mates, book(3, series = null))[2])
        assertEquals(listOf("Fantasy"), genres(book(1, "Fantasy"), book(2, "Fantasy"), book(3, "Fantasy", "Horror"), book(4))[3]) // One of three isn't enough.
    }

    @Test fun `the shelves`() {
        val b = Genres.fill(listOf(book(2, "Fantasy"), book(1, "Fantasy", "Romance"), book(3, "Horror", series = null)))
        assertEquals(listOf("Fantasy" to listOf(1L, 2L), "Horror" to listOf(3L), "Romance" to listOf(1L)), Shelves.genres(b).map { g -> g.name to g.books.map { it.bookId } })
        val both = b.map { if (it.bookId == 3L) it.copy(authors = listOf("Zed Able", "A")) else it }
        val a = Shelves.authors(both, SeriesRules.shelves(both, emptyMap()))
        assertEquals(listOf("A", "Zed Able"), a.map { it.name }); assertEquals(listOf(1L, 2L, 3L), a[0].books.map { it.bookId }); assertEquals(listOf(3L), a[1].books.map { it.bookId })
    }
}
