package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.AudioDao
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.HeardEntity
import codes.noli.sniffreader.data.local.LibraryDao
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.target
import codes.noli.sniffreader.data.pagehound.NativeMaps
import codes.noli.sniffreader.data.pagehound.deviceOwned
import codes.noli.sniffreader.domain.Analysis
import codes.noli.sniffreader.domain.AnalysisAction
import codes.noli.sniffreader.domain.AnalysisMode
import codes.noli.sniffreader.domain.AnalysisStage
import codes.noli.sniffreader.domain.AnalysisTarget
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.Piece
import codes.noli.sniffreader.domain.Pieces
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.Spoken
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.runningReduce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

data class RunningAnalysis(val title: String, val analysis: Analysis)
data class AnalysisPower(val pluggedIn: Boolean, val allowOnBattery: Boolean) {
    val permitsVerification get() = pluggedIn || allowOnBattery
}

/**
 * Listens to whole recordings beforehand and keeps which word is spoken when. After that, finding a place
 * and reading along need almost no listening. A light round over each book first, then all the rest on a charger.
 */
class Ahead(
    private val dao: LibraryDao,
    private val audio: AudioDao,
    private val accounts: AccountStore,
    private val ears: Ears,
    private val texts: Texts,
    private val places: suspend () -> Places,
    /** Is a page on the screen, or the voice on? Then the ear is hers. */
    private val isBusy: () -> Boolean,
    private val together: Together,
    private val now: () -> Long = System::currentTimeMillis,
) {
    var native: NativeMaps? = null

    /** HERS: she needs the ear. TIME: there's more to do. */
    enum class End { DONE, TIME, HERS }
    /** [saved]: how many pieces. */
    data class Run(val end: End, val saved: Int)

    private val _active = MutableStateFlow<RunningAnalysis?>(null)
    val active = _active.asStateFlow()

    suspend fun change(t: AnalysisTarget, action: AnalysisAction): Boolean {
        if (accounts.current()?.key != t.accountKey) return false
        val r = audio.recording(t.accountKey, t.itemId) ?: return false
        if (r.target != t || !native.deviceOwned(r)) return false
        val mode = when (action) {
            AnalysisAction.PAUSE -> AnalysisMode.PAUSED
            AnalysisAction.CANCEL -> AnalysisMode.CANCELED
            else -> AnalysisMode.REQUESTED
        }
        if (!audio.changeAnalysis(t, mode, retry = action == AnalysisAction.RETRY)) return false
        _active.update { it?.takeUnless { run -> run.analysis.target == t } }
        return true
    }

    /** A recording that's due, and what's known about its pieces. */
    private class Due(val r: RecordingEntity, val of: String, val pieces: List<Piece>, val done: Set<Int>, val from: Double, val total: Int, val saved: Int)

    /** All recordings whose turn it may be, the last used first. */
    private suspend fun recordings(): List<Due> {
        val key = accounts.current()?.key ?: return emptyList()
        if (places() == Places.APART) return emptyList()
        val heard = audio.states(key).associateBy { it.itemId }; val read = dao.states(key).associateBy { it.bookId }; val opened = dao.books(key).associate { it.bookId to (it.lastOpenedAt ?: 0L) }
        val here = dao.books(key).filter { it.downloadState == DownloadState.READY }.mapTo(HashSet()) { it.bookId }
        return audio.recordings(key).filter { r ->
            r.bookId > 0 && r.bookId in here && r.audio == DownloadState.READY && native.deviceOwned(r) && when (r.analysisMode) {
                AnalysisMode.REQUESTED -> r.proof != Proof.DIFFERENT
                AnalysisMode.AUTO -> r.proof == Proof.PROVEN && r.proofOf != null &&
                    (heard[r.itemId]?.status == ReadStatus.READING || read[r.bookId]?.status == ReadStatus.READING)
                else -> false
            }
        }.sortedWith(compareByDescending<RecordingEntity> { it.analysisMode == AnalysisMode.REQUESTED }
            .thenByDescending { maxOf(heard[it.itemId]?.lastListenedAt ?: 0L, opened[it.bookId] ?: 0L) })
            .map { r ->
                val rows = r.proofOf?.let { audio.pieces(key, r.itemId, it) }.orEmpty()
                val lost = rows.filter { it.piece < 0 }.map { -it.piece - 1 }.toSet()
                val pieces = Pieces.of(AudioText.files(r.files))
                Due(r, r.proofOf.orEmpty(), pieces.filter { it.file !in lost }, rows.filter { it.isDone || it.tries >= TRIES }.mapTo(HashSet()) { it.piece },
                    heard[r.itemId]?.seconds ?: 0.0, pieces.size, rows.count { it.isDone })
            }
    }

    /** Is there anything to do, now or on a charger? */
    suspend fun isDue(whole: Boolean): Boolean = recordings().any { Pieces.due(it.pieces, it.done, whole, 0.0).isNotEmpty() }

    /** [AheadJobs] serializes runs and cancels on a change of power, including during the initial match. */
    suspend fun run(ms: Long, onCharger: Boolean, onBegin: suspend () -> Unit = {}): Run {
        val until = now() + ms; var saved = 0; val skipped = HashSet<Pair<String, Boolean>>()
        var started = false
        try {
            while (true) {
                // After each book it looks again: something else may be more urgent by now.
                val all = recordings()
                val (due, whole, pieces) = listOf(false, true).filter { !it || onCharger }.firstNotNullOfOrNull { whole ->
                    all.filter { it.r.itemId to whole !in skipped }.firstNotNullOfOrNull { d -> Pieces.due(d.pieces, d.done, whole, d.from).takeIf { it.isNotEmpty() }?.let { Triple(d, whole, it) } }
                } ?: return Run(End.DONE, saved)
                if (isBusy()) return Run(End.HERS, saved)
                if (now() >= until) return Run(End.TIME, saved)
                // Even the first match can decode several samples without saving a piece.
                if (!started) { onBegin(); started = true }
                val r = due.r
                if (r.proof == Proof.UNKNOWN) {
                    _active.value = RunningAnalysis(r.title, Analysis(r.target, AnalysisStage.CHECKING, 0))
                    val proven = together.proveLocal(r, gentle = !onCharger) {
                        !isBusy() && _active.value?.analysis?.target == r.target && native.deviceOwned(r) &&
                            audio.recording(r.accountKey, r.itemId)?.let { it.target == r.target && it.audio == DownloadState.READY } == true
                    }
                    _active.value = null
                    if (proven == null) {
                        // She may have paused just this pair during the check. Other books still get a turn.
                        if (audio.recording(r.accountKey, r.itemId)?.target != r.target) continue
                        return Run(End.HERS, saved)
                    }
                    if (!proven) audio.changeAnalysis(r.target, AnalysisMode.FAILED)
                    continue // Read the new proof and checksum before the first piece.
                }
                val began = saved; val from = now()
                fun running() = RunningAnalysis(r.title, Analysis(r.target, AnalysisStage.RUNNING, (due.saved + saved - began) * 100 / due.total))
                _active.value = running()
                val end = listen(due, pieces, until, gentle = !onCharger) {
                    saved++
                    _active.update { if (it == null) null else running() }
                }
                _active.value = null
                SrLog.i("ahead", "recording ${due.r.itemId.take(8)}: ${saved - began} of ${pieces.size} pieces in ${(now() - from) / 1000} s, ${end ?: "done"}")
                if (end != null) return Run(end, saved)
                if (saved == began) skipped += due.r.itemId to whole // Nothing came of it. Not again in this run.
            }
        } finally {
            _active.value = null
            withContext(NonCancellable) { ears.rest() }
        }
    }

    /** Null: it's through, or it can't go on with this recording. */
    private suspend fun listen(due: Due, pieces: List<Piece>, until: Long, gentle: Boolean, saved: () -> Unit): End? {
        val r = due.r; val key = r.accountKey; val known = sortedMapOf<Int, List<Spoken>>()
        for (h in audio.heard(key, r.itemId, due.of)) due.pieces.getOrNull(due.pieces.binarySearchBy(h.piece) { it.number })?.let { known[h.piece] = Pieces.unpack(it, h.words!!) }
        val tries = audio.pieces(key, r.itemId, due.of).associate { it.piece to it.tries }
        var inARow = ArrayList<Piece>(); val lost = HashSet<Int>()
        for (p in pieces) {
            if (p.file in lost) continue
            if (isBusy()) return End.HERS
            if (now() >= until) return End.TIME
            if (places() == Places.APART || _active.value == null || !native.deviceOwned(r)) return null
            val before = tries[p.number] ?: 0
            // Begun, before anything can go wrong with it. If the app dies in there, it's tried once more, and then no more.
            if (!audio.saveHeard(HeardEntity(key, r.itemId, due.of, p.number, before + 1, null), r.target)) return null
            suspend fun takeBack() = withContext(NonCancellable) {
                if (before == 0) audio.deletePiece(key, r.itemId, due.of, p.number)
                else audio.undoRetry(key, r.itemId, due.of, p.number)
            }
            var isOver = false
            try {
                val heard = ears.ahead(r, p.at, p.seconds, gentle) ?: return End.HERS
                // The text isn't held while it listens. So it may be another one by now.
                val found = texts.of(r.bookId) { words -> if (checksum(words, r) != due.of) null else words.text.find(heard) ?: near(known, p)?.let { words.text.find(heard, it) } ?: emptyList() } ?: return null
                if (!native.deviceOwned(r)) return null
                if (!audio.saveHeard(HeardEntity(key, r.itemId, due.of, p.number, before + 1, Pieces.pack(p, found)), r.target)) return null
                isOver = true; saved(); inARow = ArrayList()
                if (found.isNotEmpty()) known[p.number] = found
            } catch (e: codes.noli.sniffreader.data.folder.AudioUnavailable) {
                audio.markUnavailable(key, r.itemId, e.current)
                return null // An interrupted attempt, even if the card vanished in the middle of a piece.
            } catch (e: IOException) {
                if (audio.recording(key, r.itemId)?.audio != DownloadState.READY) return null // It has just been removed.
                isOver = true; inARow += p
                SrLog.i("ahead", "recording ${r.itemId.take(8)}: piece ${p.number} can't be read: ${e.javaClass.simpleName}")
                if (inARow.any { it.file != p.file }) inARow = arrayListOf(p)
                if (inARow.size >= minOf(IN_A_ROW, due.pieces.count { it.file == p.file })) {
                    if (!audio.saveHeard(HeardEntity(key, r.itemId, due.of, -p.file - 1, 0, null), r.target)) return null
                    for (x in inARow) audio.deletePiece(key, r.itemId, due.of, x.number)
                    lost += p.file; inARow = ArrayList()
                }
            } finally { if (!isOver) takeBack() }
        }
        return null
    }

    /** Between the nearest pieces on either side, if both are near. */
    private fun near(known: java.util.SortedMap<Int, List<Spoken>>, p: Piece): IntRange? {
        val a = known.headMap(p.number).let { if (it.isEmpty()) null else it.getValue(it.lastKey()).last() }?.takeIf { p.at - it.at < NEAR } ?: return null
        val b = known.tailMap(p.number + 1).let { if (it.isEmpty()) null else it.getValue(it.firstKey()).first() }?.takeIf { it.at - p.at < NEAR } ?: return null
        return (a.word - 12..b.word + 12).takeIf { a.word < b.word }
    }

    companion object {
        const val TRIES = 2
        private const val IN_A_ROW = 3
        /** Seconds. */
        private const val NEAR = 300
    }
}

/**
 * Each job can only use the power budget its WorkManager constraint permits. The Gentle job
 * requires a healthy battery and can use four minutes in two hours, including the match check.
 */
class AheadJobs(
    private val ahead: Ahead,
    private val queue: WorkQueue,
    private val accounts: AccountStore,
    private val power: Flow<AnalysisPower>,
    /** When the last run on battery began. */
    private val last: suspend () -> Long,
    private val setLast: suspend (Long) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    val active get() = ahead.active
    private val one = Mutex()

    /** The first signal is also startup. Even unplugged with Off, clear old timers before the next charge. */
    suspend fun watchPower() {
        power.collect {
            if (!it.allowOnBattery) queue.cancelWaitingGentle()
            look()
        }
    }

    suspend fun change(t: AnalysisTarget, action: AnalysisAction) {
        if (ahead.change(t, action) && action != AnalysisAction.PAUSE && action != AnalysisAction.CANCEL) look(immediate = true)
    }

    /** Queues what's left to do. After a proof, a download, a follow, when the voice stops or she leaves a page, and at the start. */
    suspend fun look(immediate: Boolean = false) {
        val key = accounts.current()?.key ?: return
        if (power.first().allowOnBattery && ahead.isDue(whole = false)) {
            queue.ahead(key, onCharger = false, after = maxOf(if (immediate) 0L else SOON, left()))
        }
        // A timer of even one minute can wait an hour behind a closed Boox cover.
        // Make the successor eligible as soon as the current worker finishes.
        if (ahead.isDue(whole = true)) queue.ahead(key, onCharger = true, after = 0L)
    }

    /** A clock that was set back doesn't stop it for ever. */
    private suspend fun left(): Long = (last() + PAUSE - now()).takeIf { it <= PAUSE } ?: 0

    suspend fun run(onCharger: Boolean) {
        val supply = power.first()
        if (onCharger != supply.pluggedIn) {
            if (onCharger) look() // Unplugged at dispatch. Keep a job ready for the next charge.
            return
        }
        if (!onCharger && !supply.allowOnBattery) return
        // Plugging in can dispatch the charging job while Gentle is still releasing
        // the decoder. Wait for that cleanup here so Android needn't set a retry timer.
        val r = one.withLock { runIfAllowed(onCharger) }
        if (r == null) { look(); return }
        // When she needs the ear, her leaving queues it again.
        if (r.saved > 0 && (r.end == Ahead.End.TIME || r.end == Ahead.End.DONE)) look()
    }

    /** Recheck the budget and power after acquiring the lock. A change cancels even the first match. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun runIfAllowed(onCharger: Boolean): Ahead.Run? {
        if (!onCharger && left() > 0) return null
        return power.map { it.pluggedIn == onCharger && (onCharger || it.allowOnBattery) }
            // A reconnect during cleanup must qualify in a new job, never restart this one's timer.
            .runningReduce { allowed, now -> allowed && now }
            .distinctUntilChanged().mapLatest { allowed ->
                when {
                    !allowed -> null
                    onCharger -> ahead.run(ON_CHARGER, true)
                    else -> withTimeoutOrNull(ON_BATTERY) { ahead.run(ON_BATTERY, false) { setLast(now()) } }
                }
            }.first()
    }

    private companion object {
        const val SOON = 60_000L
        /** The system stops a job after 10 minutes. */
        const val ON_CHARGER = 8 * 60_000L
        const val ON_BATTERY = 4 * 60_000L
        const val PAUSE = 2 * 3_600_000L
    }
}
