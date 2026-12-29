package codes.noli.sniffreader.data

import codes.noli.sniffreader.data.local.AnalysisCounts
import codes.noli.sniffreader.data.local.AudioDao
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.target
import codes.noli.sniffreader.domain.Analysis
import codes.noli.sniffreader.domain.AnalysisMode
import codes.noli.sniffreader.domain.AnalysisStage
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.Pieces
import codes.noli.sniffreader.domain.Proof
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn

/** Observe only the open pair. Saving a piece should never reload the whole library or its covers. */
@OptIn(ExperimentalCoroutinesApi::class)
fun AudioDao.analysisProgress(
    key: String, bookId: Long, reading: Boolean, active: Flow<RunningAnalysis?>, power: Flow<AnalysisPower>, playing: Flow<Boolean>,
): Flow<Analysis?> = observePair(key, bookId).distinctUntilChanged().flatMapLatest { r ->
    if (r == null || r.bookId <= 0 || r.audio != DownloadState.READY || r.proof == Proof.DIFFERENT) return@flatMapLatest flowOf(null)
    val pieces = Pieces.of(AudioText.files(r.files))
    if (pieces.isEmpty()) return@flatMapLatest flowOf(null)
    val total = pieces.size
    val light = pieces.count(Pieces::isLight)
    val counts = r.proofOf?.let { observeCounts(key, r.itemId, it, Pieces.LIGHT, Ahead.TRIES).distinctUntilChanged() }
        ?: flowOf(AnalysisCounts(0, 0, 0))
    combine(counts, active, power, playing) { saved, running, supply, busy ->
        val current = running?.analysis?.takeIf { it.target == r.target }
        val stage = when {
            saved.done == total -> AnalysisStage.COMPLETE
            r.analysisMode == AnalysisMode.CANCELED -> AnalysisStage.CANCELED
            r.analysisMode == AnalysisMode.PAUSED -> AnalysisStage.PAUSED
            current != null -> current.stage
            r.analysisMode == AnalysisMode.FAILED || saved.gaps > 0 -> AnalysisStage.FAILED
            r.analysisMode == AnalysisMode.AUTO && (!reading || r.proof != Proof.PROVEN) -> AnalysisStage.AVAILABLE
            !supply.pluggedIn && (!supply.allowOnBattery || saved.light == light) -> AnalysisStage.CHARGE
            busy -> AnalysisStage.BUSY
            running != null -> AnalysisStage.OTHER_BOOK
            !supply.pluggedIn -> AnalysisStage.BATTERY
            else -> AnalysisStage.QUEUED
        }
        Analysis(r.target, stage, saved.done * 100 / total)
    }
}.distinctUntilChanged().flowOn(Dispatchers.Default)
