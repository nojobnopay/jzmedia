package org.jzmedia.tv.playback

import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class TvVideoSurfaceTest {
    @androidx.annotation.OptIn(UnstableApi::class)
    @Test fun onlyVideoAndNativeSubtitlesAreInflatedAndFocusStaysWithCompose() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val view = createTvPlayerView(instrumentation.targetContext)
            assertTrue(view.videoSurfaceView is SurfaceView)
            assertNotNull(view.subtitleView)
            assertFalse(view.useController)
            assertNull(view.findViewById<View>(androidx.media3.ui.R.id.exo_controller))
            assertFalse(view.isFocusable)
            assertEquals(ViewGroup.FOCUS_BLOCK_DESCENDANTS, view.descendantFocusability)
        }
    }
}
