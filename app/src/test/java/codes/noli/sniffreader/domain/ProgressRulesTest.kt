package codes.noli.sniffreader.domain

import codes.noli.sniffreader.domain.ProgressRules.applyGet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val US = "our-device"
private fun koreader(percentage: Double, progress: String = "/body/DocFragment[37]/body/p[31]/text().0", at: Long = 1000) =
    ServerRecord(progress, percentage, at, "go7")

class ProgressRulesTest {
    private val reading40 = ProgressState(locatorJson = "{}", totalProgression = 0.40, status = ReadStatus.READING, hydrated = true,
        baseline = ServerRecord("/body/DocFragment[9]", 0.40, null, US))

    @Test fun `row 1 - an explicit mark wins over whatever the server has`() {
        val marked = ProgressState(status = ReadStatus.NOT_STARTED, dirty = true, markPending = true, conflict = koreader(0.5))
        val r = applyGet(marked, koreader(0.61), US)
        assertEquals(1, r.row); assertTrue(r.push)
        assertEquals(koreader(0.61), r.state.baseline); assertNull(r.state.conflict)
        assertEquals(ReadStatus.NOT_STARTED, r.state.status)
        assertNull(applyGet(marked, null, US).state.baseline)
    }

    @Test fun `row 2 - no record keeps local progress and pushes it`() {
        val offline = ProgressState(locatorJson = "{}", totalProgression = 0.1, status = ReadStatus.READING, dirty = true)
        val r = applyGet(offline, null, US)
        assertEquals(2, r.row); assertTrue(r.push); assertTrue(r.state.hydrated)
        assertEquals(0.1, r.state.totalProgression, 0.0); assertNull(r.state.baseline)
        assertFalse(applyGet(ProgressState(), null, US).push)
    }

    @Test fun `row 2 - a server that lost its records doesn't take the only copy of her place`() {
        val record = ServerRecord("/body/DocFragment[4]", 0.61, 1, "KO")
        val adopted = ProgressRules.applyGet(ProgressState(), record, "me").state
        val after = ProgressRules.applyGet(adopted, null, "me")
        assertEquals(2, after.row); assertEquals(record, after.state.baseline); assertFalse(after.push)
        // Once she has a place of her own, that one counts and the old record is history.
        val turned = ProgressRules.applyGet(ProgressRules.localSave(adopted, Place("{}", 4, 0.62)), null, "me")
        assertNull(turned.state.baseline); assertTrue(turned.push)
    }

    @Test fun `adopting counts as a change, but only when it moves her`() {
        val record = ServerRecord("/body/DocFragment[4]", 0.61, 1, "KO")
        val adopted = ProgressRules.adopt(ProgressState(localRevision = 5), record)
        assertEquals(6, adopted.localRevision); assertEquals(6, ProgressRules.adopt(adopted, record).localRevision)
        assertEquals(7, ProgressRules.adopt(adopted.copy(locatorJson = "{}"), record).localRevision)
        assertEquals(7, ProgressRules.adopt(adopted, record.copy(progress = "/body/DocFragment[4]/body/p[9]/text().0")).localRevision)
        assertEquals(6, ProgressRules.adopt(adopted, record.copy(timestamp = 99, deviceId = "other")).localRevision)
    }

    @Test fun onlyADirectMoveAfterManualCompletionReopensTheBook() {
        val marked = reading40.copy(status = ReadStatus.FINISHED, markPending = true)
        val newPage = Place("next", 5, .51)
        assertEquals(marked, ProgressRules.turned(marked, Place("{}", null, .4)))
        assertEquals(ReadStatus.FINISHED, OnePlace.follow(marked, newPage).status)
        assertEquals(ReadStatus.READING, ProgressRules.turned(marked, newPage).status)
        val natural = ProgressRules.finish(marked, 999L, explicit = false)
        val moved = ProgressRules.turned(natural, newPage)
        assertEquals(ReadStatus.FINISHED, moved.status)
        assertEquals(999L, moved.finishedAt)
    }

    @Test fun `the page that's already saved changes nothing`() {
        val saved = ProgressRules.localSave(ProgressState(), Place("{}", 4, 0.62)).copy(dirty = false)
        assertEquals(saved, ProgressRules.localSave(saved, Place("{}", 4, 0.62)))
        assertTrue(ProgressRules.localSave(saved, Place("{ }", 4, 0.63)).dirty)
    }

    @Test fun `row 3 - with no local position the server is adopted silently`() {
        val r = applyGet(ProgressState(), koreader(0.61), US)
        assertEquals(3, r.row); assertFalse(r.push)
        assertEquals(ReadStatus.READING, r.state.status); assertEquals(0.61, r.state.totalProgression, 0.0)
        assertEquals(koreader(0.61), r.state.baseline)
        assertNull(r.state.locatorJson); assertFalse(r.state.dirty)
    }

    @Test fun `row 3 - 100 percent is finished and 0 percent is not started`() {
        assertEquals(ReadStatus.FINISHED, applyGet(ProgressState(), koreader(1.0), US).state.status)
        assertEquals(ReadStatus.NOT_STARTED, applyGet(ProgressState(), koreader(0.0), US).state.status)
    }

    @Test fun `row 4 - an unchanged server lets unsent progress go out`() {
        val r = applyGet(reading40.copy(dirty = true, totalProgression = 0.45), ServerRecord("/body/DocFragment[9]", 0.40, 5, US), US)
        assertEquals(4, r.row); assertTrue(r.push); assertEquals(0.45, r.state.totalProgression, 0.0)
        assertFalse(applyGet(reading40, ServerRecord("/body/DocFragment[9]", 0.40, 5, US), US).push)
    }

    @Test fun `row 4 - a shifted timestamp alone is not a change`() {
        val adopted = reading40.copy(baseline = koreader(0.61, at = 1000))
        assertEquals(4, applyGet(adopted, koreader(0.61, at = 1000 - 5 * 3600), US).row)
    }

    @Test fun `row 4 - our own record is never a conflict`() {
        assertEquals(4, applyGet(reading40, ServerRecord("/body/DocFragment[12]", 0.52, 9, US), US).row)
    }

    @Test fun `row 5 - another device moved, so she is asked and nothing is pushed`() {
        val r = applyGet(reading40.copy(dirty = true), koreader(0.61), US)
        assertEquals(5, r.row); assertFalse(r.push)
        assertEquals(koreader(0.61), r.state.conflict)
        assertEquals(reading40.baseline, r.state.baseline); assertTrue(r.state.dirty)
    }

    @Test fun `row 5 - reinstall, a page turned first, then her old record arrives`() {
        val turned = ProgressState(locatorJson = "{}", totalProgression = 0.01, status = ReadStatus.READING, dirty = true)
        val old = ServerRecord("/body/DocFragment[20]", 0.61, 1, "device-before-reinstall")
        val r = applyGet(turned, old, US)
        assertEquals(5, r.row); assertFalse(r.push)
    }

    @Test fun `rows 1 to 4 clear an old conflict`() {
        val old = koreader(0.7)
        assertNull(applyGet(reading40.copy(conflict = old), null, US).state.conflict)
        assertNull(applyGet(ProgressState(conflict = old), koreader(0.61), US).state.conflict)
        assertNull(applyGet(reading40.copy(conflict = old), reading40.baseline, US).state.conflict)
    }

    @Test fun `accepting a 0 percent record means not started, opening at the start`() {
        val s = ProgressRules.adopt(reading40.copy(finishedAt = 5), koreader(0.0))
        assertEquals(ReadStatus.NOT_STARTED, s.status); assertNull(s.locatorJson); assertNull(s.finishedAt)
    }

    @Test fun `readbooks never overrules unsent state or a local position`() {
        assertEquals(ReadStatus.FINISHED, ProgressRules.importFinished(ProgressState()).status)
        assertEquals(reading40, ProgressRules.importFinished(reading40))
        val markedUnread = ProgressState(dirty = true, markPending = true)
        assertEquals(markedUnread, ProgressRules.importFinished(markedUnread))
        assertNull(ProgressRules.importFinished(ProgressState()).finishedAt)
    }

    @Test fun `the payload comes from the status, and reading never reaches 99 percent`() {
        assertEquals(PushPayload("/body/DocFragment[50]", 1.0), ProgressRules.payload(ProgressState(status = ReadStatus.FINISHED), 50))
        assertEquals(PushPayload("/body/DocFragment[1]", 0.0), ProgressRules.payload(ProgressState(totalProgression = 0.4), 50))
        assertEquals(PushPayload("/body/DocFragment[3]", 0.4), ProgressRules.payload(reading40.copy(spineIndex = 3), 50))
        assertEquals(0.98, ProgressRules.payload(reading40.copy(spineIndex = 50, totalProgression = 0.9999), 50)!!.percentage, 0.0)
        assertNull(ProgressRules.payload(reading40, 50))
    }

    @Test fun `a page turned during a push stays unsent`() {
        val sent = ServerRecord("/body/DocFragment[9]", 0.40, null, US)
        val now = reading40.copy(dirty = true, markPending = true, localRevision = 8)
        assertFalse(ProgressRules.afterPush(now, 8, sent).dirty); assertFalse(ProgressRules.afterPush(now, 8, sent).markPending)
        val newer = ProgressRules.afterPush(now, 7, sent)
        assertTrue(newer.dirty); assertTrue(newer.markPending); assertEquals(sent, newer.baseline)
    }
}
