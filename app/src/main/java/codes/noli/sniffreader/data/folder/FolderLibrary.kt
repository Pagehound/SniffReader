package codes.noli.sniffreader.data.folder

import codes.noli.sniffreader.data.Covers
import codes.noli.sniffreader.data.FOLDER_MATCHES
import codes.noli.sniffreader.data.KeyedMutex
import codes.noli.sniffreader.data.LibraryFiles
import codes.noli.sniffreader.data.ProgressSync
import codes.noli.sniffreader.data.SyncResult
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.epub.EpubInfo
import codes.noli.sniffreader.data.epub.EpubReader
import codes.noli.sniffreader.data.epub.contentOf
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.FileEntity
import codes.noli.sniffreader.data.local.FileFacts
import codes.noli.sniffreader.data.local.LibraryDao
import codes.noli.sniffreader.data.local.SeriesEntity
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.data.pagehound.LocalPreferences
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.pagehound.long
import codes.noli.sniffreader.domain.Content
import codes.noli.sniffreader.domain.FileMatcher
import codes.noli.sniffreader.domain.FoundFile
import codes.noli.sniffreader.domain.KnownBook
import codes.noli.sniffreader.domain.KnownFile
import codes.noli.sniffreader.domain.hasTheTextOf
import codes.noli.sniffreader.domain.saysTheSame
import codes.noli.sniffreader.domain.sortTitle
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** How far a check is: so many of the new files are read. */
data class Adding(val current: Int, val total: Int)

/** What opening a book from the folder came to. */
sealed interface Opened {
    class Ready(val file: File) : Opened
    /** Its file can't be read right now, or isn't this book any more. */
    data object Unreadable : Opened
    data object NoSpace : Opened
}

private fun BookEntity.content(): Content? = partialMd5?.let { md5 -> fileSize?.let { Content(md5, it) } }
private fun BookEntity.known() = KnownBook(bookId, content(), uuid, title, authors.lines().first(), textMd5.orEmpty())

/** Include prior trees and refused paths. A file can return after an SD card or folder change. */
private fun List<FileEntity>.ids() = mapNotNullTo(HashSet()) { it.bookId?.takeIf { id -> id in 1 until PAGEHOUND_IDS } }
internal suspend fun LibraryDao.folderIds(key: String): Set<Long> = files(key).ids()

private fun List<BookEntity>.inFolder(known: List<FileEntity>): List<BookEntity> {
    val ids = known.ids()
    // In v11 a different EPUB could displace the last path. Only a folder had a hidden text
    // row with the importer's chapter fingerprint. It must still match if the old EPUB returns.
    return filter { it.hasText && it.bookId in 1 until PAGEHOUND_IDS && (it.bookId in ids ||
        it.downloadState == DownloadState.GONE && it.textMd5 != null && it.fileSize != null && it.epubFile == null) }
}

/**
 * The library of a folder: finds the books in it, and makes the copy that's read. What it may and may not do is in
 * Folder positions exist only here, so nothing of a book is ever deleted; a book without a file is only hidden.
 */
class FolderLibrary(
    private val dao: LibraryDao,
    private val accounts: AccountStore,
    private val folder: Folder,
    private val files: LibraryFiles,
    private val covers: Covers,
    private val reader: EpubReader,
    private val progress: ProgressSync,
    /** Its recording, if it has one, becomes a book of its own. False: the voice is reading it, so it has to stay for now. */
    private val partFrom: suspend (accountKey: String, bookId: Long) -> Boolean = { _, _ -> true },
    /** Around the transaction that calls it: see [Recordings.holding]. */
    private val parting: suspend (accountKey: String, bookIds: List<Long>, suspend () -> Unit) -> Unit = { _, _, block -> block() },
    private val db: SniffDb? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Held while she chooses a folder, and while something found in one is saved. So a check never saves for the folder before. */
    private val choosing = Mutex()
    private val checking = Mutex()
    private val copying = KeyedMutex()
    /** When a copy was last handed to a reader. It isn't deleted right away: the reader may not have it open yet. */
    private val handedOut = ConcurrentHashMap<String, Long>()

    private val _adding = MutableStateFlow<Adding?>(null)
    /** Null when no new file is being read. */
    val adding: StateFlow<Adding?> = _adding

    /** How long the last list took. */
    @Volatile var listing = 0L
        private set

    suspend fun choose(how: suspend () -> Unit) = choosing.withLock { how() }

    private class NotThisFolder : Exception()

    // ---- the check ----

    /** [thorough]: she asked for it herself. Then files that look unchanged are sampled too, and refused ones are read again. */
    suspend fun check(account: Account, thorough: Boolean): SyncResult = checking.withLock {
        if (account.tree == null || !accounts.isChosen(account)) return@withLock SyncResult.SIGNED_OUT
        try {
            Check(account, thorough).run()
        } catch (e: NotThisFolder) {
            SyncResult.SIGNED_OUT
        } finally {
            _adding.value = null
            withContext(NonCancellable + Dispatchers.IO) { files.temporary(account).delete() }
        }
    }

    /** Explicitly forget the ebook folder. The caller owns the (possibly shared) document grant.
     * A playing recording or open reader rolls back the whole removal, including any detachments. */
    suspend fun remove(account: Account): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        checking.withLock {
            if (account.tree == null || !accounts.isChosen(account)) return@withLock false
            val key = account.key
            val paths = dao.files(key)
            val books = dao.books(key).inFolder(paths)
            val ids = books.map { it.bookId }
            try {
                copying.withLocks(ids.map { "$key#$it" }) {
                    parting(key, ids) {
                        choosing.withLock {
                            if (!accounts.isChosen(account)) throw NotThisFolder()
                            dao.together {
                                if (ids.any { progress.isOpen(account, it) || !partFrom(key, it) }) throw NotThisFolder()
                                forget(key, ids.toSet())
                                dao.deleteFiles(paths)
                                pruneSeries(key, books)
                            }
                        }
                    }
                    for (id in ids) {
                        handedOut.remove("$key|$id")
                        files.copies(account, id).forEach { it.delete() }
                        files.part(account, id).delete()
                        files.deleteCovers(account, id, keep = null)
                    }
                    files.temporary(account).delete()
                }
                true
            } catch (_: NotThisFolder) { false }
        }
    }

    private suspend fun forget(key: String, removed: Set<Long>) {
        for (collection in dao.collections(key)) {
            for (row in dao.collectionBooks(collection.id)) {
                if (row.bookId in removed) dao.dropCollectionBook(collection.id, row.bookId)
            }
        }
        val prefs = db?.pagehound()
        for (id in removed) {
            dao.deleteState(key, id)
            dao.dropBookLookup(key, id)
            dao.deleteBook(key, id)
            prefs?.removeLocal(key, "ebook:$id")
            prefs?.removeLocal(key, "prompt:ebook:$id")
        }
        prefs?.removeLocal(key, FOLDER_MATCHES)
        // A delayed operation for a retired book must never land on a new edition.
        val last = removed.maxOrNull() ?: 0L
        if (prefs != null && last > (prefs.local(key, LAST_ID)?.json?.long("last") ?: 0L))
            prefs.putLocal(LocalPreferences(key, LAST_ID, """{"last":$last}"""))
    }

    /** A folder can share a series name with another source. Leave all unrelated IDs alone. */
    private fun pruneSeries(key: String, books: List<BookEntity>) {
        val sql = db?.openHelper?.writableDatabase ?: return
        for (id in books.mapNotNull { it.seriesId }.distinct()) {
            sql.execSQL("""DELETE FROM series WHERE accountKey = ? AND seriesId = ?
                AND NOT EXISTS (SELECT 1 FROM books WHERE accountKey = ? AND seriesId = ?)""",
                arrayOf<Any>(key, id, key, id))
        }
    }

    private inner class Check(private val account: Account, private val thorough: Boolean) {
        private val tree = account.tree!!.uri
        private val key = account.key
        private val rows = ArrayList<FileEntity>() // Not saved yet.
        private val saves = ArrayList<suspend () -> Unit>()
        private var savedAt = 0L
        private var saved = 0
        /** Something couldn't be looked at. Then nobody can say which books are gone. */
        private var incomplete = false
        private var nextId = 0L
        private var occupied: Set<Long> = emptySet()
        private var lastSeries = 0L
        private val series = HashMap<String, SeriesEntity>()

        suspend fun run(): SyncResult {
            progress.saveLeft(account) // A page that couldn't be saved. She may have made room since.
            files.temporary(account).delete()
            val began = now()
            val listed = folder.list(tree)
            stillHere() // Otherwise the permission is gone because she chose another folder.
            val found = when (val l = listed) {
                Listing.Gone -> { accounts.setExpired(account); return SyncResult.SIGN_IN_AGAIN }
                Listing.Unreadable -> return SyncResult.UNREADABLE
                is Listing.Found -> l
            }
            listing = now() - began
            incomplete = found.failed.isNotEmpty()
            val all = dao.books(key)
            val paths = dao.files(key)
            val books = all.inFolder(paths)
            val retired = db?.pagehound()?.local(key, LAST_ID)?.json?.long("last") ?: 0L
            occupied = all.mapTo(paths.ids()) { it.bookId }
            nextId = maxOf(retired, books.maxOfOrNull { it.bookId } ?: 0) + 1
            val byId = books.associateBy { it.bookId }
            val known = paths.filter { it.bookId == null || it.bookId in byId }
            val rowAt = known.filter { it.tree == tree }.associateBy { it.path }
            val matcher = FileMatcher(books.map { it.known() }, known.map { KnownFile(it.path, it.stamp, it.bookId, it.refused, it.tree == tree) }, found.failed)
            savedAt = now()

            // 1 and 2. Every file has its say before any is read: only then it's clear which books have none.
            class New(val file: FoundFile, val content: Content, val bookId: Long?)
            val new = ArrayList<New>()
            for (f in found.files) {
                stillHere()
                val row = matcher.knownAt(f.path)
                val untouched = if (thorough) null else matcher.unchanged(f)
                if (untouched != null) {
                    untouched.bookId?.let(matcher::claim)
                    // Back again after it was hidden, or Android calls it something else now.
                    if (rowAt[f.path]?.documentId != f.documentId || byId[untouched.bookId]?.downloadState == DownloadState.GONE) remember(f, untouched.bookId, untouched.refused)
                    continue
                }
                val content = try { folder.sample(tree, f.documentId) } catch (e: FolderException) { missed(e, row, matcher); continue }
                val book = matcher.bySample(content)
                when {
                    // Edited so little that no sample shows it, a new series number for example.
                    book != null && row?.bookId == book && row.stamp != f.stamp && !row.refused -> new += New(f, content, book)
                    book != null -> remember(f, book)
                    else -> new += New(f, content, null)
                }
            }

            // 3. What's left is read. Files with the same content are one book, and read once.
            val same = LinkedHashMap<Content, MutableList<New>>()
            for (n in new) same.getOrPut(n.content) { ArrayList() } += n
            var count = 0
            for (group in same.values) {
                count++
                stillHere()
                if (_adding.value == null) _adding.value = Adding(count, same.size)
                var done = false
                // For the next check. True: with its copies, because it may be a new edition of a book, and they would be too.
                val left = HashSet<FoundFile>()
                fun leave(e: FolderException?, f: FoundFile): Boolean {
                    val row = matcher.knownAt(f.path)
                    left += f
                    missed(e, row, matcher)
                    if (row?.bookId == null) return false
                    for (g in group) matcher.knownAt(g.file.path)?.bookId?.let(matcher::claim)
                    return true
                }
                for (n in group) {
                    if (done) break
                    val temporary = files.temporary(account)
                    val content = try { copyOf(n.file, temporary) } catch (e: FolderException) { if (leave(e, n.file)) break else continue } ?: return finish(SyncResult.NO_SPACE)
                    // It's being replaced right now. What it has become is for the next check.
                    if (content != n.content) { if (leave(null, n.file)) break else continue }
                    val info = reader.read(temporary)
                    if (info == null) {
                        for (g in group) if (g.file !in left) { val before = matcher.knownAt(g.file.path)?.bookId; before?.let(matcher::claim); remember(g.file, before, refused = true) }
                        done = true
                        continue
                    }
                    val id = n.bookId ?: matcher.byWork(n.file.path, content, info.work)
                    if (id != null) update(byId[id] ?: dao.book(key, id)!!, content, info) else add(n.file, content, info, matcher)
                    val book = id ?: (nextId - 1)
                    for (g in group) if (g.file !in left) remember(g.file, book)
                    done = true
                }
                files.temporary(account).delete()
                saveSometimes(count, same.size)
            }
            save()

            // 4 and 5. Only when everything was looked at.
            if (found.files.isEmpty() && books.any { it.downloadState != DownloadState.GONE }) return finish(SyncResult.EMPTY)
            if (!incomplete) hide(books, known, found, matcher)
            return finish(if (incomplete) SyncResult.PARTLY else SyncResult.OK)
        }

        private suspend fun finish(result: SyncResult): SyncResult { save(); tidyCopies(account); return result }

        /** A file that couldn't be read just now keeps its book. */
        private fun missed(e: FolderException?, row: KnownFile?, matcher: FileMatcher) {
            if (e?.forGood == true) SrLog.w("folder", "no permission any more")
            incomplete = true
            row?.bookId?.let(matcher::claim)
        }

        /** Null: no room for it. */
        private suspend fun copyOf(f: FoundFile, to: File): Content? {
            if (!files.hasSpace()) return null
            try { folder.copy(tree, f.documentId, to) } catch (e: FolderException) { if (!files.hasSpace()) return null; throw e }
            return withContext(Dispatchers.IO) { contentOf(to) }
        }

        private fun remember(f: FoundFile, bookId: Long?, refused: Boolean = false) {
            rows += FileEntity(key, tree, f.path, f.documentId, f.stamp, bookId, refused)
            // It may have been hidden.
            if (bookId != null && !refused) saves += { dao.setDownloadState(key, bookId, DownloadState.READY) }
        }

        private suspend fun add(f: FoundFile, content: Content, info: EpubInfo, matcher: FileMatcher) {
            // An incomplete legacy catalog may have left the only saved page without a book row.
            while (nextId < PAGEHOUND_IDS && (nextId in occupied || accounts.nativeOnly && dao.state(key, nextId) != null)) nextId++
            check(nextId in 1 until PAGEHOUND_IDS)
            val id = nextId++
            val title = info.title.ifEmpty { f.path.substringAfterLast('/').dropLast(".epub".length) }
            val facts = facts(account, id, content, info, title, null)
            val book = BookEntity(key, id, facts.uuid, title, facts.sortTitle, facts.authors, facts.description, addedAt = f.time ?: now(), seriesIndex = facts.seriesIndex,
                detailsAt = facts.detailsAt, coverFile = facts.coverFile, partialMd5 = content.md5, fileSize = content.size, textMd5 = facts.textMd5, downloadState = DownloadState.READY, lastSpineIndex = facts.lastSpineIndex, tags = facts.tags)
            matcher.added(book.known())
            val name = info.series // Not all of info: its cover would stay in memory until the group is saved.
            saves += { dao.insertBook(book.copy(seriesId = facts.inSeries(name).seriesId)) }
        }

        private suspend fun update(b: BookEntity, content: Content, info: EpubInfo) {
            val facts = facts(account, b.bookId, content, info, info.title.ifEmpty { b.title }, b.coverFile)
            val name = info.series
            saves += { dao.updateFacts(facts.inSeries(name)) }
        }

        /** With its series, which is only looked up when it's saved: opening a book may have made one in the meantime. */
        private suspend fun FileFacts.inSeries(name: String?): FileFacts {
            if (name == null) return this
            val s = series.getOrPut(name.lowercase()) { SeriesEntity(key, ++lastSeries, name, sortTitle(name)).also { dao.upsertSeries(listOf(it)) } }
            return copy(seriesId = s.seriesId)
        }

        private suspend fun saveSometimes(count: Int, total: Int) {
            val wait = if (saved == 0) FIRST else LATER
            if (now() - savedAt < wait) return
            save()
            _adding.value = Adding(minOf(count + 1, total), total)
        }

        /** One group, all or nothing. What she did in the meantime isn't in it, so it can't be undone by it. */
        private suspend fun save() {
            if (rows.isEmpty() && saves.isEmpty()) return
            commit {
                series.clear()
                for (s in dao.series(key)) {
                    series[s.name.lowercase()] = s
                    lastSeries = maxOf(lastSeries, s.seriesId)
                }
                for (s in saves) s()
                dao.upsertFiles(rows)
            }
            rows.clear(); saves.clear()
            saved++
            savedAt = now()
        }

        private suspend fun commit(block: suspend () -> Unit) = choosing.withLock {
            if (!accounts.isChosen(account)) throw NotThisFolder()
            withContext(NonCancellable) { dao.together(block) }
        }

        private suspend fun stillHere() { if (!accounts.isChosen(account)) throw NotThisFolder() }

        private suspend fun hide(books: List<BookEntity>, known: List<FileEntity>, found: Listing.Found, matcher: FileMatcher) {
            val paths = found.files.map { it.path }.toSet()
            val gone = books.filter { it.bookId !in matcher.present && it.downloadState != DownloadState.GONE && !progress.isOpen(account, it.bookId) }.map { it.bookId }
            val without = books.map { it.bookId }.filter { it !in matcher.present }.toSet()
            // The old path of a hidden book still helps to recognise its file.
            val stale = known.filter { (it.tree != tree || it.path !in paths) && it.bookId !in without }
            parting(key, gone) { commit {
                for (id in gone) if (partFrom(key, id)) dao.setDownloadState(key, id, DownloadState.GONE)
                dao.deleteFiles(stale)
                if (!accounts.nativeOnly) dao.deleteUnusedSeries(key)
            } }
            if (gone.isNotEmpty()) SrLog.i("folder", "${gone.size} books have no file any more")
        }
    }

    /** What the file says, with its cover on disk. */
    private suspend fun facts(account: Account, id: Long, content: Content, info: EpubInfo, title: String, cover: String?): FileFacts {
        val file = info.cover?.let { bytes ->
            try { covers.save(account, id, content.md5, bytes)?.path } catch (e: IOException) { SrLog.w("folder", "book $id: cover not saved", e); null }
        }
        return FileFacts(account.key, id, info.identifier, title, sortTitle(title), info.authors.joinToString("\n"), info.description, null, info.number.takeIf { info.series != null },
            file ?: cover, content.md5, content.size, info.text, info.chapters, info.tags.joinToString("\n"), now())
    }

    // ---- opening a book ----

    /** The copy that's read. It's named after its content, so one that's there is always the right one. */
    suspend fun open(account: Account, bookId: Long): Opened = copying.withLock(account.key, bookId) {
        copy(account, bookId).also { if (it is Opened.Ready) handedOut["${account.key}|$bookId"] = now() }
    }

    private suspend fun copy(account: Account, bookId: Long): Opened {
        if (account.tree == null || !accounts.isChosen(account) || bookId !in dao.folderIds(account.key)) return Opened.Unreadable
        val book = dao.book(account.key, bookId) ?: return Opened.Unreadable
        val content = book.content() ?: return Opened.Unreadable
        val target = files.copy(account, bookId, content)
        if (target.exists()) return Opened.Ready(target)
        val tree = account.tree.uri
        val part = files.part(account, bookId)
        var full = false
        try {
            val itsFiles = dao.filesOf(account.key, tree, bookId)
            for (f in itsFiles) {
                if (!makeRoom(account, bookId, content.size)) { full = true; break }
                try { folder.copy(tree, f.documentId, part) } catch (e: FolderException) { SrLog.w("folder", "book $bookId: its file can't be read"); continue }
                val got = withContext(Dispatchers.IO) { contentOf(part) }
                if (got == content) return if (part.renameTo(target)) Opened.Ready(target) else Opened.Unreadable
                // After a renumbering another book may be here. The check that would notice hasn't run yet, and only it can be sure.
                dao.forgetStamp(account.key, tree, f.path)
                if (itsFiles.size > 1) continue // One of them may still be the old edition.
                val info = reader.read(part) ?: continue
                if (!info.work.hasTheTextOf(book.known()) && !info.work.saysTheSame(book.known()) || folderBooks(account).any { it.bookId != bookId && it.content() == got }) { SrLog.i("folder", "book $bookId: another book is at its place"); continue }
                val facts = facts(account, bookId, got, info, info.title.ifEmpty { book.title }, book.coverFile)
                val mine = choosing.withLock {
                    accounts.isChosen(account).also { if (it) dao.together {
                        val known = dao.series(account.key)
                        val s = info.series?.let { name -> known.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: SeriesEntity(account.key, (known.maxOfOrNull { it.seriesId } ?: 0).coerceAtLeast(0) + 1, name, sortTitle(name)).also { new -> dao.upsertSeries(listOf(new)) } }
                        dao.updateFacts(facts.copy(seriesId = s?.seriesId))
                    } }
                }
                val edition = files.copy(account, bookId, got)
                if (mine && part.renameTo(edition)) return Opened.Ready(edition)
            }
        } finally {
            part.delete()
        }
        // Better an older copy than none: she can go on reading while the SD card is out.
        files.copies(account, bookId).maxByOrNull { it.lastModified() }?.let { return Opened.Ready(it) }
        return if (full) Opened.NoSpace else Opened.Unreadable
    }

    /** It didn't open. The next try makes a new one. */
    suspend fun discard(account: Account, bookId: Long) = withContext(Dispatchers.IO + NonCancellable) {
        copying.withLock(account.key, bookId) {
            if (accounts.isChosen(account) && bookId in dao.folderIds(account.key)) files.copies(account, bookId).forEach { it.delete() }
        }
    }

    private suspend fun folderBooks(account: Account) = dao.books(account.key).inFolder(dao.files(account.key))

    private fun isInUse(account: Account, bookId: Long) = progress.isOpen(account, bookId) || now() - (handedOut["${account.key}|$bookId"] ?: 0) < 10_000

    /** Copies of other books go, the ones she opened longest ago first. */
    private suspend fun makeRoom(account: Account, bookId: Long, size: Long): Boolean {
        if (files.hasRoomFor(size)) return true
        for (b in folderBooks(account).sortedBy { it.lastOpenedAt ?: 0 }) {
            if (b.bookId == bookId || isInUse(account, b.bookId)) continue
            files.copies(account, b.bookId).forEach { it.delete() }
            if (files.hasRoomFor(size)) return true
        }
        return false
    }

    /** Only the books she opened last keep a copy, one each. */
    private suspend fun tidyCopies(account: Account) {
        val books = folderBooks(account)
        val kept = books.filter { it.lastOpenedAt != null }.sortedByDescending { it.lastOpenedAt }.take(COPIES).map { it.bookId }.toSet()
        val copied = files.copied(account)
        for (b in books) {
            if (b.bookId !in copied) continue
            copying.withLock(account.key, b.bookId) {
                if (isInUse(account, b.bookId)) return@withLock
                val all = files.copies(account, b.bookId)
                val right = b.content()?.let { files.copy(account, b.bookId, it) }
                val stays = if (b.bookId in kept) all.firstOrNull { it == right } ?: all.maxByOrNull { it.lastModified() } else null
                all.filter { it != stays }.forEach { it.delete() }
            }
        }
    }

    private companion object {
        const val LAST_ID = "folder:lastEbook"
        const val COPIES = 10
        const val FIRST = 5_000L
        /** Tiles shouldn't keep moving under her finger. */
        const val LATER = 30_000L
    }
}
