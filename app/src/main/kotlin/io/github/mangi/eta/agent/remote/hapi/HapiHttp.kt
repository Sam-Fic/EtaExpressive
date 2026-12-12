package io.github.mangi.eta.agent.remote.hapi

import io.github.mangi.eta.agent.remote.RemoteHttpClient
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** 非 2xx 的 REST 响应。带上状态码与响应体：`409 session_inactive` 这类要靠 body 分辨。 */
internal class HapiHttpException(
    val code: Int,
    val body: String = "",
) : Exception("HTTP $code")

/** 「会话休眠」的机器可读 code，服务端在 409 的 body 里给（`{"error":…,"code":"session_inactive"}`）。 */
internal const val HAPI_SESSION_INACTIVE = "session_inactive"

/**
 * 是不是「会话休眠」。
 *
 * 只看状态码不够：同一个 409 还用于 `resume_unavailable` 与并发冲突，那些 resume 不了、
 * 重发也不会成功。所以必须认 body 里的 code——**这是唯一能把「可以自愈的休眠」和
 * 「真的发不出去」分开的地方**，混在一起的代价是对着一条永远失败的会话反复重试。
 */
internal fun HapiHttpException.isSessionInactive(): Boolean =
    code == 409 && body.contains(HAPI_SESSION_INACTIVE, ignoreCase = true)

/**
 * HAPI 的 HTTP 层。
 *
 * **复用 [RemoteHttpClient]**，不新建客户端：适用范围仍是局域网，[RemoteHttpClient]
 * 里的三条判断在这里全部成立且必要——绕过系统代理（代理不认识内网地址）、
 * 8 秒连接超时（局域网可达性是毫秒级）、连接池压在对端 keep-alive 之下（Bun 默认 5 秒）。
 *
 * 只加一处：**SSE 单独一条 `readTimeout = 0` 的客户端**。30 秒读超时对长连接是致命的——
 * 它会在没有任何数据的时候把连接掐掉，而 HAPI 的空闲帧间隔本来就有 30 秒。
 */
internal class HapiHttp(private val origin: HttpUrl) {

    val client: OkHttpClient = RemoteHttpClient.client

    val sseClient: OkHttpClient = RemoteHttpClient.client.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    /** 拼一个绝对地址；[segments] 逐个 `addPathSegment`，避免手拼路径漏斜杠。 */
    fun url(vararg segments: String): HttpUrl = origin.newBuilder().apply {
        segments.forEach { addPathSegment(it) }
    }.build()

    fun origin(): HttpUrl = origin

    /**
     * `GET /health`：**免鉴权**，用来确认「这是个 HAPI hub」以及它的协议版本。
     *
     * 单独一个方法是因为它跟其它请求的性质不同：它成功不代表令牌对，
     * 失败则一定是「这地址不是 hub」或「hub 版本不兼容」，两者处置完全不同。
     */
    suspend fun health(): HapiHealth {
        val request = Request.Builder()
            .url(url("health"))
            .get()
            .header("accept", "application/json")
            .build()
        val text = executeText(request)
        return hapiJson.decodeFromString(HapiHealth.serializer(), text)
    }

    /** 带鉴权的 GET；遇到 401 换一次令牌重试（只一次，避免令牌错时打成死循环）。 */
    suspend fun getText(
        path: List<String>,
        auth: HapiAuth,
        query: Map<String, String> = emptyMap(),
    ): String {
        var token = auth.token()
        var response = execute(buildGet(path, query, token))
        if (response.code == HTTP_UNAUTHORIZED) {
            response.close()
            token = auth.refresh(token)
            response = execute(buildGet(path, query, token))
        }
        response.use { r ->
            if (!r.isSuccessful) throw HapiHttpException(r.code, r.peekBodyString())
            return r.body.string().orEmpty()
        }
    }

    /** 带鉴权的 POST（JSON 体）。成功返回响应体，非 2xx 抛 [HapiHttpException]。 */
    suspend fun postJson(
        path: List<String>,
        auth: HapiAuth,
        body: String,
    ): String {
        var token = auth.token()
        var response = execute(buildPost(path, token, body))
        if (response.code == HTTP_UNAUTHORIZED) {
            response.close()
            token = auth.refresh(token)
            response = execute(buildPost(path, token, body))
        }
        response.use { r ->
            if (!r.isSuccessful) throw HapiHttpException(r.code, r.peekBodyString())
            return r.body.string().orEmpty()
        }
    }

    private fun buildGet(path: List<String>, query: Map<String, String>, token: String): Request {
        val url = origin.newBuilder().apply {
            path.forEach { addPathSegment(it) }
            query.forEach { (name, value) -> addQueryParameter(name, value) }
        }.build()
        return Request.Builder()
            .url(url)
            .get()
            .header("accept", "application/json")
            .header("authorization", "Bearer $token")
            .build()
    }

    private fun buildPost(path: List<String>, token: String, body: String): Request {
        val url = origin.newBuilder().apply { path.forEach { addPathSegment(it) } }.build()
        return Request.Builder()
            .url(url)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .header("accept", "application/json")
            .header("authorization", "Bearer $token")
            .build()
    }

    private suspend fun executeText(request: Request): String =
        execute(request).use { r ->
            if (!r.isSuccessful) throw HapiHttpException(r.code, r.peekBodyString())
            r.body.string().orEmpty()
        }

    private suspend fun execute(request: Request): Response =
        withContext(Dispatchers.IO) { client.newCall(request).execute() }

    private companion object {
        const val HTTP_UNAUTHORIZED = 401
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}

/** 读一小段响应体做错误说明；长响应截断，免得把整页 HTML 塞进日志。 */
private fun Response.peekBodyString(limit: Long = 400L): String =
    runCatching { peekBody(limit).string() }.getOrDefault("")
