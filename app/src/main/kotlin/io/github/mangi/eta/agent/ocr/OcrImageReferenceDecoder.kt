// 图片 / 截图引用解码：data URL（data:image/...;base64,...）与本地文件路径两种形态。
// 原本只存在于 PickupCodeExtractor 的私有方法里；传统 OCR 推广到翻译转写后，
// 取码与翻译需要同一条解码路径，抽到这里避免新共享层反向依赖取码入口。

package io.github.mangi.eta.agent.ocr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.File

internal object OcrImageReferenceDecoder {

    fun decodeBytes(reference: String): ByteArray? {
        val trimmed = reference.trim()
        if (trimmed.startsWith("data:image/", ignoreCase = true)) {
            val marker = "base64,"
            val index = trimmed.indexOf(marker, ignoreCase = true)
            if (index < 0) return null
            return runCatching {
                Base64.decode(trimmed.substring(index + marker.length), Base64.DEFAULT)
            }.getOrNull()
        }
        val file = File(trimmed.removePrefix("file://"))
        return file.takeIf { it.isFile }?.runCatching { readBytes() }?.getOrNull()
    }

    fun decodeBitmap(reference: String): Bitmap? {
        val bytes = decodeBytes(reference) ?: return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }
}
