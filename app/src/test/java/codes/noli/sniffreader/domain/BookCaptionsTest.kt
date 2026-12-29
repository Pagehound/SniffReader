package codes.noli.sniffreader.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookCaptionsTest {
    @Test fun authorPrecedesAnExplicitTranslatorCreditWithoutChangingTheSource() {
        val raw = "Mira Barron - translator Lumen"
        val book = LibraryBook(1, "The Crossing", "crossing", listOf(raw))
        val caption = "Lumen, Mira Barron - translator"
        assertEquals(caption, book.byline)
        assertEquals(caption, book.copy(authors = listOf("Mira Barron - translator", "Lumen")).byline)
        assertEquals(listOf(raw), book.authors)
        for (name in listOf(caption, "Mira Barron - translator", "A, B", "The Translator", "A - translator and editor")) {
            assertEquals(name, book.copy(authors = listOf(name)).byline)
        }
    }

    @Test fun descriptionsArePlainTextWithBoundariesBetweenParagraphsAndSentences() {
        assertEquals("Rising tides\n\nThe sea. The shore! Where next?",
            bookDescription("## Rising tides\n\nThe **sea**.The _shore_!Where next?"))
        assertEquals("Read more\n\nSalt & sand", bookDescription("<p>Read <em>more</em></p><p>Salt&nbsp;&amp; sand</p>"))
        assertEquals("Edition 3.14, J.R.R. Tolkien, x_y and 2 * 3",
            bookDescription("[Edition](https://example.org) 3.14, J.R.R. Tolkien, x_y and 2 * 3"))
        assertNull(bookDescription("<p>&#160;</p>"))
        assertNull(bookDescription(null))
    }
}
