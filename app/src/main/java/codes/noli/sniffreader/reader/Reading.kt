package codes.noli.sniffreader.reader

import codes.noli.sniffreader.data.OpenAt
import codes.noli.sniffreader.data.OpenBook
import codes.noli.sniffreader.data.Target
import codes.noli.sniffreader.domain.ChapterSpot
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.readium.r2.shared.publication.Locator
import kotlin.math.abs

/** What the reader needs from the page view. Everything runs on the main thread. */
interface PageView {
    fun go(locator: Locator)
    fun turn(by: Int)
    /** Runs a script in the page on screen. Null when there's none yet. */
    suspend fun script(js: String): String?
}

/** A page as Readium reports it, about 100 ms after it appeared. [page] counts from 0 within the chapter. */
data class PageReport(val chapter: Int, val page: Int, val pages: Int, val locator: Locator)

/**
 * Reading one book in one page view. It brings the view to where [OpenBook] says, waits until that page is really on
 * screen, and only then passes on her turns.
 *
 * One of these belongs to one [OpenBook] and one page view. When either is replaced, make a new one.
 */
class Reading(
    private val book: BookFile,
    private val open: OpenBook,
    private val view: PageView,
    private val scope: CoroutineScope,
    /** Is the reader on screen? Time asleep doesn't count against a page that's still coming. */
    private val started: StateFlow<Boolean>,
    private val now: () -> Long = System::currentTimeMillis,
    /** Per attempt. In her longest chapters a page takes up to 3 s. */
    private val limit: Long = 5_000,
) {
    enum class Stage { LANDING, READING, FINISHED, LOST }

    private val _stage = MutableStateFlow(Stage.LANDING)
    /** LOST: the page never came. */
    val stage: StateFlow<Stage> = _stage

    private val _page = MutableStateFlow<PageReport?>(null)
    val page: StateFlow<PageReport?> = _page

    private var target: Target? = null
    private var reportedAt = 0L
    private var turnedAt = 0L
    /** How often she has turned a page or jumped. */
    private var moves = 0
    var manual = false
        private set
    private var finishing: Job? = null
    var completedHere = false
        private set

    private val _entry = MutableStateFlow<Int?>(null)
    /** The line of Contents she's under. */
    val entry: StateFlow<Int?> = _entry
    private var finding: Job? = null
    private var locating: Job? = null
    /** Puts the old page back when a jump never arrives. */
    private var missing: Job? = null

    /** The first words of her page, from before she began changing the text. */
    private var anchor: ChapterSpot? = null
    private var changing: Job? = null
    /** The text was changed, and her words aren't back on the page yet. */
    private val settling get() = changing?.isActive == true

    fun start(): Job = scope.launch { open.target.filterNotNull().collectLatest(::land) }

    // ---- from the page view ----

    fun report(r: PageReport) {
        _page.value = r
        reportedAt = now()
        turnedAt = 0
        missing?.cancel()
        if (!settling && _stage.value != Stage.LOST) arrived(r) // A page that only shows because the text changed isn't one she went to.
    }

    private fun arrived(r: PageReport) {
        // Keep a usable fraction even if the renderer dies. Enrich the very same report before
        // OpenBook's debounce fires. A later tap, reflow or voice turn invalidates this answer.
        locating?.cancel()
        open.report(place(r))
        val turn = moves
        locating = scope.launch {
            val first = withTimeoutOrNull(400) { firstWords(r) } ?: return@launch
            if (_page.value == r && turn == moves && isQuiet()) {
                val locator = book.locator(r.chapter, first).copy(title = r.locator.title)
                open.report(place(r.copy(locator = locator)))
            }
        }
        finding?.cancel()
        val here = book.entriesIn(r.chapter)
        val spots = here.map { book.contents[it].spot }
        if (here.isEmpty()) _entry.value = book.entryBefore(r.chapter)
        else if (here.size == 1 && spots[0] == null) _entry.value = here[0]
        else finding = scope.launch {
            val n = ask(passed(spots))?.toIntOrNull() ?: 1
            _entry.value = if (n > 0) here[n - 1] else book.entryBefore(r.chapter)
        }
    }

    /** How far she is in the whole book. */
    fun progress(r: PageReport): Double = book.scale.inBook(r.chapter, r.locator.locations.progression ?: 0.0)

    private fun place(r: PageReport) = Place(r.locator.toJSON().toString(), book.spineIndex(r.chapter), progress(r))

    /** A ribbon tap freezes this value, including on a page the voice turned. */
    fun visible(): Place? = if (isQuiet() && page.value != null) open.visible() else null

    /** A save takes the pending turn before Room emits the new library row. During that
     * interval only the page on screen knows that the old row must not drive a seek.
     * A restored place may be partway down a reflowed page, so compare exact locators
     * only for direct turns reported by this reader. */
    internal fun startPage(savedLocator: String?): PageReport? {
        val shown = visible() ?: return null
        if (open.awaiting() != null || manual && shown.locatorJson != savedLocator) return null
        return page.value
    }

    // ---- from her ----

    /** One page on or back. False when nothing happened. */
    fun turn(by: Int): Boolean {
        val r = _page.value ?: return false // On the way to another chapter.
        if (settling) return false
        if (_stage.value == Stage.FINISHED && by < 0) { _stage.value = Stage.READING; return true }
        if (_stage.value != Stage.READING) return false
        // Until Readium reports the last turn, [r] is the page before it. Then Readium has to sort out the edges itself.
        val settled = now() - turnedAt > IN_FLIGHT
        if (settled && by > 0 && r.chapter == book.lastChapter && r.page >= r.pages - 1) { finish(); return true }
        if (settled && by < 0 && r.chapter == 0 && r.page == 0) return false
        return move { view.turn(by) }
    }

    /** A chapter, from the menu or Contents. */
    fun jump(to: Locator): Boolean {
        val from = _page.value ?: return false
        if (_stage.value != Stage.READING || settling || !move { view.go(to) }) return false
        // A long chapter takes a while. Until it's there the old page counts for nothing: it may be the last one of the book.
        missing?.cancel()
        if (book.chapterOf(to.href) != from.chapter) {
            _page.value = null
            missing = scope.launch { delay(limit); _page.value = from } // It never came. She can still turn pages.
        }
        return true
    }

    private fun move(how: () -> Unit): Boolean {
        if (!open.turn()) return false
        manual = true
        locating?.cancel()
        anchor = null
        turnedAt = now(); moves++
        how()
        return true
    }

    private fun finish() {
        val at = target ?: return
        if (finishing?.isActive == true) return
        finishing = scope.launch { if (open.finished(at, now())) { completedHere = true; _stage.value = Stage.FINISHED } }
    }

    // ---- the voice ----

    /** The first and the last words on the page that's showing. Both null: a picture, or an empty page. */
    class Edges(val chapter: Int, val first: ChapterSpot?, val last: ChapterSpot?)

    /** Nothing is on its way, however long another chapter takes. Only then the voice may touch the page. */
    private fun isQuiet() = _stage.value == Stage.READING && !settling && (turnedAt == 0L || now() - turnedAt > limit)

    /** She has marked it, in a line under the page. */
    fun marked() { if (_stage.value == Stage.READING) _stage.value = Stage.FINISHED }

    /** Null: there's no page right now. */
    suspend fun edges(): Edges? {
        val r = _page.value?.takeIf { isQuiet() } ?: return null
        val a = ask(EDGES)?.takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        if (_page.value !== r || !isQuiet()) return null
        val all = a.optInt("all")
        fun spot(name: String, page: Double) = a.optJSONObject(name)?.let { ChapterSpot(if (all > 0) it.optInt("at").toDouble() / all else page, css = it.getString("css"), quote = it.getString("quote"), before = it.getString("before")) }
        return Edges(r.chapter, spot("first", r.page.toDouble() / r.pages), spot("last", (r.page + 1.0) / r.pages))
    }

    /** The voice is over the page: on to the next one. It isn't a turn of hers. False when it can't be right now, or this is the last one. */
    fun follow(): Boolean {
        val r = _page.value?.takeIf { isQuiet() } ?: return false
        if (r.chapter == book.lastChapter && r.page >= r.pages - 1 || !open.follow()) return false
        manual = false
        locating?.cancel()
        anchor = null
        turnedAt = now()
        view.turn(1)
        return true
    }

    /** The voice is elsewhere: the page with [spot]. True once it's there. */
    suspend fun follow(chapter: Int, spot: ChapterSpot): Boolean {
        if (!isQuiet() || !open.follow()) return false
        manual = false
        locating?.cancel()
        anchor = null
        val goal = goal(chapter, spot)
        val from = now(); val before = moves
        turnedAt = from
        view.go(goal.locator)
        // Not behind a dark screen or a closed book either: by the time it's light again, the voice is elsewhere.
        val r = arrival(goal, from) { moves != before || !started.value }
        if (moves != before) return false // She has turned a page in the meantime. That one counts.
        turnedAt = 0
        if (r == null || _stage.value != Stage.READING) return false
        _page.value = r
        arrived(r)
        return true
    }

    /** A bar in the margin beside the paragraph with [spot], where the voice stopped. Null takes it away. Nothing moves. */
    suspend fun mark(chapter: Int, spot: ChapterSpot?) {
        if (spot != null && _page.value?.chapter != chapter) return
        ask(mark(spot))
    }

    // ---- getting to a page ----

    private class Goal(val chapter: Int, val locator: Locator, val spot: ChapterSpot)

    private suspend fun land(to: Target) {
        target = to
        manual = false
        completedHere = false
        anchor = null
        val restless = settling
        _stage.value = Stage.LANDING // Before the next line: on the main thread, what waits for the change goes on at once.
        changing?.cancel() // It would take her back to where she was.
        missing?.cancel()
        val goal = goal(to.at)
        if (restless) settle(null, UNCHANGED) // Or the text would move again just after she got there.
        // Exactly there first. If that page doesn't come, or doesn't have the words, the position in the chapter alone.
        for (g in listOf(goal, goal(goal.chapter, ChapterSpot(goal.spot.progression)))) {
            val from = now()
            view.go(g.locator)
            val r = arrival(g, from)
            if (r != null) {
                _page.value = r
                open.landed(to, place(r))
                arrived(r)
                _stage.value = Stage.READING
                SrLog.i("reader", "landed: ${name(to)} in ${now() - from} ms, chapter ${r.chapter + 1}, page ${r.page + 1}/${r.pages}${if (g !== goal) ", by position only" else ""}")
                return
            }
            SrLog.w("reader", "didn't land in $limit ms: ${name(to)}")
        }
        _stage.value = Stage.LOST
    }

    /** For the log, which she can share: no chapter titles and no text. */
    private fun name(t: Target) = "${t.id}, " + when (val at = t.at) { OpenAt.Beginning -> "the beginning"; is OpenAt.Local -> "her place here"; is OpenAt.Server -> "the server's ${at.record.percentage}" }

    /** The report of the page that has [goal] on it, or null after [limit], or once it [isOff]. */
    private suspend fun arrival(goal: Goal, from: Long, isOff: () -> Boolean = { false }): PageReport? {
        var left = limit
        var seenAt: Long? = null // In time awake, like [left]. After a night asleep nothing is late.
        while (left > 0 && !isOff()) {
            started.first { it }
            val awake = limit - left
            val asked = now()
            val r = _page.value
            // A report from before the jump only counts if no other comes: she may already have been there.
            if (r != null && r.chapter == goal.chapter && (reportedAt >= from || awake > SETTLE)) {
                if (goal.spot.quote == null) { if (abs(r.page - (goal.spot.progression * r.pages).toInt().coerceAtMost(r.pages - 1)) <= 2) return r }
                else {
                    val page = ask(visible(goal.spot))?.toIntOrNull() ?: -1
                    // The words can be there 100 ms before Readium says which page that is. The one it named last may be one she never saw.
                    if (page < 0) seenAt = null else {
                        if (seenAt == null) seenAt = awake
                        _page.value?.takeIf { it.chapter == goal.chapter && it.page == page }?.let { return it }
                        if (awake - seenAt > SETTLE) measured(goal.chapter)?.takeIf { it.page == page }?.let { return it }
                    }
                }
            }
            delay(STEP)
            // What the page view took to answer counts too. A clock that jumps doesn't.
            if (started.value) left -= (now() - asked).coerceIn(STEP, STEP + ANSWER)
        }
        return null
    }

    // ---- another font, size or margin ----

    /**
     * [apply] changes how the text looks. Readium then stays on the same page number, which is another place in a long
     * chapter. So this brings back the words that were first on her page, and nothing in between counts as hers.
     */
    suspend fun relayout(apply: () -> Unit) {
        // The page she's on the way to is the one to keep. When the page view dies meanwhile, there's nothing left to change here.
        scope.launch { _stage.first { it != Stage.LANDING } }.let { landed -> try { landed.join() } finally { landed.cancel() } }
        if (!scope.isActive) return
        val r = _page.value
        if (_stage.value != Stage.READING || r == null) return apply()
        changing?.cancel()
        var applied = false
        val job = scope.launch { keepWords(r) { applied = true; apply() } }
        changing = job
        try { job.join() } finally { job.cancel() }
        if (!applied && scope.isActive) relayout(apply) // A landing came first.
    }

    private suspend fun keepWords(r: PageReport, apply: () -> Unit) {
        // Several changes in a row all go back to the page she started from.
        val spot = anchor ?: (firstWords(r) ?: ChapterSpot(r.locator.locations.progression ?: 0.0)).also { anchor = it }
        val before = ask(LAYOUT)
        apply()
        settle(before)
        val there = listOf(spot, ChapterSpot(spot.progression)).firstNotNullOfOrNull { s ->
            val goal = Goal(r.chapter, book.locator(r.chapter, s), s)
            val from = now()
            view.go(goal.locator)
            arrival(goal, from)
        }
        // Nowhere near her page: then no page she sees counts, and the last one that did is kept.
        if (there == null) { SrLog.w("reader", "her words weren't found after a change of the text"); _stage.value = Stage.LOST; return }
        // When nothing had to move, Readium says nothing, and the number of pages would be the old one.
        val now = measured(r.chapter)?.takeIf { it.page != there.page || it.pages != there.pages } ?: there
        _page.value = now
        arrived(now)
    }

    /** The page on screen, asked directly, for when Readium doesn't say. */
    private suspend fun measured(chapter: Int): PageReport? {
        val (page, pages) = ask(WHERE)?.let { NUMBERS.find(it)?.destructured } ?: return null
        val n = pages.toInt().coerceAtLeast(1)
        return page.toInt().coerceAtMost(n - 1).let { PageReport(chapter, it, n, book.locator(chapter, ChapterSpot(it.toDouble() / n))) }
    }

    /** Waits until the page has its new layout and is quiet again. */
    private suspend fun settle(before: String?, atMost: Long = limit) {
        var last = before
        var quiet = 0
        var waited = 0L
        while (waited < atMost && quiet < 2) {
            started.first { it }
            val asked = now()
            delay(STEP)
            val now = ask(LAYOUT)
            if (started.value) waited += (now() - asked).coerceIn(STEP, STEP + ANSWER)
            quiet = if (now == last && now != null && "loading" !in now && (now != before || waited >= UNCHANGED)) quiet + 1 else 0
            last = now
        }
    }

    private suspend fun firstWords(r: PageReport): ChapterSpot? = ask(FIRST)?.takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }
        ?.let { ChapterSpot(r.locator.locations.progression ?: 0.0, css = it.getString("css"), quote = it.getString("quote"), before = it.getString("before")) }

    /** A page view that hangs never answers, and can't be told to stop. So this only waits for a while. */
    private suspend fun ask(js: String): String? {
        // On its own, not one of ours: a page view that crashed never answers, and nothing new could begin before it does.
        val answer = scope.async(Job()) { view.script(js) }
        try { return withTimeoutOrNull(ANSWER) { answer.await() } } finally { answer.cancel() }
    }

    private suspend fun goal(at: OpenAt): Goal = when (at) {
        OpenAt.Beginning -> goal(0, ChapterSpot(0.0))
        is OpenAt.Local -> {
            val locator = runCatching { JSONObject(at.locatorJson) }.getOrNull()?.let { Locator.fromJSON(it) }
            val chapter = locator?.let { book.chapterOf(it.href) }
            val inChapter = locator?.locations?.progression ?: 0.0
            // A new edition may use an old name for another chapter. In the same file the two always agree.
            val fits = chapter != null && (at.progress == null || abs(book.scale.inBook(chapter, inChapter) - at.progress) <= SAME_PLACE)
            if (locator != null && chapter != null && fits) Goal(chapter, locator, book.spot(at.locatorJson)?.second ?: ChapterSpot(inChapter))
            else {
                // The file was replaced by one with other chapters.
                val all = at.progress ?: locator?.locations?.totalProgression ?: 0.0
                book.scale.chapterAt(all).let { goal(it, ChapterSpot(book.scale.inChapter(it, all))) }
            }
        }
        is OpenAt.Server -> book.find(at.record).let { goal(it.chapter, it.spot) }
    }

    private fun goal(chapter: Int, spot: ChapterSpot) = Goal(chapter, book.locator(chapter, spot), spot)

    companion object {
        private const val STEP = 100L
        private const val SETTLE = 500L
        private const val ANSWER = 1_000L
        private const val SAME_PLACE = .05
        /** After this long without a report, a turn isn't on its way any more. */
        const val IN_FLIGHT = 500L

        /** A change that changes nothing, such as Bold in a book without letters. */
        private const val UNCHANGED = 1_000L
        private val NUMBERS = Regex("""(\d+),\s*(\d+)""")

        /** What Readium sets for her text, how wide all pages are together, and whether a font is still coming. */
        private const val LAYOUT = "document.documentElement.getAttribute('style') + '|' + document.scrollingElement.scrollWidth + '|' + document.fonts.status"
        /** The page on screen and how many there are. */
        private const val WHERE = "[Math.round(Math.abs(document.scrollingElement.scrollLeft) / innerWidth), Math.round(document.scrollingElement.scrollWidth / innerWidth)]"

        /**
         * Is the letter with the box [b] on the page? Its middle counts: a box is taller than its line, so in the first line
         * it stands out at the top of the page, and in the last one at the bottom. That line would be missing.
         */
        private const val HERE = "!!b && b.width > 0 && b.height > 0 && b.left + b.right > 0 && b.left + b.right < 2 * innerWidth && b.top + b.bottom > 0 && b.top + b.bottom < 2 * innerHeight"

        /** The first words on the page that's showing, and where they are. Null when it has none. */
        private val FIRST = """
            (function() {
              var walk = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT), node, r = document.createRange();
              function here(b) { return $HERE; }
              while ((node = walk.nextNode())) {
                if (!/\S/.test(node.data)) continue;
                r.selectNodeContents(node);
                if (!Array.prototype.some.call(r.getClientRects(), here)) continue;
                for (var i = 0; i < node.data.length; i++) {
                  if (!/\S/.test(node.data[i])) continue;
                  r.setStart(node, i); r.setEnd(node, i + 1);
                  if (!here(r.getClientRects()[0])) continue;
                  var css = '', e = node.parentNode;
                  for (; e !== document.body; e = e.parentNode) css = ' > *:nth-child(' + (Array.prototype.indexOf.call(e.parentNode.children, e) + 1) + ')' + css;
                  return { css: 'body' + css, before: node.data.substring(Math.max(0, i - 40), i), quote: node.data.substr(i, 60) };
                }
              }
              return null;
            })()
        """.trimIndent()

        /** The white strip keeps the bar off the letters. A shadow takes no room, so the text stays where it is. */
        internal fun mark(spot: ChapterSpot?) = """
            (function(css, before, quote) {
              document.querySelectorAll('[data-sr-mark]').forEach(function(e) { e.style.boxShadow = ''; e.removeAttribute('data-sr-mark'); });
              if (!quote) return;
              var root = document.querySelector(css) || document.body, walk = document.createTreeWalker(root, NodeFilter.SHOW_TEXT), node;
              while ((node = walk.nextNode())) if (node.data.indexOf(before + quote) >= 0) {
                var e = node.parentNode;
                while (e !== document.body && getComputedStyle(e).display.indexOf('inline') === 0) e = e.parentNode;
                if (e === document.body) return;
                e.setAttribute('data-sr-mark', ''); e.style.boxShadow = '-9px 0 0 #fff, -13px 0 0 #000';
                return;
              }
            })(${js(spot?.css ?: "body")}, ${js(spot?.before.orEmpty())}, ${js(spot?.quote.orEmpty())})
        """.trimIndent()

        /** The first words on the page that's showing, and the last ones, up to 60 letters each. [at] says how many of the chapter's letters come before them: a quote can be as short as ".”", and there are many of those. */
        private val EDGES = """
            (function() {
              /* edges */
              var walk = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT), node, r = document.createRange(), first = null, last = null, past = false, seen = 0, all = 0;
              function here(b) { return $HERE; }
              function shown(node, i) { r.setStart(node, i); r.setEnd(node, i + 1); return here(r.getClientRects()[0]); }
              function css(node) {
                var css = '', e = node.parentNode;
                for (; e !== document.body; e = e.parentNode) css = ' > *:nth-child(' + (Array.prototype.indexOf.call(e.parentNode.children, e) + 1) + ')' + css;
                return 'body' + css;
              }
              while ((node = walk.nextNode())) {
                seen = all; all += node.data.length;
                if (past || !/\S/.test(node.data)) continue;
                r.selectNodeContents(node);
                var boxes = r.getClientRects();
                if (!Array.prototype.some.call(boxes, here)) { past = !!first && boxes.length > 0; continue; }
                if (!first) for (var i = 0; i < node.data.length; i++) if (/\S/.test(node.data[i]) && shown(node, i)) {
                  first = { css: css(node), before: node.data.substring(Math.max(0, i - 40), i), quote: node.data.substr(i, 60), at: seen + i }; break;
                }
                for (var j = node.data.length - 1; j >= 0; j--) if (/\S/.test(node.data[j]) && shown(node, j)) {
                  var s = Math.max(0, j - 59);
                  last = { css: css(node), before: node.data.substring(Math.max(0, s - 40), s), quote: node.data.substring(s, j + 1), at: seen + s }; break;
                }
              }
              return { first: first, last: last, all: all };
            })()
        """.trimIndent()

        /** How many of these begin on this page or before it. Null stands for the start of the file. */
        internal fun passed(spots: List<String?>) = """
            (function(ids) {
              var n = 0;
              for (var i = 0; i < ids.length; i++) {
                var e = ids[i] === null ? null : document.getElementById(ids[i]);
                if (ids[i] === null || e && e.getBoundingClientRect().left < innerWidth - 1) n = i + 1;
              }
              return n;
            })([${spots.joinToString(",") { if (it == null) "null" else js(it) }}])
        """.trimIndent()

        /** The page on screen, if it has the first letter of the quote. Otherwise -1. */
        internal fun visible(spot: ChapterSpot) = """
            (function(css, before, quote) {
              var root = document.querySelector(css) || document.body, first = quote.search(/\S/);
              function shown(node, i) {
                var r = document.createRange(); r.setStart(node, i); r.setEnd(node, i + 1);
                var b = r.getClientRects()[0];
                return $HERE;
              }
              var texts = [before + quote, quote];
              for (var t = 0; t < 2; t++) {
                var walk = document.createTreeWalker(root, NodeFilter.SHOW_TEXT), node;
                while ((node = walk.nextNode())) {
                  var i = node.data.indexOf(texts[t]);
                  if (i >= 0) return shown(node, i + (t ? 0 : before.length) + first) ? Math.round(Math.abs(document.scrollingElement.scrollLeft) / innerWidth) : -1;
                }
              }
              return -1;
            })(${js(spot.css ?: "body")}, ${js(spot.before.orEmpty())}, ${js(spot.quote.orEmpty())})
        """.trimIndent()

        /** JSON is JavaScript, except for these two, which end a line there. */
        private fun js(s: String) = JSONObject.quote(s).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    }
}
