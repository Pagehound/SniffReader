package codes.noli.sniffreader.domain

import kotlinx.serialization.Serializable
import java.security.MessageDigest

@Serializable
data class TrackTags(
    val duration: Long, val title: String = "", val author: String = "", val album: String = "",
    val disc: Int? = null, val number: Int? = null, val total: Int? = null,
)

/** Unreadable files retain their path and any available tags, but have no fingerprint. */
data class FolderTrack(val path: String, val id: String = "", val size: Long = 0, val tags: TrackTags = TrackTags(0)) {
    val name = path.substringAfterLast('/').substringBeforeLast('.')
    private val parent = path.substringBeforeLast('/', "")
    private val volume = Regex("""(?i)(?:cd|disc|disk)\s*0*(\d+)""").matchEntire(parent.substringAfterLast('/'))
    val directory = if (volume == null) parent else parent.substringBeforeLast('/', "")
    val inDiscFolder = volume != null
    val disc = tags.disc ?: volume?.groupValues?.get(1)?.toIntOrNull() ?: 1
    val mp3 = path.endsWith(".mp3", true)
    val numbered = tags.number != null || volume != null ||
        Regex("""(?i)^(?:(?:chapter|track|part|ch)[ ._-]*)?\d+\b|[ ._-]\d+$|^\d+_""").containsMatchIn(name)
}

class FolderBook(val tracks: List<FolderTrack>, rootName: String) {
    private val first = tracks.first()
    private val base = if (tracks.size > 1) first.directory.substringAfterLast('/').ifBlank { rootName } else first.name
    private val named = base.contains(" - ")
    val author = first.tags.author.ifBlank { if (named) base.substringBefore(" - ").trim() else "" }
    val title = (if (tracks.size > 1) first.tags.album else first.tags.title)
        .ifBlank { if (named) base.substringAfter(" - ").trim() else base }.ifBlank { first.tags.album }.ifBlank { "Untitled" }
    val itemId = FOLDER_AUDIO + MessageDigest.getInstance("SHA-256")
        .digest(tracks.joinToString("|") { it.id }.toByteArray()).toHexString()
    val files: List<AudioFile>
    val chapters: List<AudioChapter>
    val seconds: Double

    init {
        var start = 0.0
        files = tracks.map { t ->
            AudioFile(t.id, t.tags.duration / 1000.0, t.size, start).also { start += it.seconds }
        }
        chapters = tracks.mapIndexed { i, t -> AudioChapter(files[i].start, t.tags.title.ifBlank { t.name }) }
        seconds = start
    }
}

data class FolderBooks(val books: List<FolderBook>, val skipped: Int)

object FolderAudio {
    private val numbers = Regex("""\d+""")
    private val order = compareBy<FolderTrack>({ it.disc }, { it.tags.number ?: Int.MAX_VALUE },
        { numbers.replace(it.name.lowercase()) { m -> m.value.padStart(18, '0') } }, { it.path })

    /** Tags may count tracks per disc, or number the entire recording from 1/N to N/N. */
    private fun incomplete(group: List<FolderTrack>): Boolean {
        val discs = group.groupBy { it.disc }
        val total = group.mapNotNull { it.tags.total }.distinct().singleOrNull()
        if (discs.size > 1 && total == group.size && group.mapNotNull { it.tags.number }.sorted() == (1..total).toList()) return false
        return discs.values.any { tracks -> tracks.any { (it.tags.total ?: 0) > tracks.size } }
    }

    /** A chapter number can precede a total ("02 of 03"), or follow a volume number.
     * Compare numbers with the same prefix. A shared total never counts as a missing track. */
    private fun numbering(track: FolderTrack): List<Pair<String, Int>> {
        val name = track.name.lowercase()
        val parts = numbers.findAll(name).mapNotNull { match ->
            val n = match.value.toIntOrNull() ?: return@mapNotNull null
            name.substring(0, match.range.first).trimEnd(' ', '-', '_', '.') to n
        }.toList()
        return if (parts.isEmpty()) listOfNotNull(track.tags.number?.let { "" to it }) else parts
    }

    private fun missingChapter(group: List<FolderTrack>, broken: List<FolderTrack>, onlyBook: Boolean): Boolean {
        val album = group.first().tags
        return broken.any { failed ->
            val tags = failed.tags
            // Trust a readable album over filename guesses, including on damaged files.
            if (tags.album.isNotBlank()) return@any tags.album.equals(album.album, true) &&
                (tags.author.isBlank() || album.author.isBlank() || tags.author.equals(album.author, true))
            // A whole disc can be missing even when the surviving discs have complete 1/N tags.
            if (failed.inDiscFolder && group.any { it.inDiscFolder }) return@any true
            if (tags.disc != null && group.any { it.tags.disc != null } && group.none { it.disc == failed.disc }) return@any true
            if (group.all { it.tags.total != null }) return@any false
            if (onlyBook && group.any { it.numbered } && group.none { it.tags.total != null }) return@any true
            val nearby = group.filter { it.disc == failed.disc }.flatMap(::numbering).groupBy({ it.first }, { it.second })
            numbering(failed).any { (prefix, n) ->
                val chapters = nearby[prefix].orEmpty()
                chapters.isNotEmpty() && n !in chapters && n.toLong() in (chapters.min().toLong() - 1)..(chapters.max().toLong() + 1)
            }
        }
    }

    /** Group inside each directory before deduplicating. A disc folder belongs to the directory above it. */
    fun group(rootName: String, files: List<FolderTrack>, known: List<List<String>>): FolderBooks {
        val (tracks, failed) = files.partition { it.id.isNotEmpty() && it.size > 0 && it.tags.duration > 0 }
        var skipped = failed.size
        val bad = failed.filter { it.mp3 }.groupBy { it.directory }
        val books = mutableListOf<FolderBook>()
        val previous = known.filter { it.isNotEmpty() }.associateBy { it.sorted() }
        val multi = known.filter { it.size > 1 }
        val members = multi.flatten().toSet()
        for ((dir, all) in tracks.groupBy { it.directory }) {
            // Recognise a known book even if a rename removed all its track numbers.
            val plain = all.filter { it.mp3 && it.tags.album.isBlank() }
            val sameBook = plain.isNotEmpty() && plain.all { it.id in members } && plain.map { it.id }.sorted() in previous
            val numbers = plain.mapNotNull { it.tags.number }
            val repeatedFirst = numbers.size > 1 && numbers.all { it == 1 }
            val groups = all.groupBy { t ->
                when {
                    !t.mp3 -> "single:" + t.path
                    t.tags.album.isNotBlank() -> "album:" + t.tags.album.lowercase() + "\n" + t.tags.author.lowercase()
                    sameBook || t.inDiscFolder || dir.isNotEmpty() && t.numbered && !repeatedFirst -> "numbered"
                    else -> "single:" + t.path
                }
            }
            for ((kind, group) in groups) {
                val ids = group.map { it.id }
                val old = previous[ids.sorted()]
                // A broken loose file must not hide its neighbours. A numbered folder, on
                // the other hand, may have lost a chapter that couldn't provide any tags.
                val broken = bad[dir].orEmpty()
                val suspect = kind == "numbered" && broken.isNotEmpty() ||
                    kind.startsWith("album:") && missingChapter(group, broken, dir.isNotEmpty() && groups.size == 1)
                if (group.first().mp3 && (suspect ||
                    old == null && ids.first() in members && multi.any { it.size > ids.size && it.containsAll(ids) } ||
                    incomplete(group))) {
                    skipped += group.size
                    continue
                }
                val sorted = if (old == null) group.sortedWith(order) else old.map(group.associateBy { it.id }::getValue)
                books += FolderBook(sorted, rootName)
            }
        }
        return FolderBooks(books.distinctBy { it.itemId }, skipped)
    }
}
