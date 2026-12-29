package codes.noli.sniffreader.data.account

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import codes.noli.sniffreader.log.SrLog
import codes.noli.sniffreader.data.pagehound.PagehoundClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import java.util.UUID

/** Her account on the Audiobookshelf server. It comes on top of the Calibre server or the folder. [id] is a new one after every sign-out. */
data class AbsAccount(val server: String, val username: String, val password: String, val id: String) {
    val key get() = accountKey(server, username)
    override fun toString() = "AbsAccount($key)" // keeps the password out of logs
}

/** [refused]: the server doesn't accept the password any more. Nothing asks it again until she signs in. */
data class AbsSession(val account: AbsAccount, val refused: Boolean)

class AbsAccountStore(private val prefs: DataStore<Preferences>, private val box: SecretBox, val nativeOnly: Boolean = false) {
    /** Identity for the player and old cache keys only. Authentication stays in PagehoundClient. */
    private fun cacheIdentity(p: Preferences): AbsAccount? {
        val ph = PagehoundClient.sessionOf(p)
        if (LegacyOwner.isolatedKey(p, ph) != null) {
            return ph?.let { AbsAccount(it.server, it.username, "", it.binding) }
        }
        val server = p[SERVER] ?: ph?.server ?: return null
        return AbsAccount(server, p[USERNAME] ?: ph?.username.orEmpty(), "", ph?.binding ?: p[ID].orEmpty())
    }
    /** Null: she has no audiobooks. */
    val session: Flow<AbsSession?> = prefs.data.map { p ->
        if (nativeOnly) return@map cacheIdentity(p)?.let { AbsSession(it, false) }
        val server = p[SERVER] ?: return@map null
        val password = open(p[PASSWORD])
        AbsSession(AbsAccount(server, p[USERNAME].orEmpty(), password.orEmpty(), p[ID].orEmpty()), refused = password == null || p[REFUSED] == true)
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    private fun open(sealed: String?): String? = try { sealed?.let(box::open) } catch (e: Exception) { SrLog.w("audio", "can't read what was saved", e); null }

    suspend fun current(): AbsAccount? = session.first()?.account
    suspend fun isCurrent(a: AbsAccount) = prefs.data.first().let { isIt(it, a) }
    private fun isIt(p: Preferences, a: AbsAccount) = if (nativeOnly) cacheIdentity(p) == a else p[ID] == a.id && p[SERVER] == a.server
    /** Also when the password can't be read any more: an empty one would only be refused, and counted. */
    suspend fun isRefused(a: AbsAccount) = prefs.data.first().let { !isIt(it, a) || (!nativeOnly && (it[REFUSED] == true || open(it[PASSWORD]) == null)) }

    /** Signing in again to the same account keeps its id, so everything stays. */
    suspend fun save(server: String, username: String, password: String, refresh: String): AbsAccount {
        val old = current()
        val fresh = AbsAccount(server, username, password, "")
        val account = fresh.copy(id = old?.takeIf { it.key == fresh.key }?.id ?: UUID.randomUUID().toString())
        prefs.edit { LibraryPrefs.make(it); it[SERVER] = server; it[USERNAME] = username; it[PASSWORD] = box.seal(password); it[REFRESH] = box.seal(refresh); it[ID] = account.id; it[REFUSED] = false }
        return account
    }

    /** It's replaced each time it's used. */
    suspend fun refresh(a: AbsAccount): String? = prefs.data.first().let { if (!nativeOnly && isIt(it, a)) open(it[REFRESH]) else null }
    suspend fun setRefresh(a: AbsAccount, token: String) { prefs.edit { if (isIt(it, a)) it[REFRESH] = box.seal(token) } }

    /** A late word about an older password changes nothing. */
    suspend fun setRefused(a: AbsAccount) { prefs.edit { if (!nativeOnly && isIt(it, a) && open(it[PASSWORD]) == a.password) it[REFUSED] = true } }

    /** The books stay. What's left of the audiobooks has to be cleaned up: see [isCleaning]. */
    suspend fun clear() { prefs.edit { LibraryPrefs.keep(it); forget(it); it[LibraryPrefs.CLEANING_AUDIO] = true } }
    suspend fun isCleaning() = prefs.data.first()[LibraryPrefs.CLEANING_AUDIO] == true
    suspend fun cleaned() { prefs.edit { it.remove(LibraryPrefs.CLEANING_AUDIO) } }

    internal companion object {
        fun forget(p: MutablePreferences) { listOf(SERVER, USERNAME, PASSWORD, REFRESH, ID).forEach { p.remove(it) }; p.remove(REFUSED) }
        val SERVER = stringPreferencesKey("audio.server")
        val USERNAME = stringPreferencesKey("audio.username")
        val PASSWORD = stringPreferencesKey("audio.password")
        val REFRESH = stringPreferencesKey("audio.refresh")
        val ID = stringPreferencesKey("audio.id")
        val REFUSED = booleanPreferencesKey("audio.refused")
    }
}
