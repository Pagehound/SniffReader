package codes.noli.sniffreader.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import codes.noli.sniffreader.AppContainer
import codes.noli.sniffreader.data.pagehound.*
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun RetainedReview(session: PagehoundSession, places: RetainedPlaces, back: () -> Unit) {
    var plan by remember { mutableStateOf<ImportPlan?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    suspend fun compare(approved: ImportPlan? = null) {
        if (busy) return
        busy = true
        error = null
        try {
            if (approved == null) plan = places.preview(session)
            else {
                places.confirm(session, approved)
                back()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            plan = null
            error = when {
                e is PagehoundError && e.code == 409 -> "A saved place changed. Sync the library and compare again."
                e is PagehoundError && e.code == 410 -> "The library changed during comparison. Compare again."
                e is PagehoundError -> e.message
                e is IOException -> "Couldn’t reach Pagehound. Check your connection and try again."
                else -> "Couldn’t compare your saved places. Try again."
            }
        } finally {
            busy = false
        }
    }
    LaunchedEffect(session.login) { compare() }
    val shown = plan
    if (shown != null) {
        ReviewPlaces(session, shown, busy, retained = true, back,
            confirm = { scope.launch { compare(shown) } },
            choose = { id, choice -> plan = shown.choose(id, choice) })
    } else {
        Column(Modifier.fillMaxSize()) {
            ScreenHeader("Saved places", back)
            PagedColumn(Modifier.padding(horizontal = Dim.margin)) {
                Label(error ?: "Comparing books on this device with Pagehound.")
                if (error != null) SrButton("Compare again", { scope.launch { compare() } }, Modifier.padding(top = 16.dp))
            }
        }
    }
}

@Composable
internal fun ImportReview(state: SignInState, actions: MainActions) {
    val review = state.review ?: return
    val plan = review.plan ?: return
    ReviewPlaces(review.session, plan, state.stage != SignInStage.IDLE, retained = false,
        actions.onCancelSignIn, actions.onConfirmImport, actions.onImportChoice)
}

@Composable
private fun ReviewPlaces(
    session: PagehoundSession, plan: ImportPlan, busy: Boolean, retained: Boolean,
    close: () -> Unit, confirm: () -> Unit, choose: (String, ImportChoice) -> Unit,
) {
    var selected by rememberSaveable(session.login) { mutableStateOf<String?>(null) }
    val row = plan.rows.find { it.id == selected }
    fun back() {
        if (!busy) {
            if (selected == null) close() else selected = null
        }
    }
    BackHandler { back() }
    Column(Modifier.fillMaxSize()) {
        val heading = when {
            row != null -> "Saved place"
            retained -> "Saved places"
            else -> "Connect library"
        }
        ScreenHeader(heading, ::back)
        PagedColumn(Modifier.padding(horizontal = Dim.margin)) {
            if (row != null) {
                Label(row.title, Type.book, lines = 3)
                Label(if (row.audio) "Audiobook" else "Ebook", Type.quiet)
                Label(row.detail, modifier = Modifier.padding(vertical = 12.dp))
                row.device?.let { Label("This device", Type.strong); Label(it, lines = 4) }
                row.server?.let { Label("Pagehound", Type.strong); Label(it, lines = 4) }
                for (choice in row.choices) {
                    SrButton(choice.label, { choose(row.id, choice); selected = null },
                        Modifier.fillMaxWidth().padding(top = 12.dp), primary = row.choice == choice)
                }
            } else {
                Label(session.username, Type.book, lines = 2)
                Label(session.server, Type.quiet, lines = 3)
                Section("Your library", 24.dp)
                Label("${plan.matched} matched  ·  ${plan.missing} on this device only")
                val issues = if (plan.conflicts == 1) "1 needs review" else "${plan.conflicts} need review"
                val pending = if (plan.pending == 1) "1 local change" else "${plan.pending} local changes"
                Label("$issues  ·  $pending")
                val nothingSelected = retained && plan.imports == 0
                val explanation = when {
                    !retained -> "Only the ${plan.imports} selected places will be copied to Pagehound. Existing server places stay as they are. Other books and changes stay on this device."
                    plan.imports > 0 -> "Pagehound will keep its existing places. The originals stay on this device."
                    plan.rows.any { ImportChoice.DEVICE in it.choices } -> "Choose a book to copy its place to Pagehound."
                    plan.missing > 0 -> "No saved places are ready to copy. Check again after downloading a matching edition."
                    else -> "No saved places are ready to copy."
                }
                Label(explanation, modifier = Modifier.padding(vertical = 14.dp))
                if (!nothingSelected) {
                    val action = when {
                        !retained -> if (busy) "Connecting…" else "Confirm migration"
                        busy -> "Checking places…"
                        plan.imports == 1 -> "Copy 1 place to Pagehound"
                        else -> "Copy ${plan.imports} places to Pagehound"
                    }
                    SrButton(action, confirm, Modifier.fillMaxWidth(), primary = true, enabled = !busy)
                }
                if (!retained) SrButton("Later", ::back, Modifier.fillMaxWidth().padding(top = 12.dp), enabled = !busy)
                if (plan.rows.isNotEmpty()) Section("Review books", 22.dp)
                val rows = if (retained) plan.rows.sortedByDescending { it.canImport }
                    else plan.rows.sortedByDescending { it.conflict }
                for (item in rows) {
                    val format = if (item.audio) "Audiobook" else "Ebook"
                    val place = if (item.audio) "Listening place" else "Reading place"
                    val detail = when {
                        !retained -> listOf(format, item.detail, item.choice.label).joinToString(" · ")
                        item.choice == ImportChoice.DEVICE -> "$place selected"
                        item.canImport -> "$place ready to copy"
                        else -> "$format\n${item.detail}"
                    }
                    TaskRow(ShelfTask(item.title, detail, if (busy) null else ({ selected = item.id })))
                }
            }
        }
    }
}

@Composable
internal fun PendingReview(app: AppContainer, binding: String, back: () -> Unit) {
    val pending by remember(binding) { app.db.pagehound().observePending(binding) }.collectAsStateWithLifecycle(emptyList())
    val entries by remember(binding) { app.db.pagehound().observeEntries(binding) }.collectAsStateWithLifecycle(emptyList())
    val conflicts by produceState<List<PositionConflict>>(emptyList(), pending, entries) { value = app.positions.conflicts() }
    var selected by rememberSaveable(binding) { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val interrupted = remember(entries, pending) { interruptedImports(entries, pending) }
    val recovery = interrupted.find { "import:" + it.id == selected }
    val position = conflicts.find { it.id == selected }
    val edit = pending.find { it.id == selected && it.error != null && position == null }
    val listener = position?.held == true
    val other = edit?.let { change -> entries.find { it.item == change.item }?.confirmed }
    val staleAudience = edit != null && edit.kind.affectsAudience &&
        (edit.body["audienceRevision"] != other?.get("audienceRevision") ||
            edit.other != null && edit.body["otherAudienceRevision"] !=
                entries.find { it.item == edit.other }?.confirmed?.get("audienceRevision"))
    val changedPair = position?.canUseDevice == false || edit?.kind == "rating" &&
        !edit.sameDestination(entries.find { it.item == edit.item }, entries.find { it.item == edit.other })
    val unavailable = changedPair || staleAudience || edit?.kind == "progress" ||
        edit != null && edit.kind !in setOf("collection", "finishPreference") &&
        (other == null || edit.kind == "place" || edit.body.str("generation") != other.str("generation"))
    val release = edit?.kind == "import" && edit.body.str("action") == "release"
    fun title(id: String) = entries.firstOrNull { it.item == id }?.json?.str("title")?.takeIf { it.isNotBlank() }
    fun close() { if (!busy) { if (selected == null) back() else { selected = null; error = null } } }
    fun choose(here: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                if (position != null) {
                    app.voice.silence()
                    if (!app.positions.resolve(position, here)) throw PagehoundError(409)
                } else if (recovery != null) {
                    app.nativeStore.endImport(app.db, binding, recovery)
                } else if (edit != null) {
                    app.hosted.resolve(edit, other, here)
                }
                selected = null
                error = null
                app.accounts.current()?.takeIf { it.binding == binding }?.let { app.queue.sendChanges(it.key) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "This changed since you opened it. Sync and review it again." }
            finally { busy = false }
        }
    }
    BackHandler { close() }
    Column(Modifier.fillMaxSize()) {
        ScreenHeader("Review changes", ::close)
        PagedColumn(Modifier.padding(horizontal = Dim.margin)) {
            if (recovery != null) {
                Label(title(recovery.first.item) ?: "Interrupted import", Type.book, lines = 3)
                Label("An import stopped after saving one place. Following is paused. Finish the import on the original device or end it here to keep both current Pagehound places.", modifier = Modifier.padding(vertical = 12.dp))
                for (edition in listOf(recovery.first, recovery.second)) {
                    Section(if (edition.kind == "audio") "Listening" else "Reading")
                    Label(importPlace(edition.confirmed.obj("place")))
                }
                error?.let { Label(it, Type.strong) }
                SrButton("Keep both places and end import", { choose(false) }, Modifier.fillMaxWidth().padding(top = 18.dp), enabled = !busy)
                SrButton("Decide later", ::close, Modifier.fillMaxWidth().padding(top = 12.dp), enabled = !busy)
            } else if (position != null || edit != null) {
                Label(position?.title ?: edit?.let { title(it.item) } ?: "Library change", Type.book, lines = 3)
                if (position != null) {
                    Section(if (listener) "Pagehound" else "This device"); Label(position.device, lines = 4)
                    Section(if (listener) "Listening app" else "Pagehound"); Label(position.server, lines = 4)
                    if (changedPair) Label("The editions changed. This place can’t be applied to a different match.",
                        modifier = Modifier.padding(top = 12.dp))
                } else if (unavailable || release) {
                    Label(if (edit?.kind == "progress") "Pagehound couldn’t confirm this progress change. Check the saved places before choosing again."
                        else if (staleAudience) "The library changed. Discard this request and review the edition before making a new change."
                        else if (release) "The import changed. Discard this request and check the current places again."
                        else "This edition is no longer available for this change. Discarding it removes the unsent change from this device.",
                        modifier = Modifier.padding(top = 12.dp))
                } else if (edit?.kind == "rating") {
                    fun score(n: Long) = if (n in 1..5) "$n of 5" else "Unrated"
                    Section("This device"); Label(score(edit.body.long("stars")))
                    Section("Pagehound"); Label(score(other?.long("rating") ?: 0))
                } else if (edit?.kind == "import") {
                    Section("This device"); Label(importPlace(edit.body))
                    Section("Pagehound"); Label(importPlace(other?.obj("place")))
                    Label("Choosing this device replaces the Pagehound place. Both editions keep their own places until review is complete.",
                        modifier = Modifier.padding(top = 12.dp))
                } else if (edit != null) {
                    Label("Your ${changeName(edit.kind)} couldn’t be applied. Keep the current Pagehound version or try your change again.", modifier = Modifier.padding(vertical = 12.dp))
                }
                error?.let { Label(it, Type.strong) }
                if (!unavailable && !release) {
                    val local = when {
                        listener -> "Keep Pagehound"
                        position != null || edit?.kind in setOf("rating", "import") -> "Use this device"
                        else -> "Retry my change"
                    }
                    SrButton(local, { choose(true) }, Modifier.fillMaxWidth().padding(top = 18.dp), enabled = !busy)
                }
                SrButton(when {
                    listener -> "Use listening app"
                    unavailable || release -> "Discard unsent change"
                    else -> "Use Pagehound"
                }, { choose(false) }, Modifier.fillMaxWidth().padding(top = 12.dp), enabled = !busy)
                SrButton("Decide later", ::close, Modifier.fillMaxWidth().padding(top = 12.dp), enabled = !busy)
            } else {
                for (hold in interrupted) {
                    TaskRow(ShelfTask(title(hold.first.item) ?: "Book", "Interrupted import") { selected = "import:" + hold.id })
                }
                for (place in conflicts) TaskRow(ShelfTask(place.title, if (place.audio) "Listening position" else "Reading position") { selected = place.id })
                for (change in pending.filterNot { it.kind == "place" && conflicts.any { p -> !p.held && p.item == it.item } }) {
                    val status = if (change.error == null) "Waiting for sync" else "Needs review"
                    TaskRow(ShelfTask(title(change.item) ?: "Library", "${changeName(change.kind)} · $status",
                        if (change.error != null) ({ selected = change.id }) else null))
                }
                if (pending.isEmpty() && conflicts.isEmpty() && interrupted.isEmpty()) Label("No changes waiting for review.")
                else SrButton("Sync now", { scope.launch { app.library.syncNow() } }, Modifier.padding(top = 20.dp))
            }
        }
    }
}

private fun importPlace(place: kotlinx.serialization.json.JsonObject?): String = when {
    place == null -> "Unavailable"
    place.bool("finished") -> "Finished"
    place.obj("anchor")?.str("quote")?.isNotBlank() == true -> place.obj("anchor")!!.str("quote").take(120)
    place.num("seconds") > 0 -> place.num("seconds").toLong().let { "${it / 60} min ${it % 60} sec" }
    place.long("spine") > 0 || place.long("paragraph") > 0 -> "Section ${place.long("spine") + 1} · paragraph ${place.long("paragraph") + 1}"
    else -> "Beginning"
}

private fun changeName(kind: String) = when (kind) {
    "place", "progress", "import", "resolve" -> "saved place"
    "unbookmark" -> "bookmark removal"
    "separate", "join" -> "edition change"
    "finishPreference", "follow" -> "reading preference"
    "analysis" -> "analysis request"
    else -> kind
}

@Composable
internal fun DiscardReview(app: AppContainer, back: () -> Unit, done: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    fun leave(discard: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                if (!discard) app.library.syncNow()
                if (app.hosted.signOut(discard)) done() else error = true
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }
    BackHandler { if (!busy) back() }
    Column(Modifier.fillMaxSize()) {
        ScreenHeader("Sign out", { if (!busy) back() })
        PagedColumn(Modifier.padding(horizontal = Dim.margin)) {
            Label("Unsynced changes", Type.book)
            Label("Discarding removes unsent places, ratings, bookmarks and other Pagehound changes from this device. You can’t undo this.", modifier = Modifier.padding(vertical = 16.dp))
            if (error) Label("Some changes are still on this device. Check your connection or review them first.", Type.strong)
            SrButton(if (busy) "Working…" else "Sync first", { leave(false) }, Modifier.fillMaxWidth(), enabled = !busy, primary = true)
            SrButton("Cancel", back, Modifier.fillMaxWidth().padding(top = 12.dp), enabled = !busy)
            SrButton("Discard changes and sign out", { leave(true) }, Modifier.fillMaxWidth().padding(top = 12.dp), enabled = !busy)
        }
    }
}
