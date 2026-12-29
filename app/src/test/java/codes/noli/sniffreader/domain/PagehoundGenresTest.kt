package codes.noli.sniffreader.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class PagehoundGenresTest {
    @Test fun displayDropsBlankAndFormatLabelsAndKeepsUnknownCommaNames() {
        val source = listOf("&#160;", "&#xA0;", "&nbsp;", "\u00a0", "&amp;#160;", "<p>&nbsp;</p>",
            "Audiobook", "AUDIOBOOKS", "Children’s Audiobooks", "Children's Audiobooks",
            "Night, sky", "Mystery, Thriller & Suspense", "Stories about audiobooks",
            "Science Fiction & Fantasy, Growing Up & Facts of Life, Literature & Fiction",
            "Growing Up & Facts of Life, Literature & Fiction, Science Fiction &amp; Fantasy")
        assertEquals(listOf("Night, sky", "Mystery, Thriller & Suspense", "Stories about audiobooks",
            "Science Fiction & Fantasy", "Growing Up & Facts of Life", "Literature & Fiction"), PagehoundGenres.display(source))
    }

    @Test fun removingOneMemberOfABundleKeepsHiddenFormatsAndUnrelatedRawNames() {
        val source = listOf("Fantasy, Audiobooks, Romance", "Salt &amp; Water", "Cozy, quiet")
        val remaining = PagehoundGenres.edited(source, PagehoundGenres.display(source) - "Fantasy")
        assertEquals(listOf("Audiobooks, Romance", "Salt &amp; Water", "Cozy, quiet"), remaining)
        assertEquals(listOf("Romance", "Salt & Water", "Cozy, quiet"), PagehoundGenres.display(remaining))
        assertEquals(listOf("Audiobooks"), PagehoundGenres.edited(remaining, emptyList()))
    }
}
