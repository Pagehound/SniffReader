package codes.noli.sniffreader.data.local

import codes.noli.sniffreader.domain.isFolderAudio
import androidx.room.AutoMigration
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import androidx.room.migration.AutoMigrationSpec
import androidx.sqlite.db.SupportSQLiteDatabase
import codes.noli.sniffreader.data.pagehound.LocalPreferences
import codes.noli.sniffreader.data.pagehound.PagehoundChange
import codes.noli.sniffreader.data.pagehound.PagehoundCounter
import codes.noli.sniffreader.data.pagehound.PagehoundDao
import codes.noli.sniffreader.data.pagehound.PagehoundEntry
import codes.noli.sniffreader.data.pagehound.PagehoundJournal
import codes.noli.sniffreader.data.pagehound.PagehoundSnapshot
import codes.noli.sniffreader.domain.AnalysisMode
import codes.noli.sniffreader.domain.AnalysisTarget
import codes.noli.sniffreader.domain.Choice
import codes.noli.sniffreader.domain.DownloadFacts
import codes.noli.sniffreader.domain.ListeningState
import codes.noli.sniffreader.domain.ProgressState
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.SentListening
import codes.noli.sniffreader.domain.SeriesNames
import codes.noli.sniffreader.domain.ServerListening
import codes.noli.sniffreader.domain.ServerRecord
import codes.noli.sniffreader.domain.Side
import codes.noli.sniffreader.domain.Tie
import kotlinx.coroutines.flow.Flow

/** ABSENT: not on the device, on purpose. */
/** GONE: its file isn't in her folder any more. Nothing shows it, but everything about it stays for when the file comes back. */
enum class DownloadState { WAITING, READY, FAILED, ABSENT, GONE }

// Every row carries its account, so a late write from a previous account can never show up in the current one.

@Entity(tableName = "books", primaryKeys = ["accountKey", "bookId"])
data class BookEntity(
    val accountKey: String,
    val bookId: Long,
    /** The server's id for the book, or the EPUB's own identifier. */
    val uuid: String,
    val title: String,
    val sortTitle: String,
    /** One author per line. */
    val authors: String,
    val description: String?,
    val addedAt: Long,
    val seriesId: Long? = null,
    val seriesIndex: Double? = null,
    /** The server's last_modified when we last read this book's details. */
    val lastModified: String? = null,
    /** When we last read the details; null means they still have to be read. */
    val detailsAt: Long? = null,
    val coverFile: String? = null,
    val epubFile: String? = null,
    val partialMd5: String? = null,
    /** Only for books from a folder. The other one is a checksum of the chapters and pictures alone. */
    val fileSize: Long? = null,
    val textMd5: String? = null,
    val lastOpenedAt: Long? = null,
    val downloadState: DownloadState = DownloadState.WAITING,
    @ColumnInfo(defaultValue = "NONE") val choice: Choice = Choice.NONE,
    /** The number of spine entries, so "finished" can be sent without the file. */
    val lastSpineIndex: Int? = null,
    /** The server's tags, one per line, junk included. */
    @ColumnInfo(defaultValue = "") val tags: String = "",
    /** The genres she chose, one per line. Null: she hasn't chosen. Empty: she chose none. */
    val ownGenres: String? = null,
    /** What the genres were before the change the server hasn't seen. Null: it has seen everything. */
    val genresBefore: String? = null,
    /** The series she put it in, until the server says the same. Empty: in no series. Null: as on the server. */
    val ownSeries: String? = null,
    val ownNumber: Double? = null,
    /** False: there's only a recording. Its [bookId] is below zero, and neither the Calibre server nor the folder ever hears of it. */
    @ColumnInfo(defaultValue = "1") val hasText: Boolean = true,
)

/** The server has to hear about her series. Not when she wants none and it has none. */
val BookEntity.seriesUnsent get() = ownSeries != null && !(ownSeries.isEmpty() && seriesId == null)

@Entity(tableName = "series", primaryKeys = ["accountKey", "seriesId"])
data class SeriesEntity(val accountKey: String, val seriesId: Long, val name: String, val sortName: String)

data class ServerCopy(val progress: String, val percentage: Double, val timestamp: Long?, val deviceId: String?) {
    fun toRecord() = ServerRecord(progress, percentage, timestamp, deviceId)
}

private fun ServerRecord.toCopy() = ServerCopy(progress, percentage, timestamp, deviceId)

@Entity(tableName = "reading_state", primaryKeys = ["accountKey", "bookId"])
data class ReadingStateEntity(
    val accountKey: String,
    val bookId: Long,
    val locatorJson: String? = null,
    val totalProgression: Double = 0.0,
    val status: ReadStatus = ReadStatus.NOT_STARTED,
    val finishedAt: Long? = null,
    val dirty: Boolean = false,
    val markPending: Boolean = false,
    val localRevision: Long = 0,
    val hydrated: Boolean = false,
    val spineIndex: Int? = null,
    @Embedded(prefix = "lastServer_") val lastServer: ServerCopy? = null,
    @Embedded(prefix = "conflictServer_") val conflictServer: ServerCopy? = null,
) {
    fun toState() = ProgressState(locatorJson, spineIndex, totalProgression, status, finishedAt, dirty, markPending, localRevision,
        hydrated, lastServer?.toRecord(), conflictServer?.toRecord())

    companion object {
        fun of(accountKey: String, bookId: Long, s: ProgressState) = ReadingStateEntity(accountKey, bookId, s.locatorJson,
            s.totalProgression, s.status, s.finishedAt, s.dirty, s.markPending, s.localRevision, s.hydrated, s.spineIndex,
            s.baseline?.toCopy(), s.conflict?.toCopy())
    }
}

/**
 * What should be true here, next to what the server last said. The difference is what still has to be sent: no
 * [serverId] means create it, another [serverName] means rename it, [deleted] means delete it.
 */
@Entity(tableName = "collections", indices = [Index("accountKey")])
data class CollectionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountKey: String,
    val name: String,
    val serverId: Long? = null,
    val serverName: String? = null,
    /** The name in a create or rename that was sent and not answered yet. The server may have it by now. */
    val askedName: String? = null,
    val shared: Boolean = false,
    val deleted: Boolean = false,
)

/** NONE: the server has it too. */
enum class Unsent { NONE, ADD, REMOVE }

@Entity(tableName = "collection_books", primaryKeys = ["collectionId", "bookId"])
data class CollectionBookEntity(val collectionId: Long, val bookId: Long, val unsent: Unsent)

/** What Open Library said about a book: genres, one per line, or empty when it didn't know. [failed]: it gave no proper answer. */
@Entity(tableName = "book_lookups", primaryKeys = ["accountKey", "bookId"])
data class BookLookupEntity(val accountKey: String, val bookId: Long, val genres: String, val at: Long, val failed: Boolean = false)

/** And about an author: the file of a photo, or null when there is none. */
@Entity(tableName = "author_lookups", primaryKeys = ["accountKey", "name"])
data class AuthorLookupEntity(val accountKey: String, val name: String, val photo: String?, val at: Long, val failed: Boolean = false)

/**
 * An EPUB in her folder, and the book it is. Two copies of one book are two files. [refused]: it couldn't be read as a
 * book; it keeps the one it was before. [stamp] is its size and time, null when they say nothing.
 */
@Entity(tableName = "files", primaryKeys = ["accountKey", "tree", "path"])
data class FileEntity(val accountKey: String, val tree: String, val path: String, val documentId: String, val stamp: String?, val bookId: Long?, val refused: Boolean = false)

/** What a book's file says, without what she has said about it. */
data class FileFacts(
    val accountKey: String, val bookId: Long, val uuid: String, val title: String, val sortTitle: String, val authors: String, val description: String?,
    val seriesId: Long?, val seriesIndex: Double?, val coverFile: String?, val partialMd5: String?, val fileSize: Long?, val textMd5: String?, val lastSpineIndex: Int?, val tags: String, val detailsAt: Long?,
)

// ---- audiobooks ----

/** A recording on the Audiobookshelf server, and the book it is. [bookId] is an ebook here, or a row of its own. */
@Entity(tableName = "recordings", primaryKeys = ["accountKey", "itemId"], indices = [Index("bookId")])
data class RecordingEntity(
    val accountKey: String,
    val itemId: String,
    val bookId: Long,
    val title: String,
    /** One per line. */
    val authors: String,
    val narrators: String,
    val description: String?,
    val genres: String,
    val series: String?,
    val number: Double?,
    val language: String?,
    val seconds: Double,
    /** One per line: where it starts, a tab, and its name. */
    val chapters: String,
    /** One per line: its id on the server, its length and its size, with tabs. */
    val files: String,
    val addedAt: Long,
    /** The server's time of its last change, and when we last read it all. */
    val updatedAt: Long,
    val readAt: Long,
    val coverFile: String? = null,
    /** The [updatedAt] of that cover. */
    val coverOf: Long? = null,
    /** She said it isn't this ebook. */
    val separated: Boolean = false,
    /** READY: all of its audio is here. ABSENT: at most what was just played. */
    val audio: DownloadState = DownloadState.ABSENT,
    /** Get audiobook, or Remove audiobook. */
    val choice: Choice = Choice.NONE,
    /** Was the voice found in the ebook? */
    val proof: Proof = Proof.UNKNOWN,
    /** Checksum of the ebook's words and the recording's files, from when it was looked for. */
    val proofOf: String? = null,
    /** The first word that's read aloud, and when. */
    val firstWord: Int? = null,
    val firstSecond: Double? = null,
    @ColumnInfo(defaultValue = "'AUTO'") val analysisMode: AnalysisMode = AnalysisMode.AUTO,
    @ColumnInfo(defaultValue = "0") val analysisRevision: Long = 0,
)

val RecordingEntity.target get() = AnalysisTarget(accountKey, bookId, itemId, analysisRevision)

/** Includes silent pieces. Only an unfinished attempt has NULL words. */
data class AnalysisCounts(val done: Int, val light: Int, val gaps: Int)

/** What the server says about a recording, without what we have found out or done. */
data class RecordingFacts(
    val accountKey: String, val itemId: String, val title: String, val authors: String, val narrators: String, val description: String?, val genres: String,
    val series: String?, val number: Double?, val language: String?, val seconds: Double, val chapters: String, val files: String, val addedAt: Long, val updatedAt: Long, val readAt: Long,
)

data class ListeningCopy(val seconds: Double, val finished: Boolean, val at: Long?) { fun toServer() = ServerListening(seconds, finished, at) }
private fun ServerListening.toCopy() = ListeningCopy(seconds, finished, at)
data class SentCopy(val seconds: Double, val finished: Boolean, val revision: Long) { fun toSent() = SentListening(seconds, finished, revision) }
private fun SentListening.toCopy() = SentCopy(seconds, finished, revision)

@Entity(tableName = "listening_state", primaryKeys = ["accountKey", "itemId"])
data class ListeningStateEntity(
    val accountKey: String,
    val itemId: String,
    val seconds: Double? = null,
    val status: ReadStatus = ReadStatus.NOT_STARTED,
    val wasFinished: Boolean = false,
    val finishedAt: Long? = null,
    val dirty: Boolean = false,
    val markPending: Boolean = false,
    val onlyFollowed: Boolean = false,
    val localRevision: Long = 0,
    val hydrated: Boolean = false,
    @Embedded(prefix = "lastServer_") val lastServer: ListeningCopy? = null,
    @Embedded(prefix = "sending_") val sending: SentCopy? = null,
    val backdate: Boolean = false,
    @Embedded(prefix = "conflictServer_") val conflictServer: ListeningCopy? = null,
    val lastListenedAt: Long? = null,
    val startedAt: Double? = null,
) {
    fun toState() = ListeningState(seconds, status, wasFinished, finishedAt, dirty, markPending, onlyFollowed, localRevision, hydrated, lastServer?.toServer(),
        sending?.toSent(), backdate, conflictServer?.toServer(), lastListenedAt, startedAt)

    companion object {
        fun of(accountKey: String, itemId: String, state: ListeningState): ListeningStateEntity {
            val s = if (itemId.isFolderAudio) state.copy(hydrated = true, dirty = false, markPending = false, backdate = false,
                lastServer = null, sending = null, conflict = null) else state
            return ListeningStateEntity(accountKey, itemId, s.seconds, s.status, s.wasFinished, s.finishedAt, s.dirty, s.markPending,
            s.onlyFollowed, s.localRevision, s.hydrated, s.lastServer?.toCopy(), s.sending?.toCopy(), s.backdate, s.conflict?.toCopy(), s.lastListenedAt, s.startedAt)
        }
    }
}

/**
 * When page and audio were last at the same words, and what each of them had before it last gave way (JSON). All of it
 * is about this text of the ebook and these files of the recording: when either changes, it goes.
 */
@Entity(tableName = "tied", primaryKeys = ["accountKey", "itemId"])
data class TieEntity(
    val accountKey: String, val itemId: String,
    val pageRevision: Long? = null, val audioRevision: Long? = null, val word: Int? = null, val second: Double? = null, val led: Side? = null,
    val pageNote: String? = null, val audioNote: String? = null,
    /** The first word of her page, for the revision of the page it was looked up at. The same for the audio: the word spoken at its second. */
    val pageWord: Int? = null, val pageWordOf: Long? = null, val audioWord: Int? = null, val audioWordOf: Long? = null,
) {
    val tie get() = if (pageRevision != null && audioRevision != null && second != null) Tie(pageRevision, audioRevision, word, second, led) else null
}

/**
 * A piece of a recording that was listened to beforehand ([Beforehand][codes.noli.sniffreader.domain.Pieces]). [of]: the
 * ebook's words and the recording's files it belongs to, as in [RecordingEntity.proofOf]. It's in the key, so a row of
 * another text is never taken for one of this, and never replaces it.
 */
@Entity(tableName = "heard", primaryKeys = ["accountKey", "itemId", "of", "piece"])
class HeardEntity(
    val accountKey: String, val itemId: String, val of: String,
    /** Below zero: that file of the recording can't be read (-1 is the first one). */
    val piece: Int,
    /** How often it was begun. */
    val tries: Int,
    /** Null: begun, and not finished. Empty: nothing of the book was found in it. */
    val words: ByteArray?,
)

/** How the last look at the Audiobookshelf server went. [lastBookId]: the lowest id ever given to a row of its own. */
@Entity(tableName = "audio_meta", primaryKeys = ["accountKey"])
data class AudioMetaEntity(val accountKey: String, val lastSuccessAt: Long? = null, val lastResult: String? = null, val lastBookId: Long = 0)

/** [HeardEntity] without its words. */
data class HeardPiece(val piece: Int, val tries: Int, val isDone: Boolean)

data class RecordingWithState(@Embedded val recording: RecordingEntity, @Relation(parentColumn = "itemId", entityColumn = "itemId") val states: List<ListeningStateEntity>) {
    val state get() = states.firstOrNull { it.accountKey == recording.accountKey }?.toState() ?: ListeningState()
}

// ---- the rest ----

@Entity(tableName = "sync_meta", primaryKeys = ["accountKey"])
data class SyncMetaEntity(val accountKey: String, val lastSuccessAt: Long? = null, val lastResult: String? = null)

data class BookWithState(
    @Embedded val book: BookEntity,
    val seriesName: String?,
    val foundGenres: String?,
    val status: ReadStatus?,
    val totalProgression: Double?,
    val finishedAt: Long?,
    val hydrated: Boolean?,
    val locatorJson: String?,
    @ColumnInfo(name = "lastServer_timestamp") val serverTimestamp: Long?,
    @Relation(entity = RecordingEntity::class, parentColumn = "bookId", entityColumn = "bookId") val recordings: List<RecordingWithState> = emptyList(),
) {
    /** At most one. */
    val recording get() = recordings.firstOrNull { it.recording.accountKey == book.accountKey }
}

data class HeardSeries(val bookId: Long, val series: String)

data class CollectionRow(val id: Long, val name: String, val shared: Boolean, val bookId: Long?)

private const val LIBRARY = """SELECT b.*, s.name AS seriesName, l.genres AS foundGenres, r.status, r.totalProgression, r.finishedAt, r.hydrated, r.locatorJson, r.lastServer_timestamp
        FROM books b
        LEFT JOIN series s ON s.accountKey = b.accountKey AND s.seriesId = b.seriesId
        LEFT JOIN reading_state r ON r.accountKey = b.accountKey AND r.bookId = b.bookId
        LEFT JOIN book_lookups l ON l.accountKey = b.accountKey AND l.bookId = b.bookId
        WHERE b.accountKey = :accountKey AND b.downloadState != 'GONE'"""

@Dao
interface LibraryDao {
    @Transaction @Query(LIBRARY) fun observeLibrary(accountKey: String): Flow<List<BookWithState>>
    @Transaction @Query(LIBRARY) suspend fun library(accountKey: String): List<BookWithState>

    /** All of it or nothing, also when the app is killed halfway. And the screen is drawn once, not once per row. */
    @Transaction suspend fun together(block: suspend () -> Unit) = block()

    /** How many of her changes the server doesn't have yet. It never gets those of books that are only audio. */
    @Query("""SELECT (SELECT COUNT(*) FROM books WHERE accountKey = :accountKey AND hasText = 1 AND (genresBefore IS NOT NULL OR ownSeries IS NOT NULL AND NOT (ownSeries = '' AND seriesId IS NULL)))
        + (SELECT COUNT(*) FROM collections WHERE accountKey = :accountKey AND shared = 0 AND (serverId IS NULL OR deleted = 1 OR askedName IS NOT NULL OR serverName IS NOT name))
        + (SELECT COUNT(*) FROM collection_books b JOIN collections c ON c.id = b.collectionId WHERE c.accountKey = :accountKey AND b.unsent != 'NONE' AND b.bookId > 0)""")
    fun observeUnsent(accountKey: String): Flow<Int>

    @Query("SELECT * FROM series WHERE accountKey = :accountKey")
    fun observeSeries(accountKey: String): Flow<List<SeriesEntity>>

    @Query("SELECT * FROM series WHERE accountKey = :accountKey")
    suspend fun series(accountKey: String): List<SeriesEntity>

    @Query("SELECT bookId, series FROM recordings WHERE accountKey = :accountKey AND series IS NOT NULL AND bookId != 0")
    suspend fun heardSeries(accountKey: String): List<HeardSeries>

    @Query("SELECT * FROM sync_meta WHERE accountKey = :accountKey")
    fun observeMeta(accountKey: String): Flow<SyncMetaEntity?>

    @Query("SELECT * FROM books WHERE accountKey = :accountKey")
    suspend fun books(accountKey: String): List<BookEntity>

    @Query("SELECT * FROM books WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun book(accountKey: String, bookId: Long): BookEntity?

    @Upsert suspend fun upsertBooks(books: List<BookEntity>)

    // ---- her folder ----

    @Insert suspend fun insertBook(book: BookEntity)
    @Update(entity = BookEntity::class) suspend fun updateFacts(facts: FileFacts)

    @Query("UPDATE books SET downloadState = :state WHERE accountKey = :accountKey AND bookId = :bookId AND downloadState != :state")
    suspend fun setDownloadState(accountKey: String, bookId: Long, state: DownloadState)

    @Query("SELECT * FROM files WHERE accountKey = :accountKey")
    suspend fun files(accountKey: String): List<FileEntity>

    @Query("SELECT * FROM files WHERE accountKey = :accountKey AND tree = :tree AND bookId = :bookId AND refused = 0")
    suspend fun filesOf(accountKey: String, tree: String, bookId: Long): List<FileEntity>

    @Upsert suspend fun upsertFiles(files: List<FileEntity>)
    @Delete suspend fun deleteFiles(files: List<FileEntity>)

    /** The next check looks at it again. */
    @Query("UPDATE files SET stamp = NULL WHERE accountKey = :accountKey AND tree = :tree AND path = :path")
    suspend fun forgetStamp(accountKey: String, tree: String, path: String)

    /** The files she can't read, by their path. */
    @Query("""SELECT f.path FROM files f LEFT JOIN books b ON b.accountKey = f.accountKey AND b.bookId = f.bookId
        WHERE f.accountKey = :accountKey AND f.tree = :tree AND f.refused = 1 AND (b.downloadState IS NULL OR b.downloadState != 'GONE') ORDER BY f.path""")
    fun observeRefused(accountKey: String, tree: String): Flow<List<String>>

    @Query("DELETE FROM series WHERE accountKey = :accountKey AND seriesId NOT IN (SELECT seriesId FROM books WHERE accountKey = :accountKey AND seriesId IS NOT NULL)")
    suspend fun deleteUnusedSeries(accountKey: String)

    // ---- everything else ----

    @Query("""UPDATE books SET seriesIndex = :seriesIndex, lastModified = :lastModified, tags = :tags, detailsAt = :at
        WHERE accountKey = :accountKey AND bookId = :bookId""")
    suspend fun setDetails(accountKey: String, bookId: Long, seriesIndex: Double?, lastModified: String?, tags: String, at: Long)

    @Query("UPDATE books SET seriesIndex = :seriesIndex WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun setSeriesIndex(accountKey: String, bookId: Long, seriesIndex: Double)

    @Query("UPDATE books SET ownGenres = :own, genresBefore = COALESCE(genresBefore, :before) WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun setOwnGenres(accountKey: String, bookId: Long, own: String, before: String)

    /** Before genres are added on the server: if the answer gets lost and she takes them off again, they still have to be taken off there. */
    @Query("UPDATE books SET genresBefore = :before WHERE accountKey = :accountKey AND bookId = :bookId AND genresBefore IS NOT NULL")
    suspend fun widenGenresBefore(accountKey: String, bookId: Long, before: String)

    /** The server has them, unless she has changed them again since. */
    @Query("UPDATE books SET genresBefore = NULL WHERE accountKey = :accountKey AND bookId = :bookId AND ownGenres = :own")
    suspend fun settleGenres(accountKey: String, bookId: Long, own: String)

    /** The server has genres for the book now. It isn't asked about again. */
    @Query("UPDATE book_lookups SET genres = '' WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun forgetFound(accountKey: String, bookId: Long)

    @Query("UPDATE books SET tags = :tags WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun setTags(accountKey: String, bookId: Long, tags: String)

    @Query("UPDATE books SET ownSeries = :series, ownNumber = :number WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun setOwnSeries(accountKey: String, bookId: Long, series: String, number: Double?)

    /** The server says the same now, unless she has changed it again since. */
    @Query("UPDATE books SET ownSeries = NULL, ownNumber = NULL WHERE accountKey = :accountKey AND bookId = :bookId AND ownSeries = :series AND ownNumber IS :number")
    suspend fun settleSeries(accountKey: String, bookId: Long, series: String, number: Double?)

    @Query("UPDATE books SET coverFile = :file WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun setCover(accountKey: String, bookId: Long, file: String?)

    /** Her choice shows at once: a book she removes is absent, one she gets is waiting. */
    @Query("UPDATE books SET choice = :choice, downloadState = :state WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun setChoice(accountKey: String, bookId: Long, choice: Choice, state: DownloadState)

    @Query("UPDATE books SET lastOpenedAt = :at WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun setOpened(accountKey: String, bookId: Long, at: Long)

    @Query("UPDATE books SET lastSpineIndex = :index WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun setLastSpineIndex(accountKey: String, bookId: Long, index: Int)

    /** Only if nothing changed since the row was read: she may have tapped Get book or Remove, or its download finished. */
    @Query("""UPDATE books SET downloadState = :to WHERE accountKey = :accountKey AND bookId = :bookId
        AND choice = :choice AND downloadState = :from""")
    suspend fun changeDownload(accountKey: String, bookId: Long, choice: Choice, from: DownloadState, to: DownloadState): Int

    /** READY or FAILED, unless the book was removed or left out while it downloaded. */
    @Query("UPDATE books SET downloadState = :to WHERE accountKey = :accountKey AND bookId = :bookId AND downloadState = 'WAITING'")
    suspend fun endDownload(accountKey: String, bookId: Long, to: DownloadState): Int

    /** Unless she wants it after all. The checksum stays: it's how the server finds her progress. */
    @Query("""UPDATE books SET epubFile = NULL, downloadState = 'ABSENT'
        WHERE accountKey = :accountKey AND bookId = :bookId AND choice != 'WANTED'""")
    suspend fun leaveOut(accountKey: String, bookId: Long): Int

    @Query("UPDATE books SET epubFile = :file, partialMd5 = :md5, lastSpineIndex = :lastSpineIndex WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun setFile(accountKey: String, bookId: Long, file: String, md5: String, lastSpineIndex: Int?)

    @Query("DELETE FROM books WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun deleteBook(accountKey: String, bookId: Long)

    @Upsert suspend fun upsertSeries(series: List<SeriesEntity>)

    /** The server's. Those that only recordings are in have an id below zero, and stay. */
    @Query("DELETE FROM series WHERE accountKey = :accountKey AND seriesId >= 0")
    suspend fun deleteSeries(accountKey: String)

    @Query("SELECT * FROM reading_state WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun state(accountKey: String, bookId: Long): ReadingStateEntity?

    @Query("SELECT * FROM reading_state WHERE accountKey = :accountKey")
    suspend fun states(accountKey: String): List<ReadingStateEntity>

    @Upsert suspend fun upsertState(state: ReadingStateEntity)

    /** Does nothing when the book is gone, so a late save can't bring back a deleted book or a wiped account. */
    @Transaction
    suspend fun saveState(state: ReadingStateEntity) {
        if (book(state.accountKey, state.bookId) != null) upsertState(state)
    }

    /** Every book in [books] as the download rules see it. */
    suspend fun downloadFacts(accountKey: String, books: List<BookEntity>): List<DownloadFacts> {
        val finished = states(accountKey).filter { it.status == ReadStatus.FINISHED }.map { it.bookId }.toSet()
        val names = SeriesNames(series(accountKey).associate { it.seriesId to it.name })
        val heard = heardSeries(accountKey).associate { it.bookId to it.series }
        return books.map { DownloadFacts(it.bookId, names.idOf(it.seriesId, it.ownSeries, heard[it.bookId]), it.choice, it.downloadState == DownloadState.READY, it.bookId in finished) }
    }

    @Query("SELECT * FROM book_lookups WHERE accountKey = :accountKey")
    suspend fun bookLookups(accountKey: String): List<BookLookupEntity>
    @Query("SELECT * FROM author_lookups WHERE accountKey = :accountKey")
    suspend fun authorLookups(accountKey: String): List<AuthorLookupEntity>
    @Query("SELECT * FROM author_lookups WHERE accountKey = :accountKey AND photo IS NOT NULL")
    fun observePhotos(accountKey: String): Flow<List<AuthorLookupEntity>>
    @Query("DELETE FROM book_lookups WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun dropBookLookup(accountKey: String, bookId: Long)
    @Upsert suspend fun putBookLookup(l: BookLookupEntity)
    @Upsert suspend fun putAuthorLookup(l: AuthorLookupEntity)

    @Query("SELECT * FROM collections WHERE accountKey = :accountKey ORDER BY id")
    suspend fun collections(accountKey: String): List<CollectionEntity>

    @Query("SELECT * FROM collections WHERE id = :id")
    suspend fun collection(id: Long): CollectionEntity?

    @Query("SELECT * FROM collection_books WHERE collectionId = :id")
    suspend fun collectionBooks(id: Long): List<CollectionBookEntity>

    @Query("SELECT * FROM collection_books WHERE collectionId = :id AND bookId = :bookId")
    suspend fun collectionBook(id: Long, bookId: Long): CollectionBookEntity?

    @Insert suspend fun insertCollection(c: CollectionEntity): Long
    @Update suspend fun updateCollection(c: CollectionEntity)
    @Upsert suspend fun putCollectionBook(b: CollectionBookEntity)

    @Query("DELETE FROM collection_books WHERE collectionId = :id AND bookId = :bookId")
    suspend fun dropCollectionBook(id: Long, bookId: Long)

    @Query("DELETE FROM collections WHERE id = :id")
    suspend fun dropCollection(id: Long)

    @Query("DELETE FROM collection_books WHERE collectionId = :id")
    suspend fun dropCollectionBooks(id: Long)

    @Query("""SELECT c.id, c.name, c.shared, b.bookId FROM collections c
        LEFT JOIN collection_books b ON b.collectionId = c.id AND b.unsent != 'REMOVE'
        WHERE c.accountKey = :accountKey AND c.deleted = 0""")
    fun observeCollections(accountKey: String): Flow<List<CollectionRow>>

    @Query("DELETE FROM reading_state WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun deleteState(accountKey: String, bookId: Long)

    @Query("SELECT * FROM sync_meta WHERE accountKey = :accountKey")
    suspend fun meta(accountKey: String): SyncMetaEntity?

    @Upsert suspend fun upsertMeta(meta: SyncMetaEntity)
}

@Dao
interface AudioDao {
    @Query("SELECT * FROM recordings WHERE accountKey = :accountKey")
    suspend fun recordings(accountKey: String): List<RecordingEntity>

    @Query("SELECT * FROM recordings WHERE accountKey = :accountKey AND itemId = :itemId")
    suspend fun recording(accountKey: String, itemId: String): RecordingEntity?

    @Query("SELECT * FROM recordings WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun recordingOf(accountKey: String, bookId: Long): RecordingEntity?

    @Query("UPDATE recordings SET title = :title, authors = :authors, chapters = :chapters, coverFile = :cover WHERE accountKey = :key AND itemId = :item")
    suspend fun renameLocal(key: String, item: String, title: String, authors: String, chapters: String, cover: String?)

    @Insert suspend fun insert(r: RecordingEntity)
    @Update(entity = RecordingEntity::class) suspend fun updateFacts(f: RecordingFacts)

    /** With it goes whatever was found out about the two, but the tie, whose notes the caller may still need. */
    @Transaction suspend fun setBook(accountKey: String, itemId: String, bookId: Long, separated: Boolean) { putBook(accountKey, itemId, bookId, separated); forgetHeard(accountKey, itemId, null) }
    @Query("UPDATE recordings SET bookId = :bookId, separated = :separated, analysisMode = 'AUTO', analysisRevision = analysisRevision + 1, proof = 'UNKNOWN', proofOf = NULL, firstWord = NULL, firstSecond = NULL WHERE accountKey = :accountKey AND itemId = :itemId")
    suspend fun putBook(accountKey: String, itemId: String, bookId: Long, separated: Boolean)

    @Query("UPDATE recordings SET coverFile = :file, coverOf = :of WHERE accountKey = :accountKey AND itemId = :itemId")
    suspend fun setCover(accountKey: String, itemId: String, file: String?, of: Long)

    @Query("UPDATE recordings SET audio = :state WHERE accountKey = :accountKey AND itemId = :itemId")
    suspend fun setAudio(accountKey: String, itemId: String, state: DownloadState)

    @Query("UPDATE recordings SET audio = :state, choice = :choice WHERE accountKey = :accountKey AND itemId = :itemId")
    suspend fun setChoice(accountKey: String, itemId: String, choice: Choice, state: DownloadState)

    /** Only if it's still as it was: she may have removed it while it was on its way. */
    @Query("UPDATE recordings SET audio = :to WHERE accountKey = :accountKey AND itemId = :itemId AND audio = :from")
    suspend fun changeAudio(accountKey: String, itemId: String, from: DownloadState, to: DownloadState): Int

    @Transaction suspend fun deleteRecording(accountKey: String, itemId: String) { dropRecording(accountKey, itemId); forgetHeard(accountKey, itemId, null) }
    @Query("DELETE FROM recordings WHERE accountKey = :accountKey AND itemId = :itemId")
    suspend fun dropRecording(accountKey: String, itemId: String)

    @Query("SELECT * FROM listening_state WHERE accountKey = :accountKey AND itemId = :itemId")
    suspend fun state(accountKey: String, itemId: String): ListeningStateEntity?
    @Query("SELECT * FROM listening_state WHERE accountKey = :accountKey AND itemId = :itemId")
    fun observeState(accountKey: String, itemId: String): Flow<ListeningStateEntity?>
    @Query("SELECT * FROM listening_state WHERE accountKey = :accountKey")
    suspend fun states(accountKey: String): List<ListeningStateEntity>
    @Upsert suspend fun upsertState(s: ListeningStateEntity)
    @Query("DELETE FROM listening_state WHERE accountKey = :accountKey AND itemId = :itemId")
    suspend fun deleteState(accountKey: String, itemId: String)

    /** Check the handle while serialized with the scan publishing READY. */
    @Transaction suspend fun markUnavailable(key: String, item: String, current: () -> Boolean) {
        if (current()) changeAudio(key, item, DownloadState.READY, DownloadState.GONE)
    }

    /** Does nothing when the recording is gone, so a late save can't bring back one from a wiped account. */
    @Transaction suspend fun saveState(s: ListeningStateEntity) { if (recording(s.accountKey, s.itemId) != null) upsertState(s) }

    /** The same, and page and audio have nothing to do with each other any more. The notes stay. */
    @Transaction suspend fun saveUntied(s: ListeningStateEntity) { saveState(s); untie(s.accountKey, s.itemId) }
    @Query("UPDATE tied SET pageRevision = NULL, audioRevision = NULL WHERE accountKey = :accountKey AND itemId = :itemId")
    suspend fun untie(accountKey: String, itemId: String)

    @Query("SELECT * FROM tied WHERE accountKey = :accountKey AND itemId = :itemId")
    suspend fun tie(accountKey: String, itemId: String): TieEntity?
    @Upsert suspend fun upsertTie(t: TieEntity)
    @Query("UPDATE recordings SET firstWord = :word, firstSecond = :second WHERE accountKey = :accountKey AND itemId = :itemId AND bookId = :bookId")
    suspend fun setFirst(accountKey: String, itemId: String, bookId: Long, word: Int, second: Double)
    /** Not if it belongs to another ebook by now. For other words or other files, everything that was found out before goes: what was heard, the tie, the word numbers and the notes. */
    @Transaction suspend fun setProof(accountKey: String, itemId: String, bookId: Long, proof: Proof, of: String?) {
        val old = recording(accountKey, itemId)?.proofOf
        if (putProof(accountKey, itemId, bookId, proof, of) > 0) { forgetHeard(accountKey, itemId, of); if (old != null && old != of) deleteTie(accountKey, itemId) }
    }
    @Query("UPDATE recordings SET proof = :proof, proofOf = :of, firstWord = NULL, firstSecond = NULL WHERE accountKey = :accountKey AND itemId = :itemId AND bookId = :bookId")
    suspend fun putProof(accountKey: String, itemId: String, bookId: Long, proof: Proof, of: String?): Int

    // ---- listened to beforehand ----

    @Query("SELECT * FROM recordings WHERE accountKey = :key AND bookId = :bookId")
    fun observePair(key: String, bookId: Long): Flow<RecordingEntity?>

    @Query("""SELECT COUNT(words) AS done,
        COUNT(CASE WHEN words IS NOT NULL AND piece % :stride = 0 THEN 1 END) AS light,
        COUNT(CASE WHEN words IS NULL AND (piece < 0 OR tries >= :tries) THEN 1 END) AS gaps
        FROM heard WHERE accountKey = :key AND itemId = :item AND `of` = :of""")
    fun observeCounts(key: String, item: String, of: String, stride: Int, tries: Int): Flow<AnalysisCounts>

    @Query("""UPDATE recordings SET analysisMode = :mode, analysisRevision = analysisRevision + 1
        WHERE accountKey = :key AND itemId = :item AND bookId = :book AND analysisRevision = :revision""")
    suspend fun putAnalysis(key: String, item: String, book: Long, revision: Long, mode: AnalysisMode): Int

    /** A late tap or a sample still in the decoder cannot undo a newer choice. */
    @Transaction suspend fun changeAnalysis(t: AnalysisTarget, mode: AnalysisMode, retry: Boolean = false): Boolean {
        if (putAnalysis(t.accountKey, t.itemId, t.bookId, t.revision, mode) == 0) return false
        if (mode == AnalysisMode.CANCELED) forgetHeard(t.accountKey, t.itemId, null)
        else if (retry) clearTries(t.accountKey, t.itemId)
        return true
    }

    /** How far it is, without the words. */
    @Query("SELECT piece, tries, words IS NOT NULL AS isDone FROM heard WHERE accountKey = :accountKey AND itemId = :itemId AND `of` = :of")
    suspend fun pieces(accountKey: String, itemId: String, of: String): List<HeardPiece>
    @Query("SELECT * FROM heard WHERE accountKey = :accountKey AND itemId = :itemId AND `of` = :of AND length(words) > 0 ORDER BY piece")
    suspend fun heard(accountKey: String, itemId: String, of: String): List<HeardEntity>
    /** Pieces only come, and go all at once. So their number says whether there are new ones. */
    @Query("SELECT COUNT(*) FROM heard WHERE accountKey = :accountKey AND itemId = :itemId AND `of` = :of AND length(words) > 0")
    suspend fun countHeard(accountKey: String, itemId: String, of: String): Int
    @Upsert suspend fun putHeard(h: HeardEntity)
    /** Only while the recording is still what it was when the piece was begun. */
    @Transaction suspend fun saveHeard(h: HeardEntity, target: AnalysisTarget): Boolean {
        val r = recording(h.accountKey, h.itemId) ?: return false
        if (r.target != target || r.proof != Proof.PROVEN || r.proofOf != h.of || r.audio != DownloadState.READY ||
            (r.analysisMode != AnalysisMode.AUTO && r.analysisMode != AnalysisMode.REQUESTED)) return false
        putHeard(h)
        return true
    }
    @Query("DELETE FROM heard WHERE accountKey = :accountKey AND itemId = :itemId AND `of` = :of AND piece = :piece")
    suspend fun deletePiece(accountKey: String, itemId: String, of: String, piece: Int)
    /** Pausing a retry isn't a second failure. Never recreate a row removed by Cancel. */
    @Query("UPDATE heard SET tries = tries - 1 WHERE accountKey = :key AND itemId = :item AND `of` = :of AND piece = :piece AND words IS NULL AND tries > 1")
    suspend fun undoRetry(key: String, item: String, of: String, piece: Int)
    /** What was begun or couldn't be read is due again: its files have just come new. */
    @Query("DELETE FROM heard WHERE accountKey = :accountKey AND itemId = :itemId AND words IS NULL")
    suspend fun clearTries(accountKey: String, itemId: String)
    @Query("DELETE FROM heard WHERE accountKey = :accountKey AND itemId = :itemId AND (:but IS NULL OR `of` != :but)")
    suspend fun forgetHeard(accountKey: String, itemId: String, but: String?)
    @Query("DELETE FROM tied WHERE accountKey = :accountKey AND itemId = :itemId")
    suspend fun deleteTie(accountKey: String, itemId: String)

    @Query("SELECT * FROM audio_meta WHERE accountKey = :accountKey")
    suspend fun meta(accountKey: String): AudioMetaEntity?
    @Query("SELECT * FROM audio_meta WHERE accountKey = :accountKey")
    fun observeMeta(accountKey: String): Flow<AudioMetaEntity?>
    @Upsert suspend fun upsertMeta(m: AudioMetaEntity)

    /** How many places the Audiobookshelf server doesn't have yet. */
    @Query("SELECT COUNT(*) FROM listening_state WHERE accountKey = :accountKey AND dirty = 1 AND itemId NOT GLOB 'folder:*'")
    fun observeUnsent(accountKey: String): Flow<Int>

    @Query("SELECT c.* FROM collection_books c JOIN collections o ON o.id = c.collectionId WHERE o.accountKey = :accountKey AND c.bookId = :bookId")
    suspend fun collectionsOf(accountKey: String, bookId: Long): List<CollectionBookEntity>

    @Query("UPDATE books SET ownGenres = :own, genresBefore = :before WHERE accountKey = :accountKey AND bookId = :bookId")
    suspend fun setGenres(accountKey: String, bookId: Long, own: String?, before: String?)

    /** Series that only existed for recordings, and have none left. */
    @Query("DELETE FROM series WHERE accountKey = :accountKey AND seriesId < 0 AND seriesId NOT IN (SELECT seriesId FROM books WHERE accountKey = :accountKey AND seriesId IS NOT NULL)")
    suspend fun deleteEmptySeries(accountKey: String)

    // Signing out of the books, when the audiobooks stay.
    @Query("DELETE FROM books WHERE accountKey = :accountKey AND hasText = 1") suspend fun dropEbooks(accountKey: String)
    @Query("DELETE FROM reading_state WHERE accountKey = :accountKey") suspend fun dropPages(accountKey: String)
    @Query("DELETE FROM files WHERE accountKey = :accountKey") suspend fun dropFiles(accountKey: String)
    @Query("DELETE FROM book_lookups WHERE accountKey = :accountKey AND bookId > 0") suspend fun dropLookups(accountKey: String)
    @Query("DELETE FROM sync_meta WHERE accountKey = :accountKey") suspend fun dropSyncMeta(accountKey: String)
    @Query("DELETE FROM collection_books WHERE bookId > 0 AND collectionId IN (SELECT id FROM collections WHERE accountKey = :accountKey)") suspend fun dropEbooksFromCollections(accountKey: String)
    @Query("UPDATE books SET ownSeries = :series, ownNumber = :number WHERE accountKey = :accountKey AND bookId = :bookId") suspend fun setOwnSeries(accountKey: String, bookId: Long, series: String?, number: Double?)

    // Signing out of Audiobookshelf.
    @Transaction suspend fun wipeRecordings() { dropRecordings(); dropHeard() }
    @Query("DELETE FROM recordings") suspend fun dropRecordings()
    @Query("DELETE FROM heard") suspend fun dropHeard()
    @Query("DELETE FROM listening_state") suspend fun wipeStates()
    @Query("DELETE FROM tied") suspend fun wipeTies()
    @Query("DELETE FROM audio_meta") suspend fun wipeMeta()
}

@Database(entities = [BookEntity::class, SeriesEntity::class, ReadingStateEntity::class, SyncMetaEntity::class,
    CollectionEntity::class, CollectionBookEntity::class, BookLookupEntity::class, AuthorLookupEntity::class, FileEntity::class,
    RecordingEntity::class, ListeningStateEntity::class, TieEntity::class, HeardEntity::class, AudioMetaEntity::class,
    PagehoundCounter::class, PagehoundJournal::class, PagehoundSnapshot::class, PagehoundEntry::class,
    PagehoundChange::class, LocalPreferences::class],
    version = 13, autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3, spec = SniffDb.TagsArrive::class), AutoMigration(from = 3, to = 4), AutoMigration(from = 4, to = 5), AutoMigration(from = 5, to = 6), AutoMigration(from = 6, to = 7), AutoMigration(from = 7, to = 8), AutoMigration(from = 8, to = 9), AutoMigration(from = 9, to = 10), AutoMigration(from = 10, to = 11), AutoMigration(from = 11, to = 12), AutoMigration(from = 12, to = 13, spec = SniffDb.WaveformsArrive::class)])
abstract class SniffDb : RoomDatabase() {
    /** The next sync asks about every book again, or the tags would take a day. */
    class TagsArrive : AutoMigrationSpec { override fun onPostMigrate(db: SupportSQLiteDatabase) = db.execSQL("UPDATE books SET detailsAt = NULL") }

    /** The next sync reads the whole catalog once. Waveforms that were ready before this version never come as a change.
     * The row stays, with the libraries and the time of the last sync. */
    class WaveformsArrive : AutoMigrationSpec { override fun onPostMigrate(db: SupportSQLiteDatabase) = db.execSQL("UPDATE pagehound_snapshot SET snapshot = ''") }

    abstract fun library(): LibraryDao
    abstract fun audio(): AudioDao
    abstract fun pagehound(): PagehoundDao
}
