package codes.noli.sniffreader.data.pagehound

import androidx.room.withTransaction
import codes.noli.sniffreader.data.BookWords
import codes.noli.sniffreader.data.ListeningSync
import codes.noli.sniffreader.data.ProgressSync
import codes.noli.sniffreader.data.Texts
import codes.noli.sniffreader.data.WorkQueue
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.ListeningStateEntity
import codes.noli.sniffreader.data.local.ReadingStateEntity
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.data.quietly
import codes.noli.sniffreader.domain.AudioFile
import codes.noli.sniffreader.domain.AudioRules
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.BookText
import codes.noli.sniffreader.domain.ListeningState
import codes.noli.sniffreader.domain.OnePlace
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.ProgressRules
import codes.noli.sniffreader.domain.ProgressState
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.ServerListening
import codes.noli.sniffreader.domain.Words
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** The publication's reading order excludes non-linear OPF entries. An image has no word to look up. */
interface PageCoordinates {
    fun chapter(place: Place): Int?
    fun at(chapter: Int, fraction: Double): Place?
}

@ConsistentCopyVisibility
data class PositionBookmark internal constructor(
    val id: String, val bookId: Long, val itemId: String?, val label: String,
    internal val key: String, internal val binding: String?, internal val item: String,
    internal val generation: String, internal val mark: JsonObject,
) {
    val hosted get() = binding != null
}

@ConsistentCopyVisibility
data class PositionConflict internal constructor(
    val id: String, val bookId: Long, val title: String, val device: String, val server: String,
    val audio: Boolean, val binding: String, val item: String,
    internal val revision: Long, internal val generation: String, internal val candidate: JsonObject,
    internal val held: Boolean, internal val latest: String? = null,
    internal val pairRevision: Long = 0, internal val otherRevision: Long? = null,
    internal val canUseDevice: Boolean = true,
)

private fun JsonObject.number(name: String) = (get(name) as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }
private fun JsonObject.index(name: String): Int? = str(name).toIntOrNull()?.takeIf { it >= 0 }
private fun JsonObject.with(key: String, value: String) = JsonObject(this + (key to JsonPrimitive(value)))

/** Coordinates shared by progress and bookmarks. Spine and paragraph on the wire are zero based. */
internal object NativeAnchors {
    private const val CONTEXT = 80

    private fun BookText.paragraph(chapter: Int, word: Int): Int =
        (wordsOf(chapter).first until paragraphOf(word)).count { paragraphOf(it) == it }

    suspend fun page(place: Place, generation: String, words: BookWords?): JsonObject {
        val locator = jsonObject(place.locatorJson)
        val fraction = locator.obj("locations")?.number("progression") ?: 0.0
        require(fraction in 0.0..1.0 && place.totalProgression in 0.0..1.0)
        val text = locator.obj("text")
        val coordinate = (words as? PageCoordinates)?.chapter(place)
        val first = words?.word(place)?.takeIf { it in 0 until words.text.size }
        // BookWords.word falls forward to the next chapter for a picture. Never save that word.
        val chapter = coordinate ?: first?.let { words.text.chapterOf(it) } ?: place.spineIndex?.minus(1)
        require(chapter != null && chapter >= 0)
        val word = first?.takeIf { words.text.chapterOf(it) == chapter && text?.str("highlight")?.isNotBlank() == true }
        val quote = text?.str("highlight").orEmpty().take(CONTEXT)
        val before = text?.str("before").orEmpty().takeLast(CONTEXT)
        val bounded = if (text == null) locator else JsonObject(locator + ("text" to buildJsonObject {
            put("highlight", quote)
            put("before", before)
        }))
        return buildJsonObject {
            put("spine", chapter)
            put("paragraph", if (word == null) 0 else words.text.paragraph(chapter, word))
            put("anchor", buildJsonObject {
                put("generation", generation)
                put("fraction", fraction)
                put("total", place.totalProgression)
                place.spineIndex?.let { put("rawSpine", it) }
                if (bounded.toString().toByteArray().size <= 12_000) put("locator", bounded)
                if (word != null) {
                    put("word", word)
                    put("version", Words.VERSION)
                }
                if (quote.isNotBlank()) put("quote", quote)
                if (before.isNotBlank()) put("before", before)
            })
        }
    }

    /** Only a locator from this exact edition is portable as-is. Web and follow anchors need its text. */
    fun local(place: JsonObject, generation: String): Place? {
        val anchor = place.obj("anchor") ?: return null
        if (anchor.str("generation") != generation) return null
        val locator = anchor.obj("locator")?.takeIf { it.str("href").isNotBlank() } ?: return null
        val total = anchor.number("total")?.takeIf { it in 0.0..1.0 } ?: return null
        return Place(locator.toString(), anchor.index("rawSpine"), total)
    }

    suspend fun restore(place: JsonObject, generation: String, words: BookWords): Place? {
        val anchor = place.obj("anchor")
        // The compact cached map has verified global words, not chapter offsets. Resolve the
        // chapter from this exact edition outside the transaction when the reader opens.
        val chapter = if (place.bool("derived") && "spine" !in place) {
            val word = anchor?.index("word")?.takeIf { it < words.text.size } ?: return null
            words.text.chapterOf(word)
        } else place.index("spine")?.takeIf { it < words.text.chapters } ?: return null
        if (anchor != null) {
            if (anchor.str("generation").let { it.isNotEmpty() && it != generation }) return null
            if ("word" in anchor) {
                if ("version" in anchor && anchor.index("version") != Words.VERSION) return null
                val word = anchor.index("word")?.takeIf { it in words.text.wordsOf(chapter) } ?: return null
                return words.place(word)
            }
            local(place, generation)?.let { return it }
            anchor.number("fraction")?.takeIf { it in 0.0..1.0 }?.let { return (words as? PageCoordinates)?.at(chapter, it) }
        }
        // A web place may have only a paragraph. Missing paragraphs are never rounded to the next chapter.
        val paragraph = place.index("paragraph") ?: return null
        val starts = words.text.wordsOf(chapter).asSequence().filter { words.text.paragraphOf(it) == it }
        return starts.elementAtOrNull(paragraph)?.let { words.place(it) }
    }

    fun audio(seconds: Double, generation: String, tracks: List<AudioFile>): JsonObject {
        require(seconds.isFinite() && seconds >= 0 && tracks.isNotEmpty())
        val i = tracks.indexOfLast { it.start <= seconds }
        val track = tracks[i]
        val offset = seconds - track.start
        require(offset >= 0 && offset <= track.seconds + .001)
        return buildJsonObject {
            put("seconds", seconds)
            put("anchor", buildJsonObject {
                put("generation", generation)
                put("track", i)
                put("sha256", track.ino)
                put("offset", offset)
            })
        }
    }

    fun seconds(place: JsonObject, generation: String, tracks: List<AudioFile>): Double? {
        val last = tracks.lastOrNull() ?: return null
        val seconds = place.number("seconds")?.takeIf { it in 0.0..(last.start + last.seconds + .001) } ?: return null
        val anchor = place.obj("anchor") ?: return seconds
        if (anchor.str("generation").let { it.isNotEmpty() && it != generation }) return null
        if ("track" !in anchor) return seconds // Pagehound may supply only a word from a follow.
        val track = tracks.getOrNull(anchor.index("track") ?: return null) ?: return null
        val offset = anchor.number("offset")?.takeIf { it in 0.0..(track.seconds + .001) } ?: return null
        return seconds.takeIf { anchor.str("sha256") == track.ino && abs(track.start + offset - seconds) <= .001 }
    }
}

private fun PagehoundEntry.tracks(): List<AudioFile> {
    var start = 0.0
    return confirmed.objects("tracks").map {
        val file = AudioFile(it.str("sha256"), it.num("seconds"), it.long("bytes"), start)
        start += file.seconds
        file
    }
}

private fun JsonObject.reading() = obj("anchor")?.bool("reset") != true && (
    bool("finished") || long("spine") > 0 || long("paragraph") > 0 ||
        obj("anchor")?.let { "word" in it || "locator" in it || it.num("fraction") > 0 } == true
    )

private fun JsonObject.label(audio: Boolean): String {
    if (bool("finished")) return "Finished"
    if (audio) {
        val time = num("seconds").toLong()
        return String.format(Locale.ROOT, "%d:%02d:%02d", time / 3600, time / 60 % 60, time % 60)
    }
    if (!reading()) return "Beginning"
    val passage = obj("anchor")?.str("quote")?.trim()?.take(48).orEmpty()
    return "Section ${long("spine") + 1} · " + passage.ifBlank { "Paragraph ${long("paragraph") + 1}" }
}

private fun PagehoundEntry.current() = json.obj("place") ?: invalidReply()
private fun PagehoundEntry.revision() = confirmed.obj("place")?.integer("revision") ?: invalidReply()
private fun PagehoundEntry.generation() = confirmed.text("generation")
private fun PagehoundEntry.hasLocalPlace() = pendingData != null && json.obj("place") != confirmed.obj("place")

/** Apply an accepted place without creating listening history, completion events or a second direct change. */
internal fun ListeningState.accepted(place: JsonObject, seconds: Double): ListeningState {
    val status = when {
        place.bool("finished") -> ReadStatus.FINISHED
        seconds > 0 -> ReadStatus.READING
        else -> ReadStatus.NOT_STARTED
    }
    val moved = (this.seconds ?: 0.0) != seconds || this.status != status
    return copy(
        seconds = seconds.takeIf { place.long("revision") > 0 || it > 0 || status == ReadStatus.FINISHED },
        status = status, wasFinished = false,
        finishedAt = finishedAt.takeIf { !moved }, hydrated = true, dirty = false, markPending = false,
        onlyFollowed = place.bool("derived"), sending = null, backdate = false, conflict = null,
        localRevision = if (moved) localRevision + 1 else localRevision,
        lastServer = ServerListening(seconds, place.bool("finished"), place.long("revision")),
        startedAt = startedAt.takeUnless { moved },
    )
}

internal fun ProgressState.accepted(place: JsonObject, local: Place?): ProgressState {
    val status = when {
        place.bool("finished") -> ReadStatus.FINISHED
        place.reading() -> ReadStatus.READING
        else -> ReadStatus.NOT_STARTED
    }
    val total = if (status == ReadStatus.FINISHED && !place.bool("manual")) 1.0
        else local?.totalProgression ?: place.obj("anchor")?.num("total") ?: 0.0
    val moved = local?.locatorJson != locatorJson || this.status != status || total != totalProgression
    return ProgressState(
        locatorJson = local?.locatorJson, spineIndex = local?.spineIndex, totalProgression = total,
        status = status, finishedAt = finishedAt.takeIf { !moved }, hydrated = true,
        localRevision = if (moved) localRevision + 1 else localRevision,
    )
}

/** Pagehound owns the confirmed record. Room's reader and player tables are the immediately usable local view. */
class NativePositions(
    private val db: SniffDb,
    private val client: PagehoundClient,
    private val store: PagehoundStore,
    private val accounts: AccountStore,
    private val queue: WorkQueue,
) {
    init { store.onPlaceReceipt = ::acknowledged }

    @Volatile var texts: Texts? = null
    internal var maps: NativeMaps? = null
    internal var reader: ProgressSync? = null
    internal var listener: ListeningSync? = null
    private val dao get() = db.pagehound()
    private val library get() = db.library()
    private val audio get() = db.audio()

    internal suspend fun <T> transaction(body: suspend () -> T): T = db.withTransaction { body() }
    internal suspend fun send(key: String) {
        if (accounts.current()?.key == key && client.current() != null) queue.sendChanges(key)
    }

    private suspend fun entry(bookId: Long): PagehoundEntry? =
        client.current()?.let { dao.byBook(it.binding, bookId) }

    private suspend fun audioEntry(itemId: String): PagehoundEntry? {
        if (!itemId.startsWith("ph:")) return null
        val id = itemId.removePrefix("ph:").toLongOrNull() ?: return null
        return entry(id)?.takeIf { it.kind == "audio" && it.audioId == itemId }
    }

    // A catalog can arrive between the tap and Readium's report, or between audio checkpoints.
    // Keep the old base for that session. A subsequent direct action must compete with the incoming
    // revision, never silently take that revision as the base it was made against.
    private data class Base(val binding: String, val generation: String, val revision: Long)
    private val deferred = ConcurrentHashMap<Long, Base>()

    private fun PagehoundEntry.base(): Long? = deferred[bookId]?.let {
        check(it.binding == binding && it.generation == generation())
        it.revision
    }

    /** Called inside the catalog transaction, including for revision-neutral changes to held packets. */
    suspend fun merge(account: Account, s: PagehoundSession, entry: PagehoundEntry) {
        check(account.binding == s.binding && entry.binding == s.binding && entry.active)
        val live = if (entry.kind == "audio") listener?.playing == entry.audioId
            else reader?.isOpen(account, entry.bookId) == true
        if (live) {
            val previous = dao.entry(s.binding, entry.item) ?: return
            if (previous.revision() != entry.revision() || previous.generation() != entry.generation()) {
                deferred.putIfAbsent(entry.bookId, Base(s.binding, previous.generation(), previous.revision()))
                if (entry.kind == "audio") endAlong()
            }
            return
        }
        deferred.remove(entry.bookId)
        project(account, entry)
    }

    private suspend fun project(account: Account, e: PagehoundEntry, reviewed: Boolean = false) {
        val place = e.current()
        val audioState = if (e.kind == "audio") audio.state(account.key, e.audioId)?.toState() ?: ListeningState() else null
        val pageState = if (audioState == null) library.state(account.key, e.bookId)?.toState() ?: ProgressState() else null
        val dirty = audioState?.dirty == true || pageState?.dirty == true
        val pending = e.hasLocalPlace()
        val provisional = pending && place.bool("derived") && !place.bool("_progress")
        val restoring = pending && (reviewed || place.bool("restoring") || place.bool("_progress"))
        val key = "projected:" + e.item
        val previous = dao.local(e.binding, key)?.json
        val wasProvisional = previous?.containsKey("parent") == true
        val mark = buildJsonObject {
            put("revision", e.revision())
            put("generation", e.generation())
            if (provisional) put("parent", place.text("parent"))
        }
        if (provisional && previous == mark) return
        // Refused writes retain their exact local candidate, even after the optimistic overlay is
        // removed. Imports, unlike a direct change here, have no local state until we project them.
        if (!restoring && !provisional && !wasProvisional && (pending || dirty) && dao.pending(e.binding).any {
                it.kind == "place" && (it.item == e.item || it.other == e.item && it.body.str("action") in setOf("finish", "reset", "undo"))
            }) return
        if (audioState != null) {
            if (!wasProvisional && !pending && !dirty && audioState.lastServer?.at == e.revision()) return
            val seconds = NativeAnchors.seconds(place, e.generation(), e.tracks()) ?: return
            val accepted = audioState.accepted(place, seconds)
            val next = if (provisional || pending && wasProvisional) {
                val original = checkNotNull(e.confirmed.obj("place"))
                accepted.copy(dirty = !provisional,
                    lastServer = ServerListening(original.num("seconds"), original.bool("finished"), e.revision()))
            } else accepted
            // Leave no server baseline on a pending restoration. A rejection or offline
            // discard may return the same revision we had before, at a different place.
            val applied = if (restoring) next.copy(lastServer = null) else next
            if (applied != audioState) audio.saveState(ListeningStateEntity.of(account.key, e.audioId, applied))
        } else if (pageState != null) {
            // The outbox promotes a receipt before the next catalog install, including a server
            // follow. Remember which revision the local locator actually represents. This record
            // is removed with the binding. Never repurpose a v11 KOReader baseline for this.
            if (!pending && !dirty && pageState.hydrated && previous == mark) return
            // Never acquire the text cache's mutex inside Room. Resolve word-only places on open.
            val target = NativeAnchors.local(place, e.generation())
            val next = pageState.accepted(place, target).copy(dirty = pending && !provisional && wasProvisional)
            if (next != pageState) library.saveState(ReadingStateEntity.of(account.key, e.bookId, next))
        }
        if (restoring) dao.removeLocal(e.binding, key)
        else if (provisional || wasProvisional || pageState != null && !pending)
            dao.putLocal(LocalPreferences(e.binding, key, mark.toString()))
    }

    /** Resolve against verified local text before choosing an opening target. No request, even on a cold start. */
    internal suspend fun prepare(account: Account, bookId: Long): Boolean {
        val e = transaction {
            val current = entry(bookId)?.takeIf { it.binding == account.binding }?.checkedPreview(account) ?: return@transaction null
            // Receipt promotion can be the last commit before process death. Restore the projection
            // without waiting for another network opportunity.
            if (!deferred.containsKey(bookId)) project(account, current)
            current
        } ?: return false
        val place = e.current()
        val state = library.state(account.key, bookId)?.toState() ?: ProgressState()
        if (state.locatorJson != null || !place.reading() || state.markPending) return true
        if (place.bool("finished") && place.obj("anchor") == null && place.long("spine") == 0L && place.long("paragraph") == 0L) return true
        val target = nativePage(bookId, place, e.generation()) ?: return false
        return transaction {
            if (!accounts.isCurrent(account) || entry(bookId)?.current() != place) return@transaction false
            val current = library.state(account.key, bookId)?.toState() ?: ProgressState()
            if (current != state) return@transaction current.locatorJson != null
            library.saveState(ReadingStateEntity.of(account.key, bookId, current.accepted(place, target)))
            true
        }
    }

    private suspend fun nativePage(bookId: Long, place: JsonObject, generation: String): Place? =
        NativeAnchors.local(place, generation) ?: texts?.of(bookId) { NativeAnchors.restore(place, generation, it) }

    internal suspend fun paused(account: Account, itemId: String) {
        itemId.removePrefix("ph:").toLongOrNull()?.let { closed(account, it) }
    }

    internal suspend fun closed(account: Account, bookId: Long) {
        quietly("the new place could not be restored") {
            transaction {
                if (!accounts.isSameLibrary(account)) return@transaction
                val e = entry(bookId)?.takeIf { it.binding == account.binding } ?: return@transaction
                if (e.kind == "audio" && listener?.playing == e.audioId || reader?.isOpen(account, bookId) == true) return@transaction
                deferred.remove(bookId)
                project(account, e.checkedPreview(account))
            }
        }
    }

    internal class CapturedPage(val place: Place, val generation: String, val fields: JsonObject)

    internal suspend fun capture(account: Account, bookId: Long, place: Place): CapturedPage? {
        val e = entry(bookId)?.takeIf { it.binding == account.binding } ?: return null
        val generation = e.generation()
        return CapturedPage(place, generation, pageFields(bookId, place, generation))
    }

    private suspend fun pageFields(bookId: Long, place: Place, generation: String): JsonObject =
        quietly("a page's word was unavailable") { texts?.of(bookId) { NativeAnchors.page(place, generation, it) } }
            ?: NativeAnchors.page(place, generation, null)

    internal suspend fun savePage(
        account: Account, bookId: Long, before: ProgressState, state: ProgressState, action: String?,
        prepared: CapturedPage?, alongside: suspend () -> Unit,
    ) {
        val e = checkNotNull(entry(bookId))
        check(prepared == null || prepared.generation == e.generation())
        val fields = when {
            action == null -> null
            action == "reset" || state.status == ReadStatus.NOT_STARTED -> buildJsonObject {
                put("spine", 0); put("paragraph", 0)
                put("anchor", buildJsonObject { put("generation", e.generation()); put("reset", true) })
            }
            prepared != null && prepared.place.locatorJson == state.locatorJson -> prepared.fields
            action == "finish" && before.locatorJson == state.locatorJson ->
                JsonObject(e.current().filterKeys { it in setOf("anchor", "spine", "paragraph") })
            state.locatorJson != null -> NativeAnchors.page(
                Place(state.locatorJson, state.spineIndex, state.totalProgression), e.generation(), null,
            )
            else -> JsonObject(e.current().filterKeys { it in setOf("anchor", "spine", "paragraph") })
        }
        transaction {
            val latest = checkNotNull(entry(bookId))
            check(accounts.isCurrent(account) && latest.binding == account.binding && latest.binding == e.binding && latest.generation() == e.generation())
            check(library.book(account.key, bookId) != null)
            val now = library.state(account.key, bookId)?.toState() ?: ProgressState()
            check(now.localRevision == before.localRevision)
            // Opening a finished ebook isn't a turn. Only a fresh direct move supersedes
            // the revision-bound manual mark, including while that mark is still queued.
            val moved = if (action in setOf("read", "bookmark", "rewind") && latest.current().bool("manual"))
                state.copy(status = ReadStatus.READING, finishedAt = null, markPending = false) else state
            if (fields != null) {
                val kind = if (action == "read" && state.totalProgression < before.totalProgression) "rewind" else action!!
                val payload = buildJsonObject {
                    fields.forEach { (k, v) -> put(k, v) }
                    put("finished", moved.status == ReadStatus.FINISHED)
                    put("action", kind)
                }
                enqueuePlace(account, latest, payload, latest.base() ?: e.revision().takeIf { it != latest.revision() })
            }
            val saved = if (fields == null) state.copy(dirty = before.dirty) else moved
            library.saveState(ReadingStateEntity.of(account.key, bookId, saved))
            alongside()
        }
    }

    internal suspend fun saveAudio(key: String, itemId: String, state: ListeningState, unties: Boolean, action: String?) {
        transaction {
            val e = checkNotNull(audioEntry(itemId))
            val account = checkNotNull(accounts.current()?.takeIf { it.key == key && it.binding == e.binding })
            check(audio.recording(key, itemId) != null)
            val before = audio.state(key, itemId)?.toState() ?: ListeningState()
            if (action != null && state.localRevision != before.localRevision && !state.onlyFollowed) {
                val seconds = state.seconds ?: 0.0
                val fields = NativeAnchors.audio(seconds, e.generation(), e.tracks())
                val payload = buildJsonObject {
                    fields.forEach { (k, v) -> put(k, v) }
                    put("finished", state.status == ReadStatus.FINISHED)
                    put("action", if (action == "listen" && seconds < (before.seconds ?: 0.0)) "rewind" else action)
                    if (action == "listen" && allowsConsent(e)) put("consent", true)
                }
                enqueuePlace(account, e, payload, e.base())
            }
            val row = ListeningStateEntity.of(key, itemId, state)
            if (unties) audio.saveUntied(row) else audio.saveState(row)
        }
    }

    /** Both directions share a single outbox. A provisional place is a child of the direct
     * observation, never a separate write. Keep the original anchors and bases through replay. */
    private suspend fun enqueuePlace(account: Account, source: PagehoundEntry, fields: JsonObject, base: Long?) {
        val mate = source.json.str("pair").takeIf { it.isNotEmpty() }?.let { dao.entry(source.binding, it) }
        val prior = source.current()
        val preview = if (mate != null && base == null && !fields.bool("finished") &&
            fields.str("action") in setOf("read", "listen", "rewind")) {
            quietly("the other place could not follow") { preview(account, source, mate, fields) }
        } else null
        // During a replacement, the displayed cues belong to the last verified map.
        // A direct move can still sync, but must not trigger a follow on unseen cues.
        val recording = if (mate == null) null else audio.recording(account.key,
            if (source.kind == "audio") source.audioId else mate.audioId)
        val retained = recording != null && recording.proof == Proof.PROVEN &&
            (!NativeMaps.installed(recording, source.confirmed.str("mapId")) ||
                NativeMaps.needsReceipt(recording) && maps?.match(account, recording) == null)
        val payload = fields.patch {
            if (retained) put("mapId", "")
            if (mate != null && prior.bool("derived") && prior.str("parent").isNotEmpty() &&
                fields.str("action") in setOf("read", "listen", "rewind", "complete")) put("_parent", prior.str("parent"))
            if (preview != null) put("_follow", preview)
        }
        store.enqueue(source.binding, source.item, "place", payload, base)
        if (prior.bool("derived")) dao.removeLocal(source.binding, "projected:" + source.item)
        if (mate != null && preview != null) projectIdle(account, mate.item)
    }

    private suspend fun preview(
        account: Account, source: PagehoundEntry, mate: PagehoundEntry, fields: JsonObject,
    ): JsonObject? {
        val towardPage = source.kind == "audio"
        val page = if (towardPage) mate else source
        val heard = if (towardPage) source else mate
        val target = mate.current()
        if (target.bool("finished") || source.current().bool("finished") ||
            page.kind != "epub" || heard.kind != "audio" ||
            !fields.bool("consent") && !(source.json.bool("tied") && mate.json.bool("tied")) &&
                (mate.revision() != 0L || mate.hasLocalPlace())) return null
        val recording = audio.recording(account.key, heard.audioId)?.takeIf { it.bookId == page.bookId } ?: return null
        if (recording.seconds <= OnePlace.BEFORE_END || hasConflict(page.bookId)) return null
        val read = library.state(account.key, page.bookId)?.toState() ?: return null
        val played = audio.state(account.key, heard.audioId)?.toState() ?: return null
        if (!read.hydrated || !played.hydrated || read.conflict != null || played.conflict != null) return null
        val map = maps?.match(account, recording) ?: return null
        if (map.places == Places.APART || map.places == Places.ASK && !fields.bool("consent") ||
            !NativeMaps.installed(recording, page.confirmed.str("mapId"))) return null
        val word: Int
        val seconds: Double
        val destination: JsonObject
        if (towardPage) {
            seconds = fields.num("seconds")
            word = map.known.wordAt(seconds) ?: return null
            destination = buildJsonObject {
                put("finished", false)
                put("anchor", buildJsonObject {
                    put("word", word)
                    put("version", Words.VERSION)
                    put("generation", page.generation())
                })
            }
        } else {
            word = fields.obj("anchor")?.index("word") ?: return null
            seconds = map.known.secondOf(word) ?: return null
            if (map.known.wordAt(seconds) != word || recording.seconds - seconds < OnePlace.BEFORE_END) return null
            destination = NativeAnchors.audio(seconds, heard.generation(), heard.tracks()).patch { put("finished", false) }
        }
        return buildJsonObject {
            put("reading", page.revision())
            put("listening", heard.revision())
            put("word", word)
            put("seconds", seconds)
            put("requiresTie", !fields.bool("consent") && !mate.hasLocalPlace() && mate.revision() != 0L)
            put("place", destination)
            put("unchanged", if (towardPage) target.obj("anchor")?.index("word") == word else target.number("seconds") == seconds)
        }
    }

    /** Downloads can be removed while the process is away. Never resume a cached projection on
     * changed media. Removing the local overlay leaves the direct operation and its bases intact. */
    private suspend fun PagehoundEntry.checkedPreview(account: Account): PagehoundEntry {
        if (!hasLocalPlace() || !current().bool("derived") || current().bool("_progress")) return this
        val parent = dao.change(binding, current().text("parent"))
        val cue = parent?.body?.obj("_follow")
        val recording = if (kind == "audio") audio.recording(account.key, audioId) else audio.recordingOf(account.key, bookId)
        if (recording != null && cue != null && NativeMaps.installed(recording, confirmed.str("mapId"))) {
            val match = maps?.match(account, recording)
            if (match != null && match.places != Places.APART &&
                match.known.wordAt(cue.num("seconds")) == cue.index("word")) return this
        }
        val pair = listOfNotNull(this, dao.entry(binding, json.str("pair"))).associateBy { it.item }
        val direct = pair.overlay(dao.pending(binding), previews = false)
        dao.putEntries(direct)
        return direct.first { it.item == item }
    }

    private suspend fun projectIdle(account: Account, item: String) {
        val e = dao.entry(account.binding ?: return, item) ?: return
        if (deferred.containsKey(e.bookId) || listener?.playing == e.audioId || reader?.isOpen(account, e.bookId) == true) return
        project(account, e)
    }

    /** Recover the projection after an interrupted replay or a move that arrived while a view was open. */
    internal suspend fun arrange(account: Account, recording: RecordingEntity) = transaction {
        if (!accounts.isCurrent(account)) return@transaction
        val e = entry(recording.bookId) ?: return@transaction
        val a = audioEntry(recording.itemId) ?: return@transaction
        if (e.json.str("pair") != a.item || a.json.str("pair") != e.item) return@transaction
        for (row in listOf(e, a)) if (row.json.obj("place") != null) projectIdle(account, row.item)
    }

    companion object {
        // Only a fingerprint crosses the activity boundary. Include local overlays as well as
        // revisions: two successive offline turns can have the same confirmed revision.
        internal fun alongStamp(s: PagehoundSession, page: JsonObject, audio: JsonObject, proof: String?): String =
            NativeMedia.generation(listOf(pairStamp(s, page, audio, proof), page.obj("place").toString(), audio.obj("place").toString()))

        private fun pairStamp(s: PagehoundSession, page: JsonObject, audio: JsonObject, proof: String?): String {
            val keys = setOf("id", "generation", "pair", "pairRevision", "mapId", "follow", "followRevision", "canDownload")
            return NativeMedia.generation(listOf(s.binding, s.login, proof.orEmpty(),
                JsonObject(page.filterKeys { it in keys }.toSortedMap()).toString(),
                JsonObject(audio.filterKeys { it in keys }.toSortedMap()).toString()))
        }
    }

    /** Only receipts consuming these exact bases can advance an active session's permission. */
    private data class Consent(
        val book: Long, val recording: String, val proof: String?, val key: String,
        val binding: String? = null, val pair: String? = null, val ebook: String? = null, val audio: String? = null,
        val reading: Long = 0, val listening: Long = 0, val permitRetie: Boolean = false,
    )
    private val along = AtomicReference<Consent?>()

    private suspend fun session(bookId: Long, explicit: Boolean, shown: String? = null): Consent? {
        val a = accounts.current() ?: return null
        val r = audio.recordingOf(a.key, bookId)?.takeIf { it.proof == Proof.PROVEN } ?: return null
        if (hasConflict(bookId)) return null
        val local = Consent(bookId, r.itemId, r.proofOf, a.key)
        if (bookId < PAGEHOUND_IDS || !r.itemId.startsWith("ph:")) return local.takeIf { shown == null }
        val s = client.current()?.takeIf { it.binding == a.binding && it.download } ?: return null
        val page = dao.byBook(s.binding, bookId) ?: return null
        val heard = audioEntry(r.itemId) ?: return null
        val p = page.json
        val h = heard.json
        if (p.str("pair") != heard.item || h.str("pair") != page.item ||
            p.str("mapId") != h.str("mapId") ||
            p.str("follow") !in setOf("ask", "together") || p.str("follow") != h.str("follow") ||
            p.long("followRevision") != h.long("followRevision") || !p.bool("canDownload") || !h.bool("canDownload") ||
            dao.pending(s.binding).any { it.kind.resource in setOf("follow", "pair") && page.item in it.targets }) return null
        val advertised = NativeMaps.installed(r, p.str("mapId"))
        // The old pointer is scoped to the original files, account and pairing. Check those
        // again on entry. Installing the replacement changes proofOf and invalidates the grant.
        if ((!advertised || NativeMaps.needsReceipt(r)) && maps?.match(a, r) == null) return null
        if (shown != null && shown != alongStamp(s, p, h, r.proofOf)) return null
        return local.copy(binding = s.binding, pair = pairStamp(s, p, h, r.proofOf), ebook = page.item, audio = heard.item,
            reading = page.revision(), listening = heard.revision(), permitRetie = advertised && (explicit || p.str("follow") == "ask"))
    }

    suspend fun beginAlong(bookId: Long, shown: String?, explicit: Boolean): Boolean = transaction {
        endAlong()
        val accepted = session(bookId, explicit, shown) ?: return@transaction false
        if (accepted.binding != null && shown == null) return@transaction false
        along.set(accepted)
        true
    }

    fun endAlong() { along.set(null) }

    suspend fun hasConsent(bookId: Long): Boolean = transaction {
        val granted = along.get()?.takeIf { it.book == bookId } ?: return@transaction false
        granted == session(bookId, granted.permitRetie) && along.get() === granted
    }

    private suspend fun allowsConsent(e: PagehoundEntry): Boolean {
        val granted = along.get()?.takeIf { it.permitRetie && it.binding == e.binding && it.audio == e.item } ?: return false
        return hasConsent(granted.book)
    }

    /** Decide which direct action came last without comparing the server's clock to the device's. */
    internal suspend fun readFromAudio(r: RecordingEntity, fromPlayer: Boolean, live: Boolean): Boolean {
        val page = entry(r.bookId) ?: return false
        val heard = audioEntry(r.itemId) ?: return false
        val p = page.current()
        val h = heard.current()
        // A pending page turn can project a different audio position while playback continues.
        // Only the live player can override that projection before its next checkpoint.
        if (p.bool("finished") || h.bool("finished") || h.bool("derived") && !live) return false
        val explicit = fromPlayer || live
        val last = dao.pending(page.binding).lastOrNull {
            it.kind.resource == "place" && (it.item == page.item || it.item == heard.item)
        }
        if (last != null) {
            if (last.kind != "place" || last.body.str("action") !in setOf("listen", "read", "rewind", "bookmark")) return false
            val source = if (last.item == heard.item) heard else page
            val mate = if (source === heard) page else heard
            if (last.other != mate.item || last.body.long("base") != source.revision() ||
                last.body.long("otherBase") != mate.revision()) return false
            return explicit || source === heard
        }
        if (explicit || page.revision() == 0L && !p.reading()) return true
        if (p.long("updated") > 0 && h.long("updated") > 0) return h.long("updated") > p.long("updated")
        val local = dao.local(page.binding, "lastListen:" + heard.item)?.json ?: return false
        return local.long("revision") == heard.revision() && local.long("otherBase") == page.revision() &&
            local.str("other") == page.item && local.str("generation") == heard.generation() &&
            local.str("otherGeneration") == page.generation() && local.long("pairRevision") == heard.json.long("pairRevision")
    }

    private suspend fun acknowledged(op: PagehoundChange, receipt: JsonObject) {
        // A compact receipt can remove the last pending listen without supplying an updated
        // time. Remember it only for this exact pair of revisions, in the receipt transaction.
        if ("seconds" in op.body && op.body.str("action") in setOf("listen", "rewind", "bookmark")) {
            dao.putLocal(LocalPreferences(op.binding, "lastListen:" + op.item, buildJsonObject {
                put("operation", op.id)
                put("revision", receipt.long("revision"))
                put("otherBase", receipt.str("otherRevision").toLongOrNull() ?: op.body.long("otherBase"))
                put("other", op.other)
                for (key in listOf("generation", "otherGeneration", "pairRevision")) op.body[key]?.let { put(key, it) }
            }.toString()))
        }
        val granted = along.get()?.takeIf { it.binding == op.binding } ?: return
        val reading = op.item == granted.ebook
        if (reading && op.other != granted.audio || !reading && (op.item != granted.audio || op.other != granted.ebook)) return
        val body = op.body
        if (body.long("base") != (if (reading) granted.reading else granted.listening) ||
            body.long("otherBase") != (if (reading) granted.listening else granted.reading)) return
        val next = receipt.long("revision")
        val mate = receipt.str("otherRevision").toLongOrNull()
        val updated = if (reading) granted.copy(reading = next, listening = mate ?: granted.listening)
            else granted.copy(reading = mate ?: granted.reading, listening = next)
        along.compareAndSet(granted, updated)
    }

    /** Held listener packets have their own identity. The accepted place revision need not have changed. */
    suspend fun hasConflict(bookId: Long): Boolean = conflict(bookId, includeDeferred = true)

    private suspend fun conflict(bookId: Long, includeDeferred: Boolean): Boolean {
        val a = accounts.current() ?: return false
        val s = client.current() ?: return false
        val r = audio.recordingOf(a.key, bookId)
        val records = listOfNotNull(
            if (bookId >= PAGEHOUND_IDS) dao.byBook(s.binding, bookId) else null,
            r?.let { audioEntry(it.itemId) },
        )
        if (records.isEmpty()) return false
        if (records.any {
                val source = it.confirmed
                source.objects("held").isNotEmpty() || source.bool("migrationHeld") || includeDeferred && deferred.containsKey(it.bookId)
            }) return true
        return dao.pending(s.binding).any { op ->
            (op.kind == "import" || op.error != null && op.kind.resource == "place") &&
                records.any { it.item == op.item || it.item == op.other }
        }
    }

    /** The selected book is the only one that needs its progress menu. Never treat a
     * missing hosted row as a folder file, or a speculative join as a confirmed pair. */
    internal suspend fun progressOptions(book: Long): ProgressOptions? = transaction {
        val a = accounts.current() ?: return@transaction null
        val session = client.current()
        if (session?.binding != a.binding || hasConflict(book)) return@transaction null
        val b = library.book(a.key, book) ?: return@transaction null
        val r = audio.recordingOf(a.key, book)
        val text = if (b.hasText) edition(a, book, r = null) ?: return@transaction null else null
        val sound = if (r != null) edition(a, book, r) ?: return@transaction null else null
        if (text == null && sound == null || text != null && r?.separated == true) return@transaction null
        val rows = listOfNotNull(text?.entry, sound?.entry)
        val pending = rows.firstOrNull()?.let { dao.pending(it.binding) }.orEmpty()
        if (rows.isNotEmpty()) {
            if (session == null || session.expired || dao.journal(session.binding) != null ||
                pending.any { op -> op.kind.resource == "pair" && rows.any { it.item in op.targets } })
                return@transaction null
            for (row in rows) {
                val mate = rows.singleOrNull { it.item != row.item }
                if (row.confirmed.str("pair") != mate?.item.orEmpty() || row.json.str("pair") != mate?.item.orEmpty() ||
                    mate?.kind == row.kind) return@transaction null
            }
        }
        fun Edition.target(status: ReadStatus, local: Long): ProgressEdition {
            val data = entry?.confirmed
            return ProgressEdition(item, generation, status, local, entry?.revision(), data?.revision("pair") ?: 0,
                data?.supportsProgress() ?: true)
        }
        val page = text?.let {
            val state = library.state(a.key, book)
            it.target(state?.status ?: ReadStatus.NOT_STARTED, state?.localRevision ?: 0)
        }
        val heard = sound?.let {
            val state = audio.state(a.key, checkNotNull(r).itemId)
            it.target(state?.status ?: ReadStatus.NOT_STARTED, state?.localRevision ?: 0)
        }
        val listen = pending.lastOrNull { op -> op.kind.resource == "place" && rows.any { it.item in op.targets } }
            ?.takeIf { it.item == heard?.item && it.kind == "place" && it.body.str("action") in setOf("listen", "rewind") }
        val accepted = sound?.entry?.let { entry ->
            dao.local(entry.binding, "lastListen:" + entry.item)?.json?.takeIf { receipt ->
                receipt.long("revision") == heard?.revision && receipt.str("other") == text?.entry?.item.orEmpty() &&
                    (text?.entry == null || receipt.long("otherBase") == page?.revision)
            }?.str("operation")?.ifEmpty { null }
        }
        ProgressOptions(book, a.key, session?.login, r?.itemId, page, heard, listen?.id, accepted)
    }

    /** The book's player has already saved and retired its playlist. Revalidate the
     * exact post-checkpoint snapshot again under both locks before changing anything. */
    internal suspend fun changeProgress(choice: ProgressChoice): Boolean =
        quietly("the progress change wasn't saved") {
            val shown = choice.shown
            val a = accounts.current()?.takeIf { it.key == shown.key } ?: return@quietly false
            val reading = reader ?: return@quietly false
            val playing = listener ?: return@quietly false
            val saved = reading.unlessOpen(a, shown.book) {
                playing.locked(listOfNotNull(shown.recording)) {
                    transaction {
                        val current = choice.current(progressOptions(shown.book)) ?: return@transaction false
                        if (!accounts.isCurrent(a) || shown.recording != null && playing.playing == shown.recording)
                            return@transaction false
                        applyProgress(a, current)
                        true
                    }
                }
            }
            if (saved) {
                endAlong()
                if (choice.hosted) wake(a.key)
            }
            saved
        } == true

    private suspend fun applyProgress(a: Account, choice: ProgressChoice) {
        val shown = choice.shown
        val first = checkNotNull(choice.page ?: choice.audio)
        val reset = choice.action == ProgressAction.RESET
        val old = choice.hosted && shown.legacy
        if (choice.hosted) {
            val binding = checkNotNull(a.binding)
            val legacyAudio = if (old && choice.page == null)
                NativeAnchors.audio(0.0, first.generation, checkNotNull(dao.entry(binding, first.item)).tracks()) else null
            val fields = buildJsonObject {
                put("action", choice.action.wire)
                if (!old) put("both", choice.scope == ProgressScope.BOTH)
                else {
                    check(reset)
                    if (legacyAudio != null) legacyAudio.forEach { (key, value) -> put(key, value) }
                    else {
                        put("spine", 0); put("paragraph", 0)
                        put("anchor", buildJsonObject { put("generation", first.generation); put("reset", true) })
                    }
                    put("finished", false)
                }
            }
            store.enqueue(binding, first.item, if (old) "place" else "progress", fields)
        }
        if (choice.page != null) {
            val state = library.state(a.key, shown.book)?.toState() ?: ProgressState(hydrated = true)
            library.saveState(ReadingStateEntity.of(a.key, shown.book, state.mark(choice.action)))
        }
        val id = shown.recording ?: return
        if (choice.audio != null) {
            val state = audio.state(a.key, id)?.toState() ?: ListeningState(hydrated = true)
            audio.saveState(ListeningStateEntity.of(a.key, id, state.mark(choice.action)))
        }
        val tie = audio.tie(a.key, id) ?: return
        if (reset) {
            // A single reset must not discard the other edition's return location.
            audio.upsertTie(tie.copy(
                pageRevision = null, audioRevision = null,
                pageNote = tie.pageNote.takeIf { choice.page == null },
                audioNote = tie.audioNote.takeIf { choice.audio == null },
            ))
        } else {
            // A completion edit isn't a page turn. Keep the tie and any return notes.
            fun Long?.advance(from: Long?) = if (from != null && this == from) from + 1 else this
            val page = choice.page?.localRevision
            val heard = choice.audio?.localRevision
            audio.upsertTie(tie.copy(
                pageRevision = tie.pageRevision.advance(page), audioRevision = tie.audioRevision.advance(heard),
                pageWordOf = tie.pageWordOf.advance(page), audioWordOf = tie.audioWordOf.advance(heard),
            ))
        }
    }

    /** The option is bound to the two places displayed when the sheet was opened. */
    internal data class ReturnPlace(
        val book: Long, val recording: String, val audio: Boolean, val label: String,
        val item: String, val stamp: String, val snapshot: JsonObject,
    )

    internal suspend fun returnPlaces(book: Long, finishing: Boolean = false): List<ReturnPlace> = transaction {
        val s = client.current() ?: return@transaction emptyList()
        val account = accounts.current()?.takeIf { it.binding == s.binding } ?: return@transaction emptyList()
        val page = dao.byBook(s.binding, book) ?: return@transaction emptyList()
        val heard = dao.entry(s.binding, page.confirmed.str("pair")) ?: return@transaction emptyList()
        // A finished read-along can still have an open reader. Only preview the
        // deferred receipt. The tap closes the reader and restore rechecks everything.
        val preview = finishing && heard.current().bool("finished") && reader?.isOpen(account, book) == true
        if (page.kind != "epub" || heard.kind != "audio" || heard.confirmed.str("pair") != page.item ||
            audio.recording(account.key, heard.audioId)?.bookId != book ||
            conflict(book, includeDeferred = !preview)) return@transaction emptyList()
        if (dao.pending(s.binding).any { op ->
            op.kind.resource in setOf("place", "pair", "follow") && (page.item in op.targets || heard.item in op.targets)
        }) return@transaction emptyList()
        val stamp = alongStamp(s, page.confirmed, heard.confirmed, null)
        listOf(page, heard).mapNotNull { edition ->
            val note = edition.confirmed.obj("previous") ?: return@mapNotNull null
            val prior = note.obj("place") ?: return@mapNotNull null
            if (prior.str("revision").toLongOrNull()?.let { it >= 0 } != true) return@mapNotNull null
            val spoken = edition.kind == "audio"
            val label = listOfNotNull(prior.label(spoken), note.obj("otherPlace")?.label(!spoken)).joinToString(" · ")
            ReturnPlace(book, heard.audioId, spoken, label, edition.item, stamp, note)
        }
    }

    /** Use the same lock order as a reader turn. Restore the companion only when it was
     * part of this saved position. Neither side can turn into a new automatic follow. */
    internal suspend fun restore(shown: ReturnPlace): Boolean = quietly("the previous place wasn't restored") {
        val account = accounts.current() ?: return@quietly false
        val reading = reader ?: return@quietly false
        val playing = listener ?: return@quietly false
        val saved = reading.unlessOpen(account, shown.book) {
            playing.locked(shown.recording) {
                transaction {
                    if (playing.playing == shown.recording || !accounts.isCurrent(account) ||
                        shown !in returnPlaces(shown.book)) return@transaction false
                    val binding = account.binding ?: return@transaction false
                    val e = dao.entry(binding, shown.item) ?: return@transaction false
                    val mate = dao.entry(binding, e.confirmed.str("pair")) ?: return@transaction false
                    val prior = checkNotNull(shown.snapshot.obj("place"))
                    val fields = buildJsonObject {
                        put("action", "restore")
                        put("previousRevision", prior.integer("revision"))
                        for (k in listOf("seconds", "spine", "paragraph", "anchor", "finished")) prior[k]?.let { put(k, it) }
                        shown.snapshot.obj("otherPlace")?.let { put("_otherRestore", it) }
                    }
                    store.enqueue(binding, e.item, "place", fields, e.revision())
                    for (row in listOf(e, mate)) {
                        val updated = checkNotNull(dao.entry(binding, row.item))
                        if (updated.hasLocalPlace()) project(account, updated)
                    }
                    true
                }
            }
        }
        if (saved) {
            endAlong()
            wake(account.key)
        }
        saved
    } ?: false

    suspend fun conflicts(): List<PositionConflict> = transaction {
        val a = accounts.current() ?: return@transaction emptyList()
        val s = client.current() ?: return@transaction emptyList()
        val pending = dao.pending(s.binding).filter { it.kind.resource == "place" }.groupBy { it.item }
        buildList {
            for (e in dao.entries(s.binding)) {
                val data = e.confirmed
                val changes = pending[e.item].orEmpty()
                val held = data.objects("held")
                val blocked = changes.firstOrNull { it.kind == "place" && it.error != null }
                if (held.isEmpty() && blocked == null) continue
                val recording = e.kind == "audio"
                val book = if (recording) audio.recording(a.key, e.audioId)?.bookId ?: continue else e.bookId
                val title = data.str("title")
                val server = data.obj("place") ?: continue
                if (blocked != null) {
                    val latest = changes.last { it.kind == "place" }
                    val other = data.str("pair").takeIf { it.isNotBlank() }?.let { dao.entry(s.binding, it) }
                    add(PositionConflict(blocked.id, book, title, latest.body.label(recording), server.label(recording),
                        recording, s.binding, e.item, e.revision(), e.generation(), latest.body, false, latest.id,
                        data.long("pairRevision"), other?.revision(), latest.sameDestination(e, other)))
                }
                for (packet in held) {
                    val id = packet.text("id")
                    if (changes.any { it.kind == "resolve" && it.body.str("held") == id }) continue
                    add(PositionConflict(id, book, title, server.label(true), "Prologue · ${packet.label(true)}",
                        true, s.binding, e.item, e.revision(), e.generation(), packet, true, changes.lastOrNull()?.id))
                }
            }
        }
    }

    /** Compare the actual candidate and both revisions again, including after a background refresh. */
    suspend fun resolve(shown: PositionConflict, useDevice: Boolean): Boolean = quietly("the position choice wasn't saved") {
        val a = accounts.current() ?: return@quietly false
        val ok = transaction {
            val s = client.current()?.takeIf { it.binding == shown.binding } ?: return@transaction false
            if (!accounts.isSameLibrary(a) || shown !in conflicts()) return@transaction false
            val e = dao.entry(s.binding, shown.item) ?: return@transaction false
            if (listener?.playing == e.audioId || reader?.isOpen(a, e.bookId) == true) return@transaction false
            if (shown.held) {
                store.enqueue(s.binding, e.item, "resolve", buildJsonObject {
                    put("held", shown.id)
                    put("heldRevision", shown.candidate.long("revision"))
                    put("choice", if (useDevice) "keep" else "accept")
                }, shown.revision)
            } else {
                if (useDevice && shown.candidate.str("generation") != e.generation()) return@transaction false
                store.resolve(s.binding, shown.id, useDevice)
                if (useDevice && shown.candidate.str("action") == "restore") {
                    project(a, checkNotNull(dao.entry(s.binding, e.item)), reviewed = true)
                } else if (!useDevice) {
                    val refreshed = checkNotNull(dao.entry(s.binding, e.item))
                    merge(a, s, refreshed)
                    val other = refreshed.confirmed.str("pair")
                    if (other.isNotBlank()) dao.entry(s.binding, other)?.let { merge(a, s, it) }
                }
            }
            true
        }
        if (ok) { endAlong(); wake(a.key) }
        ok
    } == true

    private suspend fun wake(key: String) {
        quietly("sending the change wasn't queued") { send(key) }
    }

    /** A bookmark belongs to an edition, even if this visit reached it through a joined book. */
    private data class Edition(
        val key: String, val book: Long, val recording: RecordingEntity?,
        val entry: PagehoundEntry?, val generation: String, val available: Boolean,
    ) {
        val item = entry?.item ?: recording?.itemId ?: "ebook:$book"
        fun tracks() = entry?.tracks() ?: AudioText.files(checkNotNull(recording).files)
    }

    private suspend fun edition(a: Account, id: Long, r: RecordingEntity?): Edition? {
        if (r != null) {
            val e = if (r.itemId.startsWith("ph:")) audioEntry(r.itemId) ?: return null else null
            if (e != null && e.binding != a.binding) return null
            val generation = e?.generation() ?: NativeMedia.generation(listOf(r.files))
            return Edition(a.key, id, r, e, generation, r.audio == DownloadState.READY ||
                e != null && r.audio != DownloadState.GONE && client.current()?.expired == false)
        }
        val b = library.book(a.key, id)?.takeIf { it.hasText } ?: return null
        val e = if (id >= PAGEHOUND_IDS) entry(id) ?: return null else null
        if (e != null && e.binding != a.binding) return null
        val generation = e?.generation() ?: b.textMd5 ?: b.partialMd5 ?: b.uuid
        return Edition(a.key, id, null, e, generation, b.downloadState == DownloadState.READY)
    }

    private suspend fun edition(a: Account, book: Long, audioId: String?): Edition? {
        val r = if (audioId == null) null else audio.recording(a.key, audioId)?.takeIf { it.bookId == book } ?: return null
        return edition(a, book, r)
    }

    private suspend fun Edition.marks(): List<PositionBookmark> {
        val data = entry?.json ?: dao.local(key, item)?.json ?: return emptyList()
        return data.objects("bookmarks").map { mark ->
            val audio = recording != null
            val destination = mark.label(audio)
            val label = mark.str("label").ifBlank { destination }
            PositionBookmark(mark.text("id"), book, recording?.itemId, label, key, entry?.binding, item, generation, mark)
        }
    }

    suspend fun bookmarks(bookId: Long): List<PositionBookmark> = transaction {
        val a = accounts.current() ?: return@transaction emptyList()
        val book = edition(a, bookId, r = null)?.marks().orEmpty()
        val heard = audio.recordingOf(a.key, bookId)?.let { edition(a, bookId, it)?.marks() }.orEmpty()
        book + heard
    }

    suspend fun addPage(bookId: Long, place: Place, label: String = ""): Boolean = quietly("the bookmark wasn't saved") {
        val a = accounts.current() ?: return@quietly false
        val ed = edition(a, bookId, r = null)?.takeIf { it.available } ?: return@quietly false
        val fields = pageFields(bookId, place, ed.generation)
        edit(a, ed, "bookmark", fields.with("label", label.ifBlank { fields.label(false) }.take(96)))
    } == true

    suspend fun addAudio(itemId: String, seconds: Double, label: String = ""): Boolean = quietly("the bookmark wasn't saved") {
        val a = accounts.current() ?: return@quietly false
        val r = audio.recording(a.key, itemId) ?: return@quietly false
        val ed = edition(a, r.bookId, r) ?: return@quietly false
        val fields = NativeAnchors.audio(seconds, ed.generation, ed.tracks())
        val chapters = AudioText.chapters(r.chapters)
        val chapter = AudioRules.chapterAt(chapters, seconds)?.let { AudioRules.name(chapters, it) + " · " }.orEmpty()
        edit(a, ed, "bookmark", fields.with("label", label.ifBlank { chapter + fields.label(true) }.take(96)))
    } == true

    suspend fun remove(mark: PositionBookmark): Boolean = quietly("the bookmark wasn't removed") {
        val a = accounts.current() ?: return@quietly false
        val ed = edition(a, mark.bookId, mark.itemId) ?: return@quietly false
        edit(a, ed, "unbookmark", buildJsonObject { put("bookmark", mark.id) }, mark)
    } == true

    private suspend fun edit(
        a: Account, ed: Edition, kind: String, fields: JsonObject, removing: PositionBookmark? = null,
    ): Boolean {
        val saved = transaction {
            if (!accounts.isSameLibrary(a)) return@transaction false
            val current = edition(a, ed.book, ed.recording?.itemId) ?: return@transaction false
            if (ed.item != current.item || ed.generation != current.generation || ed.entry?.binding != current.entry?.binding) return@transaction false
            if (removing != null && removing !in current.marks()) return@transaction false
            if (ed.entry == null) store.local(a.key, ed.item, kind, fields)
            else store.enqueue(ed.entry.binding, ed.item, kind, fields)
            true
        }
        if (saved && ed.entry != null) wake(a.key)
        return saved
    }

    /** The only bookmark operation that moves a place. Playback stays paused and the caller opens its format. */
    suspend fun go(mark: PositionBookmark): Boolean = quietly("the bookmark couldn't be opened") {
        val a = accounts.current() ?: return@quietly false
        suspend fun valid(): Edition? {
            if (!accounts.isSameLibrary(a) || hasConflict(mark.bookId)) return null
            val ed = edition(a, mark.bookId, mark.itemId) ?: return null
            return ed.takeIf { it.available && mark in it.marks() }
        }
        val ed = valid() ?: return@quietly false
        val now = if (mark.itemId == null) {
            val place = nativePage(mark.bookId, mark.mark, ed.generation) ?: return@quietly false
            reader?.change(a, mark.bookId, action = "bookmark", bookmark = place, follow = { _, _ -> true },
                audio = ProgressSync.Alongside(save = { _, _ -> check(valid() != null) })) { before ->
                ProgressRules.turned(before, place)
            }
        } else {
            val seconds = NativeAnchors.seconds(mark.mark, ed.generation, ed.tracks()) ?: return@quietly false
            listener?.change(a, mark.itemId, unties = { true }, action = "bookmark",
                first = { check(listener?.playing != mark.itemId && valid() != null) }) { before ->
                // A jump, including one into the credits, is not a natural completion.
                before.copy(seconds = seconds, status = ReadStatus.READING, wasFinished = before.isDone,
                    finishedAt = null, dirty = true, onlyFollowed = false, backdate = false,
                    localRevision = before.localRevision + 1)
            }
        }
        if (now != null && mark.hosted) wake(a.key)
        now != null
    } == true
}
