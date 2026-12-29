package codes.noli.sniffreader.data.pagehound

import codes.noli.sniffreader.data.BookWords
import codes.noli.sniffreader.domain.AudioFile
import codes.noli.sniffreader.domain.BookText
import codes.noli.sniffreader.domain.ChapterSpot
import codes.noli.sniffreader.domain.ListeningState
import codes.noli.sniffreader.domain.Place
import codes.noli.sniffreader.domain.ProgressState
import codes.noli.sniffreader.domain.ReadStatus
import codes.noli.sniffreader.domain.ServerRecord
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePositionsTest {
    private val tracks = listOf(AudioFile("first", 22.5, 45, 0.0), AudioFile("second", 20.0, 40, 22.5))

    @Test fun `track identity and offset include order and exact boundaries`() {
        val mark = NativeAnchors.audio(22.5, "generation", tracks)
        val anchor = mark.obj("anchor")!!
        assertEquals(1L, anchor.long("track"))
        assertEquals("second", anchor.str("sha256"))
        assertEquals(0.0, anchor.num("offset"), 0.0)
        assertEquals(22.5, NativeAnchors.seconds(mark, "generation", tracks)!!, 0.0)
        assertNull(NativeAnchors.seconds(mark, "replacement", tracks))
        assertNull(NativeAnchors.seconds(mark, "generation", tracks.map { it.copy(ino = "replaced") }))
        assertNull(NativeAnchors.seconds(mark.patch { put("seconds", 21.5) }, "generation", tracks))
        assertEquals(42.5, NativeAnchors.seconds(NativeAnchors.audio(42.5, "generation", tracks), "generation", tracks)!!, 0.0)
        assertThrows(IllegalArgumentException::class.java) { NativeAnchors.audio(Double.NaN, "generation", tracks) }
        assertThrows(IllegalArgumentException::class.java) { NativeAnchors.audio(45.0, "generation", tracks) }
    }

    private class Text(private val index: Int) : BookWords, PageCoordinates {
        override val text = BookText(listOf("cover", "", "The start\u2029A red door"))
        override val checksum = "same"
        override fun chapter(place: Place) = index
        override fun at(chapter: Int, fraction: Double) = Place("chapter $chapter", chapter + 2, fraction)
        override suspend fun word(place: Place) = if (index == 1) 1 else 4
        override suspend fun place(word: Int) = Place("word $word", 4, 0.6)
        override suspend fun spot(word: Int) = error("unused")
        override suspend fun word(record: ServerRecord) = error("unused")
        override suspend fun words(chapter: Int, first: ChapterSpot?, last: ChapterSpot?) = IntRange.EMPTY
    }

    @Test fun `portable ebook anchors count reading order and bound visible text`() = runBlocking {
        val json = """{"href":"chapter.xhtml","type":"application/xhtml+xml","locations":{"progression":0.3},"text":{"highlight":"red door","before":"${"a".repeat(200)}"}}"""
        val words = Text(2)
        val fields = NativeAnchors.page(Place(json, 4, 0.6), "text", words)
        assertEquals(2L, fields.long("spine"))
        assertEquals(1L, fields.long("paragraph"))
        val anchor = fields.obj("anchor")!!
        assertEquals(4L, anchor.long("word"))
        assertEquals("red door", anchor.str("quote"))
        assertEquals(80, anchor.str("before").length)
        assertEquals(80, anchor.obj("locator")!!.obj("text")!!.str("before").length)
        assertEquals(4, NativeAnchors.local(fields, "text")!!.spineIndex)
        assertNull(NativeAnchors.local(fields, "changed"))
        assertEquals(words.place(4), NativeAnchors.restore(fields, "text", words))
        assertNull(NativeAnchors.restore(fields, "changed", words))
    }

    @Test fun `a picture never borrows the next chapters word`() = runBlocking {
        val place = Place("""{"href":"art.xhtml","type":"application/xhtml+xml","locations":{"progression":0.8}}""", 3, 0.45)
        val fields = NativeAnchors.page(place, "image", Text(1))
        assertEquals(1L, fields.long("spine"))
        val anchor = fields.obj("anchor")!!
        assertFalse("word" in anchor)
        assertEquals(0.8, anchor.num("fraction"), 0.0)
        assertEquals(place, NativeAnchors.local(fields, "image"))
        val portable = fields.patch { put("anchor", buildJsonObject { put("fraction", 0.8) }) }
        assertEquals(Text(1).at(1, .8), NativeAnchors.restore(portable, "image", Text(1)))
    }

    @Test fun `web paragraphs and follows resolve only within the named chapter`() = runBlocking {
        val words = Text(2)
        val web = jsonObject("""{"spine":2,"paragraph":1}""")
        assertEquals(words.place(3), NativeAnchors.restore(web, "text", words))
        assertNull(NativeAnchors.restore(web.patch { put("paragraph", 9) }, "text", words))
        val followed = web.patch { put("anchor", buildJsonObject { put("word", 5) }) }
        assertEquals(words.place(5), NativeAnchors.restore(followed, "text", words))
        assertNull(NativeAnchors.restore(followed.patch { put("spine", 0) }, "text", words))
    }

    @Test fun `server rewind is authoritative when accepted and never creates a local completion`() {
        val old = ListeningState(seconds = 200.0, status = ReadStatus.READING, localRevision = 7, lastListenedAt = 43)
        val remote = jsonObject("""{"revision":10,"seconds":15.0,"finished":false}""")
        val rewind = old.accepted(remote, 15.0)
        assertEquals(15.0, rewind.seconds!!, 0.0)
        assertEquals(8L, rewind.localRevision)
        assertEquals(43L, rewind.lastListenedAt)
        assertFalse(rewind.dirty)
        assertEquals(rewind, rewind.accepted(remote, 15.0))
        val end = remote.patch { put("finished", true) }
        assertNull(rewind.accepted(end, 42.5).finishedAt)
        val page = ProgressState().accepted(end, null)
        assertTrue(page.hydrated)
        assertEquals(ReadStatus.FINISHED, page.status)
        assertNull(page.finishedAt)
        assertFalse(page.dirty)
    }
}
