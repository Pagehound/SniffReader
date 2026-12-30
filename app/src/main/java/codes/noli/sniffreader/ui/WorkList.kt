package codes.noli.sniffreader.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import codes.noli.sniffreader.domain.WaveformSummary
import codes.noli.sniffreader.domain.WaveformWork
import codes.noli.sniffreader.domain.BookJob
import codes.noli.sniffreader.domain.WorkGroup
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** What's being done for her books, each of them once. For the Activity sheet. */
@Composable
internal fun WorkList(tasks: List<ShelfTask>) {
    val ui = LocalShelfUi.current
    if (!ui.resolved || ui.recordings.isNotEmpty()) WatchWaveforms()
    val news = ui.news
    // The seconds that are left change with every answer. Only the words made of them are drawn.
    val summary by remember(news) { news.status.map { it?.let(WaveformWork::summary) }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(news.status.value?.let(WaveformWork::summary))
    val status by remember(news) { news.status.map { it?.copy(secondsLeft = null) }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(news.status.value?.copy(secondsLeft = null))
    val heard = remember(status) { System.currentTimeMillis() }
    summary?.let { Summary(it) }
    var sending by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val groups = WaveformWork.arrange(tasks.map { BookJob(it.bookId, it.title, it.detail) }, status, ui.recordings.values.toList(), heard)
    groups.forEachIndexed { i, group ->
        key(group.bookId ?: group.retry ?: "alone $i") {
            val open = tasks.firstOrNull { if (group.bookId == null) group.retry == null && it.bookId == null && it.title == group.title else it.bookId == group.bookId }?.open
                ?: group.bookId?.let { id -> ui.onBook?.let { { it(id) } } }
            val retry = group.retry?.takeIf { ui.canRetryWaveforms }
            Group(group, open, retry?.let { if (it == WaveformWork.ALL) "Try all again" else "Try again" }, sending == null, failed == group.retry && retry != null) {
                sending = retry
                failed = null
                scope.launch {
                    if (!news.retry(retry)) failed = retry
                    // It may have arrived all the same. Not again before the server has said so.
                    news.refreshed()
                    sending = null
                }
            }
        }
    }
}

@Composable
private fun Summary(s: WaveformSummary) = Column(Modifier.withTheNext().fillMaxWidth().padding(top = 16.dp, bottom = 10.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Label("Audiobook waveforms", Type.strong, Modifier.weight(1f))
        Label(s.count, Type.quiet, Modifier.padding(start = 12.dp), lines = 1)
    }
    if (s.part != null) Waveform(s.part, Modifier.padding(vertical = 6.dp).height(30.dp))
    if (s.rest != null) Label(s.rest, Type.quiet)
}

/** Two rows for a [PagedColumn], so a long text can't push its button off the page. */
@Composable
private fun Group(group: WorkGroup, open: (() -> Unit)?, retry: String?, ready: Boolean, failed: Boolean, onRetry: () -> Unit) {
    Row((if (retry != null) Modifier.withTheNext() else Modifier).fillMaxWidth().heightIn(min = Dim.touch)
        .then(if (open != null) Modifier.clickable(role = Role.Button, onClick = open) else Modifier)
        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Label(group.title, Type.strong)
            for (line in group.lines) Label(line, Type.quiet)
        }
        if (open != null) GlyphMark(Glyph.FORWARD, 26.dp)
    }
    if (retry != null) Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        if (failed) Label("Couldn’t reach Pagehound. Try again.", Type.strong, Modifier.padding(bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite })
        SrButton(retry, onRetry, Modifier.semantics { if (group.bookId != null) contentDescription = "$retry, ${group.title}" }, enabled = ready)
    }
}
