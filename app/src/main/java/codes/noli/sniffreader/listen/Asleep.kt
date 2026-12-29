package codes.noli.sniffreader.listen

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.View
import codes.noli.sniffreader.log.SrLog

/** What goes on while the device sleeps. Stock Android leaves a player alone, so nothing has to be done there. */
interface Asleep {
    /** False: there's nothing to choose. */
    val choosable: Boolean
    /** The voice reads. */
    fun begin()
    fun end()
    /** The device's own page about sleeping and switching off. False when there's none. */
    fun openSettings(context: Context): Boolean = false
}

object AlwaysAwake : Asleep {
    override val choosable = false
    override fun begin() {}
    override fun end() {}
}

/**
 * Boox pauses every sound when it goes to sleep, and switches Bluetooth and Wi-Fi off. Its power settings have a switch
 * for each, and any app may ask for the same. So they're only on while the voice reads, and what
 * its owner has chosen there counts again afterwards. After a restart it counts anyway. Wi-Fi too, also for a recording
 * that's on the device: her phone should know where she is, and not only when she wakes this one up. Boox looks at it when
 * it goes to sleep. So Wi-Fi stays on until the next time, even if the voice stops before.
 */
class BooxAsleep private constructor(private val context: Context) : Asleep {
    override val choosable = true
    /** Kept on disk: if the app dies while the voice reads, the next start gives back what the owner chose. */
    private val prefs = context.getSharedPreferences("asleep", Context.MODE_PRIVATE)
    private var changed: Boolean
        get() = prefs.getBoolean("changed", false)
        set(value) { prefs.edit().putBoolean("changed", value).apply() }
    init { end() }

    private fun ask(what: String, timeout: Long) = context.sendBroadcast(Intent("onyx.action.pm.set.lowwork.$what.timeout").putExtra("args_timeout", timeout))

    override fun begin() {
        changed = true
        for (what in WHAT) ask(what, ON)
    }

    override fun end() {
        if (!changed) return
        changed = false
        for (what in WHAT) ask(what, own(what))
    }

    private fun own(what: String): Long = own(context, what) ?: OFF

    override fun openSettings(context: Context) = try { context.startActivity(Intent("onyx.settings.action.power").setPackage("com.onyx")); true } catch (e: ActivityNotFoundException) { SrLog.w("voice", "no power settings: ${e.message}"); false }

    companion object {
        private const val ON = 0L
        private const val OFF = -1L
        private val WHAT = listOf("audio", "bluetooth", "wifi")
        /** Null: this device doesn't have it. */
        private fun own(context: Context, what: String): Long? = try { Settings.System.getString(context.contentResolver, "low_work_${what}_timeout_key")?.toLongOrNull() } catch (_: SecurityException) { null }

        /** Only Boox adds refreshScreen to View, and not every Boox has these switches. */
        fun create(context: Context): Asleep = if (View::class.java.methods.any { it.name == "refreshScreen" } && own(context, "audio") != null) BooxAsleep(context) else AlwaysAwake
    }
}
