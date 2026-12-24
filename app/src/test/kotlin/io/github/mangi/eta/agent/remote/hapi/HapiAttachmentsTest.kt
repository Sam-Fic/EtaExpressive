package io.github.mangi.eta.agent.remote.hapi

import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 附件的请求体与上传响应。
 *
 * 这一层写错的代价特别差：hub 对形状不对只回一句 `400 Invalid body`，对超限只回
 * `File too large (max 50MB)`，对路径读不到只发一条 notice。三条都没有字段名，
 * 所以每个字段都靠纯对象钉住（形状取自 hub 自己的 zod schema `LH` / `fi`）。
 */
class HapiAttachmentsTest {

    private fun body(raw: String): JsonObject = hapiJson.parseToJsonElement(raw).jsonObject

    // ─── 上传体 ───────────────────────────────────────────────────────────────

    @Test
    fun uploadBodyCarriesBase64NotRawBytes() {
        val obj = body(HapiAttachments.uploadBody("a.png", "image/png", "hi".toByteArray()))
        assertEquals(Base64.getEncoder().encodeToString("hi".toByteArray()), obj["content"]?.jsonPrimitive?.content)
        assertEquals("a.png", obj["filename"]?.jsonPrimitive?.content)
        assertEquals("image/png", obj["mimeType"]?.jsonPrimitive?.content)
    }

    @Test
    fun uploadBodyHasExactlyTheThreeRequiredFields() {
        // 多带字段不一定报错，但少一个一定 400：schema 里 filename/content/mimeType 全必填。
        val obj = body(HapiAttachments.uploadBody("a.txt", "text/plain", ByteArray(0)))
        assertEquals(setOf("filename", "content", "mimeType"), obj.keys)
    }

    @Test
    fun emptyMimeFallsBackInsteadOfFailing400() {
        // `mimeType` 在 schema 里是 `min(1)`：空串直接 400，而这比「用一个通用类型」更糟。
        assertEquals(HapiAttachments.DEFAULT_MIME, HapiAttachments.mimeType("   "))
        val obj = body(HapiAttachments.uploadBody("a.bin", "", ByteArray(1)))
        assertEquals(HapiAttachments.DEFAULT_MIME, obj["mimeType"]?.jsonPrimitive?.content)
    }

    @Test
    fun filenameDropsAnyDirectoryPart() {
        // 服务端会拿 filename 拼落盘名；带一个目录前缀过去只会让改名逻辑变得不可预测。
        assertEquals("a.png", HapiAttachments.fileName("/sdcard/DCIM/a.png"))
        assertEquals("a.png", HapiAttachments.fileName("C:\\Users\\sam\\a.png"))
        assertEquals("a.png", HapiAttachments.fileName("a.png"))
    }

    @Test
    fun blankFilenameGetsAFallbackRatherThanAnEmptyString() {
        // schema 是 `min(1).max(255)`：空串 400，超长也 400。
        assertEquals("attachment", HapiAttachments.fileName("   "))
        assertEquals("attachment", HapiAttachments.fileName("/"))
    }

    @Test
    fun longNameAndMimeAreTruncatedTo255() {
        assertEquals(255, HapiAttachments.fileName("x".repeat(400)).length)
        assertEquals(255, HapiAttachments.mimeType("m".repeat(400)).length)
    }

    @Test
    fun uploadLimitMatchesTheServersOwnBudget() {
        // 定小了会在 ETA 里拦下电脑上能拖进去的文件——同样的文件两个客户端两种结果。
        assertEquals(50L * 1024 * 1024, HapiAttachments.MAX_BYTES)
    }

    // ─── 发消息体 ─────────────────────────────────────────────────────────────

    @Test
    fun plainMessageCarriesNoAttachmentsKey() {
        val obj = body(HapiAttachments.messageBody("你好", "eta-1", emptyList()))
        assertEquals("你好", obj["text"]?.jsonPrimitive?.content)
        assertEquals("eta-1", obj["localId"]?.jsonPrimitive?.content)
        assertFalse(obj.containsKey("attachments"))
    }

    @Test
    fun attachmentOnlyMessageKeepsAnEmptyTextField() {
        // `text` 是必填字段（不能缺、不能 null）但允许为空；省掉它会 400。
        val obj = body(HapiAttachments.messageBody("", "eta-1", listOf(file())))
        assertEquals("", obj["text"]?.jsonPrimitive?.content)
        assertTrue(obj.containsKey("attachments"))
    }

    @Test
    fun eachAttachmentCarriesTheFiveRequiredFields() {
        // hub 的 `fi`：`{id, filename, mimeType, size, path}` 全必填，少一个 400。
        val entry = body(HapiAttachments.messageBody("看图", "eta-1", listOf(file())))
            .let { it["attachments"]!!.jsonArray[0].jsonObject }
        assertEquals(setOf("id", "filename", "mimeType", "size", "path"), entry.keys)
        assertEquals("照片.png", entry["filename"]?.jsonPrimitive?.content)
        assertEquals("image/png", entry["mimeType"]?.jsonPrimitive?.content)
        assertEquals("/tmp/hapi-blobs/s1-x/1-abc-照片.png", entry["path"]?.jsonPrimitive?.content)
        assertEquals(2048L, entry["size"]?.jsonPrimitive?.longOrNull)
    }

    @Test
    fun attachmentIdIsItsPath() {
        // hub 只认 path；另造一个本地 id 就要多维护一张映射表，多一处对不上的机会。
        val entry = body(HapiAttachments.messageBody("", "eta-1", listOf(file())))
            .let { it["attachments"]!!.jsonArray[0].jsonObject }
        assertEquals(entry["path"], entry["id"])
    }

    @Test
    fun multipleAttachmentsKeepTheirOrder() {
        val files = listOf(file(path = "/u/1.png", name = "1.png"), file(path = "/u/2.png", name = "2.png"))
        val arr = body(HapiAttachments.messageBody("", "eta-1", files))["attachments"]!!.jsonArray
        assertEquals(2, arr.size)
        assertEquals("1.png", arr[0].jsonObject["filename"]?.jsonPrimitive?.content)
        assertEquals("2.png", arr[1].jsonObject["filename"]?.jsonPrimitive?.content)
    }

    // ─── 上传响应 ─────────────────────────────────────────────────────────────

    @Test
    fun uploadedPathIsReadFromTheSuccessBody() {
        assertEquals(
            "/tmp/hapi-blobs/s1-x/1-abc-a.png",
            HapiAttachments.uploadedPath("""{"success":true,"path":"/tmp/hapi-blobs/s1-x/1-abc-a.png"}"""),
        )
    }

    @Test
    fun failureBodyYieldsNoPath() {
        assertNull(HapiAttachments.uploadedPath("""{"success":false,"error":"File too large"}"""))
        assertNull(HapiAttachments.uploadedPath("""{"success":true}"""))
        assertNull(HapiAttachments.uploadedPath("""{"success":true,"path":""}"""))
    }

    @Test
    fun nonJsonResponseYieldsNoPathInsteadOfThrowing() {
        // 反向代理的错误页、被截断的响应都可能到这一步；这里抛异常会顺着协程炸掉附件链路。
        assertNull(HapiAttachments.uploadedPath(""))
        assertNull(HapiAttachments.uploadedPath("<html>502 Bad Gateway</html>"))
    }

    @Test
    fun errorMessagePrefersTheServersOwnWords() {
        assertEquals(
            "File too large (max 50MB)",
            HapiAttachments.errorMessage("""{"success":false,"error":"File too large (max 50MB)"}"""),
        )
        assertEquals("附件上传失败", HapiAttachments.errorMessage("<html>502</html>"))
    }

    private fun file(
        path: String = "/tmp/hapi-blobs/s1-x/1-abc-照片.png",
        name: String = "照片.png",
    ) = HapiUploadedFile(
        filename = name,
        mimeType = "image/png",
        size = 2048L,
        path = path,
    )
}
