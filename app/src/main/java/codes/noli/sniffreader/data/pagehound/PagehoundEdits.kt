package codes.noli.sniffreader.data.pagehound

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Public wire names, grouped by the revision each consumes. */
internal val String.resource: String
    get() = when (this) {
        "bookmark", "unbookmark" -> "bookmarks"
        "place", "progress", "import", "resolve" -> "place"
        "join", "separate" -> "pair"
        else -> this
    }

internal fun JsonObject.revision(kind: String): Long = when (val key = kind.resource) {
    "analysis", "place" -> obj(key)?.long("revision") ?: 0L
    else -> long("${key}Revision")
}

internal fun JsonObject.patch(write: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
    buildJsonObject { for ((k, v) in this@patch) put(k, v); write() }

/** A later operation must keep the original before-image unless we can prove which of our writes superseded it. */
internal fun PagehoundChange.dependsOn(earlier: PagehoundChange): Boolean {
    if (sequence <= earlier.sequence) return false
    if (kind == "collection" || earlier.kind == "collection") return kind == earlier.kind && item == earlier.item
    if (item != earlier.item && other != earlier.item && item != earlier.other &&
        (other == null || other != earlier.other)) return false
    val a = kind.resource
    val b = earlier.kind.resource
    if (a == b) return true
    val paired = setOf("pair", "place", "analysis", "rating", "follow")
    return (a == "pair" && b in paired) || (b == "pair" && a in paired) ||
        (a == "place" && b == "follow")
}

internal val PagehoundChange.targets: List<String>
    get() = when (kind) {
        "finishPreference", "collection" -> emptyList()
        else -> listOfNotNull(item, other)
    }

internal val String.affectsAudience get() = this in setOf("metadata", "analysis", "join", "separate")

/** A reviewed finish, reset, rating or follow may move both endpoints. Never retarget it. */
internal fun PagehoundChange.sameDestination(current: PagehoundEntry?, mate: PagehoundEntry?): Boolean {
    val edition = current?.confirmed ?: return false
    if (edition.str("generation") != body.str("generation") || current.json.str("pair") != edition.str("pair")) return false
    val pair = edition.str("pair")
    if (pair.isBlank()) return other == null || kind == "rating"
    return other == pair && mate?.item == pair && mate.confirmed.str("pair") == item && mate.json.str("pair") == item &&
        mate.confirmed.str("generation") == body.str("otherGeneration") &&
        edition["pairRevision"] == body["pairRevision"]
}

internal val PagehoundChange.replacesPair get() = kind == "join" && body.bool("_replacePair")

/** A withdrawn edition must not send private anchors again, even to recover an uncertain receipt. */
internal fun PagehoundChange.checkEdition(entries: Map<String, PagehoundEntry>): String? {
    if (targets.isEmpty()) return null
    if (targets.any { it !in entries }) return "An edition is no longer available."
    val json = entries.getValue(item).confirmed
    if (kind == "progress") {
        if (targets.any { !entries.getValue(it).confirmed.supportsProgress() })
            return "This version of Pagehound can’t change progress by edition."
        val mate = entries[other]?.confirmed
        if (other.orEmpty() != json.str("pair") || json.revision("pair") != body.long("pairRevision") ||
            mate != null && (mate.str("pair") != item || mate.str("kind") == json.str("kind")))
            return "The paired edition has changed."
        if (body.str("action") !in setOf("finish", "unfinished", "reset") ||
            body["both"] !in setOf(JsonPrimitive(true), JsonPrimitive(false)) ||
            body.bool("both") && other == null) return "Check the selected editions."
    }
    if (kind.affectsAudience && (json["audienceRevision"] != body["audienceRevision"] ||
        other != null && entries.getValue(other).confirmed["audienceRevision"] != body["otherAudienceRevision"])) {
        return "The library changed. Review this edition before editing again."
    }
    if (kind == "analysis" && other != null) {
        val companion = entries.getValue(other).confirmed
        val manage = json.bool("canAnalyze") && companion.bool("canAnalyze")
        if (body.str("action") == "cancel") {
            // The job may have stopped before a lost receipt is replayed.
            if (!attempted && !(json.obj("analysis")?.cancelPermission() ?: manage))
                return "You can no longer cancel this analysis."
        } else if (!manage && (json.str("visibility") == "private" || companion.str("visibility") == "private"))
            return "Analysis is no longer allowed."
    }
    if (kind == "metadata" && !json.bool("canEditMetadata")) return "Editing is no longer allowed."
    if (json.str("generation") != body.str("generation")) return "This edition has changed."
    if (other != null && entries.getValue(other).confirmed.str("generation") != body.str("otherGeneration")) {
        return "The paired edition has changed."
    }
    return null
}

/** Underscored fields are device bookkeeping. Pagehound receives only the original direct observation. */
internal val PagehoundChange.wire: JsonObject
    get() = when (kind) {
        "place" -> JsonObject(body - "_follow" - "_parent" - "_otherRestore")
        "join" -> JsonObject(body - "_replacePair")
        else -> body
    }

private fun PagehoundChange.samePlaces(entries: Map<String, PagehoundEntry>): Boolean {
    val left = entries[item]?.confirmed ?: return false
    val right = entries[other]?.confirmed ?: return false
    val expected = body
    return left.str("pair") == other && right.str("pair") == item &&
        left.str("generation") == expected.str("generation") && right.str("generation") == expected.str("otherGeneration") &&
        left.revision("place") == expected.long("base") && right.revision("place") == expected.long("otherBase") &&
        left.revision("pair") == expected.long("pairRevision") &&
        left.revision("follow") == expected.long("followRevision") && right.revision("follow") == expected.long("followRevision") &&
        left.str("mapId") == expected.str("mapId") && right.str("mapId") == expected.str("mapId")
}

internal fun PagehoundChange.checkTarget(entries: Map<String, PagehoundEntry>): String? {
    if (targets.isEmpty()) return null
    checkEdition(entries)?.let { return it }
    val json = entries.getValue(item).confirmed
    if (kind == "progress") {
        if (targets.any { entries.getValue(it).confirmed.let { row ->
                row.bool("migrationHeld") || row.objects("held").isNotEmpty()
            } }) return "Review the saved places first."
        val mate = entries[other]?.confirmed
        if (json.revision("place") != body.long("base") ||
            mate != null && mate.revision("place") != body.long("otherBase"))
            return "One of these places has changed."
    }
    if (kind == "place" && (body.str("action") == "restore" || "_follow" in body || "_parent" in body || body.bool("consent")) && !samePlaces(entries))
        return "One of these places has changed."
    if (kind in setOf("place", "import", "rating", "analysis", "follow") && other != null &&
        "pairRevision" in body && body.long("pairRevision") != json.long("pairRevision")) {
        return "The paired edition has changed."
    }
    if (kind == "analysis") {
        val job = json.obj("analysis")
        if (body.str("job") != job?.str("id").orEmpty()) return "The analysis job has changed."
        if (body.str("action") == "cancel") {
            // A legacy start receipt can supply only the new job ID and revision. The
            // manager fallback above still applies, and the server checks the state.
            if (job == null || job.str("id").isBlank() || job.long("revision") != body.long("base") ||
                ("state" in job || "canCancel" in job) && job.str("state") !in cancellableStates)
                return "The analysis job has changed."
        }
    }
    if (kind in setOf("rating", "analysis", "place", "import", "follow") && other.orEmpty() != json.str("pair")) {
        return "The paired edition has changed."
    }
    if (replacesPair && (json.revision("pair") != body.long("base") ||
        entries[other]?.confirmed?.revision("pair") != body.long("otherBase"))) return "The paired edition has changed."
    if (kind == "separate" && other != json.str("pair")) return "The paired edition has changed."
    return null
}

/**
 * Only advance a dependent base when the acknowledged write consumed the very same base.
 * Side A and B can swap on a read → listen → read sequence. Never infer a change on the other
 * side from the local follow setting. The receipt must explicitly say it moved.
 */
internal fun PagehoundChange.after(previous: PagehoundChange, receipt: JsonObject): PagehoundChange {
    if (attempted || error != null || !dependsOn(previous)) return this
    val before = previous.body
    val next = body
    if (kind == "place" && next.str("_parent") == previous.id) {
        // A direct move made from a provisional destination must not silently consume a different
        // server result. Keep that observation for review, even when the parent itself succeeded.
        val preview = before.obj("_follow")
        val actual = receipt.obj("otherPlace")
        if (preview != null && ("tied" in receipt && !receipt.bool("tied") || !preview.matches(actual)))
            return copy(error = "The places no longer match.")
    }
    val revised = next.patch {
        fun advance(target: String?, key: String) {
            if (target == null || key !in next) return
            val first = target == previous.item
            if (!first && previous.other != target) return
            val prior = when {
                first || previous.kind in setOf("follow", "analysis") -> "base"
                else -> "otherBase"
            }
            val result = if (first) "revision" else "otherRevision"
            if (receipt[result] == null || receipt[result] == JsonNull || prior !in before || next.long(key) != before.long(prior)) return
            put(key, receipt.integer(result))
            if (kind == "analysis" && previous.kind == "analysis" && next.str("job") == before.str("job")) {
                receipt["job"]?.let { put("job", it) }
            }
        }
        when {
            previous.kind.resource == kind.resource -> {
                advance(item, "base")
                advance(other, "otherBase")
            }
            previous.kind.resource == "pair" -> advance(item, "pairRevision")
            previous.kind == "follow" -> advance(item, "followRevision")
        }
    }
    return if (revised == next) this else copy(payload = revised.toString())
}

private fun JsonObject.matches(actual: JsonObject?): Boolean {
    if (actual == null) return bool("unchanged")
    if (actual.bool("finished")) return false
    val target = obj("place") ?: return false
    if ("seconds" in target) return "seconds" in actual && target.num("seconds") == actual.num("seconds")
    val wanted = target.obj("anchor") ?: return false
    val anchor = actual.obj("anchor") ?: return false
    return "word" in wanted && listOf("word", "version", "generation").all { wanted[it] == anchor[it] }
}

private fun JsonObject.withRevision(resource: String, revision: Long?): JsonObject =
    if (revision == null) this else patch { put("${resource}Revision", revision) }

/**
 * Preview a direct action over its last confirmed version. Passing a receipt promotes that action to
 * acknowledged state until a fresh catalog arrives. A cached follow is usable only as a pending projection.
 */
internal fun JsonObject.applyChange(
    operation: PagehoundChange,
    target: String,
    receipt: JsonObject? = null,
    preview: JsonObject? = null,
): JsonObject {
    // A replacement can affect four editions. Only a complete server projection can install it.
    if (operation.replacesPair) return this
    val body = operation.body
    val first = target == operation.item
    val revision = receipt?.let { it[if (first) "revision" else "otherRevision"] as? JsonPrimitive }
        ?.content?.toLongOrNull()
    val resource = operation.kind.resource
    val result = when (operation.kind) {
        "rating" -> patch { put("rating", body.long("stars")) }
        "follow" -> patch { put("follow", body.str("mode")) }
        "metadata" -> patch {
            for (k in listOf("title", "author", "description", "genres", "series", "number")) body[k]?.let { put(k, it) }
        }
        "bookmark", "unbookmark" -> patch {
            val marks = objects("bookmarks")
            val next = if (operation.kind == "unbookmark") {
                marks.filter { it.str("id") != body.str("bookmark") }
            } else {
                val bookmark = buildJsonObject {
                    put("id", operation.id)
                    for (k in listOf("seconds", "spine", "paragraph", "anchor", "label")) body[k]?.let { put(k, it) }
                    if (revision != null) put("revision", revision)
                    if (receipt == null) put("pending", true)
                }
                listOf(bookmark) + marks.filter { it.str("id") != operation.id }
            }
            put("bookmarks", JsonArray(next))
        }
        "join", "separate" -> patch {
            if (operation.kind == "separate") put("pair", JsonNull)
            else put("pair", if (first) operation.other else operation.item)
            put("analysis", JsonNull)
            put("mapId", JsonNull)
            put("tied", false)
        }
        "analysis" -> return patch {
            if (receipt == null) put("analysisPending", body.str("action"))
            else {
                val job = obj("analysis") ?: buildJsonObject {}
                put("analysis", receipt.obj("analysis") ?: job.patch {
                    receipt["job"]?.let { put("id", it) }
                    revision?.let { put("revision", it) }
                })
            }
        }
        "progress" -> return patch {
            val reset = body.str("action") == "reset"
            if (receipt != null && "tied" in receipt) put("tied", receipt.bool("tied"))
            else if (reset) put("tied", false)
            if (!first && !body.bool("both")) return@patch
            val place = obj("place") ?: invalidReply()
            val confirmed = receipt?.obj(if (first) "place" else "otherPlace")
            receipt?.get(if (first) "previous" else "otherPrevious")?.let { put("previous", it) }
            val changed = when {
                confirmed != null -> confirmed
                reset -> buildJsonObject {
                    if (str("kind") == "audio") put("seconds", 0.0)
                    else { put("spine", 0); put("paragraph", 0) }
                    put("anchor", buildJsonObject { put("generation", this@applyChange.str("generation")); put("reset", true) })
                    put("revision", place.long("revision"))
                    put("finished", false)
                }
                else -> place.patch {
                    val finish = body.str("action") == "finish"
                    put("finished", finish)
                    put("manual", finish)
                }
            }
            put("place", changed.patch {
                if (receipt == null) { put("pending", true); put("_progress", true) }
                revision?.let { put("revision", it) }
            })
        }
        "place", "import", "resolve" -> return patch {
            if (operation.kind == "import") {
                if (receipt != null) put("migrationHeld", body.bool("hold"))
                if (body.str("action") == "release") return@patch
            }
            if (operation.kind == "resolve" && receipt != null) {
                put("held", JsonArray(objects("held").filterNot { it.str("id") == body.str("held") }))
            }
            val place = obj("place") ?: buildJsonObject {}
            val previousKey = if (first) "previous" else "otherPrevious"
            receipt?.get(previousKey)?.let { put("previous", it) }
            if (receipt == null && body.str("action") == "restore") {
                val restored = if (first) JsonObject(body.filterKeys {
                    it in setOf("seconds", "spine", "paragraph", "anchor", "finished")
                }) else body.obj("_otherRestore")
                put("tied", false)
                if (restored != null) {
                    put("previous", JsonNull)
                    put("place", restored.patch {
                        put("revision", place.long("revision"))
                        put("restoring", true)
                        put("pending", true)
                    })
                }
                return@patch
            }
            val confirmed = receipt?.obj(if (first) "place" else "otherPlace")
            val tied = when {
                receipt == null -> preview != null
                "tied" in receipt -> receipt.bool("tied")
                else -> operation.kind == "place" && body.str("action") in setOf("read", "listen", "rewind", "bookmark") &&
                    !body.bool("finished") && receipt.obj("otherPlace")?.bool("finished") == false
            }
            put("tied", tied)
            if (!first && preview != null && receipt == null) {
                put("place", checkNotNull(preview.obj("place")).patch {
                    put("revision", place.long("revision"))
                    put("pending", true)
                    put("derived", true)
                    put("parent", operation.id)
                })
            } else if (!first && receipt != null && confirmed == null && revision != null) {
                put("place", place.patch { put("revision", revision); put("updated", 0) })
            } else if (first || confirmed != null) {
                put("place", confirmed ?: JsonObject(place - "manual" - "_progress").patch {
                    // A revision-only receipt says nothing about the new server timestamp.
                    if (receipt != null) put("updated", 0)
                    if (operation.kind == "place" && receipt == null) {
                        if (place.bool("restoring")) put("restoring", false)
                        put("derived", false)
                        put("parent", operation.id)
                    }
                    if (operation.kind != "resolve") {
                        for (k in listOf("seconds", "spine", "paragraph", "anchor", "finished")) body[k]?.let { put(k, it) }
                    }
                    if (receipt == null) put("pending", true)
                    revision?.let { put("revision", it) }
                })
            }
        }
        else -> return this
    }
    return result.withRevision(resource, revision)
}

/** Check both sides against the same snapshot before showing any derived destination. */
internal fun Map<String, PagehoundEntry>.overlay(
    pending: List<PagehoundChange>, previews: Boolean = true,
): List<PagehoundEntry> {
    val changes = pending.flatMap { op -> op.targets.map { it to op } }.groupBy({ it.first }, { it.second })
    return values.map { entry ->
        val edits = changes[entry.item].orEmpty()
        if (edits.isEmpty()) return@map entry.copy(pendingData = null)
        val original = entry.confirmed
        val canFollow = previews && edits.none { op ->
            when (op.kind.resource) {
                "follow", "pair" -> true
                "place" -> op.error != null || op.kind != "progress" && (op.kind != "place" || !op.samePlaces(this) ||
                    op.targets.any { item ->
                        val json = getValue(item).confirmed
                        val fields = op.body
                        val follow = fields.obj("_follow")
                        val allowed = json.str("follow") == "together" || fields.bool("consent") && json.str("follow") == "ask"
                        !json.bool("canDownload") || json.bool("migrationHeld") || json.objects("held").isNotEmpty() ||
                            follow != null && (!allowed || follow.bool("requiresTie") && !json.bool("tied"))
                    })
                else -> false
            }
        }
        var visible = original
        for (change in edits) {
            if (change.error != null && change.kind != "place") continue
            // An attempted write may have an outstanding receipt. Never project a stale
            // reset over a newer remote place while awaiting the idempotent replay.
            if (change.kind == "progress" && change.checkTarget(this) != null) continue
            // Preserve a stale restoration as a review candidate only. Never move its
            // companion over a newer revision when installing a fresh catalog.
            if (change.body.str("action") == "restore" && (change.error != null || !change.samePlaces(this))) continue
            val key = if (change.item == entry.item) "generation" else "otherGeneration"
            if (change.body.str(key) != original.str("generation")) continue
            val preview = if (canFollow) change.body.obj("_follow") else null
            visible = visible.applyChange(change, entry.item, preview = preview)
        }
        entry.copy(pendingData = if (visible == original) null else visible.toString())
    }
}
