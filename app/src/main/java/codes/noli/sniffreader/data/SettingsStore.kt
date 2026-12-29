package codes.noli.sniffreader.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import codes.noli.sniffreader.domain.AutoAudio
import codes.noli.sniffreader.domain.Places
import codes.noli.sniffreader.domain.AutoDownload
import codes.noli.sniffreader.domain.BookSort
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

enum class ReadingFont { LITERATA, ATKINSON, BOOK }
enum class Amount { SMALL, MEDIUM, LARGE }

/** How the text of every book looks. */
data class TextSettings(
    val font: ReadingFont = ReadingFont.LITERATA,
    /** An index into [SIZES]. */
    val size: Int = 3,
    val margins: Amount = Amount.MEDIUM,
    val spacing: Amount = Amount.MEDIUM,
    val justified: Boolean = true,
    val bold: Boolean = false,
) {
    val scale get() = SIZES[size.coerceIn(SIZES.indices)]

    companion object { val SIZES = listOf(.8, .9, 1.0, 1.1, 1.2, 1.3, 1.45, 1.6, 1.8, 2.0) }
}

/** How she listens, to every book. */
data class ListeningSettings(
    val places: Places = Places.TOGETHER,
    /** Hearing the end finishes the book too. */
    val finishes: Boolean = true,
    /** Seconds. */
    val skip: Int = 30,
    /** What the side buttons do while the voice is on: skip, or turn pages. */
    val buttonsSkip: Boolean = false,
    /** A bar beside the paragraph that's being read (off by default). */
    val marks: Boolean = false,
    val auto: AutoAudio = AutoAudio.OFF,
    /** The voice goes on while the device sleeps. Only asked where the device would pause it. */
    val asleep: Boolean = true,
    val speed: Float = 1f,
    /** Allow the light pass of read-along analysis between charges. */
    val analyzeOnBattery: Boolean = false,
) {
    companion object {
        val SPEEDS = listOf(.5f, .6f, .7f, .8f, .9f, 1f, 1.1f, 1.2f, 1.3f, 1.4f, 1.5f, 1.6f, 1.7f, 1.8f, 1.9f, 2f, 2.25f, 2.5f, 2.75f, 3f)
        /** The next one in this direction, or the same at the end. */
        fun step(speed: Float, by: Int): Float = SPEEDS[(SPEEDS.indexOfFirst { it >= speed - .01f }.coerceAtLeast(0) + by).coerceIn(SPEEDS.indices)]
    }
}

/** One set of settings, for every book. */
data class Settings(
    val bookSort: BookSort = BookSort.RECENT,
    /** Normally the lower button goes forward. */
    val pageKeysReversed: Boolean = false,
    val showFooter: Boolean = true,
    /** A full e-ink refresh after this many page turns. */
    val refreshEvery: Int = 3,
    val autoDownload: AutoDownload = AutoDownload.ALL,
    /** Genres and author photos come from Open Library. */
    val openLibrary: Boolean = false,
    /** Pictures a book only links to. Loading one tells its owner who reads what, and when. */
    val internetPictures: Boolean = false,
    val text: TextSettings = TextSettings(),
    val listening: ListeningSettings = ListeningSettings(),
    /** She has seen where to tap. */
    val guideSeen: Boolean = false,
)

class SettingsStore(private val prefs: DataStore<Preferences>) {
    val settings: Flow<Settings> = prefs.data.map(::read).distinctUntilChanged()

    private fun read(p: Preferences): Settings {
        val d = Settings()
        return Settings(
            bookSort = p.pick(SORT, d.bookSort),
            pageKeysReversed = p[KEYS] ?: d.pageKeysReversed,
            showFooter = p[FOOTER] ?: d.showFooter,
            refreshEvery = p[REFRESH] ?: d.refreshEvery,
            autoDownload = p.pick(AUTO, d.autoDownload),
            openLibrary = p[OPEN_LIBRARY] ?: d.openLibrary,
            internetPictures = p[INTERNET_PICTURES] ?: d.internetPictures,
            text = TextSettings(p.pick(FONT, d.text.font), p[SIZE] ?: d.text.size, p.pick(MARGINS, d.text.margins), p.pick(SPACING, d.text.spacing),
                p[JUSTIFIED] ?: d.text.justified, p[BOLD] ?: d.text.bold),
            listening = ListeningSettings(p.pick(PLACES, d.listening.places), p[FINISHES] ?: d.listening.finishes, p[SKIP] ?: d.listening.skip, p[BUTTONS_SKIP] ?: d.listening.buttonsSkip, p[MARKS] ?: d.listening.marks,
                p.pick(AUTO_AUDIO, d.listening.auto), p[ASLEEP] ?: d.listening.asleep, p[SPEED] ?: d.listening.speed,
                p[ANALYZE_ON_BATTERY] ?: d.listening.analyzeOnBattery),
            guideSeen = p[GUIDE] ?: d.guideSeen,
        )
    }

    private inline fun <reified T : Enum<T>> Preferences.pick(key: Preferences.Key<String>, otherwise: T): T =
        enumValues<T>().firstOrNull { it.name == this[key] } ?: otherwise

    suspend fun save(s: Settings) = update { s }

    /** Changes what's saved now, not what was on screen when she tapped. So two quick taps both count. */
    suspend fun update(change: (Settings) -> Settings) {
        prefs.edit {
            val s = change(read(it))
            it[SORT] = s.bookSort.name; it[KEYS] = s.pageKeysReversed; it[FOOTER] = s.showFooter; it[REFRESH] = s.refreshEvery; it[AUTO] = s.autoDownload.name; it[OPEN_LIBRARY] = s.openLibrary; it[INTERNET_PICTURES] = s.internetPictures
            it[FONT] = s.text.font.name; it[SIZE] = s.text.size; it[MARGINS] = s.text.margins.name; it[SPACING] = s.text.spacing.name
            it[JUSTIFIED] = s.text.justified; it[BOLD] = s.text.bold; it[GUIDE] = s.guideSeen
            it[PLACES] = s.listening.places.name; it[FINISHES] = s.listening.finishes; it[SKIP] = s.listening.skip; it[BUTTONS_SKIP] = s.listening.buttonsSkip; it[MARKS] = s.listening.marks
            it[AUTO_AUDIO] = s.listening.auto.name; it[ASLEEP] = s.listening.asleep; it[SPEED] = s.listening.speed
            it[ANALYZE_ON_BATTERY] = s.listening.analyzeOnBattery
        }
    }

    suspend fun autoDownload(): AutoDownload = settings.first().autoDownload
    suspend fun listening(): ListeningSettings = settings.first().listening
    suspend fun openLibrary(): Boolean = settings.first().openLibrary

    /** When it last listened to recordings beforehand on battery. Not a setting of hers. */
    suspend fun lastAhead(): Long = prefs.data.first()[LAST_AHEAD] ?: 0
    suspend fun setLastAhead(at: Long) { prefs.edit { it[LAST_AHEAD] = at } }

    /** Only ask once, when there's a pair to analyze. Declining doesn't stop the work. */
    suspend fun firstAnalysisPrompt(): Boolean {
        var first = false
        prefs.edit { if (it[ASKED_ANALYSIS] != true) { first = true; it[ASKED_ANALYSIS] = true } }
        return first
    }

    /** Signing out forgets which books she removed, so the setting starts over too. */
    suspend fun resetAutoDownload() { prefs.edit { it.remove(AUTO) } }
    suspend fun resetAutoAudio() { prefs.edit { it.remove(AUTO_AUDIO) } }

    private companion object {
        val ASKED_ANALYSIS = booleanPreferencesKey("listening.askedAnalysis")
        val LAST_AHEAD = longPreferencesKey("listening.lastAhead")
        val ANALYZE_ON_BATTERY = booleanPreferencesKey("listening.analyzeOnBattery")
        val SORT = stringPreferencesKey("home.sort")
        val KEYS = booleanPreferencesKey("reading.pageKeysReversed")
        val FOOTER = booleanPreferencesKey("reading.footer")
        val REFRESH = intPreferencesKey("reading.refreshEvery")
        val AUTO = stringPreferencesKey("library.autoDownload")
        val OPEN_LIBRARY = booleanPreferencesKey("library.openLibrary")
        val INTERNET_PICTURES = booleanPreferencesKey("reading.internetPictures")
        val FONT = stringPreferencesKey("text.font")
        val SIZE = intPreferencesKey("text.size")
        val MARGINS = stringPreferencesKey("text.margins")
        val SPACING = stringPreferencesKey("text.spacing")
        val JUSTIFIED = booleanPreferencesKey("text.justified")
        val BOLD = booleanPreferencesKey("text.bold")
        val GUIDE = booleanPreferencesKey("reading.guideSeen")
        val PLACES = stringPreferencesKey("audio.places")
        val FINISHES = booleanPreferencesKey("audio.finishes")
        val SKIP = intPreferencesKey("audio.skip")
        val BUTTONS_SKIP = booleanPreferencesKey("audio.buttonsSkip")
        val MARKS = booleanPreferencesKey("audio.marks")
        val AUTO_AUDIO = stringPreferencesKey("audio.auto")
        val ASLEEP = booleanPreferencesKey("audio.asleep")
        val SPEED = floatPreferencesKey("audio.speed")
    }
}
