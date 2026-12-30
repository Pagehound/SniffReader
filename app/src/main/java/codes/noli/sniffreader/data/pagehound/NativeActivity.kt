package codes.noli.sniffreader.data.pagehound

import codes.noli.sniffreader.data.SyncResult
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.domain.WaveformNews
import codes.noli.sniffreader.domain.WaveformRetry
import codes.noli.sniffreader.domain.WaveformStatus
import codes.noli.sniffreader.domain.WaveformWork
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * What Pagehound says about the waveforms it's drawing, asked for only while a screen in front wants to know. However
 * many screens there are, there's one request. A finished waveform arrives with the next ordinary sync, begun here
 * when the server has more of them than the shelf.
 */
class NativeActivity(
    private val db: SniffDb,
    private val client: PagehoundClient,
    private val scope: CoroutineScope,
    private val online: Flow<Boolean>,
    private val lastSync: suspend () -> Long?,
    private val sync: suspend (binding: String) -> SyncResult,
    private val now: () -> Long = System::currentTimeMillis,
    /** Between two requests. The server suggests five to ten seconds, and e-ink likes the longer. */
    private val tick: Long = 10_000L,
) : WaveformNews {
    companion object {
        /** Null from a server that doesn't draw them yet. */
        internal fun status(reply: JsonObject): WaveformStatus? {
            val w = reply.obj("waveforms") ?: return null
            fun count(key: String) = w.integer(key).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            fun ids(key: String) = w.strings(key).also { if ((w[key] as? JsonArray)?.size != it.size) invalidReply() }
            val current = (w["current"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            return WaveformStatus(count("ready"), count("total"), count("waiting"), current,
                w.str("secondsLeft").toLongOrNull()?.coerceAtLeast(0), w.bool("resting"),
                w.array("failed").associate { it.text("item") to it.integer("retryAt") }, ids("retrying"), ids("unavailable").toSet())
        }
    }

    private data class Login(val session: PagehoundSession?, val online: Boolean) {
        val key get() = session?.takeIf { online && !it.expired }?.let { Triple(it.login, it.binding, it.privateLibrariesV1) }
    }
    private class Holder(val recording: String?)
    /** The recordings in the catalog with their versions, and those whose waveform it has. */
    private data class Shelf(val recordings: Set<Pair<String, String>>, val measured: Set<String>)
    /** The shelf lacks a waveform. The same one isn't looked for twice. */
    private data class Behind(val ready: Int, val shelf: Shelf, val left: Set<String>, val urgent: Boolean) {
        val same get() = Triple(ready, shelf, left)
    }

    private val minute = tick * 6
    private val state = MutableStateFlow<WaveformStatus?>(null)
    override val status: StateFlow<WaveformStatus?> = state
    override val retry = MutableStateFlow<WaveformRetry?>(null)
    private val holders = MutableStateFlow(emptySet<Holder>())
    private val attempts = AtomicInteger()
    private val asked = Channel<Unit>(Channel.CONFLATED)
    /** Requests are numbered. The last one that began, and the last one that was answered. */
    private val began = MutableStateFlow(0)
    private val answered = MutableStateFlow(0)

    init {
        scope.launch(Dispatchers.IO) {
            var last: Any? = null
            combine(client.session, online, ::Login).distinctUntilChanged { a, b -> a.key == b.key }.collectLatest { login ->
                if (login.key == null || login.key != last) {
                    state.value = null
                    retry.value = null
                }
                last = login.key
                val s = login.session?.takeIf { login.key != null } ?: return@collectLatest
                holders.map { it.isNotEmpty() }.distinctUntilChanged().collectLatest { held ->
                    try {
                        if (held) run(s)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        SrLog.w("pagehound", "waveform progress stopped until the next screen", e)
                    }
                }
            }
        }
    }

    override suspend fun watch(recording: String?) {
        val holder = Holder(recording)
        holders.update { it + holder }
        asked.trySend(Unit)
        try { awaitCancellation() } finally { holders.update { it - holder } }
    }

    override fun tryAgain(recording: String) {
        val before = retry.value
        val mine = attempts.incrementAndGet()
        if (before?.busy == true || !retry.compareAndSet(before, WaveformRetry(recording, attempt = mine))) return
        fun change(to: (WaveformRetry) -> WaveformRetry?) = retry.update { if (it?.attempt == mine) to(it) else it }
        scope.launch(Dispatchers.IO) {
            val s = client.current()?.takeIf { it.canRetryWaveforms } ?: return@launch change { null }
            // She may have signed out and in again since she asked.
            if (retry.value?.attempt != mine) return@launch
            val lost = try {
                !client.request(s, "/v1/manage", buildJsonObject {
                    put("area", "activity")
                    put("action", "retry-waveforms")
                    if (recording != WaveformWork.ALL) put("values", buildJsonObject { put("item", recording) })
                }).bool("changed")
            } catch (_: IOException) {
                true
            }
            val last = began.value
            change { it.copy(lost = lost) }
            asked.trySend(Unit)
            // It may have arrived without an answer. Not again before a later request has said so.
            combine(answered, retry) { number, now -> number > last || now?.attempt != mine }.first { it }
            change { it.copy(busy = false) }
        }
    }

    private suspend fun run(s: PagehoundSession) = coroutineScope {
        val shelf = MutableStateFlow<Shelf?>(null)
        launch {
            db.pagehound().observeEntries(s.binding).collect { all ->
                val audio = all.filter { it.kind == "audio" }.map { it.confirmed }
                shelf.value = Shelf(audio.mapTo(mutableSetOf()) { it.str("id") to it.str("generation") },
                    audio.filter { it.str("waveform").isNotBlank() }.mapTo(mutableSetOf()) { it.str("id") })
            }
        }
        val behind = MutableStateFlow<Behind?>(null)
        val answers = MutableStateFlow(0)
        launch { follow(shelf, behind, answers) }
        launch { refresh(s, behind) }
        poll(s, shelf, answers)
    }

    private suspend fun poll(s: PagehoundSession, shelf: StateFlow<Shelf?>, answers: MutableStateFlow<Int>) {
        var pause = tick
        while (true) {
            asked.tryReceive()
            val number = began.value + 1
            began.value = number
            val before = shelf.value?.recordings
            val next = try {
                status(client.request(s, "/v1/activity"))
            } catch (e: IOException) {
                if (e is PagehoundError && e.code in setOf(0, 401, 403, 404, 405)) null
                else {
                    // One lost request doesn't take away what's on the screen.
                    withTimeoutOrNull(pause) { asked.receive() }
                    pause = (pause * 2).coerceAtMost(minute)
                    continue
                }
            }
            pause = tick
            state.value = next
            answered.value = number
            answers.value++
            when {
                next == null -> asked.receive()
                // For one that's too long there's nothing to wait for, unless it's replaced.
                next.settled || holders.value.all { it.recording in next.unavailable } -> {
                    coroutineScope {
                        val changed = launch {
                            val known = before ?: shelf.filterNotNull().first().recordings
                            shelf.first { it != null && it.recordings != known }
                        }
                        select { asked.onReceive {}; changed.onJoin {} }
                        changed.cancel()
                    }
                }
                else -> withTimeoutOrNull(tick) { asked.receive() }
            }
        }
    }

    private suspend fun follow(shelf: StateFlow<Shelf?>, behind: MutableStateFlow<Behind?>, answers: StateFlow<Int>) {
        val drawn = mutableSetOf<String>()
        combine(state, shelf, holders, answers) { status, shelf, holders, answers ->
            if (status == null || shelf == null || answers == 0) return@combine null
            status.current?.let(drawn::add)
            // One that a screen waits for was being drawn and no longer is.
            val left = holders.mapNotNull { it.recording }.filterTo(mutableSetOf()) {
                it in drawn && it != status.current && it !in shelf.measured && it !in status.failed && it !in status.unavailable
            }
            if (status.ready <= shelf.measured.size && left.isEmpty()) null
            else Behind(status.ready, shelf, left, urgent = answers == 1 || status.waiting == 0 || left.isNotEmpty())
        }.collect { behind.value = it }
    }

    private suspend fun refresh(s: PagehoundSession, behind: StateFlow<Behind?>) {
        var done: Any? = null
        var pause = tick
        while (true) {
            val b = behind.first { it != null && it.same != done }!!
            val wait = if (b.urgent) 0 else (lastSync() ?: 0) + minute - now()
            if (wait > 0) {
                // Another sync may bring it first.
                withTimeoutOrNull(wait.coerceAtMost(minute)) { behind.first { it != b } }
                continue
            }
            // The waveform it brings may close the last screen that waited. The sync still has to finish.
            when (scope.async { sync(s.binding) }.await()) {
                SyncResult.OK -> { done = b.same; pause = tick }
                SyncResult.SIGN_IN_AGAIN, SyncResult.SIGNED_OUT -> return
                else -> { delay(pause); pause = (pause * 2).coerceAtMost(minute) }
            }
        }
    }
}

internal val PagehoundSession.canRetryWaveforms get() = analyze && nativeManage && !expired
