package codes.noli.sniffreader.data.pagehound

import androidx.room.withTransaction
import codes.noli.sniffreader.data.local.SniffDb
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class UploadFile(val name: String, val size: Long, val open: () -> InputStream)
internal data class Draft(val id: String, val files: List<String>, val details: JsonObject)
internal class AlreadyPrivate : java.io.IOException()
internal data class Decision(val path: String, val body: JsonObject, val label: String, val legacy: Boolean = false)

private const val CHUNK = 8 * 1024 * 1024
private const val PENDING = "publishing"
private const val CONFIRM = "/v1/sharing/confirm"
private fun String.segment(): String = takeIf { matches(Regex("[a-zA-Z0-9_-]+")) } ?: invalidReply()

private fun JsonObject.metadata() = buildJsonObject {
    put("title", this@metadata.str("title"))
    put("author", this@metadata.str("author"))
    put("restoring", this@metadata.bool("restoring"))
}

internal fun uploadDecision(draft: Draft, destination: Destination, action: String, label: String): Decision {
    val review = draft.details
    val match = review.obj("match")
    if (review.text("library") != destination.id || review.obj("existing") != null ||
        review.text("title").isBlank()) invalidReply()
    val allowed = when (action) {
        "keep_private" -> destination.isPrivate
        "publish" -> !destination.isPrivate && match == null
        "share", "open_shared" -> destination.isPrivate && match != null &&
            match.text("library") != destination.id && match.bool("duplicate") == (action == "open_shared")
        else -> false
    }
    if (!allowed) invalidReply()
    return Decision("/v1/uploads/${draft.id.segment()}/publish", review.metadata().patch {
        put("library", destination.id)
        put("decisionId", review.text("decisionId"))
        put("operationId", UUID.randomUUID().toString())
        put("action", action)
    }, label)
}

internal fun sharingDecision(review: JsonObject, label: String): Decision {
    if (!review.bool("canConfirm") || review.array("editions").none { it.str("status") == "ready" }) invalidReply()
    return Decision(CONFIRM, buildJsonObject {
        for (key in listOf("decisionId", "action", "library")) put(key, review.text(key))
        put("operationId", UUID.randomUUID().toString())
    }, label)
}

/** A draft is temporary. A confirmed decision survives process death, but only its original login may retry it. */
internal class Publishing(private val db: SniffDb, private val client: PagehoundClient) {
    private val dao = db.pagehound()
    private val sending = Mutex()

    private suspend fun active(s: PagehoundSession): PagehoundSession {
        val current = client.current()?.takeIf(s::allows) ?: throw PagehoundError(401)
        if (dao.journal(s.binding) != null) throw PagehoundError(401)
        return current
    }

    private suspend fun requireDestination(s: PagehoundSession, destination: Destination) {
        if (destination !in active(s).uploadOptions?.destinations.orEmpty() ||
            destination.isPrivate && !s.privateLibrariesV1) throw PagehoundError(403)
    }

    suspend fun stage(s: PagehoundSession, destination: Destination, files: List<UploadFile>,
                      progress: suspend (Int) -> Unit): Draft = withContext(Dispatchers.IO) {
        requireDestination(s, destination)
        if (files.size !in 1..512 || files.distinctBy { it.name.lowercase() }.size != files.size ||
            files.any { it.size !in 1..(8L shl 30) } || files.sumOf { it.size } > (8L shl 30)) throw PagehoundError(413)
        for (file in files) {
            val ext = file.name.substringAfterLast('.').lowercase()
            if (ext !in setOf("epub", "mp3", "m4b", "m4a") || files.size > 1 && ext != "mp3") throw PagehoundError(422)
            if (ext == "epub" && file.size > (128L shl 20)) throw PagehoundError(413)
        }
        val total = files.sumOf { it.size }
        val manifest = buildJsonObject {
            put("library", destination.id)
            if (s.privateLibrariesV1) put("review", true)
            put("files", JsonArray(files.map { buildJsonObject { put("name", it.name); put("size", it.size) } }))
        }
        val id = client.request(s, "/v1/uploads", manifest).text("id").segment()
        val path = "/v1/uploads/$id"
        try {
            val buffer = ByteArray(minOf(total, CHUNK.toLong()).toInt())
            var offset = 0L
            for (file in files) DataInputStream(file.open()).use { input ->
                var left = file.size
                while (left > 0) {
                    val count = minOf(CHUNK.toLong(), left).toInt()
                    input.readFully(buffer, 0, count)
                    if (left == count.toLong() && input.read() != -1) throw IOException("File changed")
                    active(s)
                    client.send(s, "$path/chunk/$offset", buffer, count)
                    offset += count
                    left -= count
                    progress((offset * 100 / total).toInt())
                }
            }
            val checked = client.send(s, "$path/check") ?: invalidReply()
            val names = checked.strings("files")
            if (names.size != files.size || s.privateLibrariesV1 && checked["library"] != JsonNull &&
                checked.text("library") != destination.id) invalidReply()
            Draft(id, names, checked)
        } catch (e: Exception) {
            cancel(s, id)
            throw e
        }
    }

    suspend fun cancel(s: PagehoundSession, id: String) = withContext(Dispatchers.IO + NonCancellable) {
        try { client.send(s, "/v1/uploads/${id.segment()}/cancel") } catch (_: IOException) {
            // Pagehound expires abandoned staging files.
        }
    }

    suspend fun review(s: PagehoundSession, draft: Draft, destination: Destination, title: String, author: String): Draft {
        requireDestination(s, destination)
        if (!s.privateLibrariesV1) throw PagehoundError(426)
        val reply = client.request(s, "/v1/uploads/${draft.id.segment()}/review", buildJsonObject {
            put("title", title.trim())
            put("author", author.trim())
            put("library", destination.id)
            put("restoring", draft.details.bool("restoring"))
        })
        if (reply.text("library") != destination.id || reply["restoring"] !in listOf(JsonPrimitive(true), JsonPrimitive(false))) invalidReply()
        reply.text("decisionId")
        reply.obj("destination")?.let {
            if (Destination.from(it, true) != destination) throw PagehoundError(403)
        }
        reply.obj("match")?.let {
            if (!destination.isPrivate || it.text("library") == destination.id || it.text("kind") !in setOf("epub", "audio") ||
                it["duplicate"] !in listOf(JsonPrimitive(true), JsonPrimitive(false))) invalidReply()
            it.text("item")
            val library = Destination(it.text("library"), it.text("name"), false)
            // Readable exact matches may be opened without contribution rights.
            if (!it.bool("duplicate")) requireDestination(s, library)
        }
        return draft.copy(details = reply)
    }

    suspend fun legacyPublish(s: PagehoundSession, draft: Draft, destination: Destination, title: String, author: String): String {
        requireDestination(s, destination)
        if (s.privateLibrariesV1 || destination.isPrivate) throw PagehoundError(426)
        val body = draft.details.metadata().patch {
            put("title", title); put("author", author)
        }
        val decision = Decision("/v1/uploads/${draft.id.segment()}/publish", body, "Check library", legacy = true)
        return submit(s, decision) ?: invalidReply()
    }

    suspend fun actions(s: PagehoundSession, item: String): List<String> {
        if (!active(s).privateLibrariesEnabled || dao.entry(s.binding, item) == null) throw PagehoundError(403)
        return client.request(s, "/v1/sharing/${item.segment()}").strings("actions")
    }

    suspend fun preview(s: PagehoundSession, items: List<String>, action: String, target: Destination?): JsonObject {
        if (!active(s).privateLibrariesEnabled || items.isEmpty() || (action == "share") != (target != null) ||
            target?.isPrivate == true || items.size > 1 && action != "share") throw PagehoundError(403)
        if (target != null) requireDestination(s, target)
        val request = buildJsonObject {
            put("action", action)
            if (target != null) put("library", target.id)
            if (items.size == 1) put("item", items.single()) else put("items", JsonArray(items.map(::JsonPrimitive)))
        }
        val reply = try {
            client.request(s, "/v1/sharing/preview", request)
        } catch (e: PagehoundError) {
            if (action == "move_back" && e.code == 409) throw AlreadyPrivate()
            throw e
        }
        val reviewed = reply.array("editions")
        if (reply.text("action") != action || target != null && reply.text("library") != target.id ||
            reviewed.map { it.text("item") }.sorted() != items.sorted() ||
            reviewed.any { it.text("status") !in setOf("ready", "duplicate", "missing") }) invalidReply()
        for (row in reviewed) {
            val entry = dao.entry(s.binding, row.text("item")) ?: throw PagehoundError(409)
            if (entry.confirmed.integer("audienceRevision") != row.integer("audienceRevision") ||
                row.text("kind") != entry.kind) throw PagehoundError(409)
        }
        return reply
    }

    suspend fun pending(s: PagehoundSession): Decision? {
        val row = dao.local(s.binding, PENDING)?.json ?: return null
        if (row.str("login") != s.login) return null
        return Decision(row.text("path"), row.obj("body") ?: invalidReply(), row.text("label"), row.bool("legacy"))
    }

    /** Old servers have no receipt to replay. Check a fresh catalog before allowing a new upload. */
    suspend fun checkLegacy(s: PagehoundSession, decision: Decision, sync: suspend () -> Boolean) = sending.withLock {
        if (!decision.legacy || pending(s) != decision) throw PagehoundError(409)
        if (!sync()) throw IOException()
        db.withTransaction {
            active(s)
            if (pending(s) != decision) throw PagehoundError(409)
            dao.removeLocal(s.binding, PENDING)
        }
    }

    suspend fun confirm(s: PagehoundSession, decision: Decision): String? {
        if (decision.legacy) throw PagehoundError(426)
        return submit(s, decision)
    }

    private suspend fun submit(s: PagehoundSession, decision: Decision): String? = sending.withLock {
        db.withTransaction {
            if (active(s).privateLibrariesV1 == decision.legacy) throw PagehoundError(426)
            val previous = pending(s)
            if (previous != null && (decision.legacy || previous != decision)) throw PagehoundError(409)
            dao.putLocal(LocalPreferences(s.binding, PENDING, buildJsonObject {
                put("login", s.login)
                put("legacy", decision.legacy)
                put("path", decision.path)
                put("label", decision.label)
                put("body", decision.body)
            }.toString()))
        }
        try {
            val result = client.request(s, decision.path, decision.body)
            val item = if (decision.path == CONFIRM) {
                if (result["action"] != decision.body["action"] || result["library"] != decision.body["library"]) invalidReply()
                null
            } else result.text("item")
            dao.removeLocal(s.binding, PENDING)
            item
        } catch (e: PagehoundError) {
            // A timeout or a lost response is not evidence that the server rejected a decision.
            if (e.code in setOf(400, 403, 404, 409, 410, 413, 422, 426)) dao.removeLocal(s.binding, PENDING)
            throw e
        }
    }
}
