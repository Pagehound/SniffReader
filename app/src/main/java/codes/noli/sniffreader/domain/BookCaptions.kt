package codes.noli.sniffreader.domain

import org.jsoup.Jsoup
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser

// Some imported audiobook credits run the translator's role into the author's name.
// Reorder the caption only. Keep the original contributors for matching and author links.
private val translatorFirst = Regex("""^([^,;]{1,150} [-–—] (?i:translator))(?:\s*[,;]\s*|\s+)(\p{Lu}.*)$""")

internal val LibraryBook.byline: String
    get() {
        val line = authors.joinToString(", ")
        val match = translatorFirst.matchEntire(line) ?: return line
        return match.groupValues[2] + ", " + match.groupValues[1]
    }

private val htmlTag = Regex("""(?i)</?(?:p|br|div|blockquote|[biu]|em|strong|span|li|h[1-6]|ul|ol|a|hr)\b[^>]*>""")
private val heading = Regex("""(?m)^#{1,6}[ \t]+""")
private val emphasis = Regex("""(?<![\p{L}\p{N}_*])(\*{1,3}|_{1,3})(?=\S)([^*_\n]+?)(?<=\S)\1(?![_*])""")
private val link = Regex("""\[([^\]\n]+)\]\(https?://[^)\s]+\)""")
private val joinedSentences = Regex("""(\p{Ll}{2}[.!?][”’"]?)(?=[“‘"]?\p{Lu}\p{Ll})""")
private val spaces = Regex("""[ \t\u00a0]+""")
private val breaks = Regex("""\n{3,}""")

/** Display only. Clean the selected book when it opens rather than parsing the whole library. */
internal fun bookDescription(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val text = if (htmlTag.containsMatchIn(raw)) {
        val body = Jsoup.parseBodyFragment(raw).body()
        body.select("p,div,li,h1,h2,h3,h4,h5,h6,blockquote,hr").forEach { it.after(TextNode("\n\n")) }
        body.wholeText()
    } else Parser.unescapeEntities(raw, false)
    return text.replace(heading, "").replace(link, "$1").replace(emphasis, "$2")
        .replace(joinedSentences, "$1 ").lineSequence().joinToString("\n") { it.replace(spaces, " ").trim() }
        .replace(breaks, "\n\n").trim().ifBlank { null }
}
