package codes.noli.sniffreader.domain

import org.jsoup.parser.Parser

/**
 * Turns the server's tags into genres. Tags are full of things that aren't genres ("sort4", "POVs", "Not Book Four"),
 * so only this list counts, and the ones she made herself.
 */
object Genres {
    /** How a genre she made is written on the server, so it's still known after a sign-out. */
    const val OWN = "genre:"

    val KNOWN = listOf("Fantasy", "Romance", "Science Fiction", "Mystery", "Thriller", "Horror", "Paranormal", "Adventure", "Historical Fiction",
        "Classics", "Mythology", "Young Adult", "Children's", "Short Stories", "Poetry", "Humor", "Graphic Novels", "Biography", "History", "True Crime",
        "Politics", "Cooking", "Nonfiction")

    /** Other names for them. One tag can stand for two genres. */
    private val SYNONYMS: Map<String, List<String>> = mapOf(
        "Fantasy" to "epic fantasy, high fantasy, urban fantasy, dark fantasy, fantasy fiction, dragons, dragons & mythical creatures, magic, wizards, witches, fae",
        "Romance" to "love stories, contemporary romance, historical romance, romance fiction, romantic fiction, erotica",
        "Fantasy,Romance" to "fantasy romance, romantasy, romantic fantasy",
        "Paranormal,Romance" to "paranormal romance",
        "Paranormal" to "supernatural, vampires, werewolves, ghosts",
        "Science Fiction" to "sci-fi, sci fi, scifi, sf, science-fiction, dystopian, dystopia, space opera",
        "Mystery" to "mystery & detective, detective, detective and mystery stories, crime, crime fiction, cozy mystery",
        "Thriller" to "thrillers, suspense, psychological thriller",
        "Horror" to "horror fiction, horror tales",
        "Adventure" to "action & adventure, action and adventure, adventure stories, adventure fiction",
        "Historical Fiction" to "historical, historical novel",
        "Classics" to "classic, classic literature, classical literature, literary classics, ancient & classical",
        "Mythology" to "myths, myth, greek mythology, folklore & mythology, fairy tales, folk & mythology, retellings",
        "Young Adult" to "ya, young adult fiction, teen, teen fiction",
        "Children's" to "children, childrens, children's fiction, children's books, juvenile fiction, middle grade, kids",
        "Short Stories" to "short story, novellas",
        "Poetry" to "poems, epic poetry, verse",
        "Humor" to "humour, comedy, humorous, humorous fiction",
        "Graphic Novels" to "graphic novel, comics, comics & graphic novels, manga",
        "Biography" to "biographies, biography & autobiography, autobiography, memoir, memoirs, biographies & memoirs",
        "History" to "world history, military history, ancient history",
        "True Crime" to "",
        "Politics" to "political science, revolution, anarchism, anarchy, political",
        "Cooking" to "cookbooks, cookbook, food & wine, food and drink, recipes",
        "Nonfiction" to "non-fiction, non fiction, reference, self-help, self help, business, psychology, science, health",
    ).flatMap { (genres, names) -> (names.split(", ") + genres.split(",").takeIf { it.size == 1 }.orEmpty()).filter { it.isNotEmpty() }.map { it.lowercase() to genres.split(",") } }.toMap()

    internal val table: Map<String, List<String>> get() = SYNONYMS

    /** What one tag means. Nothing, for most tags. */
    fun meaning(tag: String): List<String> {
        val t = tag.trim()
        if (t.startsWith(OWN, ignoreCase = true)) return listOf(t.substring(OWN.length).trim()).filter { it.isNotEmpty() }
        return SYNONYMS[t.lowercase()].orEmpty()
    }

    /** A name she typed, in the spelling it already has. The server splits tags at commas, and takes % and _ for "anything". Empty when nothing is left. */
    fun tidy(name: String, inUse: List<String>): String {
        val t = name.replace(Regex("[,%_]"), " ").replace(Regex("\\s+"), " ").trim().let { if (it.startsWith(OWN, ignoreCase = true)) it.substring(OWN.length).trim() else it }.take(40).trim()
        return (KNOWN + inUse).firstOrNull { it.equals(t, ignoreCase = true) } ?: t
    }

    /**
     * The server's list of tags for a book, with some genres added and some taken off. Every other tag stays as it is.
     * Taking Romance off "Fantasy Romance" leaves "Fantasy". [known] are all tags on the server: one that's there already
     * keeps its spelling, or the server would rename it for every book.
     */
    fun change(tags: List<String>, add: List<String>, off: List<String>, known: List<String>): List<String> {
        fun has(list: List<String>, g: String) = list.any { it.equals(g, ignoreCase = true) }
        fun tag(g: String) = (if (g in KNOWN) g else OWN + g).let { t -> known.firstOrNull { it.equals(t, ignoreCase = true) } ?: t }
        val kept = tags.filter { t -> meaning(t).none { has(off, it) } }
        val rest = (tags - kept.toSet()).flatMap(::meaning).filter { !has(off, it) }
        val new = (rest + add).filter { !has(of(kept), it) }.map(::tag)
        return (kept + new).distinctBy { it.lowercase() }
    }

    /** Everything she can choose from: the list, and what she made herself. */
    fun choices(books: List<LibraryBook>): List<String> = (KNOWN + books.flatMap { it.genres }).distinct().sortedBy { it.lowercase() }

    fun of(tags: List<String>): List<String> = tags.flatMap(::meaning).distinctBy { it.lowercase() }

    /**
     * Every book with its genres. Her own choice stands as it is, even if she chose none. Otherwise it's the server's
     * tags, or else what was found online, and on top of that what most of the books in its series are.
     */
    fun fill(books: List<LibraryBook>): List<LibraryBook> {
        val direct = books.associate { b -> b.bookId to (b.ownGenres ?: of(b.tags).ifEmpty { b.foundGenres }) }
        val bySeries = books.filter { it.seriesId != null }.groupBy { it.seriesId }.mapValues { (_, mates) ->
            val known = mates.map { direct.getValue(it.bookId) }.filter { it.isNotEmpty() }
            known.flatten().groupingBy { it }.eachCount().filter { it.value * 2 > known.size }.entries.sortedByDescending { it.value }.map { it.key }
        }
        return books.map { b -> b.copy(genres = b.ownGenres ?: (direct.getValue(b.bookId) + bySeries[b.seriesId].orEmpty()).distinct()) }
    }
}

/** Pagehound accepts arbitrary genre names. Keep the source spelling for edits, including format tags
 * that do not belong on the shelf. Split a comma label only when all parts are known categories. */
internal object PagehoundGenres {
    private val formats = setOf("audiobook", "audiobooks", "audio book", "audio books", "children's audiobooks")
    private val categories = setOf(
        "science fiction & fantasy", "growing up & facts of life", "literature & fiction", "fiction",
        "teen & young adult", "children's books", "arts & entertainment", "biographies & memoirs",
        "health & wellness", "politics & social sciences", "religion & spirituality",
        "science & engineering", "education & learning",
    )
    private val markup = Regex("""(?i)</?(?:p|br|div|span|[ib]|em|strong)\s*/?>""")
    private val spaces = Regex("""[\s\u00a0]+""")

    private fun label(raw: String): String {
        val text = if ('&' in raw && ';' in raw) Parser.unescapeEntities(raw.replace("&amp;#", "&#").replace("&amp;nbsp;", "&nbsp;"), false) else raw
        val plain = if ('<' in text) text.replace(markup, " ") else text
        return plain.replace(spaces, " ").trim()
    }

    private fun key(label: String) = label.lowercase().replace('’', '\'')

    private fun known(term: String): Boolean {
        val k = key(label(term))
        return k in categories || k in formats || k in Genres.table
    }

    private fun parts(raw: String): List<String> {
        if (',' in raw) {
            val terms = raw.split(',').map { it.trim() }
            if (terms.all(::known)) return terms
        }
        return listOf(raw)
    }

    internal fun display(tags: List<String>): List<String> = tags.flatMap(::parts).map(::label)
        .filter { it.isNotEmpty() && key(it) !in formats }.distinct()

    internal fun canAdd(name: String) = display(listOf(name)).isNotEmpty()

    /** A tap changes only its genre. Keep unrelated imported bundles, custom names and hidden tags intact. */
    internal fun edited(source: List<String>, selected: List<String>): List<String> {
        val before = display(source).toSet()
        val removed = before - selected.toSet()
        val added = selected.filterNot { it in before }
        if (removed.isEmpty()) return source + added
        val kept = source.mapNotNull { raw ->
            val all = parts(raw)
            val remaining = all.filterNot { label(it) in removed }
            when {
                remaining.isEmpty() -> null
                remaining.size == all.size -> raw
                else -> remaining.joinToString(", ")
            }
        }
        return kept + added
    }
}
