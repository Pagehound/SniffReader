package codes.noli.sniffreader.data.account

import android.net.InetAddresses
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import codes.noli.sniffreader.log.SrLog
import codes.noli.sniffreader.data.pagehound.PagehoundClient
import codes.noli.sniffreader.data.pagehound.PagehoundSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Where her books are: a Calibre server, a folder, or nowhere when she only listens. [server] has no trailing slash, and
 * is empty without books. [deviceId] marks our own KOSync records; it goes away with the account.
 */
data class Account(val server: String, val username: String, val password: String, val deviceId: String, val tree: Tree? = null,
    /** Where this library was first, if its server has sent us to another address since. Its books and places are kept under that one. */
    val origin: String? = null,
    /** The key of the library, made when the first thing was connected. Null: an install from before it was saved. */
    val library: String? = null,
    /** A new one for every library. The books' account may come and go in it. */
    val libraryId: String? = null,
    /** Old source names identify files only. They never authorize a request in the new app. */
    val nativeOnly: Boolean = false,
    val binding: String? = null,
    val legacy: Boolean = false,
) {
    /** Her books are in a folder on the device. */
    val isFolder get() = tree != null
    /** A Calibre server. Whatever would ask one does nothing without it. */
    val hasServer get() = !nativeOnly && hasBooks && !isFolder
    /** False: she only listens. */
    val hasBooks get() = server.isNotEmpty() || binding != null
    /** Which server, and who there. CWA ignores case in usernames, so "Her" and "her" are one account. */
    val source get() = accountKey(origin ?: server, username)
    /** Every row in the database carries this one. It stays as long as anything is connected. */
    val key get() = library ?: source
    /** Folder names that don't show the server or username: for the ebooks, and for what belongs to the library. Often it's the same one. */
    val folder: String get() = hidden(source)
    val ownFolder: String get() = hidden(key)
    private fun hidden(name: String) = MessageDigest.getInstance("SHA-256").digest(name.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    override fun toString() = "Account($key)" // keeps the password out of logs
}

/**
 * The folder she chose. [uri] is the address Android gave us for it. [choice] goes up each time she chooses one, so work
 * for the folder before can tell that it's too late, even when she has gone back to that one.
 */
data class Tree(val uri: String, val name: String, val choice: Long)

/** What a folder has in place of a server. No address looks like it. Every folder is the same account, so she can change it and keep her places. */
private const val FOLDER = "folder"

/** What's saved about the library itself, next to the two accounts in the same file. So what belongs together is one write. */
internal object LibraryPrefs {
    val KEY = stringPreferencesKey("library.key")
    val ID = stringPreferencesKey("library.id")
    /** One side was signed out, and its rows and files may not all be gone yet. */
    val CLEANING_BOOKS = booleanPreferencesKey("library.cleaningBooks")
    val AUDIO_TREE = stringPreferencesKey("library.audioTree")
    val CLEANING_AUDIO = booleanPreferencesKey("library.cleaningAudio")

    fun idOf(p: Preferences) = p[ID] ?: p[AccountStore.DEVICE_ID]
    fun books(p: Preferences) = p[AccountStore.SERVER] != null
    fun audio(p: Preferences) = p[AbsAccountStore.SERVER] != null || p[AUDIO_TREE] != null

    /** Before an account is written: an install from before the key was saved gets the one it has always used. */
    fun keep(p: MutablePreferences) { if (p[KEY] == null) p[AccountStore.SERVER]?.let { p[KEY] = accountKey(p[AccountStore.ORIGIN] ?: it, p[AccountStore.USERNAME].orEmpty()); p[ID] = p[AccountStore.DEVICE_ID] ?: UUID.randomUUID().toString() } }
    /** And after it: the first thing that's connected makes one. */
    fun make(p: MutablePreferences) { keep(p); if (p[KEY] == null) { p[KEY] = "audio|${UUID.randomUUID()}"; p[ID] = UUID.randomUUID().toString() } }
    /** The last side is gone. */
    fun end(p: MutablePreferences) { if (!books(p) && !audio(p) && p[PagehoundClient.SESSION] == null) { p.remove(KEY); p.remove(ID); p.remove(CLEANING_BOOKS); p.remove(CLEANING_AUDIO) } }
}

/**
 * Keep the pre-upgrade database rows and file names intact. Only the account that confirmed
 * migration can reopen them. A folder grant belongs to the device, but a previous reader's
 * places, local edits and cached server originals must never travel with that grant.
 */
internal object LegacyOwner {
    private val OWNER = stringPreferencesKey("library.legacyOwner")

    private fun fingerprint(vararg fields: String): String {
        val bytes = fields.joinToString("") { "${it.length}:$it" }.toByteArray()
        return MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    }

    private fun PagehoundSession.identity() = fingerprint(server, instance, generation.toString(), userId)

    fun legacy(p: Preferences) = p[AccountStore.SERVER]?.let { it != FOLDER } == true || p[AbsAccountStore.SERVER] != null

    /** Called at the committed migration checkpoint, never from preview or token activation. */
    fun claim(p: MutablePreferences) {
        if (p[OWNER] != null || !legacy(p)) return
        val session = PagehoundClient.sessionOf(p) ?: return
        p[OWNER] = session.identity()
    }

    /** Null means the original namespace, including a v11 upgrade before the first confirmation. */
    fun isolatedKey(p: Preferences, session: PagehoundSession?): String? {
        val original = p[OWNER] ?: return null
        val active = session?.identity() ?: "guest"
        if (active == original) return null
        return "local|" + fingerprint(original, LibraryPrefs.idOf(p).orEmpty(), active)
    }

    fun mayRead(p: Preferences, key: String, session: PagehoundSession): Boolean {
        val active = PagehoundClient.sessionOf(p)
        if (p[OWNER] == null) return active == null || session.allows(active)
        return key == p[LibraryPrefs.KEY] && isolatedKey(p, session) == null && session.allows(active)
    }
}

/** The same with and without https: a server that gets it later is still the same one, with her places. */
internal fun accountKey(server: String, username: String) = "${server.replaceFirst("http://", "https://")}|${username.lowercase()}"

sealed interface Session {
    data object SignedOut : Session
    /** Folder grants and Pagehound logins can expire independently. */
    data class SignedIn(val account: Account, val expired: Boolean, val pagehoundLogin: String? = null,
                        val pagehoundExpired: Boolean = false) : Session
}

/** Encrypts the password at rest. */
interface SecretBox {
    fun seal(plain: String): String
    fun open(sealed: String): String
}

class KeystoreSecretBox : SecretBox {
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    }

    override fun seal(plain: String): String {
        val c = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    override fun open(sealed: String): String {
        val b = Base64.decode(sealed, Base64.NO_WRAP)
        val c = Cipher.getInstance(TRANSFORM).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, IV)) }
        return String(c.doFinal(b, IV, b.size - IV))
    }

    private companion object {
        const val ALIAS = "sniffreader.password"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV = 12
    }
}

class AccountStore(private val prefs: DataStore<Preferences>, private val box: SecretBox, val nativeOnly: Boolean = false) {
    private fun offline(p: Preferences): Session {
        val ph = PagehoundClient.sessionOf(p)
        val isolated = LegacyOwner.isolatedKey(p, ph)
        val old = p[SERVER]
        val folder = treeOf(p)
        val legacy = isolated == null && LegacyOwner.legacy(p)
        if (ph == null && !legacy && folder == null && p[LibraryPrefs.AUDIO_TREE] == null) return Session.SignedOut
        val account = if (isolated == null) {
            Account(old.orEmpty(), p[USERNAME].orEmpty(), "", p[DEVICE_ID].orEmpty(), folder,
                p[ORIGIN], p[LibraryPrefs.KEY], LibraryPrefs.idOf(p), nativeOnly = true, binding = ph?.binding,
                legacy = legacy)
        } else {
            // Use a distinct source too. Folder copies and covers live under source, not library.
            Account(if (folder != null) FOLDER else "", "", "", isolated, folder, origin = isolated,
                library = isolated, libraryId = isolated, nativeOnly = true, binding = ph?.binding)
        }
        return Session.SignedIn(account, folder != null && p[EXPIRED] == true, ph?.login, ph?.expired == true)
    }

    /** Keep the cache names, UUIDs, places and source identities, never the credentials. */
    suspend fun retireLogins() {
        prefs.edit { p ->
            LibraryPrefs.keep(p)
            if (nativeOnly) LegacyOwner.claim(p)
            p.remove(PASSWORD)
            p.remove(AbsAccountStore.PASSWORD)
            p.remove(AbsAccountStore.REFRESH)
            p.remove(AbsAccountStore.REFUSED)
            LibraryPrefs.end(p)
        }
    }

    suspend fun removeFolder(tree: Tree) {
        prefs.edit { p ->
            if (treeOf(p) == tree) {
                if (p[SERVER] == FOLDER) forget(p) else { p.remove(TREE); p.remove(TREE_NAME); p.remove(EXPIRED) }
                LibraryPrefs.end(p)
            }
        }
    }

    val session: Flow<Session> = prefs.data.map { p ->
        if (nativeOnly) return@map offline(p)
        val key = p[LibraryPrefs.KEY]; val id = LibraryPrefs.idOf(p)
        val server = p[SERVER] ?: return@map if (LibraryPrefs.audio(p)) Session.SignedIn(Account("", "", "", "", library = key, libraryId = id), expired = false) else Session.SignedOut
        treeOf(p)?.let { return@map Session.SignedIn(Account(server, "", "", p[DEVICE_ID].orEmpty(), it, library = key, libraryId = id), expired = p[EXPIRED] == true) }
        val password = passwordOf(p)
        Session.SignedIn(Account(server, p[USERNAME].orEmpty(), password.orEmpty(), p[DEVICE_ID].orEmpty(), origin = p[ORIGIN], library = key, libraryId = id),
            expired = password == null || p[EXPIRED] == true)
    }.distinctUntilChanged().flowOn(Dispatchers.IO) // The Keystore is slow.

    val audioFolder = prefs.data.map { p ->
        p[LibraryPrefs.AUDIO_TREE]?.let { Tree(it, p[AUDIO_NAME].orEmpty(), p[AUDIO_CHOICE] ?: 0L) }
    }.distinctUntilChanged()

    suspend fun chooseAudio(uri: String, name: String) {
        prefs.edit { p ->
            LibraryPrefs.make(p)
            p[LibraryPrefs.AUDIO_TREE] = uri
            p[AUDIO_NAME] = name
            p[AUDIO_CHOICE] = (p[AUDIO_CHOICE] ?: 0L) + 1
            if (treeOf(p)?.uri == uri) p[EXPIRED] = false
        }
    }

    /** Remember which grant to release even if the process dies in the middle of cleanup. */
    suspend fun forgetAudioFolder() {
        prefs.edit { p ->
            p[LibraryPrefs.AUDIO_TREE]?.let { p[REMOVING_AUDIO_FOLDER] = it }
            p.remove(LibraryPrefs.AUDIO_TREE)
            p.remove(AUDIO_NAME)
            LibraryPrefs.end(p)
        }
    }

    suspend fun retiringAudioFolder() = prefs.data.first()[REMOVING_AUDIO_FOLDER]
    suspend fun audioFolderCleaned() { prefs.edit { it.remove(REMOVING_AUDIO_FOLDER) } }

    private fun treeOf(p: Preferences) = if (p[SERVER] != FOLDER && (!nativeOnly || p[TREE] == null)) null else Tree(p[TREE].orEmpty(), p[TREE_NAME].orEmpty(), p[CHOICE] ?: 0)

    private fun passwordOf(p: Preferences): String? = try {
        box.open(p[PASSWORD].orEmpty())
    } catch (e: Exception) {
        SrLog.w("account", "can't read the saved password", e)
        null
    }

    suspend fun current(): Account? = (session.first() as? Session.SignedIn)?.account

    /** False for the same account after a sign-out: that made a new device id, and old work must not touch it. For work with the books. */
    suspend fun isCurrent(account: Account) = isAccount(prefs.data.first(), account)

    /** The same library, whatever has become of the books' account in it. For her own changes, and for work with the audiobooks. */
    suspend fun isSameLibrary(account: Account) = prefs.data.first().let {
        if (nativeOnly) (offline(it) as? Session.SignedIn)?.account?.let { a ->
            a.key == account.key && a.libraryId == account.libraryId && a.binding == account.binding
        } == true else (LibraryPrefs.books(it) || LibraryPrefs.audio(it)) && LibraryPrefs.idOf(it) == account.libraryId
    }

    /** Doesn't decrypt the password: a sync asks this for every book. What still talks to an old address of the same server is too late. */
    private fun isAccount(p: Preferences, account: Account) =
        if (nativeOnly) (offline(p) as? Session.SignedIn)?.account == account
        else if (!account.hasBooks) p[SERVER] == null && LibraryPrefs.audio(p) && LibraryPrefs.idOf(p) == account.libraryId
        else p[SERVER]?.let { accountKey(p[ORIGIN] ?: it, p[USERNAME].orEmpty()) } == account.source && p[DEVICE_ID] == account.deviceId && p[SERVER] == account.server

    /** Signing in again to the same account keeps its device id, so its own records still count as ours. */
    suspend fun save(server: String, username: String, password: String, origin: String? = null): Account {
        val old = current()
        val fresh = Account(server, username, password, "", origin = origin)
        val account = fresh.copy(deviceId = old?.takeIf { it.source == fresh.source }?.deviceId ?: UUID.randomUUID().toString())
        prefs.edit {
            LibraryPrefs.keep(it)
            it.remove(TREE); it.remove(TREE_NAME); if (origin == null) it.remove(ORIGIN) else it[ORIGIN] = origin
            it[SERVER] = server; it[USERNAME] = username; it[PASSWORD] = box.seal(password)
            it[DEVICE_ID] = account.deviceId; it[EXPIRED] = false
            LibraryPrefs.make(it)
        }
        return current()!!
    }

    /** Another folder keeps the device id and the key, and so everything she did. */
    suspend fun useFolder(uri: String, name: String) {
        prefs.edit {
            LibraryPrefs.keep(it)
            if (nativeOnly && it[SERVER] != null && it[SERVER] != FOLDER) {
                // A previously downloaded ebook still lives under its original folder hash.
                it[TREE] = uri; it[TREE_NAME] = name; it[CHOICE] = (it[CHOICE] ?: 0) + 1
                it[EXPIRED] = false
                return@edit
            }
            val same = it[SERVER] == FOLDER
            it.remove(ORIGIN); it[SERVER] = FOLDER; it[USERNAME] = ""; it.remove(PASSWORD); it[EXPIRED] = false
            it[TREE] = uri; it[TREE_NAME] = name; it[CHOICE] = (it[CHOICE] ?: 0) + 1
            if (!same || it[DEVICE_ID] == null) it[DEVICE_ID] = UUID.randomUUID().toString()
            LibraryPrefs.make(it)
        }
    }

    /** The same account, and for a folder still this very choice of it. */
    suspend fun isChosen(account: Account) = prefs.data.first().let { isAccount(it, account) && treeOf(it)?.choice == account.tree?.choice }

    /** The server refused this password, or the folder is gone. A late word about an older password or folder changes nothing. */
    suspend fun setExpired(account: Account) {
        prefs.edit { if (isAccount(it, account) && isWhatItSays(it, account)) it[EXPIRED] = true }
    }

    suspend fun setWorking(account: Account) {
        if (prefs.data.first()[EXPIRED] == true) prefs.edit { if (isAccount(it, account) && isWhatItSays(it, account)) it[EXPIRED] = false }
    }

    private fun isWhatItSays(p: Preferences, account: Account) = if (account.isFolder) treeOf(p)?.choice == account.tree?.choice else !nativeOnly && passwordOf(p) == account.password

    private fun forget(p: MutablePreferences) { listOf(SERVER, USERNAME, PASSWORD, DEVICE_ID, TREE, TREE_NAME, ORIGIN).forEach { p.remove(it) }; p.remove(EXPIRED) }

    /** Both sides, and the library with them. */
    suspend fun clear() { prefs.edit { forget(it); AbsAccountStore.forget(it); it.remove(LibraryPrefs.AUDIO_TREE); it.remove(AUDIO_NAME); LibraryPrefs.end(it) } }

    /** Only the books. The audiobooks and the library stay, and what's left of the books has to be cleaned up: see [isCleaning]. */
    suspend fun clearBooks() { prefs.edit { LibraryPrefs.keep(it); forget(it); it[LibraryPrefs.CLEANING_BOOKS] = true } }
    suspend fun isCleaning() = prefs.data.first()[LibraryPrefs.CLEANING_BOOKS] == true
    suspend fun cleaned() { prefs.edit { it.remove(LibraryPrefs.CLEANING_BOOKS) } }

    internal companion object {
        private val AUDIO_NAME = stringPreferencesKey("folder.audio.name")
        private val AUDIO_CHOICE = longPreferencesKey("folder.audio.choice")
        private val REMOVING_AUDIO_FOLDER = stringPreferencesKey("folder.audio.retiring")
        val SERVER = stringPreferencesKey("account.server")
        val USERNAME = stringPreferencesKey("account.username")
        val PASSWORD = stringPreferencesKey("account.password")
        val DEVICE_ID = stringPreferencesKey("account.deviceId")
        val EXPIRED = booleanPreferencesKey("account.expired")
        val ORIGIN = stringPreferencesKey("account.origin")
        val TREE = stringPreferencesKey("folder.tree")
        val TREE_NAME = stringPreferencesKey("folder.name")
        val CHOICE = longPreferencesKey("folder.choice") // Never starts over.
    }
}

/**
 * What she typed, tidied: "ebook.example.com/" becomes "https://ebook.example.com". Null when it can't be an address.
 * A name and password inside the address are dropped: the address is stored and shown as plain text.
 */
fun normalizeServer(input: String): String? = address(if ("://" in input) input.trim() else "https://${input.trim()}")

/**
 * The addresses to try for what she typed. Without "http://" or "https://" in front it's https, and only a server at
 * home gets a second try without: many have no https, and what's sent doesn't leave the house. Whether the name really
 * leads there has to be checked with [leadsHome].
 */
fun serverAddresses(input: String): List<String> {
    val first = normalizeServer(input) ?: return emptyList()
    return if ("://" !in input && isAtHome(first)) listOfNotNull(first, address("http://${input.trim()}")) else listOf(first)
}

/** Typed with http:// in front: what's sent there can be read on the way. */
fun isUnprotected(input: String): Boolean = normalizeServer(input)?.startsWith("http://") == true

private fun address(url: String) = url.toHttpUrlOrNull()?.newBuilder()?.username("")?.password("")?.query(null)?.fragment(null)?.build()?.toString()?.trimEnd('/')

/** An address that only works in the same network, or in a private one like Tailscale's. Looks nothing up. */
private fun isAtHome(server: String): Boolean {
    val host = server.toHttpUrlOrNull()?.host ?: return false
    if (InetAddresses.isNumericAddress(host)) return isPrivate(InetAddresses.parseNumericAddress(host))
    return '.' !in host || listOf(".local", ".lan", ".home", ".internal", ".home.arpa", ".localdomain", ".fritz.box").any(host::endsWith)
}

/** Where the name leads right now: only to private addresses? Asks the network, so not on the main thread. */
fun leadsHome(server: String): Boolean {
    val host = server.toHttpUrlOrNull()?.host ?: return false
    return try { InetAddress.getAllByName(host).let { it.isNotEmpty() && it.all(::isPrivate) } } catch (_: UnknownHostException) { false }
}

private fun isPrivate(a: InetAddress): Boolean {
    val b = a.address.map { it.toInt() and 0xff }
    return a.isSiteLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || b.size == 16 && b[0] and 0xfe == 0xfc || b.size == 4 && b[0] == 100 && b[1] in 64..127
}
