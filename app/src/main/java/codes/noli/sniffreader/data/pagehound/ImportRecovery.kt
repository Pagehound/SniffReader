package codes.noli.sniffreader.data.pagehound

import androidx.room.withTransaction
import codes.noli.sniffreader.data.local.SniffDb
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The server can outlive the phone that submitted the first place. Only offer an explicit
 * release when no local second half remains. A refresh invalidates the choice on either edit. */
internal data class InterruptedImport(val id: String, val first: PagehoundEntry, val second: PagehoundEntry)

internal fun interruptedImports(entries: List<PagehoundEntry>, pending: List<PagehoundChange>): List<InterruptedImport> {
    val byItem = entries.associateBy { it.item }
    val busy = pending.filter { it.kind == "import" }.flatMap { it.targets }.toSet()
    return entries.mapNotNull { row ->
        val data = row.confirmed
        val hold = data.obj("migrationHold") ?: return@mapNotNull null
        val id = hold.str("id")
        if (!data.bool("migrationHeld") || id.isBlank() || hold.str("first") != row.item) return@mapNotNull null
        val mate = byItem[data.str("pair")] ?: return@mapNotNull null
        if (row.binding != mate.binding || row.item in busy || mate.item in busy ||
            mate.confirmed.str("pair") != row.item || mate.confirmed.obj("migrationHold") != hold) return@mapNotNull null
        InterruptedImport(id, row, mate)
    }
}

internal suspend fun PagehoundStore.endImport(db: SniffDb, binding: String, shown: InterruptedImport) = db.withTransaction {
    val dao = db.pagehound()
    if (shown !in interruptedImports(dao.entries(binding), dao.pending(binding))) throw PagehoundError(409)
    enqueue(binding, shown.second.item, "import", buildJsonObject {
        put("action", "release")
        put("holdId", shown.id)
    })
}
