package codes.noli.sniffreader.domain

/** Per pair, independent of both reading positions and the choice to keep the download. */
enum class AnalysisMode { AUTO, REQUESTED, PAUSED, CANCELED, FAILED }
enum class AnalysisAction { START, PAUSE, RESUME, CANCEL, RETRY }
enum class AnalysisStage { AVAILABLE, QUEUED, BATTERY, OTHER_BOOK, CHECKING, RUNNING, CHARGE, BUSY, PAUSED, CANCELED, FAILED, COMPLETE }

data class AnalysisTarget(val accountKey: String, val bookId: Long, val itemId: String, val revision: Long)
data class Analysis(val target: AnalysisTarget, val stage: AnalysisStage, val percent: Int) {
    val active get() = stage == AnalysisStage.RUNNING || stage == AnalysisStage.CHECKING
}
