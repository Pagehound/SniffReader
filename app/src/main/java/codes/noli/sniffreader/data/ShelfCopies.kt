package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.local.BookWithState
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.Recency
import codes.noli.sniffreader.domain.SeriesNames
import codes.noli.sniffreader.domain.SeriesRules
import codes.noli.sniffreader.domain.isFolderAudio
import codes.noli.sniffreader.domain.sortTitle
import kotlin.math.abs

/** A listening position on its own must never turn into a Continue reading action. */
private val LibraryBook.readingText get() = status == ReadStatus.READING &&
    (locator != null || pageProgress > 0 || audio?.heard != true)

internal fun LibraryBook.continueIn(copies: List<LibraryBook>): LibraryBook? {
    if (bookId.needsBinding && (status == ReadStatus.FINISHED || readingText)) return null
    val other = copies.filter { it.hasText && it.downloaded && it.readingText }.minWithOrNull(Recency.opened) ?: return null
    // A folder is the display parent, but either local edition can be the active reread.
    return other.takeUnless { readingText && Recency.opened.compare(this, it) <= 0 }
}

/** Only the combined shelf groups copies. Files, ratings, marks and progress always belong to individual IDs. */
data class ShelfCopies(
    val parent: Map<Long, Long> = emptyMap(),
    private val volumes: Map<Long, LibraryBook> = emptyMap(),
) {
    /** The title and series on the detail page, with this edition's own reading and listening state. */
    fun display(book: LibraryBook): LibraryBook = volumes[book.bookId] ?: book

    /**
     * An excluded companion cannot supply a series, title or a parent for a local copy.
     * Hosted ebooks with the same text stay one book while [texts] still has both.
     */
    internal fun without(ids: Set<Long>, texts: Set<Long> = emptySet()) = if (ids.isEmpty()) this else ShelfCopies(
        parent.filter { (id, lead) -> id !in ids && lead !in ids ||
            id >= PAGEHOUND_IDS && lead >= PAGEHOUND_IDS && id in texts && lead in texts },
        volumes.filterKeys { it !in ids })

    /** Follow another grouping without ever sending two books to each other. */
    internal fun joined(links: Map<Long, Long>): ShelfCopies {
        val all = parent.toMutableMap()
        fun lead(id: Long): Long = all[id]?.let(::lead) ?: id
        for ((id, other) in links) {
            val (from, to) = lead(id) to lead(other)
            if (from != to) all[from] = to
        }
        return copy(parent = all.keys.associateWith(::lead))
    }

    fun titles(books: List<LibraryBook>): List<LibraryBook> {
        if (parent.isEmpty()) return if (volumes.isEmpty()) books else books.map(::display)
        val present = books.mapTo(HashSet()) { it.bookId }
        val copies = books.filter { parent[it.bookId] in present }.groupBy { parent[it.bookId] }
        return books.mapNotNull { b ->
            if (parent[b.bookId] in present) return@mapNotNull null
            val shown = display(b)
            val others = copies[b.bookId]?.filter { it.hasText }?.ifEmpty { null } ?: return@mapNotNull shown
            val book = shown.withLocalSeries(others)
            // A finished SD/previous copy counts once. Continue opens the actual unfinished copy.
            // Never copy a locator, page percentage or recording onto another edition.
            val current = book.continueIn(others)
            if (current != null) {
                // A finished or older folder copy must not change where this reread ranks on Home.
                if (!book.bookId.needsBinding) return@mapNotNull book.copy(
                    status = ReadStatus.READING, progress = current.progress, finishedAt = null,
                    lastOpenedAt = current.lastOpenedAt, serverTimestamp = current.serverTimestamp,
                    readingCopyId = current.bookId,
                )
                // Reading and listening have independent targets. Only the newer activity leads Home.
                val voice = book.audio
                val listenedLast = voice != null && voice.heard &&
                    (voice.lastListenedAt ?: 0) > (current.lastOpenedAt ?: 0)
                return@mapNotNull book.copy(
                    status = ReadStatus.READING,
                    progress = if (listenedLast) voice.progress else current.progress,
                    lastOpenedAt = listOfNotNull(book.lastOpenedAt, current.lastOpenedAt).maxOrNull(),
                    serverTimestamp = listOfNotNull(book.serverTimestamp, current.serverTimestamp).maxOrNull(),
                    audio = voice?.copy(latest = listenedLast),
                    readingCopyId = current.bookId,
                )
            }
            if (book.status != ReadStatus.NOT_STARTED) return@mapNotNull book
            val done = others.filter { it.status == ReadStatus.FINISHED }.minWithOrNull(Recency.finished)
            if (done != null) book.copy(status = ReadStatus.FINISHED, finishedAt = done.finishedAt) else book
        }
    }
}

private data class Work(val title: String, val authors: List<String>)

private fun LibraryBook.work(): Work? {
    val by = authors.map { it.trim().lowercase() }.sorted()
    if (by.isEmpty() || by.any { it in setOf("", "unknown", "unknown author", "various", "various authors") }) return null
    return Work(shortTitle().lowercase().ifBlank { return null }, by)
}

// Only remove a retailer suffix when both the series and the exact volume corroborate it.
private fun LibraryBook.volumeSuffixes(): List<String> {
    val series = seriesName?.trim()?.takeIf(String::isNotEmpty) ?: return emptyList()
    val number = seriesIndex?.takeIf(Double::isFinite)?.let(SeriesRules::number) ?: return emptyList()
    return listOf(" ($series Series Book $number)", " ($series Book $number)")
}

private fun LibraryBook.shortTitle(): String {
    val name = title.trim()
    for (suffix in volumeSuffixes()) {
        if (name.endsWith(suffix, ignoreCase = true)) return name.dropLast(suffix.length).trim().ifEmpty { name }
    }
    return name
}

// Only the combined shelf may borrow a missing series from local ebooks. Require
// one complete, unanimous volume and leave a Pagehound-only view unchanged.
private fun LibraryBook.withLocalSeries(copies: List<LibraryBook>): LibraryBook {
    if (seriesName != null || seriesIndex != null || audio != null) return this
    val first = copies.firstOrNull() ?: return this
    if (first.seriesName.isNullOrBlank() || first.seriesId == null || first.seriesIndex?.isFinite() != true) return this
    if (copies.any { it.audio != null || !it.seriesName.equals(first.seriesName, true) || it.seriesIndex != first.seriesIndex }) return this
    val volume = copy(seriesId = first.seriesId, seriesName = first.seriesName, seriesIndex = first.seriesIndex)
    val short = volume.shortTitle()
    return if (short == title) volume else volume.copy(title = short, sortTitle = sortTitle(short))
}

private fun LibraryBook.coversVolumeOf(other: LibraryBook) =
    (other.seriesName == null || other.seriesName.equals(seriesName, true)) &&
        (other.seriesIndex == null || seriesIndex == other.seriesIndex)

// A recording can name the production in its series. Accept that specific
// suffix only for a numbered, paired work on the combined shelf.
private val fullCastSuffix = Regex("""\s+\(full[- ]cast editions?\)$""", RegexOption.IGNORE_CASE)
private val betweenInitials = Regex("""\b(\p{L}\.)\s+(?=\p{L}\.)""")
private data class Volume(val work: Work, val series: String, val number: Double)

private fun LibraryBook.volume(work: Work, fullCast: Boolean): Volume? {
    val name = seriesName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val number = seriesIndex?.takeIf(Double::isFinite) ?: return null
    val base = if (fullCast) name.substring(0, fullCastSuffix.find(name)?.range?.first ?: return null) else name
    val authors = work.authors.map { it.replace(betweenInitials, "$1") }.sorted()
    return Volume(work.copy(authors = authors), base.lowercase(), number)
}

/** Pagehound decides joins. Its recording may carry the only series metadata, even without any local copies. */
internal fun shelfCopies(
    books: List<LibraryBook>, rows: List<BookWithState>, aliases: EditionAliases = EditionAliases(),
): ShelfCopies {
    if (books.none { it.bookId.needsBinding }) return ShelfCopies()
    val byId = rows.associateBy { it.book.bookId }
    val series = SeriesNames(books.mapNotNull { b -> b.seriesId?.let { it to (b.seriesName ?: return@mapNotNull null) } }.toMap())
    val parent = mutableMapOf<Long, Long>()
    val volumes = mutableMapOf<Long, LibraryBook>()
    // The server compared these texts. One leads, preferably with narration, and is
    // the only host that a local copy of the book can match.
    val hostedTexts = books.filter { it.hasText && it.bookId >= PAGEHOUND_IDS }
    val items = hostedTexts.associateBy { byId[it.bookId]?.book?.uuid }
    val leads = mutableMapOf<Long, Long>()
    for (group in aliases.sameText) {
        val same = group.mapNotNull(items::get)
        val lead = same.minWithOrNull(compareBy<LibraryBook> { it.audio == null }.then(Recency.opened).thenBy { it.bookId }) ?: continue
        for (copy in same) if (copy !== lead) leads[copy.bookId] = lead.bookId
    }
    parent.putAll(leads)
    val texts = hostedTexts.filter { it.bookId !in leads }.associateBy { it.bookId }
    val imported = mutableMapOf<Long, MutableList<LibraryBook>>()
    fun evidence(id: Long, copies: List<LibraryBook>) = imported[id]?.let { copies + it } ?: copies
    val local = books.filter { it.hasText && it.bookId in 1 until PAGEHOUND_IDS }.filter { book ->
        val row = byId[book.bookId] ?: return@filter false
        val links = aliases.candidates(row.book) ?: return@filter true
        // An explicit import beats title matching. If stale or ambiguous leave the copy on its own.
        val link = links.singleOrNull() ?: return@filter false
        val target = byId[link.id] ?: return@filter false
        val lead = leads[link.id] ?: link.id
        if (lead in texts && target.book.uuid == link.item && target.book.lastModified == link.generation &&
            row.mayGroupWith(byId[lead] ?: target)) {
            parent[book.bookId] = lead
            // A renamed copy is still evidence about which volume this host can represent.
            imported.getOrPut(lead) { mutableListOf() }.add(book)
        }
        false
    }.groupBy { it.work() }
    // An EPUB can have the volume in its title but no series fields. Generate exact
    // alternatives from known local volumes. Never infer a series from free text.
    val variants = mutableMapOf<Work, MutableSet<Work>>()
    for ((work, copies) in local) {
        if (work == null) continue
        for (copy in copies) for (suffix in copy.volumeSuffixes()) {
            val name = work.copy(title = work.title + suffix.lowercase())
            variants.getOrPut(name) { mutableSetOf() }.add(work)
        }
    }
    val hosted = texts.values.mapNotNull { book ->
        val r = byId[book.bookId]?.recording?.recording
        val shown = if (r?.itemId?.startsWith("ph:") == true && !r.separated && !r.series.isNullOrBlank() &&
            (book.seriesName == null || book.seriesName.equals(r.series, true))) {
            book.copy(seriesId = book.seriesId ?: series.idOf(null, r.series), seriesName = book.seriesName ?: r.series,
                seriesIndex = book.seriesIndex ?: r.number)
        } else book
        val title = shown.shortTitle()
        val display = if (title == shown.title) shown else shown.copy(title = title, sortTitle = sortTitle(title))
        if (display != book) volumes[book.bookId] = display
        val exact = display.work() ?: return@mapNotNull null
        val variant = variants[exact]?.singleOrNull()?.takeIf { candidate ->
            exact !in local && display.seriesName == null && display.seriesIndex == null &&
                display.withLocalSeries(evidence(book.bookId, local.getValue(candidate))).work() == candidate
        }
        (variant ?: exact) to display
    }.groupBy({ it.first }, { it.second })

    val fullCast = hosted.flatMap { (work, hosts) ->
        hosts.mapNotNull { host ->
            val voice = byId[host.bookId]?.recording?.recording ?: return@mapNotNull null
            if (!voice.itemId.startsWith("ph:") || voice.separated || voice.proof == Proof.DIFFERENT ||
                !voice.series.equals(host.seriesName, true) ||
                voice.number != host.seriesIndex) return@mapNotNull null
            host.volume(work, fullCast = true)?.let { it to host }
        }
    }.groupBy({ it.first }, { it.second })
    for ((work, copies) in local) {
        if (work == null) continue
        val hosts = hosted[work]
        fun castMatches(book: LibraryBook) = fullCast[book.volume(work, fullCast = false)].orEmpty()
        if (hosts == null && copies.none { castMatches(it).isNotEmpty() }) {
            // The previous-library download and the SD copy can outlive a server
            // rename. Only fold one of each, with an exact named, numbered volume.
            if (copies.size != 2 || copies.any { it.audio != null || !it.downloaded }) continue
            val folder = copies.singleOrNull { byId[it.bookId]?.book?.fileSize != null } ?: continue
            val previous = copies.single { it.bookId != folder.bookId }
            val download = byId[previous.bookId]?.book ?: continue
            if (download.fileSize != null || download.textMd5 != null || download.epubFile.isNullOrBlank()) continue
            if (!folder.title.trim().equals(previous.title.trim(), true) ||
                folder.seriesName.isNullOrBlank() || folder.seriesIndex?.isFinite() != true ||
                !folder.seriesName.equals(previous.seriesName, true) || folder.seriesIndex != previous.seriesIndex) continue
            parent[previous.bookId] = folder.bookId
            continue
        }
        val candidates = if (hosts?.size == 1) {
            val host = hosts.single()
            listOf(host.withLocalSeries(evidence(host.bookId, copies)))
        } else hosts.orEmpty()
        for (book in copies) {
            val row = byId[book.bookId] ?: continue
            val host = candidates.filter { it.coversVolumeOf(book) }.ifEmpty { castMatches(book) }.singleOrNull() ?: continue
            if (!row.mayGroupWith(byId[host.bookId] ?: continue)) continue
            parent[book.bookId] = host.bookId
        }
    }
    // A retained recording without files has no server to play from. Keep it in
    // Editions with its own identity and history, never as the source of a place.
    val voices = books.filter { it.bookId.needsBinding }.mapNotNull { book ->
        val voice = byId[book.bookId]?.recording?.recording ?: return@mapNotNull null
        if (!voice.itemId.startsWith("ph:") || voice.separated || voice.proof == Proof.DIFFERENT) return@mapNotNull null
        (volumes[book.bookId] ?: book) to voice
    }.groupBy { it.second.title.trim().lowercase() }
    for (book in books) {
        if (book.hasText || book.bookId !in (-PAGEHOUND_IDS + 1) until 0L) continue
        val old = byId[book.bookId]?.recording?.recording ?: continue
        if (old.audio != DownloadState.ABSENT || old.itemId.isFolderAudio || old.itemId.startsWith("ph:")) continue
        val host = voices[old.title.trim().lowercase()]?.singleOrNull { (target, voice) ->
            target.coversVolumeOf(book) && old.sameRecording(voice) && old.sameTracks(voice)
        } ?: continue
        parent[book.bookId] = host.first.bookId
    }
    return ShelfCopies(parent, volumes)
}

private fun BookWithState.mayGroupWith(host: BookWithState): Boolean {
    val voice = host.recording?.recording
    if (voice != null && (!voice.itemId.startsWith("ph:") || voice.separated || voice.proof == Proof.DIFFERENT)) return false
    val old = recording?.recording ?: return true
    return voice != null && old.sameRecording(voice)
}

private fun RecordingEntity.sameRecording(voice: RecordingEntity) =
    !itemId.isFolderAudio && !itemId.startsWith("ph:") && !separated && proof != Proof.DIFFERENT &&
        title.trim().equals(voice.title.trim(), true) && seconds > 0 && abs(seconds - voice.seconds) < 1

private fun RecordingEntity.sameTracks(voice: RecordingEntity): Boolean {
    // The joined ebook can take precedence on the shelf. Check the recordings too.
    if (!series.isNullOrBlank() && !voice.series.isNullOrBlank() && !series.trim().equals(voice.series.trim(), true)) return false
    if (number != null && voice.number != null && number != voice.number) return false
    fun people(names: String) = names.lines().map { it.trim().lowercase() }.filter { it.isNotBlank() }.sorted()
    if (authors.isBlank() || people(authors) != people(voice.authors) || people(narrators) != people(voice.narrators)) return false
    val original = AudioText.files(files)
    val current = AudioText.files(voice.files)
    return original.isNotEmpty() && original.size == current.size && original.indices.all { i ->
        original[i].size > 0 && original[i].size == current[i].size &&
            abs(original[i].seconds - current[i].seconds) < 1
    }
}
