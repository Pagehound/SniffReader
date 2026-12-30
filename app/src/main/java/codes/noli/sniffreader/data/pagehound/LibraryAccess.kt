package codes.noli.sniffreader.data.pagehound

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

internal val PagehoundSession.privateLibrariesEnabled get() = privateLibrariesV1 && uploadOptions?.enabled == true

/** Old snapshots are shared-only. Negotiated snapshots also belong to a particular login. */
internal fun PagehoundSnapshot.librariesFor(s: PagehoundSession): List<JsonObject>? {
    if (binding != s.binding) return null
    val cached = Json.parseToJsonElement(libraries)
    return when {
        cached is JsonArray && !s.privateLibrariesV1 -> cached.map { it as? JsonObject ?: invalidReply() }
        cached is JsonObject && s.privateLibrariesV1 && cached.str("login") == s.login -> cached.array("libraries")
        else -> null
    }
}

/** Include even empty shared libraries, independently of upload permissions. */
internal fun PagehoundSnapshot.sharedLibraries(s: PagehoundSession): Map<String, String> =
    librariesFor(s).orEmpty().filter {
        it.str("visibility") == "shared" || !s.privateLibrariesV1 && it.str("visibility").isBlank()
    }.associate { it.text("id") to it.text("name") }

/** Visibility is an edition property. A shared library may itself be named Private. */
internal fun JsonObject.libraryId(s: PagehoundSession): String {
    val visibility = str("visibility")
    if (s.privateLibrariesV1) {
        if (visibility !in setOf("private", "shared")) invalidReply()
        integer("audienceRevision")
    } else if (visibility.isNotEmpty() && visibility != "shared") invalidReply()
    val id = if ("libraryId" in this) text("libraryId") else text("library")
    if ("library" in this && text("library") != id) invalidReply()
    return id
}

@Serializable
data class Destination(val id: String, val name: String, val isPrivate: Boolean) {
    companion object {
        internal fun from(row: JsonObject, negotiated: Boolean): Destination {
            val visibility = row.str("visibility")
            if (negotiated && visibility !in setOf("shared", "private") ||
                !negotiated && visibility.isNotBlank() && visibility != "shared") invalidReply()
            val own = visibility == "private"
            return Destination(row.text("id"), if (own) "Private" else row.text("name"), own)
        }
    }
}

@Serializable
data class UploadOptions(
    val destinations: List<Destination>,
    val defaultPrivate: Boolean = false,
    val usedBytes: Long? = null,
    val quotaBytes: Long? = null,
    val enabled: Boolean = false,
) {
    /** An unavailable private destination must never turn into an implicit contribution. */
    fun initial(inPrivate: Boolean, library: String?): Destination? {
        val own = destinations.singleOrNull { it.isPrivate }
        val shared = destinations.filterNot { it.isPrivate }
        if (inPrivate || defaultPrivate) return own
        if (library != null) return shared.singleOrNull { it.id == library }
        return if (shared.isEmpty()) own else shared.singleOrNull()
    }

    companion object {
        internal fun from(account: JsonObject, negotiated: Boolean): UploadOptions? {
            if (!negotiated && !account.bool("upload")) return null
            val options = if (negotiated) account.obj("uploadOptions") ?: return null else null
            val rows = if (!account.bool("upload")) emptyList()
                else options?.array("destinations") ?: account.array("libraries")
            val destinations = rows.map { Destination.from(it, negotiated) }
            if (destinations.count { it.isPrivate } > 1 || destinations.distinctBy { it.id }.size != rows.size) invalidReply()
            if (destinations.isEmpty() && options == null) return null
            return UploadOptions(destinations, options?.bool("defaultPrivate") == true,
                options?.let { it.integer("usedBytes") },
                options?.takeIf { it["quotaBytes"] != null && it["quotaBytes"] != JsonNull }?.integer("quotaBytes"),
                options?.bool("enabled") == true)
        }
    }
}
