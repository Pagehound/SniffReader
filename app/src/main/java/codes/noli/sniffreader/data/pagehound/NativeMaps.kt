package codes.noli.sniffreader.data.pagehound

import android.net.Uri
import android.util.JsonReader
import android.util.JsonToken
import androidx.room.withTransaction
import codes.noli.sniffreader.data.KeyedMutex
import codes.noli.sniffreader.data.LibraryFiles
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.BookText
import codes.noli.sniffreader.domain.Known
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.Words
import codes.noli.sniffreader.domain.isFolderAudio
import codes.noli.sniffreader.listen.AudioStore
import codes.noli.sniffreader.reader.BookTexts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

private const val MAX_MAP = 32L * 1024 * 1024
private const val MAX_WORDS = 800_000
private const val PREFIX = "pagehound1:"
private const val STREAM = "stream-"
private fun sha() = MessageDigest.getInstance("SHA-256")
private fun MessageDigest.hex() = digest().toHexString()
private fun hash(value: String) = sha().apply { update(value.toByteArray()) }.hex()

/** No local fallback for a hosted pair, even before the first sync or after revocation. */
internal suspend fun NativeMaps?.deviceOwned(r: RecordingEntity): Boolean {
    val hostedAudio = r.itemId.startsWith("ph:")
    val hostedBook = r.bookId >= PAGEHOUND_IDS
    if (!hostedBook && !hostedAudio) return true
    if (hostedBook && !r.itemId.isFolderAudio || r.separated || r.bookId <= 0) return false
    return this != null && mixedAllowed(r)
}

/** Immutable copy of just the cues. Neither the server's JSON tree nor another copy of the book stays in memory. */
internal class MapCues(val words: IntArray, val seconds: DoubleArray, val gaps: DoubleArray) {
    fun known() = Known(words, seconds, gaps)

    fun write(file: File): String {
        val digest = sha()
        file.outputStream().use { stream ->
            val output = DataOutputStream(DigestOutputStream(stream, digest).buffered())
            output.writeInt(words.size)
            for (i in words.indices) { output.writeInt(words[i]); output.writeDouble(seconds[i]) }
            output.writeInt(gaps.size)
            for (value in gaps) output.writeDouble(value)
            output.flush()
            stream.fd.sync()
        }
        return digest.hex()
    }

    companion object {
        fun read(file: File, expected: String): MapCues {
            require(file.length() in 1..MAX_MAP)
            val digest = sha()
            return DataInputStream(DigestInputStream(file.inputStream(), digest).buffered()).use { input ->
                val n = input.readInt()
                require(n in 1..MAX_WORDS && 12L * n + 8 <= file.length())
                val words = IntArray(n)
                val seconds = DoubleArray(n)
                for (i in 0 until n) { words[i] = input.readInt(); seconds[i] = input.readDouble() }
                val count = input.readInt()
                require(count in 0..2 * (MAX_WORDS + 1) && count % 2 == 0 && 12L * n + 8 + 8L * count == file.length())
                val gaps = DoubleArray(count) { input.readDouble() }
                require(input.read() == -1 && digest.hex() == expected)
                MapCues(words, seconds, gaps)
            }
        }
    }
}

/** Read /v1/maps as a stream. A complete novel can have millions of JSON numbers. */
internal class MapVerifier(
    private val ebook: JsonObject,
    private val audio: JsonObject,
    private val duration: Double,
    private val text: BookText,
) {
    private fun JsonReader.number(): String {
        require(peek() == JsonToken.NUMBER)
        return nextString()
    }
    private fun JsonReader.int() = number().toIntOrNull()?.takeIf { it >= 0 } ?: invalidReply()
    private val durationMs = (duration * 1000).toLong()
    private fun JsonReader.millis() = number().toLongOrNull()?.takeIf { it in 0..durationMs }
        ?.div(1000.0) ?: invalidReply()
    private fun JsonReader.string(): String {
        require(peek() == JsonToken.STRING)
        return nextString()
    }
    private inline fun JsonReader.fields(required: Set<String>, field: (String) -> Unit) {
        val missing = required.toMutableSet()
        beginObject()
        while (hasNext()) {
            val key = nextName()
            require(missing.remove(key))
            field(key)
        }
        endObject()
        require(missing.isEmpty())
    }

    private fun JsonReader.tracks() {
        var offset = 0.0
        val tracks = audio.array("tracks")
        require(tracks.isNotEmpty() && NativeMedia.generation(tracks.map { it.text("sha256") }) == audio.text("generation"))
        beginArray()
        for (track in tracks) {
            val length = track.num("seconds")
            require(length > 0 && track.integer("bytes") > 0)
            fields(setOf("sha256", "bytes", "seconds", "offset")) {
                when (it) {
                    "sha256" -> require(string() == track.text("sha256"))
                    "bytes" -> require(number().toLongOrNull() == track.integer("bytes"))
                    "seconds" -> require(abs(number().toDouble() - length) < 0.000001)
                    "offset" -> require(abs(number().toDouble() - offset) < 0.000001)
                }
            }
            offset += length
        }
        endArray()
        require(abs(offset - duration) < 0.000001)
    }

    private fun JsonReader.spine() {
        beginArray()
        text.eachChapter { chapter, tokens ->
            val digest = sha()
            for ((i, token) in tokens.withIndex()) {
                if (i > 0) digest.update(32.toByte())
                digest.update(token.toByteArray())
            }
            fields(setOf("words", "sha256")) {
                if (it == "words") require(int() == text.wordsOf(chapter).count())
                else require(string() == digest.hex())
            }
        }
        endArray()
    }

    suspend fun verify(source: InputStream): MapCues {
        require(Words.VERSION == 1 && text.size in 1..MAX_WORDS && duration.isFinite() && duration > 0)
        val context = coroutineContext
        val limited = object : FilterInputStream(source) {
            var remaining = MAX_MAP
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                context.ensureActive()
                val read = super.read(b, off, minOf(len.toLong(), remaining + 1).toInt())
                if (read > 0) { remaining -= read; require(remaining >= 0) }
                return read
            }
        }
        val words = IntArray(text.size)
        val seconds = DoubleArray(text.size)
        var count = 0
        var gaps = DoubleArray(16)
        var boundaries = 0
        JsonReader(limited.reader()).use { reader -> with(reader) {
            fields(setOf("id", "ebook", "audio", "ebookGeneration", "audioGeneration", "version", "tracks", "spine", "anchors", "gaps")) {
                when (it) {
                    "id" -> require(string() == ebook.text("mapId"))
                    "ebook" -> require(string() == ebook.text("id"))
                    "audio" -> require(string() == audio.text("id"))
                    "ebookGeneration" -> require(string() == ebook.text("generation"))
                    "audioGeneration" -> require(string() == audio.text("generation"))
                    "version" -> require(int() == Words.VERSION)
                    "tracks" -> tracks()
                    "spine" -> spine()
                    "anchors" -> {
                        beginArray()
                        var lastSpine = -1
                        var lastParagraph = -1
                        while (hasNext()) {
                            require(count < text.size)
                            beginArray()
                            val at = millis(); val word = int(); val spine = int(); val paragraph = int()
                            endArray()
                            require(spine < text.chapters && word in text.wordsOf(spine))
                            require(at < durationMs / 1000.0)
                            require(count == 0 || word > words[count - 1] && at > seconds[count - 1])
                            require(spine != lastSpine || paragraph >= lastParagraph)
                            lastSpine = spine; lastParagraph = paragraph
                            words[count] = word; seconds[count++] = at
                        }
                        endArray()
                    }
                    "gaps" -> {
                        beginArray()
                        while (hasNext()) {
                            beginArray()
                            val start = millis(); val end = millis()
                            endArray()
                            require(start < end && (boundaries == 0 || start >= gaps[boundaries - 1]))
                            if (boundaries > 0 && start == gaps[boundaries - 1]) gaps[boundaries - 1] = end
                            else {
                                require(boundaries < (MAX_WORDS + 1) * 2)
                                if (boundaries == gaps.size) gaps = gaps.copyOf(gaps.size * 2)
                                gaps[boundaries++] = start; gaps[boundaries++] = end
                            }
                        }
                        endArray()
                    }
                }
            }
            require(peek() == JsonToken.END_DOCUMENT)
        } }
        require(count > 0)
        var gap = 0
        for (i in 0 until count) {
            while (gap < boundaries && gaps[gap + 1] <= seconds[i]) gap += 2
            require(gap == boundaries || seconds[i] < gaps[gap])
        }
        return MapCues(words.copyOf(count), seconds.copyOf(count), gaps.copyOf(boundaries))
    }
}

/**
 * The Room proof is the commit record. Each immutable payload lives beside its private EPUB. A failed or
 * interrupted transfer cannot overwrite the previous proof, first spoken word, tie, notes or either place.
 */
class NativeMaps internal constructor(
    private val db: SniffDb,
    private val client: PagehoundClient,
    private val accounts: AccountStore,
    private val files: LibraryFiles,
    private val text: suspend (Long) -> BookText?,
    private val verifyAudio: suspend (RecordingEntity) -> String?,
    private val audioStamp: suspend (RecordingEntity) -> String?,
) {
    constructor(db: SniffDb, client: PagehoundClient, accounts: AccountStore, files: LibraryFiles, texts: BookTexts, sounds: AudioStore) :
        this(db, client, accounts, files, { id -> texts.of(id) { it.text } }, sounds::verifiedNative, sounds::nativeStamp)

    companion object {
        /** For attaching consent to the advertised result. Actual use also checks the media via [match]. */
        fun installed(r: RecordingEntity, mapId: String): Boolean {
            if (mapId.isBlank() || r.audio == DownloadState.GONE || r.proof != Proof.PROVEN ||
                r.proofOf?.startsWith(PREFIX) != true) return false
            val keys = r.proofOf.split(':')
            return keys.size == 5 && keys[2] == hash(mapId) &&
                (r.audio == DownloadState.READY || keys[3].startsWith(STREAM))
        }

        fun needsReceipt(r: RecordingEntity) = r.audio == DownloadState.READY &&
            r.proofOf?.split(':')?.getOrNull(3)?.startsWith(STREAM) == true
    }

    /** Unmetered, powered and idle. Recheck after waiting, during transfer and before publishing. */
    var canInstall: suspend () -> Boolean = { false }
    var mixedAllowed: suspend (RecordingEntity) -> Boolean = { false }
    var canFollow: suspend (Long) -> Boolean = { true }
    var hasConsent: suspend (Long) -> Boolean = { false }

    // A tap joins a worker installing this book, without waiting for another recording to finish hashing.
    private val installs = KeyedMutex()
    private val loading = Mutex()
    @Volatile private var cached: Match? = null
    private val audio get() = db.audio()
    private fun directory(account: Account, id: Long) = File(files.epub(account, id).parentFile, "$id.maps")

    /** Called also inside catalog projection. Never wait on an installer while holding Room. */
    suspend fun remove(account: Account, bookId: Long) {
        if (bookId < PAGEHOUND_IDS) return
        cached?.takeIf { it.book == bookId }?.known?.retire()
        directory(account, bookId).deleteRecursively()
    }

    private data class Source(
        val ebook: JsonObject,
        val audio: JsonObject,
        val recording: RecordingEntity,
        val login: String,
        val identity: String,
        val places: Places,
        val followRevision: Long,
        val pending: String,
    ) {
        val map get() = ebook.str("mapId")
        val downloaded get() = recording.audio == DownloadState.READY
        fun sameRequest(other: Source?) = other != null && identity == other.identity && login == other.login &&
            // A completed transfer can arrive during setup. Publishing checks its receipt.
            (!downloaded || other.downloaded) &&
            map == other.map && ebook.obj("analysis") == other.ebook.obj("analysis") &&
            recording.analysisRevision == other.recording.analysisRevision && recording.proofOf == other.recording.proofOf &&
            places == other.places && followRevision == other.followRevision && pending == other.pending
    }

    private suspend fun source(account: Account, bookId: Long): Source? {
        if (bookId < PAGEHOUND_IDS || !accounts.isCurrent(account)) return null
        val s = client.current()?.takeIf { it.download && account.binding == it.binding } ?: return null
        if (db.pagehound().journal(s.binding) != null) return null
        val book = db.pagehound().byBook(s.binding, bookId) ?: return null
        val e = book.confirmed
        val mate = db.pagehound().entry(s.binding, e.str("pair")) ?: return null
        val a = mate.confirmed
        val local = book.json
        val other = mate.json
        if (!e.bool("canDownload") || !a.bool("canDownload") || e.str("mapId").isBlank() || a.str("mapId") != e.str("mapId") ||
            e.str("id") != book.item || a.str("id") != mate.item || e.str("kind") != "epub" || a.str("kind") != "audio" ||
            a.str("pair") != book.item || local.str("pair") != mate.item || other.str("pair") != book.item) return null
        val b = db.library().book(account.key, bookId) ?: return null
        if (b.uuid != book.item || b.downloadState != DownloadState.READY || b.lastModified != e.text("generation")) return null
        val r = audio.recording(account.key, mate.audioId) ?: return null
        if (r.bookId != bookId || r.separated || r.audio == DownloadState.GONE ||
            (r.audio != DownloadState.READY && s.expired) || r.files != NativeMedia.files(mate) ||
            abs(AudioText.files(r.files).sumOf { it.seconds } - r.seconds) > 0.000001) return null
        val follow = e.str("follow")
        val places = when (follow.takeIf { it == local.str("follow") && it == other.str("follow") && it == a.str("follow") }) {
            "together" -> Places.TOGETHER
            "ask" -> Places.ASK
            else -> Places.APART
        }
        // The job and map id can change during re-analysis. Reuse requires the exact same pair and originals.
        val identity = hash(listOf(Words.VERSION, account.key, account.libraryId, s.binding, s.instance, s.generation, s.userId,
            bookId, book.item, e.str("_mapLibrary").ifBlank { e.text("library") }, e.text("generation"), e.integer("pairRevision"), r.itemId,
            mate.item, a.str("_mapLibrary").ifBlank { a.text("library") }, a.text("generation"), a.integer("pairRevision"), r.files).joinToString { hash(it.toString()) })
        return Source(e, a, r, s.login, identity, places, e.integer("followRevision"),
            local.str("analysisPending") + other.str("analysisPending"))
    }

    private fun stamp(file: File): String {
        val info = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        require(info.isRegularFile && info.size() > 0)
        return "${info.fileKey()}:${info.size()}:${info.lastModifiedTime()}"
    }

    /** NativeMedia checks the ordered playlist again on open and the validator on each playback range.
     * Once a download completes, only a full cache verification can establish the new stamp. */
    private suspend fun mediaStamp(pair: Source, epub: String, verify: Boolean): String? {
        if (!pair.downloaded) return STREAM + hash("$epub|${pair.identity}")
        val sound = if (verify) verifyAudio(pair.recording) else audioStamp(pair.recording)
        return sound?.let { hash("$epub|$it") }
    }

    private suspend fun checkedStamp(account: Account, pair: Source) =
        mediaStamp(pair, stamp(files.epub(account, pair.recording.bookId)), verify = false)

    /** A download completed after streaming started. Keep the exact proof used for consent
     * only while both the original stream identity and the fully verified cache still match. */
    private suspend fun validStamp(account: Account, pair: Source, expected: String): Boolean {
        if (!pair.downloaded || !expected.startsWith(STREAM)) return expected == checkedStamp(account, pair)
        val r = pair.recording
        val epub = stamp(files.epub(account, r.bookId))
        if (expected != STREAM + hash("$epub|${pair.identity}")) return false
        val receipt = db.pagehound().local(account.binding ?: return false, NativeMedia.receiptKey(r.itemId))
            ?.json?.str("stamp")?.takeIf { it.isNotBlank() } ?: return false
        return receipt == audioStamp(r)
    }

    private suspend fun verifyMedia(account: Account, pair: Source, current: suspend () -> Boolean): String? {
        val r = pair.recording
        val epub = files.epub(account, r.bookId)
        val before = stamp(epub)
        val track = pair.ebook.array("tracks").singleOrNull() ?: return null
        if (epub.length() != track.integer("bytes")) return null
        val context = coroutineContext
        val digest = epub.inputStream().use { NativeMedia.digest(epub.length(), it) { context.ensureActive() } }
        if (digest != track.text("sha256") || NativeMedia.generation(listOf(digest)) != pair.ebook.text("generation")) return null
        if (!current()) return null
        val verified = mediaStamp(pair, before, verify = true) ?: return null
        return verified.takeIf { it == checkedStamp(account, pair) }
    }

    /** A long recording can take minutes to hash. Yield during the file as well as between files. */
    private suspend fun checkMedia(account: Account, pair: Source, current: suspend () -> Boolean) = coroutineScope {
        val work = async { verifyMedia(account, pair, current) }
        while (withTimeoutOrNull(2_000) { work.join() } == null) {
            if (!current()) {
                work.cancel()
                return@coroutineScope null
            }
        }
        work.await()
    }

    private suspend fun download(s: PagehoundSession, id: String, file: File, current: suspend () -> Boolean) {
        require(id.isNotBlank() && id != "." && id != "..")
        client.get(s, "/v1/maps/" + Uri.encode(id)).use { response ->
            if (response.code != 200) throw PagehoundError(response.code)
            val length = response.body.contentLength()
            require(length <= MAX_MAP)
            val input = response.body.byteStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            var nextCheck = 0L
            file.outputStream().use { output ->
                while (true) {
                    coroutineContext.ensureActive()
                    if (total >= nextCheck) {
                        if (!current()) throw IOException("Transfer deferred")
                        nextCheck = total + 1024 * 1024
                    }
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    require(total <= MAX_MAP)
                    output.write(buffer, 0, read)
                }
            }
            require(total > 0 && (length == -1L || total == length))
        }
    }

    /** Automatic work waits for both downloads. Scheduling never hashes the media or parses the map. */
    internal suspend fun waiting(account: Account, s: PagehoundSession): List<PagehoundEntry> {
        if (account.binding != s.binding || !s.download || s.expired) return emptyList()
        return db.pagehound().entries(s.binding).filter { entry ->
            entry.bookId >= PAGEHOUND_IDS && entry.confirmed.str("mapId").isNotBlank() && guarded {
                val pair = source(account, entry.bookId) ?: return@guarded false
                if (!pair.downloaded || pair.pending.isNotEmpty()) return@guarded false
                if (!installed(pair.recording, pair.map)) return@guarded true
                val proof = pair.recording.proofOf.orEmpty().split(':')
                proof[1] != pair.identity || !validStamp(account, pair, proof[3]) ||
                    !File(directory(account, entry.bookId), proof[4]).isFile
            } == true
        }
    }

    /** Explicit Read along. Capture the session and edition before waiting for any ongoing install. */
    suspend fun prepare(account: Account, bookId: Long): Boolean = guarded {
        val s = client.current()?.takeIf { it.download && !it.expired && account.binding == it.binding } ?: return@guarded false
        val entry = db.pagehound().byBook(s.binding, bookId) ?: return@guarded false
        install(account, s, entry, requested = true)
    } ?: false

    suspend fun install(account: Account, s: PagehoundSession, entry: PagehoundEntry): Boolean =
        install(account, s, entry, requested = false)

    /** A superseded request never publishes, even after a fresh sign-in. */
    private suspend fun install(
        account: Account, s: PagehoundSession, entry: PagehoundEntry, requested: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        installs.withLock(account.key, entry.bookId) {
            guarded {
                if (!entry.active || !s.download || s.expired || entry.binding != s.binding || !s.allows(client.current())) return@guarded false
                val id = entry.bookId
                val pair = source(account, id) ?: return@guarded false
                val r = pair.recording
                if (entry.item != pair.ebook.str("id") || entry.confirmed != pair.ebook || pair.login != s.login) return@guarded false
                if (!requested && (!pair.downloaded || pair.pending.isNotEmpty())) return@guarded false
                if (requested && pair.places == Places.APART) return@guarded false
                suspend fun current() = s.allows(client.current()) && pair.sameRequest(source(account, id))
                suspend fun proceed() = (requested || canInstall()) && current()
                val key = PREFIX + pair.identity + ":" + hash(pair.map) + ":"
                // Enter on the verified cues already in use. Leave any replacement to the idle worker.
                if ((requested || r.proofOf?.startsWith(key) == true) && match(account, r) != null) return@guarded current()
                if (pair.pending.isNotEmpty() || !proceed()) return@guarded false
                val dir = directory(account, id)
                val previous = r.proofOf?.substringAfterLast(':')
                // Staging and unreferenced payloads can survive process death. Only the Room pointer is live.
                dir.listFiles()?.filter { it.name != previous }?.forEach { it.delete() }
                if (!files.hasSpace() || !files.hasRoomFor(2 * MAX_MAP)) return@guarded false
                val media = checkMedia(account, pair, ::proceed) ?: return@guarded false
                if (!proceed()) return@guarded false
                dir.mkdirs()
                val staged = File.createTempFile("new", ".part", dir)
                try {
                    try {
                        download(s, pair.map, staged, ::proceed)
                    } catch (e: PagehoundError) {
                        if (e.code == 403) db.withTransaction {
                            if (pair.sameRequest(source(account, id))) {
                                audio.putProof(account.key, r.itemId, id, Proof.UNKNOWN, null)
                                remove(account, id)
                            }
                        }
                        throw e
                    }
                    if (!proceed()) return@guarded false
                    val words = text(id) ?: return@guarded false
                    val cues = staged.inputStream().use { MapVerifier(pair.ebook, pair.audio, r.seconds, words).verify(it) }
                    val digest = cues.write(staged)
                    val pointer = key + media + ":" + digest
                    if (!proceed()) return@guarded false
                    db.withTransaction {
                        if (!proceed()) return@withTransaction false
                        val latest = source(account, id) ?: return@withTransaction false
                        if (!pair.sameRequest(latest) || !validStamp(account, latest, media)) return@withTransaction false
                        coroutineContext.ensureActive()
                        Files.move(staged.toPath(), File(dir, digest).toPath(), StandardCopyOption.ATOMIC_MOVE)
                        check(audio.putProof(account.key, r.itemId, id, Proof.PROVEN, pointer) == 1)
                        audio.setFirst(account.key, r.itemId, id, cues.words.first(), cues.seconds.first())
                        true
                    }.also { published ->
                        if (published) {
                            cached?.takeIf { it.book == id && it.pointer != pointer }?.known?.retire()
                            dir.listFiles()?.filter { it.name != digest }?.forEach { it.delete() }
                        }
                    }
                } finally { staged.delete() }
            } ?: false
        }
    }

    internal class Match(
        val known: Known, val places: Places, val revision: Long, val login: String,
        val book: Long, val pointer: String, val stamp: String,
    )

    internal suspend fun permitted(book: Long, match: Match): Boolean =
        match.places != Places.APART && (match.places != Places.ASK || hasConsent(book)) && canFollow(book)

    /** Also used under the save transaction. Never acquire the storage lease inside Room. */
    internal suspend fun still(account: Account, r: RecordingEntity, match: Match): Boolean = withContext(Dispatchers.IO) {
        guarded {
            if (r.proofOf != match.pointer || r.bookId != match.book) return@guarded false
            val pair = source(account, r.bookId) ?: return@guarded false
            val keys = match.pointer.split(':')
            pair.login == match.login && pair.followRevision == match.revision && pair.places == match.places &&
                pair.recording.proofOf == match.pointer && pair.recording.proof == Proof.PROVEN && keys[1] == pair.identity &&
                validStamp(account, pair, keys[3]) && stamp(File(directory(account, match.book), keys.last())) == match.stamp
        } == true
    }

    internal suspend fun match(account: Account, r: RecordingEntity): Match? = withContext(Dispatchers.IO) {
        guarded {
            val pointer = r.proofOf?.takeIf { r.proof == Proof.PROVEN && it.startsWith(PREFIX) } ?: return@guarded null
            val pair = source(account, r.bookId) ?: return@guarded null
            if (pair.recording.proofOf != pointer || pair.recording.proof != Proof.PROVEN ||
                pair.recording.files != r.files || pair.recording.itemId != r.itemId) return@guarded null
            val keys = pointer.split(':')
            if (keys.size != 5 || keys[1] != pair.identity || !validStamp(account, pair, keys[3])) return@guarded null
            val digest = keys.last()
            if (digest.length != 64 || digest.any { it !in "0123456789abcdef" }) return@guarded null
            val file = File(directory(account, r.bookId), digest)
            val stamp = stamp(file)
            loading.withLock {
                cached?.takeIf { it.pointer == pointer && it.stamp == stamp && it.login == pair.login &&
                    it.places == pair.places && it.revision == pair.followRevision }?.let { return@withLock it }
                val table = MapCues.read(file, digest).known()
                val result = Match(table, pair.places, pair.followRevision, pair.login, r.bookId, pointer, stamp)
                table.checkMap = { still(account, r, result) && permitted(r.bookId, result) }
                cached?.takeIf { it.book == r.bookId }?.known?.retire()
                cached = result
                result
            }
        }
    }

    private suspend fun <T> guarded(block: suspend () -> T): T? = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IllegalStateException) {
        null
    }
}
