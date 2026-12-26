package org.jzmedia.tv.data

import okhttp3.Cache
import okhttp3.OkHttpClient
import java.io.File

/** Only the app's ordinary library covers have stable, credential-free URLs and validators. */
internal object PosterCache {
    private val cover = Regex("/posters/(?:movies|tv|backdrops|persons|stills)/[A-Za-z0-9_-]+\\.(?:jpeg|jpg|png|webp)")
    private var shared: Cache? = null

    @Synchronized fun open(directory: File): Cache =
        shared ?: Cache(File(directory, "library-covers"), 64L * 1024 * 1024).also { shared = it }

    fun allowed(path: String, viewing: ViewingSession?): Boolean =
        viewing?.mode == "normal" && !viewing.enabled && !viewing.protected && cover.matches(path)

    fun client(base: OkHttpClient, cache: Cache): OkHttpClient = base.newBuilder()
        .cache(cache)
        // Revalidate even on a warm hit. Never serve offline or bypass a new visibility check.
        .addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("Cache-Control", "max-age=0").build())
        }
        .addNetworkInterceptor { chain ->
            val result = chain.proceed(chain.request())
            // OkHttp persists request headers named in Vary. Never store credentials or cookies.
            val unsafe = result.headers("Vary").any { !it.equals("Accept-Encoding", ignoreCase = true) } ||
                result.header("Set-Cookie") != null || result.header("X-Viewing-Mode") != null
            if (unsafe || (result.code != 304 && (result.code != 200 || result.header("ETag") == null))) {
                result.newBuilder().removeHeader("Vary").removeHeader("Set-Cookie")
                    .header("Cache-Control", "no-store").build()
            } else result
        }.build()
}
