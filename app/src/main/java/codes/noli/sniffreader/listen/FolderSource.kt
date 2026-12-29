package codes.noli.sniffreader.listen

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import codes.noli.sniffreader.data.folder.AudioIndex
import codes.noli.sniffreader.data.folder.AudioUnavailable
import codes.noli.sniffreader.data.folder.CheckedTrack

/** Route opaque track IDs before consulting the HTTP/cache source. Never give Media3 the SAF location. */
@OptIn(UnstableApi::class)
internal class FolderSource(private val index: AudioIndex, private val remote: DataSource.Factory) : DataSource {
    private var server: DataSource? = null
    private var local: CheckedTrack? = null
    private var uri: Uri? = null
    private var position = 0L
    private var remaining = 0L
    private val listeners = mutableListOf<TransferListener>()

    override fun addTransferListener(listener: TransferListener) {
        listeners += listener
        server?.addTransferListener(listener)
    }

    override fun getUri(): Uri? = server?.uri ?: uri
    override fun getResponseHeaders() = server?.responseHeaders ?: emptyMap()

    override fun open(dataSpec: DataSpec): Long {
        val path = dataSpec.uri
        if (path.scheme != SCHEME) {
            val source = remote.createDataSource()
            server = source
            listeners.forEach(source::addTransferListener)
            return source.open(dataSpec)
        }
        try {
            uri = path
            val track = index.track(path.lastPathSegment ?: throw AudioUnavailable())
            local = track
            position = dataSpec.position
            if (position > track.size) throw AudioUnavailable(track.current)
            remaining = track.size - position
            if (dataSpec.length != C.LENGTH_UNSET.toLong()) remaining = minOf(remaining, dataSpec.length)
            return remaining
        } catch (e: Exception) {
            val failure = e as? AudioUnavailable ?: AudioUnavailable()
            runCatching { close() }
            throw failure
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        server?.let { return it.read(buffer, offset, length) }
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        try {
            val track = local ?: throw AudioUnavailable()
            val n = track.read(position, buffer, offset, minOf(length.toLong(), remaining).toInt())
            if (n <= 0) throw AudioUnavailable(track.current)
            position += n
            remaining -= n
            return n
        } catch (e: AudioUnavailable) { throw e }
        catch (_: Exception) { throw AudioUnavailable(local?.current ?: { false }) }
    }

    override fun close() {
        try {
            server?.close()
            local?.let { track -> try { track.close() } catch (_: Exception) { throw AudioUnavailable(track.current) } }
        } finally { local = null; server = null; uri = null }
    }

    companion object { const val SCHEME = "sniff-folder" }
}
