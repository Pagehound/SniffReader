package codes.noli.sniffreader.domain

import java.text.Normalizer

/** What she finds. Series and authors open their pages. */
data class Found(val series: List<SeriesShelf> = emptyList(), val authors: List<AuthorShelf> = emptyList(), val books: List<LibraryBook> = emptyList()) {
    val isEmpty get() = series.isEmpty() && authors.isEmpty() && books.isEmpty()
}

/**
 * Search over the library, in memory. Every word she types has to match something about a book. A word matches from
 * its beginning, so results come while she's still typing it. A longer word may have a typo, but only if nothing in the
 * library matches it as typed: "thro" means Throne, not Threshing.
 */
class SearchIndex(books: List<LibraryBook>, private val series: List<SeriesShelf>, private val authors: List<AuthorShelf>) {
    private class Entry(val book: LibraryBook, val title: List<String>, val series: List<String>, val people: List<String>, val description: Set<String>, val number: String?)

    private val entries = books.map { b ->
        Entry(b, words(b.title), words(b.seriesName.orEmpty()), (b.authors + b.genres + b.collections + b.audio?.narrators.orEmpty()).flatMap(::words), words(b.description.orEmpty()).toSet(),
            b.seriesIndex?.let(SeriesRules::number))
    }

    fun find(query: String): Found {
        // "1.5" is one word here: a number in a series.
        val asked = query.trim().split(Regex("\\s+")).flatMap { w -> if (NUMBER.matches(w)) listOf(w) else words(w) }
        if (asked.isEmpty()) return Found()
        val typo = asked.filter { w -> entries.none { e -> (e.title + e.series + e.people).any { it.startsWith(w) } } }.toSet()
        val hits = entries.mapNotNull { e -> score(e, asked, typo)?.let { e.book to it } }
            .sortedWith(compareByDescending<Pair<LibraryBook, Int>> { it.second }.thenBy { it.first.seriesName ?: it.first.sortTitle }
                .thenBy { it.first.seriesIndex ?: Double.MAX_VALUE }.thenBy { it.first.sortTitle })
        fun named(name: String) = words(name).let { own -> asked.all { w -> own.any { match(w, it, w in typo) > 0 } } }
        return Found(series.filter { named(it.name) }, authors.filter { named(it.name) }, hits.map { it.first })
    }

    /** Null when some word matches nothing. A title counts more than a series, that more than the people, a description least. */
    private fun score(e: Entry, asked: List<String>, typo: Set<String>): Int? {
        var total = 0; var named = false; val numbers = ArrayList<String>()
        for (w in asked) {
            if (NUMBER.matches(w)) { numbers += w; continue }
            fun best(own: List<String>) = own.maxOfOrNull { match(w, it, w in typo) } ?: 0
            val best = maxOf(40 * best(e.title), 25 * best(e.series), 15 * best(e.people))
            if (best > 0) named = true
            // No typos here: "love" would find "live" in almost every blurb.
            val s = if (best > 0) best else if (w.length > 2 && e.description.any { it.startsWith(w) }) 2 else return null
            total += s
        }
        for (n in numbers) total += when {
            n in e.title -> 60
            named && n == e.number -> 80
            else -> return null
        }
        return total + if (e.title.take(asked.size) == asked) 100 else 0
    }

    companion object {
        private val NUMBER = Regex("""\d+(\.\d+)?""")

        /** Lowercase, without accents and punctuation. An apostrophe disappears: "assassins" finds "Assassin's". */
        fun words(text: String): List<String> =
            Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").replace(Regex("['\u2019\u2018`]"), "")
                .split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }

        /** 3: the same word. 2: its beginning. 1: that with a typo. 0: no. */
        fun match(typed: String, word: String, typo: Boolean): Int = when {
            typed == word -> 3
            word.startsWith(typed) -> 2
            typo && typed.length >= 4 && typos(typed, word) <= (if (typed.length >= 8) 2 else 1) -> 1
            else -> 0
        }

        /** The fewest letters wrong, missing, extra or swapped, compared with the best-fitting beginning of [word]. The first letter has to be right. */
        private fun typos(typed: String, word: String): Int {
            if (typed[0] != word[0]) return Int.MAX_VALUE
            val limit = minOf(word.length, typed.length + 2)
            var beforeLast = IntArray(limit + 1); var last = IntArray(limit + 1) { it }
            for (i in 1..typed.length) {
                val row = IntArray(limit + 1); row[0] = i
                for (j in 1..limit) {
                    row[j] = minOf(last[j] + 1, row[j - 1] + 1, last[j - 1] + if (typed[i - 1] == word[j - 1]) 0 else 1)
                    if (i > 1 && j > 1 && typed[i - 1] == word[j - 2] && typed[i - 2] == word[j - 1]) row[j] = minOf(row[j], beforeLast[j - 2] + 1)
                }
                beforeLast = last; last = row
            }
            return last.min()
        }
    }
}
