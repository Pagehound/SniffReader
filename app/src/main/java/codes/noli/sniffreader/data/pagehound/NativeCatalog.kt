package codes.noli.sniffreader.data.pagehound

import androidx.room.withTransaction
import codes.noli.sniffreader.data.Covers
import codes.noli.sniffreader.data.LibraryFiles
import codes.noli.sniffreader.data.MixedLinks
import codes.noli.sniffreader.data.SyncResult
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.local.AudioMetaEntity
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.RecordingFacts
import codes.noli.sniffreader.data.local.SeriesEntity
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.domain.AnalysisMode
import codes.noli.sniffreader.domain.AudioChapter
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.Choice
import codes.noli.sniffreader.domain.PagehoundGenres
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.SeriesNames
import codes.noli.sniffreader.domain.SeriesRules
import codes.noli.sniffreader.domain.sortTitle
import codes.noli.sniffreader.domain.unbroken
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The shelf is a projection. Only the binding's mapping tells us which existing rows we own. */
class NativeCatalog(
    private val db: SniffDb,
    private val client: PagehoundClient,
    private val files: LibraryFiles,
    @Suppress("UNUSED_PARAMETER") media: NativeMedia,
    private val positions: NativePositions,
) {
    private val library = db.library()
    private val audio = db.audio()
    private val native = db.pagehound()
    private val shelves = NativeCollections(db, client)
    var store: PagehoundStore
        get() = shelves.store
        set(value) { shelves.store = value }
    var covers: Covers? = null
    var removeMap: suspend (Account, Long) -> Unit = { _, _ -> }
    var removeWaveforms: (Account, Long) -> Unit = { _, _ -> }

    /** Called inside install, before the mapping switches. No network calls in the transaction. */
    suspend fun project(account: Account, s: PagehoundSession, entries: List<PagehoundEntry>, collections: List<JsonObject>? = null) {
        val before = native.entries(s.binding).associateBy { it.item }
        reconcile(account, s, entries, before, collections)
    }

    /** After an optimistic join, split or edit, in the same transaction as the outbox write. */
    suspend fun reproject(account: Account, s: PagehoundSession) {
        reconcile(account, s, native.entries(s.binding), before = null, shelves = null)
    }

    private suspend fun reconcile(
        account: Account, s: PagehoundSession, entries: List<PagehoundEntry>,
        before: Map<String, PagehoundEntry>?, shelves: List<JsonObject>?,
    ) {
        if (account.binding != s.binding) throw PagehoundError(401)
        val key = account.key
        val editions = entries.associate { it.item to CatalogEdition(it, s.binding) }
        if (editions.size != entries.size || entries.distinctBy { it.bookId }.size != entries.size) invalidReply()
        val mixed = MixedLinks.reconcile(db, account, entries)
        val books = library.books(key).associateBy { it.bookId }
        val recordings = audio.recordings(key).associateBy { it.itemId }
        val series = library.series(key).associateBy { it.name.lowercase() }.toMutableMap()
        val newSeries = mutableListOf<SeriesEntity>()
        val oldSeries = mutableSetOf<Long>()
        val changed = mutableListOf<BookEntity>()
        val display = mutableMapOf<String, Long>()
        val dropMaps = mutableSetOf<Long>()
        val dropFiles = mutableSetOf<Long>()
        val dropArt = mutableSetOf<Long>()
        val dropWaveforms = mutableSetOf<Long>()
        val now = System.currentTimeMillis()
        val names = SeriesNames(emptyMap())
        // Grant loss removes the catalog record. The reader's own Get/Remove choice and recency survive a regrant.
        val withdrawn = native.local(s.binding, "withdrawn")?.json ?: buildJsonObject {}
        val retained = withdrawn.toMutableMap()

        for ((item, edition) in editions) {
            val e = edition.entry
            val old = books[e.bookId]
            val previous = before?.get(item)
            if (previous != null && previous.bookId != e.bookId) invalidReply()
            val previousData = previous?.json
            val mate = editions[edition.pair]?.takeIf { it.pair == item && it.audio != edition.audio }
            val target = if (edition.audio) mate?.entry?.bookId ?: mixed[item] ?: e.bookId else e.bookId
            val allowed = s.download && edition.canDownload
            display[item] = target
            val seriesId = edition.series?.let { name ->
                series.getOrPut(name.lowercase()) {
                    SeriesEntity(key, names.idOf(null, name)!!, name, sortTitle(name)).also(newSeries::add)
                }.seriesId
            }
            if (old?.seriesId != seriesId) old?.seriesId?.let(oldSeries::add)
            val replaced = old != null && old.lastModified != edition.generation
            val sameArt = !replaced && (previousData == null || previousData.str("cover") == edition.cover &&
                previousData["audienceRevision"] == edition.data["audienceRevision"])
            if (!sameArt) dropArt.add(e.bookId)
            if (edition.audio && replaced) dropWaveforms.add(e.bookId)
            val lostDownload = !allowed && old != null && (previousData?.bool("canDownload") == true ||
                old.epubFile != null || old.downloadState != DownloadState.ABSENT)
            if (!edition.audio && (replaced || lostDownload)) {
                dropFiles.add(e.bookId)
                dropMaps.add(e.bookId)
            }
            val saved = retained.remove(e.bookId.toString()) as? JsonObject
            val choice = saved?.let { Choice.valueOf(it.text("choice")) } ?: Choice.NONE
            val opened = saved?.long("opened")?.takeIf { it > 0 }
            val book = edition.book(key, old, seriesId, target, allowed, !replaced, sameArt, now, choice, opened)
            if (book != old) changed.add(book)

            if (edition.audio) {
                val r = recordings[e.audioId]
                val facts = edition.facts(key, r, now)
                val newFiles = r != null && (replaced || r.files != facts.files)
                val newPair = r != null && (r.bookId != target || previousData != null &&
                    previousData.long("pairRevision") != edition.data.long("pairRevision"))
                val newText = mate != null && (books[target]?.lastModified != mate.generation ||
                    before?.get(mate.entry.item)?.json?.long("pairRevision")?.let { it != mate.data.long("pairRevision") } == true)
                val lost = (!allowed || mate?.canDownload == false) && r != null &&
                    (r.audio != DownloadState.ABSENT && !allowed || r.proof != Proof.UNKNOWN)
                if (r != null && (newFiles || newPair || newText || lost)) {
                    if (r.bookId >= PAGEHOUND_IDS) dropMaps.add(r.bookId)
                    audio.setBook(key, e.audioId, target, separated = false)
                    audio.deleteTie(key, e.audioId)
                    if (r.analysisMode != AnalysisMode.AUTO && r.bookId == target) {
                        audio.putAnalysis(key, e.audioId, target, r.analysisRevision + 1, r.analysisMode)
                    }
                }
                if (r == null) audio.insert(facts.recording(target, choice))
                else {
                    if (facts != r.facts()) audio.updateFacts(facts)
                    if (!sameArt && r.coverFile != null) audio.setCover(key, e.audioId, null, 0)
                    if (!allowed || newFiles) {
                        native.removeLocal(s.binding, NativeMedia.receiptKey(e.audioId))
                        if (r.audio != DownloadState.ABSENT) audio.setAudio(key, e.audioId, DownloadState.ABSENT)
                    }
                }
            }
        }

        val missing = before.orEmpty().values.filter { it.item !in editions }
        for (entry in missing) {
            val book = books[entry.bookId]
            book?.seriesId?.let(oldSeries::add)
            val choice = recordings[entry.audioId]?.choice ?: book?.choice ?: Choice.NONE
            if (choice != Choice.NONE || book?.lastOpenedAt != null) {
                retained[entry.bookId.toString()] = buildJsonObject {
                    put("choice", choice.name)
                    book?.lastOpenedAt?.let { put("opened", it) }
                }
            }
            if (entry.kind == "epub") dropMaps.add(entry.bookId)
            else recordings[entry.audioId]?.bookId?.takeIf { it >= PAGEHOUND_IDS }?.let(dropMaps::add)
            native.removeLocal(s.binding, "watch:" + entry.item)
            if (entry.kind == "audio") native.removeLocal(s.binding, NativeMedia.receiptKey(entry.audioId))
            dropRow(key, entry.bookId, signOut = false)
        }
        if (withdrawn != JsonObject(retained)) {
            if (retained.isEmpty()) native.removeLocal(s.binding, "withdrawn")
            else native.putLocal(LocalPreferences(s.binding, "withdrawn", JsonObject(retained).toString()))
        }
        if (newSeries.isNotEmpty()) library.upsertSeries(newSeries)
        if (changed.isNotEmpty()) library.upsertBooks(changed)
        pruneSeries(key, oldSeries)
        this.shelves.project(account, s, display, shelves)
        if (before != null) {
            if (editions.values.any { it.audio }) {
                val old = audio.meta(key) ?: AudioMetaEntity(key)
                audio.upsertMeta(old.copy(lastSuccessAt = now, lastResult = SyncResult.OK.name))
            }
            // Both sides must already exist, even when the recording came first on the wire.
            for (entry in entries) positions.merge(account, s, entry)
        }
        // Defer irreversible work until all input, shelf rows and place merges have succeeded.
        for (id in dropMaps) removeMap(account, id)
        for (id in dropFiles) files.deleteEpub(account, id)
        for (id in dropArt) files.removeCatalogCovers(account, id)
        for (id in dropWaveforms) removeWaveforms(account, id)
        for (entry in missing) removeFiles(account, entry.bookId)
    }

    /** Grant loss retains private places for a regrant. Explicit sign-out removes retired editions too. */
    suspend fun clear(account: Account, s: PagehoundSession) = db.withTransaction {
        val key = account.key
        MixedLinks.reconcile(db, account, emptyList())
        val assigned = native.assigned(s.binding)
        val books = library.books(key).associateBy { it.bookId }
        val oldSeries = mutableSetOf<Long>()
        for ((_, id) in assigned) {
            books[id]?.seriesId?.let(oldSeries::add)
            if (id > 0) removeMap(account, id)
            dropRow(key, id, signOut = true)
            removeFiles(account, id)
        }
        shelves.clear(account, s)
        native.removeLocal(s.binding, "withdrawn")
        pruneSeries(key, oldSeries)
    }

    private fun removeFiles(account: Account, id: Long) {
        if (id > 0) files.deleteEpub(account, id) else removeWaveforms(account, id)
        files.removeCatalogCovers(account, id)
    }

    private suspend fun dropRow(key: String, id: Long, signOut: Boolean) {
        if (id < 0) {
            val item = "ph:$id"
            audio.deleteRecording(key, item)
            audio.deleteTie(key, item)
            if (signOut) audio.deleteState(key, item)
        }
        if (signOut) {
            library.deleteState(key, id)
            for (row in audio.collectionsOf(key, id)) library.dropCollectionBook(row.collectionId, id)
        }
        library.dropBookLookup(key, id)
        library.deleteBook(key, id)
    }

    /** Folder series and older catalog rows can share the same name. Never sweep the whole library. */
    private fun pruneSeries(key: String, ids: Set<Long>) {
        for (id in ids) if (id < 0) db.openHelper.writableDatabase.execSQL(
            """DELETE FROM series WHERE accountKey = ? AND seriesId = ?
               AND NOT EXISTS (SELECT 1 FROM books WHERE accountKey = ? AND seriesId = ?)""",
            arrayOf<Any>(key, id, key, id),
        )
    }

    suspend fun refreshArt(account: Account, s: PagehoundSession) {
        covers?.let { refreshCovers(db, client, files, it, account, s) }
    }

    suspend fun collections(account: Account, s: PagehoundSession, rows: List<JsonObject>) {
        shelves.project(account, s, shelves.display(account, s), rows)
    }

    suspend fun create(account: Account, s: PagehoundSession, name: String, bookId: Long? = null) =
        shelves.create(account, s, name, bookId)
    suspend fun rename(account: Account, s: PagehoundSession, id: Long, name: String) = shelves.rename(account, s, id, name)
    suspend fun delete(account: Account, s: PagehoundSession, id: Long) = shelves.delete(account, s, id)
    suspend fun setBook(account: Account, s: PagehoundSession, id: Long, bookId: Long, inside: Boolean) =
        shelves.setBook(account, s, id, bookId, inside)

    /** null leaves the field unchanged. An empty series removes it and its number. */
    suspend fun edit(
        store: PagehoundStore, account: Account, s: PagehoundSession, bookId: Long,
        genres: List<String>? = null, series: String? = null, number: Double? = null, audience: Long? = null,
    ): Boolean = db.catalogEdit(false) {
        val live = client.current()
        if (account.binding != s.binding || !s.metadata || !s.allows(live) || live?.metadata != true ||
            native.journal(s.binding) != null) return@catalogEdit false
        val e = native.byBook(s.binding, bookId) ?: return@catalogEdit false
        val book = library.book(account.key, bookId) ?: return@catalogEdit false
        val data = e.json
        if (s.privateLibrariesV1 && ("audienceRevision" !in data || data.integer("audienceRevision") != audience))
            return@catalogEdit false
        if (book.downloadState == DownloadState.GONE || book.uuid != e.item ||
            book.lastModified != data.str("generation") || !data.bool("canEditMetadata")) return@catalogEdit false
        if (native.pending(s.binding).any {
                it.kind == "metadata" && it.item == e.item &&
                    (it.error != null || it.body.long("base") != data.long("metadataRevision"))
            }) return@catalogEdit false
        val source = data.strings("genres")
        val updated = if (genres == null) source else PagehoundGenres.edited(source, genres)
        val fields = buildJsonObject {
            for (key in listOf("title", "author", "description")) put(key, data.str(key))
            put("genres", JsonArray(updated.distinct().map(::JsonPrimitive)))
            put("series", series ?: data.str("series"))
            put("number", if (series == null) data.str("number") else if (series.isBlank()) "" else number?.let(SeriesRules::number).orEmpty())
        }
        if (fields.all { (key, value) -> data[key] == value }) return@catalogEdit false
        store.enqueue(s.binding, e.item, "metadata", fields)
        reproject(account, s)
        true
    }
}

private class CatalogEdition(val entry: PagehoundEntry, binding: String) {
    val data = entry.json
    val audio = entry.kind == "audio"
    val generation = data.text("generation")
    val cover = data.str("cover")
    val canDownload = data.bool("canDownload")
    val pair = data.str("pair")
    val series = unbroken(data.str("series")).ifEmpty { null }
    private val number = data.str("number").toDoubleOrNull()?.takeIf { it.isFinite() && series != null }
    private val title = unbroken(data.str("title"))
    private val authors = data.str("author").trim()
    private val description = data.str("description").ifBlank { null }
    private val genres = lines("genres")
    private val added = data.long("added")

    init {
        if (!entry.active || entry.binding != binding || entry.item != data.text("id") ||
            data.text("kind") != entry.kind || entry.bookId in (-PAGEHOUND_IDS + 1) until PAGEHOUND_IDS) invalidReply()
    }

    private fun lines(name: String) = data.strings(name).map(::unbroken).filter { it.isNotEmpty() }.distinct().joinToString("\n")

    fun book(
        key: String, old: BookEntity?, seriesId: Long?, target: Long,
        download: Boolean, sameText: Boolean, sameArt: Boolean, now: Long,
        choice: Choice, opened: Long?,
    ): BookEntity {
        val b = old ?: BookEntity(key, entry.bookId, entry.item, title, sortTitle(title), authors, description, added,
            lastOpenedAt = opened, downloadState = DownloadState.ABSENT, hasText = !audio,
            choice = if (audio) Choice.NONE else choice)
        val keep = !audio && download && sameText
        val state = when {
            entry.bookId != target -> DownloadState.GONE
            audio || !download -> DownloadState.ABSENT
            b.choice == Choice.WANTED && (!keep || b.downloadState == DownloadState.ABSENT) -> DownloadState.WAITING
            !keep || b.downloadState == DownloadState.GONE -> DownloadState.ABSENT
            else -> b.downloadState
        }
        return b.copy(
            title = title, sortTitle = sortTitle(title), authors = authors, description = description,
            addedAt = added, seriesId = seriesId, seriesIndex = number, tags = genres, lastModified = generation,
            detailsAt = b.detailsAt ?: now, downloadState = state, coverFile = b.coverFile.takeIf { sameArt },
            epubFile = b.epubFile.takeIf { keep }, partialMd5 = b.partialMd5.takeIf { keep },
            fileSize = b.fileSize.takeIf { keep }, textMd5 = b.textMd5.takeIf { keep },
            lastSpineIndex = b.lastSpineIndex.takeIf { keep },
        )
    }

    fun facts(key: String, previous: RecordingEntity?, now: Long): RecordingFacts {
        val seconds = data.objects("tracks").sumOf { it.num("seconds") }
        val chapters = data.objects("chapters").map { AudioChapter(it.num("start"), it.str("title")) }
            .filter { it.start >= 0 && it.start < seconds }.sortedBy { it.start }.distinctBy { it.start }
        return RecordingFacts(
            key, entry.audioId, title, authors, lines("narrators"), description, genres, series, number,
            data.str("language").ifBlank { null }, seconds, AudioText.chapters(chapters), NativeMedia.files(entry),
            added, data.long("updated").takeIf { it != 0L } ?: added, previous?.readAt ?: now,
        )
    }
}

private fun RecordingFacts.recording(target: Long, choice: Choice) = RecordingEntity(
    accountKey, itemId, target, title, authors, narrators, description, genres, series, number,
    language, seconds, chapters, files, addedAt, updatedAt, readAt, choice = choice,
)

private fun RecordingEntity.facts() = RecordingFacts(
    accountKey, itemId, title, authors, narrators, description, genres, series, number,
    language, seconds, chapters, files, addedAt, updatedAt, readAt,
)
