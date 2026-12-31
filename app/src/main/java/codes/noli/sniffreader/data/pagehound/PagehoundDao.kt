package codes.noli.sniffreader.data.pagehound

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A namespace independent of imported Calibre keys, folder indexes and legacy recording book ids. */
const val PAGEHOUND_IDS = 1L shl 50

/** Retire ids across explicit sign-out. Neither an old worker nor a disk cache key can be reused. */
@Entity(tableName = "pagehound_counter")
data class PagehoundCounter(@PrimaryKey val slot: Int = 1, val last: Long = PAGEHOUND_IDS)

@Entity(tableName = "pagehound_journal")
data class PagehoundJournal(@PrimaryKey val binding: String, val stage: String, val data: String)

@Entity(tableName = "pagehound_snapshot")
data class PagehoundSnapshot(@PrimaryKey val binding: String, val snapshot: String, val libraries: String, val checkedAt: Long)

/** Keep confirmed state separate. A catalog fetch must never overwrite optimistic edits or their bases. */
@Entity(tableName = "pagehound_entries", primaryKeys = ["binding", "item"], indices = [Index("bookId", unique = true)])
data class PagehoundEntry(
    val binding: String,
    val item: String,
    val bookId: Long,
    val data: String,
    val pendingData: String? = null,
    val active: Boolean = true,
) {
    val json: JsonObject get() = jsonObject(pendingData ?: data)
    val confirmed: JsonObject get() = jsonObject(data)
    val kind: String get() = if (bookId < 0) "audio" else "epub"
    val audioId: String get() = "ph:$bookId"
}

@Entity(tableName = "pagehound_changes", indices = [Index("id", unique = true), Index("binding", "sequence")])
data class PagehoundChange(
    @PrimaryKey(autoGenerate = true) val sequence: Long = 0,
    val id: String,
    val binding: String,
    val item: String,
    val other: String?,
    val kind: String,
    val payload: String,
    val attempted: Boolean = false,
    val error: String? = null,
) {
    val body: JsonObject get() = jsonObject(payload)
}

/** Folder-only state never has an operation id or a hosted binding. */
@Entity(tableName = "edition_preferences", primaryKeys = ["library", "item"])
data class LocalPreferences(val library: String, val item: String, val data: String) {
    val json: JsonObject get() = jsonObject(data)
}

@Dao
interface PagehoundDao {
    @Query("SELECT * FROM pagehound_counter WHERE slot = 1")
    suspend fun counter(): PagehoundCounter?
    @Upsert suspend fun putCounter(row: PagehoundCounter)

    @Query("SELECT * FROM pagehound_journal WHERE binding = :binding")
    suspend fun journal(binding: String): PagehoundJournal?
    @Query("SELECT * FROM pagehound_journal")
    suspend fun journals(): List<PagehoundJournal>
    @Upsert suspend fun putJournal(j: PagehoundJournal)
    @Query("DELETE FROM pagehound_journal WHERE binding = :binding")
    suspend fun removeJournal(binding: String)

    @Query("SELECT * FROM pagehound_snapshot WHERE binding = :binding")
    suspend fun snapshot(binding: String): PagehoundSnapshot?
    @Upsert suspend fun putSnapshot(row: PagehoundSnapshot)
    @Query("DELETE FROM pagehound_snapshot WHERE binding = :binding")
    suspend fun clearSnapshot(binding: String)

    @Query("SELECT * FROM pagehound_entries WHERE binding = :binding AND active = 1")
    suspend fun entries(binding: String): List<PagehoundEntry>
    @Query("SELECT * FROM pagehound_entries WHERE binding = :binding AND active = 1")
    fun observeEntries(binding: String): Flow<List<PagehoundEntry>>
    @Query("""SELECT * FROM pagehound_entries WHERE binding = :binding AND active = 1
        AND bookId > 0 AND (instr(data, 'ebook-copy-v1') > 0 OR instr(data, '"copies":["') > 0)""")
    fun observeCopyAliases(binding: String): Flow<List<PagehoundEntry>>
    @Query("SELECT * FROM pagehound_entries WHERE binding = :binding AND item = :item AND active = 1")
    suspend fun entry(binding: String, item: String): PagehoundEntry?
    @Query("SELECT * FROM pagehound_entries WHERE binding = :binding AND bookId = :bookId AND active = 1")
    suspend fun byBook(binding: String, bookId: Long): PagehoundEntry?
    @Query("SELECT item, bookId FROM pagehound_entries WHERE binding = :binding")
    suspend fun assigned(binding: String): List<AssignedId>
    @Upsert suspend fun putEntries(rows: List<PagehoundEntry>)
    @Query("UPDATE pagehound_entries SET active = 0, data = '{}', pendingData = NULL WHERE binding = :binding")
    suspend fun retire(binding: String)
    @Query("DELETE FROM pagehound_entries WHERE binding = :binding")
    suspend fun clearEntries(binding: String)

    @Query("SELECT * FROM pagehound_changes WHERE binding = :binding ORDER BY sequence")
    suspend fun pending(binding: String): List<PagehoundChange>
    @Query("SELECT * FROM pagehound_changes WHERE binding = :binding ORDER BY sequence")
    fun observePending(binding: String): Flow<List<PagehoundChange>>
    @Query("SELECT * FROM pagehound_changes WHERE binding = :binding AND id = :id")
    suspend fun change(binding: String, id: String): PagehoundChange?
    @Insert suspend fun append(row: PagehoundChange): Long
    @androidx.room.Update suspend fun update(row: PagehoundChange)
    @Query("DELETE FROM pagehound_changes WHERE binding = :binding AND id = :id")
    suspend fun remove(binding: String, id: String)
    @Query("DELETE FROM pagehound_changes WHERE binding = :binding")
    suspend fun clearPending(binding: String)

    @Query("SELECT * FROM edition_preferences WHERE library = :library AND item = :item")
    suspend fun local(library: String, item: String): LocalPreferences?
    @Query("SELECT * FROM edition_preferences WHERE library = :library")
    fun observeLocal(library: String): Flow<List<LocalPreferences>>
    @Upsert suspend fun putLocal(row: LocalPreferences)
    @Query("DELETE FROM edition_preferences WHERE library = :library AND item = :item")
    suspend fun removeLocal(library: String, item: String)
    @Query("DELETE FROM edition_preferences WHERE library = :library")
    suspend fun clearLocal(library: String)
}

data class AssignedId(val item: String, val bookId: Long)

/** Only an accepted request on this device may subscribe to a shared server job. */
internal suspend fun PagehoundDao.watchAnalysis(op: PagehoundChange, receipt: JsonObject) {
    val source = entry(op.binding, op.item) ?: return
    val text = if (source.kind == "epub") source else entry(op.binding, op.other ?: return) ?: return
    val job = receipt.str("job").takeIf { it.isNotEmpty() } ?: return
    val key = "watch:" + text.item
    if (op.body.str("action") == "cancel") {
        if (local(op.binding, key)?.json?.str("job") == job) removeLocal(op.binding, key)
        return
    }
    if (op.body.str("action") !in setOf("start", "again", "approve", "resume", "retry")) return
    putLocal(LocalPreferences(op.binding, key, buildJsonObject {
        put("audio", text.confirmed.str("pair"))
        put("pairRevision", text.confirmed.long("pairRevision"))
        put("job", job)
    }.toString()))
}
