package codes.noli.sniffreader.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.withTransaction
import codes.noli.sniffreader.AppContainer
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.Session
import codes.noli.sniffreader.data.DownloadResult
import codes.noli.sniffreader.data.folder.folderIds
import codes.noli.sniffreader.data.local.BookWithState
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.pagehound.*
import codes.noli.sniffreader.domain.AudioRules
import codes.noli.sniffreader.domain.Choice
import codes.noli.sniffreader.domain.Known
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.WaveformBook
import codes.noli.sniffreader.domain.isFolderAudio
import codes.noli.sniffreader.domain.oneLine
import codes.noli.sniffreader.listen.Playing
import codes.noli.sniffreader.reader.pageSecond
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val unavailable = EditionUi(
    ebookDownload = false, audioDownload = false, canListen = false, canEdit = false, canCollect = false,
    ready = false, tied = false,
)

/** Keep the reader and the library on the same Room projection. Only the host owns navigation. */
@Composable
fun rememberShelfUi(
    app: AppContainer,
    page: (Long) -> Place? = { null },
    review: () -> Unit = {},
    openBook: (Long) -> Unit = {},
): ShelfUi {
    val loading = remember(app) { ShelfUi(edition = { unavailable }, waveforms = app.waveforms, news = app.activity, resolved = false) }
    val accountSession by app.accounts.session.collectAsStateWithLifecycle(null)
    val session by app.pagehound.session.collectAsStateWithLifecycle(null)
    val account = (accountSession as? Session.SignedIn)?.account ?: return loading
    if (account.binding != session?.binding) return loading
    val currentPage by rememberUpdatedState(page)
    val currentReview by rememberUpdatedState(review)
    val currentOpen by rememberUpdatedState(openBook)
    // Drop the last value, including its callbacks, as soon as a different binding or grant appears.
    return key(app, account, session) {
        val shelf = remember {
            ShelfBridge(app, account, session, { currentPage(it) }, { currentReview() }, { currentOpen(it) }).observe()
        }
        shelf.collectAsStateWithLifecycle(loading).value
    }
}

private val empty = JsonObject(emptyMap())
private enum class Source(val label: String) { SERVER("Pagehound"), FOLDER("Folder"), LEGACY("Previous library") }

private class Edition(
    val key: String,
    val source: Source,
    val data: JsonObject,
    val confirmed: JsonObject = data,
) {
    val hosted get() = source == Source.SERVER
    val library get() = data.str("libraryName").ifBlank { null }
    val serverId get() = data.str("id")
    val unpaired get() = data.str("pair").isBlank()
    fun permits(name: String, grant: Boolean) = grant && (name !in data || data.bool(name))
}

private class Book(val row: BookWithState, val text: Edition?, val audio: Edition?) {
    val id get() = row.book.bookId
    val recording get() = row.recording?.recording
    val pair get() = text != null && audio != null
    val mixed get() = text != null && audio != null && text.hosted != audio.hosted
    val shared get() = text?.hosted == true && audio?.hosted == true
    val textHere get() = row.book.downloadState == DownloadState.READY
    val audioHere get() = recording?.audio == DownloadState.READY
    val localPair get() = text?.source == Source.FOLDER && audio?.source == Source.FOLDER
}

private class Catalog(
    entries: List<PagehoundEntry>, local: List<LocalPreferences>,
    val pending: List<PagehoundChange>, private val folders: Set<Long>,
) {
    val preferences = local.associate { it.item to it.json }
    val memberships = memberships(preferences["collections"], pending)
    private val hosted = entries.associate { e ->
        val key = if (e.kind == "audio") e.audioId else "ebook:${e.bookId}"
        val data = e.json
        key to Edition(key, Source.SERVER, data, if (e.pendingData == null) data else e.confirmed)
    }

    private fun edition(key: String, server: Boolean, folder: Boolean) =
        if (server) hosted[key] else Edition(key, if (folder) Source.FOLDER else Source.LEGACY, preferences[key] ?: empty)

    fun book(row: BookWithState): Book? {
        val b = row.book
        val recording = row.recording?.recording
        // Never reinterpret a withdrawn Pagehound edition as local, even between Room emissions.
        val text = if (b.hasText) edition("ebook:${b.bookId}", b.bookId >= PAGEHOUND_IDS, b.bookId in folders) ?: return null else null
        val audio = recording?.itemId?.let { edition(it, it.startsWith("ph:"), it.isFolderAudio) ?: return null }
        if (text == null && audio == null) return null
        if (text?.hosted == true && audio?.hosted == true &&
            (text.data.str("pair") != audio.serverId || audio.data.str("pair") != text.serverId)) return null
        return Book(row, text, audio)
    }
}

internal fun shelfRating(text: JsonObject?, audio: JsonObject?, mixed: Boolean, recording: Boolean): Int? {
    val source = when {
        text == null -> audio
        audio == null -> text
        mixed -> if (recording) audio else text
        audio.long("ratingRevision") > text.long("ratingRevision") -> audio
        else -> text
    }
    return source?.long("rating")?.takeIf { it in 1..5 }?.toInt()
}

internal fun offerRating(status: ReadStatus?, finished: Long?, shown: Long?, stars: Int?): Boolean =
    status == ReadStatus.FINISHED && finished != null && finished != shown && stars == null

internal fun bookmarkLabel(page: Place): String {
    val locator = try { jsonObject(page.locatorJson) } catch (_: IOException) { empty }
    val chapter = oneLine(locator.str("title"))
    val text = oneLine(locator.obj("text")?.str("highlight").orEmpty()).take(48)
    val progress = "${(page.totalProgression * 100).toInt().coerceIn(0, 100)}%"
    return listOf(chapter, text.ifBlank { progress }).filter { it.isNotBlank() }.joinToString("  ")
}

/** Sample the player exactly once, while handling the tap on its thread. */
internal fun audioCapture(
    playing: Playing, hosted: Boolean, where: () -> Double, save: suspend (Double, String) -> Boolean,
): MarkCapture? {
    if (playing.trouble != null || playing.question != null) return null
    val seconds = if (playing.on) where() else playing.at
    if (!seconds.isFinite() || seconds !in 0.0..playing.length) return null
    val chapter = AudioRules.chapterAt(playing.chapters, seconds)?.let { AudioRules.name(playing.chapters, it) }
    val label = listOfNotNull(chapter?.let(::oneLine), elapsed(seconds)).joinToString("  ")
    return MarkCapture(label, hosted, audio = true) { save(seconds, label) }
}

private val activeJobs = setOf("queued", "running", "requested", "paused", "failed")
private val completedJobs = setOf("complete", "done", "completed", "ready")
private fun JsonObject.jobState() = obj("analysis")?.str("state").orEmpty().lowercase()

/** Either private format can replace an existing match. Pin the specific counterpart shown. */
internal fun personalReplacement(text: JsonObject, audio: JsonObject): JsonObject? {
    if (text.str("kind") != "epub" || audio.str("kind") != "audio" ||
        text.str("visibility") != "private" && audio.str("visibility") != "private" ||
        text.str("pair").isBlank() && audio.str("pair").isBlank() ||
        text.str("pair") == audio.str("id") || audio.str("pair") == text.str("id")) return null
    return buildJsonObject {
        put("other", audio.text("id"))
        put("otherGeneration", audio.text("generation"))
        put("otherBase", audio.long("pairRevision"))
        put("audienceRevision", text.integer("audienceRevision"))
        put("otherAudienceRevision", audio.integer("audienceRevision"))
    }
}

/** A pending action never replaces the last confirmed progress, or makes a remote map usable. */
internal fun remoteAnalysis(
    item: JsonObject, analyze: Boolean, enabled: Boolean, textHere: Boolean, audioHere: Boolean,
    downloads: Boolean, ready: Boolean, checked: String?, personal: Boolean = false, run: (String) -> Unit,
): RemoteAnalysisUi {
    val job = item.obj("analysis")
    val state = item.jobState()
    val reason = job?.str("cause")
    val checkpoint = job?.obj("checkpoint")
    val pending = item.str("analysisPending")
    // The server withholds maps without download permission. With permission, a completed
    // analysis can still lack markers compatible with the current editions.
    val missingMap = state in completedJobs && downloads && !ready && item.str("mapId").isBlank()
    val required = when {
        !downloads || ready || item.str("mapId").isBlank() || pending.isNotEmpty() -> null
        state.isNotEmpty() && state !in completedJobs -> null
        !textHere -> RequiredDownload.EBOOK
        !audioHere -> RequiredDownload.AUDIOBOOK
        else -> null
    }
    val status = when (state) {
        "requested" -> "Awaiting approval"
        "queued" -> "Waiting to start"
        "running" -> "Matching narration"
        "paused" -> "Paused"
        "stopping" -> "Stopping"
        "failed" -> if (reason == "mismatch") "Edition mismatch" else "Needs attention"
        "canceled", "cancelled" -> "Canceled"
        else -> when {
            state.isNotEmpty() && state !in completedJobs -> "Check analysis status"
            state.isEmpty() && item.str("mapId").isBlank() -> "No analysis yet"
            ready -> "Ready"
            !downloads -> "Downloads unavailable"
            missingMap -> "No compatible match"
            else -> "Ready"
        }
    }
    val waiting = when (pending) {
        "start" -> if (analyze) "Start pending" else "Request pending"
        "again" -> if (analyze) "Restart pending" else "Request pending"
        "approve" -> "Approval pending"
        "resume" -> "Resume pending"
        "pause" -> "Pause pending"
        "retry" -> "Retry pending"
        "cancel" -> "Cancel pending"
        else -> null
    }
    val actions = buildList {
        fun action(name: String, label: String, confirm: Boolean = false) {
            add(JobAction(label, confirm) { run(name) })
        }
        if (!enabled) return@buildList
        when {
            pending in setOf("start", "again", "retry") -> action("cancel", "Cancel request", true)
            pending.isNotEmpty() -> Unit
            state in cancellableStates -> {
                if (analyze) when (state) {
                    "requested" -> action("approve", "Approve")
                    "paused" -> action("resume", "Resume")
                    else -> action("pause", "Pause", true)
                }
                if (job != null && job.str("id").isNotBlank() && (job.cancelPermission() ?: analyze))
                    action("cancel", if (state == "requested") "Cancel request" else "Cancel analysis", true)
            }
            personal && !analyze -> Unit
            state.isEmpty() && item.str("mapId").isEmpty() || state in setOf("canceled", "cancelled") ->
                action("start", if (analyze) "Analyze on Pagehound" else "Request analysis")
            !analyze -> if (missingMap) action("again", "Request new analysis")
            state == "failed" && reason == "mismatch" -> action("again", "Analyze again", true)
            state == "failed" -> action("retry", if ((checkpoint?.long("cursor") ?: 0L) > 0) "Retry from checkpoint" else "Retry")
            state in completedJobs -> action("again", "Analyze again", true)
        }
    }
    val saved = if (state == "failed") checkpoint?.str("progress")?.toIntOrNull() else null
    val percent = (saved ?: job?.str("progress")?.toIntOrNull())?.takeIf { state in activeJobs && it in 0..100 && !(state == "failed" && (reason == "mismatch" || it == 100)) }
    val note = when {
        missingMap -> "No Read Along markers for these editions."
        state == "queued" && reason == "gpu_memory" -> "Waiting for GPU memory"
        state == "failed" -> when (reason) {
            "model_start" -> "Speech model unavailable"
            "gpu_start" -> "GPU could not start"
            "inference" -> "Speech recognition stopped"
            "storage" -> "Storage unavailable"
            else -> null
        }
        else -> job?.str("note")?.trim()?.ifBlank { null }
    }
    return RemoteAnalysisUi(waiting ?: status, percent, if (waiting == null) note else status, checked, actions, required)
}

private data class Conditions(
    val synced: Long?, val checked: String?, val online: Boolean, val localPlaces: Places, val ended: String?,
)

/** The reader asks for the current pair on every page, but never opens the edition picker. */
private class RecordingChoices(build: () -> List<ShelfTask>) : AbstractList<ShelfTask>() {
    private val choices by lazy(build)
    override val size get() = choices.size
    override fun get(index: Int) = choices[index]
}

private class ShelfBridge(
    private val app: AppContainer,
    private val account: Account,
    private val session: PagehoundSession?,
    private val page: (Long) -> Place?,
    private val review: () -> Unit,
    private val openBook: (Long) -> Unit,
) {
    private val key = account.key
    private val dao = app.db.pagehound()
    private val library = app.db.library()
    private val writes = Mutex()
    private val detail = MutableStateFlow<Long?>(null)

    fun observe(): Flow<ShelfUi> {
        val conditions = combine(
            app.hosted.lastSync, app.online, app.settings.settings.map { it.listening.places }.distinctUntilChanged(),
            app.voice.now.map { it?.takeIf { p -> p.ended }?.itemId }.distinctUntilChanged(),
        ) { last, connected, places, ended ->
            val checked = last?.takeIf { session != null }?.let {
                Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT))
            }
            Conditions(last, checked, connected, places, ended)
        }
        val catalog = combine(
            session?.let { dao.observeEntries(it.binding) } ?: flowOf(emptyList()),
            session?.let { dao.observePending(it.binding) } ?: flowOf(emptyList()),
            dao.observeLocal(key),
            session?.let { dao.observeLocal(it.binding) } ?: flowOf(emptyList()),
            app.db.invalidationTracker.createFlow("files").map { library.folderIds(key) }.distinctUntilChanged(),
        ) { entries, pending, local, personal, folders ->
            Catalog(entries, local + personal.filter { it.item.startsWith("prompt:") || it.item in setOf("collections", "publishing") }, pending, folders)
        }
        return combine(library.observeLibrary(key), catalog, conditions, detail, app.db.invalidationTracker.createFlow("tied", "pagehound_snapshot")) { rows, data, state, selected, _ ->
            build(rows.mapNotNull(data::book), data, state, selected)
        }.flowOn(Dispatchers.IO)
    }

    private suspend fun build(shown: List<Book>, data: Catalog, state: Conditions, selected: Long?): ShelfUi {
        val books = shown.associateBy { it.id }
        val problems = data.pending.filter { it.error != null }
        val conflicts = if (session == null || problems.isEmpty() && shown.none {
            it.audio?.confirmed?.objects("held")?.isNotEmpty() == true
        }) emptyList() else app.positions.conflicts()
        val reviewable = conflicts.isNotEmpty() || problems.isNotEmpty() || shown.any {
            it.text?.confirmed?.bool("migrationHeld") == true
        }
        val tasks = mutableListOf<ShelfTask>()
        val editions = mutableMapOf<Long, EditionUi>()
        val bookmarks = mutableMapOf<Long, List<SavedMark>>()
        val original = mutableMapOf<Pair<Long, String>, PositionBookmark>()
        val replacements = RecordingChoices {
            val book = books[selected]
            if (book == null || session?.privateLibrariesEnabled != true || session.expired) emptyList()
            else replacements(book, shown, data.pending)
        }
        val alternatives = RecordingChoices {
            val book = books[selected]
            if (book?.text == null) emptyList()
            else alternatives(book, shown.filter { it.audio != null && !it.pair }.sortedBy { it.row.book.sortTitle }, data.pending)
        }

        val connected = state.online && session?.expired == false
        val waveforms = shown.mapNotNull { it.audio?.takeIf(Edition::hosted) }.mapNotNull { audio ->
            NativeWaveforms.ref(audio.key, audio.data, connected, state.synced)
        }.associateBy { it.itemId }
        val recordings = shown.mapNotNull { book -> book.audio?.takeIf(Edition::hosted)?.let { audio ->
            audio.key to WaveformBook(audio.serverId, book.id, book.row.book.title, audio.key in waveforms)
        } }.toMap()

        for (book in shown) {
            val id = book.id
            val conflict = conflicts.firstOrNull { it.bookId == id }?.let {
                ShelfTask("Choose a place", "${it.device} or ${it.server}", review)
            }
            val info = edition(book, data, state, conflict, alternatives, id == selected).let {
                if (id == selected) it.copy(replacements = replacements) else it
            }
            editions[id] = info
            val job = info.remote
            if (job != null && book.text != null && (book.text.data.jobState() in activeJobs ||
                    book.text.data.str("analysisPending").isNotBlank())) {
                val percent = job.percent?.let { " ($it%)" }.orEmpty()
                tasks += ShelfTask(book.row.book.title, "Pagehound\n${job.status}$percent", id) { openBook(id) }
            }
            if (id != selected) continue
            if (listOfNotNull(book.text, book.audio).none { it.data.objects("bookmarks").isNotEmpty() }) continue
            bookmarks[id] = app.positions.bookmarks(id).mapNotNull { mark ->
                val audio = mark.itemId != null
                val item = (if (audio) book.audio else book.text) ?: return@mapNotNull null
                if (mark.key != key || mark.binding != session?.binding.takeIf { item.hosted } ||
                    mark.item != (if (item.hosted) item.serverId else item.key)) return@mapNotNull null
                original[id to mark.id] = mark
                val here = if (audio) book.audioHere || (item.hosted && state.online && info.canListen)
                    else book.textHere && (!item.hosted || item.permits("canDownload", session?.download == true))
                val generation = mark.mark.obj("anchor")?.str("generation").orEmpty()
                SavedMark(mark.id, audio, mark.label, here && conflict == null && (generation.isBlank() || generation == mark.generation),
                    pending = item.hosted && mark.mark.bool("pending"))
            }
        }
        return ShelfUi(
            // Only one detail surface is visible. A filter must never load a shelf of multi-MiB maps.
            edition = { id -> detail.value = id; editions[id] ?: unavailable },
            filterEdition = { editions[it] ?: unavailable },
            sharedLibraries = session?.let { dao.snapshot(it.binding)?.sharedLibraries(it) }.orEmpty(),
            tasks = tasks,
            canDownloadEbooks = session?.download == true && !session.expired,
            canDownloadAudio = session?.download == true && !session.expired,
            lastSync = state.checked,
            pending = data.pending.size,
            publicationPending = session != null && data.preferences["publishing"]?.str("login") == session.login,
            connectLabel = when {
                session != null -> null
                account.legacy -> "Connect to Pagehound"
                else -> "Sign in to Pagehound"
            },
            onReview = review.takeIf { reviewable },
            onRate = { id, audio, stars -> books[id]?.let { rate(it, audio, stars) } },
            bookmarks = { id -> detail.value = id; bookmarks[id].orEmpty() },
            capture = { id, audio -> books[id]?.let { capture(it, audio) } },
            onRemoveMark = { id, mark -> original[id to mark]?.let { write { app.positions.remove(it) } } },
            waveform = waveforms::get,
            waveforms = app.waveforms,
            recordings = recordings,
            news = app.activity,
            canRetryWaveforms = session?.canRetryWaveforms == true,
            onBook = openBook,
        )
    }

    private suspend fun edition(
        book: Book, data: Catalog, state: Conditions, conflict: ShelfTask?, candidates: List<ShelfTask>, selected: Boolean,
    ): EditionUi {
        val text = book.text
        val audio = book.audio
        val main = text ?: checkNotNull(audio)
        val reading = book.row
        val recording = book.recording
        val heard = reading.recording?.state
        val rating = shelfRating(text?.data, audio?.data, book.mixed, false)
        val audioRating = shelfRating(text?.data, audio?.data, book.mixed, true)
        // FinishedScreen is reached only for an actual local completion. A merge doesn't set finishedAt.
        val listened = audio != null && audio.key == state.ended
        val completed = if (listened) audio else main
        val finished = if (listened) heard?.finishedAt else reading.finishedAt
        val prompt = "prompt:${completed.key}"
        val offer = offerRating(if (listened) heard?.status else reading.status, finished,
            data.preferences[prompt]?.long("shown"), if (listened) audioRating else rating)

        val ebookDownload = text?.let { it.source == Source.FOLDER || it.hosted && it.canDownload() } == true
        val audioDownload = audio?.let { it.hosted && it.canDownload() } == true
        val places = when {
            !selected || !book.pair -> null
            book.shared -> when (main.data.str("follow")) {
                "together" -> Places.TOGETHER
                "ask" -> Places.ASK
                else -> Places.APART
            }
            else -> state.localPlaces
        }
        val waiting = book.shared && places != Places.APART && main.data.str("follow") != main.confirmed.str("follow")
        val starts = if (!selected) Starts() else try {
            starts(book, places, conflict != null || waiting)
        } catch (_: IOException) {
            // A removable volume can go away while the book is open.
            Starts()
        }
        val request = if (book.shared) data.pending.lastOrNull { it.kind == "analysis" && it.item == main.serverId } else null
        val target = if (book.shared && session != null) SharedPair.shown(session.binding, main.data, audio!!.data, request) else null
        val job = if (target != null && session != null) {
            val analyze = main.canAnalyze() && audio!!.canAnalyze()
            val allowed = !session.expired && data.pending.none {
                it.error != null && it.kind in listOf("analysis", "join", "separate") &&
                    (it.item == main.serverId || it.other == main.serverId)
            } && request?.attempted != true
            // A replacement may be waiting to install while the previous verified map still works.
            val installed = starts.ready && NativeMaps.installed(book.recording!!, main.data.str("mapId"))
            remoteAnalysis(main.data, analyze, allowed, book.textHere, book.audioHere, ebookDownload && audioDownload,
                installed, state.checked?.let { "Last checked $it" }, target.personal) { action ->
                if (action == "cancel" && request != null) withdraw(request, target)
                else change(book, "analysis", buildJsonObject {
                    put("action", action)
                    put("job", target.job)
                }, shown = target)
            }
        } else null
        val separate = book.localPair || book.mixed || (book.shared && session?.expired == false &&
            (target?.personal == true || main.canManage() && audio!!.canManage()))
        fun Edition.format() = if (hosted && session?.privateLibrariesV1 == true && "visibility" in this.data)
            HostedFormat(serverId, library.orEmpty(), this.data.str("visibility") == "private",
                this.data.long("audienceRevision"), data.memberships[serverId].orEmpty(),
                this.data.strings("sharingActions"), this.data.str("generation"), this.data.str("library")) else null
        val ebook = text?.format()
        val recordingInfo = audio?.format()
        val split = if (book.pair && (ebook != null || recordingInfo != null))
            reading.splitFormats(state.online) else null
        val previous = if (selected && book.shared &&
            (text?.data?.obj("previous") != null || audio?.data?.obj("previous") != null))
            app.positions.returnPlaces(book.id, finishing = listened) else emptyList()
        fun restore(spoken: Boolean) = previous.find { it.audio == spoken }?.let { option ->
            val title = if (spoken) "Back to your listening place" else "Back to your page"
            ShelfTask(title, option.label) {
                write {
                    app.voice.silence(option.recording)
                    app.positions.restore(option)
                }
            }
        }
        return EditionUi(
            progress = if (selected && conflict == null) app.positions.progressOptions(book.id) else null,
            previousPage = restore(false), previousAudio = restore(true),
            removePreviousEpub = if (selected && account.legacy && session != null &&
                text?.source == Source.LEGACY && book.textHere) suspend {
                app.hosted.removePreviousEpub(account, reading.book)
            } else null,
            restoreOpenPage = previous.find { !it.audio }?.let { shown ->
                suspend { app.positions.restore(shown) }
            },
            library = text?.library ?: audio?.library,
            libraryId = (text?.takeIf { it.hosted } ?: audio)?.data?.str("library")?.ifBlank { null },
            ebook = ebook, recording = recordingInfo, textOnly = split?.first, audioOnly = split?.second,
            ebookSource = text?.source?.label, audioSource = audio?.source?.label,
            ebookDownload = ebookDownload, audioDownload = audioDownload,
            canListen = audio != null && (book.audioHere || audio.source == Source.FOLDER ||
                audio.hosted && session?.expired == false && book.recording?.audio != DownloadState.GONE),
            canEdit = !main.hosted || session?.expired == false && main.permits("canEditMetadata", session.metadata),
            canCollect = !main.hosted || session?.expired == false,
            rating = rating, audioRating = audioRating, mixed = book.mixed,
            offerRating = offer,
            onRatingShown = if (!offer || finished == null) null else {{
                val scope = if (completed.hosted) checkNotNull(session).binding else key
                write { dao.putLocal(LocalPreferences(scope, prompt, buildJsonObject { put("shown", finished) }.toString())) }
            }},
            places = places,
            onPlaces = if (places == null) null else { mode -> if (mode != places) follow(book, mode) },
            ready = starts.ready, tied = starts.tied,
            preparation = if (target != null && target.map.isNotBlank() && target.canDownload &&
                ebookDownload && audioDownload && session != null && places != null && places != Places.APART &&
                !waiting && conflict == null && recording != null && recording.audio != DownloadState.GONE) {
                val request = AlongRequest(target, session.login, main.data.long("followRevision"), places, recording.itemId)
                AlongPreparation(request, state.online) { prepare(book.id, request, session) }
            } else null,
            startAtPage = starts.page, startAtAudio = starts.audio, startAtCurrent = starts.current,
            alongStamp = if (starts.ready && book.shared && session != null)
                NativePositions.alongStamp(session, text!!.data, audio!!.data, book.recording?.proofOf) else null,
            conflict = conflict ?: if (waiting) ShelfTask("Follow preference pending", "Sync to start Read Along") else null,
            remote = job, sharedPair = target,
            alternatives = if (selected) candidates else emptyList(),
            onSeparate = if (!separate) null else {{
                if (book.shared) change(book, "separate", buildJsonObject { put("other", audio!!.serverId) }, shown = target)
                else write { if (matches(book)) app.recordings.separate(book.id) { matches(book) } }
            }},
        )
    }

    private fun Edition.canManage() = session?.expired == false && permits("canManage", session.manage)
    private fun Edition.canDownload() = session?.expired == false && permits("canDownload", session.download)
    private fun Edition.canAnalyze() = permits("canAnalyze", session?.analyze == true)

    /** Withdraw only the unsent operation displayed in the sheet. */
    private fun withdraw(request: PagehoundChange, shown: SharedPair) = write {
        app.db.withTransaction {
            val entry = dao.entry(request.binding, request.item) ?: return@withTransaction
            if (!shown.current(dao, entry)) return@withTransaction
            if (request.attempted || request.error != null || request.body.str("action") !in setOf("start", "again", "retry") ||
                dao.pending(request.binding).lastOrNull { it.kind == "analysis" && it.item == request.item } != request)
                return@withTransaction
            app.nativeStore.enqueue(request.binding, request.item, "analysis", buildJsonObject { put("action", "cancel") })
        }
    }

    private fun replacements(book: Book, books: List<Book>, pending: List<PagehoundChange>): List<ShelfTask> {
        if (book.mixed || book.text?.hosted != true && book.audio?.hosted != true) return emptyList()
        val blocked = pending.filter { it.kind in setOf("join", "separate") }.flatMap { it.targets }.toSet()
        val options = mutableListOf<ShelfTask>()
        fun offer(left: Book, right: Book) {
            val text = left.text?.takeIf { it.hosted } ?: return
            val audio = right.audio?.takeIf { it.hosted } ?: return
            if (text.serverId in blocked || audio.serverId in blocked) return
            val fields = personalReplacement(text.data, audio.data) ?: return
            val new = if (left == book) audio else text
            val kind = if (new == audio) "Audiobook" else "Ebook"
            val match = if (left == book) text else audio
            val who = if (new == audio) oneLine(right.recording!!.narrators).ifBlank { new.data.str("author") }
                else new.data.str("author")
            val detail = listOf(who, "Match with " + match.data.str("title") + " in " + match.library)
                .filter(String::isNotBlank).joinToString("\n")
            options += ShelfTask("$kind in ${new.library} · ${new.data.str("title")}", detail) {
                change(left, "join", fields)
            }
        }
        // Bring same-title alternatives to the first page without choosing a match for the reader.
        for (candidate in books.sortedWith(compareBy<Book> { it.row.book.sortTitle != book.row.book.sortTitle }
            .thenBy { it.row.book.sortTitle })) {
            if (candidate == book || candidate.mixed) continue
            offer(book, candidate)
            offer(candidate, book)
        }
        return options
    }

    private fun alternatives(book: Book, candidates: List<Book>, pending: List<PagehoundChange>): List<ShelfTask> =
        candidates.mapNotNull { candidate ->
            val text = book.text!!
            val audio = candidate.audio!!
            val r = candidate.recording!!
            val shared = text.hosted && audio.hosted
            val mixed = text.hosted != audio.hosted
            val title = r.title
            val narrator = oneLine(r.narrators).ifEmpty { oneLine(r.authors) }
            val same = title.equals(book.row.book.title, ignoreCase = true)
            val personal = text.data.str("visibility") == "private" || audio.data.str("visibility") == "private"
            val canJoin = !book.pair && text.unpaired && audio.unpaired && when {
                shared -> session?.expired == false && (personal || text.canManage() && audio.canManage())
                mixed && session?.expired != false -> false
                text.source == Source.LEGACY || audio.source == Source.LEGACY -> false
                audio.source == Source.FOLDER -> candidate.audioHere
                else -> true
            }
            if (!canJoin) {
                if (!same) return@mapNotNull null
                return@mapNotNull ShelfTask(title, narrator) { openBook(candidate.id) }
            }
            val hosted = if (text.hosted) text else audio
            if (mixed && pending.any { it.item == hosted.serverId && it.kind == "follow" }) {
                return@mapNotNull ShelfTask(title, "Select again after Pagehound confirms the change")
            }
            val effect = when {
                shared && personal -> "Join for my account"
                shared -> "Join on Pagehound for everyone"
                mixed && (hosted.confirmed.str("follow") != "apart" || hosted.confirmed.long("followRevision") == 0L) ->
                    "Keep places apart on Pagehound, then select again after sync"
                else -> "Join on this device"
            }
            ShelfTask(title, listOf(narrator, effect).filter { it.isNotEmpty() }.joinToString("\n")) {
                if (shared) change(book, "join", buildJsonObject {
                    put("other", audio.serverId)
                    put("otherBase", audio.data.long("pairRevision"))
                    if (session?.privateLibrariesV1 == true) {
                        put("audienceRevision", text.data.long("audienceRevision"))
                        put("otherAudienceRevision", audio.data.long("audienceRevision"))
                    }
                })
                else write {
                    if (matches(book) && matches(candidate)) app.recordings.joinLocal(book.id, audio.key)
                }
            }
        }

    private suspend fun starts(book: Book, places: Places?, conflict: Boolean): Starts {
        val r = book.recording ?: return Starts()
        if (!book.pair || !book.shared && !book.audioHere || !book.textHere || r.proof != Proof.PROVEN) return Starts()
        val map = if (book.shared) {
            if (!book.text!!.permits("canDownload", session?.download == true) ||
                !book.audio!!.permits("canDownload", session?.download == true)) return Starts()
            app.maps.match(account, r)?.known ?: return Starts()
        } else {
            if (book.mixed && !app.maps.mixedAllowed(r)) return Starts()
            null
        }
        val page = library.state(key, book.id)
        val audio = book.row.recording!!.state
        val saved = app.db.audio().tie(key, r.itemId)
        val tie = saved?.tie
        val tied = !conflict && if (book.shared) book.text!!.data.bool("tied") && book.audio!!.data.bool("tied")
            else tie != null && tie.page == page?.localRevision && tie.audio == audio.localRevision
        if (places == Places.APART || conflict) return Starts(ready = true, tied = tied)
        val hasPage = page?.let { it.status != ReadStatus.NOT_STARTED || it.locatorJson != null } == true
        val hasAudio = audio.status != ReadStatus.NOT_STARTED || (audio.seconds ?: 0.0) > 0
        if (map == null && !hasPage && !hasAudio) return Starts(ready = true, current = true)
        val known = map ?: app.together.known(book.id)
        val mark = saved?.pageWord?.takeIf { saved.pageWordOf == page?.localRevision }
            ?: book.text?.data?.obj("place")?.obj("anchor")?.str("word")?.toIntOrNull()
            ?: page?.locatorJson?.takeIf { hasPage && known != null }?.let { json ->
                if (jsonObject(json).obj("text")?.str("highlight").isNullOrBlank()) null
                else app.together.words(book.id) { it.word(Place(json, page.spineIndex, page.totalProgression)) }
            }
            ?: r.firstWord.takeUnless { hasPage }
        val second = audio.seconds?.takeIf { hasAudio } ?: r.firstSecond
        return verifiedStarts(known, mark, second, r.seconds, tied, hasPage, hasAudio)
    }

    /** Fetch only the missing EPUB and timing map. The player resolves each track when it opens it. */
    private suspend fun prepare(id: Long, request: AlongRequest, login: PagehoundSession): Boolean = withContext(Dispatchers.IO) {
        suspend fun current(): Boolean {
            if (!app.accounts.isCurrent(account) || !login.allows(app.pagehound.current()?.takeIf { it.download })) return false
            val text = dao.byBook(login.binding, id) ?: return false
            return text.json.long("followRevision") == request.followRevision &&
                request.pair.current(dao, text) && app.db.audio().recordingOf(key, id)?.itemId == request.recording &&
                !app.positions.hasConflict(id)
        }
        val get = app.db.withTransaction {
            if (!current()) return@withTransaction null
            val local = library.book(key, id) ?: return@withTransaction null
            if (local.downloadState == DownloadState.GONE) return@withTransaction null
            if (local.downloadState == DownloadState.READY) return@withTransaction false
            library.setChoice(key, id, Choice.WANTED, DownloadState.WAITING)
            true
        } ?: return@withContext false
        if (get) {
            try {
                if (app.downloader.download(key, id) != DownloadResult.READY) return@withContext false
            } finally {
                // The EPUB remains a normal requested book even when she dismisses the sheet.
                withContext(NonCancellable) {
                    if (app.accounts.isCurrent(account) && library.book(key, id)?.downloadState == DownloadState.WAITING)
                        app.queue.download(key, id)
                }
            }
        }
        current() && app.maps.prepare(account, id) && current()
    }

    // A saved sheet can outlive a sync, a new recording, or a logout.
    private suspend fun matches(book: Book): Boolean {
        if (!app.accounts.isCurrent(account)) return false
        val b = library.book(key, book.id) ?: return false
        if (b.uuid != book.row.book.uuid || b.lastModified != book.row.book.lastModified ||
            b.textMd5 != book.row.book.textMd5 || b.partialMd5 != book.row.book.partialMd5) return false
        val now = app.db.audio().recordingOf(key, book.id)
        if (now?.itemId != book.recording?.itemId || now?.files != book.recording?.files) return false
        for (edition in listOfNotNull(book.text, book.audio).filter { it.hosted }) {
            val current = dao.entry(session?.binding ?: return false, edition.serverId)?.json ?: return false
            if (current.str("generation") != edition.data.str("generation") ||
                current.str("pair") != edition.data.str("pair") ||
                current.long("pairRevision") != edition.data.long("pairRevision")) return false
        }
        return true
    }

    private fun capture(book: Book, audio: Boolean): MarkCapture? {
        if (audio) {
            val edition = book.audio ?: return null
            val playing = app.voice.now.value?.takeIf { it.bookId == book.id && it.itemId == edition.key } ?: return null
            return audioCapture(playing, edition.hosted, app.voice::where) { seconds, label ->
                matches(book) && app.positions.addAudio(edition.key, seconds, label)
            }
        }
        val text = book.text ?: return null
        val at = page(book.id) ?: return null
        val label = bookmarkLabel(at)
        return MarkCapture(label, text.hosted) { matches(book) && app.positions.addPage(book.id, at, label) }
    }

    private fun rate(book: Book, audio: Boolean, stars: Int?) {
        if (stars != null && stars !in 1..5) return
        val recording = audio || book.text == null
        val item = (if (recording) book.audio else book.text) ?: return
        val fields = buildJsonObject { put("stars", stars ?: 0) }
        if (item.hosted) {
            change(book, "rating", fields, recording)
        } else write {
            app.db.withTransaction {
                if (!matches(book)) return@withTransaction
                app.nativeStore.local(key, item.key, "rating", fields)
                if (book.pair && !book.mixed) {
                    val other = if (recording) book.text!! else book.audio!!
                    app.nativeStore.local(key, other.key, "rating", fields)
                }
            }
        }
    }

    private fun follow(book: Book, mode: Places) {
        if (book.shared) {
            change(book, "follow", buildJsonObject { put("mode", mode.name.lowercase()) })
        } else write {
            if (matches(book)) {
                app.positions.endAlong()
                app.settings.update { it.copy(listening = it.listening.copy(places = mode)) }
            }
        }
    }

    private fun change(book: Book, kind: String, fields: JsonObject, audio: Boolean = false, shown: SharedPair? = null) = write {
        if (!matches(book)) return@write
        val item = (if (audio) book.audio else book.text)?.data ?: return@write
        val payload = buildJsonObject {
            fields.forEach { (key, value) -> put(key, value) }
            put("generation", item.str("generation"))
            put("pairRevision", item.long("pairRevision"))
        }
        if (app.hosted.change(book.id, audio, kind, payload, shown) && kind == "follow") app.positions.endAlong()
    }

    /** Preserve tap order even if the user closes the sheet while a Room commit is pending. */
    private fun write(block: suspend () -> Unit) {
        app.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            writes.withLock {
                withContext(Dispatchers.IO) {
                    if (app.accounts.isCurrent(account) && app.pagehound.current() == session) block()
                }
            }
        }
    }
}

internal data class Starts(
    val ready: Boolean = false, val tied: Boolean = false, val page: Boolean = false,
    val audio: Boolean = false, val current: Boolean = false,
)

internal fun verifiedStarts(
    known: Known?, word: Int?, second: Double?, length: Double,
    tied: Boolean, hasPage: Boolean, hasAudio: Boolean,
): Starts {
    val page = word != null && known?.pageSecond(word, length) != null
    val audio = second != null && known?.wordAt(second) != null
    val current = when {
        hasPage && hasAudio && !tied -> false
        hasAudio || !hasPage -> audio
        else -> page
    }
    return Starts(true, tied, page && hasPage, audio && hasAudio, current)
}
