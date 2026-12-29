package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.pagehound.PagehoundEntry
import codes.noli.sniffreader.data.pagehound.objects
import codes.noli.sniffreader.data.pagehound.str
import java.security.MessageDigest

/**
 * Imported copy references are for shelf presentation only. They never authorize file reuse,
 * a new audio pairing, place migration or a network request. No local key is sent during sync.
 * The catalog records the destination generation so replacement media cannot inherit a link.
 */
internal data class EditionAliases(private val targets: Map<String, Set<Target>> = emptyMap()) {
    data class Target(val id: Long, val item: String, val generation: String)

    /** Null means no import evidence. An empty result or competing targets rule out guessing. */
    fun candidates(local: BookEntity): Set<Target>? {
        if (targets.isEmpty()) return null
        val key = if (local.fileSize != null) {
            if (local.fileSize <= 0 || !sample.matches(local.partialMd5.orEmpty())) return null
            "epub:${local.fileSize}:${local.partialMd5}"
        } else {
            if (local.textMd5 != null || !uuid.matches(local.uuid)) return null
            "calibre:${local.uuid.lowercase()}"
        }
        return targets[MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).toHexString()]
    }

    companion object {
        private val uuid = Regex("[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")
        private val sample = Regex("[a-f0-9]{32}")
        private val hash = Regex("[a-f0-9]{64}")

        fun from(entries: List<PagehoundEntry>): EditionAliases {
            val index = mutableMapOf<String, MutableSet<Target>>()
            for (entry in entries) {
                if (!entry.active || entry.bookId < PAGEHOUND_IDS) continue
                val data = entry.confirmed
                if (data.str("id") != entry.item || data.str("kind") != "epub") continue
                val generation = data.str("generation")
                if (!hash.matches(generation)) continue
                for (alias in data.objects("aliases")) {
                    if (alias.str("source") != "ebook-copy-v1") continue
                    val id = alias.str("id")
                    val key = id.substringAfter(':', "")
                    if (!hash.matches(key)) continue
                    val targets = index.getOrPut(key) { mutableSetOf() }
                    if (id.substringBefore(':') == generation) targets.add(Target(entry.bookId, entry.item, generation))
                }
            }
            return EditionAliases(index)
        }
    }
}
