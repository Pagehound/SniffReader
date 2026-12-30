package codes.noli.sniffreader.data.pagehound

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A server decision overrides the legacy manager fallback, even after an offline refresh. */
internal fun JsonObject.cancelPermission(): Boolean? =
    if ("canCancel" in this) get("canCancel") == JsonPrimitive(true) else null

internal val cancellableStates = setOf("requested", "queued", "running", "paused")

/**
 * Identity of the two editions and analysis visible when a shared action was offered.
 * Percent, progress and timestamps may refresh while the user is deciding. An operation
 * queued offline has its own identity even when the server has not issued a job ID yet.
 */
@ConsistentCopyVisibility
data class SharedPair private constructor(
    val binding: String,
    val ebook: String,
    val audio: String,
    val ebookGeneration: String,
    val audioGeneration: String,
    val ebookRevision: Long,
    val audioRevision: Long,
    val job: String,
    val jobRevision: Long,
    val state: String,
    val map: String,
    val canCancel: Boolean?,
    val canAnalyze: Boolean,
    val canManage: Boolean,
    val canDownload: Boolean,
    val pending: String?,
    val pendingAction: String,
    val ebookAudience: Long,
    val audioAudience: Long,
    val personal: Boolean,
) {
    companion object {
        fun shown(binding: String, ebook: JsonObject, audio: JsonObject, request: PagehoundChange?): SharedPair {
            val job = ebook.obj("analysis")
            fun allowed(name: String) = ebook.bool(name) && audio.bool(name)
            return SharedPair(
                binding, ebook.str("id"), audio.str("id"), ebook.str("generation"), audio.str("generation"),
                ebook.long("pairRevision"), audio.long("pairRevision"),
                job?.str("id").orEmpty(), job?.long("revision") ?: 0, job?.str("state").orEmpty(), ebook.str("mapId"),
                job?.cancelPermission(), allowed("canAnalyze"), allowed("canManage"), allowed("canDownload"),
                request?.id, ebook.str("analysisPending"),
                ebook.long("audienceRevision"), audio.long("audienceRevision"),
                ebook.str("visibility") == "private" || audio.str("visibility") == "private",
            )
        }
    }

    /** Call inside the transaction which will change the pair or withdraw its pending request. */
    internal suspend fun current(dao: PagehoundDao, text: PagehoundEntry): Boolean {
        if (binding != text.binding || text.item != ebook || text.json.str("pair") != audio) return false
        val recording = dao.entry(binding, audio)?.json ?: return false
        if (recording.str("pair") != ebook) return false
        val request = dao.pending(binding).lastOrNull { it.kind == "analysis" && it.item == ebook }
        return this == shown(binding, text.json, recording, request)
    }
}
