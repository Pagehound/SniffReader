package codes.noli.sniffreader.domain

/** What she said about one book: nothing yet, "Get book", or "Remove from device". */
enum class Choice { NONE, WANTED, REMOVED }

/** The Automatic downloads setting. */
enum class AutoDownload { ALL, MY_SERIES, OFF }

/** What the rules need to know about a book. */
data class DownloadFacts(val bookId: Long, val seriesId: Long?, val choice: Choice, val onDevice: Boolean, val finished: Boolean)

object DownloadRules {
    /** Should this book be on the device? Her own choice comes first, then the setting. */
    fun belongs(book: DownloadFacts, library: List<DownloadFacts>, setting: AutoDownload): Boolean = when (book.choice) {
        Choice.WANTED -> true
        Choice.REMOVED -> false
        Choice.NONE -> when (setting) {
            AutoDownload.ALL -> true
            AutoDownload.OFF -> false
            AutoDownload.MY_SERIES -> book.seriesId != null &&
                library.any { it.bookId != book.bookId && it.seriesId == book.seriesId && (it.onDevice || it.finished) }
        }
    }
}

/** The same setting for audiobooks. They're a hundred times as big, so it's off unless she says otherwise: what isn't here plays from the server. */
enum class AutoAudio { OFF, HEARD, MY_SERIES, ALL }

/** What the rules need to know about a recording. [begun]: she's in the middle of it. */
data class AudioFacts(val itemId: String, val seriesId: Long?, val choice: Choice, val here: Boolean, val begun: Boolean, val finished: Boolean, val size: Long, val heardAt: Long, val addedAt: Long)

object AudioDownloads {
    /** Kept free by automatic downloads. What she asks for herself may use it. */
    const val SPARE = 2_000_000_000L

    fun belongs(a: AudioFacts, all: List<AudioFacts>, setting: AutoAudio): Boolean = when (a.choice) {
        Choice.WANTED -> true
        Choice.REMOVED -> false
        Choice.NONE -> when (setting) {
            AutoAudio.OFF -> false
            AutoAudio.HEARD -> a.begun
            AutoAudio.MY_SERIES -> a.begun || a.seriesId != null && all.any { it.itemId != a.itemId && it.seriesId == a.seriesId && (it.here || it.begun || it.finished) }
            AutoAudio.ALL -> true
        }
    }

    /** What to get, in this order: what she asked for, what she's listening to, then the newest. An automatic one that doesn't fit waits. */
    fun plan(all: List<AudioFacts>, setting: AutoAudio, free: Long): List<AudioFacts> {
        var room = free - SPARE
        return all.filter { !it.here && belongs(it, all, setting) }
            .sortedWith(compareBy<AudioFacts> { it.choice != Choice.WANTED }.thenBy { !it.begun }.thenByDescending { it.heardAt }.thenByDescending { it.addedAt })
            .filter { a -> room -= a.size; (a.choice == Choice.WANTED || room >= 0).also { if (!it) room += a.size } }
    }
}
