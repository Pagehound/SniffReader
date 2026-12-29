package codes.noli.sniffreader.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import codes.noli.sniffreader.data.remote.LoginLog
import kotlinx.coroutines.flow.first

/** Stays well below what CWA allows: 2 a minute, 20 a day. The count outlives a sign-out, because the server's does too. */
class WebLogins(private val prefs: DataStore<Preferences>, private val now: () -> Long = System::currentTimeMillis) : LoginLog {
    override suspend fun take(): Boolean {
        var may = false
        prefs.edit { p ->
            val t = now()
            val lately = p[LOGINS].orEmpty().split(',').mapNotNull(String::toLongOrNull).filter { it <= t && t - it < 24 * HOUR }
            may = lately.size < 20 && lately.count { t - it < 60_000 } < 2
            if (may) p[LOGINS] = (lately + t).joinToString(",")
        }
        return may
    }

    override suspend fun failed() { prefs.edit { it[FAILED] = now() } }
    override suspend fun failedLately() = prefs.data.first()[FAILED].let { it != null && now() - it in 0 until HOUR }
    override suspend fun mayNotEdit() { prefs.edit { it[REFUSED] = now() } }
    override suspend fun mayNotEditToday() = prefs.data.first()[REFUSED].let { it != null && now() - it in 0 until 24 * HOUR }
    override suspend fun forgetFailure() { prefs.edit { it.remove(FAILED); it.remove(REFUSED) } }

    private companion object {
        val LOGINS = stringPreferencesKey("web.logins")
        val FAILED = longPreferencesKey("web.failed")
        val REFUSED = longPreferencesKey("web.mayNotEdit")
        const val HOUR = 60 * 60_000L
    }
}
