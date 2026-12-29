package codes.noli.sniffreader.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import codes.noli.sniffreader.data.AudioFolderInfo
import codes.noli.sniffreader.data.Settings
import codes.noli.sniffreader.data.folder.FolderIssue
import codes.noli.sniffreader.domain.AutoAudio
import codes.noli.sniffreader.domain.AudioRules
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.AutoDownload

/** The privacy policy. Google Play wants a link to it in the app. */
const val PRIVACY = "https://github.com/Pagehound/SniffReader/blob/main/PRIVACY.md"

data class SettingsInfo(val server: String, val username: String, val version: String, val lastSync: String, val refreshAvailable: Boolean, val unsent: Boolean = false,
    /** The ebook folder, if selected. */
    val folder: String? = null,
    /** The files in it that can't be read, by path. */
    val unreadable: List<String> = emptyList(),
    val audioOnly: Boolean = false,
    val audioFolder: AudioFolderInfo? = null, val audioNote: FolderNote? = null,
    val onPower: (() -> Unit)? = null,
    val audioSize: () -> Long = { 0L }, val freeSpace: () -> Long = { 0L },
)

private enum class SettingsTab(val label: String) {
    LIBRARY("Library"), READING("Reading"), LISTENING("Listening"), ALONG("Read Along"), DEVICE("Device")
}

@Composable
fun SettingsScreen(
    info: SettingsInfo, settings: Settings, onChange: (Settings) -> Unit,
    onBack: () -> Unit, onSignOut: () -> Unit, onExportLogs: () -> Unit, confirmAtStart: Boolean = false, onChooseFolder: () -> Unit = {},
    /** Opens [PRIVACY]. False when there's no browser. */
    onPrivacy: () -> Boolean = { true },
    audioActions: AudioActions = AudioActions(),
    onConnect: (() -> Unit)? = null,
    onSync: (() -> Unit)? = null,
    onStopFolder: (() -> Unit)? = null,
    onReviewPlaces: (() -> Unit)? = null,
) {
    val shelf = LocalShelfUi.current
    val hosted = info.server.isNotBlank() && info.username.isNotBlank()
    var signOut by rememberSaveable(info.server, info.username) { mutableStateOf(confirmAtStart && hosted) }
    var stop by rememberSaveable(info.folder) { mutableStateOf(confirmAtStart && !hosted && info.folder != null) }
    var noBrowser by rememberSaveable { mutableStateOf(false) }
    val folder = info.audioFolder
    var stopAudio by rememberSaveable(folder?.name) { mutableStateOf(false) }
    val confirming = signOut || stop || stopAudio
    val dismiss = { signOut = false; stop = false; stopAudio = false }
    val tabs = SettingsTab.entries.filterNot { info.audioOnly && (it == SettingsTab.READING || it == SettingsTab.ALONG) }
    var tab by rememberSaveable(info.audioOnly) { mutableStateOf(SettingsTab.LIBRARY) }
    val listening = settings.listening
    androidx.activity.compose.BackHandler(enabled = confirming, onBack = dismiss)
    Column(Modifier.fillMaxSize()) {
        ScreenHeader("Settings", if (confirming) dismiss else onBack)
        if (stopAudio && folder != null) {
            PagedColumn(Modifier.padding(horizontal = Dim.margin)) {
                Label("Stop using the “${folder.name}” folder?", Type.book, lines = 3)
                Label("You’ll lose listening places and analysis for all folder audiobooks, including unavailable ones and those from earlier folders. Your files stay where they are." +
                    if (info.audioOnly && !hosted) " Your collections and library changes will also be removed." else " Your other books stay here.",
                    modifier = Modifier.padding(top = 12.dp))
                FlowRow(Modifier.padding(top = 16.dp), Arrangement.spacedBy(12.dp), Arrangement.spacedBy(12.dp)) {
                    SrButton("Keep folder", dismiss, primary = true)
                    SrButton("Stop using folder", { dismiss(); audioActions.onStopFolder() })
                }
            }
            return@Column
        }
        if (signOut || stop) {
            PagedColumn(Modifier.padding(horizontal = Dim.margin)) {
                Label(if (signOut) "Sign out of Pagehound?" else "Stop using this folder?", Type.book)
                Label(if (signOut) "This removes Pagehound downloads for ${info.username} from this device. Folder files stay where they are."
                    else "This removes the folder’s ebooks and saved places from Sniff Reader. Your files stay where they are.",
                    modifier = Modifier.padding(vertical = 12.dp))
                if (signOut && (info.unsent || shelf.pending > 0))
                    Label("Some changes haven’t reached Pagehound yet. Sync before signing out to keep them.", Type.strong)
                FlowRow(Modifier.padding(top = 14.dp), Arrangement.spacedBy(16.dp), Arrangement.spacedBy(12.dp)) {
                    SrButton(if (signOut) "Sign out" else "Stop using folder", if (signOut) onSignOut else onStopFolder ?: onSignOut)
                    SrButton("Cancel", dismiss)
                }
            }
            return@Column
        }
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = Dim.margin)) {
            val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            val across = when {
                maxWidth >= (tabs.size * 109).dp * scale -> tabs.size
                maxWidth >= 290.dp * scale -> 3
                else -> 2
            }
            PillTabs(tabs, tab, { it.label }, { tab = it }, Modifier.fillMaxWidth(), across)
        }
        // Each category owns its pager. Switching tabs always starts at the first control.
        key(tab) {
            PagedColumn(Modifier.padding(horizontal = Dim.margin)) {
                when (tab) {
                    SettingsTab.LIBRARY -> {
                        if (hosted) {
                            SettingHeading("Pagehound")
                            Preference(info.username, info.server.removePrefix("https://")) {
                                val reconnect = shelf.onSignInAgain
                                FlowRow(
                                    modifier = if (reconnect != null) Modifier.fillMaxWidth() else Modifier,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    if (reconnect != null) SrButton("Sign in again", reconnect, glyph = Glyph.RECONNECT)
                                    if (onSync != null) SrButton("Sync now", onSync, primary = true)
                                    SrButton("Sign out", { signOut = true }, glyph = Glyph.SIGN_OUT)
                                }
                            }
                            Label(listOfNotNull(shelf.lastSync?.let { "Last synced $it" } ?: info.lastSync,
                                if (shelf.pending > 0) "${shelf.pending} pending" else null).joinToString(" · "), Type.quiet)
                        } else if (onConnect != null || shelf.connectLabel != null) {
                            SettingHeading("Pagehound")
                            SrButton(shelf.connectLabel ?: "Connect to Pagehound", onConnect ?: shelf.onConnect, primary = true)
                        }
                        shelf.onReview?.let { TaskRow(ShelfTask("Review changes", open = it)) }
                        if (hosted && onReviewPlaces != null) TaskRow(ShelfTask("Review saved places", open = onReviewPlaces))
                        SettingHeading("Ebook folder")
                        if (info.folder == null) Preference("EPUB files", "On this device or SD card") {
                            SrButton("Add ebook folder", onChooseFolder)
                        } else {
                            Preference(info.folder, info.lastSync.takeUnless { hosted }) {
                                (shelf.onCheckFolder ?: onSync)?.let { check -> SrButton("Check ebooks", check) }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                SrButton("Change folder", onChooseFolder, margin = 16.dp)
                                if (onStopFolder != null || !hosted) SrButton("Stop using folder", { stop = true }, margin = 16.dp)
                            }
                            if (info.unreadable.isNotEmpty()) Preference(if (info.unreadable.size == 1) "1 unreadable file" else "${info.unreadable.size} unreadable files", names(info.unreadable)) {}
                        }
                        SettingHeading("Audiobook folder")
                        if (folder == null) Preference("MP3 and M4B files", "On this device or SD card") {
                            SrButton("Add audio folder", audioActions.onChooseFolder)
                        } else {
                            Preference(folder.name, folder.description()) { CheckAudioFolder(folder, audioActions) }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (folder.issue != FolderIssue.PERMISSION) SrButton("Change audio folder", audioActions.onChooseFolder, margin = 16.dp)
                                SrButton("Stop using audio folder", { stopAudio = true }, margin = 16.dp)
                            }
                            Label("Listening places for folder audiobooks stay on this device.", Type.quiet, Modifier.padding(top = 8.dp))
                        }
                        if (info.audioNote != null) Label(info.audioNote.text, Type.strong)
                    }
                    SettingsTab.READING -> {
                        SettingHeading("Pages")
                        Preference("Next page button") {
                            Choice(listOf(false to "Lower", true to "Upper"), settings.pageKeysReversed, { onChange(settings.copy(pageKeysReversed = it)) })
                        }
                        Preference("Chapter and percent at the bottom") {
                            Choice(listOf(true to "Show", false to "Hide"), settings.showFooter, { onChange(settings.copy(showFooter = it)) })
                        }
                        SettingHeading("Ebooks")
                        if (hosted && shelf.canDownloadEbooks) Preference("Automatic downloads", when (settings.autoDownload) {
                            AutoDownload.ALL -> "Download every new book."
                            AutoDownload.MY_SERIES -> "Download new books in series you have."
                            AutoDownload.OFF -> "Download only the books you choose."
                        }) {
                            Choice(listOf(AutoDownload.ALL to "All", AutoDownload.MY_SERIES to "My series", AutoDownload.OFF to "Off"),
                                settings.autoDownload, { onChange(settings.copy(autoDownload = it)) })
                        }
                        Preference("Pictures from the internet", "Allow ebooks to load images from websites.") {
                            Choice(listOf(true to "On", false to "Off"), settings.internetPictures, { onChange(settings.copy(internetPictures = it)) })
                        }
                    }
                    SettingsTab.LISTENING -> {
                        SettingHeading("Playback")
                        Preference("Skip back and forward") {
                            Choice(listOf(10 to "10 s", 15 to "15 s", 30 to "30 s"), listening.skip,
                                { onChange(settings.copy(listening = listening.copy(skip = it))) })
                        }
                        Preference("Side buttons", "During playback") {
                            Choice(listOf(false to "Turn pages", true to "Skip"), listening.buttonsSkip,
                                { onChange(settings.copy(listening = listening.copy(buttonsSkip = it))) })
                        }
                        if (info.onPower != null) Preference("While this device sleeps") {
                            Choice(listOf(true to "Keep playing", false to "Pause"), listening.asleep,
                                { onChange(settings.copy(listening = listening.copy(asleep = it))) })
                        }
                        if (!info.audioOnly) Preference("When I finish listening") {
                            Choice(listOf(true to "Mark as read", false to "Leave unchanged"), listening.finishes,
                                { onChange(settings.copy(listening = listening.copy(finishes = it))) })
                        }
                        if (hosted && shelf.canDownloadAudio) {
                            SettingHeading("Audiobooks")
                            Preference("Automatic downloads", when (listening.auto) {
                                AutoAudio.OFF -> "Choose downloads individually. Other books stream from Pagehound."
                                AutoAudio.HEARD -> "Download the book you’re listening to over Wi-Fi."
                                AutoAudio.MY_SERIES -> "Include other books in the same series over Wi-Fi."
                                AutoAudio.ALL -> "${AudioRules.size(info.audioSize())} total · ${AudioRules.size(info.freeSpace())} free"
                            }) {
                                Choice(listOf(AutoAudio.ALL to "All", AutoAudio.MY_SERIES to "My series", AutoAudio.HEARD to "What I listen to", AutoAudio.OFF to "Off"),
                                    listening.auto, { onChange(settings.copy(listening = listening.copy(auto = it))) }, padding = 14.dp)
                            }
                        }
                    }
                    SettingsTab.ALONG -> {
                        SettingHeading("Your place")
                        Preference("Page and audio", if (hosted) "For local pairs. For a Pagehound pair, choose in the book’s Editions."
                            else "Continue from the same place when you switch formats.") {
                            Choice(listOf(Places.TOGETHER to "Keep together", Places.ASK to "Ask me", Places.APART to "Keep apart"),
                                listening.places, { onChange(settings.copy(listening = listening.copy(places = it))) }, padding = 16.dp)
                        }
                        Preference("Mark the paragraph", "Show a line beside the paragraph being read aloud.") {
                            Choice(listOf(true to "On", false to "Off"), listening.marks,
                                { onChange(settings.copy(listening = listening.copy(marks = it))) })
                        }
                        SettingHeading("On-device analysis")
                        Preference("Analysis on battery", "Gentle runs for up to 4 minutes every 2 hours. Plug in to analyze the whole book.") {
                            Choice(listOf(false to "Off", true to "Gentle"), listening.analyzeOnBattery,
                                { onChange(settings.copy(listening = listening.copy(analyzeOnBattery = it))) })
                        }
                        if (hosted) Label("For paired Pagehound editions, open Read Along analysis on the book page.", Type.quiet)
                    }
                    SettingsTab.DEVICE -> {
                        when {
                            info.audioOnly -> SettingHeading("Screen and buttons")
                            info.refreshAvailable && info.onPower != null -> SettingHeading("Screen and power")
                            info.refreshAvailable -> SettingHeading("Screen")
                            info.onPower != null -> SettingHeading("Power")
                        }
                        if (info.audioOnly) Preference("Next page button") {
                            Choice(listOf(false to "Lower", true to "Upper"), settings.pageKeysReversed, { onChange(settings.copy(pageKeysReversed = it)) })
                        }
                        if (info.refreshAvailable) Preference("Clear the screen", "Remove shadows left by earlier pages.") {
                            Choice(listOf(1 to "Every page", 3 to "Every 3", 6 to "Every 6"), settings.refreshEvery, { onChange(settings.copy(refreshEvery = it)) })
                        }
                        if (info.onPower != null) Preference("Automatic shutdown", "Check when this device turns off during playback.") {
                            SrButton("Power settings", info.onPower, margin = 16.dp)
                        }
                        SettingHeading("Online lookups")
                        Preference("Genres and author photos", "Look up titles and authors at Open Library.") {
                            Choice(listOf(true to "On", false to "Off"), settings.openLibrary, { onChange(settings.copy(openLibrary = it)) })
                        }
                        SettingHeading("About")
                        Preference("Sniff Reader ${info.version}", if (noBrowser) PRIVACY.removePrefix("https://") else "Privacy opens in your browser.") {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                SrButton("Privacy", { noBrowser = !onPrivacy() }, margin = 16.dp)
                                SrButton("Export logs", onExportLogs, margin = 16.dp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingHeading(title: String) {
    val wide = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 540
    Label(title, if (wide) Type.book else Type.section,
        Modifier.withTheNext().padding(top = if (wide) 26.dp else 16.dp, bottom = 6.dp))
}

@Composable
private fun Preference(title: String, detail: String? = null, control: @Composable () -> Unit) {
    val wide = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 540
    FlowRow(Modifier.fillMaxWidth().padding(vertical = if (wide) 10.dp else 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.widthIn(min = 150.dp).weight(1f).padding(end = 16.dp)) {
            Label(title, Type.body)
            if (detail != null) Label(detail, Type.quiet, Modifier.padding(top = 3.dp))
        }
        control()
    }
}

@Composable
internal fun Setting(title: String, detail: String? = null, control: @Composable () -> Unit) =
    FlowRow(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(vertical = 4.dp), verticalArrangement = Arrangement.Center, itemVerticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.widthIn(min = 150.dp).weight(1f).padding(end = 16.dp)) {
            Label(title)
            if (detail != null) Label(detail, Type.quiet)
        }
        control()
    }

/** Three of them at most, so the page stays short. */
private fun names(files: List<String>) = files.take(3).joinToString(", ") { it.substringAfterLast('/') } + if (files.size > 3) " and ${files.size - 3} more" else ""
