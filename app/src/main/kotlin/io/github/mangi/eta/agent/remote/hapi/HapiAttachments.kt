package io.github.mangi.eta.agent.remote.hapi

import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * 一条已上传、还没被发出去的文件。
 *
 * **字段不是为了好看**：hub 的 `POST /api/sessions/:id/messages` 对 `attachments[]` 的元素
 * 走一份 `{id, filename, mimeType, size, path}` 全必填的 schema（`fi`），少一个就 `400
 * Invalid body`。而 hub 真正用到的只有 [path]（自己去读文件）和 [mimeType]（包成
 * `{type:"image"}` 块）——[filename] 只出现在「读不到这个附件」的 notice 里，
 * [id]/[size] 纯粹是过校验。
 *
 * 也就是说：**id 就是 path**。不另造一个本地 id 再维护映射表，那层映射只会多一处
 * 对不上的机会。
 */
internal data class HapiUploadedFile(
    val filename: String,
    val mimeType: String,
    val size: Long,
    val path: String,
)

/**
 * 附件的请求体与响应。
 *
 * ## 为什么单独一处
 *
 * 附件这条链路有三个数不对就整条失败的地方，而且失败信息都很差（上传回
 * `{"error":"Invalid body"}`、发消息回 `ok:false` 之外什么都不说）：
 *
 * 1. `content` 必须是 **base64**，不是原始字节；
 * 2. `filename` / `mimeType` 都限 1..255 且不能为空 —— 空 mime 直接 400；
 * 3. 单个文件上限 [MAX_BYTES]（hub 的 `lt`），而且这同一份预算在发消息时还要
 *    被**所有附件共享**：多张大图会互相挤，挤到的那张只发一条 notice。
 *
 * 收在一处是为了能被单测直接钉住（见 `HapiAttachmentsTest`），而不是散在 adapter 里
 * 靠读代码确认。
 */
internal object HapiAttachments {

    /**
     * 单文件上限，也是 hub 侧「整条 prompt 的图片预算」。
     *
     * 取服务端的真实常量而不是自己定一个小值：定小了，用户传一张 30 MB 的截图会被
     * ETA 拦下，而同一个文件在电脑上拖进去是成功的——这种不一致比多传几 MB 更糟。
     */
    const val MAX_BYTES = 50L * 1024 * 1024

    /** `mimeType` 是必填且非空；界面偶尔拿不到类型（比如 `content://` 没有声明），用它兜底。 */
    const val DEFAULT_MIME = "application/octet-stream"

    private const val MAX_NAME = 255
    private const val MAX_MIME = 255

    /** `POST /api/sessions/:id/upload` 的体：`{filename, content(base64), mimeType}` 三者必填。 */
    fun uploadBody(filename: String, mimeType: String, bytes: ByteArray): String = buildJsonObject {
        put("filename", fileName(filename))
        put("content", Base64.getEncoder().encodeToString(bytes))
        put("mimeType", mimeType(mimeType))
    }.toString()

    /**
     * `POST /api/sessions/:id/messages` 的体。
     *
     * [text] 可以是空串——hub 的 schema 里 `text` 是必填字段（不能缺、不能 null），
     * 但允许为空；真正拦「空消息」的是它自己的 `text || attachments` 检查。
     * 所以「只发一张图」必须显式写 `"text": ""`，省掉这个字段会 400。
     */
    fun messageBody(text: String, localId: String, attachments: List<HapiUploadedFile>): String =
        buildJsonObject {
            put("text", text)
            put("localId", localId)
            if (attachments.isNotEmpty()) {
                putJsonArray("attachments") {
                    attachments.forEach { file ->
                        addJsonObject {
                            // id 用 path：hub 只认 path，另造 id 就要多维护一张表。
                            put("id", file.path)
                            put("filename", file.filename)
                            put("mimeType", file.mimeType)
                            put("size", file.size)
                            put("path", file.path)
                        }
                    }
                }
            }
        }.toString()

    /**
     * 从上传响应里取落盘路径。只有 `{"success":true,"path":"…"}` 算成功。
     *
     * 失败形状是 `{"success":false,"error":"…"}`（超限还可能是 `"File too large (max 50MB)"`），
     * 两者都是 HTTP 200 之外的 4xx/5xx + 这个体，[HapiHttp] 已经把非 2xx 转成异常了，
     * 这里只需要防「2xx 但 success=false」这一种。
     */
    fun uploadedPath(response: String): String? {
        val parsed = runCatching {
            hapiJson.decodeFromString(HapiUploadResponse.serializer(), response)
        }.getOrNull() ?: return null
        if (!parsed.success) return null
        return parsed.path?.takeIf { it.isNotBlank() }
    }

    /**
     * 文件名规整：去掉路径分隔符（`filename` 会参与服务端拼落盘名），截到 255。
     *
     * 不在这里做「更漂亮」的清洗：服务端自己会加时间戳与 uuid，改名逻辑以它为准；
     * 我们只需要保证送过去的东西能过 schema、且不带上一个目录前缀。
     */
    fun fileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        return base.take(MAX_NAME).ifEmpty { "attachment" }
    }

    fun mimeType(raw: String): String {
        val trimmed = raw.trim()
        return trimmed.take(MAX_MIME).ifEmpty { DEFAULT_MIME }
    }

    /** 空体的上传响应 / 非 JSON（反向代理的 HTML 错误页）都算失败。 */
    fun errorMessage(response: String): String {
        val obj = runCatching { hapiJson.parseToJsonElement(response) as? JsonObject }.getOrNull()
        val message = obj?.get("error")?.toString()?.trim('"')?.takeIf { it.isNotBlank() }
        return message ?: "附件上传失败"
    }
}
