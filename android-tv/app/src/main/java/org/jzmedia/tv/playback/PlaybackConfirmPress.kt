package org.jzmedia.tv.playback

/** Retain a handled confirm press until release, even if it reveals a newly focused button. */
internal class PlaybackConfirmPress {
    private var handledKey: Int? = null

    fun handle(keyCode: Int) { handledKey = keyCode }

    fun consume(keyCode: Int, released: Boolean, firstDown: Boolean = false): Boolean {
        if (handledKey != keyCode) return false
        // The focus handoff can lose the release. A fresh press belongs to the new target.
        if (released || firstDown) handledKey = null
        return !firstDown
    }
}
