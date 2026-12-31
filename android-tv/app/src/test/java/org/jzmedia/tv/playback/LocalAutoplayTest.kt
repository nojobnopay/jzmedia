package org.jzmedia.tv.playback

import org.junit.Assert.*
import org.junit.Test

class LocalAutoplayTest {
    @Test fun localPreferencesStayIndependentOfModeServerAndOnlinePlayback() {
        val server = "http://tv.test"
        val normal = localAutoplayKey(server, null)
        assertEquals(normal, localAutoplayKey(server, "normal"))
        assertNotEquals(normal, localAutoplayKey("http://other.test", "normal"))
        assertNotEquals(normal, localAutoplayKey(server, "private"))
        assertNotEquals(normal, localAutoplayKey(server, "children"))
        assertTrue(normal.startsWith("autoNext."))
        assertFalse(normal.contains(server))
        assertEquals("本地剧集连播 · 开启", localAutoplayLabel(true))
        assertEquals("本地剧集连播 · 关闭", localAutoplayLabel(false))
    }
}
