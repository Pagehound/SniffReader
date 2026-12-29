package codes.noli.sniffreader.ui

import codes.noli.sniffreader.data.LibraryRepository
import codes.noli.sniffreader.data.Recordings
import codes.noli.sniffreader.data.account.serverAddresses
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update


/** The sign-in form's behaviour, both the first time and when a password stops working. */
class SignInFlow(private val library: LibraryRepository) {
    private val _state = MutableStateFlow(SignInState())
    val state: StateFlow<SignInState> = _state

    fun startAgain(server: String, username: String) { _state.value = SignInState(server, username, again = true) }
    fun cancel() { _state.value = SignInState() }

    suspend fun connect(server: String, username: String, password: String) {
        if (_state.value.stage != SignInStage.IDLE) return
        _state.update { it.copy(server = server, username = username, stage = SignInStage.CONNECTING, error = null) }
        try {
            library.signIn(server, username, password)
            cancel() // The form closes. Home says the rest.
            library.sync()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SrLog.w("account", "sign-in failed: ${e.message}")
            // The form stays, with what she typed and the reason.
            _state.update { it.copy(stage = SignInStage.IDLE, error = explain(e, server)) }
        }
    }

    private fun explain(e: Exception, typed: String) = explainSignIn(e, typed, "There's no Calibre-Web library at that address.")
}

/** The same for audiobooks. */
class AudioSignInFlow(private val library: LibraryRepository, private val recordings: Recordings) {
    private val _state = MutableStateFlow(SignInState())
    val state: StateFlow<SignInState> = _state

    fun startAgain(server: String, username: String) { _state.value = SignInState(server, username, again = true) }
    fun cancel() { _state.value = SignInState() }

    suspend fun connect(server: String, username: String, password: String) {
        if (_state.value.stage != SignInStage.IDLE) return
        _state.update { it.copy(server = server, username = username, stage = SignInStage.CONNECTING, error = null) }
        try {
            library.addAudiobooks(server, username, password)
            cancel()
            if (library.hasBooks()) recordings.sync() else library.sync()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SrLog.w("audio", "sign-in failed: ${e.message}")
            _state.update { it.copy(stage = SignInStage.IDLE, error = explainSignIn(e, server, "There's no Audiobookshelf at that address.")) }
        }
    }
}

/** [nothing]: what to say when something else answers there. */
internal fun explainSignIn(e: Exception, typed: String, nothing: String) = when (e) {
    is ServerException.Unauthorized -> "The server didn't accept that username and password."
    is ServerException.Unreachable -> "That server can't be reached. Check the address and that Wi-Fi is on." +
            if ("://" in typed || serverAddresses(typed).size > 1 && !e.onlyHttps) "" else " If it has no https, put http:// in front."
    is ServerException.Elsewhere -> "That server wants to be reached at ${e.address}. Type that address instead."
    is ServerException.NoPasswordLogin -> "This server only has sign-in on a web page. Sniff Reader can't use that."
    is ServerException.BadStatus -> "The server has a problem right now (error ${e.code}). Try again in a few minutes."
    is ServerException.BadAnswer -> nothing
    else -> "Signing in didn't work. Restart the device and try again."
}
