package codes.noli.sniffreader.data

import android.graphics.BitmapFactory
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.account.Tree
import codes.noli.sniffreader.data.folder.folderIds
import codes.noli.sniffreader.data.local.AuthorLookupEntity
import codes.noli.sniffreader.data.local.BookLookupEntity
import codes.noli.sniffreader.data.local.LibraryDao
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.remote.OpenLibrary
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.domain.FoundGenres
import codes.noli.sniffreader.domain.FoundWork
import codes.noli.sniffreader.domain.Genres
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.isFolderAudio
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Asks Open Library for what the library server doesn't know: genres of books that have none, and photos of authors. Each
 * is asked for once, and the answers stay on the device. An answer that makes no sense is asked for again after a week.
 */
class Lookups(
    private val dao: LibraryDao,
    private val openLibrary: OpenLibrary,
    private val accounts: AccountStore,
    private val files: LibraryFiles,
    /** Between two requests. It's a free service. */
    private val pause: Long = 300,
    /** The setting. Off counts at once, also in the middle of a run. */
    private val allowed: suspend () -> Boolean = { !accounts.nativeOnly },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val one = Mutex()
    private class Todo(val library: List<LibraryBook>, val books: List<LibraryBook>, val authors: List<String>, val audio: Tree?)

    private suspend fun todo(account: Account): Todo {
        fun due(at: Long?, failed: Boolean?) = at == null || failed == true && now() - at >= WEEK
        // Filter before deriving either request list. A photo lookup also searches up to three
        // titles by the author. A folder recording joined to a hosted ebook displays hosted text.
        val audio = accounts.audioFolder.first()
        val local = if (accounts.nativeOnly && account.tree != null) dao.folderIds(account.key) else emptySet()
        val rows = dao.library(account.key).filter { row ->
            val b = row.book
            val item = row.recording?.recording?.itemId
            when {
                b.bookId !in (-PAGEHOUND_IDS + 1) until PAGEHOUND_IDS -> false
                !accounts.nativeOnly -> true
                b.hasText -> b.bookId in local
                else -> audio != null && item != null && item.isFolderAudio && item == b.uuid
            }
        }
        val read = rows.filter { it.book.detailsAt != null }.map { it.book.bookId }.toSet() // Of the others we don't know yet what the server says.
        val library = libraryBooks(rows, dao.series(account.key))
        val books = dao.bookLookups(account.key).associateBy { it.bookId }
        val authors = dao.authorLookups(account.key).associateBy { it.name }
        return Todo(library, library.filter { it.bookId in read && it.ownGenres == null && Genres.of(it.tags).isEmpty() && it.authors.isNotEmpty() && due(books[it.bookId]?.at, books[it.bookId]?.failed) },
            library.flatMap { it.authors }.distinct().filter { due(authors[it]?.at, authors[it]?.failed) }, audio)
    }

    suspend fun wanted(account: Account) = allowed() && todo(account).let { it.books.isNotEmpty() || it.authors.isNotEmpty() }

    /** Throws [ServerException.Unreachable] when the connection is gone. What was found until then stays. */
    suspend fun run(account: Account) = withContext(Dispatchers.IO) { one.withLock { if (allowed()) try { Run(account, todo(account)).all() } catch (_: TurnedOff) { SrLog.i("lookups", "turned off") } } }
    private class TurnedOff : Exception()

    private inner class Run(private val account: Account, private val todo: Todo) {
        private val people = HashMap<String, OpenLibrary.Author>()
        private val works = HashMap<Pair<Long, String>, List<Pair<FoundWork, String>>>()

        private suspend fun current() = allowed() && accounts.isSameLibrary(account) &&
            (!accounts.nativeOnly || accounts.isChosen(account) && accounts.audioFolder.first() == todo.audio)

        suspend fun all() {
            for (b in todo.books) {
                if (!current()) return
                // This takes a while. Meanwhile she or the server may have given it genres.
                val row = dao.book(account.key, b.bookId)
                if (row == null || row.ownGenres != null || Genres.of(row.tags.lines()).isNotEmpty()) continue
                val genres = answer { FoundGenres.of(find(b, b.authors.first()).map { it.first }) }
                if (current() && dao.book(account.key, b.bookId) != null) dao.putBookLookup(BookLookupEntity(account.key, b.bookId, genres.orEmpty().joinToString("\n"), now(), failed = genres == null))
            }
            for (name in todo.authors) {
                if (!current()) return
                var file: File? = null
                val ok = answer { file = photo(name) } != null
                if (current()) dao.putAuthorLookup(AuthorLookupEntity(account.key, name, file?.path, now(), failed = !ok)) else file?.delete()
            }
            SrLog.i("lookups", "asked about ${todo.books.size} books and ${todo.authors.size} authors")
        }

        /** Null when the answer made no sense. A lost connection ends the whole run instead. */
        private suspend fun <T : Any> answer(ask: suspend () -> T): T? = try { ask() } catch (e: ServerException.Unreachable) { throw e } catch (e: ServerException) { SrLog.w("lookups", e.message.orEmpty()); null }

        private suspend fun <T> politely(ask: suspend () -> T): T { delay(pause); if (!current()) throw TurnedOff(); return ask() }
        private suspend fun person(key: String) = people[key] ?: politely { openLibrary.author(key) }.also { people[key] = it }

        /** The entries with exactly this title by this very author, each with the author's key. */
        private suspend fun find(b: LibraryBook, author: String): List<Pair<FoundWork, String>> = works[b.bookId to author] ?: politely { openLibrary.search(b.title, author) }
            .filter { FoundGenres.plain(b.title).let { t -> t.isNotEmpty() && t == FoundGenres.plain(it.title) } }
            .mapNotNull { w -> keyOf(w, author)?.let { w to it } }.also { works[b.bookId to author] = it }

        /** In another script the name can't be compared, but the author's own record lists the others. Homer is \u1f4d\u03bc\u03b7\u03c1\u03bf\u03c2 there. */
        private suspend fun keyOf(w: FoundWork, author: String): String? =
            w.authors.firstOrNull { FoundGenres.sameName(it.name, author) }?.key
                ?: w.authors.firstOrNull { a -> FoundGenres.plain(a.name).none { it in 'a'..'z' } && person(a.key).names.any { FoundGenres.sameName(it, author) } }?.key

        /** By way of a book of theirs that we have, so a namesake's face never gets in. */
        private suspend fun photo(name: String): File? {
            val votes = HashMap<String, Int>()
            for (b in todo.library.filter { name in it.authors }.sortedBy { (it.bookId to name) !in works }.take(3)) for ((w, key) in find(b, name)) votes.merge(key, w.editions.coerceAtLeast(1), Int::plus)
            for ((key, _) in votes.entries.sortedByDescending { it.value }.take(2)) {
                val id = person(key).photo ?: continue
                // The pictures come from another machine. If only that one is down, the other authors still get their turn.
                val bytes = politely { try { openLibrary.photo(id) } catch (e: ServerException.Unreachable) { throw ServerException.BadAnswer("no photo", e) } }
                val size = BitmapFactory.Options().apply { inJustDecodeBounds = true; BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this) }
                if (size.outWidth < 80 || size.outHeight < 80) continue // Not a picture, or an empty one.
                val file = files.author(account, key)
                val part = File(file.path + ".part")
                try { part.writeBytes(bytes); if (!part.renameTo(file)) throw java.io.IOException("not renamed") } catch (e: java.io.IOException) { part.delete(); throw ServerException.BadAnswer("photo not saved", e) } // Tried again in a week.
                return file
            }
            return null
        }
    }

    private companion object { const val WEEK = 7 * 24 * 60 * 60 * 1000L }
}
