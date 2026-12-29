package codes.noli.sniffreader.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingTest {
    private fun recording(title: String, author: String = "Ann Author", series: String? = null, number: Double? = null, seconds: Double = 1.0, id: String = title) = Called(id, title, listOf(author), series, number, seconds)
    private fun ebook(title: String, author: String = "Ann Author", series: String? = null, number: Double? = null, id: String = title) = Called(id, title, listOf(author), series, number)

    @Test fun `a mixed library pairs matching volumes and leaves unrelated editions alone`() {
        val ebooks = (1..43).map { ebook("Tidewater $it", series = "Tidewater", number = it.toDouble()) }
        val audio = (1..47).map {
            when (it) {
                in 1..13 -> recording("Tidewater $it (Unabridged)")
                in 14..20 -> recording("A different title $it", series = "The Tidewater Series (Full-Cast)", number = it.toDouble())
                else -> recording("Tidewater $it", author = "Someone Else")
            }
        }
        assertEquals((0 until 20).associate { audio[it].id to ebooks[it].id }, Pairing.pairs(audio, ebooks))
    }

    @Test fun `titles are compared without case, accents, articles and what's added`() {
        for (t in listOf("the caf\u00e9 at night", "Cafe at Night (Unabridged)", "A Cafe at Night: A Novel", "Cafe at Night - Book One"))
            assertEquals(t, mapOf(t to "The Caf\u00e9 at Night"), Pairing.pairs(listOf(recording(t)), listOf(ebook("The Caf\u00e9 at Night"))))
    }

    @Test fun `the same title by someone else is another book`() {
        assertTrue(Pairing.pairs(listOf(recording("Mist", "Iris Gale")), listOf(ebook("Mist", "Kai Park"))).isEmpty())
        assertEquals(1, Pairing.pairs(listOf(recording("The Crossing", "Mira Barron - translator Homer")), listOf(ebook("The Crossing", "Homer"))).size)
    }

    @Test fun `without a number the series says nothing`() {
        assertTrue(Pairing.pairs(listOf(recording("One", series = "Saga")), listOf(ebook("Two", series = "Saga", number = 1.0))).isEmpty())
        assertTrue(Pairing.pairs(listOf(recording("One", series = "Saga", number = 2.0)), listOf(ebook("Two", series = "Saga", number = 1.0))).isEmpty())
        assertEquals(1, Pairing.pairs(listOf(recording("One", series = "The Salt Trilogy", number = 1.0)), listOf(ebook("Two", series = "Salt", number = 1.0))).size)
    }

    @Test fun `two ebooks that fit are none, and of two recordings the longer one counts`() {
        assertTrue(Pairing.pairs(listOf(recording("One")), listOf(ebook("One", id = "a"), ebook("The One", id = "b"))).isEmpty())
        assertEquals(mapOf("long" to "One"), Pairing.pairs(listOf(recording("One", seconds = 5.0, id = "short"), recording("One", seconds = 9.0, id = "long")), listOf(ebook("One"))))
    }

    @Test fun `series by either name`() {
        assertTrue(Pairing.sameSeries("Lanterns Trilogy", "The Lanterns")); assertTrue(Pairing.sameSeries("Quiet Orchard (Full-Cast Editions)", "Quiet Orchard"))
        assertFalse(Pairing.sameSeries("Orchard and Grove", "Harbour and Sea")); assertFalse(Pairing.sameSeries("Trilogy", "Series"))
        assertNull(Pairing.pairs(listOf(recording("X", series = "Trilogy", number = 1.0)), listOf(ebook("Y", series = "Series", number = 1.0)))["X"])
    }
}
