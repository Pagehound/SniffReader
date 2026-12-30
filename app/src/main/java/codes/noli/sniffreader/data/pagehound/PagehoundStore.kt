package codes.noli.sniffreader.data.pagehound

import androidx.room.withTransaction
import codes.noli.sniffreader.data.local.SniffDb
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * One durable, account-bound queue. The only mutable part of a sent operation is its error.
 * Keep the payload intact on a timeout or process death so the server can replay its receipt.
 */
class PagehoundStore(private val db: SniffDb, private val client: PagehoundClient) {
    private val dao = db.pagehound()
    private val sending = Mutex()
    internal var onPlaceReceipt: (suspend (PagehoundChange, JsonObject) -> Unit)? = null
    internal suspend fun canReadLegacy(key: String, s: PagehoundSession) = client.canReadLegacy(key, s)

    private suspend fun account(binding: String): PagehoundSession =
        client.current()?.takeIf { it.binding == binding } ?: throw PagehoundError(401)

    private suspend fun requireActive(s: PagehoundSession) {
        if (!s.allows(client.current())) throw PagehoundError(401)
    }

    /** Only a fully committed catalog may seed incremental refresh. Do not re-label an optimistic edit as confirmed. */
    suspend fun catalog(s: PagehoundSession): PagehoundCatalog {
        val previous = db.withTransaction {
            requireActive(s)
            // A delta can omit an unchanged edition after a server downgrade. Recheck
            // progress support on both live editions before replay, including lost receipts.
            if (dao.pending(s.binding).any { it.kind == "progress" && it.error == null }) return@withTransaction null
            // Blank after an upgrade that has to see every edition again.
            dao.snapshot(s.binding)?.takeIf { it.snapshot.isNotBlank() }?.let { old ->
                val libraries = old.librariesFor(s) ?: return@let null
                PagehoundCatalog(old.snapshot, libraries, dao.entries(s.binding).map { it.confirmed })
            }
        }
        return client.catalog(s, previous)
    }

    /** The projection and the catalog are a single commit. Keep the old projection visible to [use]. */
    suspend fun install(
        s: PagehoundSession,
        catalog: PagehoundCatalog,
        use: suspend (List<PagehoundEntry>) -> Unit = {},
    ) = db.withTransaction {
        requireActive(s)
        val grants = catalog.account ?: s
        if (!s.allows(grants)) throw PagehoundError(401)
        val visibility = catalog.libraries.associate { it.text("id") to it.str("visibility") }
        if (visibility.values.count { it == "private" } > (if (s.privateLibrariesV1) 1 else 0)) invalidReply()
        val names = catalog.libraries.associate { it.text("id") to it.str("name") }
        if (names.size != catalog.libraries.size) invalidReply()
        val prior = dao.entries(s.binding).associateBy { it.item }
        val assigned = dao.assigned(s.binding).associate { it.item to it.bookId }
        var counter = dao.counter()?.last ?: PAGEHOUND_IDS
        val entries = linkedMapOf<String, PagehoundEntry>()
        for (row in catalog.items) {
            val item = row.text("id")
            val kind = row.text("kind")
            if (item in entries || kind !in setOf("audio", "epub")) invalidReply()
            val id = assigned[item] ?: run {
                if (counter == Long.MAX_VALUE) invalidReply()
                counter++
                if (kind == "audio") -counter else counter
            }
            val library = row.libraryId(s)
            val name = names[library] ?: invalidReply()
            if (visibility[library] == "private" && row.str("visibility") != "private" ||
                visibility[library] == "shared" && row.str("visibility") == "private") invalidReply()
            val previous = prior[item]?.confirmed
            val data = row.patch {
                put("library", library)
                put("libraryName", if (row.str("visibility") == "private") "Private" else name)
                // Existing verified maps used the original library as part of their disk key.
                put("_mapLibrary", previous?.str("_mapLibrary").orEmpty().ifBlank {
                    previous?.str("library").orEmpty().ifBlank { library }
                })
                put("canDownload", grants.download && ("canDownload" !in row || row.bool("canDownload")))
                put("canManage", grants.manage && ("canManage" !in row || row.bool("canManage")))
                put("canAnalyze", grants.analyze && ("canAnalyze" !in row || row.bool("canAnalyze")))
                put("canEditMetadata", grants.metadata && ("canEditMetadata" !in row || row.bool("canEditMetadata")))
            }
            val entry = PagehoundEntry(s.binding, item, id, data.toString())
            if (entry.kind != kind) invalidReply()
            entries[item] = entry
        }

        if (catalog.collections.any { shelf ->
                shelf.bool("shared") && shelf.strings("items").any { entries[it]?.confirmed?.str("visibility") == "private" }
            }) invalidReply()
        val queue = dao.pending(s.binding)
        val pending = queue.map { op ->
            // An attempted write may already have succeeded. Only its receipt can answer that question.
            if (op.error != null) op else {
                val problem = when {
                    op.kind == "collection" && op.body.str("member").let { it.isNotEmpty() && it !in entries } ->
                        "This edition is no longer available."
                    op.attempted || queue.any(op::dependsOn) -> op.checkEdition(entries)
                    else -> op.checkTarget(entries)
                }
                if (problem == null) op else op.copy(error = problem).also { dao.update(it) }
            }
        }
        val visible = entries.overlay(pending)
        use(visible)
        requireActive(s)
        dao.retire(s.binding)
        dao.putEntries(visible)
        dao.putCounter(PagehoundCounter(last = counter))
        val scope = if (!s.privateLibrariesV1) JsonArray(catalog.libraries) else buildJsonObject {
            put("login", s.login)
            put("libraries", JsonArray(catalog.libraries))
        }
        dao.putSnapshot(PagehoundSnapshot(s.binding, catalog.snapshot, scope.toString(), System.currentTimeMillis()))
    }

    suspend fun clear(binding: String) = db.withTransaction {
        dao.clearPending(binding)
        dao.clearSnapshot(binding)
        dao.clearEntries(binding)
        dao.clearLocal(binding)
    }

    /** Local editions never acquire a hosted operation, even if the other format is hosted. */
    suspend fun local(library: String, item: String, kind: String, fields: JsonObject) = db.withTransaction {
        require(kind in setOf("rating", "follow", "bookmark", "unbookmark"))
        val before = dao.local(library, item)?.json ?: buildJsonObject {}
        val edit = PagehoundChange(id = uuid(), binding = "", item = item, other = null, kind = kind, payload = fields.toString())
        val after = before.applyChange(edit, item, buildJsonObject { put("revision", before.revision(kind) + 1) })
        dao.putLocal(LocalPreferences(library, item, after.toString()))
    }

    private fun uuid() = UUID.randomUUID().toString()

    suspend fun enqueue(
        binding: String,
        item: String,
        kind: String,
        fields: JsonObject,
        base: Long? = null,
    ): String = db.withTransaction {
        if (dao.journal(binding)?.stage == "removing") throw PagehoundError(401)
        val s = account(binding)
        val op = make(s, item, kind, fields, base)
        if (kind == "analysis" && fields.str("action") == "cancel") {
            val jobs = dao.pending(binding).filter { it.kind == "analysis" && item in it.targets }
            val start = jobs.lastOrNull { it.body.str("action") in setOf("start", "again", "retry") }
            if (start != null && !start.attempted && start.error == null) {
                for (job in jobs) if (job.sequence >= start.sequence && !job.attempted) dao.remove(binding, job.id)
                project(binding, start.targets)
                return@withTransaction start.id
            }
        }
        dao.append(op)
        project(binding, op.targets)
        op.id
    }

    private suspend fun make(
        s: PagehoundSession, item: String, kind: String, fields: JsonObject, base: Long?,
    ): PagehoundChange {
        val binding = s.binding
        val id = uuid()
        val resource = kind.resource
        val source = when (kind) {
            "finishPreference" -> {
                if (item != s.userId) throw PagehoundError(403)
                null
            }
            "collection" -> null
            else -> dao.entry(binding, item) ?: throw PagehoundError(404)
        }
        val row = source?.confirmed
        val other = when (resource) {
            "pair" -> fields.text("other")
            "rating", "analysis", "follow" -> source?.json?.str("pair")
            "place" -> if (kind != "resolve") source?.json?.str("pair") else null
            else -> null
        }?.takeUnless { it.isEmpty() }
        val mate = other?.let { dao.entry(binding, it)?.confirmed ?: throw PagehoundError(404) }
        if (other == item) throw PagehoundError(409)
        val revision = base ?: row?.revision(kind) ?: throw PagehoundError(409)
        // A new second half can only complete its own queued first half. Never adopt a hold from
        // the catalog (possibly another device's) after a discarded first half or on a retry.
        val holdId = if (kind == "import" && mate != null && !fields.bool("hold"))
            fields.str("holdId").ifEmpty {
                dao.pending(binding).lastOrNull { it.item == other && it.other == item &&
                    it.kind == "import" && it.body.bool("hold") }?.id.orEmpty()
            } else ""
        // Undoing a pending split touches the same two editions. Only a displaced
        // third edition requires a server projection before we can show the match.
        val replacesPair = kind == "join" && (
            row?.str("pair")?.let { it.isNotBlank() && it != other } == true ||
                mate?.str("pair")?.let { it.isNotBlank() && it != item } == true
            )
        val body = fields.patch {
            if (replacesPair) put("_replacePair", true)
            if (holdId.isNotBlank()) put("holdId", holdId)
            put("id", id)
            put("kind", kind)
            put("item", item)
            put("base", revision)
            put("generation", row?.text("generation") ?: s.generation.toString())
            if (kind.affectsAudience && row != null && (s.privateLibrariesV1 || "audienceRevision" in row)) {
                put("audienceRevision", row.integer("audienceRevision"))
                if (mate != null) put("otherAudienceRevision", mate.integer("audienceRevision"))
            }
            if (mate != null) put("otherGeneration", mate.text("generation"))
            if (mate != null && kind == "import") put("otherPairRevision", mate.revision("pair"))
            if (kind in setOf("rating", "analysis", "follow", "place", "progress", "import") && row != null && "pairRevision" !in fields) {
                put("pairRevision", row.revision("pair"))
            }
            // Revision zero still identifies a second edition. A direct observation on a
            // visible half of a suspended pair must carry no companion precondition.
            if (mate != null && kind in setOf("rating", "place", "progress", "import", "join", "separate") && "otherBase" !in fields) {
                put("otherBase", mate.revision(kind))
            }
            if (kind == "analysis" && "job" !in fields) {
                row?.obj("analysis")?.get("id")?.let { put("job", it) }
            }
            if (kind == "place" && row != null && mate != null) {
                if ("followRevision" !in fields) put("followRevision", row.revision("follow"))
                if ("mapId" !in fields) row["mapId"]?.let { put("mapId", it) }
            }
        }
        val change = PagehoundChange(id = id, binding = binding, item = item, other = other, kind = kind, payload = body.toString())
        if (kind == "progress") {
            if (s.expired || fields.keys != setOf("action", "both")) throw PagehoundError(409)
            val current = change.targets.associateWith { dao.entry(binding, it) ?: throw PagehoundError(404) }
            change.checkTarget(current)?.let { throw PagehoundError(409, it) }
        }
        return change
    }

    private suspend fun project(
        binding: String, targets: List<String>, changes: List<PagehoundChange>? = null,
        promoted: List<PagehoundEntry> = emptyList(),
    ) {
        if (targets.isEmpty()) return
        val pending = changes ?: dao.pending(binding)
        val items = targets.toMutableSet()
        for (op in pending) if (op.kind.resource == "place" && op.targets.any { it in targets }) items.addAll(op.targets)
        val rows = items.mapNotNull { item -> promoted.find { it.item == item } ?: dao.entry(binding, item) }
        dao.putEntries(rows.associateBy { it.item }.overlay(pending))
    }

    /** Drain a bounded batch. Independent work can pass a conflict. No HTTP call holds a Room transaction. */
    suspend fun flush(s: PagehoundSession): Int = sending.withLock {
        requireActive(s)
        var count = 0
        for (candidate in dao.pending(s.binding)) {
            if (candidate.error != null) continue
            val op = db.withTransaction {
                requireActive(s)
                val next = dao.change(s.binding, candidate.id) ?: return@withTransaction null
                if (next.error != null || dao.pending(s.binding).any(next::dependsOn)) return@withTransaction null
                if (!next.attempted || next.kind == "progress" || next.kind == "analysis") {
                    val current = next.targets.mapNotNull { dao.entry(s.binding, it) }.associateBy { it.item }
                    val reason = if (next.attempted) next.checkEdition(current) else next.checkTarget(current)
                    if (reason != null) {
                        reject(next, reason)
                        return@withTransaction null
                    }
                }
                next.copy(attempted = true).also { if (!next.attempted) dao.update(it) }
            } ?: continue
            val receipt = try {
                client.change(s, op.wire).also { it.integer("revision") }
            } catch (e: PagehoundError) {
                if (e.code !in setOf(400, 403, 404, 409, 410, 413, 422)) throw e
                db.withTransaction {
                    requireActive(s)
                    if (dao.change(s.binding, op.id) == op) reject(op, e.message.orEmpty())
                }
                continue
            }
            db.withTransaction {
                requireActive(s)
                if (dao.change(s.binding, op.id) == op) {
                    acknowledge(op, receipt)
                    count++
                }
            }
            // Fetch all affected companions before accepting any subsequent cross-format writes.
            if (op.replacesPair) break
        }
        count
    }

    private suspend fun reject(op: PagehoundChange, reason: String) {
        dao.update(op.copy(error = reason))
        project(op.binding, op.targets)
    }

    private suspend fun acknowledge(op: PagehoundChange, receipt: JsonObject) {
        if (op.kind == "place") onPlaceReceipt?.invoke(op, receipt)
        if (op.kind == "analysis") dao.watchAnalysis(op, receipt)
        if (op.kind == "collection") dao.acknowledgeCollection(op, receipt)
        dao.remove(op.binding, op.id)
        if (op.replacesPair) return
        val pending = dao.pending(op.binding).map { next ->
            val chained = next.after(op, receipt)
            if (chained != next) dao.update(chained)
            chained
        }
        val updated = op.targets.mapNotNull { item ->
            val e = dao.entry(op.binding, item) ?: return@mapNotNull null
            val before = e.confirmed
            val key = if (item == op.item) "generation" else "otherGeneration"
            if (before.str("generation") != op.body.str(key)) return@mapNotNull null
            // The login preview may already have fetched a newer version after the original response
            // was lost. A subsequent empty delta cannot repair a regression here.
            val revision = receipt.long(if (item == op.item) "revision" else "otherRevision")
            val promoted = when {
                op.kind == "import" && item != op.item && before.revision("pair") == op.body.long("otherPairRevision") ->
                    before.patch { put("migrationHeld", op.body.bool("hold")) }
                // Consent can establish a tie without moving the destination. Only promote that
                // fact over the revision the server actually checked.
                op.kind in setOf("place", "progress") && item != op.item && "tied" in receipt && receipt.obj("otherPlace") == null &&
                    receipt.str("otherRevision").isEmpty() && before.revision("place") == op.body.long("otherBase") ->
                    before.patch {
                        put("tied", receipt.bool("tied"))
                        receipt["otherPrevious"]?.let { put("previous", it) }
                    }
                before.revision(op.kind) > revision -> before
                else -> before.applyChange(op, item, receipt)
            }
            val actual = if (op.kind != "import") promoted else promoted.patch {
                if (op.body.bool("hold")) put("migrationHold", receipt.obj("migrationHold") ?: buildJsonObject {
                    put("id", op.id)
                    put("first", op.item)
                }) else put("migrationHold", kotlinx.serialization.json.JsonNull)
            }
            e.copy(data = actual.toString())
        }
        project(op.binding, op.targets, pending, updated)
    }

    /** The operation ID doubles as a new bookmark's key or a paired import's hold ID. Only
     * unattempted children can move with the parent. Keep their own IDs and sequence numbers. */
    private suspend fun rebindChildren(
        pending: List<PagehoundChange>, parent: PagehoundChange, retry: PagehoundChange?,
    ) {
        val mark = parent.kind == "bookmark"
        if (!mark && (parent.kind != "import" || !parent.body.bool("hold"))) return
        val link = if (mark) "bookmark" else "holdId"
        for (child in pending) {
            if (child.attempted || !child.dependsOn(parent)) continue
            val body = child.body
            if (body.str(link) != parent.id) continue
            if (mark) {
                if (child.kind != "unbookmark" || child.item != parent.item) continue
            } else if (child.kind != "import" || child.item != parent.other || child.other != parent.item) continue
            if (retry != null) {
                // The receipt will advance this exact base again. Never rebase the second
                // import's own place, which has not been reviewed yet.
                val rebound = body.patch {
                    put(link, retry.id)
                    put(if (mark) "base" else "otherBase", retry.body.integer("base"))
                }
                dao.update(child.copy(payload = rebound.toString()))
            } else if (mark) {
                // Rejecting the new bookmark also satisfies its queued removal.
                dao.remove(child.binding, child.id)
            } else {
                dao.update(child.copy(payload = JsonObject(body - link).toString(),
                    error = "The first place was discarded. Review this place separately."))
            }
        }
    }

    /** Reissue only after explicit review. A changed generation or replacement job is never a safe target. */
    suspend fun resolve(binding: String, id: String, useDevice: Boolean) = db.withTransaction {
        val s = account(binding)
        val held = dao.change(binding, id)?.takeIf { it.error != null } ?: throw PagehoundError(409)
        val pending = dao.pending(binding)
        val group = when (held.kind) {
            "place" -> pending.filter { it.item == held.item && it.kind == "place" && it.sequence >= held.sequence }
            else -> listOf(held)
        }
        if (useDevice) {
            val chosen = group.last()
            // A progress action is bound to the places the reader confirmed. Discarding
            // and choosing again is the only way to change its target or revisions.
            if (chosen.kind == "progress") throw PagehoundError(409)
            val entries = chosen.targets.mapNotNull { dao.entry(binding, it) }.associateBy { it.item }
            if (chosen.kind in setOf("rating", "place")) {
                if (!chosen.sameDestination(entries[chosen.item], entries[chosen.other])) throw PagehoundError(409)
            } else chosen.checkTarget(entries)?.let { throw PagehoundError(409, it) }
            val base = when (chosen.kind) {
                "collection" -> dao.local(binding, "collections")?.json?.objects("collections")
                    ?.find { it.str("id") == chosen.item && !it.bool("shared") }?.integer("revision") ?: 0L
                "finishPreference" -> s.finishRevision
                else -> null
            }
            val fields = JsonObject(chosen.wire.filterKeys { it !in setOf(
                "id", "base", "otherBase", "otherGeneration", "pairRevision", "mapId", "followRevision", "consent",
            ) })
            val reviewed = if (chosen.kind == "import" && fields.str("action") != "release") {
                fields.patch { put("action", "replace"); put("confirmed", true) }
            } else if (chosen.kind == "place" && fields.str("action") == "restore") {
                // The old snapshot may no longer exist. The user reviewed only this one
                // destination. Do not reissue the paired restore or consent to a new map.
                JsonObject(fields - "previousRevision").patch { put("action", "rewind"); put("mapId", "") }
            } else fields
            val replacement = make(s, chosen.item, chosen.kind, reviewed, base)
            dao.update(replacement.copy(sequence = chosen.sequence))
            rebindChildren(pending, chosen, replacement)
            for (member in group.dropLast(1)) dao.remove(binding, member.id)
        } else if (held.kind == "import" && held.body.str("action") != "release" && held.body.str("holdId").isNotBlank() &&
            dao.entry(binding, held.item)?.confirmed?.let { row ->
                row.bool("migrationHeld") && row.obj("migrationHold")?.str("id").orEmpty().let {
                    it.isEmpty() || it == held.body.str("holdId")
                }
            } == true) {
            // The first format was imported. Accepting the server's second place must explicitly
            // release the pair hold without recording a new place or triggering automatic follows.
            val release = make(s, held.item, "import", buildJsonObject {
                put("action", "release")
                put("holdId", held.body.str("holdId"))
            }, null)
            if (release.other == null || release.other != held.other) throw PagehoundError(409)
            dao.update(release.copy(sequence = held.sequence))
        } else {
            for (member in group) dao.remove(binding, member.id)
            rebindChildren(pending, held, null)
        }
        if (held.kind == "progress" || held.kind == "place") {
            // No receipt will verify a later mark made against the discarded position,
            // or a new position reached from a rejected reset. Keep it for review.
            for (op in pending) if (op.error == null && !op.attempted &&
                (op.kind == "progress" || held.kind == "progress" && op.kind == "place") &&
                group.any(op::dependsOn) && op !in group)
                dao.update(op.copy(error = "The starting place changed. Review this change too."))
        }
        if (held.kind == "place") {
            // Reviewing the page does not review a later listen that began at its preview (or vice
            // versa). A discarded or replaced parent will never have an authoritative receipt.
            val removed = group.mapTo(mutableSetOf()) { it.id }
            for (op in pending) {
                if (op.kind == "place" && op.id !in removed && op.error == null && op.body.str("_parent") in removed)
                    dao.update(op.copy(error = "The starting place changed. Review this position too."))
            }
        }
        project(binding, group.flatMap { it.targets })
    }
}
