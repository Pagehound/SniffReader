package codes.noli.sniffreader

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.core.content.FileProvider
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import codes.noli.sniffreader.domain.AnalysisAction
import codes.noli.sniffreader.domain.AnalysisTarget
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.Proof
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.log.SrLog
import codes.noli.sniffreader.reader.ReaderActivity
import codes.noli.sniffreader.ui.LocalPageKeys
import codes.noli.sniffreader.ui.LocalPageTurned
import codes.noli.sniffreader.ui.AudioState
import codes.noli.sniffreader.ui.MainActions
import codes.noli.sniffreader.ui.MainScreen
import codes.noli.sniffreader.reader.ReaderViewModel
import codes.noli.sniffreader.ui.MainViewModel
import codes.noli.sniffreader.ui.PRIVACY
import codes.noli.sniffreader.ui.SignInStage
import codes.noli.sniffreader.ui.SrTheme
import codes.noli.sniffreader.eink.pageStep
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private val pageKeys = MutableSharedFlow<Int>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val actions by lazy {
        MainActions(vm::connect, vm::signInAgain, ::chooseFolder, vm::cancelSignIn, vm::sync, vm::save, vm::signOut, ::exportLogs, ::showPrivacy, { reader.launch(ReaderActivity.intent(this, it)) }, { reader.launch(ReaderActivity.intent(this, it, listen = true)) },
            vm::getBook, vm::changeProgress, vm::remove, vm.collections, vm.details, vm.audio.copy(onChooseFolder = ::chooseAudioFolder, onAnalysis = { target, action ->
                vm.audio.onAnalysis(target, action)
                if (action == AnalysisAction.START || action == AnalysisAction.RESUME || action == AnalysisAction.RETRY) askForNotifications()
            }), onPrepareReset = vm::prepareReset, onConfirmImport = vm::confirm, onImportChoice = vm::choose, onPick = { text, audio ->
                vm.folderSelection = text to audio
                chooseFolder()
            }, onStopFolder = vm::stopFolder, onReadPair = { book, item, fromPlayer ->
                reader.launch(ReaderActivity.intent(this, book)
                    .putExtra(ReaderViewModel.RECORDING, item).putExtra(ReaderViewModel.FROM_PLAYER, fromPlayer))
            }, onAlong = { book, start, stamp ->
                reader.launch(ReaderActivity.intent(this, book, listen = true)
                    .putExtra(ReaderViewModel.ALONG, start.name).putExtra(ReaderViewModel.ALONG_STAMP, stamp))
            })
    }

    /** The player's page was asked for: by the reader, or from outside while the voice is on. */
    private var toLibrary by mutableStateOf(false)
    private var toListen by mutableStateOf<Long?>(null)
    private var toAnalysis by mutableStateOf<String?>(null)
    private var toAlong by mutableStateOf<Long?>(null)
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* Analysis works either way. */ }

    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            lifecycleScope.launch {
                if (vm.firstAnalysisPrompt()) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun look(intent: Intent) {
        if (intent.getBooleanExtra(LIBRARY, false)) {
            intent.removeExtra(LIBRARY)
            toListen = null
            toAlong = null
            toAnalysis = null
            toLibrary = true
            return
        }
        if (intent.hasExtra(ALONG) || intent.hasExtra(ANALYSIS) || intent.hasExtra(LISTEN)) toLibrary = false
        toAlong = intent.getLongExtra(ALONG, 0L).takeUnless { it == 0L }
        if (toAlong != null) {
            intent.removeExtra(ALONG)
            toAnalysis = null
            toListen = null
            return
        }
        intent.getStringExtra(ANALYSIS)?.let {
            intent.removeExtra(ANALYSIS)
            toAnalysis = it
            toListen = null
            return
        }
        val id = intent.getLongExtra(LISTEN, 0).takeIf { it != 0L } ?: return
        intent.removeExtra(LISTEN)
        toAnalysis = null
        toListen = if (id == PLAYING) vm.playing.value?.bookId else id
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); look(intent) }

    private val audioPicker = registerForActivityResult(PickFolder) { vm.useAudioFolder(it?.toString()) }
    private fun chooseAudioFolder() = try { audioPicker.launch(null) } catch (_: ActivityNotFoundException) { vm.audioFolderNote.value = codes.noli.sniffreader.ui.FolderNote.NO_PICKER }

    private val picker = registerForActivityResult(PickFolder) { vm.picked(it?.toString()) }

    private var finishedPlayer by mutableStateOf<Long?>(null)
    // A plain Read can become a read-along and finish the recording above the player.
    private val reader = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && vm.playing.value == null) {
            finishedPlayer = result.data?.getLongExtra(ReaderActivity.FINISHED_PLAYER, 0L)?.takeUnless { it == 0L }
        }
    }

    /** Only folders on the device itself: a cloud folder could download every book. */
    private object PickFolder : ActivityResultContracts.OpenDocumentTree() {
        override fun createIntent(context: Context, input: Uri?) = super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
    }

    private fun chooseFolder() = try { picker.launch(null) } catch (_: ActivityNotFoundException) { vm.noFolderPicker() }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen().setKeepOnScreenCondition { vm.state.value == null }
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) look(intent)
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.RESUMED) { vm.whileVisible() } }
        setContent {
            SrTheme {
                CompositionLocalProvider(LocalPageKeys provides pageKeys, LocalPageTurned provides { vm.eink.turned(vm.state.value?.settings?.refreshEvery ?: 1) }) {
                    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars)) {
                        val state = vm.state.collectAsStateWithLifecycle().value ?: return@Box
                        val signIn = vm.signIn.collectAsStateWithLifecycle().value
                        val running = vm.analyzing.collectAsStateWithLifecycle().value
                        val tracking = vm.tracking.collectAsStateWithLifecycle(false).value
                        LaunchedEffect(tracking) { if (tracking) askForNotifications() }
                        // Automatic analysis can start after she leaves the app, without tapping Analyze.
                        LaunchedEffect(state.library.books, state.settings.listening.places, running != null) {
                            if (state.settings.listening.places != Places.APART && (running != null || state.library.books.orEmpty().any {
                                it.hasText && it.downloaded && it.audio?.here == true && it.audio.proof == Proof.PROVEN &&
                                    (it.status == ReadStatus.READING || it.audio.status == ReadStatus.READING)
                            })) askForNotifications()
                        }
                        MainScreen(state, signIn, BuildConfig.VERSION_NAME, vm.refreshAvailable, actions, vm.folderNote.collectAsStateWithLifecycle().value,
                            AudioState(vm.playing.collectAsStateWithLifecycle().value, vm.audioAccount.collectAsStateWithLifecycle().value, signIn,
                                vm.asleep?.let { a -> { a.openSettings(this@MainActivity) } }, vm::room, vm::wayBack, toListen, { toListen = null }, vm::signInAgain, vm::cancelSignIn, vm::pageBefore,
                                vm::analysis, running, toAnalysis, { toAnalysis = null }, vm.downloading, vm::savedAudio, vm.audioFolder.collectAsStateWithLifecycle().value, vm.audioFolderNote.collectAsStateWithLifecycle().value,
                                openLibrary = toLibrary, onLibraryOpened = { toLibrary = false },
                                finishedPlayer = finishedPlayer, onFinishHandled = { finishedPlayer = null },
                                openAlong = toAlong, onAlongOpened = { toAlong = null }), (application as SniffReaderApp).container)
                        val books = state.library.books?.size?.takeIf { it > 0 && signIn.stage == SignInStage.IDLE }
                        LaunchedEffect(books != null) {
                            withFrameNanos {}
                            if (books != null) SrLog.perf("home.shown sinceProcessStart=${SystemClock.uptimeMillis() - Process.getStartUptimeMillis()}ms books=$books")
                        }
                    }
                }
            }
        }
    }

    /** Back from a book, or from another app: its shadows go. */
    override fun onResume() {
        super.onResume()
        vm.eink.changed(drawn = 250)
        (application as SniffReaderApp).container.foregroundUse.signal()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        (application as SniffReaderApp).container.foregroundUse.signal()
    }

    /** The page buttons turn library pages. Both edges are consumed, so no volume bar appears. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val by = event.pageStep(reader = false, ::onUserInteraction) ?: return super.dispatchKeyEvent(event)
        if (by != 0) {
            pageKeys.tryEmit(if (vm.state.value?.settings?.pageKeysReversed == true) -by else by)
        }
        return true
    }

    private fun showPrivacy() = try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY))); true } catch (_: ActivityNotFoundException) { false }

    private fun exportLogs() {
        val uris = SrLog.files().map { FileProvider.getUriForFile(this, "$packageName.files", it) }
        if (uris.isEmpty()) return
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).setType("text/plain")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Export logs"))
    }

    companion object {
        /** The player's page: for this book, or for what's being read to her right now. */
        fun listen(context: Context, bookId: Long = PLAYING): Intent =
            Intent(context, MainActivity::class.java).putExtra(LISTEN, bookId).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        fun analysis(context: Context, target: AnalysisTarget) = audiobook(context, target.itemId)
        fun audiobook(context: Context, itemId: String) = Intent(context, MainActivity::class.java)
            .putExtra(ANALYSIS, itemId)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        fun alongSetup(context: Context, bookId: Long) = Intent(context, MainActivity::class.java)
            .putExtra(ALONG, bookId)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        fun library(context: Context) = Intent(context, MainActivity::class.java)
            .putExtra(LIBRARY, true)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        private const val LIBRARY = "library"
        private const val ALONG = "alongSetup"
        private const val ANALYSIS = "analysis"
        private const val LISTEN = "listen"
        private const val PLAYING = Long.MIN_VALUE
    }
}
