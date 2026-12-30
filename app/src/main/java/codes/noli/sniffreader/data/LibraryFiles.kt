package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.pagehound.PAGEHOUND_IDS
import codes.noli.sniffreader.data.remote.PagePictures
import codes.noli.sniffreader.domain.Content
import java.io.File

/** Ebooks and their covers live under one folder per server and user. The audiobooks' covers and the authors' photos live under one per library, which may be the same one. */
class LibraryFiles(private val root: File, private val pictures: PagePictures? = null, private val freeBytes: () -> Long = { root.apply { mkdirs() }.usableSpace }) {
    private fun dir(account: Account) = File(root, account.folder)
    private fun own(account: Account) = File(root, account.ownFolder)

    // Attaching a folder may change account.source. Pagehound files belong to the stable library.
    private fun base(account: Account, id: Long) = if (id >= PAGEHOUND_IDS) own(account) else dir(account)
    fun epub(account: Account, bookId: Long) = File(base(account, bookId), "books/$bookId.epub").apply { parentFile!!.mkdirs() }
    fun part(account: Account, bookId: Long) = File(base(account, bookId), "books/$bookId.epub.part").apply { parentFile!!.mkdirs() }

    /** The version is in the name, so a changed cover never shows from an old cache. The [picture] too, when one version can have two of them. */
    fun cover(account: Account, bookId: Long, version: String?, picture: ByteArray? = null) =
        File(base(account, bookId), "covers/$bookId-${Integer.toHexString(version.hashCode())}${picture?.let { "-" + Integer.toHexString(it.contentHashCode()) }.orEmpty()}.webp").apply { parentFile!!.mkdirs() }

    fun isCover(file: File, account: Account, bookId: Long, version: String?) =
        cover(account, bookId, version).let { file.parentFile == it.parentFile && (file.name == it.name || file.name.startsWith(it.nameWithoutExtension + "-")) }

    /** A recording's own, which is square. */
    fun audioCover(account: Account, itemId: String, version: Long) = File(own(account), "covers/audio-$itemId-${java.lang.Long.toHexString(version)}.webp").apply { parentFile!!.mkdirs() }
    /** How loud a recording is, as Pagehound sent it. Its own id is negative, whatever ebook it's shown with. */
    fun waveform(account: Account, bookId: Long, generation: String) = File(own(account), "waveforms/$bookId-$generation.json").apply { parentFile!!.mkdirs() }
    fun deleteWaveforms(account: Account, bookId: Long, keep: File? = null) {
        File(own(account), "waveforms").listFiles { f -> f.name.startsWith("$bookId-") && f != keep }?.forEach { it.delete() }
    }
    /** She signed out of Audiobookshelf. */
    fun deleteAudioCovers() { root.listFiles().orEmpty().forEach { d -> File(d, "covers").listFiles { f -> f.name.startsWith("audio-") }?.forEach { it.delete() } } }

    fun author(account: Account, key: String) = File(own(account), "authors/$key.jpg").apply { parentFile!!.mkdirs() }

    // ---- a folder's books are copied here when she opens them ----

    fun copy(account: Account, bookId: Long, content: Content) = File(dir(account), "books/$bookId-${content.md5}-${content.size}.epub").apply { parentFile!!.mkdirs() }
    fun copies(account: Account, bookId: Long): List<File> = File(dir(account), "books").listFiles { f -> f.name.startsWith("$bookId-") && f.name.endsWith(".epub") }.orEmpty().toList()
    /** The books that have a copy. */
    fun copied(account: Account): Set<Long> = File(dir(account), "books").list().orEmpty().mapNotNull { it.substringBefore('-', "").toLongOrNull() }.toSet()
    /** Where a file is put to look into it. There's only one, so nothing piles up. */
    fun temporary(account: Account) = File(dir(account), "checking.epub").apply { parentFile!!.mkdirs() }

    fun free() = freeBytes()
    fun hasSpace() = freeBytes() >= MIN_FREE
    /** For one book, with a little left for everything else. */
    fun hasRoomFor(size: Long) = freeBytes() >= size + 20L * 1024 * 1024

    /** The cover stays: a removed book is still shown in its series. */
    fun deleteEpub(account: Account, bookId: Long) {
        epub(account, bookId).delete()
        part(account, bookId).delete()
    }

    fun deleteBook(account: Account, bookId: Long) {
        deleteEpub(account, bookId)
        deleteCovers(account, bookId, keep = null)
    }

    fun deleteCovers(account: Account, bookId: Long, keep: File?) {
        File(base(account, bookId), "covers").listFiles { f -> f.name.startsWith("$bookId-") && f != keep }?.forEach { it.delete() }
    }

    /** Every ebook there is, with its cover. She has signed out of the books, so none belongs to anyone. Never the folder itself: the audiobooks' covers and the photos may be in it. */
    fun deleteBooks() = root.listFiles().orEmpty().forEach { d ->
        File(d, "books").deleteRecursively()
        File(d, "checking.epub").delete()
        File(d, "covers").listFiles { f -> !f.name.startsWith("audio-") }?.forEach { it.delete() }
    }

    fun wipeAll() { root.deleteRecursively(); pictures?.forget() }

    private companion object { const val MIN_FREE = 200L * 1024 * 1024 }
}
