package codes.noli.sniffreader.ui

import androidx.compose.runtime.compositionLocalOf
import codes.noli.sniffreader.data.pagehound.ProgressOptions
import codes.noli.sniffreader.data.pagehound.SharedPair
import codes.noli.sniffreader.domain.LibraryBook
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.WaveformBook
import codes.noli.sniffreader.domain.WaveformNews
import codes.noli.sniffreader.domain.WaveformRef
import codes.noli.sniffreader.domain.Waveforms

/** Presentation state for the selected account. Keep local and server capabilities distinct. */
data class ShelfUi(
    val edition: (bookId: Long) -> EditionUi = { EditionUi() },
    val filterEdition: (bookId: Long) -> EditionUi = edition,
    val tasks: List<ShelfTask> = emptyList(),
    val canDownloadEbooks: Boolean = false,
    val canDownloadAudio: Boolean = false,
    val lastSync: String? = null,
    val pending: Int = 0,
    val publicationPending: Boolean = false,
    val privateUsage: String? = null,
    val connectLabel: String? = null,
    val onConnect: () -> Unit = {},
    val onUpload: (() -> Unit)? = null,
    val onShare: ((List<HostedFormat>, Boolean) -> Unit)? = null,
    val scope: LibraryScope = LibraryScope.ALL,
    val onScope: ((LibraryScope) -> Unit)? = null,
    val sharedLibraries: Map<String, String> = emptyMap(),
    val branchLabel: String? = null,
    val clearBranch: () -> Unit = {},
    val onReview: (() -> Unit)? = null,
    val onCheckFolder: (() -> Unit)? = null,
    val onNewCollection: ((String) -> Unit)? = null,
    val onSignInAgain: (() -> Unit)? = null,
    val onReadAlong: ((bookId: Long, start: AlongStart) -> Unit)? = null,
    val onAlongSetup: ((bookId: Long) -> Unit)? = null,
    val onPrepareAlong: ((Long, AlongRequest) -> Unit)? = null,
    val onEditions: ((bookId: Long) -> Unit)? = null,
    val onAudio: ((bookId: Long) -> Unit)? = null,
    val onRate: ((bookId: Long, audio: Boolean, stars: Int?) -> Unit)? = null,
    val bookmarks: (bookId: Long) -> List<SavedMark> = { emptyList() },
    /** Snapshot at ribbon tap. null for book details or while this position is unavailable. */
    val capture: (bookId: Long, audio: Boolean) -> MarkCapture? = { _, _ -> null },
    val onOpenMark: ((bookId: Long, markId: String) -> Unit)? = null,
    val onRemoveMark: ((bookId: Long, markId: String) -> Unit)? = null,
    /** Null for a folder's recording, and until Pagehound has measured it. */
    val waveform: (itemId: String) -> WaveformRef? = { null },
    val waveforms: Waveforms = Waveforms.None,
    /** False while the shelf is being read again. What's drawn stays until it's known. */
    val resolved: Boolean = true,
    /** Pagehound's recordings, by our own id. */
    val recordings: Map<String, WaveformBook> = emptyMap(),
    val news: WaveformNews = WaveformNews.None,
    val canRetryWaveforms: Boolean = false,
    val onBook: ((bookId: Long) -> Unit)? = null,
    val onActivity: (() -> Unit)? = null,
    /** The voice while it's on, once a minute like everything else that's drawn of it. Its saved place moves every ten seconds. */
    val heard: VoiceNow? = null,
)

data class EditionUi(
    val library: String? = null,
    val libraryId: String? = library,
    val ebook: HostedFormat? = null,
    val recording: HostedFormat? = null,
    val textOnly: LibraryBook? = null,
    val audioOnly: LibraryBook? = null,
    val ebookSource: String? = null,
    val audioSource: String? = null,
    val ebookDownload: Boolean = true,
    val audioDownload: Boolean = true,
    val canListen: Boolean = true,
    val canEdit: Boolean = true,
    val canCollect: Boolean = true,
    val rating: Int? = null,
    val audioRating: Int? = null,
    val mixed: Boolean = false,
    val offerRating: Boolean = false,
    val onRatingShown: (() -> Unit)? = null,
    val places: Places? = null,
    val onPlaces: ((Places) -> Unit)? = null,
    val ready: Boolean? = null,
    val tied: Boolean? = null,
    val startAtPage: Boolean = false,
    val startAtAudio: Boolean = false,
    val startAtCurrent: Boolean = true,
    val alongStamp: String? = null,
    val preparation: AlongPreparation? = null,
    val conflict: ShelfTask? = null,
    val remote: RemoteAnalysisUi? = null,
    val alternatives: List<ShelfTask> = emptyList(),
    val replacements: List<ShelfTask> = emptyList(),
    val sharedPair: SharedPair? = null,
    val onSeparate: (() -> Unit)? = null,
    val progress: ProgressOptions? = null,
    val previousPage: ShelfTask? = null,
    val restoreOpenPage: (suspend () -> Boolean)? = null,
    val previousAudio: ShelfTask? = null,
    val removePreviousEpub: (suspend () -> Boolean)? = null,
)

enum class AlongStart { CURRENT, PAGE, AUDIO }

/** A foreground tap belongs to one login, edition pair, map and switching preference. */
data class AlongRequest(val pair: SharedPair, val login: String, val followRevision: Long, val places: Places, val recording: String) {
    fun proven(book: LibraryBook) = book.downloaded && book.audio?.itemId == recording && book.audio.proof == Proof.PROVEN
}
class AlongPreparation(val request: AlongRequest, val online: Boolean, val prepare: suspend () -> Boolean)

data class ShelfTask(val title: String, val detail: String? = null, val open: (() -> Unit)? = null,
    /** For work on a book. All of one book's belongs together. */
    val bookId: Long? = null)
fun ShelfTask(title: String, detail: String? = null, bookId: Long? = null, open: () -> Unit) = ShelfTask(title, detail, open, bookId)

enum class RequiredDownload { EBOOK, AUDIOBOOK }

data class RemoteAnalysisUi(
    val status: String,
    val percent: Int? = null,
    val detail: String? = null,
    val lastChecked: String? = null,
    val actions: List<JobAction> = emptyList(),
    val required: RequiredDownload? = null,
)

data class JobAction(
    val label: String,
    /** A shared stop or restart requires confirmation. */
    val confirm: Boolean = false,
    val run: () -> Unit,
)

data class SavedMark(val id: String, val audio: Boolean, val label: String, val available: Boolean = true, val pending: Boolean = false)
data class MarkCapture(val label: String, val hosted: Boolean, val audio: Boolean = false, val save: suspend () -> Boolean)

val LocalShelfUi = compositionLocalOf { ShelfUi() }
