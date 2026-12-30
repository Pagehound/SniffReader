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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import codes.noli.sniffreader.domain.WaveformSummary
import codes.noli.sniffreader.domain.WaveformWork
import codes.noli.sniffreader.domain.BookJob
import codes.noli.sniffreader.domain.WorkGroup
import kotlinx.coroutines.launch

/** What's being done for her books, each of them once. For the Activity sheet. */
@Composable
internal fun WorkList(tasks: List<ShelfTask>) {
    val ui = LocalShelfUi.current
    if (ui.recordings.isNotEmpty()) WatchWaveforms()
    val status by ui.news.status.collectAsStateWithLifecycle()
    // The time is the one it was heard at, so the words stand still until there's something new.
    val heard = remember(status) { System.currentTimeMillis() }
    val summary = status?.let(WaveformWork::summary)
    if (summary != null) Summary(summary)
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
                    if (!ui.news.retry(retry)) failed = retry
                    sending = null
                }
            }
        }
    }
}

@Composable
private fun Summary(s: WaveformSummary) = Column(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 10.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Label("Audiobook waveforms", Type.strong, Modifier.weight(1f))
        Label(s.count, Type.quiet, Modifier.padding(start = 12.dp), lines = 1)
    }
    if (s.part != null) Waveform(s.part, Modifier.padding(vertical = 6.dp).height(30.dp))
    if (s.rest != null) Label(s.rest, Type.quiet)
}

@Composable
private fun Group(group: WorkGroup, open: (() -> Unit)?, retry: String?, ready: Boolean, failed: Boolean, onRetry: () -> Unit) = Column(Modifier.fillMaxWidth()) {
    Row(Modifier.fillMaxWidth().heightIn(min = Dim.touch)
        .then(if (open != null) Modifier.clickable(role = Role.Button, onClick = open) else Modifier)
        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Label(group.title, Type.strong)
            for (line in group.lines) Label(line, Type.quiet)
        }
        if (open != null) GlyphMark(Glyph.FORWARD, 26.dp)
    }
    if (failed) Label("Couldn’t reach Pagehound. Try again.", Type.strong, Modifier.padding(bottom = 8.dp))
    if (retry != null) SrButton(retry, onRetry, Modifier.padding(bottom = 12.dp), enabled = ready)
}
