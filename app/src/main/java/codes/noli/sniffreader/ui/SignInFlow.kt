package codes.noli.sniffreader.ui

import codes.noli.sniffreader.data.pagehound.ConnectionReview
import codes.noli.sniffreader.data.pagehound.ImportChoice
import codes.noli.sniffreader.data.pagehound.PagehoundError
import codes.noli.sniffreader.data.pagehound.PagehoundLibrary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.IOException

enum class SignInStage { IDLE, CONNECTING }

data class SignInState(
    val server: String = "", val username: String = "", val stage: SignInStage = SignInStage.IDLE,
    val error: String? = null, val again: Boolean = false,
    val review: ConnectionReview? = null,
    val open: Boolean = false,
)

/** Retain a preview only for the lifetime of the confirmation screen. Passwords never enter UI state. */
class PagehoundSignIn(
    private val library: PagehoundLibrary,
    private val scope: CoroutineScope,
    private val connected: () -> Unit,
) {
    private val current = MutableStateFlow(SignInState())
    val state: StateFlow<SignInState> = current
    private var expiry: Job? = null

    fun start(server: String = "", username: String = "") {
        cancel()
        current.value = SignInState(server, username, again = server.isNotBlank(), open = true)
    }

    fun cancel() {
        expiry?.cancel()
        current.value.review?.let { scope.launch { library.discard(it) } }
        current.value = SignInState()
    }

    fun choose(id: String, choice: ImportChoice) {
        val review = current.value.review ?: return
        val plan = review.plan ?: return
        current.value = current.value.copy(review = review.copy(plan = plan.choose(id, choice)))
    }

    suspend fun submit(server: String, username: String, password: String) {
        if (current.value.stage != SignInStage.IDLE) return
        expiry?.cancel()
        val busy = current.value.copy(server = server, username = username, stage = SignInStage.CONNECTING, error = null, open = true)
        current.value = busy
        var preview = busy.review
        try {
            if (preview == null) {
                preview = library.preview(server, username, password)
                if (preview.plan != null) {
                    current.value = busy.copy(stage = SignInStage.IDLE, review = preview)
                    expiry = scope.launch {
                        delay(9 * 60_000L)
                        if (current.value.review?.session?.login == preview.session.login) {
                            current.value = busy.copy(stage = SignInStage.IDLE, review = null,
                                error = "Your review expired. Sign in again to compare your places.")
                            library.discard(preview)
                        }
                    }
                    return
                }
            }
            library.connect(preview)
            current.value = SignInState()
            connected()
        } catch (e: Exception) {
            preview?.let { library.discard(it) }
            if (e is CancellationException) throw e
            val message = when (e) {
                is PagehoundError -> e.message
                is IOException -> "Couldn’t reach Pagehound. Check the address and your connection."
                else -> "Couldn’t open this library. Your saved books are still here."
            }
            current.value = busy.copy(stage = SignInStage.IDLE, review = null, error = message)
        }
    }
}
