package codes.noli.sniffreader.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import codes.noli.sniffreader.domain.Analysis
import codes.noli.sniffreader.domain.AnalysisAction
import codes.noli.sniffreader.domain.AnalysisStage
import codes.noli.sniffreader.domain.AnalysisTarget

/** The book's Audiobook row always leads to the controls, including while analysis is on hold. */
internal fun Analysis.summary(): String = when (stage) {
    AnalysisStage.AVAILABLE -> if (percent == 0) "Analyze for read-along" else "Analyzed $percent%"
    AnalysisStage.CANCELED -> "Analysis canceled"
    AnalysisStage.QUEUED, AnalysisStage.BATTERY, AnalysisStage.OTHER_BOOK -> "Analysis queued" + if (percent > 0) " at $percent%" else ""
    AnalysisStage.CHECKING -> "Checking the match"
    AnalysisStage.RUNNING -> "Analyzing $percent%"
    AnalysisStage.CHARGE -> if (percent == 0) "Plug in to analyze" else "Plug in to continue"
    AnalysisStage.BUSY -> "Analysis on hold"
    AnalysisStage.PAUSED -> "Analysis paused at $percent%"
    AnalysisStage.FAILED -> "Analysis incomplete"
    AnalysisStage.COMPLETE -> "Analysis complete"
}

@Composable
internal fun AnalysisPanel(a: Analysis, change: (AnalysisTarget, AnalysisAction) -> Unit) {
    var asking by rememberSaveable(a.target.itemId, a.target.revision) { mutableStateOf(false) }
    val start = when (a.stage) {
        AnalysisStage.AVAILABLE, AnalysisStage.CANCELED -> AnalysisAction.START
        AnalysisStage.FAILED -> AnalysisAction.RETRY
        AnalysisStage.PAUSED -> AnalysisAction.RESUME
        else -> null
    }
    val canCancel = a.stage !in listOf(AnalysisStage.COMPLETE, AnalysisStage.CANCELED, AnalysisStage.AVAILABLE)
    val detail = when (a.stage) {
        AnalysisStage.AVAILABLE -> "Match the narration to the pages in advance. Plug in to analyze the whole book."
        AnalysisStage.CANCELED -> "Analysis canceled. It won’t start again until you choose Analyze."
        AnalysisStage.QUEUED -> "Analysis queued"
        AnalysisStage.BATTERY -> "Analysis runs in short bursts on battery. Plug in for the full book."
        AnalysisStage.OTHER_BOOK -> "Waiting for another book’s analysis."
        AnalysisStage.CHECKING -> "Checking that the narration matches the ebook"
        AnalysisStage.RUNNING -> "Analyzing"
        AnalysisStage.CHARGE -> if (a.percent == 0) "Plug in to analyze this book." else "Plug in to finish analyzing."
        AnalysisStage.BUSY -> "Analysis continues when you stop listening."
        AnalysisStage.PAUSED -> "Analysis paused"
        AnalysisStage.FAILED -> "Couldn’t analyze the whole book."
        AnalysisStage.COMPLETE -> "Analysis complete"
    }
    Column(Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 12.dp)) {
        Label("Read-along analysis · This device", Type.section)
        val showProgress = (canCancel && a.stage != AnalysisStage.CHECKING) || a.percent in 1..99
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Label(detail, modifier = Modifier.weight(1f))
            if (showProgress) Label("${a.percent}%", Type.strong, Modifier.padding(start = 12.dp))
        }
        if (showProgress) Waveform(a.percent / 100.0, Modifier.padding(top = 10.dp).height(48.dp))
        if (asking && canCancel) {
            BackHandler { asking = false }
            Label("Discard this analysis? Both books and your place in each will stay.", modifier = Modifier.padding(top = 14.dp))
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SrButton("Keep analysis", { asking = false }, Modifier.weight(1f), primary = true, margin = 8.dp)
                SrButton("Discard analysis", { change(a.target, AnalysisAction.CANCEL) }, Modifier.weight(1f), margin = 8.dp)
            }
        } else if (a.stage != AnalysisStage.COMPLETE) {
            val label = when (start) {
                AnalysisAction.START -> "Analyze"
                AnalysisAction.RETRY -> "Try again"
                AnalysisAction.RESUME -> "Resume"
                else -> "Pause"
            }
            Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SrButton(label, { change(a.target, start ?: AnalysisAction.PAUSE) }, Modifier.weight(1f), primary = start != null)
                if (canCancel) SrButton("Cancel", { asking = true }, Modifier.weight(1f))
            }
        }
    }
}
