package codes.noli.sniffreader.reader

import codes.noli.sniffreader.data.Arranged
import codes.noli.sniffreader.data.Followed
import codes.noli.sniffreader.data.Look
import codes.noli.sniffreader.data.Together
import codes.noli.sniffreader.domain.Follow
import codes.noli.sniffreader.domain.FollowedPages
import codes.noli.sniffreader.domain.FollowedVoice
import codes.noli.sniffreader.domain.Following
import codes.noli.sniffreader.domain.Known
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.ServerListening
import codes.noli.sniffreader.domain.Step
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What the reader says about the voice, over the bottom of the page. */
sealed interface VoiceLine {
    data object None : VoiceLine
    /** The page went to where she had listened. [was]: the chapter her own page is in. */
    data class Went(val was: String?) : VoiceLine
    /** Both have moved, or she wants to be asked. [at]: the chapter the audio is in. */
    data class Ask(val at: String?) : VoiceLine
    /** Her phone went on, and something was heard here too that it doesn't know. [at]: the chapter it's in, by what the book calls it. Null: that isn't known. */
    data class Elsewhere(val shown: ServerListening, val at: String?) : VoiceLine
    /** Listen from this page: it's being looked for. */
    data object Finding : VoiceLine
    /** It isn't read aloud, or it couldn't be found. */
    data class NotFound(val at: String?, val offline: Boolean = false, val folder: Boolean = false) : VoiceLine
}

/** What the voice is doing for the reader. The real one is [codes.noli.sniffreader.listen.Voice]. */
interface BookVoice : FollowedVoice {
    /** Is it on for this book? It's only off once its place is saved. */
    val on: Flow<Boolean>
    /** Is there a strip for it under the page, playing or not? That one asks about other devices itself. */
    val isThere: Boolean
    fun listen()
    /** Silent, and its place is saved. */
    suspend fun hush()
}

/**
 * The voice and the open book. When it opens, the page or the audio follows, or she's asked. While the voice reads, the
 * pages turn with it. All on the main thread; the slow parts are in [Together].
 */
class ReaderVoice(
    private val bookId: Long,
    private val together: Together,
    private val voice: BookVoice,
    /** Outlives the reader. */
    private val app: CoroutineScope,
    private val started: StateFlow<Boolean>,
    /** Page and audio are kept together, and proven to be the same text. */
    private val kept: Flow<Boolean>,
    /** May the page move? Not under Contents or while she changes the text. */
    private val isCovered: () -> Boolean,
    private val turned: () -> Unit,
    /** Does she want a bar beside the paragraph that's being read? */
    private val marks: Flow<Boolean>,
    /** Saves the page she has just turned to. */
    private val savePage: suspend () -> Unit,
    /** The name of the chapter a saved page is in, by what the book calls it. */
    private val chapterOf: (locatorJson: String) -> String?,
    /** And of a file of the book. */
    private val nameOf: (chapter: Int) -> String?,
    /** Is she asked about another device's page already, or was she, since she opened the book? */
    private val isAsked: () -> Boolean = { false },
    /** How long after a page she turned the audio goes along. */
    private val leadAfter: Long = 60_000,
    /** Book and Player already obtained the starting choice. Opening a reader alone cannot move either side. */
    private val explicit: Boolean = false,
) {
    private val _line = MutableStateFlow<VoiceLine>(VoiceLine.None)
    val line: StateFlow<VoiceLine> = _line
    private val _following = MutableStateFlow<Following?>(null)
    /** Null: the pages don't turn with the voice, because it's silent, or page and audio aren't kept together. */
    val following: StateFlow<Following?> = _following

    private val _chapter = MutableStateFlow<String?>(null)
    /** The chapter the voice is in, by what the book calls it. Null: not known yet. */
    val chapter: StateFlow<String?> = _chapter

    private var follow: Follow? = null
    private var finding: Job? = null
    private var jumping: Job? = null
    /** She has turned away from the voice's page. That holds through a dark screen and a pause, until she's back or asks for the voice here. */
    private var isAway = false
    private val turns = MutableStateFlow(0)
    /** The first word of the page the voice went to. Null when she has turned one since. */
    private var last: Int? = null
    private var map: Known? = null

    /** The table is pinned for the lifetime of this choice. A replacement requires a fresh start. */
    fun beginSession(cues: Known?) {
        map = cues
        isAway = false
        last = null
    }

    fun endSession() {
        map = null
        last = null
        _chapter.value = null
        _line.value = VoiceLine.None
        finding?.cancel()
        jumping?.cancel()
    }

    /** As long as [reading] is the one on the screen. */
    suspend fun run(reading: Reading): Unit = coroutineScope {
        // On their own: what they find moves the page, and that ends whatever only lasts as long as this one shows.
        if (!explicit) launch {
            reading.stage.first { it == Reading.Stage.READING }
            onPage = reading
            if (!looked) { looked = true; launch { firstLook() } }
            // The voice may have read on behind the dark screen, and stopped there.
            started.drop(1).collect { if (it && !voice.isOn && _line.value.let { l -> l == VoiceLine.None || l is VoiceLine.Went } && together.look(bookId)?.step == Step.PAGE_FOLLOWS) look() }
        }
        reading.stage.collectLatest { stage ->
            if (stage != Reading.Stage.READING) return@collectLatest
            onPage = reading
            combine(voice.on, started, kept) { on, here, both -> if (here && both) on else null }.distinctUntilChanged().collectLatest { on ->
                when {
                    on == true -> read(reading)
                    on == false && !explicit -> lead()
                    on == false -> paused(reading)
                    explicit -> reading.mark(0, null)
                }
            }
        }
    }
    private var looked = false
    /** She opened the book to listen to it. */
    var wantsVoice = false
    private var onPage: Reading? = null

    private suspend fun wordsShown(): IntRange? = onPage?.edges()?.let { e -> together.words(bookId) { it.words(e.chapter, e.first, e.last) } }

    /** A paused player stays silent. Only the visible page moves, with no direct reading edit. */
    private suspend fun paused(reading: Reading) {
        combine(voice.on, turns) { _, turn -> turn to voice.position }.distinctUntilChanged().collectLatest { (turn, at) ->
            reading.mark(0, null)
            if (isAway || voice.isOn || !voice.isThere) return@collectLatest
            val known = map
            val word = known?.wordAt(at)
            val (chapter, spot) = if (known == null) together.audioPlace(bookId) ?: return@collectLatest else {
                if (word == null) return@collectLatest
                if (!known.current()) return@collectLatest
                together.words(bookId) { it.spot(word) } ?: return@collectLatest
            }
            // The strip may cause a relayout on entry. Wait for the reader's original words
            // before deciding whether the narrator's phrase is already visible.
            val shown = withTimeoutOrNull(6_000) {
                var words = wordsShown()
                while (words == null) { delay(100); words = wordsShown() }
                words
            } ?: return@collectLatest
            if (isCovered() || turn != turns.value || isAway || voice.isOn || !kept.first()) return@collectLatest
            if (word == null || word !in shown) {
                if (!reading.follow(chapter, spot)) return@collectLatest
                turned()
            }
            if (turn == turns.value && !isAway && !voice.isOn && kept.first()) reading.mark(chapter, spot)
        }
    }

    /** The first word matters. An illustration or a gap never borrows the next known word. */
    suspend fun pageSecond(length: Double): Double? {
        val known = map ?: return null
        val turn = turns.value
        val shown = wordsShown()?.takeUnless { it.isEmpty() } ?: return null
        return known.pageSecond(shown.first, length)?.takeIf { known.current() && turn == turns.value && map === known }
    }

    fun canReturn(): Boolean = map?.let { it.wordAt(voice.position) != null } ?: true

    /** The chapter the audio is in. */
    private suspend fun audioChapter() = if (together.look(bookId)?.isHeard == true) null else together.audioPlace(bookId)?.let { nameOf(it.first) }

    // ---- when the book opens ----

    /** Her phone may have gone on since. Its place comes first, if the server answers soon. If it answers later, that's looked at then. */
    private suspend fun firstLook() {
        val began = turns.value
        val asked = app.launch { together.ask(bookId) }
        withTimeoutOrNull(1_000) { asked.join() }
        // She has turned a page meanwhile. Until that's saved, it would look as if only the audio had moved.
        if (turns.value != began) { delay(500); savePage() }
        val isLate = !asked.isCompleted; val before = turns.value
        look()
        if (isLate) { asked.join(); if (turns.value == before && _line.value == VoiceLine.None && !voice.isOn) look() }
    }

    /** She has said which device's page counts, and that's one question. Another one waits for the next time, unless she wants to listen. */
    fun pageAnswers() { if (!wantsVoice && _line.value.let { it is VoiceLine.Ask || it is VoiceLine.Elsewhere }) _line.value = VoiceLine.None }
    /** And it's saved. The audio may have been there with it, and nothing could be said about the two before. */
    suspend fun pageAnswered() {
        if (explicit) return
        delay(300)
        withTimeoutOrNull(6_000) { onPage?.stage?.first { it == Reading.Stage.READING } }
        if (_line.value == VoiceLine.None && !voice.isOn) look()
    }

    /** Has the voice stopped on the page she sees? */
    private suspend fun isHere(): Boolean { repeat(10) { wordsShown()?.let { return together.stopsWithin(bookId, it) }; delay(100) }; return false }

    private suspend fun look() {
        val began = turns.value
        // The name of a chapter can take a moment. What she does meanwhile has answered it, or comes first.
        fun asks(line: VoiceLine) { if (turns.value == began && _line.value == VoiceLine.None && !isAsked() && !wantsVoice && !voice.isOn) _line.value = line }
        val l = together.look(bookId) ?: return
        if (wantsVoice) return begin(l)
        if (l.elsewhere != null) { if (!isAsked() && !voice.isThere) asks(VoiceLine.Elsewhere(l.elsewhere, together.chapterAt(bookId, l.elsewhere.seconds)?.let(nameOf))); return }
        if ((l.step == Step.PAGE_FOLLOWS || l.step == Step.BOTH_MOVED) && isHere()) return markVoice()
        // One question each time she opens a book. The other one waits for the next time.
        if (isAsked() && (l.step == Step.BOTH_MOVED || l.places == Places.ASK)) return
        if (l.places == Places.ASK && l.step in listOf(Step.PAGE_FOLLOWS, Step.AUDIO_FOLLOWS)) return asks(VoiceLine.Ask(audioChapter()))
        when (l.step) {
            Step.PAGE_FOLLOWS -> if (went(together.pageFollows(bookId))) offerBack()
            Step.BOTH_MOVED -> asks(VoiceLine.Ask(audioChapter()))
            // The audio follows once she has stopped reading.
            Step.AUDIO_FOLLOWS -> {}
            // The page may have followed already, while the book was closed. She still finds her own way back.
            Step.NOTHING -> offerBack()
        }
    }

    /** Listen, from the library. If the audio is where she was last, it just goes on and brings the page along. */
    private suspend fun begin(l: Look) {
        if (voice.isOn || isClosed) { wantsVoice = false; return }
        val asks = l.step == Step.BOTH_MOVED && !isHere() || l.places == Places.ASK && l.step != Step.NOTHING
        when {
            // Heard to the end, and now she's reading it again.
            l.isHeard -> find(byHer = false) {}
            asks -> { _line.value = VoiceLine.Ask(audioChapter()); return } // It begins with her answer.
            // She turned back to where it stopped: it goes on there, and not from the top of the page.
            l.step == Step.AUDIO_FOLLOWS && !isHere() -> find(byHer = false) {}
            else -> startVoice()
        }
        wantsVoice = false
    }

    private suspend fun went(f: Followed): Boolean = (f == Followed.DONE).also { if (it) { turned(); markVoice() } }
    private suspend fun offerBack() { together.wayBackForPage(bookId)?.let { back -> _line.value = VoiceLine.Went(back.place?.let { chapterOf(it.locatorJson) }) } }

    /** The bar beside the paragraph where the voice stopped, once that page is there. */
    private suspend fun markVoice() {
        val (chapter, spot) = together.audioPlace(bookId) ?: return
        val r = onPage ?: return
        // The page may still be on its way there. If she's in another chapter, there's nothing to mark.
        withTimeoutOrNull(6_000) { combine(r.stage, r.page) { s, p -> s == Reading.Stage.READING && p?.chapter == chapter }.first { it } } ?: return
        r.mark(chapter, spot)
    }

    // ---- what she does ----

    private fun startVoice() { if (isClosed) return; isAway = false; voice.listen() }
    private var isClosed = false

    /** Play, under the page. The voice goes on where it was, or from her page if she has read on since. */
    fun play() { leading?.cancel(); app.launch { savePage(); wantsVoice = true; together.look(bookId)?.let { begin(it) } ?: run { wantsVoice = false; startVoice() } } }

    /** "Go to Book Nine" or "Stay here". Her answer decides which side is right, and the other follows. */
    fun answer(there: Boolean) {
        val shown = (_line.value as? VoiceLine.Elsewhere)?.shown
        _line.value = VoiceLine.None
        if (shown != null) { app.launch { if (!there) hereExactly(); val f = together.answer(bookId, shown, there); if (!there) return@launch; if (!shown.finished) went(f) else if (f == Followed.DONE) onPage?.marked() }; return }
        val reads = wantsVoice.also { wantsVoice = false }
        if (!there && reads) return listenHere {}
        app.launch { if (there) { went(together.pageFollows(bookId, asked = true)); if (reads) startVoice() } else { hereExactly(); together.audioFollows(bookId, asked = true) } }
    }

    /** After the page went to the voice's place: back to her own, or not. */
    fun back(toHers: Boolean) {
        _line.value = VoiceLine.None
        if (toHers) leaves(far = true)
        app.launch { if (toHers) { if (together.pageGoesBack(bookId)) turned() } else together.forgetPage(bookId) }
    }

    /** Her page goes elsewhere, and not with the voice: back to her own, or to where another device is. The voice's page isn't saved over that any more. */
    fun leaves(far: Boolean = false) { turns.value++; last = null; isAway = true; follow?.turned(far) }

    /** She has turned a page or jumped. That answers whatever was asked, and the voice's pages wait for her. */
    fun sheTurned() {
        if (_line.value is VoiceLine.Went) app.launch { together.forgetPage(bookId) }
        if (_line.value != VoiceLine.Finding) _line.value = VoiceLine.None else cancel()
        leaves()
    }

    /** She picked a chapter. While the pages turn with the voice, it goes there too. */
    fun sheJumped() {
        if (explicit || !voice.isOn || _following.value.let { it == null || it == Following.AWAY }) return sheTurned()
        last = null
        follow?.turned()
        val turn = ++turns.value
        // Unless she turns on before the page is there.
        jumping?.cancel()
        jumping = app.launch(Dispatchers.Main) { onPage?.page?.first { it != null }; delay(300); if (turn == turns.value && voice.isOn) listenHere {} }
    }

    /**
     * Her page as it is on the screen, by its first word. A page that's still on its way gets [patience]. False: it isn't
     * known, because it's a picture, or she has turned on meanwhile. That word would belong to another page.
     */
    private suspend fun hereExactly(patience: Long = 1_000): Boolean {
        val turn = turns.value
        savePage()
        val shown = withContext(Dispatchers.Main) { var w = wordsShown(); for (i in 0 until patience / 100) { if (w != null) break; delay(100); w = wordsShown() }; w }?.takeIf { !it.isEmpty() } ?: return false
        savePage() // By now it has been reported.
        val revision = together.pageRevision(bookId) ?: return false
        if (turn != turns.value) return false
        together.pageBegins(bookId, shown.first, revision)
        return true
    }
    /** She has closed the book: nothing that was still being looked for begins to read now, or turns a page. */
    fun close() { isClosed = true; turns.value++; finding?.cancel(); jumping?.cancel() }

    /** She puts the device away, or closes the book. */
    fun leaving() {
        val page = onPage ?: return
        if (!voice.isOn && (!explicit || page.manual)) app.launch { withTimeoutOrNull(2_000) { hereExactly() } }
    }

    fun comeBack() { if (canReturn()) { isAway = false; follow?.comeBack() } }
    fun skipped() { last = null; follow?.skipped() }

    /** Listen from this page. True: it's done here. False: page and audio have nothing to do with each other, so the voice has a page of its own. */
    fun listenHere(onOther: () -> Unit) = find(byHer = true, onOther)

    /** [byHer]: she has asked for this very page. Otherwise she only wants to listen, and if the audio has moved meanwhile, she's asked. */
    private fun find(byHer: Boolean, onOther: () -> Unit) {
        if (isClosed) return
        finding?.cancel(); leading?.cancel()
        _line.value = VoiceLine.Finding
        finding = app.launch {
            val l: Look? = together.look(bookId)
            if (l == null || l.places == Places.APART || !together.isProven(bookId)) { _line.value = VoiceLine.None; if (!isClosed) onOther(); return@launch }
            voice.hush()
            // It's about this very page. The first one of a long chapter can take some seconds.
            hereExactly(A_PAGE)
            var f = together.audioFollows(bookId, asked = true)
            // Another edition, or something has moved in between. Proven again if it has to be, and once more. It never just plays somewhere else.
            if (f == Followed.NOT_NOW && !byHer && together.look(bookId)?.step == Step.BOTH_MOVED) { wantsVoice = true; _line.value = VoiceLine.Ask(audioChapter()); return@launch }
            if (f == Followed.NOT_NOW) { together.prove(bookId); hereExactly(); f = together.audioFollows(bookId, asked = true) }
            if (_line.value != VoiceLine.Finding) return@launch // Cancelled, or she has turned the page.
            when (f) {
                Followed.DONE -> { _line.value = VoiceLine.None; startVoice() }
                Followed.NOT_FOUND, Followed.NOT_NOW -> { if (f == Followed.NOT_FOUND) notFound(); _line.value = VoiceLine.NotFound(audioChapter()) }
                Followed.FOLDER -> _line.value = VoiceLine.NotFound(null, folder = true)
                Followed.NO_NETWORK -> _line.value = VoiceLine.NotFound(audioChapter(), offline = true)
            }
        }
    }

    /** From where the audio is, after all. */
    fun listenThere() { _line.value = VoiceLine.None; startVoice() }
    fun cancel() { finding?.cancel(); if (_line.value == VoiceLine.Finding || _line.value is VoiceLine.NotFound) _line.value = VoiceLine.None }

    // ---- while she reads ----

    /** How many pages she had turned when the audio last went along. */
    private var led = 0
    private var leading: Job? = null
    /** A dedication or a glossary, say: a chapter with a page that wasn't found in the audio, and when that was. Every search there is a long one, and finds nothing. */
    private var silent: Pair<Int, Long>? = null
    private fun isSilent() = silent?.let { (chapter, at) -> chapter == onPage?.page?.value?.chapter && System.nanoTime() - at < NOT_THERE } == true
    private fun notFound() { onPage?.page?.value?.let { silent = it.chapter to System.nanoTime() } }

    /**
     * The audio goes along while she reads, and not only when she stops: some devices switch Wi-Fi off together with the
     * screen, and then her phone wouldn't know until the next day. Whatever she wants to hear comes first.
     */
    private suspend fun lead() {
        while (true) {
            turns.first { it != led }
            delay(leadAfter)
            if (finding?.isActive == true || isSilent()) continue
            // To the end, also when the screen goes dark right then. If she moves meanwhile, it's tried again in a minute.
            app.launch {
                val now = turns.value
                if (!hereExactly()) return@launch
                val a = together.arrange(bookId, byReader = true)
                if (a == Arranged.NOT_FOUND) notFound()
                if (a != Arranged.BUSY) led = now
            }.also { leading = it }.join()
        }
    }

    // ---- while it reads ----

    private suspend fun nameVoice(word: Int) { together.words(bookId) { it.text.chapterOf(word) }?.let(nameOf)?.let { _chapter.value = it } }

    /** The bar goes from paragraph to paragraph with the voice. It costs no listening: the page's first and last words are known, and between them the voice goes at one pace. */
    private suspend fun markAlong(reading: Reading, f: Follow) {
        var now: Int? = null
        while (true) {
            val word = f.word()
            // Not known to be on this page: then there's no bar either.
            if (word == null && now != null) { reading.mark(0, null); now = null }
            val paragraph = if (word == null || isCovered()) now else together.words(bookId) { it.text.paragraphOf(word) }
            // Not while a page is being turned: the next one brings its own.
            if (paragraph != null && paragraph != now) {
                val (chapter, spot) = together.words(bookId) { it.spot(paragraph) } ?: continue
                if (reading.page.value?.chapter == chapter) { reading.mark(chapter, spot); now = paragraph }
            }
            delay(700)
        }
    }

    private suspend fun read(reading: Reading): Unit = coroutineScope {
        val end = together.words(bookId) { it.text.size - 1 } ?: return@coroutineScope
        val pages = object : FollowedPages {
            override suspend fun words(): IntRange? {
                return if (isCovered()) null else wordsShown()
            }
            override suspend fun next() = (!isCovered() && reading.follow()).also { if (it) turned() }
            override suspend fun go(word: Int): Boolean {
                val (chapter, spot) = together.words(bookId) { it.spot(word) } ?: return false
                if (explicit && (isClosed || onPage !== reading || !kept.first())) return false
                return !isCovered() && reading.follow(chapter, spot).also { if (it) turned() }
            }
            override suspend fun arrived(word: Int, second: Double) {
                // Follow finishes an in-flight turn even during cancellation. A bookmark, a
                // replacement reader or a withdrawn session must win over that late result.
                if (explicit && (isClosed || onPage !== reading || isAway || !kept.first())) return
                // For the budget: 95 of 100 pages within 2 s of the voice.
                SrLog.perf("voice.turn late=${"%.1f".format(java.util.Locale.US, voice.position - second)}s")
                // Over every page, it would cover the last lines. It's offered again when she opens the book.
                if (_line.value is VoiceLine.Went) _line.value = VoiceLine.None
                last = word; together.voiceTurned(bookId, word) { follow?.heardWordAt(it) }
                nameVoice(word)
            }
        }
        val known = map ?: together.known(bookId)
        if (explicit && (!kept.first() || known?.mapped == true && !known.current())) return@coroutineScope
        reading.mark(0, null)
        val f = Follow(pages, voice, { start, near -> together.spoken(bookId, start, near) }, end, log = { SrLog.i("one", it) }, isAway = isAway, beforehand = known)
        follow = f
        launch { f.state.collect { _following.value = it; isAway = it == Following.AWAY } }
        launch { f.run() }
        launch { f.state.first { it == Following.WITH }; while (true) { f.word()?.let { nameVoice(it) }; delay(5_000) } }
        launch { marks.distinctUntilChanged().collectLatest { if (it) markAlong(reading, f) else reading.mark(0, null) } }
        try { awaitCancellation() } finally {
            follow = null; _following.value = null
            // It has stopped, or she has left. Where the page is and where the voice is belong together from here on.
            val isWith = f.state.value == Following.WITH; val first = last?.takeIf { isWith }; val shown = f.page?.takeIf { isWith }
            app.launch(Dispatchers.Main) {
                if (explicit && (!kept.first() || isClosed || onPage !== reading)) return@launch
                if (first != null) together.voiceTurned(bookId, first, stopped = true, isThere = f::isOn, wordAt = f::heardWordAt) else if (shown != null) together.stopped(bookId, shown.first, f::isOn, f::heardWordAt)
                if (!explicit && started.value) markVoice()
            }
        }
    }

    private companion object {
        const val A_PAGE = 5_000L
        /** In ns: 15 minutes. */
        const val NOT_THERE = 15 * 60_000_000_000L
    }
}
