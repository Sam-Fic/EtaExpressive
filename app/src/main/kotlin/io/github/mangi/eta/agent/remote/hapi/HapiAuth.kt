package io.github.mangi.eta.agent.remote.hapi

import io.github.mangi.eta.agent.remote.RemoteFailure
import io.github.mangi.eta.core.AndroidAgentLogger
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** 鉴权环节失败的**性质**；沿用它和连接层共用一套失败分类，界面才能说清是哪一步断了。 */
internal class HapiAuthException(
    val kind: RemoteFailure.Kind,
    val detail: String? = null,
) : Exception(detail ?: kind.name)

/**
 * access token ⇄ JWT。
 *
 * HAPI 用两层令牌：用户在 hub 里拿到的 access token 是**长期**凭据，真正放进
 * `Authorization` 头的是 `POST /api/auth` 换来的 JWT（实测有效期 4 小时）。
 * 所以这里不是「配一个令牌就一直用」，而是必须管住三件事：
 *
 * 1. **到期前主动换**（[REFRESH_AHEAD_MS]）。等到 401 再换，用户会看到一次
 *    本可避免的连接中断。
 * 2. **并发只换一次**。全局事件流和会话事件流会同时撞到 401，各自去换会白白
 *    多打一次请求，更糟的是后换的令牌可能覆盖先换的、把先拿到的那条流再打死。
 *    这里用 [Mutex] + 「拿到的不是我以为的那个旧令牌就复用别人刚换的」实现单飞。
 * 3. **只认 JWT 自己的 `exp`**。不额外记「我什么时候换的」——设备休眠、时钟漂移
 *    都会让本地计时与令牌实际寿命对不上，而 `exp` 是服务端说了算的。
 */
internal class HapiAuth(
    private val origin: HttpUrl,
    private val accessToken: String,
    private val client: OkHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()

    @Volatile private var jwt: String? = null

    /** JWT 的绝对到期时刻（毫秒）。0 表示还没有可用令牌。 */
    @Volatile private var expiresAt: Long = 0L

    /** 取一个可用的 JWT；缓存已过「提前刷新」窗口时换新的。 */
    suspend fun token(): String {
        val cached = jwt
        if (cached != null && clock() < expiresAt - REFRESH_AHEAD_MS) return cached
        return exchange(stale = null)
    }

    /**
     * 服务端以 401 否定了 [stale] 之后调用。
     *
     * 传旧的令牌而不是「无条件刷新」是单飞的关键：等在锁上的第二个调用者进来时，
     * 会发现 `jwt` 已经不是自己手里那个了，直接拿走别人换好的，不再发第二次请求。
     */
    suspend fun refresh(stale: String): String = exchange(stale)

    /** 主动作废某个令牌（仅当它仍是当前令牌）。 */
    fun invalidate(token: String) {
        if (jwt == token) {
            jwt = null
            expiresAt = 0L
        }
    }

    private suspend fun exchange(stale: String?): String = mutex.withLock {
        val current = jwt
        if (current != null) {
            val usable = clock() < expiresAt - REFRESH_AHEAD_MS
            // 被别人换过了，或本来还有效（stale == null 的常规路径）→ 直接用。
            if (stale == null) {
                if (usable) return@withLock current
            } else if (current != stale) {
                return@withLock current
            }
        }

        val url = origin.newBuilder()
            .addPathSegment("api")
            .addPathSegment("auth")
            .build()
        val body = hapiJson.encodeToString(HapiAuthRequest.serializer(), HapiAuthRequest(accessToken))
            .toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url(url)
            .post(body)
            .header("accept", "application/json")
            .build()

        val response = withContext(Dispatchers.IO) { client.newCall(request).execute() }
        response.use { r ->
            when {
                r.code == HTTP_UNAUTHORIZED || r.code == HTTP_FORBIDDEN ->
                    throw HapiAuthException(RemoteFailure.Kind.Unauthorized, r.code.toString())

                !r.isSuccessful ->
                    throw HapiAuthException(RemoteFailure.Kind.Unknown, "HTTP ${r.code}")

                else -> {
                    val text = r.body.string().orEmpty()
                    val parsed = runCatching {
                        hapiJson.decodeFromString(HapiAuthResponse.serializer(), text)
                    }.getOrNull() ?: throw HapiAuthException(
                        RemoteFailure.Kind.Unknown,
                        "auth 响应无法解析",
                    )
                    if (parsed.token.isBlank()) {
                        throw HapiAuthException(RemoteFailure.Kind.Unauthorized, "empty token")
                    }
                    val expiry = hapiJwtExpiresAt(parsed.token) ?: (clock() + FALLBACK_TTL_MS)
                    jwt = parsed.token
                    expiresAt = expiry
                    AndroidAgentLogger.debug {
                        "HAPI auth ok, token valid for ${(expiry - clock()) / 1000}s"
                    }
                    parsed.token
                }
            }
        }
    }

    private companion object {
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403

        /** 提前换令牌的窗口：JWT 实测 4 小时，留 10 分钟足够覆盖一次锁屏回来。 */
        const val REFRESH_AHEAD_MS = 10 * 60 * 1000L

        /** `exp` 读不出来时的保守估计：宁可早换，不要在请求中途过期。 */
        const val FALLBACK_TTL_MS = 60 * 60 * 1000L

        val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}

/**
 * 从 JWT 里读 `exp`（毫秒）。
 *
 * **不验签**：令牌是刚才由服务端在 TLS/局域网连接上直接给我们的，验签需要密钥，
 * 我们也没有。这里只回答「它什么时候过期」，用来安排刷新时机。
 *
 * 读不出来（不是标准 JWT、缺 `exp`）返回 null，由调用方退回保守估计——
 * 绝不因为解析失败就当成「永不过期」。
 */
internal fun hapiJwtExpiresAt(token: String, now: Long = System.currentTimeMillis()): Long? {
    val parts = token.split('.')
    if (parts.size < 2) return null
    val payload = runCatching {
        // JWT 用 base64url 且**不带 padding**；java.util.Base64 的 URL 解码器要求
        // 长度对齐到 4，所以这里手动补齐，避免一半令牌能解、一半令牌解不出。
        val padded = parts[1] + "=".repeat((4 - parts[1].length % 4) % 4)
        Base64.getUrlDecoder().decode(padded)
    }.getOrNull() ?: return null
    val exp = runCatching {
        hapiJson.parseToJsonElement(String(payload, Charsets.UTF_8))
            .jsonObject["exp"]?.jsonPrimitive?.longOrNull
    }.getOrNull() ?: return null
    return exp * 1000
}
