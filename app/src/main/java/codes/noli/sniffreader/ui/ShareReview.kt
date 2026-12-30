package codes.noli.sniffreader.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.runtime.key
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import codes.noli.sniffreader.AppContainer
import codes.noli.sniffreader.data.pagehound.*
import kotlinx.serialization.json.JsonObject

internal data class ShareOption(
    val label: String, val detail: String?, val items: List<String>, val action: String,
    val destination: Destination? = null,
)

private fun actionName(action: String, library: String) = when (action) {
    "share" -> "Share with $library"
    "withdraw" -> "Withdraw from $library"
    "move_back" -> "Move back to Private"
    "delete_private" -> "Delete from Private"
    else -> invalidReply()
}

internal fun reviewHeading(review: JsonObject) = when (val action = review.str("action")) {
    "share" -> "Review sharing"
    else -> actionName(action, review.str("name")) + "?"
}

private fun JsonObject.formatName() = if (str("kind") == "epub") "Ebook" else "Audiobook"

internal suspend fun sharingOptions(
    app: AppContainer, session: PagehoundSession, selection: List<HostedFormat>, series: Boolean,
): List<ShareOption> {
    val destinations = session.uploadOptions?.destinations.orEmpty().filterNot { it.isPrivate }
    val options = mutableListOf<ShareOption>()
    val volumes = mutableListOf<String>()
    for (format in selection) {
        val item = format.item
        val edition = app.db.pagehound().entry(session.binding, item)?.confirmed ?: throw PagehoundError(404)
        if (edition.integer("audienceRevision") != format.revision) throw PagehoundError(409)
        val detail = "${edition.formatName()}, ${edition.str("title")}"
        val actions = app.publishing.actions(session, item)
        if (series) {
            if ("share" in actions) volumes.add(item)
            continue
        }
        for (action in actions) {
            if (action == "share") for (target in destinations)
                options.add(ShareOption(if (destinations.size == 1) "Review sharing" else "Review sharing with ${target.name}",
                    detail, listOf(item), action, target))
            else if (action in setOf("withdraw", "move_back", "delete_private"))
                options.add(ShareOption(actionName(action, format.library), detail, listOf(item), action))
        }
    }
    if (volumes.isNotEmpty()) for (target in destinations)
        options.add(ShareOption(target.name, null, volumes, "share", target))
    return options
}

@Composable
internal fun ShareReview(
    review: JsonObject, back: () -> Unit, confirm: (Decision) -> Unit,
    art: (@Composable (String, Boolean) -> Unit)? = null, open: (String) -> Unit,
) {
    val action = review.str("action")
    val library = review.str("name")
    val label = actionName(action, library)
    val ready = review.bool("canConfirm")
    val editions = review.objects("editions").sortedBy { it.str("status") != "ready" }
    for (row in editions) {
        val existing = row.str("existing").takeIf { row.str("status") == "duplicate" && it.isNotBlank() }
        val openEdition = if (existing == null) Modifier else Modifier.clickable(
            role = Role.Button, onClickLabel = "Open shared edition",
        ) { open(existing) }
        Row(Modifier.fillMaxWidth().then(openEdition).heightIn(min = Dim.touch).padding(vertical = 16.dp),
            verticalAlignment = Alignment.Top) {
            val audio = row.str("kind") == "audio"
            if (art != null) art(row.str("cover"), audio) else PreviewJacket(audio)
            Column(Modifier.weight(1f)) {
                Label(row.str("title"), Type.book)
                if (row.str("author").isNotBlank()) Label(row.str("author"))
                Label(row.formatName(), modifier = Modifier.padding(top = 4.dp))
                row.obj("metadata")?.let { metadata ->
                    metadata.objects("series").firstOrNull()?.let { series ->
                        val name = series.str("name")
                        if (name.isNotBlank()) Label("$name ${series.str("sequence")}".trim())
                    }
                    metadata.str("translator").takeIf(String::isNotBlank)?.let { Label("Translated by $it") }
                    if (metadata.bool("abridged")) Label("Abridged")
                }
                when (row.str("status")) {
                    "duplicate" -> {
                        Label(if (library.isNotBlank()) "Already in $library" else "Already shared", Type.quiet)
                        if (existing != null) Label("Open shared edition", Type.strong, Modifier.padding(top = 8.dp))
                    }
                    "missing" -> Label("$library has this edition, but its file is missing.", Type.strong, Modifier.padding(top = 8.dp))
                }
            }
            if (existing != null) GlyphMark(Glyph.FORWARD, 24.dp)
        }
    }
    if (ready) {
        Label(review.str("message"), modifier = Modifier.withTheNext().padding(top = 16.dp, bottom = 16.dp))
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (ready) SrButton(label, { confirm(sharingDecision(review, label)) }, primary = true)
        SrButton(if (ready) "Cancel" else "Close", back)
    }
}

@Composable
internal fun PreviewJacket(audio: Boolean, bitmap: ImageBitmap? = null) {
    Box(Modifier.padding(end = 16.dp).size(80.dp, if (audio) 80.dp else 120.dp)
        .border(1.dp, Color.Black), contentAlignment = Alignment.Center) {
        if (bitmap == null) GlyphMark(if (audio) Glyph.HEADPHONES else Glyph.BOOK, 34.dp)
        else Image(bitmap, null, Modifier.matchParentSize(), contentScale = ContentScale.Fit)
    }
}

/** Load only visible previews, directly from this login. Never substitute a private cover override. */
@Composable
internal fun PreviewArt(client: PagehoundClient, session: PagehoundSession, path: String, audio: Boolean) = key(path, session.login) {
    var placed by remember { mutableStateOf(false) }
    Box(Modifier.onGloballyPositioned { placed = true }) {
        if (!placed || !(path.startsWith("/v1/sharing/cover/") || path.startsWith("/v1/covers/"))) {
            PreviewJacket(audio)
            return@Box
        }
        val cover by produceState<ImageBitmap?>(null, path, session.login) {
            value = withContext(Dispatchers.IO) {
                try {
                    val bytes = client.get(session, path).use { reply ->
                        if (!reply.isSuccessful || reply.body.source().request(8L * 1024 * 1024 + 1)) return@withContext null
                        reply.body.bytes()
                    }
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || !session.allows(client.current())) return@withContext null
                    val decode = BitmapFactory.Options().apply {
                        inSampleSize = (maxOf(bounds.outWidth, bounds.outHeight) / 256).coerceAtLeast(1)
                    }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decode)?.asImageBitmap()
                } catch (_: IOException) { null }
            }
        }
        PreviewJacket(audio, cover)
    }
}
