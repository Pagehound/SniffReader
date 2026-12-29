package codes.noli.sniffreader.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import codes.noli.sniffreader.BuildConfig
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.epub.EpubValidator
import codes.noli.sniffreader.data.epub.Opf
import codes.noli.sniffreader.data.epub.partialMd5
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.LibraryDao
import codes.noli.sniffreader.data.pagehound.NativeMedia
import codes.noli.sniffreader.data.remote.CwaClient
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.domain.AutoDownload
import codes.noli.sniffreader.domain.DownloadRules
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.OffsetDateTime

enum class DownloadResult { READY, RETRY, FAILED, DROPPED }

/** Gets one book onto the device: download, check, rename, checksum, then read its progress. */
class Downloader(
    private val dao: LibraryDao,
    private val cwa: CwaClient,
    private val accounts: AccountStore,
    private val files: LibraryFiles,
    private val validator: EpubValidator,
    private val progress: ProgressSync,
    private val autoDownload: suspend () -> AutoDownload,
) {
    var native: NativeMedia? = null
    private val locks = KeyedMutex()

    /** [attempt] counts from 1. After [MAX_ATTEMPTS] she's told, and the next sync starts over. */
    suspend fun download(accountKey: String, bookId: Long, attempt: Int = 1): DownloadResult = locks.withLock(accountKey, bookId) {
        val account = accounts.current()?.takeIf { it.key == accountKey } ?: return@withLock DownloadResult.DROPPED
        val book = dao.book(accountKey, bookId) ?: return@withLock DownloadResult.DROPPED
        native?.let { media ->
            return@withLock media.epub(account, book, validator, attempt >= MAX_ATTEMPTS) {
                belongs(accountKey, bookId) || !leaveOut(account, bookId)
            }
        }
        if (!BuildConfig.DEBUG || !account.hasServer) return@withLock DownloadResult.DROPPED
        val target = files.epub(account, bookId)
        if (book.downloadState == DownloadState.READY && target.exists()) return@withLock DownloadResult.READY
        if (!belongs(accountKey, bookId) && leaveOut(account, bookId)) return@withLock DownloadResult.DROPPED
        val result = try {
            get(account, bookId, target)
        } catch (e: ServerException.Unauthorized) {
            if (accounts.current()?.password == account.password) {
                accounts.setExpired(account)
                DownloadResult.FAILED
            } else DownloadResult.RETRY // She has signed in again since. Try with the new password.
        } catch (e: ServerException) {
            SrLog.w("download", "book $bookId: ${e.message}")
            if (e is ServerException.BadStatus && e.code in 400..499) DownloadResult.FAILED else DownloadResult.RETRY
        } catch (e: IOException) {
            SrLog.w("download", "book $bookId: storage problem", e)
            DownloadResult.RETRY
        }
        when {
            // A full disk isn't the book's fault, and Home already says there's no space.
            result == DownloadResult.FAILED || result == DownloadResult.RETRY && attempt >= MAX_ATTEMPTS && files.hasSpace() -> {
                if (accounts.isCurrent(account)) dao.endDownload(accountKey, bookId, DownloadState.FAILED)
                DownloadResult.FAILED
            }
            else -> result
        }
    }

    private suspend fun get(account: Account, bookId: Long, target: File): DownloadResult {
        // A valid file from an interrupted run is kept, never fetched again.
        if (!(target.exists() && validator.opens(target))) {
            if (!files.hasSpace()) return DownloadResult.RETRY
            if (!fetch(account, bookId, target)) return DownloadResult.FAILED
        }
        val md5 = withContext(Dispatchers.IO) { partialMd5(target) }
        if (!accounts.isCurrent(account) || dao.book(account.key, bookId) == null) {
            // The same account signed in again may be using this file. Anyone else isn't, and neither is a deleted book.
            if (accounts.isCurrent(account) || accounts.current()?.source != account.source) files.deleteBook(account, bookId)
            return DownloadResult.DROPPED
        }
        dao.setFile(account.key, bookId, target.path, md5, lastSpineIndex(target))
        fillSeriesNumber(account.key, bookId, target)
        SrLog.i("download", "book $bookId ready, ${target.length() / 1024} KiB")
        try {
            progress.hydrate(account, bookId)
        } catch (e: ServerException) {
            // The book itself is fine. The next sync asks again.
            if (e is ServerException.Unauthorized) accounts.setExpired(account)
            SrLog.w("download", "book $bookId: no progress yet: ${e.message}")
        }
        // Only now, so Home never shows a finished download whose place is still on its way.
        if (!accounts.isCurrent(account)) return DownloadResult.DROPPED
        // She may have said no while it was on its way.
        if (!belongs(account.key, bookId) && leaveOut(account, bookId)) return DownloadResult.DROPPED
        if (dao.endDownload(account.key, bookId, DownloadState.READY) > 0) return DownloadResult.READY
        return if (leaveOut(account, bookId)) DownloadResult.DROPPED else DownloadResult.RETRY
    }

    private suspend fun belongs(accountKey: String, bookId: Long): Boolean {
        val all = dao.downloadFacts(accountKey, dao.books(accountKey))
        return all.firstOrNull { it.bookId == bookId }?.let { DownloadRules.belongs(it, all, autoDownload()) } == true
    }

    /** False when she wants the book after all: then it stays. Call with the book's lock held. */
    private suspend fun leaveOut(account: Account, bookId: Long): Boolean {
        if (dao.leaveOut(account.key, bookId) == 0 && dao.book(account.key, bookId) != null) return false
        withContext(Dispatchers.IO) { files.deleteEpub(account, bookId) }
        SrLog.i("download", "book $bookId is left out")
        return true
    }

    /** Deletes the file of a book that shouldn't be here, once no download is using it. If she has changed her mind by then, it stays. */
    suspend fun deleteAbsent(account: Account, bookId: Long) = locks.withLock(account.key, bookId) {
        if (accounts.isCurrent(account) && dao.book(account.key, bookId)?.downloadState == DownloadState.ABSENT) leaveOut(account, bookId)
    }

    private suspend fun lastSpineIndex(epub: File): Int? = withContext(Dispatchers.IO) { runCatching { Opf.read(epub).spine.size }.getOrNull() }

    /** Files from before this was stored get it now. */
    suspend fun fillLastSpineIndex(accountKey: String, bookId: Long) {
        val book = dao.book(accountKey, bookId) ?: return
        if (book.lastSpineIndex != null || book.epubFile == null) return
        lastSpineIndex(File(book.epubFile))?.let { dao.setLastSpineIndex(accountKey, bookId, it) }
    }

    /** False when what arrived isn't a book. CWA rewrites metadata on every download, so a partial file can't be resumed. */
    private suspend fun fetch(account: Account, bookId: Long, target: File): Boolean {
        val part = files.part(account, bookId)
        try {
            cwa.download(account, bookId, part)
            if (!validator.opens(part)) return false
            withContext(Dispatchers.IO) { if (!part.renameTo(target)) throw IOException("couldn't rename ${part.name}") }
            return true
        } finally {
            part.delete()
        }
    }

    /** `/ajax/book` is the first choice for the number; the file is the fallback. */
    suspend fun fillSeriesNumber(accountKey: String, bookId: Long, epub: File) {
        val book = dao.book(accountKey, bookId) ?: return
        if (book.seriesId == null || book.seriesIndex != null) return
        val index = withContext(Dispatchers.IO) { runCatching { Opf.read(epub).seriesIndex }.getOrNull() } ?: return
        dao.setSeriesIndex(accountKey, bookId, index)
    }

    private companion object { const val MAX_ATTEMPTS = 3 }
}

/** Covers are turned into e-ink grays once, at display size, and kept on disk. */
/** Throws [ServerException] for server trouble and [IOException] for storage trouble. */
class Covers(private val dao: LibraryDao, private val cwa: CwaClient, private val files: LibraryFiles) {
    suspend fun fetch(account: Account, bookId: Long, version: String?, now: Long) {
        if (!BuildConfig.DEBUG || !account.hasServer || !files.hasSpace()) return
        val bytes = cwa.cover(account, bookId)
        val file = save(files.cover(account, bookId, version, bytes), bytes) ?: throw ServerException.BadAnswer("a cover that isn't an image")
        file.setLastModified(now) // [isDue] goes by it, also when it's the same picture again.
        dao.setCover(account.key, bookId, file.path)
        files.deleteCovers(account, bookId, keep = file)
    }

    /**
     * CWA gives out small copies of its covers and may renew them only at night. So one from the day the book changed can
     * still be the old one. Such a cover is asked for again a few times, until a day has passed.
     */
    fun isDue(account: Account, book: BookEntity, now: Long): Boolean {
        val file = book.coverFile?.let(::File)?.takeIf { it.exists() && files.isCover(it, account, book.bookId, book.lastModified) } ?: return true
        val changed = book.lastModified?.let { runCatching { OffsetDateTime.parse(it.replace(' ', 'T')).toInstant().toEpochMilli() }.getOrNull() } ?: return false
        val saved = file.lastModified()
        return saved < changed + DAY && now >= saved + DAY / 4
    }

    /** The picture as e-ink shows it best. Null when it's no picture. */
    suspend fun save(account: Account, bookId: Long, version: String?, bytes: ByteArray): File? = save(files.cover(account, bookId, version), bytes)

    suspend fun save(file: File, bytes: ByteArray): File? = withContext(Dispatchers.Default) {
        if (file.exists()) return@withContext file
        val cover = decode(bytes) ?: return@withContext null
        val part = File(file.path + ".part")
        try {
            val written = part.outputStream().use { cover.compress(Bitmap.CompressFormat.WEBP_LOSSY, 92, it) }
            if (!written || !part.renameTo(file)) throw IOException("couldn't save a cover")
        } finally {
            part.delete()
        }
        file
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = Integer.highestOneBit((bounds.outWidth / WIDTH).coerceAtLeast(1))
        }) ?: return null
        val width = minOf(WIDTH, source.width)
        val height = (source.height.toLong() * width / source.width).toInt().coerceAtLeast(1)
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { out ->
            Canvas(out).drawBitmap(source, null, android.graphics.Rect(0, 0, width, height),
                Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = EINK })
        }
    }

    private companion object {
        const val DAY = 24 * 60 * 60 * 1000L
        /** The book page's cover is the widest at 240 dp, which is 450 px on the Go 7. */
        const val WIDTH = 480
        val EINK = ColorMatrixColorFilter(ColorMatrix().apply {
            setSaturation(0f)
            // More contrast around middle gray, slightly lifted, because e-ink shows dark grays as black.
            val c = 1.25f; val b = 128 * (1 - c) + 8
            postConcat(ColorMatrix(floatArrayOf(c, 0f, 0f, 0f, b, 0f, c, 0f, 0f, b, 0f, 0f, c, 0f, b, 0f, 0f, 0f, 1f, 0f)))
        })
    }
}
