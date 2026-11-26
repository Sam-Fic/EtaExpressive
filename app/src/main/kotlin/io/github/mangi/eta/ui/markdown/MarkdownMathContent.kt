package io.github.mangi.eta.ui.markdown

import android.graphics.Typeface
import android.text.TextPaint
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontSynthesis
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextMotion
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.ratex.RaTeXRenderer
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

@Immutable
internal data class InlineMathBoxMetrics(
    val boxWidthPx: Int,
    val boxHeightPx: Int,
    val contentWidthPx: Int,
    val mathFontSizePx: Float,
    val drawLeftPx: Float,
    val drawTopPx: Float,
    val scrollable: Boolean,
)

/** 以宿主字体 TextCenter 中线对称包裹公式的基线上下高度，反推零误差绘制偏移。 */
internal fun computeInlineMathBoxMetrics(
    displayListWidthEm: Double,
    displayListHeightEm: Double,
    displayListDepthEm: Double,
    hasItems: Boolean,
    textFontSizePx: Float,
    fontAscentPx: Int,
    fontDescentPx: Int,
    leadingSpaceEm: Float,
    trailingSpaceEm: Float,
    maxAvailableWidthPx: Int,
): InlineMathBoxMetrics {
    val safeTextFontPx = textFontSizePx.coerceAtLeast(1f)
    val baseMathFontSizePx = safeTextFontPx * INLINE_MATH_FONT_SCALE
    val leadingPadPx = (INLINE_OVERHANG_SAFETY_EM + leadingSpaceEm) * safeTextFontPx
    val trailingPadPx = (INLINE_OVERHANG_SAFETY_EM + trailingSpaceEm) * safeTextFontPx
    val horizontalPadPx = leadingPadPx + trailingPadPx
    val naturalFormulaWidthPx = (displayListWidthEm * baseMathFontSizePx).toFloat().coerceAtLeast(0f)
    val safeMaxWidthPx = maxAvailableWidthPx.coerceAtLeast(ceil(horizontalPadPx + 8f).toInt())
    val mathFontSizePx: Float
    val scrollable: Boolean
    val contentWidthPx: Int
    val boxWidthPx: Int
    if (naturalFormulaWidthPx + horizontalPadPx <= safeMaxWidthPx) {
        mathFontSizePx = baseMathFontSizePx
        scrollable = false
        contentWidthPx = ceil(naturalFormulaWidthPx + horizontalPadPx).toInt().coerceAtLeast(1)
        boxWidthPx = contentWidthPx
    } else {
        val fitScale = if (naturalFormulaWidthPx > 0f) {
            (safeMaxWidthPx - horizontalPadPx).coerceAtLeast(1f) / naturalFormulaWidthPx
        } else 1f
        if (fitScale >= MIN_INLINE_FIT_SCALE) {
            mathFontSizePx = baseMathFontSizePx * fitScale
            scrollable = false
            contentWidthPx = ceil(displayListWidthEm * mathFontSizePx + horizontalPadPx)
                .toInt().coerceIn(1, safeMaxWidthPx)
            boxWidthPx = contentWidthPx
        } else {
            mathFontSizePx = baseMathFontSizePx * OVERFLOW_INLINE_FONT_SCALE
            scrollable = true
            contentWidthPx = ceil(displayListWidthEm * mathFontSizePx + horizontalPadPx)
                .toInt().coerceAtLeast(safeMaxWidthPx)
            boxWidthPx = safeMaxWidthPx
        }
    }
    val bleedPx = if (hasItems) 1f else 0f
    val heightAboveBaselinePx = displayListHeightEm.toFloat() * mathFontSizePx + bleedPx
    val depthBelowBaselinePx = displayListDepthEm.toFloat() * mathFontSizePx + bleedPx
    val textCenterPx = (fontAscentPx + fontDescentPx) / 2f
    val halfSpanPx = max(heightAboveBaselinePx + textCenterPx, depthBelowBaselinePx - textCenterPx)
        .coerceAtLeast(1f)
    val boxHeightPx = ceil(2f * halfSpanPx).toInt() + 2
    val topFromBaselinePx = (fontAscentPx + fontDescentPx - boxHeightPx) / 2
    return InlineMathBoxMetrics(
        boxWidthPx = boxWidthPx,
        boxHeightPx = boxHeightPx,
        contentWidthPx = contentWidthPx,
        mathFontSizePx = mathFontSizePx,
        drawLeftPx = leadingPadPx,
        drawTopPx = -topFromBaselinePx.toFloat() - heightAboveBaselinePx,
        scrollable = scrollable,
    )
}

/**
 * 行内公式占位与字体度量共用同一密度快照，宽度上限由宿主容器传入。
 *
 * 签名取证：androidx.compose.ui:ui-text-android 1.13.0-alpha01 AAR
 * `/home/sam/.gradle/caches/modules-2/files-2.1/androidx.compose.ui/ui-text-android/1.13.0-alpha01/1afd561bada6d32d3678395c1ac9ce9c157648e0/ui-text.aar` 内
 * `androidx.compose.ui.text.Placeholder(width, height, placeholderVerticalAlign)`，以及
 * `androidx.compose.ui.text.font.FontFamily.Resolver.resolve-DPcqOEQ` 的
 * `(FontFamily, FontWeight, FontStyle, FontSynthesis)` 参数；androidx.compose.foundation:foundation-android 1.13.0-alpha01
 * AAR `/home/sam/.gradle/caches/modules-2/files-2.1/androidx.compose.foundation/foundation-android/1.13.0-alpha01/6cedf4d0124baca25a8a13f952343a08b1435ba/foundation.aar` 内
 * `androidx.compose.foundation.text.InlineTextContent(Placeholder, @Composable (String) -> Unit)`。
 *
 * RaTeX 签名取证：`io.github.erweixin:ratex-android:0.1.16`，证据文件
 * `/home/sam/.gradle/caches/modules-2/files-2.1/io.github.erweixin/ratex-android/0.1.16/903c97c440c2404bcc4cb8bf827a54cdd3ee0317/ratex-android-0.1.16.aar`
 * 内 `classes.jar` 的 `io.ratex.RaTeXRenderer(DisplayList, float, Function1<String, Typeface>)`；
 * `widthPx = displayList.width * fontSize`，`totalHeightPx = heightPx + depthPx`，`draw(Canvas)` 自带 save/restore。
 */
@Composable
internal fun rememberInlineMathContentMap(
    text: AnnotatedString,
    specs: List<InlineMathSpec>,
    textStyle: TextStyle,
    fallbackColor: Color,
    maxInlineWidthDp: Dp? = null,
): Map<String, InlineTextContent> {
    if (specs.isEmpty()) return emptyMap()
    val fontsReady = RaTeXFontRegistry.rememberFontsReady()
    val density = LocalDensity.current
    val resolver = LocalFontFamilyResolver.current
    val windowWidthPx = LocalWindowInfo.current.containerSize.width
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val maxWidthPx = with(density) {
        val padding = 56.dp.roundToPx()
        when {
            maxInlineWidthDp != null -> maxInlineWidthDp.roundToPx()
            windowWidthPx > 0 -> (windowWidthPx - padding).coerceAtLeast(120.dp.roundToPx())
            else -> (screenWidthDp.dp.roundToPx() - padding).coerceAtLeast(120.dp.roundToPx())
        }
    }
    val baseColor = if (textStyle.color != Color.Unspecified) textStyle.color else fallbackColor
    val typeface = remember(resolver, textStyle.fontFamily, textStyle.fontWeight, textStyle.fontStyle, textStyle.fontSynthesis) {
        resolver.resolve(
            fontFamily = textStyle.fontFamily,
            fontWeight = textStyle.fontWeight ?: FontWeight.Normal,
            fontStyle = textStyle.fontStyle ?: FontStyle.Normal,
            fontSynthesis = textStyle.fontSynthesis ?: FontSynthesis.All,
        ).value as? Typeface
    }
    return remember(text, specs, textStyle.fontSize, baseColor, typeface, density, maxWidthPx, fontsReady) {
        val textFontSizePx = with(density) {
            if (textStyle.fontSize != TextUnit.Unspecified) textStyle.fontSize.toPx() else 16.sp.toPx()
        }
        val paint = TextPaint().apply {
            isAntiAlias = true
            this.typeface = typeface
            textSize = textFontSizePx
        }
        val fm = paint.fontMetricsInt
        buildMap(specs.size) {
            specs.forEach { spec ->
                val metrics = computeInlineMathBoxMetrics(
                    displayListWidthEm = spec.displayList.width.toDouble(),
                    displayListHeightEm = spec.displayList.height,
                    displayListDepthEm = spec.displayList.depth,
                    hasItems = spec.displayList.items.isNotEmpty(),
                    textFontSizePx = textFontSizePx,
                    fontAscentPx = fm.ascent,
                    fontDescentPx = fm.descent,
                    leadingSpaceEm = spec.leadingSpaceEm,
                    trailingSpaceEm = spec.trailingSpaceEm,
                    maxAvailableWidthPx = maxWidthPx,
                )
                val renderer = RaTeXRenderer(
                    spec.displayList.bindDefaultColor(text.resolveSpanColor(spec.rangeStart, spec.rangeEnd) ?: baseColor),
                    metrics.mathFontSizePx,
                    RaTeXFontRegistry::resolveTypeface,
                )
                val placeholder = Placeholder(
                    width = density.exactPlaceholderSp(metrics.boxWidthPx),
                    height = density.exactPlaceholderSp(metrics.boxHeightPx),
                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                )
                put(spec.id, InlineTextContent(placeholder) {
                    if (metrics.scrollable) {
                        val scroll = rememberScrollState()
                        Box(Modifier.fillMaxSize().mathHorizontalOverflowFade(scroll).horizontalScroll(scroll)) {
                            InlineMathCanvas(metrics, renderer, fontsReady, with(density) { metrics.contentWidthPx.toDp() })
                        }
                    } else {
                        InlineMathCanvas(metrics, renderer, fontsReady, with(density) { metrics.contentWidthPx.toDp() })
                    }
                })
            }
        }
    }
}

@Composable
private fun InlineMathCanvas(
    metrics: InlineMathBoxMetrics,
    renderer: RaTeXRenderer,
    fontsReady: Boolean,
    width: Dp,
) {
    Spacer(Modifier.width(width).fillMaxHeight().drawBehind {
        if (!fontsReady) return@drawBehind
        drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas
            native.save()
            native.translate(metrics.drawLeftPx, metrics.drawTopPx)
            renderer.draw(native)
            native.restore()
        }
    })
}

/**
 * 本地 Material3 1.5.0-alpha29 的 AnnotatedString Text 重载已核验支持 inlineContent、softWrap、
 * onTextLayout 与 TextStyle；此处沿用基础文本占位符承载公式，不引入上游 Miuix 组件。
 *
 * 签名取证：androidx.compose.material3:material3-android 1.5.0-alpha29 AAR
 * `/home/sam/.gradle/caches/modules-2/files-2.1/androidx.compose.material3/material3-android/1.5.0-alpha29/473974471875087c1b82fd3112636010add0e7f4/material3.aar` 内
 * `androidx.compose.material3.TextKt.Text-Z58ophY`：AnnotatedString 重载含
 * `Map<String, InlineTextContent>`、`Function1<TextLayoutResult, Unit>`、`TextStyle` 与 `softWrap`。
 */
@Composable
internal fun MarkdownDisplayMathBlock(
    block: MarkdownMath,
    style: MarkdownStyle,
    inQuote: Boolean,
    reveal: SmoothTextRevealCoordinator?,
    modifier: Modifier = Modifier,
) {
    val displayList = block.displayList
    val scrollState = rememberScrollState()
    if (displayList == null) {
        Box(modifier.fillMaxWidth().mathHorizontalOverflowFade(scrollState)
            .horizontalScroll(scrollState).padding(vertical = 2.dp)) {
            MathFallbackText(block, style.code.copy(color = style.secondaryColor), reveal)
        }
        return
    }
    val fontsReady = RaTeXFontRegistry.rememberFontsReady()
    val density = LocalDensity.current
    val baseFontSizeSp = when {
        style.tone == MarkdownTone.Thinking -> 14.25.sp
        inQuote -> 16.25.sp
        else -> 17.sp
    }
    val fontSizePx = with(density) { baseFontSizeSp.toPx() }
    val renderer = remember(displayList, style.body.color, fontSizePx, fontsReady) {
        RaTeXRenderer(displayList.bindDefaultColor(style.body.color), fontSizePx, RaTeXFontRegistry::resolveTypeface)
    }
    val formulaWidthPx = ceil(renderer.widthPx).toInt().coerceAtLeast(1)
    val formulaHeightPx = ceil(renderer.totalHeightPx).toInt().coerceAtLeast(1)
    val annotated = remember(block.rawSource, block.latex) {
        buildAnnotatedString {
            appendInlineContent(BLOCK_MATH_INLINE_ID,
                block.rawSource.replace("\r\n", " ").replace('\n', ' ').ifEmpty { block.latex })
        }
    }
    val atomicSpans = remember(annotated) { listOf(RevealAtomicSpan(0, annotated.length)) }
    val inlineContent = remember(renderer, formulaWidthPx, formulaHeightPx, density, fontsReady) {
        mapOf(BLOCK_MATH_INLINE_ID to InlineTextContent(
            Placeholder(density.exactPlaceholderSp(formulaWidthPx), density.exactPlaceholderSp(formulaHeightPx),
                PlaceholderVerticalAlign.AboveBaseline),
        ) {
            Spacer(Modifier.fillMaxSize().drawBehind {
                if (fontsReady) drawIntoCanvas { renderer.draw(it.nativeCanvas) }
            })
        })
    }
    val hostStyle = remember(style.body) {
        style.body.copy(fontSize = 1.sp, lineHeight = 1.sp, textMotion = TextMotion.Animated)
    }
    Box(modifier.fillMaxWidth().mathHorizontalOverflowFade(scrollState).horizontalScroll(scrollState)
        .padding(horizontal = 8.dp, vertical = 4.dp), contentAlignment = Alignment.Center) {
        if (reveal == null) {
            Text(annotated, style = hostStyle, inlineContent = inlineContent, softWrap = false)
        } else {
            val revealState = rememberSmoothTextRevealState(block.revealKey, reveal)
            Text(annotated, style = hostStyle, inlineContent = inlineContent, softWrap = false,
                modifier = Modifier.smoothTextReveal(revealState),
                onTextLayout = { layout -> revealState.onTextLayout(annotated.text, layout, atomicSpans) })
        }
    }
}

@Composable
private fun MathFallbackText(block: MarkdownMath, textStyle: TextStyle, reveal: SmoothTextRevealCoordinator?) {
    if (reveal == null || block.rawSource.isEmpty()) {
        Text(block.rawSource, style = textStyle, softWrap = false)
        return
    }
    val revealState = rememberSmoothTextRevealState(block.revealKey, reveal)
    val animatedStyle = remember(textStyle) { textStyle.copy(textMotion = TextMotion.Animated) }
    Text(block.rawSource, style = animatedStyle, softWrap = false,
        modifier = Modifier.smoothTextReveal(revealState),
        onTextLayout = { layout -> revealState.onTextLayout(block.rawSource, layout) })
}

/** 仅在实际溢出时启用离屏合成与边缘渐隐，常态短公式不承担离屏开销。 */
internal fun Modifier.mathHorizontalOverflowFade(scrollState: ScrollState): Modifier = this
    .graphicsLayer {
        compositingStrategy = if (scrollState.maxValue > 0) CompositingStrategy.Offscreen else CompositingStrategy.Auto
    }.drawWithContent {
        drawContent()
        val maxScroll = scrollState.maxValue
        if (maxScroll <= 0 || size.width <= 0f) return@drawWithContent
        val maxFadePx = min(16.dp.toPx(), size.width * 0.12f)
        val leftFadePx = min(scrollState.value.toFloat(), maxFadePx)
        if (leftFadePx > 0.5f) drawRect(
            brush = Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), 0f, leftFadePx),
            size = Size(leftFadePx, size.height), blendMode = BlendMode.DstIn,
        )
        val rightFadePx = min((maxScroll - scrollState.value).toFloat(), maxFadePx)
        if (rightFadePx > 0.5f) {
            val startX = size.width - rightFadePx
            drawRect(Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX, size.width),
                topLeft = Offset(startX, 0f), size = Size(rightFadePx, size.height), blendMode = BlendMode.DstIn)
        }
    }

private fun AnnotatedString.resolveSpanColor(start: Int, end: Int): Color? =
    spanStyles.lastOrNull { it.start <= start && it.end >= end && it.item.color != Color.Unspecified }?.item?.color

private fun Density.exactPlaceholderSp(targetPx: Int): TextUnit = (targetPx - 0.02f).coerceAtLeast(0.5f).toSp()

private const val BLOCK_MATH_INLINE_ID = "eta_block_math"
private const val INLINE_MATH_FONT_SCALE = 1.06f
private const val INLINE_OVERHANG_SAFETY_EM = 0.05f
private const val MIN_INLINE_FIT_SCALE = 0.78f
private const val OVERFLOW_INLINE_FONT_SCALE = 0.92f
