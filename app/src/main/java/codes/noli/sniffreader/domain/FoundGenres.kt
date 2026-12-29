package codes.noli.sniffreader.domain

import java.text.Normalizer

/** One entry in Open Library. The same book may have several, and so may a comic made of it. */
data class FoundWork(val title: String, val authors: List<FoundAuthor>, val subjects: List<String>, val editions: Int)
data class FoundAuthor(val key: String, val name: String)

/**
 * Maps Open Library subjects to genres, leaving uncertain cases unclassified.
 */
object FoundGenres {
    private val TRUE_STORIES = setOf("Biography", "History", "True Crime", "Politics", "Cooking", "Nonfiction")
    /** These can be fiction or not. */
    private val EITHER = setOf("Classics", "Poetry", "Humor", "Mythology", "Graphic Novels", "Short Stories", "Children's", "Young Adult")
    private val FORMS = mapOf("fiction" to emptyList(), "juvenile fiction" to listOf("Children's"), "childrens fiction" to listOf("Children's"), "young adult fiction" to listOf("Young Adult"))
    /** Library headings of its own, and words that say too little when they stand alone. */
    private val EXTRA = mapOf("greek epic poetry" to listOf("Classics", "Poetry"), "epic poetry greek" to listOf("Classics", "Poetry"), "classical epic poetry" to listOf("Classics", "Poetry"),
        "love romance" to listOf("Romance"), "fantasy magic" to listOf("Fantasy")) +
        listOf("magic", "wizards", "witches", "ghosts", "historical", "crime", "supernatural", "adventure", "comedy", "kids", "teen").associateWith { emptyList() }
    /** What they mean as a part of a fiction heading. */
    private val IN_FICTION = mapOf("historical" to "Historical Fiction", "crime" to "Mystery", "ghost" to "Paranormal", "ghosts" to "Paranormal", "supernatural" to "Paranormal", "occult supernatural" to "Paranormal", "adventure" to "Adventure")
        .mapValues { listOf(it.value) }

    /** Lower case, without accents and signs, in any script. */
    fun plain(s: String): String = Regex("[\\p{L}\\p{N}_]+").findAll(Normalizer.normalize(s.replace(Regex("['\u2019]"), ""), Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "").lowercase()).joinToString(" ") { it.value }
    /** "Rowling, J.K." is J. K. Rowling. */
    fun sameName(a: String, b: String) = plain(a).split(' ').sorted().let { it != listOf("") && it == plain(b).split(' ').sorted() }

    private val tags by lazy { Genres.table.entries.associate { plain(it.key) to it.value } }
    private fun heading(h: String, fiction: Boolean = false): List<String> {
        val p = plain(h)
        if (fiction) IN_FICTION[p]?.let { return it }
        return FORMS[p] ?: EXTRA[p] ?: tags[p].orEmpty()
    }

    /** What one subject says: its genres, and whether it calls the book fiction, a true story, or neither. */
    private class Said(val genres: List<String>, val fiction: Boolean?)
    private fun of(genres: List<String>) = Said(genres, if (genres.any { it in TRUE_STORIES }) false else if (genres.any { it !in EITHER }) true else null)

    private fun meaning(subject: String): Said {
        val s = subject.trim()
        if (':' in s) return Said(emptyList(), null) // "nyt:...", "series:..."
        if (" / " in s) { // "YOUNG ADULT FICTION / Romance / General", but "BIOGRAPHY & AUTOBIOGRAPHY / Historical" is a biography.
            val parts = s.split(" / ")
            return if (plain(parts[0]) in FORMS) Said(heading(parts[0]) + parts.drop(1).flatMap { heading(it, true) }, true) else of(heading(parts[0]))
        }
        Regex("(?i)^((?:young adult |juvenile )?fiction), (.+)").find(s)?.let { m -> // "Fiction, fantasy, epic"
            return Said(heading(m.groupValues[1]) + m.groupValues[2].split(", ").flatMap { heading(it, true) }, true)
        }
        if (Regex("(?i)\\((greek|roman|norse|egyptian) mythology\\)$").containsMatchIn(s)) return Said(listOf("Mythology"), null)
        val parts = s.split(" -- ")
        if (parts.size > 1) { // "Horror tales -- Authorship" is about them.
            val last = plain(parts.last())
            return when {
                last == "biography" -> Said(listOf("Biography"), false)
                last in FORMS -> Said(heading(last), true)
                parts.drop(1).all { plain(it).startsWith("translations into") } -> of(heading(parts[0]))
                else -> Said(emptyList(), null)
            }
        }
        if (Regex("(?i), (juvenile )?fiction$").containsMatchIn(s)) return Said(emptyList(), true) // "Schools, fiction"
        if (Regex("(?i), biography$").containsMatchIn(s)) return Said(listOf("Biography"), false)
        if (Regex("(?i), history$").containsMatchIn(s)) return Said(listOf("History"), false)
        return if (plain(s) in FORMS) Said(heading(s), true) else of(heading(s))
    }

    /** The entry with the most editions speaks for the book. The others are only asked when it says too little. */
    fun of(works: List<FoundWork>): List<String> {
        var found = emptyList<String>()
        val sorted = works.sortedByDescending { it.editions }
        for (n in 1..sorted.size) { found = count(sorted.take(n)); if (found.size >= 2) break }
        return found
    }

    private fun count(works: List<FoundWork>): List<String> {
        val said = works.flatMap { it.subjects }.distinctBy { it.lowercase() }.map(::meaning)
        val votes = LinkedHashMap<String, Int>()
        for (s in said) for (g in s.genres.distinct()) votes.merge(g, 1, Int::plus)
        // One book, one kind. A novel filed once under "Europe, history" isn't history.
        val fiction = said.count { it.fiction == true } >= said.count { it.fiction == false }
        votes.keys.removeAll { if (fiction) it in TRUE_STORIES else it !in TRUE_STORIES && it !in EITHER }
        val top = votes.values.maxOrNull() ?: return emptyList()
        // "Juvenile fiction" is used for teenagers too: with romance in it, or called young adult as well, that's what it is. Fairy tales are for children.
        // Old classics have a few school editions, so it takes more than a stray subject.
        val young = votes.remove("Children's") ?: 0
        val teen = votes.remove("Young Adult") ?: 0
        if (teen > 0 || young >= 2 && young * 2 >= top) votes[if (teen > 0 || "Romance" in votes && "Mythology" !in votes) "Young Adult" else "Children's"] = young + teen
        if (top == 1 && votes.size > 2 && said.size > 10) return emptyList() // A long list where everyone says something else: nobody knows.
        return votes.entries.filter { top < 3 || it.value > 1 }.sortedByDescending { it.value }.take(3).map { it.key }
    }
}
