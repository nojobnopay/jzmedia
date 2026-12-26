package org.jzmedia.tv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import okhttp3.Call
import okhttp3.Cache
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONObject
import org.jzmedia.tv.BuildConfig
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ApiException(val status: Int, message: String, val code: String = "") : IOException(message)

/** One server origin per connection. Redirects deliberately never carry credentials elsewhere. */
class JzApi(address: String, val token: String = "", viewing: ViewingSession? = null,
            private val initialViewingToken: String = "", initialOnlineVod: Boolean = false,
            initialAiDiscovery: Boolean = false, connectionPool: ConnectionPool = ConnectionPool(),
            private val posterCache: Cache? = null) {
    var viewing: ViewingSession? by mutableStateOf(viewing)
        private set
    var supportsOnlineVod: Boolean by mutableStateOf(initialOnlineVod)
        private set
    var supportsLiveTv: Boolean by mutableStateOf(false)
        private set
    var supportsAiDiscovery: Boolean by mutableStateOf(initialAiDiscovery)
        private set
    var supportsLocalWatchlist: Boolean by mutableStateOf(false)
        private set
    var supportsOnlineAlternatives: Boolean by mutableStateOf(false)
        private set
    var supportsAlternativeTasks: Boolean by mutableStateOf(false)
        private set
    fun updateViewingMetadata(session: ViewingSession) {
        check(viewing?.mode == session.mode && viewing?.generation == session.generation && viewingToken == session.token)
        viewing = session
    }
    private val locked = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val viewingLocked = locked.asSharedFlow()
    val viewingToken: String get() = viewing?.token ?: initialViewingToken
    val cacheScope: String = java.util.UUID.randomUUID().toString()
    private val privateSearchEntries = mutableMapOf<String, String>()
    val privateHistory: SearchHistoryStore by lazy {
        SearchHistoryStore({ privateSearchEntries[it] }, { key, value ->
            if (value == null) privateSearchEntries.remove(key) else privateSearchEntries[key] = value
        })
    }
    fun clearPrivateHistory() { privateSearchEntries.clear() }
    val baseUrl: String = normalizeServerUrl(address)
    private val base: HttpUrl = baseUrl.toHttpUrlOrNull()!!
    private val client = OkHttpClient.Builder()
        .connectionPool(connectionPool)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    // Probe/transcode/subtitle extraction may legitimately take longer than browsing.
    private val playbackClient = client.newBuilder()
        .readTimeout(150, TimeUnit.SECONDS).callTimeout(180, TimeUnit.SECONDS).build()
    private val posterClient by lazy { posterCache?.let { PosterCache.client(client, it) } }
    // The server can spend up to 180 seconds extracting a cold embedded SUP.
    private val pgsClient by lazy {
        client.newBuilder().readTimeout(210, TimeUnit.SECONDS).callTimeout(300, TimeUnit.SECONDS).build()
    }
    // Online catalogue work has a server-side 30-second operation deadline.
    private val onlineClient = client.newBuilder()
        .readTimeout(35, TimeUnit.SECONDS).callTimeout(35, TimeUnit.SECONDS).build()
    // A reviewed save must not depend on a catalogue socket that went idle
    // while the user read the domains. Keep the shared dispatcher for cancel.
    private val onlineWriteClient = onlineClient.newBuilder()
        .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
        .retryOnConnectionFailure(false).build()
    private val discoveryClient by lazy {
        client.newBuilder().readTimeout(150, TimeUnit.SECONDS).callTimeout(150, TimeUnit.SECONDS)
            .cookieJar(DiscoveryCookies(base.resolve(DISCOVERY_PATH.trimStart('/'))!!)).retryOnConnectionFailure(false).build()
    }

    init {
        require(token.length <= 4096 && token.none { it == '\r' || it == '\n' }) { "访问令牌格式无效" }
        require(viewingToken.length <= 4096 && viewingToken.none { it == '\r' || it == '\n' }) { "观看模式会话格式无效" }
    }

    /** Reuse the handshake from /decide. Stream cancellation must not affect other API calls,
     * and the ordinary 20-second call deadline must never limit the length of a movie. */
    internal fun newLocalStreamClient(): OkHttpClient = client.newBuilder()
        .dispatcher(Dispatcher())
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val url = chain.request().url.toString()
            try { absoluteUrl(url) }
            catch (error: IllegalArgumentException) { throw IOException("播放地址不属于当前服务器", error) }
            val builder = chain.request().newBuilder()
            authHeadersFor(url).forEach { (name, value) -> builder.header(name, value) }
            val response = chain.proceed(builder.build())
            if (response.isRedirect) {
                response.close()
                throw IOException("播放地址发生重定向，请检查服务器地址")
            }
            response
        }.build()

    fun absoluteUrl(path: String): String {
        require(!path.contains('\\')) { "服务器资源地址无效" }
        val url = if (path.startsWith("http://") || path.startsWith("https://")) {
            path.toHttpUrlOrNull()
        } else {
            require(!path.startsWith("//")) { "服务器资源地址无效" }
            base.resolve(path.trimStart('/'))
        } ?: throw IllegalArgumentException("服务器资源地址无效")
        require(isAllowed(url)) { "资源地址不属于当前服务器" }
        return url.toString()
    }

    fun authHeadersFor(url: String): Map<String, String> {
        val target = url.toHttpUrlOrNull() ?: return emptyMap()
        if (!isAllowed(target)) return emptyMap()
        return buildMap {
            if (token.isNotEmpty()) put("X-Api-Token", token)
            put("X-Viewing-Client", "tv")
            if (viewingToken.isNotEmpty()) put("X-Viewing-Session", viewingToken)
        }
    }

    private fun isAllowed(url: HttpUrl): Boolean =
        url.scheme == base.scheme && url.host == base.host && url.port == base.port &&
            url.username.isEmpty() && url.password.isEmpty() && url.fragment == null &&
            url.encodedPath.startsWith(base.encodedPath)

    suspend fun get(path: String): JSONObject = json("GET", path)
    suspend fun post(path: String, body: JSONObject = JSONObject()): JSONObject = json("POST", path, body)
    suspend fun getPlayback(path: String): JSONObject = json("GET", path, longRequest = true)
    suspend fun postPlayback(path: String, body: JSONObject = JSONObject()): JSONObject = json("POST", path, body, longRequest = true)
    suspend fun delete(path: String): JSONObject = json("DELETE", path)
    suspend fun patch(path: String, body: JSONObject): JSONObject = json("PATCH", path, body)
    suspend fun postReceiver(path: String, receiverToken: String, body: JSONObject): JSONObject =
        json("POST", path, body, receiverToken = checkedReceiverToken(receiverToken))
    suspend fun deleteReceiver(path: String, receiverToken: String): JSONObject =
        json("DELETE", path, receiverToken = checkedReceiverToken(receiverToken))
    private fun checkedReceiverToken(value: String): String = value.also {
        require(it.isNotBlank() && it.length <= 512 && it.none { c -> c == '\r' || c == '\n' }) { "电视接收凭据无效" }
    }
    fun readViewingSession(value: JSONObject): ViewingSession = try { ViewingSession.fromJson(value, viewingToken) }
    catch (e: ApiException) { if (e.code == "viewing_locked") locked.tryEmit(Unit); throw e }
    fun withViewing(value: JSONObject): JzApi = withViewingSession(readViewingSession(value))
    private fun copyConnection(session: ViewingSession?, viewingCredential: String = "") =
        // Share only transport sockets. Session cancellation still has its own dispatcher.
        JzApi(baseUrl, token, session, viewingCredential, supportsOnlineVod, supportsAiDiscovery, client.connectionPool, posterCache)
            .also {
                it.supportsLiveTv = supportsLiveTv
                it.supportsOnlineAlternatives = supportsOnlineAlternatives
                it.supportsAlternativeTasks = supportsAlternativeTasks
                it.supportsLocalWatchlist = supportsLocalWatchlist
            }
    fun withViewingSession(session: ViewingSession): JzApi = copyConnection(session)
    fun withViewingToken(credential: String): JzApi = copyConnection(null, credential)
    fun cancelRequests() { client.dispatcher.cancelAll(); playbackClient.dispatcher.cancelAll(); onlineClient.dispatcher.cancelAll() }
    internal suspend fun requestLive(method: String, path: String, body: JSONObject? = null): JSONObject {
        require(path.startsWith("/api/live/"))
        if (!supportsLiveTv) throw ApiException(404, "请升级服务端以使用电视直播")
        if (viewing?.mode == "children") throw ApiException(403, "儿童模式不提供电视直播")
        val create = method == "POST" && path == "/api/live/sessions"
        return json(method, path, body, requestClient = if (create) onlineWriteClient else client,
            retryConnectionFailure = !create)
    }
    internal suspend fun requestOnline(method: String, path: String, body: JSONObject? = null,
                                       scopeToken: String? = null, retryConnectionFailure: Boolean = true,
                                       cacheOnly: Boolean = false, recommendation: String? = null): JSONObject {
        require(path.startsWith("/api/online/")) { "在线请求地址无效" }
        require(scopeToken == null || Regex("[0-9a-f]{64}").matches(scopeToken)) { "在线状态身份无效" }
        require(!cacheOnly || method == "POST" && path == "/api/online/sessions")
        return json(method, path, body, requestClient = if (retryConnectionFailure) onlineClient else onlineWriteClient, scopeToken = scopeToken,
            retryConnectionFailure = retryConnectionFailure, cacheOnly = cacheOnly, recommendation = recommendation)
    }
    internal suspend fun discoveryResults(body: JSONObject, refresh: Boolean): JSONObject {
        if (viewing?.mode == "children") throw ApiException(403, "儿童模式暂不提供智能找片", "children_restricted")
        if (!supportsAiDiscovery) throw ApiException(404, "请升级 jzmedia 服务端以使用智能找片")
        val path = if (refresh) "$DISCOVERY_PATH/refresh" else DISCOVERY_PATH
        return json("POST", path, body, requestClient = discoveryClient, retryConnectionFailure = false)
    }
    internal suspend fun requestWatchlist(method: String, path: String): JSONObject =
        json(method, path, if (method == "PUT") JSONObject() else null, watchlistScoped = true)
    suspend fun getText(path: String): String = execute("GET", path, null, 16 * 1024 * 1024, longRequest = true).toString(Charsets.UTF_8)
    suspend fun getBytes(path: String): ByteArray = execute("GET", path, null, 4 * 1024 * 1024)
    internal suspend fun getPosterBytes(path: String, card: Boolean = false): ByteArray {
        // Select the variant only for library files. Cache eligibility uses the original
        // untrusted path, so an arbitrary query string can never opt into disk caching.
        val resource = if (card && path.startsWith("/posters/") && '?' !in path && '#' !in path)
            "$path?thumb=card" else path
        return execute("GET", resource, null, 4 * 1024 * 1024,
            requestClient = if (PosterCache.allowed(path, viewing)) posterClient else null)
    }
    // CJK font collections can exceed the artwork limit; first access extracts MKV attachments.
    suspend fun getFontBytes(path: String): ByteArray = execute("GET", path, null, 32 * 1024 * 1024, longRequest = true)

    /** The caller owns the temp file. A late HTTP callback must never reopen it after cancellation. */
    suspend fun downloadPgs(path: String, destination: File) {
        withContext(Dispatchers.IO) {
            destination.outputStream().use { output ->
                execute("GET", path, null, 128 * 1024 * 1024, requestClient = pgsClient, output = output)
            }
        }
    }

    private suspend fun json(method: String, path: String, body: JSONObject? = null, longRequest: Boolean = false,
                             receiverToken: String? = null, requestClient: OkHttpClient? = null,
                             scopeToken: String? = null, retryConnectionFailure: Boolean = true,
                             cacheOnly: Boolean = false, recommendation: String? = null,
                             watchlistScoped: Boolean = false): JSONObject {
        val bytes = execute(method, path, body, 8 * 1024 * 1024, longRequest, receiverToken,
            requestClient, scopeToken, retryConnectionFailure, cacheOnly, recommendation, watchlistScoped)
        fun parse(): JSONObject = try {
            val text = bytes.toString(Charsets.UTF_8)
            if (text.isBlank()) JSONObject() else JSONObject(text)
        } catch (_: Exception) { throw ApiException(0, "服务器返回了无法识别的数据") }
        // Avoid a new cancellation point between creating a playback session and handing it to its owner.
        return if (method == "GET" && bytes.size >= 8192) withContext(Dispatchers.Default) { parse() } else parse()
    }

    private suspend fun execute(method: String, path: String, body: JSONObject?, maxBytes: Int, longRequest: Boolean = false,
                                receiverToken: String? = null, requestClient: OkHttpClient? = null,
                                scopeToken: String? = null, retryConnectionFailure: Boolean = true,
                                cacheOnly: Boolean = false, recommendation: String? = null,
                                watchlistScoped: Boolean = false, output: OutputStream? = null): ByteArray =
        suspendCancellableCoroutine { continuation ->
            val url = absoluteUrl(path)
            val request = Request.Builder().url(url).header("Accept", "application/json, text/plain, */*")
                .header("User-Agent", "jzmedia-android-tv/${BuildConfig.VERSION_NAME}")
            authHeadersFor(url).forEach { (key, value) -> request.header(key, value) }
            if (receiverToken != null) request.header("X-Receiver-Token", receiverToken)
            if (scopeToken != null) request.header("X-Online-State-Scope", scopeToken)
            if (watchlistScoped) {
                val session = viewing
                request.header("X-Watchlist-Mode", session?.mode ?: "normal")
                request.header("X-Watchlist-Generation", (session?.generation ?: 0L).toString())
            }
            if (recommendation != null) {
                require(method == "POST" && path == "/api/online/sessions" && supportsAlternativeTasks)
                request.header("X-Online-Recommendation", checkedRecommendation(recommendation))
            }
            if (cacheOnly) request.header("X-Online-Cache-Only", "true")
            if (method == "POST" && path == "/api/online/sessions" && (supportsOnlineAlternatives || supportsAlternativeTasks))
                request.header("X-Online-Playback-Context", "cache")
            val encoded = body?.toString()?.toRequestBody("application/json; charset=utf-8".toMediaType())
            val payload = if (!retryConnectionFailure && encoded != null) object : RequestBody() {
                override fun contentType() = encoded.contentType()
                override fun contentLength() = encoded.contentLength()
                override fun writeTo(sink: BufferedSink) = encoded.writeTo(sink)
                // HTTP follow-ups such as 503/Retry-After must not replay a save or model request.
                override fun isOneShot() = true
            } else encoded
            request.method(method, payload)
            val selectedClient = requestClient ?: if (longRequest) playbackClient else client
            val call = selectedClient.newCall(request.build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(ApiException(0,
                        if (e is InterruptedIOException) "服务器响应超时，请重试或检查网络"
                        else "无法连接服务器，请检查地址、网络或服务器状态", "connection_failed"))
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val bytes = response.use {
                            if (!it.isSuccessful) {
                                val raw = it.body?.source()?.let { source ->
                                    source.request(8193)
                                    if (source.buffer.size <= 8192) source.readUtf8() else ""
                                }.orEmpty()
                                val code = runCatching {
                                    JSONObject(raw).let { error -> error.text("code").ifBlank { error.optJSONObject("detail")?.text("code").orEmpty() } }
                                }.getOrDefault("")
                                if (code == "viewing_locked") locked.tryEmit(Unit)
                                throw ApiException(it.code, viewingErrorMessage(code) ?: when (it.code) {
                                401, 403 -> "访问被拒绝，请检查连接中的访问令牌"
                                404 -> "内容不存在，或服务器尚未支持此功能"
                                409 -> "媒体状态已变化，请返回刷新后重试"
                                429 -> "服务器任务较多，请稍后重试"
                                503 -> "服务器或媒体暂不可用，请检查连接后重试"
                                in 300..399 -> "服务器发生重定向，请在连接中填写最终地址"
                                else -> "请求失败（${it.code}），请稍后重试"
                                }, code)
                            }
                            val responseBody = it.body ?: throw ApiException(0, "服务器返回了空响应")
                            val source = responseBody.source()
                            if (output == null) {
                                if (source.request(maxBytes.toLong() + 1)) throw ApiException(0, "服务器响应过大")
                                source.readByteArray()
                            } else {
                                if (responseBody.contentLength() > maxBytes) throw ApiException(0, "服务器响应过大")
                                val buffer = ByteArray(32 * 1024)
                                var remaining = maxBytes
                                while (continuation.isActive) {
                                    val count = source.read(buffer)
                                    if (count < 0) break
                                    if (count > remaining) throw ApiException(0, "服务器响应过大")
                                    output.write(buffer, 0, count)
                                    remaining -= count
                                }
                                ByteArray(0)
                            }
                        }
                        val resourcePath = path.substringBefore('?')
                        if (method == "POST" && resourcePath in setOf("/api/online/sessions", "/api/online/playback/alternative-tasks", "/api/live/sessions")) {
                            continuation.resume(bytes) { _, body, _ -> releaseUndeliveredResult(resourcePath, body) }
                        } else if (continuation.isActive) continuation.resume(bytes)
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(
                            if (e is ApiException) e else ApiException(0, "读取服务器响应失败，请重试",
                                if (e is IOException) "connection_failed" else ""),
                        )
                    }
                }
            })
        }

    private fun releaseUndeliveredResult(path: String, payload: ByteArray) {
        val session = path.endsWith("/sessions")
        val id = runCatching { JSONObject(payload.toString(Charsets.UTF_8)).getString(if (session) "session_id" else "task_id") }
            .getOrNull() ?: return
        if ((session && !ONLINE_OPAQUE.matches(id)) || (!session && runCatching { checkedRecommendation(id) }.isFailure)) return
        val url = absoluteUrl("$path/$id")
        val request = Request.Builder().url(url).delete()
        authHeadersFor(url).forEach { (key, value) -> request.header(key, value) }
        onlineWriteClient.newCall(request.build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = Unit
            override fun onResponse(call: Call, response: Response) = response.close()
        })
    }

    suspend fun checkConnection(savedServerId: String? = null): JSONObject {
        fun checked(info: JSONObject): JSONObject {
            if (info.optInt("protocol_version") != 1) throw ApiException(0, "服务器版本不兼容，请更新 jzmedia 服务端")
            return info
        }
        val initial = if (savedServerId.isNullOrBlank()) checked(get("/api/stream/client-info")) else null
        val check = checked(post("/api/stream/client-check", JSONObject().put("client", "android_tv").put("protocol_version", 1)))
        // Current servers return the same metadata from both endpoints. Older checks may only
        // confirm authentication, so never infer that viewing protection is absent from them.
        val info = initial ?: check.takeIf { it.text("server_id") == savedServerId && supportsViewingModes(it) }
            ?: checked(get("/api/stream/client-info"))
        supportsOnlineVod = org.jzmedia.tv.data.supportsOnlineVod(info)
        supportsLiveTv = supportsServerFeature(info, "live_tv")
        supportsOnlineAlternatives = supportsServerFeature(info, "online_alternatives")
        supportsAlternativeTasks = supportsServerFeature(info, "online_alternatives_v2")
        supportsAiDiscovery = supportsAiDiscovery(info)
        supportsLocalWatchlist = supportsServerFeature(info, "local_watchlist")
        return info
    }

    companion object {
        fun normalizeServerUrl(input: String): String {
            val text = input.trim()
            require(!text.contains('\\')) { "服务器地址格式无效" }
            val url = text.toHttpUrlOrNull() ?: throw IllegalArgumentException("请输入完整地址，例如 http://192.168.1.10:8080")
            require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
                "服务器地址不能包含用户名、密码、查询参数或片段"
            }
            return url.newBuilder().encodedPath(url.encodedPath.trimEnd('/') + "/").build().toString()
        }
    }
}
