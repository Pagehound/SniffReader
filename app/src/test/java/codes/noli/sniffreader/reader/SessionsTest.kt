package codes.noli.sniffreader.reader

import codes.noli.sniffreader.data.OpenBook
import codes.noli.sniffreader.data.OpenBookTesting
import codes.noli.sniffreader.data.SettingsStore
import codes.noli.sniffreader.data.TextSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Starting over with a new page view while the book stays open. */
class SessionsTest : OpenBookTesting() {
    @Test fun `while it starts over there's nothing to tap, and then a book that counts`() = runBlocking {
        ready(); val file = BookFile.open(androidx.test.core.app.ApplicationProvider.getApplicationContext(), h.files.epub(h.accounts.current()!!, 1))!!; val go = CompletableDeferred<Unit>()
        val s = Sessions { go.await(); open() }; s.file = file; val old: OpenBook = open(); s.begin(old); assertSame(old, s.current.value!!.open)
        val again = async { s.reopen() }; delay(50); assertNull(s.current.value); go.complete(Unit); assertTrue(again.await()); assertTrue(old.isRetired); assertFalse(s.current.value!!.open.isRetired); assertSame(file, s.current.value!!.file); file.close()
        assertFalse(Sessions { null }.also { it.file = file }.reopen())
    }

    @Test fun `she leaves while the file is still being opened - it's closed all the same`() = runBlocking {
        ready(); val file = BookFile.open(androidx.test.core.app.ApplicationProvider.getApplicationContext(), h.files.epub(h.accounts.current()!!, 1))!!
        val s = Sessions { null }; s.close(); s.file = file; assertTrue(runCatching { file.find(codes.noli.sniffreader.domain.ServerRecord("/body/DocFragment[3]/body/p/text().6", 0.6, 1, "KO")) }.let { it.isFailure || it.getOrThrow().spot.quote == null })
    }

    @Test fun `two quick changes of the settings both count`() = runBlocking {
        h.settings.update { it.copy(text = it.text.copy(bold = true)) }; h.settings.update { it.copy(text = it.text.copy(size = 5)) }; assertEquals(TextSettings(size = 5, bold = true), h.settings.settings.first().text)
    }
}
