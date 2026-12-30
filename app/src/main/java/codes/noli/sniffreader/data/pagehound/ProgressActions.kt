package codes.noli.sniffreader.data.pagehound

import codes.noli.sniffreader.domain.ListeningRules
import codes.noli.sniffreader.domain.ListeningState
import codes.noli.sniffreader.domain.ProgressRules
import codes.noli.sniffreader.domain.ProgressState
import codes.noli.sniffreader.domain.ReadStatus
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun JsonObject.supportsProgress() = this["progressActionsV1"] == JsonPrimitive(true)

enum class ProgressAction(val wire: String) { FINISH("finish"), UNFINISHED("unfinished"), RESET("reset") }
enum class ProgressScope { EBOOK, AUDIOBOOK, BOTH }

/** A choice is valid only for the account, editions and positions that were shown. */
internal data class ProgressEdition(
    val item: String, val generation: String, val status: ReadStatus, val localRevision: Long,
    val revision: Long? = null, val pairRevision: Long = 0, val supported: Boolean = true,
) {
    val hosted get() = revision != null
}

@ConsistentCopyVisibility
data class ProgressOptions internal constructor(
    val book: Long, internal val key: String, internal val login: String?, internal val recording: String?,
    internal val page: ProgressEdition?, internal val audio: ProgressEdition?,
    internal val pendingListen: String? = null, internal val acceptedListen: String? = null,
) {
    // A mixed link exists on this device only. The server cannot commit both halves.
    private val paired get() = page != null && audio != null && page.hosted == audio.hosted
    internal val legacy get() = page?.supported == false || audio?.supported == false

    fun choices(): List<ProgressChoice> = buildList {
        fun offer(scope: ProgressScope, vararg formats: ProgressEdition) {
            val finished = formats.first().status == ReadStatus.FINISHED
            if (formats.all { it.supported && (it.status == ReadStatus.FINISHED) == finished }) {
                add(ProgressChoice(this@ProgressOptions, scope, if (finished) ProgressAction.UNFINISHED else ProgressAction.FINISH))
            }
            if (formats.any { it.status != ReadStatus.NOT_STARTED })
                add(ProgressChoice(this@ProgressOptions, scope, ProgressAction.RESET))
        }
        if (!paired || !legacy) {
            if (page != null) offer(ProgressScope.EBOOK, page)
            if (audio != null) offer(ProgressScope.AUDIOBOOK, audio)
        }
        if (paired) offer(ProgressScope.BOTH, checkNotNull(page), checkNotNull(audio))
    }
}

@ConsistentCopyVisibility
data class ProgressChoice internal constructor(
    val shown: ProgressOptions, val scope: ProgressScope, val action: ProgressAction,
) {
    internal val page get() = shown.page.takeUnless { scope == ProgressScope.AUDIOBOOK }
    internal val audio get() = shown.audio.takeUnless { scope == ProgressScope.EBOOK }
    internal val hosted get() = (page ?: audio)?.hosted == true

    /** While a reset question is open the server may acknowledge the exact listen
     * that produced it. A new device position, generation, pair or local edit still
     * invalidates the question, even if the two positions happen to look the same. */
    internal fun current(options: ProgressOptions?): ProgressChoice? {
        if (options == null) return null
        val expected = if (shown.pendingListen != null && shown.pendingListen == options.acceptedListen)
            shown.copy(
                pendingListen = null, acceptedListen = options.acceptedListen,
                page = shown.page?.copy(revision = options.page?.revision),
                audio = shown.audio?.copy(revision = options.audio?.revision),
            ) else shown
        if (expected != options) return null
        return copy(shown = options).takeIf { it in options.choices() }
    }
}

/** Only the final player save may refresh the choice. Read both editions on
 * either side of that write inside its Room transaction, including any follow. */
internal class ProgressCheckpoint(private val choice: ProgressChoice) {
    var saved: ProgressChoice? = null
        private set
    var finishedNaturally: Boolean = false
        private set

    suspend fun record(positions: NativePositions, write: suspend () -> ListeningState): ListeningState {
        val book = choice.shown.book
        val before = choice.current(positions.progressOptions(book))
        val result = write()
        if (before != null) {
            val after = positions.progressOptions(book)
            val expected = before.shown
            // The write can only move local positions and enqueue a new listen.
            fun ProgressEdition.at(state: ProgressEdition) = copy(status = state.status, localRevision = state.localRevision)
            if (after != null && after.audio?.localRevision == result.localRevision &&
                expected.copy(
                    page = expected.page?.let { it.at(after.page ?: return result) },
                    audio = expected.audio?.let { it.at(after.audio ?: return result) },
                    pendingListen = after.pendingListen,
                ) == after) {
                saved = after.choices().singleOrNull { it.scope == choice.scope && it.action == choice.action }
                // A final second in the credits can itself complete the request.
                // Only the exact selected editions count. Never mark a remaining
                // companion automatically or turn a finish into an unfinish.
                finishedNaturally = choice.action == ProgressAction.FINISH &&
                    result.status == ReadStatus.FINISHED &&
                    (choice.page == null || after.page?.status == ReadStatus.FINISHED) &&
                    (choice.audio == null || after.audio?.status == ReadStatus.FINISHED)
            }
        }
        return result
    }
}

/** Folder and retained editions have independent places. A mark is not a visit to the end. */
internal fun ProgressState.mark(action: ProgressAction): ProgressState {
    if (action == ProgressAction.RESET) return ProgressRules.markUnread(this).copy(baseline = null)
    val complete = action == ProgressAction.FINISH
    // A retained copy may have only a legacy pointer, or a reset awaiting import.
    val pointer = baseline.takeUnless { markPending && status == ReadStatus.NOT_STARTED }
    val here = locatorJson != null || totalProgression > 0 && totalProgression < 1 || pointer != null
    return copy(
        status = if (complete) ReadStatus.FINISHED else if (here) ReadStatus.READING else ReadStatus.NOT_STARTED,
        baseline = pointer, finishedAt = null, localRevision = localRevision + 1, dirty = true, markPending = true,
    )
}

internal fun ListeningState.mark(action: ProgressAction): ListeningState {
    if (action == ProgressAction.RESET) return ListeningRules.markUnread(this)
    val complete = action == ProgressAction.FINISH
    return copy(
        status = if (complete) ReadStatus.FINISHED else if ((seconds ?: 0.0) > 0) ReadStatus.READING else ReadStatus.NOT_STARTED,
        finishedAt = null, wasFinished = false, localRevision = localRevision + 1, dirty = true, markPending = true,
    )
}
