package codes.noli.sniffreader.domain

/** One KOSync record, as the server returned it. */
@kotlinx.serialization.Serializable data class ServerRecord(val progress: String, val percentage: Double, val timestamp: Long?, val deviceId: String?)

/** Everything we know about one book's progress. */
data class ProgressState(
    val locatorJson: String? = null,
    /** Which spine entry the local position is in: 1-based, linear="no" items included, as in DocFragment[N]. */
    val spineIndex: Int? = null,
    val totalProgression: Double = 0.0,
    val status: ReadStatus = ReadStatus.NOT_STARTED,
    val finishedAt: Long? = null,
    val dirty: Boolean = false,
    val markPending: Boolean = false,
    val localRevision: Long = 0,
    val hydrated: Boolean = false,
    /** The last server copy we agreed with. */
    val baseline: ServerRecord? = null,
    /** A server copy she still has to say yes or no to. Blocks pushing. */
    val conflict: ServerRecord? = null,
)

/** Which row of the plan's table matched, what the state becomes, and whether to push now. */
data class GetResult(val row: Int, val state: ProgressState, val push: Boolean)

data class PushPayload(val progress: String, val percentage: Double)

object ProgressRules {
    const val FINISHED_AT = 0.99 // CWA marks a book finished from here up.
    const val READING_CAP = 0.98

    fun statusFor(percentage: Double) = when {
        percentage >= FINISHED_AT -> ReadStatus.FINISHED
        percentage > 0 -> ReadStatus.READING
        else -> ReadStatus.NOT_STARTED
    }

    /**
     * A record counts as changed only if another device wrote it and the position differs from the baseline.
     * The timestamp is left out on purpose: CWA's is wrong by hours, and a fix there must not look like a change.
     */
    fun serverChanged(baseline: ServerRecord?, server: ServerRecord, ourDeviceId: String): Boolean =
        server.deviceId != ourDeviceId &&
            (baseline == null || baseline.progress != server.progress || baseline.percentage != server.percentage)

    /** The plan's table, top to bottom. [server] is null when CWA has no record. Only call this for a successful GET. */
    fun applyGet(state: ProgressState, server: ServerRecord?, ourDeviceId: String): GetResult {
        val s = state.copy(hydrated = true)
        return when {
            s.markPending -> GetResult(1, s.copy(baseline = server, conflict = null), push = true)
            // Without a place of her own, the baseline is the only copy of where she was. A server that lost its records must not take it.
            server == null -> GetResult(2, s.copy(baseline = if (s.locatorJson == null) s.baseline else null, conflict = null), push = s.dirty)
            s.locatorJson == null -> GetResult(3, adopt(s, server), push = false)
            !serverChanged(s.baseline, server, ourDeviceId) ->
                GetResult(4, s.copy(baseline = server, conflict = null), push = s.dirty)
            else -> GetResult(5, s.copy(conflict = server), push = false)
        }
    }

    /**
     * Takes the server's position. The book then opens at the baseline, because there is no local position. A move counts
     * as a change, so a sync that's still working from before it leaves the book alone.
     */
    fun adopt(state: ProgressState, server: ServerRecord): ProgressState {
        val status = statusFor(server.percentage)
        // The same percentage can still be another spot.
        val moves = state.locatorJson != null || state.status != status || state.totalProgression != server.percentage || state.baseline?.progress != server.progress
        return state.copy(
            locatorJson = null,
            spineIndex = null,
            totalProgression = server.percentage,
            status = status,
            finishedAt = state.finishedAt.takeIf { status == ReadStatus.FINISHED },
            dirty = false,
            localRevision = if (moves) state.localRevision + 1 else state.localRevision,
            baseline = server,
            conflict = null,
        )
    }

    // ---- what she does herself ----

    /** A direct turn supersedes a manual finish. Folder and retained editions
     * keep that mark locally without a finish time. A natural finish has a time,
     * and opening at the saved locator or following the player is not a turn. */
    fun turned(state: ProgressState, place: Place): ProgressState {
        val moved = localSave(state, place)
        return if (moved != state && state.markPending && state.finishedAt == null && state.status == ReadStatus.FINISHED)
            moved.copy(status = ReadStatus.READING, markPending = false) else moved
    }

    /** A position update alone keeps completion. The page that's already saved changes nothing. */
    fun localSave(state: ProgressState, place: Place): ProgressState {
        val moved = state.copy(
            locatorJson = place.locatorJson,
            spineIndex = place.spineIndex,
            totalProgression = place.totalProgression,
            status = if (state.status == ReadStatus.NOT_STARTED) ReadStatus.READING else state.status,
        )
        return if (moved == state) state else moved.copy(dirty = true, localRevision = state.localRevision + 1)
    }

    /** [explicit]: she tapped Mark finished, which wins over whatever the server has. The Finished screen doesn't. */
    fun finish(state: ProgressState, now: Long, explicit: Boolean): ProgressState = state.copy(
        status = ReadStatus.FINISHED,
        totalProgression = 1.0,
        finishedAt = now,
        dirty = true,
        markPending = explicit || state.markPending,
        conflict = if (explicit) null else state.conflict,
        localRevision = state.localRevision + 1,
    )

    fun markUnread(state: ProgressState): ProgressState = state.copy(
        locatorJson = null,
        spineIndex = null,
        status = ReadStatus.NOT_STARTED,
        totalProgression = 0.0,
        finishedAt = null,
        dirty = true,
        markPending = true,
        conflict = null,
        localRevision = state.localRevision + 1,
    )

    /** She answered No to the server copy [shown]: her own place stays, and gets sent. */
    fun keepLocal(state: ProgressState, shown: ServerRecord): ProgressState =
        state.copy(baseline = shown, conflict = null, dirty = true, localRevision = state.localRevision + 1)

    /**
     * `/opds/readbooks` says she finished this book. Ignored when there's unsent local state or a local
     * position: then the conflict prompt decides, not the sync.
     */
    fun importFinished(state: ProgressState): ProgressState =
        if (state.dirty || state.markPending || state.locatorJson != null || state.status == ReadStatus.FINISHED) state
        else state.copy(status = ReadStatus.FINISHED, totalProgression = 1.0)

    /**
     * She has heard the book to the end on another device. That only counts for one she hasn't begun here, and it's no
     * mark: a place the Calibre server has wins (rows 2 and 3).
     */
    fun finishHeard(state: ProgressState): ProgressState =
        if (state.status != ReadStatus.NOT_STARTED || state.locatorJson != null || state.markPending) state
        else state.copy(status = ReadStatus.FINISHED, totalProgression = 1.0, dirty = true, localRevision = state.localRevision + 1)

    /** What to send, from [ProgressState.status]. */
    fun payload(state: ProgressState, lastSpineIndex: Int): PushPayload? = when (state.status) {
        ReadStatus.FINISHED -> PushPayload("/body/DocFragment[$lastSpineIndex]", 1.0)
        ReadStatus.NOT_STARTED -> PushPayload("/body/DocFragment[1]", 0.0)
        ReadStatus.READING -> state.spineIndex?.let {
            PushPayload("/body/DocFragment[$it]", state.totalProgression.coerceIn(0.0, READING_CAP))
        }
    }

    /** After a successful PUT of [sent]. Anything saved since then stays dirty and is pushed next time. */
    fun afterPush(now: ProgressState, sentRevision: Long, sent: ServerRecord): ProgressState {
        val same = now.localRevision == sentRevision
        return now.copy(
            baseline = sent,
            dirty = if (same) false else now.dirty,
            markPending = if (same) false else now.markPending,
        )
    }
}
