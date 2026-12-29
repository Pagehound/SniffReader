package codes.noli.sniffreader.reader

import android.content.Context
import codes.noli.sniffreader.data.BookWords
import codes.noli.sniffreader.data.Texts
import codes.noli.sniffreader.data.pagehound.PageCoordinates
import codes.noli.sniffreader.domain.BookText
import codes.noli.sniffreader.domain.ChapterSpot
import codes.noli.sniffreader.domain.ChapterText
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.ServerRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * The words of the book she listens to, taken from the same chapters the page shows. One book at a time: it takes a
 * second to read and a few MB to keep, so it stays while it's being used, and two minutes longer: while she reads, it's needed every minute.
 */
class BookTexts(private val context: Context, private val scope: CoroutineScope, private val file: suspend (bookId: Long) -> File?) : Texts {
    private class Open(val bookId: Long, val path: String, val changed: Long, val words: Words)
    private val one = Mutex()
    private var open: Open? = null
    private var dropping: Job? = null

    override suspend fun <T> of(bookId: Long, use: suspend (BookWords) -> T): T? = withContext(Dispatchers.Default) { one.withLock {
        dropping?.cancel()
        try {
            val f = file(bookId) ?: return@withLock null
            val now = open?.takeIf { it.bookId == bookId && it.path == f.path && it.changed == f.lastModified() } ?: run {
                drop()
                BookFile.open(context, f)?.let { Open(bookId, f.path, f.lastModified(), read(it)) }?.also { open = it }
            }
            now?.let { use(it.words) }
        } finally {
            dropping = scope.launch(Dispatchers.Default) { delay(120_000); one.withLock { drop() } }
        }
    } }

    private fun drop() { open?.words?.book?.close(); open = null }

    private suspend fun read(book: BookFile): Words {
        val sum = MessageDigest.getInstance("MD5")
        val plain = (0..book.lastChapter).map { c -> ChapterText.Chapter(book.text(c).orEmpty()).plain.also { sum.update(it.toByteArray()) } }
        return Words(book, BookText(plain), sum.digest().joinToString("") { "%02x".format(it) })
    }

    private class Words(val book: BookFile, override val text: BookText, override val checksum: String) : BookWords, PageCoordinates {
        private var last: Pair<Int, ChapterText.Chapter>? = null
        private suspend fun chapter(c: Int) = last?.takeIf { it.first == c }?.second ?: ChapterText.Chapter(book.text(c).orEmpty()).also { last = c to it }

        override fun chapter(place: Place) = book.spot(place.locatorJson)?.first
        override fun at(chapter: Int, fraction: Double) =
            if (chapter in 0..book.lastChapter && fraction in 0.0..1.0) book.place(chapter, ChapterSpot(fraction)) else null

        override suspend fun spot(word: Int) = text.chapterOf(word).let { it to chapter(it).spot(text.offsetOf(word)) }
        override suspend fun place(word: Int): Place = spot(word).let { (c, spot) -> book.place(c, spot) }

        override suspend fun word(place: Place): Int? = book.spot(place.locatorJson)?.let { (c, spot) -> wordAt(c, chapter(c).offset(spot)) }
        override suspend fun word(record: ServerRecord): Int? = book.find(record).let { wordAt(it.chapter, chapter(it.chapter).offset(it.spot)) }

        override suspend fun words(chapter: Int, first: ChapterSpot?, last: ChapterSpot?): IntRange {
            val c = chapter(chapter)
            val from = first?.let { text.wordAt(chapter, c.offset(it)) }
            val to = last?.let { text.wordBefore(chapter, c.offset(it) + it.quote.orEmpty().length) }
            return if (from == null || to == null || to < from) IntRange.EMPTY else from..to
        }

        /** A chapter of pictures has none: then it's the next one's first. */
        private fun wordAt(chapter: Int, offset: Int): Int? = text.wordAt(chapter, offset) ?: (chapter + 1 until text.chapters).firstNotNullOfOrNull { text.wordAt(it, 0) } ?: (text.size - 1).takeIf { it >= 0 }
    }
}
