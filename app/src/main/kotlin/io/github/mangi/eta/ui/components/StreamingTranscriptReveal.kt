package io.github.mangi.eta.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/**
 * 单行实时转写的「字素淡入上浮」状态：与聊天正文的 SmoothTextReveal（逐字显现协调器）
 * 同一套动效口径
 * （[REVEAL_FADE_NANOS] 同一个 160ms 淡入时长、同样的按行高比例下沉），但只为单行、
 * 只追加为主的转写流做一个轻量版：
 *
 * - 排版结果经 `onTextLayout` 送进来；相对上一次**追加**的新字素登记出现时刻，
 *   绘制期按真实墙钟年龄算出 smoothstep 不透明度与下沉位移；
 * - **整句重写**（识别引擎回改已出的字、占位文案切换）不重放历史——旧字素全部
 *   立即画成不透明，只有之后追加的字素继续淡入，与聊天正文处理行内语法闭合的
 *   进度单调性同一原则；
 * - 帧时钟只在淡入窗非空时逐帧推进并失效绘制，窗空了就挂起等待下一次追加，
 *   静态文本（占位文案、已说完的转写）不产生任何常驻动画开销。
 *
 * 时间轴统一用 `System.nanoTime()`：出现时刻登记在排版回调（非帧回调）里，帧时钟
 * 只借 `withFrameNanos` 做节拍，两边同源才不会出现「帧时间比登记时间还早」的负年龄。
 */
@Stable
internal class StreamingTranscriptRevealState {

    private var node: StreamingTranscriptRevealNode? = null

    /** 最近一次排版对应的展示文本（换行已替换为空格），与 [layout] 同帧。 */
    private var text: String = ""
    private var layout: TextLayoutResult? = null
    /** [text] 的字素边界（UTF-16 偏移），复用聊天的只追加维护逻辑。 */
    private var boundaries: IntArray = intArrayOf(0)

    /** 淡入窗起点字素下标；窗前（更早显现）的字素一律画成不透明。 */
    private var fadeGlyphIndex: Int = 0
    /** 窗内每个字素的出现时刻（System.nanoTime），自 [fadeGlyphIndex] 起连续对应。 */
    private val fadeAppearNanos = ArrayDeque<Long>()

    private val wakeups = Channel<Unit>(Channel.CONFLATED)

    internal fun attach(node: StreamingTranscriptRevealNode?) {
        this.node = node
    }

    /**
     * 接收 [BasicText] 的排版结果。同一文本同一排版实例直接跳过（滚动、父层重排等
     * 触发的重发不产生新动画）；追加登记新字素的出现时刻，重写则丢弃淡入窗。
     */
    fun onTextLayout(newText: String, newLayout: TextLayoutResult) {
        if (newText == text && newLayout === layout) return
        val appended = newText.startsWith(text) &&
            boundaries.isNotEmpty() &&
            boundaries.first() == 0 &&
            boundaries.last() == text.length
        boundaries = updateGraphemeBoundaries(
            previousText = text,
            previousBoundaries = boundaries,
            text = newText,
        )
        text = newText
        layout = newLayout
        if (appended) {
            // 追加合并（组合音标 / ZWJ emoji 等）可能让字素总数不增反变：先钳住窗口
            // 尾部再登记，保证「窗起点 + 窗长 == 已登记字素数」这一不变式不被打破。
            while (fadeGlyphIndex + fadeAppearNanos.size > boundaries.lastIndex) {
                fadeAppearNanos.removeLast()
            }
            val now = System.nanoTime()
            var index = fadeGlyphIndex + fadeAppearNanos.size
            while (index < boundaries.lastIndex) {
                fadeAppearNanos.addLast(now)
                index += 1
            }
        } else {
            // 重写不重放历史：旧字素立即画成不透明，之后追加的字素才走淡入。
            fadeAppearNanos.clear()
            fadeGlyphIndex = boundaries.lastIndex
        }
        node?.invalidateDraw()
        wakeups.trySend(Unit)
    }

    /**
     * 帧时钟：淡入窗非空时逐帧推进老化并失效绘制；窗空后挂起在通道上，
     * 直到下一次追加唤醒。挂在组合的 `LaunchedEffect` 里，离开组合即取消。
     */
    suspend fun runFadeClock() {
        while (currentCoroutineContext().isActive) {
            if (fadeAppearNanos.isEmpty()) {
                wakeups.receive()
                continue
            }
            withFrameNanos { advanceFade(System.nanoTime()) }
        }
    }

    private fun advanceFade(now: Long) {
        var popped = false
        while (fadeAppearNanos.isNotEmpty() && now - fadeAppearNanos.first() >= TRANSCRIPT_FADE_NANOS) {
            fadeAppearNanos.removeFirst()
            fadeGlyphIndex += 1
            popped = true
        }
        // 窗内字素逐帧老化；窗刚空的那帧也要失效一次，让绘制切回纯不透明路径。
        if (fadeAppearNanos.isNotEmpty() || popped) node?.invalidateDraw()
    }

    internal fun drawInfo(): StreamingRevealDrawInfo? {
        val currentLayout = layout ?: return null
        if (fadeAppearNanos.isEmpty()) return null
        return StreamingRevealDrawInfo(
            layout = currentLayout,
            boundaries = boundaries,
            fadeGlyphIndex = fadeGlyphIndex,
            appearNanos = fadeAppearNanos.toList(),
        )
    }

}

/** 窗内第 [glyphIndex] 个字素此刻的不透明度：按真实墙钟年龄 smoothstep 到 1。 */
private fun StreamingRevealDrawInfo.alphaAt(glyphIndex: Int, now: Long): Float {
    val queueIndex = glyphIndex - fadeGlyphIndex
    if (queueIndex < 0 || queueIndex >= appearNanos.size) return 1f
    val ageNanos = now - appearNanos[queueIndex]
    if (ageNanos <= 0L) return 0f
    val fraction = (ageNanos.toFloat() / TRANSCRIPT_FADE_NANOS.toFloat()).coerceIn(0f, 1f)
    return fraction * fraction * (3f - 2f * fraction)
}

/** 一次绘制期内固定的淡入窗快照，避免绘制中途读到推进中的窗口状态。 */
internal class StreamingRevealDrawInfo(
    val layout: TextLayoutResult,
    val boundaries: IntArray,
    val fadeGlyphIndex: Int,
    val appearNanos: List<Long>,
)

@Composable
internal fun rememberStreamingTranscriptRevealState(): StreamingTranscriptRevealState =
    remember { StreamingTranscriptRevealState() }

internal fun Modifier.streamingTranscriptReveal(
    state: StreamingTranscriptRevealState,
): Modifier = this then StreamingTranscriptRevealElement(state)

private data class StreamingTranscriptRevealElement(
    val state: StreamingTranscriptRevealState,
) : ModifierNodeElement<StreamingTranscriptRevealNode>() {
    override fun create(): StreamingTranscriptRevealNode = StreamingTranscriptRevealNode(state)

    override fun update(node: StreamingTranscriptRevealNode) {
        node.updateState(state)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "streamingTranscriptReveal"
    }
}

internal class StreamingTranscriptRevealNode(
    private var state: StreamingTranscriptRevealState,
) : Modifier.Node(), DrawModifierNode {
    private val alphaPaint = Paint()

    override fun onAttach() {
        state.attach(this)
    }

    override fun onDetach() {
        state.attach(null)
    }

    fun updateState(next: StreamingTranscriptRevealState) {
        if (state === next) return
        if (isAttached) state.attach(null)
        state = next
        if (isAttached) {
            state.attach(this)
            invalidateDraw()
        }
    }

    /**
     * 绘制：窗前已显现的前缀走光标裁剪画成不透明；窗内字素按各自年龄给出
     * 不透明度与下沉量——同一帧出现的字素 alpha 相同，合进一个图层一起画，
     * saveLayer 次数只跟窗内出现的帧数有关，不随转写速度线性增长。
     * 调用方约定单行（maxLines = 1），行高取第 0 行。
     */
    override fun ContentDrawScope.draw() {
        val info = state.drawInfo()
        if (info == null || info.fadeGlyphIndex >= info.boundaries.lastIndex) {
            drawContent()
            return
        }
        val contentScope = this
        val layout = info.layout
        val boundaries = info.boundaries
        val textLength = layout.layoutInput.text.length
        if (layout.lineCount <= 0 || textLength <= 0) {
            drawContent()
            return
        }

        // 前缀（完全显现的部分）：裁到窗起点光标为止，其余字素不会从这里漏出。
        if (info.fadeGlyphIndex > 0) {
            val prefixEnd = boundaries[info.fadeGlyphIndex].coerceIn(0, textLength)
            if (prefixEnd > 0) {
                val cursor = layout.getHorizontalPosition(prefixEnd, usePrimaryDirection = true)
                    .coerceAtLeast(0f)
                if (cursor > 0f) {
                    clipRect(top = 0f, right = cursor, bottom = size.height) {
                        contentScope.drawContent()
                    }
                }
            }
        }

        val lineHeight = (layout.getLineBottom(0) - layout.getLineTop(0)).coerceAtLeast(0f)
        val now = System.nanoTime()
        val lastIndex = boundaries.lastIndex
        var index = info.fadeGlyphIndex
        while (index < lastIndex) {
            val alpha = info.alphaAt(index, now)
            if (alpha <= MIN_FADE_ALPHA) {
                index += 1
                continue
            }
            var runEnd = index
            while (runEnd < lastIndex && info.alphaAt(runEnd, now) == alpha) runEnd += 1
            var left = Float.MAX_VALUE
            var top = Float.MAX_VALUE
            var right = -Float.MAX_VALUE
            var bottom = -Float.MAX_VALUE
            val paths = ArrayList<Path>(4)
            for (glyph in index until runEnd) {
                val start = boundaries[glyph].coerceIn(0, textLength)
                val end = boundaries[glyph + 1].coerceIn(start, textLength)
                if (end <= start) continue
                val path = layout.getPathForRange(start, end)
                val bounds = path.getBounds()
                if (bounds.width <= 0f || bounds.height <= 0f) continue
                paths += path
                left = min(left, bounds.left)
                top = min(top, bounds.top)
                right = max(right, bounds.right)
                bottom = max(bottom, bounds.bottom)
            }
            index = runEnd
            if (paths.isEmpty()) continue
            // 下沉会把字形探出行框，图层范围跟着放宽，并始终收在测量高度内。
            val rise = (1f - alpha) * TRANSCRIPT_FADE_RISE_LINE_FRACTION * lineHeight
            val layerTop = (top - rise).coerceAtLeast(0f)
            val layerBottom = (bottom + rise).coerceAtMost(size.height)
            if (layerBottom <= layerTop) continue
            alphaPaint.alpha = alpha
            contentScope.drawContext.canvas.saveLayer(
                Rect(
                    left = left.coerceAtLeast(0f),
                    top = layerTop,
                    right = right.coerceAtMost(size.width),
                    bottom = layerBottom,
                ),
                alphaPaint,
            )
            try {
                translate(top = rise) {
                    paths.forEach { path ->
                        clipPath(path) { contentScope.drawContent() }
                    }
                }
            } finally {
                contentScope.drawContext.canvas.restore()
            }
        }
    }
}

/** 单个字素淡入的固定时长：直接复用聊天正文 [REVEAL_FADE_NANOS]，动效口径一致。 */
private const val TRANSCRIPT_FADE_NANOS = REVEAL_FADE_NANOS

/** 字素刚出现时相对最终位置的下沉比例（按行高衡量），与聊天正文同值。 */
private const val TRANSCRIPT_FADE_RISE_LINE_FRACTION = 0.12f

/** 低于这个不透明度的字素不再单独建层，直接跳过。 */
private const val MIN_FADE_ALPHA = 0.001f
