package org.jzmedia.tv.playback

import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import org.jzmedia.tv.R

@UnstableApi
internal fun createTvPlayerView(context: Context): PlayerView {
    // Compose supplies the size. PlayerView overrides XML descendant focusability in its constructor.
    @Suppress("InflateParams")
    val view = LayoutInflater.from(context).inflate(R.layout.tv_player, null) as PlayerView
    view.isFocusable = false
    view.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
    return view
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun TvVideoSurface(player: Player, keepScreenOn: Boolean, keepContentOnReset: Boolean = false) {
    AndroidView(
        factory = { context ->
            createTvPlayerView(context).apply { setKeepContentOnPlayerReset(keepContentOnReset) }
        },
        modifier = Modifier.fillMaxSize(),
        update = {
            it.player = player
            it.keepScreenOn = keepScreenOn
        },
        onRelease = {
            it.keepScreenOn = false
            it.player = null
        },
    )
}
