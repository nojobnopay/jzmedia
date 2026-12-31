package org.jzmedia.tv.playback

import android.content.Context
import java.security.MessageDigest
import org.jzmedia.tv.data.JzApi

internal fun localAutoplayKey(server: String, mode: String?): String {
    val origin = MessageDigest.getInstance("SHA-256").digest(server.toByteArray())
        .joinToString("") { "%02x".format(it) }
    return "autoNext.$origin.${mode ?: "normal"}"
}

/** Scoped writes never alter the old device default inherited by other servers and modes. */
internal class LocalAutoplay(context: Context, api: JzApi) {
    private val preferences = context.getSharedPreferences("playback", Context.MODE_PRIVATE)
    private val key = localAutoplayKey(api.baseUrl, api.viewing?.mode)
    var enabled: Boolean
        get() = preferences.getBoolean(key, preferences.getBoolean("autoNext", true))
        set(value) { preferences.edit().putBoolean(key, value).apply() }
}

internal fun localAutoplayLabel(enabled: Boolean) = "本地剧集连播 · ${if (enabled) "开启" else "关闭"}"
