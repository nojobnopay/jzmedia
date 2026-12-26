package org.jzmedia.tv.playback

import android.util.Log
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.jzmedia.tv.BuildConfig
import org.jzmedia.tv.data.OnlineApi
import org.jzmedia.tv.data.OnlineIdentity
import org.jzmedia.tv.data.OnlineItemState

/** Only a resume read can race media preparation. Replaying must not erase a record on a failed probe. */
internal suspend fun localPlaybackStart(
    request: PlaybackRequest,
    prepareMedia: suspend () -> Double,
    readPosition: suspend () -> Double,
    clearPosition: suspend () -> Unit,
): Double = coroutineScope {
    val saved = if (request.position == null && request.resume) async(start = CoroutineStart.UNDISPATCHED) { readPosition() } else null
    val duration = prepareMedia()
    ensureActive()
    explicitPlaybackStart(request, duration)?.let { return@coroutineScope it }
    if (saved != null) return@coroutineScope resumePosition(saved.await(), duration)
    clearPosition()
    0.0
}

/** On an explicit play action, overlap session setup with the access and resume read.
 * The catalogue still validates the selected line before any decoder or progress writer starts. */
internal suspend fun prepareOnlinePlayback(
    online: OnlineApi,
    identity: OnlineIdentity,
    cacheOnly: Boolean,
    startup: PlaybackStartup?,
    handoff: (OnlineItemState?, PendingOnlineSession) -> Boolean,
) {
    val pending = PendingOnlineSession({ online.createSession(identity, cacheOnly = cacheOnly) },
        online::deleteSession, startup)
    var handedOff = false
    try {
        val current = online.playbackState(identity)
        currentCoroutineContext().ensureActive()
        startup?.mark("progress")
        handedOff = handoff(current, pending)
    } finally {
        if (!handedOff) pending.discard()
    }
}

/** Elapsed milestones can overlap. Only the first decoded frame ends the initial measurement. */
internal class PlaybackStartup private constructor(private val source: String) {
    private val started = System.nanoTime()
    private var finished = false

    @Synchronized fun mark(stage: String) {
        if (finished) return
        val elapsed = (System.nanoTime() - started) / 1_000_000
        Log.d("JzPlayback", "startup source=$source stage=$stage elapsedMs=$elapsed")
        if (stage == "first_frame") finished = true
    }

    companion object {
        fun start(source: String): PlaybackStartup? =
            if (BuildConfig.DEBUG) PlaybackStartup(source).also { it.mark("start") } else null
    }
}
