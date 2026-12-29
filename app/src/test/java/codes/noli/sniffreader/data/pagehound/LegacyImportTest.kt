package codes.noli.sniffreader.data.pagehound

import androidx.datastore.preferences.core.edit
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.data.Harness
import codes.noli.sniffreader.data.PlainBox
import codes.noli.sniffreader.data.account.Account
import codes.noli.sniffreader.data.account.AccountStore
import codes.noli.sniffreader.data.account.Tree
import codes.noli.sniffreader.data.epub.partialMd5
import codes.noli.sniffreader.data.local.BookEntity
import codes.noli.sniffreader.data.local.CollectionBookEntity
import codes.noli.sniffreader.data.local.CollectionEntity
import codes.noli.sniffreader.data.local.DownloadState
import codes.noli.sniffreader.data.local.FileEntity
import codes.noli.sniffreader.data.local.ListeningStateEntity
import codes.noli.sniffreader.data.local.ReadingStateEntity
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.data.local.ServerCopy
import codes.noli.sniffreader.data.local.Unsent
import codes.noli.sniffreader.domain.AudioFile
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.ReadStatus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** No login, download or network request. ZIPs, library, recording and both users exist only in this test. */
@RunWith(AndroidJUnit4::class)
class LegacyImportTest {
    private val h = Harness()
    private val http = OkHttpClient.Builder().addInterceptor { error("Migration must be offline") }.build()
    private val client = PagehoundClient(http, h.accountData, PlainBox)
    private val store = PagehoundStore(h.db, client)
    private val importer = LegacyImport(h.db, h.files, store)
    private val account = Account("https://old.invalid", "dev", "never-persist-this", "reader", libraryId = "local",
        nativeOnly = true, legacy = true)
    private val key = account.key
    private val session = PagehoundSession("https://new.invalid", "dev", "dev-id", "instance", 1, "binding",
        download = true, analyze = false, manage = false, metadata = false)
    private val content = ebook("before")
    private val tracks = listOf(byteArrayOf(1, 3, 5), byteArrayOf(2, 4, 6))
    private val raw = ServerCopy("/body/DocFragment[3]/body/p[2]/text().4", .71, 10, "KO")
    private val baseline = ReadingStateEntity(key, 5, lastServer = raw, status = ReadStatus.READING, totalProgression = .71)
    private val remoteBook = item("text", "epub", listOf(content))
    private val remoteAudio = item("voice", "audio", tracks)

    @After fun close() = h.close()

    private fun ebook(metadata: String): ByteArray = ByteArrayOutputStream().also { buffer ->
        ZipOutputStream(buffer).use { zip ->
            fun entry(path: String, text: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="Text/book.opf"/></rootfiles></container>""")
            entry("Text/book.opf", """<package><metadata><title>$metadata</title></metadata><manifest>
                <item id="a" media-type="application/xhtml+xml" href="first.xhtml"/>
                <item id="skip" media-type="application/xhtml+xml" href="notes.xhtml"/>
                <item id="b" media-type="application/xhtml+xml" href="last.xhtml"/>
                </manifest><spine><itemref idref="a"/><itemref idref="skip" linear="no"/><itemref idref="b"/></spine></package>""")
            entry("Text/first.xhtml", "<html><body><p>One two</p></body></html>")
            entry("Text/notes.xhtml", "<html><body><p>Words outside the reading order</p></body></html>")
            entry("Text/last.xhtml", "<html><body><p>Three four</p><p>Red fox sleeps.</p></body></html>")
        }
    }.toByteArray()

    private fun item(id: String, kind: String, parts: List<ByteArray>): JsonObject {
        val hashes = parts.map { NativeMedia.digest(it.size.toLong(), it.inputStream()) }
        return buildJsonObject {
            put("id", id)
            put("kind", kind)
            put("library", "lib")
            put("title", "Same name")
            put("generation", NativeMedia.generation(hashes))
            put("tracks", JsonArray(parts.mapIndexed { i, bytes ->
                buildJsonObject {
                    put("path", "/v1/files/$id/$i")
                    put("sha256", hashes[i])
                    put("bytes", bytes.size)
                    put("seconds", if (kind == "epub") 0 else 10)
                }
            }))
            put("place", jsonObject("""{"revision":0,"seconds":0,"finished":false,"updated":0,"spine":0,"paragraph":0,"anchor":null}"""))
            put("pairRevision", 4)
            put("follow", "together")
            put("mapId", "ready")
        }
    }

    private fun catalog(vararg items: JsonObject) =
        PagehoundCatalog("snapshot", listOf(jsonObject("""{"id":"lib","name":"Synthetic"}""")), items.toList(), account = session)

    private suspend fun addBook(state: ReadingStateEntity = baseline, id: Long = state.bookId): BookEntity {
        val file = h.files.epub(account, id).apply { writeBytes(content) }
        val book = BookEntity(key, id, "legacy", "Same name", "same name", "Author", null, 1,
            epubFile = file.path, partialMd5 = partialMd5(file), downloadState = DownloadState.READY)
        h.dao.insertBook(book)
        h.dao.upsertState(state.copy(bookId = id))
        return book
    }

    private suspend fun addAudio(id: String = "abs-item"): RecordingEntity {
        val files = AudioText.files(tracks.mapIndexed { i, track -> AudioFile("ino-$i", 10.0, track.size.toLong(), 10.0 * i) })
        val recording = RecordingEntity(key, id, -1, "Same name", "Author", "Reader", null, "", null, null, null,
            20.0, "", files, 0, 0, 0, audio = DownloadState.READY)
        h.audio.insert(recording)
        h.audio.upsertState(ListeningStateEntity(key, id, seconds = 13.25, status = ReadStatus.READING, dirty = true))
        importer.audioTrack = { _, i -> tracks[i].inputStream() }
        return recording
    }

    private suspend fun install(catalog: PagehoundCatalog) {
        h.accountData.edit { it[PagehoundClient.SESSION] = Json.encodeToString(session) }
        store.install(session, catalog) { entries ->
            for (entry in entries.filter { it.kind == "epub" }) {
                h.dao.upsertBooks(listOf(BookEntity(key, entry.bookId, entry.item, "New", "new", "", null, 1,
                    lastModified = entry.confirmed.str("generation"), downloadState = DownloadState.ABSENT)))
            }
        }
    }

    @Test fun removingPreviousDownloadUnlinksOnlyTheOldEpubAndRetainsFinishedState() = runBlocking {
        val state = baseline.copy(status = ReadStatus.FINISHED, totalProgression = 1.0)
        val old = addBook(state)
        val previous = File(old.epubFile!!)
        val owner = account.copy(binding = session.binding)
        val other = h.files.epub(owner, PAGEHOUND_IDS + 1)
        java.nio.file.Files.createLink(other.toPath(), previous.toPath())
        assertFalse(importer.removePreviousEpub(account, old))
        assertFalse(importer.removePreviousEpub(owner.copy(legacy = false), old))
        assertFalse(importer.removePreviousEpub(owner, old.copy(uuid = "changed")))
        assertFalse(importer.removePreviousEpub(owner, old.copy(bookId = PAGEHOUND_IDS + 1)))
        assertTrue(previous.isFile)
        assertTrue(importer.removePreviousEpub(owner, old))
        assertFalse(previous.exists())
        assertTrue(other.readBytes().contentEquals(content))
        assertEquals(state, h.dao.state(key, old.bookId))
        val result = h.dao.book(key, old.bookId)!!
        assertEquals(DownloadState.ABSENT, result.downloadState)
        assertEquals(null, result.epubFile)
        assertFalse(importer.removePreviousEpub(owner, old))
    }

    @Test fun previousRemovalRecoversAMissingFileOnlyAfterActivationAndRejectsDanglingLinks() = runBlocking {
        val owner = account.copy(binding = session.binding)
        val old = addBook()
        val path = File(old.epubFile!!).toPath()
        java.nio.file.Files.delete(path)
        java.nio.file.Files.createSymbolicLink(path, path.resolveSibling("gone.epub"))
        assertFalse(importer.removePreviousEpub(owner, old))
        assertTrue(java.nio.file.Files.isSymbolicLink(path))
        java.nio.file.Files.delete(path)
        h.db.pagehound().putJournal(PagehoundJournal(session.binding, "connecting", ""))
        assertFalse(importer.removePreviousEpub(owner, old))
        assertEquals(old, h.dao.book(key, old.bookId))
        h.db.pagehound().removeJournal(session.binding)
        assertTrue(importer.removePreviousEpub(owner, old))
        assertEquals(DownloadState.ABSENT, h.dao.book(key, old.bookId)!!.downloadState)
        assertEquals(baseline, h.dao.state(key, old.bookId))
    }

    @Test fun previousRemovalRefusesFolderRowsAndPathsOutsideTheDownloadDirectory() = runBlocking {
        val old = addBook()
        val original = File(old.epubFile!!)
        val other = File(h.root, "other.epub").apply { writeBytes(content) }
        val owner = account.copy(binding = session.binding)
        val stale = old.copy(epubFile = other.path)
        h.dao.upsertBooks(listOf(stale))
        assertFalse(importer.removePreviousEpub(owner, stale))
        h.dao.upsertBooks(listOf(old))
        h.dao.upsertFiles(listOf(FileEntity(key, "tree", "a.epub", "doc", null, old.bookId)))
        assertFalse(importer.removePreviousEpub(owner, old))
        assertTrue(original.exists() && other.exists())
        assertEquals(old, h.dao.book(key, old.bookId))
    }

    private suspend fun pending() = h.db.pagehound().pending(session.binding)

    @Test fun ownerCanRevisitAfterDownloadAndOnlyAnExplicitFreshChoiceIsQueued() = runBlocking {
        val accounts = AccountStore(h.accountData, PlainBox, nativeOnly = true)
        h.accounts.save(account.server, account.username, "fixture")
        addBook()
        val bytes = ebook("new metadata")
        val edition = item("text", "epub", listOf(bytes))
        val current = catalog(edition)
        install(current)
        accounts.retireLogins()
        var remote = current
        var checks = 0
        val places = RetainedPlaces(h.db, accounts, client, importer, h.queue, Mutex(), {
            checks++
            remote
        }) {}
        assertEquals(1, places.preview(session).missing)
        val id = h.db.pagehound().entry(session.binding, "text")!!.bookId
        val copy = h.files.epub(accounts.current()!!, id).apply { writeBytes(bytes) }
        h.dao.upsertBooks(listOf(h.dao.book(key, id)!!.copy(epubFile = copy.path, downloadState = DownloadState.READY)))
        remote = catalog(edition.patch { put("canDownload", false) })
        assertEquals(1, places.preview(session).missing)
        remote = current
        val shown = places.preview(session)
        assertEquals(1, shown.matched)
        assertEquals(0, shown.imports)
        assertTrue(runCatching { places.confirm(session, shown) }.exceptionOrNull() is PagehoundError)
        val chosen = shown.choose("ebook:5", ImportChoice.DEVICE)
        assertTrue(pending().isEmpty())

        val calls = checks
        val other = session.copy(userId = "other", binding = "new", login = "another")
        h.accountData.edit { it[PagehoundClient.SESSION] = Json.encodeToString(other) }
        assertTrue(runCatching { places.preview(other) }.exceptionOrNull() is PagehoundError)
        assertTrue(runCatching { places.confirm(session, chosen) }.exceptionOrNull() is PagehoundError)
        assertEquals(calls, checks)
        val back = session.copy(login = "back")
        h.accountData.edit { it[PagehoundClient.SESSION] = Json.encodeToString(back) }
        remote = current.copy(account = back)
        assertTrue(runCatching { places.confirm(back, chosen) }.exceptionOrNull() is PagehoundError)
        val fresh = places.preview(back).choose("ebook:5", ImportChoice.DEVICE)
        remote = catalog(edition.patch { put("place", jsonObject("""{"revision":2,"spine":1,"paragraph":1}""")) }).copy(account = back)
        assertTrue(runCatching { places.confirm(back, fresh) }.exceptionOrNull() is PagehoundError)
        assertTrue(pending().isEmpty())
        remote = current.copy(account = back)
        places.confirm(back, places.preview(back).choose("ebook:5", ImportChoice.DEVICE))
        val change = pending().single()
        assertEquals("import", change.kind)
        assertEquals("fox sleeps.", change.body.obj("anchor")!!.str("quote"))
        assertEquals(listOf(key), h.queue.changes)
        assertEquals(baseline, h.dao.state(key, 5))
        assertTrue(runCatching { places.confirm(back, fresh) }.exceptionOrNull() is PagehoundError)
        assertEquals(listOf(change), pending())
    }

    @Test fun baselineOnlyDecodesRawSpineAndKeepsLegacyFileAndQueuedEdits() = runBlocking {
        val old = addBook().copy(ownGenres = "Mystery", genresBefore = "", ownSeries = "Next")
        h.dao.upsertBooks(listOf(old))
        val c = h.dao.insertCollection(CollectionEntity(accountKey = key, name = "To finish"))
        h.dao.putCollectionBook(CollectionBookEntity(c, 5, Unsent.ADD))
        val catalog = catalog(remoteBook)
        val plan = importer.preview(account, session, catalog)
        assertEquals(1, plan.imports)
        assertEquals(4, plan.pending)
        assertTrue(pending().isEmpty())
        assertFalse(plan.encode().contains("never-persist-this"))
        assertFalse(plan.encode().contains("DocFragment"))
        val restored = ImportPlan.decode(plan.encode())
        assertEquals(plan, restored)
        assertTrue(importer.validate(account, session, catalog, restored))
        install(catalog)
        importer.apply(account.copy(binding = session.binding), session, restored)
        val op = pending().single()
        assertEquals("import", op.kind)
        assertEquals(0L, op.body.long("base"))
        assertEquals(1L, op.body.long("spine"))
        assertEquals(1L, op.body.long("paragraph"))
        val anchor = op.body.obj("anchor")!!
        assertEquals(5L, anchor.long("word"))
        assertEquals("fox sleeps.", anchor.str("quote"))
        assertEquals(3L, anchor.long("rawSpine"))
        assertEquals("Text/last.xhtml", anchor.obj("locator")!!.str("href"))
        assertEquals(baseline, h.dao.state(key, 5))
        assertEquals(old, h.dao.book(key, 5))
        assertEquals(Unsent.ADD, h.dao.collectionBook(c, 5)?.unsent)
        val linked = h.db.pagehound().entry(session.binding, "text")!!
        val path = h.dao.book(key, linked.bookId)!!.epubFile
        assertNotNull(path)
        assertTrue(File(path!!).delete())
        assertTrue(File(old.epubFile!!).readBytes().contentEquals(content))
    }

    @Test fun absentOrInvalidEvidenceAndOldConflictsNeverFallBackToPageOne() = runBlocking {
        val old = addBook()
        for (progress in listOf("/body/DocFragment[3]", "/body/DocFragment[2]/body/p/text().0",
                "/body/DocFragment[3]/body/p[2]/text()[4].0", "/body/DocFragment[3]/body/p[2]/text().200")) {
            val saved = baseline.copy(lastServer = raw.copy(progress = progress))
            h.dao.upsertState(saved)
            val plan = importer.preview(account, session, catalog(remoteBook))
            assertEquals(1, plan.conflicts)
            assertEquals(0, plan.imports)
            assertEquals(saved, h.dao.state(key, 5))
        }
        h.dao.upsertState(baseline.copy(conflictServer = raw.copy(percentage = .15), dirty = true))
        assertEquals(0, importer.preview(account, session, catalog(remoteBook)).imports)
        h.dao.upsertState(baseline)
        File(old.epubFile!!).delete()
        val missing = importer.preview(account, session, catalog(remoteBook))
        assertEquals(1, missing.missing)
        assertEquals(1, missing.conflicts)
        assertEquals(0, missing.imports)
        assertEquals(raw, h.dao.state(key, 5)?.lastServer)
    }

    @Test fun pendingResetIsDistinctFromNeverReadAndCannotOverwriteAnExistingRemotePlace() = runBlocking {
        addBook(ReadingStateEntity(key, 5, hydrated = true))
        assertEquals(0, importer.preview(account, session, catalog(remoteBook)).imports)
        val reset = ReadingStateEntity(key, 5, dirty = true, markPending = true, lastServer = raw)
        h.dao.upsertState(reset)
        val empty = catalog(remoteBook)
        val review = importer.preview(account, session, empty)
        assertEquals(1, review.imports)
        val later = review.choose(review.rows.single().id, ImportChoice.LATER)
        assertEquals(0, later.imports)
        assertTrue(importer.validate(account, session, empty, ImportPlan.decode(later.encode())))
        val changed = catalog(remoteBook.patch { put("place", jsonObject("""{"revision":2,"spine":1,"paragraph":1}""")) })
        assertFalse(importer.validate(account, session, changed, review))
        val conflict = importer.preview(account, session, changed).rows.single()
        assertTrue(conflict.conflict)
        assertFalse(ImportChoice.DEVICE in conflict.choices)
        install(empty)
        importer.apply(account, session, review)
        assertTrue(pending().single().body.obj("anchor")!!.bool("reset"))
        assertEquals(reset, h.dao.state(key, 5))
    }

    @Test fun interruptedPairRollsBackTogetherAndAReplayCanEnqueueOnlyOnce() = runBlocking {
        addBook()
        addAudio()
        val both = catalog(remoteAudio.patch { put("pair", "text") }, remoteBook.patch { put("pair", "voice") })
        val plan = importer.preview(account, session, both)
        assertEquals(2, plan.imports)
        install(both)
        val interrupted = runCatching {
            h.db.withTransaction {
                importer.apply(account, session, plan)
                error("interruption before journal commit")
            }
        }
        assertTrue(interrupted.isFailure)
        assertTrue(pending().isEmpty())
        importer.apply(account, session, ImportPlan.decode(plan.encode()))
        val ops = pending()
        assertEquals(setOf("voice", "text"), ops.map { it.item }.toSet())
        assertTrue(ops.all { it.kind == "import" && it.body.long("base") == 0L && !it.body.bool("consent") })
        assertTrue(ops.last().dependsOn(ops.first()))
        assertTrue(ops.first().body.bool("hold"))
        assertFalse(ops.last().body.bool("hold"))
        val audio = ops.single { it.item == "voice" }.body
        assertEquals(13.25, audio.num("seconds"), 0.0)
        assertEquals(1L, audio.obj("anchor")!!.long("track"))
        assertEquals(3.25, audio.obj("anchor")!!.num("offset"), 0.0)
        assertTrue(runCatching { importer.apply(account, session, plan) }.exceptionOrNull() is PagehoundError)
        assertEquals(ops, pending())
    }

    @Test fun sameNamePartialDigestOrAliasCannotStandInForCompleteOrderedTracks() = runBlocking {
        addBook()
        addAudio()
        val partial = h.dao.book(key, 5)!!.partialMd5
        val changed = item("text", "epub", listOf(ebook("rewritten"))).patch {
            put("aliases", jsonObject("""{"cwaBookId":5,"uuid":"legacy","partialMd5":"$partial"}"""))
        }
        val swapped = item("voice", "audio", tracks.reversed()).patch {
            put("aliases", JsonArray(listOf(jsonObject("""{"source":"audiobookshelf","id":"abs-item"}"""))))
        }
        val missing = importer.preview(account, session, catalog(changed, swapped))
        assertEquals(2, missing.missing)
        assertEquals(0, missing.imports)
        val ambiguous = catalog(remoteBook, remoteBook.patch { put("id", "another") })
        assertTrue(importer.preview(account, session, ambiguous).rows.single { !it.audio }.conflict)
        importer.audioTrack = { _, i -> if (i == 1) null else tracks[i].inputStream() }
        assertEquals(0, importer.preview(account, session, catalog(remoteAudio)).imports)
        assertTrue(pending().isEmpty())
    }

    @Test fun verifiedRewriteCarriesWordsOnlyAndAChangedSpineDoesNotMatch() = runBlocking {
        val locator = """{"href":"Text/last.xhtml","locations":{"progression":0.57},"text":{"before":"Red ","highlight":"fox sleeps."}}"""
        addBook(baseline.copy(locatorJson = locator, spineIndex = 3, dirty = true))
        fun part(words: String) = buildJsonObject {
            put("words", words.split(' ').size)
            put("sha256", MessageDigest.getInstance("SHA-256").digest(words.toByteArray()).toHexString())
        }
        val spine = listOf(part("one two"), part("three four red fox sleeps"))
        fun rewrite(ordered: List<JsonObject>) = item("text", "epub", listOf(ebook("rewritten"))).patch {
            put("textProfile", buildJsonObject { put("version", 1); put("spine", JsonArray(ordered)) })
        }
        assertEquals(0, importer.preview(account, session, catalog(rewrite(spine.reversed()))).matched)
        val catalog = catalog(rewrite(spine))
        val plan = importer.preview(account, session, catalog)
        assertEquals(1, plan.imports)
        install(catalog)
        importer.apply(account, session, plan)
        val anchor = pending().single().body.obj("anchor")!!
        assertEquals(5L, anchor.long("word"))
        assertFalse("locator" in anchor)
        assertFalse("rawSpine" in anchor)
        val remote = h.db.pagehound().entry(session.binding, "text")!!
        assertEquals(DownloadState.ABSENT, h.dao.book(key, remote.bookId)?.downloadState)
    }

    @Test fun aDifferentReaderOrStaleReviewCanNeverApproveAnImport() = runBlocking {
        addBook()
        val catalog = catalog(remoteBook)
        val review = importer.preview(account, session, catalog)
        for (s in listOf(session.copy(userId = "other"), session.copy(binding = "new"), session.copy(generation = 2),
                session.copy(instance = "restored"), session.copy(expired = true))) {
            assertFalse(importer.validate(account, s, catalog.copy(account = s), review))
        }
        assertFalse(importer.validate(account.copy(libraryId = "other"), session, catalog, review))
        assertTrue(importer.validate(account, session, catalog, review))
        install(catalog)
        h.dao.upsertState(baseline.copy(localRevision = 1, dirty = true))
        assertTrue(runCatching { importer.apply(account, session, review) }.exceptionOrNull() is PagehoundError)
        assertTrue(pending().isEmpty())
    }

    @Test fun foldedInFoldersAnotherAccountAndAlreadyHostedRowsAreNeverOffered() = runBlocking {
        val book = addBook()
        h.dao.insertBook(book.copy(accountKey = "somebody-else"))
        h.dao.insertBook(book.copy(bookId = PAGEHOUND_IDS + 1))
        h.dao.insertBook(book.copy(bookId = 7, fileSize = content.size.toLong(), textMd5 = "folder"))
        h.dao.insertBook(book.copy(bookId = 8))
        h.dao.upsertFiles(listOf(FileEntity(key, "tree", "name", "document", null, 8)))
        addAudio("folder:42")
        addAudio("ph:-9999")
        val mixed = account.copy(tree = Tree("sd", "SD card", 1))
        val plan = importer.preview(mixed, session, catalog(remoteBook, remoteAudio))
        assertEquals(listOf("ebook:5"), plan.rows.map { it.id })
        assertEquals(1, plan.imports)
        val folder = mixed.copy(server = "folder", library = key)
        assertTrue(importer.preview(folder, session, catalog(remoteBook, remoteAudio)).rows.isEmpty())
    }
    @Test fun comparesNormalizedContextAndNeverSelectsTheFurthestPlace() = runBlocking {
        addBook()
        fun existing(quote: String, word: Int) = catalog(remoteBook.patch {
            put("place", buildJsonObject {
                put("revision", 8)
                put("spine", 1)
                put("finished", false)
                put("anchor", buildJsonObject { put("word", word); put("quote", quote) })
            })
        })
        val same = importer.preview(account, session, existing("FOX, sleeps!", 5))
        assertEquals(0, same.conflicts)
        assertEquals(0, same.imports)
        assertEquals(ImportChoice.PAGEHOUND, same.rows.single().choice)
        for (changed in listOf(existing("Fox wakes", 5), existing("Fox sleeps.", 6), existing("Fox sleeps.", 4))) {
            val different = importer.preview(account, session, changed)
            assertEquals(1, different.conflicts)
            assertEquals(0, different.imports)
            assertEquals(ImportChoice.LATER, different.rows.single().choice)
        }
    }

    @Test fun fileReplacementAfterConfirmationAbortsBeforeWriting() = runBlocking {
        val old = addBook()
        val catalog = catalog(remoteBook)
        val plan = importer.preview(account, session, catalog)
        assertTrue(importer.validate(account, session, catalog, plan))
        install(catalog)
        File(old.epubFile!!).appendBytes(byteArrayOf(1))
        assertTrue(runCatching { importer.apply(account, session, plan) }.exceptionOrNull() is PagehoundError)
        assertTrue(pending().isEmpty())
        assertEquals(baseline, h.dao.state(key, 5))
    }

    @Test fun anExplicitFinishDoesNotMoveAnUnstartedRecordingOrReuseAnOldBaseline() = runBlocking {
        addBook(baseline.copy(status = ReadStatus.FINISHED, dirty = true, markPending = true, totalProgression = 1.0))
        val r = addAudio()
        h.audio.upsertState(ListeningStateEntity(key, r.itemId))
        val both = catalog(remoteAudio.patch { put("pair", "text") }, remoteBook.patch { put("pair", "voice") })
        val plan = importer.preview(account, session, both)
        assertEquals(1, plan.imports)
        install(both)
        importer.apply(account, session, plan)
        val op = pending().single()
        assertEquals("text", op.item)
        assertTrue(op.body.bool("finished"))
        assertFalse(op.body.bool("hold"))
        assertFalse(op.body.bool("consent"))
        assertEquals(4L, op.body.long("pairRevision"))
        assertFalse("word" in op.body.obj("anchor")!!)
        val voice = h.db.pagehound().entry(session.binding, "voice")!!
        assertEquals(voice.confirmed.obj("place"), voice.json.obj("place"))
    }

    @Test fun anotherDevicesInterruptedImportCannotBeReleasedBySigningIn() = runBlocking {
        addBook()
        val voice = remoteAudio.patch { put("pair", "text") }
        val page = remoteBook.patch { put("pair", "voice") }
        val available = catalog(voice, page)
        val before = importer.preview(account, session, available)
        assertEquals(1, before.imports)
        val held = catalog(voice.patch { put("migrationHeld", true) }, page)
        assertFalse(importer.validate(account, session, held, before))
        val during = importer.preview(account, session, held)
        assertEquals(1, during.conflicts)
        assertEquals(0, during.imports)
        assertFalse(ImportChoice.DEVICE in during.rows.single().choices)
        install(held)
        importer.apply(account, session, during)
        assertTrue(pending().isEmpty())
    }
}
