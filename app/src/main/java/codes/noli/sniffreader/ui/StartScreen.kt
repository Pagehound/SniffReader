package codes.noli.sniffreader.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import codes.noli.sniffreader.R

/** Why the last try to choose a folder came to nothing. */
enum class FolderNote(val text: String) {
    NOT_CHOSEN("No folder was chosen. Android doesn't share the whole storage, a whole SD card or Download. A folder like Books works, or one inside Download."),
    NO_PICKER("This device has no folder picker."),
}

/** One account for both formats. Local books work without an account. */
@Composable
fun StartScreen(onSignIn: () -> Unit, onFolder: () -> Unit) =
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = Dim.margin), Alignment.Center) {
        Column(Modifier.widthIn(max = 500.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            if (this@BoxWithConstraints.maxHeight > 390.dp) Wordmark(Modifier.padding(bottom = if (this@BoxWithConstraints.maxHeight > 560.dp) 34.dp else 4.dp))
            SrButton("Sign in to Pagehound", onSignIn, Modifier.fillMaxWidth().heightIn(min = 72.dp), primary = true)
            SrButton("Open a folder", onFolder, Modifier.fillMaxWidth().heightIn(min = 72.dp))
            Label("Use ebooks and audiobooks on this device or an SD card without signing in.", Type.quiet)
        }
    }

@Composable
fun FolderSetupScreen(note: FolderNote?, onChoose: (books: Boolean, audio: Boolean) -> Unit, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        ScreenHeader("Open a folder", onBack)
        PagedColumn(Modifier.padding(horizontal = Dim.margin)) {
            Label("Choose what to include", Type.book, Modifier.withTheNext().padding(vertical = 16.dp))
            TaskRow(ShelfTask("Ebooks and audiobooks", "EPUB, MP3 and M4B") { onChoose(true, true) })
            TaskRow(ShelfTask("Ebooks only", "EPUB") { onChoose(true, false) })
            TaskRow(ShelfTask("Audiobooks only", "MP3 and M4B") { onChoose(false, true) })
            if (note != null) Label(note.text, Type.strong, Modifier.padding(top = 20.dp))
            Label("Subfolders are included. You can choose separate folders later in Settings.", Type.quiet, Modifier.padding(top = 18.dp))
        }
    }
}

@Composable
fun OpenLibrarySwitch(on: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier) =
    Row(modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
        Label("Look up genres and author photos at Open Library, by title and author", Type.quiet, Modifier.weight(1f))
        Choice(listOf(true to "On", false to "Off"), on, onChange)
    }

@Composable
fun Wordmark(modifier: Modifier = Modifier) = Row(modifier, verticalAlignment = Alignment.CenterVertically) {
    Image(painterResource(R.drawable.portrait), contentDescription = null, Modifier.size(92.dp).clip(RoundedCornerShape(20.dp)), colorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) }))
    Label("Sniff Reader", Type.screen.copy(fontSize = 44.sp, lineHeight = 52.sp), Modifier.padding(start = 16.dp))
}
