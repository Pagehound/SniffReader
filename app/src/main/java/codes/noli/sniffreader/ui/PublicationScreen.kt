package codes.noli.sniffreader.ui

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import codes.noli.sniffreader.AppContainer
import codes.noli.sniffreader.data.SyncResult
import codes.noli.sniffreader.data.pagehound.*
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

private fun ContentResolver.file(uri: Uri): UploadFile {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) throw IOException()
    return query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (!cursor.moveToFirst() || cursor.isNull(0) || cursor.isNull(1)) throw IOException()
        UploadFile(cursor.getString(0), cursor.getLong(1)) { openInputStream(uri) ?: throw IOException() }
    } ?: throw IOException()
}

internal fun publicationProblem(e: Exception, upload: Boolean) = when ((e as? PagehoundError)?.code) {
    401 -> "Sign in to Pagehound again."
    403 -> "Your permissions changed."
    404 -> if (upload) "This upload is no longer available." else "This edition is no longer available."
    409, 410 -> "The review changed or expired. Review the edition again."
    413 -> if (upload) "Check the file size and storage limit." else "Not enough room in Private."
    406, 424 -> "Choose MP3 tracks from one book in playback order."
    422 -> "Choose one EPUB, M4B, M4A or MP3, or several MP3 tracks."
    426 -> "Sync with Pagehound before uploading."
    507 -> "Pagehound has insufficient space."
    else -> if (e is AlreadyPrivate) "A copy is already in Private." else "Couldn’t reach Pagehound."
}

@Composable
internal fun PublicationScreen(
    app: AppContainer, session: PagehoundSession, selection: List<HostedFormat>, series: Boolean,
    scope: LibraryScope, branch: String?, online: Boolean, close: () -> Unit, finish: (Long?) -> Unit,
) {
    val jobs = rememberCoroutineScope()
    val service = app.publishing
    val dao = app.db.pagehound()
    val upload = selection.isEmpty()
    val options = session.uploadOptions?.takeIf { it.destinations.isNotEmpty() }
    var destination by remember { mutableStateOf<Destination?>(null) }
    val selected = destination?.takeIf { it in options?.destinations.orEmpty() }
    var draft by remember { mutableStateOf<Draft?>(null) }
    val title = remember { TextFieldState() }
    val author = remember { TextFieldState() }
    var match by remember { mutableStateOf<JsonObject?>(null) }
    var actions by remember { mutableStateOf<List<ShareOption>>(emptyList()) }
    var preview by remember { mutableStateOf<JsonObject?>(null) }
    var pending by remember { mutableStateOf<Decision?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>("Checking permissions") }
    var transfer by remember { mutableStateOf<Job?>(null) }
    var checking by remember { mutableStateOf<Job?>(null) }
    var saving by remember { mutableStateOf(false) }
    var unavailable by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Int?>(null) }
    var initialized by remember { mutableStateOf(false) }
    var published by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<String?>(null) }
    var tracks by remember { mutableStateOf(false) }
    val resolver = LocalContext.current.contentResolver

    suspend fun localBook(item: String): Long? {
        if (!session.allows(app.pagehound.current())) return null
        val book = dao.entry(session.binding, item) ?: return null
        return if (book.kind == "audio") {
            val account = app.accounts.current()?.takeIf { it.binding == session.binding }
            account?.let { app.db.audio().recording(it.key, book.audioId)?.bookId }
        } else book.bookId
    }
    suspend fun refresh(item: String?) {
        published = true
        outcome = item
        draft = null
        pending = null
        match = null
        preview = null
        busy = "Updating library"
        if (app.library.syncHosted(session.binding) != SyncResult.OK) throw IOException()
        finish(item?.let { localBook(it) })
    }
    suspend fun openExisting(item: String) {
        val local = localBook(item)
        if (local != null) finish(local) else {
            if (app.library.syncHosted(session.binding) != SyncResult.OK) throw IOException()
            finish(localBook(item) ?: throw PagehoundError(404))
        }
    }
    suspend fun reviewOption(option: ShareOption) {
        preview = service.preview(session, option.items, option.action, option.destination)
    }
    suspend fun load(first: Boolean = false) {
        pending = service.pending(session)
        if (pending != null) return
        val current = app.pagehound.permissions(session)
        if (!upload) {
            actions = sharingOptions(app, current, selection, series)
            if (series && first) actions.singleOrNull()?.let { reviewOption(it) }
        } else if (first) {
            // Recheck the policy first. A stale cached choice can never select a different shared library.
            val was = options?.initial(scope == LibraryScope.PRIVATE, branch)
            val now = current.uploadOptions?.initial(scope == LibraryScope.PRIVATE, branch)
            destination = now?.takeIf { it.isPrivate || it == was }
        }
        initialized = true
    }
    fun run(label: String, commit: Boolean = false, action: suspend () -> Unit): Job? {
        if (busy != null || !online) return null
        saving = commit
        busy = label
        message = null
        val checkingLegacy = pending?.legacy == true
        return jobs.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val code = (e as? PagehoundError)?.code
                pending = service.pending(session)
                match = null
                preview = null
                message = when {
                    published -> "The library needs a sync."
                    checkingLegacy -> "Couldn’t check the library. Reconnect and try again."
                    pending != null -> null
                    !upload && (code == 409 || code == 410) -> {
                        // Drop the stale review. Never retry the operation against new revisions.
                        busy = "Updating library"
                        initialized = false
                        if (app.library.syncHosted(session.binding) == SyncResult.OK) {
                            close()
                            return@launch
                        }
                        "Sync the library to review this change."
                    }
                    else -> publicationProblem(e, upload)
                }
                if (code == 403 && pending == null) {
                    destination = null
                    actions = emptyList()
                    initialized = false
                    try { load() } catch (failure: IOException) {
                        unavailable = (failure as? PagehoundError)?.code in listOf(404, 409)
                        message = publicationProblem(failure, upload)
                    }
                }
                if (code == 404 && pending == null) unavailable = true
            } finally {
                checking = null
                saving = false
                busy = null
                progress = null
                transfer = null
            }
        }.also { checking = it }
    }
    LaunchedEffect(Unit) {
        busy = null
        run("Checking permissions") { load(first = true) }
    }
    fun accept(d: Draft) {
        draft = d
        title.setTextAndPlaceCursorAtEnd(d.details.str("title"))
        author.setTextAndPlaceCursorAtEnd(d.details.str("author"))
        if (session.privateLibrariesV1 && d.details.str("library").isBlank()) destination = null
    }
    fun confirm(decision: Decision) {
        run("Saving your choice", commit = true) { refresh(service.confirm(session, decision)) }
    }
    fun leave() {
        when {
            saving && !published -> return
            transfer != null -> {
                transfer?.cancel()
                draft?.id?.takeIf { pending == null }?.let { id -> app.scope.launch { service.cancel(session, id) } }
                close()
            }
            busy != null -> {
                checking?.cancel()
                // A check can be abandoned without losing the staged book or edited fields.
                if (draft == null) close()
            }
            tracks -> tracks = false
            match != null -> match = null
            preview != null && !(series && actions.size == 1) -> preview = null
            else -> {
                val id = draft?.id
                if (id != null && pending == null) app.scope.launch { service.cancel(session, id) }
                close()
            }
        }
    }
    BackHandler { leave() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && selected != null) {
            transfer = run("Uploading to ${selected.name}") {
                val picked = withContext(Dispatchers.IO) { uris.map(resolver::file) }
                val checked = service.stage(session, selected, picked) { percent ->
                    withContext(Dispatchers.Main) { progress = percent }
                }
                accept(checked)
                if (session.privateLibrariesV1 && "destinations" in checked.details) {
                    val latest = checked.details.array("destinations").map { Destination.from(it, true) }
                    if (selected !in latest) destination = null
                    if (latest != options?.destinations) {
                        initialized = false
                        load()
                    }
                }
            }
        }
    }
    val current = draft
    val retry = pending
    val review = preview
    val suggestion = match
    val heading = when {
        retry != null -> "Confirm result"
        tracks -> "Track order"
        review != null -> reviewHeading(review)
        !upload && series -> "Choose a library"
        !upload -> "Manage editions"
        suggestion != null -> matchHeading(suggestion)
        current != null -> "Review upload"
        else -> "Upload book"
    }
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.ime).onPreviewKeyEvent {
        if (it.key == Key.Escape && it.type == KeyEventType.KeyUp) { leave(); true } else false
    }) {
        ScreenHeader(heading, ::leave, lines = if (suggestion != null) 4 else 2)
        key(heading, busy, message, current?.details?.str("library"), online) {
            PagedColumn(Modifier.padding(horizontal = Dim.margin)) {
                if (!unavailable) message?.let { Label(it, Type.strong, Modifier.padding(bottom = 16.dp)) }
                when {
                    busy != null -> {
                        Label(busy.orEmpty(), Type.strong)
                        progress?.let { ProgressLine(it / 100.0, Modifier.fillMaxWidth().padding(vertical = 16.dp)) }
                        if (transfer != null) SrButton("Cancel upload", ::leave)
                    }
                    unavailable -> EditionUnavailable(message.orEmpty(), ::leave)
                    !online -> Label("Connect to Pagehound to continue.")
                    published -> SrButton("Sync library", { run("Updating library") { refresh(outcome) } })
                    retry != null -> {
                        if (retry.legacy) {
                            Label("Pagehound hasn’t confirmed the upload. Check your library for “${retry.body.str("title")}” before uploading again.")
                            SrButton("Check library", {
                                run("Updating library", commit = true) {
                                    service.checkLegacy(session, retry) { app.library.syncHosted(session.binding) == SyncResult.OK }
                                    draft = null
                                    close()
                                }
                            }, Modifier.padding(top = 16.dp))
                        } else {
                            Label("Pagehound hasn’t confirmed your choice.")
                            SrButton(retry.label, { confirm(retry) }, Modifier.padding(top = 16.dp))
                        }
                        SrButton("Close", ::leave)
                    }
                    !initialized -> SrButton("Try again", { run("Checking permissions") { load(first = true) } })
                    review != null -> ShareReview(review, ::leave, { confirm(it) },
                        art = { path, audio -> PreviewArt(app.pagehound, session, path, audio) }) { id ->
                        run("Opening edition") { openExisting(id) }
                    }
                    !upload -> {
                        if (actions.isEmpty()) Label("No changes are available for these editions.")
                        actions.forEach { option ->
                            TaskRow(ShelfTask(option.label, option.detail) {
                                run("Checking editions") { reviewOption(option) }
                            })
                        }
                    }
                    options == null -> Label("No library accepts uploads from this account.")
                    tracks && current != null -> {
                        current.files.forEachIndexed { i, file -> Label("${i + 1}. $file", modifier = Modifier.padding(vertical = 8.dp)) }
                    }
                    suggestion != null && current != null && selected != null && selected.isPrivate ->
                        MatchChoice(suggestion, back = ::leave, art = {
                            PreviewArt(app.pagehound, session, "/v1/covers/" + Uri.encode(suggestion.str("item")),
                                suggestion.str("kind") == "audio")
                        }) { action, label ->
                            confirm(uploadDecision(current, selected, action, label))
                        }
                    else -> {
                        if (current != null) {
                            if (current.details.bool("restoring")) Label("Restore the missing edition with its original details.")
                            Column { Field("Title", title, !current.details.bool("restoring")) }
                            Column { Field("Author", author, !current.details.bool("restoring")) }
                            if (current.files.size == 1) Label(current.files.single())
                            else TaskRow(ShelfTask("Track order", "${current.files.size} tracks") { tracks = true })
                        }
                        val fixed = current != null && !session.privateLibrariesV1
                        Destinations(options, selected, fixed) { target ->
                            if (current == null) destination = target
                            else if (selected != target) run("Checking ${target.name}") {
                                val changed = service.review(session, current, target, title.text.toString().trim(), author.text.toString().trim())
                                destination = target
                                accept(changed)
                            }
                        }
                        if (current == null) {
                            SrButton("Choose files", {
                                try { picker.launch(arrayOf("application/epub+zip", "audio/*", "application/octet-stream")) }
                                catch (_: android.content.ActivityNotFoundException) { message = "No document picker is available." }
                            }, Modifier.padding(top = 16.dp), primary = true, enabled = selected != null)
                        } else if (selected != null) {
                            val existing = current.details.obj("existing")
                            if (existing != null) {
                                Label("This file is already in ${selected.name}.")
                                SrButton(if (selected.isPrivate) "Open book" else "Open shared edition", {
                                    run("Opening edition") {
                                        openExisting(existing.text("item"))
                                        app.scope.launch { service.cancel(session, current.id) }
                                    }
                                }, primary = true)
                            } else {
                                val restore = current.details.bool("restoring")
                                val label = if (restore) "Restore in ${selected.name}" else "Add to ${selected.name}"
                                SrButton(label, {
                                    run("Checking edition") {
                                        val name = title.text.toString().trim()
                                        val by = author.text.toString().trim()
                                        if (!session.privateLibrariesV1) {
                                            saving = true
                                            refresh(service.legacyPublish(session, current, selected, name, by))
                                        } else {
                                            val final = service.review(session, current, selected, name, by)
                                            val result = final.details
                                            when {
                                                result.obj("existing") != null -> accept(final)
                                                result.bool("restoring") != restore || result.str("title") != name ||
                                                    result.str("author") != by -> {
                                                    accept(final)
                                                    message = "Review the updated details before continuing."
                                                }
                                                result.obj("match") != null -> {
                                                    // Keep both text fields untouched when returning from this choice.
                                                    draft = final
                                                    match = result.obj("match")
                                                }
                                                else -> {
                                                    val action = if (selected.isPrivate) "keep_private" else "publish"
                                                    currentCoroutineContext().ensureActive()
                                                    saving = true
                                                    refresh(service.confirm(session, uploadDecision(final, selected, action, label)))
                                                }
                                            }
                                        }
                                    }
                                }, Modifier.padding(top = 16.dp), primary = true, enabled = title.text.isNotBlank())
                            }
                        }
                        SrButton("Cancel upload", ::leave, Modifier.padding(top = 12.dp))
                    }
                }
            }
        }
    }
}

@Composable
internal fun EditionUnavailable(problem: String, close: () -> Unit) {
    Label(problem, Type.strong, Modifier.padding(bottom = 16.dp))
    SrButton("Close", close)
}

@Composable
internal fun Destinations(options: UploadOptions, selected: Destination?, fixed: Boolean, pick: (Destination) -> Unit) {
    Section("Add to")
    if (selected != null && (fixed || options.destinations.size == 1)) Label(selected.name, Type.strong)
    else options.destinations.forEach { target -> PickRow(target, selected, target.name) { pick(target) } }
    if (selected?.isPrivate == true) {
        val limit = options.quotaBytes
        if (limit != null && (options.usedBytes ?: 0L) >= limit - limit / 10)
            options.usage()?.let { Label(it) }
    } else if (selected != null) Label("Everyone in ${selected.name} can open this book.")
}

internal fun UploadOptions.usage() = usedBytes?.let { used ->
    val limit = quotaBytes?.let { " of ${sizeText(it)}" }.orEmpty()
    "${sizeText(used)}$limit used in Private"
}

private fun sizeText(bytes: Long) = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes / 1073741824.0)
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes / 1048576.0)
    else -> "$bytes bytes"
}

internal fun matchHeading(match: JsonObject): String {
    val format = if (match.str("kind") == "audio") "audiobook" else "ebook"
    val library = match.str("name")
    return if (match.bool("duplicate")) "$library already has this $format" else "$library has the $format"
}

@Composable
internal fun MatchChoice(
    match: JsonObject, back: () -> Unit,
    art: (@Composable () -> Unit)? = null, choose: (String, String) -> Unit,
) {
    val library = match.str("name")
    val format = if (match.str("kind") == "audio") "audiobook" else "ebook"
    val duplicate = match.bool("duplicate")
    val keep = remember { FocusRequester() }
    LaunchedEffect(Unit) { keep.requestFocus() }
    androidx.compose.foundation.layout.Row(Modifier.padding(vertical = 16.dp)) {
        if (art == null) PreviewJacket(format == "audiobook") else art()
        Column(Modifier.weight(1f)) {
            Label(match.str("title"), Type.book)
            Label(match.str("author"))
        }
    }
    if (!duplicate) {
        val other = if (format == "ebook") "audiobook" else "ebook"
        Label("Share your $other with everyone in $library?")
    }
    SrButton("Keep private", { choose("keep_private", "Keep private") },
        Modifier.padding(top = 16.dp).focusProperties { canFocus = true }.focusRequester(keep), primary = true)
    val label = if (duplicate) "Open shared edition" else "Share with $library"
    SrButton(label, { choose(if (duplicate) "open_shared" else "share", label) }, Modifier.padding(top = 12.dp))
    SrButton("Back to review", back, Modifier.padding(top = 12.dp))
}
