// 传统 OCR 的共享文字识别入口：取码之外，翻译转写与屏幕内容整理也从这里取文字。
//
// 与 PickupCodeExtractor 的区别：本入口不做取码规则、不裁剪、不判页面类型，
// 只负责「引用 → 位图 → 全文」；调用方自己决定文字够不够用以及回退策略。

package io.github.mangi.eta.agent.ocr

import android.content.Context
import android.graphics.Bitmap
import io.github.mangi.eta.agent.pickup.ocr.PickupOcrEngine

internal object TraditionalOcrTextRecognizer {

    /**
     * 翻译 / 整理场景的文字识别置信度下限。
     *
     * 取码用 0.90 是为了压掉误码；翻译与整理宁可多收一点低置信文字，再由模型按上下文
     * 判断，因此单独降到 0.60。取码与唤醒排序继续使用引擎默认值。
     */
    const val TEXT_MIN_CONFIDENCE = 0.60f

    /**
     * 对图片引用跑一次全图识别并返回阅读序全文。
     *
     * [existingPass1] 是唤醒链路对同一帧已算好的 Pass1（见 EtaScreenWakeOcrCache）：
     * 命中时直接复用它，避免同一张图重复推理；它的置信度口径是取码的 0.90，可接受。
     */
    suspend fun recognizeReference(
        context: Context,
        reference: String,
        existingPass1: PickupOcrEngine.RecognizeResult? = null,
    ): String? {
        existingPass1?.fullText?.takeIf { it.isNotBlank() }?.let { return it }
        val bitmap = OcrImageReferenceDecoder.decodeBitmap(reference) ?: return null
        return try {
            recognizeBitmap(context, bitmap)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    suspend fun recognizeBitmap(context: Context, bitmap: Bitmap): String? =
        PickupOcrEngine.getInstance(context)
            .recognizeAsync(bitmap, minConfidence = TEXT_MIN_CONFIDENCE)
            ?.fullText
            ?.takeIf { it.isNotBlank() }
}
