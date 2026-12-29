package codes.noli.sniffreader.data.pagehound

import androidx.room.withTransaction
import codes.noli.sniffreader.data.LibraryFiles
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.epub.partialMd5
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.ListeningStateEntity
import codes.noli.sniffreader.data.local.ReadingStateEntity
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.data.local.Unsent
import codes.noli.sniffreader.data.local.seriesUnsent
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.ChapterSpot
import codes.noli.sniffreader.domain.ChapterText
import codes.noli.sniffreader.domain.Choice
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.Side
import codes.noli.sniffreader.domain.Words
import codes.noli.sniffreader.domain.Xpointer
import codes.noli.sniffreader.domain.isFolderAudio
import codes.noli.sniffreader.reader.Chapters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.io.File
import java.io.InputStream
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.abs

@Serializable
enum class ImportChoice(val label: String) {
    DEVICE("Use this device"), PAGEHOUND("Use Pagehound"), LATER("Keep on device for later")
}

@Serializable
@ConsistentCopyVisibility
data class ImportRow internal constructor(
    val id: String,
    val title: String,
    val audio: Boolean,
    val detail: String,
    val device: String? = null,
    val server: String? = null,
    val conflict: Boolean = false,
    val choice: ImportChoice = ImportChoice.LATER,
    val item: String? = null,
    internal val exact: Boolean = false,
    internal val canImport: Boolean = false,
) {
    val matched get() = item != null
    val choices get() = buildList {
        if (canImport) add(ImportChoice.DEVICE)
        if (matched && server != null) add(ImportChoice.PAGEHOUND)
        add(ImportChoice.LATER)
    }
}

/** The journal carries review decisions. Payloads are rebuilt from local evidence on recovery. */
@Serializable
@ConsistentCopyVisibility
data class ImportPlan internal constructor(
    val rows: List<ImportRow>,
    val pending: Int,
    internal val owner: String,
    internal val source: String,
    internal val destination: String,
    internal val evidence: String,
) {
    @kotlinx.serialization.Transient internal var checked: Checked? = null
    val matched get() = rows.count { it.matched }
    val missing get() = rows.size - matched
    val conflicts get() = rows.count { it.conflict }
    val imports get() = rows.count { it.choice == ImportChoice.DEVICE }

    fun choose(id: String, choice: ImportChoice): ImportPlan {
        require(choice in rows.single { it.id == id }.choices)
        return copy(rows = rows.map { if (it.id == id) it.copy(choice = choice) else it })
    }

    internal fun agreesWith(review: ImportPlan): Boolean =
        rows.size == review.rows.size && rows.indices.all { i ->
            val shown = review.rows[i]
            shown.choice in rows[i].choices && rows[i].copy(choice = shown.choice) == shown
        } && copy(rows = review.rows) == review

    fun encode(): String = Json.encodeToString(serializer(), this)

    companion object {
        fun decode(data: String): ImportPlan = Json.decodeFromString(serializer(), data).also { plan ->
            require(plan.rows.all { it.choice in it.choices } && plan.rows.distinctBy { it.id }.size == plan.rows.size)
        }
    }
}

private data class LegacyEdition(
    val book: BookEntity? = null,
    val page: ReadingStateEntity? = null,
    val recording: RecordingEntity? = null,
    val listening: ListeningStateEntity? = null,
    val followed: Boolean = false,
) {
    val id = if (recording == null) "ebook:${book!!.bookId}" else "audio:${recording.itemId}"
    val title = book?.title ?: recording!!.title
    val changedPlace = page?.run { dirty || markPending } ?: listening?.run { dirty || markPending || sending != null || backdate } ?: false
    val edits = listOfNotNull(
        "Genres".takeIf { book?.genresBefore != null },
        "Series".takeIf { book?.seriesUnsent == true },
        "Separation".takeIf { recording?.separated == true },
    )
    val hasPlace = changedPlace || page?.run {
        locatorJson != null || lastServer != null || conflictServer != null || status != ReadStatus.NOT_STARTED || totalProgression != 0.0
    } == true || listening?.run {
        seconds != null || lastServer != null || conflictServer != null || status != ReadStatus.NOT_STARTED || wasFinished
    } == true
    val problem get() = when {
        page?.conflictServer != null || listening?.conflictServer != null -> "Two earlier places need review"
        followed || listening?.onlyFollowed == true || listening?.backdate == true -> "This place followed the other format"
        listening?.sending != null -> "The previous save was never confirmed"
        else -> null
    }
    val description get() = when {
        !hasPlace -> null
        page?.markPending == true && page.status == ReadStatus.NOT_STARTED -> "Reset to the beginning"
        page?.status == ReadStatus.FINISHED || listening?.status == ReadStatus.FINISHED -> "Finished"
        listening?.markPending == true && listening.status == ReadStatus.NOT_STARTED -> "Reset to the beginning"
        listening != null -> (listening.seconds ?: listening.lastServer?.seconds)?.let(::atTime) ?: "Saved listening place"
        page?.locatorJson == null && page?.lastServer != null -> "Saved KOReader place"
        else -> "Saved reading place"
    }

    fun row(detail: String, conflict: Boolean = false, device: String? = description, server: String? = null,
            item: String? = null, exact: Boolean = false, canImport: Boolean = false,
            choice: ImportChoice = ImportChoice.LATER): ImportRow {
        val local = if (edits.isEmpty()) "" else " · ${edits.joinToString(", ")} kept here"
        return ImportRow(id, title, recording != null, detail + local, device, server, conflict, choice, item, exact, canImport)
    }
}

private class LegacyShelf(val editions: List<LegacyEdition>, collectionChanges: Int) {
    val pending = collectionChanges + editions.sumOf { it.edits.size + if (it.changedPlace) 1 else 0 }
    val stamp = digest(editions.joinToString("\n") { row ->
        val file = row.book?.epubFile?.let(::File)
        digest("$row|${file?.length()}|${file?.lastModified()}")
    })
}

private class Compared(val row: ImportRow, val body: JsonObject? = null)
internal class Checked(val plan: ImportPlan, val payloads: Map<String, JsonObject>)

/** All reads before confirmation are private, local and cache-only. Neither old login participates. */
class LegacyImport(private val db: SniffDb, private val files: LibraryFiles, private val store: PagehoundStore) {
    var audioTrack: (suspend (RecordingEntity, Int) -> InputStream?)? = null
    var merge: (suspend (Account, PagehoundSession, PagehoundEntry) -> Unit)? = null

    private suspend fun shelf(account: Account): LegacyShelf {
        val key = account.key
        val library = db.library()
        val audio = db.audio()
        val rows = ArrayList<LegacyEdition>()
        // A folder recording can explain a page that only followed. It never becomes an import candidate.
        val recordings = audio.recordings(key).filter {
            !it.itemId.startsWith("ph:") && it.bookId in (-PAGEHOUND_IDS + 1) until PAGEHOUND_IDS
        }
        val ties = recordings.associate { it.itemId to audio.tie(key, it.itemId)?.tie }
        val listening = audio.states(key).associateBy { it.itemId }
        for (r in recordings) {
            if (r.itemId.isFolderAudio) continue
            val s = listening[r.itemId]
            val tie = ties[r.itemId]
            rows += LegacyEdition(recording = r, listening = s, followed = tie?.led == Side.PAGE && tie.audio == s?.localRevision)
        }
        var changes = 0
        if (account.server.isNotEmpty() && account.server != "folder") {
            val local = library.files(key).mapNotNull { it.bookId }.toSet()
            val states = library.states(key).associateBy { it.bookId }
            val paired = recordings.associateBy { it.bookId }
            for (b in library.books(key)) {
                if (!b.hasText || b.bookId !in 1 until PAGEHOUND_IDS || b.bookId in local || b.textMd5 != null || b.fileSize != null) continue
                val s = states[b.bookId]
                val tie = paired[b.bookId]?.let { ties[it.itemId] }
                rows += LegacyEdition(b, s, followed = tie?.led == Side.AUDIO && tie.page == s?.localRevision)
            }
            for (c in library.collections(key)) {
                if (c.shared || c.id !in 1 until PAGEHOUND_IDS) continue
                if (c.serverId == null || c.deleted || c.askedName != null || c.name != c.serverName) changes++
                changes += library.collectionBooks(c.id).count { it.unsent != Unsent.NONE && it.bookId in 1 until PAGEHOUND_IDS }
            }
        }
        return LegacyShelf(rows.sortedBy { it.id }, changes)
    }

    suspend fun preview(account: Account, s: PagehoundSession, catalog: PagehoundCatalog): ImportPlan {
        if (!eligible(account, s, catalog)) throw PagehoundError(409)
        val plan = compare(account, s, catalog.items).plan
        // The device can change hands while large recordings are still being verified.
        if (!store.canReadLegacy(account.key, s)) throw PagehoundError(409)
        return plan
    }

    private suspend fun eligible(account: Account, s: PagehoundSession, catalog: PagehoundCatalog) =
        !s.expired && (account.binding == null || account.binding == s.binding) &&
            store.canReadLegacy(account.key, s) &&
            (catalog.account == null || s.allows(catalog.account) && catalog.account.download == s.download)

    private suspend fun compare(account: Account, s: PagehoundSession, items: List<JsonObject>): Checked = withContext(Dispatchers.IO) {
        val shelf = db.withTransaction { shelf(account) }
        val index = Editions(items)
        if (account.binding == s.binding && s.download && shelf.editions.any { it.book != null }) {
            // A later review may now have an authorized original for a rewritten CWA copy.
            for (entry in db.pagehound().entries(s.binding)) {
                if (entry.kind != "epub") continue
                val item = entry.confirmed
                if (!item.bool("canDownload")) continue
                val book = db.library().book(account.key, entry.bookId) ?: continue
                val copy = localCopy(account, book) ?: continue
                safely { index.addOriginal(item, copy) }
            }
        }
        val results = shelf.editions.map { old ->
            currentCoroutineContext().ensureActive()
            val found = safely {
                if (old.book != null) ebook(account, old, index) else recording(old, index)
            }
            found ?: Compared(old.row(old.problem ?: "Couldn’t verify the copy · kept here", old.hasPlace))
        }
        // Two rows competing for one edition are just as ambiguous as two destination editions.
        val counts = results.mapNotNull { it.row.item }.groupingBy { it }.eachCount()
        val rows = results.mapIndexed { i, result ->
            if ((counts[result.row.item] ?: 0) > 1) shelf.editions[i].row("Two device copies match this edition", true)
            else result.row
        }
        val payloads = rows.indices.mapNotNull { i -> results[i].body?.takeIf { rows[i].canImport }?.let { rows[i].id to it } }.toMap()
        val plan = ImportPlan(rows, shelf.pending, owner(account, s), shelf.stamp, index.stamp(rows),
            digest(JsonObject(payloads).toString()))
        Checked(plan, payloads)
    }

    suspend fun validate(account: Account, s: PagehoundSession, catalog: PagehoundCatalog, plan: ImportPlan): Boolean {
        plan.checked = null
        if (!eligible(account, s, catalog) || owner(account, s) != plan.owner) return false
        val fresh = compare(account, s, catalog.items)
        if (!fresh.plan.agreesWith(plan) || !store.canReadLegacy(account.key, s)) return false
        plan.checked = fresh
        return true
    }

    /** Only initial connection restores downloads. A later visit copies just the chosen places. */
    suspend fun apply(account: Account, s: PagehoundSession, plan: ImportPlan, linkCopies: Boolean = true) = db.withTransaction {
        fun verify(ok: Boolean) {
            if (!ok) throw PagehoundError(409, "The library changed. Review the matches again.")
        }
        verify(!s.expired && owner(account, s) == plan.owner && (account.binding == null || account.binding == s.binding))
        verify(store.canReadLegacy(account.key, s))
        val dao = db.pagehound()
        val entries = dao.entries(s.binding).associateBy { it.item }
        val items = entries.values.map { it.confirmed }
        val checked = plan.checked ?: compare(account, s, items)
        verify(checked.plan.agreesWith(plan))
        val source = shelf(account)
        verify(source.stamp == plan.source && Editions(items).stamp(plan.rows) == plan.destination)
        val pending = dao.pending(s.binding).flatMap { listOfNotNull(it.item, it.other) }.toSet()
        val approved = plan.rows.filter { it.choice == ImportChoice.DEVICE }
        for (row in approved) {
            val entry = entries.getValue(requireNotNull(row.item))
            val target = entry.confirmed
            verify(entry.item !in pending && target.str("pair") !in pending &&
                target.emptyPlace() && entry.json.obj("place") == target.obj("place"))
        }
        val remaining = approved.mapTo(mutableSetOf()) { requireNotNull(it.item) }
        for ((row, old) in plan.rows.zip(source.editions)) {
            val entry = entries[row.item] ?: continue
            if (linkCopies && row.exact && s.download && old.book != null) linkCopy(account, old.book, entry)
            if (row.choice != ImportChoice.DEVICE) continue
            // The server holds automatic moves between both receipts, even if replay stops halfway.
            remaining.remove(entry.item)
            val body = checked.payloads.getValue(row.id).patch {
                put("pairRevision", entry.confirmed.long("pairRevision"))
                put("hold", entry.confirmed.str("pair") in remaining)
            }
            store.enqueue(s.binding, entry.item, "import", body, base = 0L)
            merge?.invoke(account, s, requireNotNull(dao.entry(s.binding, entry.item)))
        }
    }

    private suspend fun ebook(account: Account, old: LegacyEdition, index: Editions): Compared {
        val b = requireNotNull(old.book)
        val source = localCopy(account, b)
            ?: return Compared(old.row("Need a verified ebook · kept here", old.hasPlace))
        if (b.partialMd5 != null && b.partialMd5 != partialMd5(source)) {
            return Compared(old.row("The downloaded file changed", true))
        }
        val hash = NativeMedia.digest(source)
        val original = index.originals("epub", listOf(hash), listOf(source.length()))
        val text = if (old.hasPlace || original.isEmpty() && index.hasProfiles) safely { readEpub(source, old.page) } else null
        val matches = if (original.isNotEmpty()) original else index.rewrites(text)
        if (matches.isEmpty()) return Compared(old.row("No verified ebook match · kept here", old.hasPlace))
        val item = matches.singleOrNull() ?: return Compared(old.row("Several ebook editions match", true))
        val exact = original.isNotEmpty()
        val place = old.page?.let { text?.place(it, item.str("generation"), exact) }
        return index.compare(old, item, exact, place)
    }

    private suspend fun recording(old: LegacyEdition, index: Editions): Compared {
        val r = requireNotNull(old.recording)
        val read = audioTrack
        if (r.audio != DownloadState.READY || read == null) {
            val why = if (index.hasAudioAlias(r.itemId)) "Earlier ID found · need the complete recording" else "Need the complete recording · kept here"
            return Compared(old.row(why, old.hasPlace))
        }
        val tracks = AudioText.files(r.files)
        if (tracks.isEmpty() || tracks.any { it.size <= 0 || it.seconds <= 0 || !it.seconds.isFinite() }) {
            return Compared(old.row("Incomplete audio tracks · kept here", old.hasPlace))
        }
        val hashes = tracks.mapIndexed { i, track ->
            currentCoroutineContext().ensureActive()
            read(r, i)?.use { NativeMedia.digest(track.size, it) }
                ?: return Compared(old.row("Missing audio track · kept here", old.hasPlace))
        }
        val matches = index.originals("audio", hashes, tracks.map { it.size })
        if (matches.isEmpty()) return Compared(old.row("No verified recording match · kept here", old.hasPlace))
        val item = matches.singleOrNull() ?: return Compared(old.row("Several recordings match", true))
        val remote = item.objects("tracks")
        val compatible = tracks.indices.all { abs(tracks[it].seconds - remote[it].num("seconds")) < .001 } &&
            abs(tracks.sumOf { it.seconds } - r.seconds) < .001 && abs(remote.sumOf { it.num("seconds") } - r.seconds) < .001
        return index.compare(old, item, true, old.listening?.takeIf { compatible }?.audioPlace(item))
    }

    /** Only after explicit confirmation. Keep the original ID, reading state, and any
     * bookmarks. Pagehound may have a hard link to the same bytes under its own ID. */
    internal suspend fun removePreviousEpub(account: Account, shown: BookEntity): Boolean {
        val id = shown.bookId
        if (!account.nativeOnly || !account.legacy || account.binding == null || shown.accountKey != account.key ||
            id !in 1 until PAGEHOUND_IDS || !shown.hasText || shown.fileSize != null || shown.textMd5 != null) return false
        val epub = managedDownload(account, shown) ?: return false
        val library = db.library()
        return db.withTransaction {
            if (db.pagehound().journal(account.binding) != null || library.book(account.key, id) != shown ||
                library.files(account.key).any { it.bookId == id }) return@withTransaction false
            // A crash after unlink but before commit leaves a READY row. Only an
            // explicit retry for this exact, definitively missing path may clear it.
            val missing = Files.notExists(epub.toPath(), LinkOption.NOFOLLOW_LINKS)
            if (!missing && localCopy(account, shown) != epub) return@withTransaction false
            library.setChoice(account.key, id, Choice.REMOVED, DownloadState.ABSENT)
            check(library.leaveOut(account.key, id) == 1)
            if (!missing) Files.delete(epub.toPath())
            true
        }
    }

    private fun managedDownload(account: Account, book: BookEntity): File? {
        if (book.epubFile == null || book.downloadState != DownloadState.READY) return null
        return File(book.epubFile).takeIf { it == files.epub(account, book.bookId) }
    }

    private fun localCopy(account: Account, book: BookEntity): File? =
        managedDownload(account, book)?.takeIf { it.isFile && it.length() > 0 && !Files.isSymbolicLink(it.toPath()) }

    /** Separate paths let either download be removed independently. Never replace a file on recovery. */
    private suspend fun linkCopy(account: Account, old: BookEntity, entry: PagehoundEntry) {
        val item = entry.confirmed
        if (entry.kind != "epub" || !item.bool("canDownload")) return
        val target = db.library().book(account.key, entry.bookId) ?: return
        if (target.lastModified != item.str("generation") || target.epubFile != null || target.choice == Choice.REMOVED) return
        val linked = withContext(Dispatchers.IO) {
            safely {
                val file = localCopy(account, old) ?: return@safely null
                val track = item.objects("tracks").single()
                if (file.length() != track.long("bytes") || NativeMedia.digest(file) != track.str("sha256")) return@safely null
                val to = files.epub(account, entry.bookId)
                if (!to.exists()) Files.createLink(to.toPath(), file.toPath())
                if (Files.isSymbolicLink(to.toPath()) || !Files.isSameFile(to.toPath(), file.toPath())) return@safely null
                target.copy(epubFile = to.path, partialMd5 = partialMd5(to), lastSpineIndex = old.lastSpineIndex,
                    downloadState = DownloadState.READY, choice = old.choice)
            }
        }
        if (linked != null) db.library().upsertBooks(listOf(linked))
    }
}

private fun owner(account: Account, s: PagehoundSession) = digest(JsonArray(listOf(
    account.key, account.source, account.libraryId, account.deviceId,
    s.server, s.instance, s.generation.toString(), s.userId, s.binding, s.login, s.download.toString()
).map { JsonPrimitive(it) }).toString())

private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).toHexString()

/** One unreadable copy must leave the rest of the shelf available for review. */
private inline fun <T> safely(block: () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

private class Editions(items: List<JsonObject>) {
    private val byId = items.associateBy { it.text("id") }
    private val originals = items.groupBy { it.str("kind") to it.str("generation") }
    private val profiles = items.filter { it.str("kind") == "epub" }.mapNotNull { item -> item.profile()?.let { it to item } }
        .groupBy({ it.first }, { it.second }).toMutableMap()
    val hasProfiles get() = profiles.isNotEmpty()
    private val audioAliases = items.filter { it.str("kind") == "audio" }.flatMap { it.objects("aliases") }
        .filter { it.str("source") == "audiobookshelf" }.map { it.str("id") }.toSet()

    fun hasAudioAlias(id: String) = id in audioAliases

    init { if (byId.size != items.size) invalidReply() }

    fun originals(kind: String, hashes: List<String>, sizes: List<Long>): List<JsonObject> =
        originals[kind to NativeMedia.generation(hashes)].orEmpty().filter { item ->
            val tracks = item.objects("tracks")
            tracks.size == hashes.size && tracks.size == (item["tracks"] as? JsonArray)?.size &&
                tracks.indices.all { tracks[it].long("bytes") == sizes[it] && tracks[it].str("sha256") == hashes[it] }
        }

    suspend fun addOriginal(previous: JsonObject, file: File) {
        val target = byId[previous.str("id")] ?: return
        if (target["generation"] != previous["generation"] || "canDownload" in target && !target.bool("canDownload")) return
        if (target !in originals("epub", listOf(NativeMedia.digest(file)), listOf(file.length()))) return
        val profile = readEpub(file, null).profile
        if (profile.any { it.words > 0 } && target !in profiles[profile].orEmpty()) profiles[profile] = profiles[profile].orEmpty() + target
    }

    fun rewrites(text: EbookText?) = profiles[text?.profile].orEmpty()

    /** Includes the other format, even for an import of just one side of a pair. */
    fun stamp(rows: List<ImportRow>): String {
        val ids = rows.mapNotNull { it.item }
        val targets = ids + ids.mapNotNull { byId[it]?.str("pair")?.ifBlank { null } }
        return digest(targets.distinct().sorted().joinToString("\n") { id ->
            val item = byId[id] ?: invalidReply()
            JsonArray(listOf("id", "kind", "library", "generation", "tracks", "pair", "pairRevision", "place", "held", "migrationHeld", "migrationHold",
                "follow", "followRevision", "mapId", "textProfile").map { item[it] ?: JsonNull }).toString()
        })
    }

    fun compare(old: LegacyEdition, item: JsonObject, exact: Boolean, body: JsonObject?): Compared {
        val audio = old.recording != null
        val id = item.text("id")
        val place = item.obj("place")
        val server = if (item.emptyPlace()) null else place?.label(audio) ?: "Unknown Pagehound place"
        val device = body?.label(audio) ?: old.description
        val pair = item.str("pair")
        val mate = byId[pair]
        val issue = when {
            old.problem != null -> old.problem
            pair.isNotBlank() && mate?.str("pair") != id -> "The paired edition needs review"
            item.bool("migrationHeld") || mate?.bool("migrationHeld") == true -> "An earlier import is still waiting for this pair"
            item.objects("held").isNotEmpty() || mate?.objects("held")?.isNotEmpty() == true -> "Another listening place needs review"
            place == null || place.revision() == null -> "Couldn’t verify the Pagehound place"
            !old.hasPlace -> null
            body == null -> "Couldn’t verify the saved place · kept here"
            server != null && !samePassage(body, place, audio) -> "Different saved places · both kept"
            else -> null
        }
        val canImport = issue == null && body != null && server == null
        val choice = when {
            issue != null -> ImportChoice.LATER
            canImport -> ImportChoice.DEVICE
            server != null -> ImportChoice.PAGEHOUND
            else -> ImportChoice.LATER
        }
        val detail = issue ?: when {
            !exact -> "Verified text · original file needed for Read Along"
            canImport -> "Verified copy · bring over the saved place"
            device != null && server != null -> "Same saved place"
            else -> "Verified copy"
        }
        return Compared(old.row(detail, issue != null, device, server, id, exact, canImport, choice), body)
    }
}

private fun JsonObject.revision() = (get("revision") as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
private fun JsonObject.emptyPlace(): Boolean {
    val place = obj("place") ?: return false
    return place.revision() == 0L && place["finished"] == JsonPrimitive(false) &&
        (place["seconds"] as? JsonPrimitive)?.doubleOrNull == 0.0 && place["spine"] == JsonPrimitive(0) &&
        place["paragraph"] == JsonPrimitive(0) && place["updated"] == JsonPrimitive(0) &&
        (place["anchor"] == null || place["anchor"] == JsonNull)
}

private fun samePassage(device: JsonObject, server: JsonObject, audio: Boolean): Boolean {
    if (device.bool("finished") != server.bool("finished")) return false
    val a = device.obj("anchor") ?: return false
    val b = server.obj("anchor")
    if (audio) {
        if ((server["seconds"] as? JsonPrimitive)?.doubleOrNull != device.num("seconds")) return false
        if (b == null) return !a.bool("reset")
        if ("generation" in b && a["generation"] != b["generation"]) return false
        return a.bool("reset") == b.bool("reset") &&
            ("track" !in b || listOf("track", "sha256", "offset").all { a[it] == b[it] })
    }
    if (b == null || "version" in b && b.long("version") != Words.VERSION.toLong()) return false
    if (b.str("generation").isNotEmpty() && a.str("generation") != b.str("generation")) return false
    if (device.long("spine") != server.long("spine")) return false
    if (a.bool("reset") || b.bool("reset")) return a.bool("reset") == b.bool("reset")
    if (a["word"] == null) return b["word"] == null && a["fraction"] != null && a["fraction"] == b["fraction"]
    if (a["word"] != b["word"]) return false
    if (b.str("quote").isBlank()) return true
    val here = Words.of(a.str("quote"))
    val there = Words.of(b.str("quote").take(80))
    val common = minOf(here.size, there.size)
    return common > 0 && here.take(common) == there.take(common)
}

private fun JsonObject.label(audio: Boolean): String {
    val anchor = obj("anchor")
    return when {
        bool("finished") -> "Finished"
        anchor?.bool("reset") == true -> "Reset to the beginning"
        audio -> atTime(num("seconds"))
        else -> "Chapter ${long("spine") + 1}" + (anchor?.str("quote")?.takeIf { it.isNotBlank() }?.let { " · ${it.take(48)}" }
            ?: " · paragraph ${long("paragraph") + 1}")
    }
}

private fun atTime(seconds: Double): String {
    val n = seconds.toLong()
    return "%d:%02d:%02d".format(Locale.ROOT, n / 3600, n / 60 % 60, n % 60)
}

private fun ListeningStateEntity.audioPlace(item: JsonObject): JsonObject? {
    val baseline = lastServer.takeIf { seconds == null && !dirty && !markPending }
    val at = seconds ?: baseline?.seconds ?: return null
    val finished = status == ReadStatus.FINISHED || baseline?.finished == true
    val tracks = item.objects("tracks")
    val duration = tracks.sumOf { it.num("seconds") }
    if (!at.isFinite() || at !in 0.0..duration) return null
    var start = 0.0
    val index = tracks.indices.first { i ->
        if (at < start + tracks[i].num("seconds") || i == tracks.lastIndex) true
        else { start += tracks[i].num("seconds"); false }
    }
    return buildJsonObject {
        put("seconds", at)
        put("finished", finished)
        put("consent", false)
        putJsonObject("anchor") {
            put("generation", item.text("generation"))
            put("track", index)
            put("sha256", tracks[index].text("sha256"))
            put("offset", at - start)
            if (markPending && status == ReadStatus.NOT_STARTED && at == 0.0) put("reset", true)
        }
    }
}

/** The hash of every spine entry in reading order, including empty chapters. */
private data class ChapterHash(val words: Int, val sha256: String)
private typealias Profile = List<ChapterHash>

private fun JsonObject.profile(): Profile? {
    val profile = obj("textProfile") ?: return null
    if (profile.long("version") != Words.VERSION.toLong()) return null
    val track = objects("tracks").singleOrNull() ?: return null
    val hash = track.str("sha256")
    if (!hash.matches(Regex("[0-9a-f]{64}")) || track.long("bytes") <= 0 ||
        NativeMedia.generation(listOf(hash)) != str("generation")) return null
    val spine = profile["spine"] as? JsonArray ?: return null
    return spine.map { raw ->
        val part = raw as? JsonObject ?: return null
        val words = part.str("words").toIntOrNull()?.takeIf { it >= 0 } ?: return null
        ChapterHash(words, part.str("sha256"))
    }.takeIf { entries -> entries.any { it.words > 0 } }
}

private data class Spine(val path: String, val raw: Int)
private data class Passage(val chapter: Int, val word: Int?, val paragraph: Int, val spot: ChapterSpot)
private class EbookText(val order: List<Spine>, val profile: Profile, val passage: Passage?) {
    fun place(state: ReadingStateEntity, generation: String, exact: Boolean): JsonObject? {
        val reset = state.markPending && state.status == ReadStatus.NOT_STARTED &&
            state.locatorJson == null && state.totalProgression == 0.0
        val finished = state.status == ReadStatus.FINISHED
        val p = when {
            reset -> Passage(0, null, 0, ChapterSpot(0.0))
            passage != null -> passage
            finished && state.locatorJson == null && (state.markPending || state.lastServer == null ||
                state.lastServer.percentage == 1.0) -> Passage(order.lastIndex, null, 0, ChapterSpot(1.0))
            else -> return null
        }
        // An image-only position needs the original file. An empty text hash says nothing about its pictures.
        if (!exact && p.word == null) return null
        val part = order[p.chapter]
        val total = when {
            reset -> 0.0
            finished -> 1.0
            state.locatorJson == null -> state.lastServer?.percentage ?: return null
            else -> state.totalProgression
        }
        if (total !in 0.0..1.0) return null
        return buildJsonObject {
            put("spine", p.chapter)
            put("paragraph", p.paragraph)
            put("finished", finished)
            put("consent", false)
            putJsonObject("anchor") {
                put("generation", generation)
                put("version", Words.VERSION)
                put("fraction", p.spot.progression)
                put("total", total)
                if (reset) put("reset", true)
                p.word?.let { put("word", it) }
                p.spot.quote?.let { put("quote", it.take(80)) }
                p.spot.before?.let { put("before", it.takeLast(80)) }
                if (exact && !reset) {
                    put("rawSpine", part.raw)
                    putJsonObject("locator") {
                        put("href", java.net.URI(null, null, part.path, null).toASCIIString())
                        put("type", "application/xhtml+xml")
                        putJsonObject("locations") {
                            put("progression", p.spot.progression)
                            p.spot.css?.let { put("cssSelector", it) }
                        }
                        p.spot.quote?.let { quote ->
                            putJsonObject("text") {
                                put("highlight", quote.take(80))
                                p.spot.before?.let { put("before", it.takeLast(80)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Strict lookup only. Restore.target's percentage fallback is useful for opening an old book but unsafe for import. */
private suspend fun readEpub(file: File, state: ReadingStateEntity?): EbookText = ZipFile(file).use { zip ->
    var remaining = 32 * 1024 * 1024
    fun read(path: String): ByteArray {
        val e = requireNotNull(zip.getEntry(path))
        require(e.size in 1..minOf(remaining, 4 * 1024 * 1024).toLong())
        remaining -= e.size.toInt()
        val data = ByteArray(e.size.toInt())
        zip.getInputStream(e).use { stream ->
            java.io.DataInputStream(stream).readFully(data)
            require(stream.read() == -1)
        }
        return data
    }
    fun xml(path: String) = Jsoup.parse(read(path).decodeToString(throwOnInvalidSequence = true), "", Parser.xmlParser())
    val packagePath = xml("META-INF/container.xml").getElementsByTag("rootfile").first()!!.attr("full-path")
    val opf = xml(packagePath)
    val resources = opf.getElementsByTag("manifest").single().children().filter { it.tagName() == "item" }
    val manifest = resources.associateBy { it.attr("id") }
    require(resources.size == manifest.size)
    val spine = opf.getElementsByTag("spine").single().children().filter { it.tagName() == "itemref" }
    val base = packagePath.substringBeforeLast('/', "")
    val order = spine.mapIndexedNotNull { raw, ref ->
        val resource = manifest.getValue(ref.attr("idref"))
        if (ref.attr("linear") == "no") return@mapIndexedNotNull null
        require(resource.attr("media-type") == "application/xhtml+xml")
        Spine(decodedPath(base, resource.attr("href")), raw + 1)
    }
    require(order.isNotEmpty() && order.size <= 4096 && order.distinctBy { it.path }.size == order.size)
    val locator = state?.locatorJson?.let { safely { jsonObject(it) } }
    val pointer = state?.takeIf { it.locatorJson == null && !it.dirty && !it.markPending }
        ?.lastServer?.progress?.let(Xpointer::parse)
    var passage: Passage? = null
    var start = 0
    val profile = order.mapIndexed { index, part ->
        currentCoroutineContext().ensureActive()
        val html = Chapters.prepare(read(part.path)).decodeToString(throwOnInvalidSequence = true)
        val text = ChapterText.Chapter(html)
        val tokens = Words.of(text.plain)
        val local = locator?.takeIf {
            (state.spineIndex == null || state.spineIndex == part.raw) && decodedPath("", it.str("href")) == part.path
        }
        val raw = pointer?.takeIf { it.fragment == part.raw }
        if (local != null || raw != null) {
            passage = safely { resolvePassage(html, text, tokens, local, raw, start, index) }
        }
        start += tokens.size
        ChapterHash(tokens.size, digest(tokens.joinToString(" ")))
    }
    EbookText(order, profile, passage)
}

private fun decodedPath(base: String, href: String): String {
    val path = URLDecoder.decode(href.substringBefore('#').replace("+", "%2B"), "UTF-8")
    require(':' !in path && '\\' !in path && !path.startsWith('/'))
    val parts = mutableListOf<String>()
    for (piece in "$base/$path".split('/')) when (piece) {
        "", "." -> Unit
        ".." -> parts.removeAt(parts.lastIndex)
        else -> parts += piece
    }
    return parts.joinToString("/")
}

private fun resolvePassage(
    html: String, chapter: ChapterText.Chapter, tokens: List<String>, locator: JsonObject?, pointer: Xpointer?,
    start: Int, index: Int,
): Passage? {
    val spot = when {
        locator != null -> {
            val locations = locator.obj("locations") ?: return null
            val fraction = (locations["progression"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it in 0.0..1.0 } ?: return null
            val context = locator.obj("text")
            if (tokens.isEmpty() && chapter.plain.isBlank() && context?.str("highlight").isNullOrBlank()) {
                return Passage(index, null, 0, ChapterSpot(fraction))
            }
            ChapterSpot(fraction, locations.str("cssSelector").ifBlank { null },
                context?.str("highlight")?.takeIf { it.isNotBlank() } ?: return null, context.str("before"))
        }
        pointer != null -> {
            if (!pointer.hasExactTarget(html)) return null
            ChapterText.find(html, pointer) ?: return null
        }
        else -> return null
    }
    val quote = spot.quote?.takeIf { it.isNotBlank() } ?: return null
    val context = spot.before.orEmpty() + quote
    val offset = chapter.offset(spot)
    if (!chapter.plain.startsWith(context, offset - spot.before.orEmpty().length)) return null
    val actual = chapter.spot(offset)
    if (spot.css != null && actual.css != spot.css) return null
    if (pointer != null && actual.progression != spot.progression) return null
    // The same quote twice cannot be disambiguated by a rounded renderer percentage.
    if (pointer == null && chapter.plain.indexOf(context) != chapter.plain.lastIndexOf(context)) return null
    // A text offset inside a word belongs to that word, never to the next one.
    var from = offset
    while (from > 0 && chapter.plain[from - 1].isLetterOrDigit() && chapter.plain[from].isLetterOrDigit()) from--
    var word = -1
    var first = -1
    var paragraph = -1
    var last = -1
    Words.each(chapter.plain) { _, at ->
        if (first < 0) {
            if (last == -1 || (last until at).any { chapter.plain[it] == ChapterText.BREAK }) paragraph++
            last = at
            word++
            if (at >= from) first = at
        }
    }
    if (first !in from until offset + quote.length || word !in tokens.indices) return null
    return Passage(index, start + word, paragraph, chapter.spot(first))
}

/** ChapterText.find tolerates a missing text node by returning its paragraph. Reject that fallback here. */
private fun Xpointer.hasExactTarget(html: String): Boolean {
    if (path.isEmpty() || path.first().name != "body") return false
    var parent = Jsoup.parse(html, "", Parser.xmlParser()).children().single()
    for ((i, step) in path.withIndex()) {
        if (step.name == "text()") {
            if (i != path.lastIndex) return false
            val texts = parent.textNodes()
            if (texts.any { it.isBlank }) return false
            val text = texts.getOrNull(step.index - 1)?.wholeText ?: return false
            return offset < text.replace(Regex("[ \\t\\r\\n]+"), " ").length
        }
        parent = parent.children().filter { it.tagName().substringAfter(':') == step.name }.getOrNull(step.index - 1)
            ?: return false
    }
    return offset == 0 && parent.hasText()
}
