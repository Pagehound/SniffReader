package codes.noli.sniffreader.listen

import codes.noli.sniffreader.data.pagehound.PagehoundError
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class HostedPlaybackErrorTest {
    @Test fun distinguishARejectedSessionFromConnectivityEvenWhenWrapped() {
        fun trouble(code: Int) = pagehoundTrouble(IllegalStateException(IOException(PagehoundError(code))))
        assertEquals(VoiceTrouble.SIGN_IN_AGAIN, trouble(401))
        for (status in listOf(403, 404, 410)) assertEquals(VoiceTrouble.GONE, trouble(status))
        assertEquals(VoiceTrouble.OTHER, trouble(503))
        assertNull(pagehoundTrouble(IOException("disconnected")))
    }
}
