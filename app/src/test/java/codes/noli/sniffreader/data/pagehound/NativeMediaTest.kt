package codes.noli.sniffreader.data.pagehound

import android.content.Context
import androidx.annotation.OptIn
import androidx.datastore.preferences.core.edit
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.DownloadResult
import codes.noli.sniffreader.data.Downloader
import codes.noli.sniffreader.data.FakeCwa
import codes.noli.sniffreader.data.Harness
import codes.noli.sniffreader.data.PlainBox
import codes.noli.sniffreader.data.account.AbsAccountStore
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.epub.Opf
import codes.noli.sniffreader.data.epub.partialMd5
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.remote.CwaClient
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.BookText
import codes.noli.sniffreader.domain.AutoAudio
import codes.noli.sniffreader.domain.AutoDownload
import codes.noli.sniffreader.domain.Choice
import codes.noli.sniffreader.listen.AudioResult
import codes.noli.sniffreader.listen.AudioStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class MediaIdentityTest {
    @Test fun `a short read is not a block boundary`() {
        val data = ByteArray(524_307) { (it % 251).toByte() }
        val short = object : ByteArrayInputStream(data) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 117))
        }
        val hash = NativeMedia.digest(data.size.toLong(), short)
        assertEquals("7b934e1e04e979d3d3835582dcb3569d41faf47647490c425aa9a767d01d2a2e", hash)
        assertEquals("69961920727ae73845a0187e7c83d468ae61856dcfc3a365a107439a58f72d3d", NativeMedia.generation(listOf(hash)))
        assertThrows(IOException::class.java) { NativeMedia.digest(data.size + 1L, data.inputStream()) }
        assertThrows(IOException::class.java) { NativeMedia.digest(data.size - 1L, data.inputStream()) }
    }
}

/** Real session, Room, range requests and Media3 cache with generated dev content. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class NativeMediaTest {
    private val h = Harness()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val accounts = AccountStore(h.accountData, PlainBox, nativeOnly = true)
    private val identities = AbsAccountStore(h.accountData, PlainBox, nativeOnly = true)
    private val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val tls = HandshakeCertificates.Builder().heldCertificate(certificate).addTrustedCertificate(certificate.certificate).build()
    private val http = OkHttpClient.Builder().sslSocketFactory(tls.sslSocketFactory(), tls.trustManager).build()
    private val client = PagehoundClient(http, h.accountData, PlainBox)
    private val media = NativeMedia(h.db, client, accounts, h.files)
    private val folder = File(h.root, "audio")
    private val sounds = AudioStore(context, folder, h.audio, h.absClient, accounts, identities, h.files, h.dao, h.queue) { AutoAudio.ALL }
        .also { it.native = media }
    private var validate: suspend (File) -> Boolean = { Opf.read(it).spine.isNotEmpty() }
    private val downloader = Downloader(h.dao, CwaClient(http), accounts, h.files, { validate(it) }, h.progress) { AutoDownload.OFF }
        .also { it.native = media }
    private val bookId = PAGEHOUND_IDS + 1
    private val audioId = -PAGEHOUND_IDS - 2
    private val epub = FakeCwa.epub(FakeCwa.Book(1, "Morning"))
    private val tracks = listOf(ByteArray(90_000) { it.toByte() }, ByteArray(120_000) { (it * 3).toByte() })
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private lateinit var account: Account
    private lateinit var session: PagehoundSession
    private lateinit var audio: PagehoundEntry
    private val server = MockWebServer()
    @Volatile private var override: (RecordedRequest) -> MockResponse? = { null }

    @Before fun setUp() = runBlocking {
        server.useHttps(tls.sslSocketFactory())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.target) {
                "/v1/info" -> MockResponse(200, body = """{"product":"Pagehound","version":1,"instance":"fixture","generation":1}""")
                "/v1/session" -> MockResponse(200, body = """{"username":"dev","userId":"u1","instance":"fixture","generation":1,"preview":true,"accessToken":"preview","download":true}""")
                "/v1/activate" -> MockResponse(200, body = """{"username":"dev","userId":"u1","instance":"fixture","generation":1,"accessToken":"synthetic","refreshToken":"refresh","download":true}""")
                else -> {
                    requests += request
                    if (request.headers["Authorization"] != "Bearer synthetic") MockResponse(403)
                    else override(request) ?: original(request)
                }
            }
        }
        server.start()
        session = client.signIn(server.url("/").toString(), "dev", "fixture")
        client.activate(session)
        account = accounts.current()!!
        audio = entry(audioId, true)
        h.db.pagehound().putEntries(listOf(entry(bookId, true), audio))
        h.dao.insertBook(BookEntity(account.key, bookId, "text", "Morning", "morning", "Ann", null, 1, choice = Choice.WANTED))
        // Joined recording: the display book id is deliberately the ebook's.
        h.audio.insert(RecordingEntity(account.key, audio.audioId, bookId, "Morning", "Ann", "Reader", null,
            "", null, null, null, 60.0, "", NativeMedia.files(audio), 1, 1, 1))
    }

    @After fun tearDown() {
        server.close()
        h.close()
    }

    private fun hash(bytes: ByteArray) = NativeMedia.digest(bytes.size.toLong(), bytes.inputStream())

    private fun entry(id: Long, allowed: Boolean, content: List<ByteArray> = if (id == bookId) listOf(epub) else tracks): PagehoundEntry {
        val item = if (id == bookId) "text" else "sound"
        val body = buildJsonObject {
            put("id", item)
            put("kind", if (id == bookId) "epub" else "audio")
            put("generation", NativeMedia.generation(content.map(::hash)))
            put("canDownload", allowed)
            put("tracks", buildJsonArray {
                content.forEachIndexed { i, bytes ->
                    add(buildJsonObject {
                        val path = when { allowed -> "/v1/files/$item/${i + 1}"; id == bookId -> ""; else -> "/v1/playback/$item/${i + 1}" }
                        put("path", path)
                        put("bytes", bytes.size)
                        put("sha256", hash(bytes))
                        put("seconds", 30.0)
                    })
                }
            })
        }
        return PagehoundEntry(session.binding, item, id, body.toString())
    }

    private fun original(r: RecordedRequest): MockResponse {
        val bytes = when (r.target) {
            "/v1/files/text/1" -> epub
            "/v1/files/sound/1", "/v1/playback/sound/1" -> tracks.first()
            "/v1/files/sound/2", "/v1/playback/sound/2" -> tracks.last()
            else -> return MockResponse(404)
        }
        val reply = MockResponse.Builder().addHeader("ETag", "\"${hash(bytes)}\"")
        val range = r.headers["Range"] ?: return reply.body(Buffer().write(bytes)).build()
        val from = range.substringAfter('=').substringBefore('-').toInt()
        val last = range.substringAfter('-').toInt()
        return reply.code(206).addHeader("Content-Range", "bytes $from-$last/${bytes.size}")
            .body(Buffer().write(bytes, from, last - from + 1)).build()
    }

    private suspend fun getBook() = downloader.download(account.key, bookId)
    private suspend fun recording() = h.audio.recording(account.key, audio.audioId)!!
    private suspend fun spec(index: Int, start: Long = 0, length: Long = -1): DataSpec {
        val file = AudioText.files(recording().files)[index]
        val at = sounds.place(identities.current(), audio.audioId, file)
        return DataSpec.Builder().setUri(at.uri).setKey(at.key).setPosition(start).setLength(length).build()
    }
    private fun read(spec: DataSpec, from: DataSource.Factory = sounds.source()): ByteArray =
        DataSourceInputStream(from.createDataSource(), spec).use { it.readBytes() }

    @Test fun `read along from an empty cache gets the ebook and map then streams just the requested audio range`() = runBlocking {
        fun joined(row: PagehoundEntry, mate: String) = row.copy(data = row.json.patch {
            put("pair", mate)
            put("pairRevision", 7)
            put("library", "dev")
            put("mapId", "good")
            put("follow", "together")
            put("followRevision", 1)
        }.toString())
        val text = joined(entry(bookId, true), "sound")
        h.db.pagehound().putEntries(listOf(text, joined(audio, "text")))
        val generation = text.json.str("generation")
        h.dao.upsertBooks(listOf(h.dao.book(account.key, bookId)!!.copy(lastModified = generation)))
        val manifest = tracks.mapIndexed { index, bytes ->
            """{"sha256":"${hash(bytes)}","bytes":${bytes.size},"offset":${index * 30},"seconds":30}"""
        }.joinToString()
        val response = """{"id":"good","version":1,"ebook":"text","audio":"sound",
            "ebookGeneration":"$generation","audioGeneration":"${audio.json.str("generation")}","tracks":[$manifest],
            "spine":[{"words":3,"sha256":"6899ee404683a14e8c2a03149860df25d67d34d9cd4dae7350cbe91e4b3976be"}],
            "anchors":[[500,0,0,0],[1000,1,0,0],[30000,2,0,0]],"gaps":[[0,500],[1001,30000],[30001,60000]]}"""
        override = { if (it.target == "/v1/maps/good") MockResponse(200, body = response) else null }
        fun maps() = NativeMaps(h.db, client, accounts, h.files, { BookText(listOf("one two three")) },
            sounds::verifiedNative, sounds::nativeStamp)
        val live = maps()
        assertEquals(DownloadResult.READY, getBook())
        assertTrue(live.prepare(account, bookId))
        val stream = recording()
        val match = live.match(account, stream)!!
        assertEquals(DownloadState.ABSENT, stream.audio)
        assertEquals(listOf("/v1/files/text/1", "/v1/maps/good"), requests.map { it.target })
        assertArrayEquals(tracks[1].copyOfRange(17, 81), read(spec(1, 17, 64)))
        assertEquals("/v1/playback/sound/2", requests.last().target)
        assertEquals("bytes=17-80", requests.last().headers["Range"])
        sounds.get(audio.audioId)
        assertEquals(AudioResult.READY, sounds.download(account.key))
        requests.clear()
        override = { MockResponse(503) }
        assertTrue(live.still(account, stream, match))
        assertTrue(maps().prepare(account, bookId))
        assertArrayEquals(tracks.first(), read(spec(0)))
        assertTrue(requests.isEmpty())
    }

    @Test fun `the worker resumes an interrupted ebook and publishes a verified original once`() = runBlocking {
        val part = h.files.part(account, bookId)
        part.writeBytes(epub.copyOf(123))
        assertEquals(DownloadResult.READY, getBook())
        val request = requests.single()
        assertEquals("bytes=123-${epub.lastIndex}", request.headers["Range"])
        assertEquals("\"${hash(epub)}\"", request.headers["If-Range"])
        val row = h.dao.book(account.key, bookId)!!
        assertEquals(DownloadState.READY, row.downloadState)
        assertArrayEquals(epub, File(row.epubFile!!).readBytes())
        assertEquals(partialMd5(h.files.epub(account, bookId)), row.partialMd5)
        assertFalse(part.exists())
        assertEquals(DownloadResult.READY, getBook())
        assertEquals(1, requests.size)
        assertTrue(h.cwa.requests.isEmpty())
    }

    @Test fun `reject weak validator and damaged prefix before the publication validator`() = runBlocking {
        val part = h.files.part(account, bookId)
        part.writeBytes(ByteArray(57))
        override = { MockResponse.Builder().addHeader("ETag", "W/\"${hash(epub)}\"").body(Buffer().write(epub)).build() }
        assertEquals(DownloadResult.RETRY, getBook())
        assertEquals(57L, part.length())
        override = { null }
        validate = { error("Corruption must be caught before opening") }
        assertEquals(DownloadResult.RETRY, getBook())
        assertFalse(part.exists())
        validate = { false }
        assertEquals(DownloadResult.FAILED, getBook())
        assertNull(h.dao.book(account.key, bookId)!!.epubFile)
        assertFalse(h.files.epub(account, bookId).exists())
    }

    @Test fun `a replaced ebook cannot be installed by its old worker`() = runBlocking {
        validate = {
            h.db.pagehound().putEntries(listOf(entry(bookId, true, listOf(epub.reversedArray()))))
            true
        }
        assertEquals(DownloadResult.DROPPED, getBook())
        assertFalse(h.files.epub(account, bookId).exists())
        assertFalse(h.files.part(account, bookId).exists())
        assertNull(h.dao.book(account.key, bookId)!!.epubFile)
    }

    @Test fun `a server that ignores ranges replaces the saved prefix`() = runBlocking {
        h.files.part(account, bookId).writeBytes(ByteArray(17))
        override = { MockResponse.Builder().addHeader("ETag", "\"${hash(epub)}\"").body(Buffer().write(epub)).build() }
        assertEquals(DownloadResult.READY, getBook())
        assertArrayEquals(epub, h.files.epub(account, bookId).readBytes())
    }

    @Test fun `two tracks resume independently and play offline with no read through`() = runBlocking {
        sounds.get(audio.audioId)
        override = { if (it.target.endsWith("/2")) MockResponse(503) else null }
        assertEquals(AudioResult.RETRY, sounds.download(account.key))
        assertEquals(tracks.first().size.toLong(), sounds.saved(account.key, audio.audioId)!!.saved)
        override = { null }
        assertEquals(AudioResult.READY, sounds.download(account.key))
        assertEquals(1, requests.count { it.target.endsWith("/1") })
        val r = recording()
        assertEquals(DownloadState.READY, r.audio)
        val stamp = sounds.verifiedNative(r)
        assertNotNull(stamp)
        assertEquals(stamp, h.db.pagehound().local(session.binding, NativeMedia.receiptKey(r.itemId))?.json?.str("stamp"))
        h.accountData.edit { it[PagehoundClient.SESSION] = Json.encodeToString(session.copy(expired = true)) }
        requests.clear()
        assertArrayEquals(tracks[1], read(spec(1)))
        assertArrayEquals(tracks[0], read(spec(0), sounds.here()))
        val end = tracks[0].size.toLong()
        val tail = tracks[0].takeLast(17).toByteArray()
        assertArrayEquals(tail, read(spec(0, end - 17), sounds.here()))
        assertArrayEquals(tail, read(spec(0, end - 17, 64)))
        assertArrayEquals(ByteArray(0), read(spec(0, end), sounds.here()))
        val pastEnd = spec(0, end + 1)
        assertThrows(IOException::class.java) { read(pastEnd, sounds.here()) }
        assertEquals(stamp, sounds.nativeStamp(r))
        assertTrue(requests.isEmpty())
        sounds.clearNative(session.binding)
        assertNull(sounds.nativeStamp(r))
        val missing = spec(0)
        assertThrows(IOException::class.java) { read(missing, sounds.here()) }
        assertTrue(requests.isEmpty())
    }

    @Test fun `the right length and tag do not excuse corrupt bytes in an audio track`() = runBlocking {
        sounds.get(audio.audioId)
        override = {
            if (it.target.endsWith("/1")) MockResponse.Builder().addHeader("ETag", "\"${hash(tracks[0])}\"")
                .body(Buffer().write(tracks[0].reversedArray())).build() else null
        }
        assertEquals(AudioResult.RETRY, sounds.download(account.key))
        assertEquals(DownloadState.WAITING, recording().audio)
        assertNull(sounds.verifiedNative(recording()))
        override = { null }
        assertEquals(AudioResult.READY, sounds.download(account.key))
        assertEquals(2, requests.count { it.target.endsWith("/1") })
        assertEquals(1, requests.count { it.target.endsWith("/2") })
    }

    @Test fun `session loss blocks an old worker even if the snapshot still allows downloads`() = runBlocking {
        val spec = spec(0)
        h.accountData.edit { it[PagehoundClient.SESSION] = Json.encodeToString(session.copy(download = false)) }
        assertEquals(DownloadResult.DROPPED, getBook())
        assertEquals(AudioResult.DROPPED, sounds.download(account.key))
        sounds.readAhead(audio.audioId, 0.0)
        assertTrue(requests.isEmpty())
        assertArrayEquals(tracks[0], read(spec))
        assertEquals("/v1/playback/sound/1", requests.single().target)
        h.accountData.edit { it[PagehoundClient.SESSION] = Json.encodeToString(session.copy(binding = "other")) }
        assertThrows(IOException::class.java) { read(spec) }
        assertEquals(DownloadResult.DROPPED, getBook())
        assertEquals(1, requests.size)
        assertFalse(folder.exists())
    }

    @Test fun `streaming grant uses authorized byte ranges without creating a cache`() = runBlocking {
        h.db.pagehound().putEntries(listOf(entry(bookId, false), entry(audioId, false)))
        assertEquals(DownloadResult.DROPPED, getBook())
        sounds.get(audio.audioId)
        sounds.apply()
        sounds.readAhead(audio.audioId, 30.0)
        assertEquals(0, h.queue.audio)
        assertNull(sounds.saved(account.key, audio.audioId))
        val range = spec(1, 17, 64)
        for (source in listOf(sounds.source(), sounds.ear())) {
            assertArrayEquals(tracks[1].copyOfRange(17, 81), read(range, source))
        }
        assertEquals(listOf("/v1/playback/sound/2", "/v1/playback/sound/2"), requests.map { it.target })
        assertTrue(requests.all { it.headers["Range"] == "bytes=17-80" && it.headers["Cache-Control"] == "no-store" })
        assertThrows(IOException::class.java) { read(range, sounds.here()) }
        assertFalse(folder.exists())
    }

    @Test fun `a live playlist bypasses old cached bytes after losing permission and rejects replaced tracks`() = runBlocking {
        sounds.get(audio.audioId)
        assertEquals(AudioResult.READY, sounds.download(account.key))
        val spec = spec(0)
        requests.clear()
        h.db.pagehound().putEntries(listOf(entry(audioId, false)))
        assertArrayEquals(tracks[0], read(spec))
        assertEquals("/v1/playback/sound/1", requests.single().target)
        sounds.tidy(account.key)
        assertEquals(DownloadState.ABSENT, recording().audio)
        h.db.pagehound().putEntries(listOf(entry(audioId, true, tracks.reversed())))
        assertThrows(IOException::class.java) { read(spec) }
        assertEquals(1, requests.size)
    }
}
