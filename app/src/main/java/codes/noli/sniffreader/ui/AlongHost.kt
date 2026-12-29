package codes.noli.sniffreader.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import codes.noli.sniffreader.domain.LibraryBook
import java.io.IOException
import kotlinx.coroutines.CancellationException

private class Opening(val id: Long, val request: AlongRequest)

/** One foreground action across Home, book, player and reader. Never replay a tap on restore. */
@Composable
internal fun AlongHost(
    shelf: ShelfUi, book: (Long) -> LibraryBook?, screen: Any?, content: @Composable () -> Unit,
) {
    var opening by remember(screen) { mutableStateOf<Opening?>(null) }
    val ui = shelf.copy(onPrepareAlong = { id, request -> opening = Opening(id, request) })
    CompositionLocalProvider(LocalShelfUi provides ui) {
        Box {
            BehindSheet(opening != null, content)
            opening?.let { tap ->
                key(tap) {
                    val current = book(tap.id)
                    val info = ui.edition(tap.id)
                    val prepare = info.preparation
                    val close = { opening = null }
                    if (current == null || prepare?.request != tap.request || info.conflict != null || !info.canListen) {
                        SideEffect(close)
                    } else {
                        LifecycleEventEffect(Lifecycle.Event.ON_PAUSE, onEvent = close)
                        PrepareAlong(current, info, prepare, close, { opening = Opening(tap.id, tap.request) })
                    }
                }
            }
        }
    }
}

@Composable
private fun PrepareAlong(
    book: LibraryBook, info: EditionUi, preparation: AlongPreparation, close: () -> Unit, retry: () -> Unit,
) {
    val shelf = LocalShelfUi.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var done by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf(false) }
    val ready = info.ready == true && preparation.request.proven(book) && (book.audio?.here == true || preparation.online)
    LaunchedEffect(Unit) {
        if (ready) done = true
        else if (preparation.online) {
            done = try {
                preparation.prepare()
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                false
            } catch (_: IllegalStateException) {
                false
            }
            failed = !done
        } else failed = true
    }
    // Room publishes the EPUB, recording proof and available start positions separately.
    // Use the updated consent stamp and choices, never the snapshot that started the transfer.
    LaunchedEffect(done, ready) {
        if (done && !failed) {
            if (!ready) {
                kotlinx.coroutines.delay(10_000)
                failed = true
            } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                launchAlong(book, info, shelf.copy(onPrepareAlong = null, onReadAlong = { id, start ->
                    close()
                    shelf.onReadAlong?.invoke(id, start)
                }), setup = { failed = true }) { ask = true }
            }
        }
    }
    if (ask && ready) AlongSheet(book, info, close)
    else PageSheet("Read along", close) {
        Label(book.title, Type.book, lines = 2)
        val message = when {
            !preparation.online && !ready -> if (book.audio?.here == true) "Connect to get the ebook and timings."
                else "Connect to stream the audiobook. You can download it for offline use."
            failed -> "Couldn’t open this match. Check the connection and available storage."
            !book.downloaded -> "Getting the ebook…"
            else -> "Checking narration timings…"
        }
        Label(message, Type.body, Modifier.padding(vertical = 16.dp))
        if (failed || ask && !ready) SrButton("Try again", retry, primary = true, enabled = preparation.online)
    }
}
