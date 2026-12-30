package codes.noli.sniffreader.ui

import codes.noli.sniffreader.domain.AudioChapter
import codes.noli.sniffreader.domain.Known
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.listen.Playing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShelfBridgeTest {
    private fun rating(stars: Int, revision: Long) = buildJsonObject {
        put("rating", stars)
        put("ratingRevision", revision)
    }

    @Test fun `a newer clear wins for either view of a joined book and separation restores each edition`() {
        for (stars in 1..5) {
            val book = rating(stars, 8)
            val audio = rating(0, 9)
            assertNull(shelfRating(book, audio, false, false))
            assertNull(shelfRating(book, audio, false, true))
            assertEquals(stars, shelfRating(book, null, false, false))
            assertNull(shelfRating(null, audio, false, false))
            assertEquals(stars, shelfRating(null, book, false, false))
            assertEquals(stars, shelfRating(audio, rating(stars, 10), false, false))
        }
    }

    @Test fun `a mixed pair always keeps two independent ratings`() {
        val ebook = rating(3, 7)
        val audio = rating(4, 9)
        assertEquals(3, shelfRating(ebook, audio, true, false))
        assertEquals(4, shelfRating(ebook, audio, true, true))
        assertNull(shelfRating(rating(0, 10), audio, true, false))
        assertEquals(4, shelfRating(rating(0, 10), audio, true, true))
    }

    @Test fun `only a new local completion of an unrated edition is offered`() {
        assertFalse(offerRating(ReadStatus.FINISHED, null, null, null))
        assertFalse(offerRating(ReadStatus.READING, 20, null, null))
        assertFalse(offerRating(ReadStatus.FINISHED, 20, null, 4))
        assertTrue(offerRating(ReadStatus.FINISHED, 20, null, null))
        assertFalse(offerRating(ReadStatus.FINISHED, 20, 20, null))
        assertTrue(offerRating(ReadStatus.FINISHED, 30, 20, null))
    }

    private val voice = Playing("recording", 7, "Title", emptyList(), emptyList(), null,
        listOf(AudioChapter(0.0, "One"), AudioChapter(60.0, "Two")), 500.0, at = 58.0, on = true)

    @Test fun `ribbon freezes the live time and chapter even when the player keeps going`() = runBlocking {
        var clock = 62.147
        var saved: Double? = null
        val capture = audioCapture(voice, true, { clock }) { seconds, _ -> saved = seconds; true }!!
        clock = 121.75
        assertNull(saved)
        assertTrue(capture.hosted)
        assertTrue(capture.label.contains("Two"))
        assertTrue(capture.label.contains("01:02"))
        assertTrue(capture.save())
        assertEquals(62.147, saved!!, 0.00001)
    }

    @Test fun `the paused player uses the displayed place and unavailable times cannot be saved`() {
        val paused = audioCapture(voice.copy(on = false), false, { error("player no longer authoritative") }) { _, _ -> true }!!
        assertFalse(paused.hosted)
        assertTrue(paused.label.contains("One"))
        for (bad in listOf(Double.NaN, -1.0, 501.0)) {
            assertNull(audioCapture(voice, false, { bad }) { _, _ -> true })
        }
    }

    @Test fun `page labels use the visible passage and image fallback without rendered page numbers`() {
        val page = Place("""{"title":"The voyage","text":{"highlight":"Across the sea"},"locations":{"position":271}}""", 2, .42)
        assertTrue(bookmarkLabel(page).contains("The voyage"))
        assertTrue(bookmarkLabel(page).contains("Across the sea"))
        assertFalse(bookmarkLabel(page).contains("271"))
        assertEquals("42%", bookmarkLabel(Place("{}", 2, .42)))
    }

    private val sent = mutableListOf<String>()
    private fun analysis(
        state: String, pending: String = "", analyze: Boolean = true, enabled: Boolean = true,
        ready: Boolean = false, downloads: Boolean = true, textHere: Boolean = true, audioHere: Boolean = true,
        map: String? = "map", cause: String? = null, canCancel: Boolean? = null, personal: Boolean = false,
    ) = remoteAnalysis(buildJsonObject {
        if (map != null && state in setOf("complete", "ready")) put("mapId", map)
        if (state.isNotEmpty()) put("analysis", buildJsonObject {
            put("id","job")
            if (canCancel != null) put("canCancel", canCancel)
            put("state", state)
            put("progress", if (cause == null) 19 else 0)
            if (cause != null) {
                put("cause", cause)
                put("checkpoint", buildJsonObject { put("cursor", 42); put("progress", 19) })
            }
            put("note", "Waiting for a worker")
        })
        put("analysisPending", pending)
    }, analyze, enabled, textHere, audioHere, downloads, ready, "12:45", personal) { sent += it }

    @Test fun `request-only readers cannot stop or approve shared jobs`() {
        val request = analysis("", analyze = false).actions.single()
        assertEquals("Request analysis", request.label)
        request.run()
        assertEquals(listOf("start"), sent)
        for (state in listOf("running", "queued", "requested", "failed", "paused", "ready")) {
            assertTrue(analysis(state, analyze = false).actions.isEmpty())
            assertTrue(analysis(state, enabled = false).actions.isEmpty())
        }
        assertTrue(analysis("", enabled = false).actions.isEmpty())
        analysis("requested").actions.single { !it.confirm }.run()
        assertEquals("approve", sent.last())
    }

    @Test fun cancellationUsesTheCurrentJobPermission() {
        for (state in listOf("requested", "paused", "running", "queued")) {
            val owner = analysis(state, analyze = false, canCancel = true, personal = true)
            val cancel = owner.actions.single()
            assertEquals(if (state == "requested") "Cancel request" else "Cancel analysis", cancel.label)
            assertTrue(cancel.confirm)
            cancel.run()
            assertEquals("cancel", sent.last())
            assertFalse(analysis(state, canCancel = false).actions.any { it.label.startsWith("Cancel") })
        }
        assertTrue(analysis("failed", analyze = false, canCancel = true).actions.isEmpty())
        assertEquals("Edition mismatch", analysis("failed", cause = "mismatch").status)
        assertEquals("Awaiting approval", analysis("requested").status)
    }

    @Test fun `pending pause keeps confirmed progress without reporting paused`() {
        val pending = analysis("running", "pause", ready = true)
        assertEquals("Pause pending", pending.status)
        assertEquals("Matching narration", pending.detail)
        assertEquals(19, pending.percent)
        assertEquals("12:45", pending.lastChecked)
        assertTrue(pending.actions.isEmpty())
        val job = analysis("running")
        assertEquals("Waiting for a worker", job.detail)
        assertTrue(job.actions.all { it.confirm })
        job.actions.forEach { it.run() }
        assertEquals(listOf("pause", "cancel"), sent)
    }

    @Test fun `an unsent request can be withdrawn and a refused operation cannot be repeated`() {
        val queued = analysis("", pending = "start", analyze = false)
        assertEquals("Request pending", queued.status)
        assertNull(queued.percent)
        queued.actions.single().run()
        assertEquals(listOf("cancel"), sent)
        assertTrue(analysis("", pending = "start", analyze = false, enabled = false).actions.isEmpty())
        assertTrue(analysis("running", pending = "cancel").actions.isEmpty())
    }

    @Test fun `retry continues a failed replacement and restarting needs confirmation`() {
        val job = analysis("failed", ready = true)
        assertEquals("Needs attention", job.status)
        assertEquals(19, job.percent)
        job.actions.single().run()
        val mismatch = analysis("failed", cause = "mismatch")
        assertNull(mismatch.percent)
        mismatch.actions.single { it.confirm }.run()
        analysis("paused").actions.single { !it.confirm }.run()
        analysis("", pending = "start").actions.single().run()
        assertEquals(listOf("retry", "again", "resume", "cancel"), sent)
    }

    @Test fun `failed checks show the last saved percentage and a single useful action`() {
        assertEquals("Waiting to start", analysis("queued", cause = "gpu_memory").status)
        assertEquals("Waiting for GPU memory", analysis("queued", cause = "gpu_memory").detail)
        for ((cause, status) in mapOf("model_start" to "Speech model unavailable", "gpu_start" to "GPU could not start",
            "inference" to "Speech recognition stopped", "storage" to "Storage unavailable")) {
            val job = analysis("failed", cause = cause)
            assertEquals(19, job.percent)
            assertEquals("Needs attention", job.status)
            assertEquals(status, job.detail)
            assertEquals("Retry from checkpoint", job.actions.single().label)
        }
    }

    @Test fun `wire complete distinguishes withheld maps from missing compatible markers`() {
        val complete = analysis("complete", map = null)
        assertEquals("No compatible match", complete.status)
        assertTrue(complete.detail!!.contains("markers"))
        complete.actions.single { it.confirm }.run()
        val request = analysis("complete", map = null, analyze = false)
        assertEquals("Request new analysis", request.actions.single().label)
        request.actions.single().run()
        assertEquals(listOf("again", "again"), sent)
        assertTrue(analysis("complete", map = null, enabled = false).actions.isEmpty())
        val withheld = analysis("complete", map = null, analyze = false, downloads = false)
        assertEquals("Downloads unavailable", withheld.status)
        assertTrue(withheld.actions.isEmpty())
        assertEquals("Ready", analysis("complete").status)
        assertEquals("Ready", analysis("complete", ready = true).status)
        assertEquals("Request pending", analysis("complete", "again", analyze = false, map = null).status)
    }

    @Test fun `authorized users can decline a requested job after confirming`() {
        analysis("requested").actions.single { it.confirm }.run()
        assertEquals(listOf("cancel"), sent)
    }

    @Test fun unrecognizedJobDoesNotOfferAnUnavailableDownload() {
        val item = buildJsonObject {
            put("mapId", "old")
            put("analysis", buildJsonObject { put("state", "unknown") })
        }
        val job = remoteAnalysis(item, true, true, true, false, true, false, null) {}
        assertEquals("Check analysis status", job.status)
        assertEquals(null, job.required)
    }

    @Test fun `a completed job can stream its recording while offering offline downloads`() {
        assertEquals("Downloads unavailable", analysis("ready", downloads = false).status)
        assertEquals("Ready", analysis("ready", textHere = false).status)
        assertEquals("Ready", analysis("ready", audioHere = false).status)
        assertEquals(RequiredDownload.AUDIOBOOK, analysis("ready", audioHere = false).required)
        assertEquals(RequiredDownload.EBOOK, analysis("ready", audioHere = false, textHere = false).required)
        assertEquals(null, analysis("ready", audioHere = false, downloads = false).required)
        assertEquals(null, analysis("ready", audioHere = false, map = null).required)
        assertEquals(null, analysis("running", audioHere = false).required)
        assertEquals(null, analysis("ready", audioHere = false, pending = "again").required)
        assertEquals("Ready", analysis("ready").status)
        assertEquals("Ready", analysis("ready", ready = true).status)
    }

    @Test fun `both places require a choice unless tied and gaps cannot be selected`() {
        val map = Known(intArrayOf(2, 5, 7, 12), doubleArrayOf(2.0, 5.0, 10.0, 90.0), doubleArrayOf(6.0, 10.0))
        fun starts(word: Int, time: Double, tie: Boolean = false, heard: Boolean = true) =
            verifiedStarts(map, word, time, 100.0, tie, true, heard)
        assertEquals(Starts(true, false, true, true, false), starts(2, 5.0))
        assertTrue(starts(5, 5.0, tie = true).current)
        assertTrue(starts(2, 5.0, heard = false).current)
        assertFalse(starts(4, 5.0).page)
        assertFalse(starts(12, 5.0).page)
        assertFalse(starts(2, 7.0).audio)
        assertFalse(starts(2, 7.0, tie = true).current)
    }

    @Test fun `one established position is sufficient only if that side is verified`() {
        val map = Known(intArrayOf(3, 4), doubleArrayOf(1.5, 3.0), doubleArrayOf())
        assertTrue(verifiedStarts(map, null, 3.0, 100.0, false, false, true).current)
        assertFalse(verifiedStarts(map, 3, 0.0, 100.0, false, false, true).current)
        assertFalse(verifiedStarts(map, 1, 1.5, 100.0, false, true, false).current)
        assertTrue(verifiedStarts(map, 3, 1.5, 100.0, false, false, false).current)
    }
}
