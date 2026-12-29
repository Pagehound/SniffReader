package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.folder.AudioUnavailable
import codes.noli.sniffreader.domain.isFolderAudio
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.AudioDao
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.LibraryDao
import codes.noli.sniffreader.data.local.ListeningStateEntity
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.target
import codes.noli.sniffreader.data.local.TieEntity
import codes.noli.sniffreader.data.pagehound.NativeMaps
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.pagehound.deviceOwned
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.domain.AudioNote
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.Begin
import codes.noli.sniffreader.domain.BookText
import codes.noli.sniffreader.domain.ChapterSpot
import codes.noli.sniffreader.domain.Heard
import codes.noli.sniffreader.domain.Known
import codes.noli.sniffreader.domain.ListeningRules
import codes.noli.sniffreader.domain.ListeningState
import codes.noli.sniffreader.domain.OnePlace
import codes.noli.sniffreader.domain.PageNote
import codes.noli.sniffreader.domain.Pieces
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.ProgressState
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.Seek
import codes.noli.sniffreader.domain.ServerListening
import codes.noli.sniffreader.domain.ServerRecord
import codes.noli.sniffreader.domain.Side
import codes.noli.sniffreader.domain.Spoken
import codes.noli.sniffreader.domain.Step
import codes.noli.sniffreader.domain.Tie
import codes.noli.sniffreader.domain.Words
import codes.noli.sniffreader.domain.asText
import codes.noli.sniffreader.domain.audioNote
import codes.noli.sniffreader.domain.lookedUp
import codes.noli.sniffreader.domain.pageNote
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

/** Listens to a few seconds of a recording. */
fun interface Ears {
    /** The words from [start] on, for [seconds] at most, with the second of the recording each began at. Throws [IOException] when that part can't be read. */
    suspend fun hear(r: RecordingEntity, start: Double, seconds: Double): List<Heard>
    /** Beforehand, from local audio. Gentle runs yield CPU time on battery. Null means she needs the ear herself. */
    suspend fun ahead(r: RecordingEntity, start: Double, seconds: Double, gentle: Boolean): List<Heard>? = hear(r, start, seconds)
    /** No more of that for now. */
    suspend fun rest() {}
}

/** The words of an ebook, and where each of them is on a page. */
interface BookWords {
    val text: BookText
    val checksum: String
    /** A page that shows [word]. */
    suspend fun place(word: Int): Place
    /** Its chapter, and its place in there. */
    suspend fun spot(word: Int): Pair<Int, ChapterSpot>
    /** The first word of a saved page. Null when this file doesn't have it. */
    suspend fun word(place: Place): Int?
    /** What the server's copy of her place points at. */
    suspend fun word(record: ServerRecord): Int?
    /** The words between two places on a page. Empty when there are none. Without [first] and [last] it's a picture, at the end of what came before it. */
    suspend fun words(chapter: Int, first: ChapterSpot?, last: ChapterSpot?): IntRange
}

interface Texts {
    /** Null when the ebook isn't on the device, or can't be read. */
    suspend fun <T> of(bookId: Long, use: suspend (BookWords) -> T): T?
}

/** This text of the ebook and these files of the recording: whatever was found out about the two belongs to it. */
fun checksum(words: BookWords, r: RecordingEntity) = "${Words.VERSION}." + words.checksum + MessageDigest.getInstance("MD5").digest(r.files.toByteArray()).joinToString("") { "%02x".format(it) }.take(8)

/** Exact playback sample. A saved second alone can lag a playing recording by ten seconds. */
internal data class ListeningPoint(val second: Double, val revision: Long, val live: Boolean = false)
internal data class Passage(val point: ListeningPoint, val pageRevision: Long, val proof: String?)

/** What there is to do when both places of a book are looked at. */
data class Look(val step: Step, val places: Places, /** The recording was heard to its end, and she's in the middle of the ebook again. */ val isHeard: Boolean = false, /** Her phone has gone on, and something was heard here that it doesn't know. Until she says which one counts, nothing follows. */ val elsewhere: ServerListening? = null)

/** What came of [Together.arrange]. LATER: the network, say. BUSY: she's reading or listening to something else, or has just moved, and that comes first. NOT_FOUND: her page isn't read aloud. */
enum class Arranged { DONE, LATER, BUSY, NOT_FOUND }

/** What came of letting one place follow the other. */
enum class Followed { DONE, NOT_FOUND, NO_NETWORK, FOLDER, NOT_NOW }

/**
 * Keeps the page and the audio of a book at one place. The rules are in [OnePlace]; this class listens,
 * and saves what follows.
 *
 * Finding takes seconds, so it runs without any lock. What it finds counts only if neither side has moved since: then
 * both places, the tie and the note for the way back are saved in one transaction.
 */
class Together(
    private val dao: LibraryDao,
    private val audio: AudioDao,
    private val accounts: AccountStore,
    private val progress: ProgressSync,
    private val listening: ListeningSync,
    private val ears: Ears,
    private val texts: Texts,
    private val places: suspend () -> Places,
    private val queuePush: suspend (accountKey: String, bookId: Long) -> Unit,
    /** Is a page on the screen? */
    private val isReading: () -> Boolean = { false },
    /** Does the network cost by the megabyte? Then nothing is fetched to listen to while she only reads. */
    private val isMetered: () -> Boolean = { false },
    private val now: () -> Long = System::currentTimeMillis,
) {
    var native: NativeMaps? = null

    /** Everything about a book and its recording, as it is right now. */
    private class Both(val account: Account, val r: RecordingEntity, val saved: TieEntity, val page: ProgressState, val audio: ListeningState, val map: NativeMaps.Match?) {
        val tie: Tie? get() = saved.tie
    }

    private suspend fun both(bookId: Long): Both? {
        val account = accounts.current() ?: return null
        val r = audio.recordingOf(account.key, bookId)?.takeIf { bookId > 0 && (!it.itemId.isFolderAudio || it.audio == DownloadState.READY) } ?: return null
        val job = coroutineContext[InBackground]
        if (job != null && !job.accepts(r)) return null
        val map = if (native.deviceOwned(r)) null else native?.match(account, r) ?: return null
        return Both(account, r, audio.tie(account.key, r.itemId) ?: TieEntity(account.key, r.itemId), dao.state(account.key, bookId)?.toState() ?: ProgressState(), listening.state(account.key, r.itemId), map)
    }

    /** A Read tap may warm the timings, never the audio. Installation can outlive this opening. */
    internal suspend fun prepareReading(book: Long, item: String, fromPlayer: Boolean, scope: CoroutineScope) {
        val account = accounts.current() ?: return
        val r = audio.recordingOf(account.key, book)?.takeIf { it.itemId == item } ?: return
        val heard = listening.state(account.key, item)
        val live = listening.playing == item
        val positions = progress.native ?: return
        val maps = native ?: return
        if (heard.status == ReadStatus.FINISHED || heard.conflict != null ||
            (heard.seconds ?: 0.0) <= 0 && !live || positions.hasConflict(book) ||
            !positions.readFromAudio(r, fromPlayer, live) || maps.match(account, r) != null) return
        // Keep downloaded pairs inside the ordinary opening budget. For a stream this
        // can be the first request for the entire timing file, even after hours of listening.
        val warming = scope.launch(Dispatchers.IO) { maps.prepare(account, book) }
        withTimeoutOrNull(if (r.audio == DownloadState.READY) 750L else 6_000L) { warming.join() }
    }

    /** Resolve a single passage before Readium draws. Ask permits looking, never an ongoing
     * follow or an edit. In particular never run speech recognition to fill a missing cue. */
    internal suspend fun openPassage(
        book: OpenBook, item: String, fromPlayer: Boolean, previous: Passage? = null,
        sample: suspend (RecordingEntity) -> ListeningPoint? = { r ->
            val s = listening.state(r.accountKey, r.itemId)
            s.seconds?.let { ListeningPoint(it, s.localRevision) }
        },
    ): Passage? {
        val id = book.bookId
        val b = both(id) ?: return null
        val r = b.r
        if (b.account != book.account || r.itemId != item || r.separated || r.proof != Proof.PROVEN ||
            b.page.conflict != null || b.page.status == ReadStatus.FINISHED ||
            b.map?.places == Places.APART) return null

        val point = sample(r) ?: return null
        val explicit = fromPlayer || point.live
        suspend fun eligible(): Boolean {
            if (progress.native?.hasConflict(id) == true) return false
            if (b.map != null) return progress.native?.readFromAudio(r, fromPlayer, point.live) == true
            val opened = dao.book(r.accountKey, id)?.lastOpenedAt ?: 0L
            val untouched = b.page.status == ReadStatus.NOT_STARTED && b.page.locatorJson == null &&
                b.page.baseline == null && !b.page.markPending
            return places() != Places.APART && (explicit || untouched ||
                (listening.state(r.accountKey, item).lastListenedAt ?: 0L) > opened)
        }

        // Don't parse the entire EPUB when the saved page already wins.
        if (!eligible()) return null
        val retained = previous?.takeIf { it.pageRevision == b.page.localRevision &&
            it.point.revision == point.revision && it.proof == r.proofOf }
        suspend fun locate(at: ListeningPoint): Place? {
            if (!(at.second > 0 && at.second < r.seconds)) return null
            return texts.of(id) { words ->
                val cues = b.map?.known ?: if (r.proofOf == checksum(words, r)) known(r, words) else null
                cues?.wordAt(at.second)?.let { words.place(it) }
            }
        }
        // Parsing a cold EPUB can straddle a playback checkpoint. Sample again outside
        // the text lock and resolve the live word against the now-warm text.
        val first = retained?.point ?: point
        val initial = locate(first)
        val at = if (retained == null && point.live) sample(r)?.takeIf { it.live } ?: return null else first
        val place = (if (at == first) initial else locate(at)) ?: return null

        // No voice, text or installation locks under the page and recording locks.
        progress.whileOpening(book) {
            listening.locked(item) {
                dao.together {
                    val heard = listening.state(r.accountKey, item)
                    if (heard.localRevision != at.revision || heard.conflict != null ||
                        heard.onlyFollowed || heard.status == ReadStatus.FINISHED ||
                        progress.placeOf(b.account, id) != b.page || !isSame(b) || !eligible()) return@together
                    book.showPassage(place)
                }
            }
        }
        return if (book.listeningPage == null) null else Passage(at, b.page.localRevision, r.proofOf)
    }

    private suspend fun Both.permitted() = if (map == null) places() != Places.APART else
        page.conflict == null && audio.conflict == null && native?.permitted(r.bookId, map) == true

    /** Whoever asks first for what the servers say gets the true answer. Null: there's no recording of it. */
    suspend fun look(bookId: Long): Look? = both(bookId)?.let { b ->
        // A hosted preview belongs to its original operation. Never turn it into a local follow action.
        if (b.map != null) {
            progress.native?.arrange(b.account, b.r)
            return@let Look(Step.NOTHING, b.map.places)
        }
        val p = places(); val isProven = b.r.proof == Proof.PROVEN
        Look(OnePlace.step(p, isProven, b.tie, b.page, b.audio, b.account.hasServer), p, isProven && b.audio.status == ReadStatus.FINISHED && b.page.status == ReadStatus.READING, b.audio.conflict?.takeIf { isProven && p != Places.APART && b.page.conflict == null })
    }

    /** Asks Audiobookshelf where she is in the recording. Her phone may have gone on. */
    suspend fun ask(bookId: Long) { both(bookId)?.takeIf { it.map == null }?.let { b -> try { listening.ask(b.r.itemId) } catch (e: ServerException) { SrLog.i("one", "book $bookId is opened without the server's place: ${e.message}") } } }

    /** The chapter of the ebook that's read at that second, if it was heard beforehand. The recording may call its own chapters anything. */
    suspend fun chapterAt(bookId: Long, second: Double): Int? = both(bookId)?.let { b ->
        texts.of(bookId) { w -> (b.map?.known ?: known(b.r, w))?.wordNear(second)?.let(w.text::chapterOf) }
    }

    /**
     * Her answer in the ebook to the place [shown] of another device, and it's about the page as well: the page goes there,
     * or the audio comes to the page. That one is found first, and everything saved in one go: until then nothing is sent, and if it isn't found, she's asked again the next time.
     */
    suspend fun answer(bookId: Long, shown: ServerListening, there: Boolean): Followed {
        if (both(bookId)?.let { it.map == null } != true) return Followed.NOT_NOW
        if (!there) return audioFollows(bookId, asked = true, instead = shown)
        if (shown.finished) return if (listening.markFinished(bookId, shown)) Followed.DONE else Followed.NOT_NOW
        // Her phone's place counts from here on, also if its page can't be found right now. Then the page follows later, as always.
        return if (both(bookId)?.let { listening.answer(it.r.itemId, shown, there = true) } == null) Followed.NOT_NOW else pageFollows(bookId, asked = true)
    }

    suspend fun isProven(bookId: Long) = both(bookId)?.r?.proof == Proof.PROVEN

    // ---- is it the same book? ----

    /**
     * Listens at a quarter, half and three quarters. All three in the text and in order: from here on one place may
     * follow the other. Otherwise it's an abridged or another version, and they stay apart. False: it couldn't be done
     * now, for want of a network, say, and is due again.
     */
    suspend fun prove(bookId: Long): Boolean { return prove(both(bookId) ?: return true, null) }

    /** An explicit analysis may start before the book is opened. Never stream it or move either place.
     * Null means the reader interrupted us or the pair changed. */
    suspend fun proveLocal(r: RecordingEntity, gentle: Boolean, wanted: suspend () -> Boolean): Boolean? {
        val b = both(r.bookId)?.takeIf { it.r.target == r.target && it.r.files == r.files } ?: return null
        return try { prove(b, wanted, gentle) } catch (_: Busy) { null }
    }

    private suspend fun prove(b: Both, wanted: (suspend () -> Boolean)?, gentle: Boolean = false): Boolean {
        if (b.map != null) return true
        val bookId = b.r.bookId
        val spoken = b.r.language.orEmpty().lowercase()
        // The model knows English. Without a word about the language it finds out by itself.
        if (spoken.isNotEmpty() && !spoken.startsWith("en")) return settle(b, Proof.DIFFERENT, "")
        return texts.of(bookId) { words ->
            val sum = checksum(words, b.r)
            if (b.r.proof != Proof.UNKNOWN && b.r.proofOf == sum) return@of true
            val found = ArrayList<Spoken>()
            for (part in listOf(.25, .5, .75)) {
                val at = b.r.seconds * part
                val h = try {
                    ASIDE.firstNotNullOfOrNull {
                        val sample = if (wanted == null) hear(b.r, at + it) else {
                            if (!wanted()) throw Busy()
                            ears.ahead(b.r, (at + it).coerceIn(0.0, (b.r.seconds - 1).coerceAtLeast(0.0)), SAMPLE, gentle) ?: throw Busy()
                        }
                        words.text.find(sample)
                    }
                } catch (e: AudioUnavailable) {
                    audio.markUnavailable(b.account.key, b.r.itemId, e.current)
                    if (wanted != null) throw Busy()
                    return@of false
                } catch (e: IOException) { SrLog.i("one", "recording ${b.r.itemId.take(8)}: not proven yet: ${e.javaClass.simpleName}"); return@of false }
                if (wanted != null && !wanted()) throw Busy()
                if (h == null || found.isNotEmpty() && h.first().word <= found.last().word) return@of settle(b, Proof.DIFFERENT, sum)
                found += h.first()
            }
            settle(b, Proof.PROVEN, sum)
        } ?: if (wanted != null && b.account.isFolder) throw Busy() else false
    }

    private suspend fun settle(b: Both, proof: Proof, sum: String): Boolean {
        if (!native.deviceOwned(b.r)) return false
        // Other files in the meantime: then it was about the old ones.
        val counts = listening.locked(b.r.itemId) { (audio.recording(b.account.key, b.r.itemId)?.files == b.r.files).also { if (it) audio.setProof(b.account.key, b.r.itemId, b.r.bookId, proof, sum) } }
        SrLog.i("one", "recording ${b.r.itemId.take(8)} and book ${b.r.bookId}: ${if (counts) proof else "due again"}")
        return counts
    }

    /** Other words or other files: then nothing that was found out about the two counts any more. */
    private suspend fun isStill(words: BookWords, r: RecordingEntity): Boolean {
        if (r.proofOf == checksum(words, r)) return true
        listening.locked(r.itemId) { audio.setProof(r.accountKey, r.itemId, r.bookId, Proof.UNKNOWN, null) }
        return false
    }

    private suspend fun hear(r: RecordingEntity, start: Double, seconds: Double = SAMPLE): List<Heard> {
        if (!native.deviceOwned(r)) throw IOException("This recording is matched by Pagehound")
        coroutineContext[InBackground]?.let { job ->
            if (job.isBusy() || audio.recordingOf(r.accountKey, r.bookId)?.let(job::accepts) != true) throw Busy()
        }
        return ears.hear(r, start.coerceIn(0.0, (r.seconds - 1).coerceAtLeast(0.0)), seconds)
    }

    /** What's spoken in the seconds from [start] on, as words of the ebook. [near] settles it where two places fit. Null when it isn't sure. Throws [IOException] without a network. */
    suspend fun spoken(bookId: Long, start: Double, near: IntRange? = null): List<Spoken>? {
        val b = both(bookId) ?: return null
        if (b.map != null) return null
        val heard = hear(b.r, start)
        // The whole book, and no other place may fit as well. Only if one does, what's near decides.
        return texts.of(bookId) { w -> w.text.find(heard) ?: near?.let { w.text.find(heard, it) } }
    }
    /** Something about the words themselves. Null when the ebook isn't here. */
    suspend fun <T> words(bookId: Long, use: suspend (BookWords) -> T): T? = texts.of(bookId, use)

    /**
     * In the background: is it the same text, and which side has to follow? The page of an open book is left to its
     * reader. The audio goes along also when she only switches the device off, as one does with a book: her phone goes
     * on from there. When both have moved, she's asked the next time she opens it.
     *
     * [byReader]: its open reader asks, while she reads. Then the audio goes along too.
     */
    suspend fun arrange(bookId: Long, byReader: Boolean = false, expected: String? = null, localOnly: Boolean = false): Arranged {
        val b = both(bookId) ?: return Arranged.DONE
        if (expected != null && b.r.itemId != expected || localOnly && b.r.audio != DownloadState.READY) return Arranged.DONE
        if (b.map != null) {
            progress.native?.arrange(b.account, b.r)
            return Arranged.DONE
        }
        if (places() == Places.APART) return Arranged.DONE
        val isOpen = progress.isOpen(b.account, bookId)
        // One book's words at a time. The pages that turn with the voice, or a page she looks for, would have to wait.
        if (listening.playing.let { it != null && it != b.r.itemId } || !isOpen && isReading()) return Arranged.BUSY
        if (byReader && b.r.audio != DownloadState.READY && isMetered()) return Arranged.LATER
        val isHere = isOpen && isReading(); val isShown = isHere && !byReader
        if (isShown && b.r.proof != Proof.UNKNOWN) return Arranged.DONE
        // Asked again before each sample: she may begin to read or to listen in the meantime.
        val playing = listening.playing
        return try { withContext(InBackground(b.r, localOnly) { isReading() && !(isHere && progress.isOpen(b.account, bookId)) || listening.playing.let { it != null && it != playing } }) { arrange(b, isOpen, isShown) } } catch (_: Busy) { Arranged.BUSY }
    }

    private suspend fun arrange(b: Both, isOpen: Boolean, isShown: Boolean): Arranged {
        val bookId = b.r.bookId
        if (!prove(bookId)) return Arranged.LATER
        if (!isProven(bookId)) return Arranged.DONE
        if (places() == Places.ASK || isShown || listening.playing != null) return Arranged.DONE
        // What her phone has heard first. Otherwise it would only turn up after this one was moved.
        try { listening.ask(b.r.itemId) } catch (e: ServerException) { SrLog.i("one", "not asked: ${e.message}"); return Arranged.LATER }
        val f = when (look(bookId)?.step) { Step.PAGE_FOLLOWS -> if (isOpen) Followed.DONE else pageFollows(bookId); Step.AUDIO_FOLLOWS -> audioFollows(bookId, exactly = isOpen && isReading()); else -> Followed.DONE }
        return when (f) { Followed.NO_NETWORK -> Arranged.LATER; Followed.NOT_FOUND -> Arranged.NOT_FOUND; Followed.NOT_NOW -> Arranged.BUSY; else -> Arranged.DONE }
    }

    /** What's done in the background gives way as soon as it [isBusy]. */
    private class InBackground(val recording: RecordingEntity, val localOnly: Boolean, val isBusy: () -> Boolean) :
        AbstractCoroutineContextElement(InBackground) {
        fun accepts(r: RecordingEntity) = recording.accountKey == r.accountKey && recording.itemId == r.itemId &&
            recording.bookId == r.bookId && (!localOnly || r.audio == DownloadState.READY)
        companion object : CoroutineContext.Key<InBackground>
    }
    private class Busy : RuntimeException()

    // ---- finding ----

    /** What was heard of a recording beforehand, and how many pieces that was. */
    private class Table(val r: RecordingEntity, val of: String, val count: Int, val known: Known)
    @Volatile private var table: Table? = null

    /** What's known of the whole recording. Null: nothing. Only for the text in hand, never for the one it was before. */
    private suspend fun known(r: RecordingEntity, words: BookWords): Known? {
        val of = checksum(words, r)
        val count = audio.countHeard(r.accountKey, r.itemId, of).takeIf { it > 0 } ?: return null
        table?.takeIf { it.r.itemId == r.itemId && it.r.accountKey == r.accountKey && it.of == of && it.count == count }?.let { return it.known }
        val pieces = Pieces.of(AudioText.files(r.files))
        return Pieces.known(audio.heard(r.accountKey, r.itemId, of).mapNotNull { h -> pieces.getOrNull(h.piece)?.let { Pieces.unpack(it, h.words!!) } }).also { table = Table(r, of, count, it) }
    }
    suspend fun known(bookId: Long): Known? = both(bookId)?.takeIf { it.r.proof == Proof.PROVEN }?.let { b ->
        if (b.map != null) b.map.known.takeUnless { b.map.places == Places.APART }
        else texts.of(bookId) { known(b.r, it) }
    }

    /** The word that's spoken where the audio is. */
    private suspend fun spokenWord(b: Both, words: BookWords): Int? {
        if (b.map != null) return b.audio.seconds?.let(b.map.known::wordAt)
        if (b.saved.audioWordOf == b.audio.localRevision) return b.saved.audioWord
        val at = b.audio.seconds ?: return null
        // In the credits, she's at the first word.
        if (b.r.firstSecond != null && at <= b.r.firstSecond) return b.r.firstWord
        val known = known(b.r, words)?.wordAt(at)
        // The words before that second: they're the ones she has heard.
        for (aside in listOf(0.0, -10.0)) {
            val word = known ?: words.text.find(hear(b.r, at - SAMPLE + 3 + aside))?.let { Known(it).wordNear(at) } ?: continue
            keep(b) { if (listening.state(b.account.key, b.r.itemId).localRevision == b.audio.localRevision) it.copy(audioWord = word, audioWordOf = b.audio.localRevision) else it }
            return word
        }
        return null
    }

    /** The first word of her page. */
    private suspend fun pageWord(b: Both, words: BookWords): Int? =
        if (b.saved.pageWordOf == b.page.localRevision) b.saved.pageWord
        else b.page.locatorJson?.let { words.word(Place(it, b.page.spineIndex, b.page.totalProgression)) } ?: b.page.baseline?.let { words.word(it) }

    private suspend fun seek(b: Both, words: BookWords, word: Int): Begin? {
        val table = known(b.r, words)
        table?.secondOf(word)?.let { return Begin(it, word) }
        val s = Seek(words.text, b.r.seconds, AudioText.chapters(b.r.chapters).map { it.start } + AudioText.files(b.r.files).map { it.start }) { hear(b.r, it) }
        val near = table?.around(word, SAMPLE)?.toList()?.filterNotNull().orEmpty()
        // One of those can be wrong, and mustn't hide a word. So once more without them.
        val first = if (near.isEmpty()) null else s.find(word, near, atMost = 8)
        val before = s.samples
        val known = listOfNotNull(b.tie?.let { t -> t.word?.let { Spoken(t.second, it) } }, b.r.firstWord?.let { w -> b.r.firstSecond?.let { Spoken(it, w) } })
        return (first ?: s.find(word, known, atMost = Seek.MOST - before)).also { SrLog.i("one", "recording ${b.r.itemId.take(8)}: a word was ${if (it == null) "not " else ""}found with ${if (first == null) before + s.samples else before} samples") }
    }

    /** Is the recording still what it was in [b]? Its server can put other files in its place at any time, and then a second means something else. */
    private suspend fun isSame(b: Both): Boolean {
        val r = audio.recording(b.account.key, b.r.itemId) ?: return false
        if (r.bookId != b.r.bookId || r.files != b.r.files || r.proof != b.r.proof || r.proofOf != b.r.proofOf ||
            r.separated != b.r.separated || r.itemId.isFolderAudio && r.audio != DownloadState.READY) return false
        return if (b.map == null) native.deviceOwned(r) else native?.still(b.account, r, b.map) == true
    }

    private suspend fun keep(b: Both, how: suspend (TieEntity) -> TieEntity) = listening.locked(b.r.itemId) {
        dao.together { if (isSame(b)) audio.upsertTie(how(audio.tie(b.account.key, b.r.itemId) ?: b.saved)) }
    }

    /** Which saved page of hers is it? For [pageBegins]: she may turn on while its first word is looked up. */
    suspend fun pageRevision(bookId: Long): Long? = both(bookId)?.page?.localRevision

    /** The reader knows the first word on her page, which was saved as [revision]. A saved place alone is only a position in the chapter, and can be a few pages off. */
    suspend fun pageBegins(bookId: Long, word: Int, revision: Long) = quietly("book $bookId: the first word of a page wasn't noted") {
        val b = both(bookId)?.takeIf { it.r.proof == Proof.PROVEN } ?: return@quietly
        keep(b) { if (dao.state(b.account.key, bookId)?.localRevision == revision) it.copy(pageWord = word, pageWordOf = revision) else it }
    }

    /**
     * The first word of the ebook that's read aloud. One sample can mislead: the credits say the title, which may be
     * anywhere in the text. So the next one has to go on from there.
     */
    private suspend fun firstSpoken(b: Both, words: BookWords): Spoken? {
        b.r.firstWord?.let { w -> b.r.firstSecond?.let { return Spoken(it, w) } }
        var before: List<Spoken>? = null
        for (i in 0 until 24) {
            val h = words.text.find(hear(b.r, i * STRIDE))
            val a = before
            if (h != null && a != null && h.first().word in a.last().word - 12..a.last().word + 60) {
                audio.setFirst(b.account.key, b.r.itemId, b.r.bookId, a.first().word, a.first().at)
                return a.first()
            }
            before = h
        }
        return null
    }

    /** Where the audio is, as a page of the ebook. Its chapters may have other names in the recording. Null when it isn't known. */
    suspend fun audioPlace(bookId: Long): Pair<Int, ChapterSpot>? = both(bookId)?.takeIf { it.r.proof == Proof.PROVEN }?.let { b ->
        if (b.map != null && !b.permitted()) return@let null
        try { texts.of(bookId) { words -> if (b.map != null || isStill(words, b.r)) spokenWord(b, words)?.let { words.spot(it) } else null } } catch (_: IOException) { null }
    }

    /** Has the voice stopped among [shown], the words on her page? Then they're together already, and nothing has to move. */
    suspend fun stopsWithin(bookId: Long, shown: IntRange): Boolean {
        val b = both(bookId)?.takeIf { it.r.proof == Proof.PROVEN } ?: return false
        if (b.map != null) return b.permitted() && b.audio.seconds?.let(b.map.known::wordAt)?.let { it in shown } == true
        val word = try { texts.of(bookId) { words -> if (isStill(words, b.r)) spokenWord(b, words) else null } } catch (_: IOException) { null }
        return word != null && word in shown && save(b, { it }, { it }, moves = null) { p, a ->
            copy(pageRevision = p.localRevision, audioRevision = a.localRevision, word = word, second = a.seconds, led = if (OnePlace.hasMoved(b.tie, b.page)) null else led, pageWord = shown.first, pageWordOf = p.localRevision)
        } == Followed.DONE
    }

    // ---- following ----

    /**
     * The page goes to where the audio is. [asked]: she has said so; then a page that has moved too gives way. An open
     * reader goes there at once.
     */
    suspend fun pageFollows(bookId: Long, asked: Boolean = false): Followed = found(bookId, Step.PAGE_FOLLOWS, asked) { b, words ->
        val word = spokenWord(b, words) ?: return@found Followed.NOT_FOUND
        val place = words.place(word); val note = note(b, words)
        save(b, { page -> OnePlace.follow(page, place) }, { it }, moves = Side.PAGE) { page, heard ->
            copy(pageRevision = page.localRevision, audioRevision = heard.localRevision, word = word, second = heard.seconds, led = Side.AUDIO, pageNote = note,
                pageWord = word, pageWordOf = page.localRevision, audioWord = word, audioWordOf = heard.localRevision)
        }
    }

    /**
     * The audio goes to where the page is. Not while the voice reads. [exactly]: only if the reader has said which word
     * the page begins with. [instead]: she was asked about that place of another device, and stays here.
     */
    suspend fun audioFollows(bookId: Long, asked: Boolean = false, exactly: Boolean = false, instead: ServerListening? = null): Followed = found(bookId, Step.AUDIO_FOLLOWS, asked) { b, words ->
        if (listening.playing == b.r.itemId || exactly && b.saved.pageWordOf != b.page.localRevision || instead != null && b.audio.conflict != instead) return@found Followed.NOT_NOW
        val word = pageWord(b, words) ?: return@found Followed.NOT_FOUND
        // A cover or a title page isn't read aloud. From there the voice begins at the beginning.
        val found = if (asked && word < words.text.size / 20 && firstSpoken(b, words)?.let { word <= it.word } == true) null
            else seek(b, words, word) ?: return@found Followed.NOT_FOUND
        val note = audioNote(b, words)
        save(b, { it }, { heard -> OnePlace.follow(if (instead == null) heard else ListeningRules.stayHere(heard, instead), found?.at ?: 0.0, b.r.seconds, asked) }, moves = Side.AUDIO) { page, heard ->
            // The word that's known to be there. It may be one beside hers, or none.
            copy(pageRevision = page.localRevision, audioRevision = heard.localRevision, word = found?.word, second = heard.seconds, led = Side.PAGE, audioNote = note,
                pageWord = word, pageWordOf = page.localRevision, audioWord = found?.word, audioWordOf = if (found?.word != null) heard.localRevision else null)
        }
    }

    /**
     * The voice has turned the page, which begins with [first]. Saved like a page of hers, and tied to where the audio
     * is. [wordAt]: the word that's read at a second, if it's known. It isn't sent page by page: [stopped] sends it with the voice's own place, but only if that [isThere]: on this page, and not skipped to elsewhere.
     * Every 5 minutes it's sent anyway. Heard to the end, the book is finished already, and the way back to her own page stays.
     */
    private var sentAt = 0L
    suspend fun voiceTurned(bookId: Long, first: Int, stopped: Boolean = false, isThere: (second: Double) -> Boolean = { true }, wordAt: (second: Double) -> Int?): Followed {
        val b = both(bookId)?.takeIf { it.r.proof == Proof.PROVEN && it.permitted() && it.audio.status != ReadStatus.FINISHED && (!stopped || it.audio.seconds?.let(isThere) == true) } ?: return Followed.NOT_NOW
        if (b.map != null && (b.map.known.secondOf(first) == null || !b.map.known.current())) return Followed.NOT_NOW
        return texts.of(bookId) { words ->
            val place = words.place(first); val note = note(b, words)
            save(b, { page -> OnePlace.follow(page, place) }, { it }, moves = null) { page, heard ->
                val word = heard.seconds?.let(wordAt)
                copy(pageRevision = page.localRevision, audioRevision = heard.localRevision, word = word, second = heard.seconds, led = Side.AUDIO, pageNote = note,
                    pageWord = first, pageWordOf = page.localRevision, audioWord = word ?: audioWord, audioWordOf = if (word != null) heard.localRevision else audioWordOf)
            }.also { if (b.map == null && it == Followed.DONE && (stopped || now() - sentAt > SEND)) { sentAt = now(); quietly("sending a page wasn't queued") { queuePush(b.account.key, bookId) } } }
        } ?: Followed.NOT_NOW
    }

    /** The voice stops on the page it was found on, which begins with [first]. She may turn it in the next moment, so nothing is looked for. */
    suspend fun stopped(bookId: Long, first: Int, isThere: (second: Double) -> Boolean = { true }, wordAt: (second: Double) -> Int?): Followed {
        val b = both(bookId)?.takeIf { it.r.proof == Proof.PROVEN && it.permitted() && it.audio.status != ReadStatus.FINISHED && it.audio.seconds?.let(isThere) == true } ?: return Followed.NOT_NOW
        val word = b.audio.seconds?.let(wordAt)
        if (b.map != null && (word == null || b.map.known.wordAt(b.audio.seconds) != word)) return Followed.NOT_NOW
        return save(b, { it }, { it }, moves = null) { p, a ->
            copy(pageRevision = p.localRevision, audioRevision = a.localRevision, word = word, second = a.seconds, led = if (OnePlace.hasMoved(b.tie, b.page)) null else led, pageWord = first, pageWordOf = p.localRevision,
                audioWord = word ?: audioWord, audioWordOf = if (word != null) a.localRevision else audioWordOf)
        }
    }

    /** [step]: what has to be true for it, unless she [asked]. */
    private suspend fun found(bookId: Long, step: Step, asked: Boolean, find: suspend (Both, BookWords) -> Followed): Followed {
        val b = both(bookId)?.takeIf { it.map == null && it.r.proof == Proof.PROVEN && places() != Places.APART } ?: return Followed.NOT_NOW
        if (!asked && OnePlace.step(places(), true, b.tie, b.page, b.audio, b.account.hasServer) != step) return Followed.NOT_NOW
        return try { texts.of(bookId) { words -> if (isStill(words, b.r)) find(b, words) else Followed.NOT_NOW } ?: Followed.NOT_NOW } catch (e: IOException) {
            SrLog.i("one", "book $bookId: nothing followed: ${e.javaClass.simpleName}")
            if (e is AudioUnavailable) {
                audio.markUnavailable(b.account.key, b.r.itemId, e.current)
                Followed.FOLDER
            } else if (b.r.itemId.isFolderAudio) Followed.NOT_FOUND else Followed.NO_NETWORK
        }
    }

    /**
     * Saves both places and what they have to do with each other, in one transaction and only if both are still where
     * they were in [b]. The book's lock first, then the recording's, as everywhere.
     */
    private suspend fun save(b: Both, page: (ProgressState) -> ProgressState, heard: (ListeningState) -> ListeningState, moves: Side?, undo: Side? = null, tie: (TieEntity).(ProgressState, ListeningState) -> TieEntity): Followed {
        val key = b.account.key; val item = b.r.itemId
        var counts = false
        var a = b.audio; var p = b.page
        val saved = quietly("book ${b.r.bookId}: what followed wasn't saved") {
            progress.change(b.account, b.r.bookId, follow = { _, _ -> counts && moves == Side.PAGE && p.localRevision != b.page.localRevision },
                action = "undo".takeIf { undo == Side.PAGE },
                audio = ProgressSync.Alongside(around = { body -> listening.locked(item) {
                    val before = listening.state(key, item)
                    if (!isSame(b) || before.localRevision != b.audio.localRevision || before.conflict != b.audio.conflict) return@locked null
                    a = heard(before)
                    if (a != before && listening.playing == item) return@locked null // Whatever else changes the audio's place, the voice has to be silent before.
                    body()
                } }, save = { _, _ -> if (counts) {
                    // In the same transaction as the page. If it fails here, the page isn't saved either.
                    check(isSame(b)) { "the recording has changed" }
                    if (b.map != null && undo == null) check(b.permitted())
                    if (undo == Side.AUDIO) listening.save(key, item, a, action = "undo")
                    else audio.saveState(ListeningStateEntity.of(key, item, a))
                    audio.upsertTie((audio.tie(key, item) ?: b.saved).tie(p, a)) } }),
            ) { now ->
                counts = now.localRevision == b.page.localRevision
                (if (counts) page(now) else now).also { p = it }
            }
        }
        if (saved == null || !counts) return Followed.NOT_NOW // She has moved in the meantime. That's worth more.
        if (moves == Side.PAGE && saved.dirty) quietly("sending a page wasn't queued") { queuePush(key, b.r.bookId) }
        if (a != b.audio && a.dirty) listening.send(item)
        return Followed.DONE
    }

    /** She has read it to the end. Then she needn't hear it any more. Listening on finishes the book by [ListeningSync]. */
    suspend fun readToTheEnd(bookId: Long) = quietly("book $bookId: its recording wasn't finished with it") {
        val b = both(bookId)?.takeIf { it.map == null && bookId < PAGEHOUND_IDS && !it.r.itemId.startsWith("ph:") &&
            it.r.proof == Proof.PROVEN && places() != Places.APART && it.audio.status != ReadStatus.FINISHED } ?: return@quietly
        listening.change(b.account, b.r.itemId) { ListeningRules.finish(it, b.r.seconds, now(), explicit = false) }
        listening.send(b.r.itemId)
    }

    // ---- the way back ----

    /** Where her page was before it followed, if that's somewhere else. */
    suspend fun wayBackForPage(bookId: Long): PageNote? = both(bookId)?.takeIf { it.map == null }?.let { b -> pageNote(b.saved.pageNote)?.takeIf { OnePlace.differs(it, b.page) } }
    suspend fun wayBackForAudio(bookId: Long): AudioNote? = both(bookId)?.takeIf { it.map == null }?.let { b -> audioNote(b.saved.audioNote)?.takeIf { OnePlace.differs(it, b.audio) } }

    /** What each would leave behind if it gave way now. */
    private suspend fun note(b: Both, words: BookWords?) = OnePlace.note(pageNote(b.saved.pageNote), b.tie, b.page)?.lookedUp { r -> words?.word(r)?.let { words.place(it) } }?.asText()
    /** The page that the server's copy of her place means. */
    suspend fun pageOf(bookId: Long, record: ServerRecord): Place? = texts.of(bookId) { w -> w.word(record)?.let { w.place(it) } }
    private suspend fun audioNote(b: Both, words: BookWords?): String? {
        // The page that belongs to that second is the one of the tie. She may have read on since.
        val page = if (!OnePlace.hasMoved(b.tie, b.page)) b.page.locatorJson?.let { Place(it, b.page.spineIndex, b.page.totalProgression) } else b.tie?.word?.let { words?.place(it) }
        return OnePlace.note(audioNote(b.saved.audioNote), b.tie, b.audio, page)?.asText()
    }

    /** She goes back to the page she had. The second that belongs to it comes back with it, without any search. */
    suspend fun pageGoesBack(bookId: Long): Boolean {
        val b = both(bookId)?.takeIf { it.map == null } ?: return false
        val note = pageNote(b.saved.pageNote) ?: return false
        val second = note.second.takeIf { b.map == null && listening.playing != b.r.itemId }
        val heard = if (second == null) b.saved.audioNote else texts.of(bookId) { audioNote(b, it) } ?: audioNote(b, null)
        return save(b, { OnePlace.goBack(it, note) }, { if (second == null) it else OnePlace.goBack(it, AudioNote(second, ReadStatus.READING)) }, moves = Side.PAGE, undo = Side.PAGE) { p, a ->
            val together = note.tied && second != null
            copy(pageRevision = p.localRevision.takeIf { together }, audioRevision = a.localRevision.takeIf { together }, word = note.word, second = second, led = null, pageNote = null, audioNote = heard)
        } == Followed.DONE
    }

    suspend fun audioGoesBack(bookId: Long): Boolean {
        val b = both(bookId)?.takeIf { it.map == null } ?: return false
        val note = audioNote(b.saved.audioNote) ?: return false
        val page = note.page.takeIf { b.map == null }
        val hers = if (page == null) null else texts.of(bookId) { note(b, it) } ?: note(b, null)
        return save(b, { if (page == null) it else OnePlace.goBack(it, PageNote(page, null, ReadStatus.READING, page.totalProgression)) }, { OnePlace.goBack(it, note) }, moves = if (page == null) Side.AUDIO else Side.PAGE, undo = Side.AUDIO) { p, a ->
            val together = note.tied && page != null && note.seconds != null
            copy(pageRevision = p.localRevision.takeIf { together }, audioRevision = a.localRevision.takeIf { together }, word = note.word, second = note.seconds, led = null, audioNote = null, pageNote = if (page == null) pageNote else hers)
        } == Followed.DONE
    }

    /** She turned a page, answered, or marked the book: the older page isn't offered any more. */
    suspend fun forgetPage(bookId: Long) { both(bookId)?.let { b -> if (b.saved.pageNote != null) keep(b) { it.copy(pageNote = null) } } }

    private companion object {
        const val SAMPLE = 15.0
        const val STRIDE = 13.0
        const val SEND = 5 * 60_000L
        /** Where nothing is found, a little further on: there may be music. */
        val ASIDE = listOf(0.0, 100.0, 240.0)
        /** Words on a page of hers, at most. */
        const val A_PAGE = 450
    }
}
