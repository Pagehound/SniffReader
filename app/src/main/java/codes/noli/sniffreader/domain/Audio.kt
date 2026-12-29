package codes.noli.sniffreader.domain

/** This namespace never names an Audiobookshelf item. */
const val FOLDER_AUDIO = "folder:"
val String.isFolderAudio get() = startsWith(FOLDER_AUDIO)

/** Was the voice found in the ebook's words? Only then may one place follow the other. DIFFERENT: another translation, say, or abridged. */
enum class Proof { UNKNOWN, PROVEN, DIFFERENT }

data class AudioChapter(val start: Double, val title: String)

/** One file of a recording. [start] is in the whole recording. */
data class AudioFile(val ino: String, val seconds: Double, val size: Long, val start: Double)

/** Chapters and files are kept as text, a line each. */
object AudioText {
    fun chapters(all: List<AudioChapter>) = all.joinToString("\n") { "${it.start}\t${unbroken(it.title)}" }
    fun chapters(text: String): List<AudioChapter> = text.lines().filter { '\t' in it }.map { AudioChapter(it.substringBefore('\t').toDouble(), it.substringAfter('\t')) }
    fun files(all: List<AudioFile>) = all.joinToString("\n") { "${it.ino}\t${it.seconds}\t${it.size}" }
    fun files(text: String): List<AudioFile> {
        var start = 0.0
        return text.lines().filter { it.isNotEmpty() }.map { line -> line.split('\t').let { (ino, seconds, size) -> AudioFile(ino, seconds.toDouble(), size.toLong(), start) }.also { start += it.seconds } }
    }
}

/** Finds the way around in a recording. All times are seconds from its start, whatever file they're in. */
object AudioRules {
    /** The chapter [at] is in, or null when it has none. A name like "003" says as little as no name. */
    fun chapterAt(chapters: List<AudioChapter>, at: Double): Int? = chapters.indexOfLast { it.start <= at + .05 }.takeIf { it >= 0 }

    fun name(chapters: List<AudioChapter>, i: Int): String = chapters[i].title.let { if (it.isBlank() || it.all { c -> c.isDigit() || c.isWhitespace() }) "Chapter ${i + 1}" else it }

    /** Seconds left in the chapter, or in the book without any. */
    fun left(chapters: List<AudioChapter>, at: Double, length: Double): Double {
        val i = chapterAt(chapters, at) ?: return length - at
        return (chapters.getOrNull(i + 1)?.start ?: length) - at
    }

    /** Back to the start of the chapter, or of the one before when it has only just begun. Null: there's nowhere to go. */
    fun beside(chapters: List<AudioChapter>, at: Double, by: Int): Double? {
        val i = chapterAt(chapters, at) ?: return null
        if (by > 0) return chapters.getOrNull(i + 1)?.start
        return if (at - chapters[i].start > 5 || i == 0) chapters[i].start else chapters[i - 1].start
    }

    /** "13 h 32 min", "8 min". */
    fun duration(seconds: Double): String {
        val min = Math.round(seconds / 60).coerceAtLeast(1)
        return if (min < 60) "$min min" else if (min % 60 == 0L) "${min / 60} h" else "${min / 60} h ${min % 60} min"
    }

    fun size(bytes: Long): String = if (bytes >= 1_000_000_000) "%.1f GB".format(java.util.Locale.US, bytes / 1e9) else "${Math.round(bytes / 1e6).coerceAtLeast(1)} MB"
}

/** Bytes of the whole recording, separate from her listening position. Only a verified download is complete. */
data class AudioDownload(val accountKey: String, val itemId: String, val saved: Long, val total: Long, val active: Boolean) {
    val percent: Int? get() = if (total > 0) (saved * 100.0 / total).toInt().coerceIn(0, 99) else null
}

/** What the Listen button does. */
enum class ListenStep { LISTEN, WAITING_FOR_WIFI, FOLDER }

/** The recording of a book, as the screens see it. */
data class Audio(
    val itemId: String,
    val narrators: List<String>,
    val seconds: Double,
    val size: Long = 0,
    /** Where the voice is, in seconds. Null: never heard. */
    val at: Double? = null,
    val status: ReadStatus = ReadStatus.NOT_STARTED,
    /** All of it is on the device, on its way, or didn't arrive. */
    val here: Boolean = false,
    val onItsWay: Boolean = false,
    val failed: Boolean = false,
    /** Its server answered the last time. */
    val reachable: Boolean = false,
    val lastListenedAt: Long? = null,
    /** She has heard it since she last had its page open. */
    val latest: Boolean = false,
    val proof: Proof = Proof.UNKNOWN,
    val coverPath: String? = null,
    val chaptersText: String = "",
) {
    val chapters: List<AudioChapter> by lazy(LazyThreadSafetyMode.PUBLICATION) { AudioText.chapters(chaptersText) }
    val progress get() = if (status == ReadStatus.FINISHED) 1.0 else if (seconds > 0) ((at ?: 0.0) / seconds).coerceIn(0.0, 1.0) else 0.0
    /** Can it be heard, as far as we know? */
    val local get() = itemId.isFolderAudio
    val ready get() = here || (!local && reachable)
    val heard get() = status == ReadStatus.READING && (at ?: 0.0) > 0
    /** The chapter it's in. Null without chapters. */
    val chapter: String? get() = AudioRules.chapterAt(chapters, at ?: 0.0)?.let { AudioRules.name(chapters, it) }
    fun step(online: Boolean) = when { local && !here -> ListenStep.FOLDER; here || online -> ListenStep.LISTEN; else -> ListenStep.WAITING_FOR_WIFI }
}
