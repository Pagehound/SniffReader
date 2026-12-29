package codes.noli.sniffreader.domain

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FoundGenresTest {
    private fun of(vararg subjects: String) = FoundGenres.of(listOf(FoundWork("T", emptyList(), subjects.toList(), 1)))

    @Test fun `prefer widely published works and use other editions to fill gaps`() {
        val common = FoundWork("Harbour", emptyList(), listOf("Fiction, adventure"), 30)
        val other = FoundWork("Harbour", emptyList(), listOf("Fiction, historical"), 1)
        assertEquals(listOf("Adventure", "Historical Fiction"), FoundGenres.of(listOf(other, common)))
        val detailed = common.copy(subjects = listOf("Fiction, adventure", "Fantasy fiction"))
        assertEquals(listOf("Adventure", "Fantasy"), FoundGenres.of(listOf(other, detailed)))
    }

    @Test fun `headings and noise`() {
        assertEquals(listOf("Biography"), of("BIOGRAPHY & AUTOBIOGRAPHY / Historical")); assertEquals(emptyList<String>(), of("Horror tales -- Authorship", "Kings and rulers", "Magic", "nyt:fiction=2023"))
        assertEquals(setOf("Young Adult", "Romance", "Fantasy"), of("YOUNG ADULT FICTION / Romance / General", "Fantasy fiction").toSet()); assertEquals(listOf("Fantasy"), of("Fiction, fantasy, epic", "Europe, history", "Juvenile fiction"))
        assertEquals(listOf("Children's"), of("Juvenile fiction", "Children's fiction")); assertEquals(emptyList<String>(), of("Mystery", "Humor", "Romance", *Array(9) { "Kansas $it" }))
    }

    @Test fun `the same author, whatever the order, the dots and the script`() {
        assertTrue(FoundGenres.sameName("Rowling, J.K.", "J. K. Rowling")); assertTrue(FoundGenres.sameName("Emily Bront\u00eb", "emily bronte")); assertFalse(FoundGenres.sameName("Emily R. Wilson", "Emily H. Wilson"))
        assertFalse(FoundGenres.sameName("", "")); assertFalse(FoundGenres.sameName("\u1f4d\u03bc\u03b7\u03c1\u03bf\u03c2", "Homer")); assertEquals("\u03bf\u03bc\u03b7\u03c1\u03bf\u03c2", FoundGenres.plain("\u1f4d\u03bc\u03b7\u03c1\u03bf\u03c2"))
    }
}
