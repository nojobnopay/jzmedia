package org.jzmedia.tv.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.ensureActive
import org.jzmedia.tv.data.ApiException

internal enum class PosterSize(private val maxEdge: Int, private val maxPixels: Int) {
    CARD(640, 640 * 640),
    BACKDROP(1920, 1920 * 1080);

    /** Power-of-two subsampling preserves aspect ratio and stays inside both bounds. */
    fun sampleSize(width: Int, height: Int): Int {
        require(width > 0 && height > 0)
        var w = width.toLong()
        var h = height.toLong()
        var sample = 1
        while (maxOf(w, h) > maxEdge || w * h > maxPixels) {
            w = (w + 1) / 2
            h = (h + 1) / 2
            sample *= 2
        }
        return sample
    }
}

/** A slow movie backdrop may require an upstream fetch. Show the local cover while it loads. */
internal suspend fun <T : Any> loadHomeArtwork(
    backdrop: String, poster: String, allowPreview: Boolean, preview: (T) -> Unit, load: suspend (String) -> T?,
): T? = coroutineScope {
    if (!allowPreview || backdrop.isBlank() || poster.isBlank() || backdrop == poster) {
        return@coroutineScope loadPosterWithFallback(backdrop, poster, { _, _ -> }, load)
    }
    val missing = CompletableDeferred<Unit>()
    val cover = async {
        withTimeoutOrNull(150L) { missing.await() }
        loadPosterWithFallback(poster, "", { _, _ -> }, load)?.also(preview)
    }
    var denied = false
    val wide = loadPosterWithFallback(backdrop, "", { _, error ->
        denied = error is ApiException && error.status in listOf(401, 403)
    }, load)
    if (wide != null || denied) {
        cover.cancel()
        wide
    } else {
        missing.complete(Unit)
        cover.await()
    }
}

/** Tries distinct, nonblank paths in order. A null result means decoding failed. */
internal suspend fun <T : Any> loadPosterWithFallback(
    path: String,
    fallbackPath: String,
    onFailure: (attempt: Int, error: Exception?) -> Unit,
    load: suspend (String) -> T?,
): T? {
    currentCoroutineContext().ensureActive()
    for ((attempt, candidate) in listOf(path, fallbackPath).filter { it.isNotBlank() }.distinct().withIndex()) {
        currentCoroutineContext().ensureActive()
        val result = try {
            load(candidate).also { currentCoroutineContext().ensureActive() }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            onFailure(attempt, error)
            if (error is ApiException && (error.status == 401 || error.status == 403)) return null
            continue
        }
        if (result != null) return result
        onFailure(attempt, null)
    }
    return null
}
