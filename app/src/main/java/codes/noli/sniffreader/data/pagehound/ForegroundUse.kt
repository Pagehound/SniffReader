package codes.noli.sniffreader.data.pagehound

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** Only a real resume or input event can start a request. Keep the last tap of a
 * burst even if Wi-Fi is still waking up, without scheduling background retries. */
internal class ForegroundUse(
    scope: CoroutineScope,
    private val activation: () -> Any,
    current: suspend () -> PagehoundSession?,
    online: Flow<Boolean>,
    report: suspend (PagehoundSession) -> Unit,
) {
    private val events = Channel<Any>(Channel.CONFLATED)

    init {
        scope.launch {
            for (stamp in events) {
                try {
                    val login = current() ?: continue
                    if (stamp !== activation() || login.expired) continue
                    if (withTimeoutOrNull(15_000) { online.first { it } } != true) continue
                    if (!login.allows(current()) || stamp !== activation()) continue
                    report(login)
                    delay(10_000)
                } catch (_: IOException) {
                    // The next interaction can try again. Never block a page turn.
                    delay(1_000)
                }
            }
        }
    }

    fun signal() {
        events.trySend(activation())
    }
}
