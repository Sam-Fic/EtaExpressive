package io.github.mangi.eta.ui.markdown

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import io.ratex.DisplayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 行内渲染的聊天场景宽松规则：模型常写 `**加粗。**接下文`，按 CommonMark flanking
 * 规则不构成强调（解析器留下落单分隔符），渲染层按书写意图宽松配对。
 */
class MarkdownInlineTest {

    @Test
    fun boldClosingBetweenCjkPunctuationAndTextIsPairedByIntent() {
        val paragraph = paragraphOf("**这不代表你的真机。**但你研究")

        assertEquals("这不代表你的真机。但你研究", paragraph.text.text)
        assertTrue(paragraph.text.hasSpanCovering("这不代表你的真机。") { it.fontWeight == FontWeight.SemiBold })
        assertFalse(paragraph.text.hasSpanCovering("但你研究") { it.fontWeight == FontWeight.SemiBold })
    }

    @Test
    fun boldFollowedImmediatelyByCjkTextIsPairedByIntent() {
        val paragraph = paragraphOf("**我建议你先别把假期变成“大厂题库全背一遍”。**先准备好：")

        assertFalse(paragraph.text.text.contains('*'))
        assertTrue(paragraph.text.hasSpanCovering("我建议你先别把假期变成“大厂题库全背一遍”。") { it.fontWeight == FontWeight.SemiBold })
        assertFalse(paragraph.text.hasSpanCovering("先准备好") { it.fontWeight == FontWeight.SemiBold })
    }

    @Test
    fun boldAroundInlineCodeInCjkSentenceIsPairedByIntent() {
        val paragraph = paragraphOf("发现 **Android 17 的 `mmd`（内存管理守护程序）**值得你了解")

        assertFalse(paragraph.text.text.contains('*'))
        assertTrue(paragraph.text.hasSpanCovering("内存管理守护程序") { it.fontWeight == FontWeight.SemiBold })
        assertTrue(paragraph.text.hasSpanCovering("mmd") { it.fontFamily == FontFamily.Monospace })
    }

    @Test
    fun unmatchedDelimiterStaysLiteral() {
        val paragraph = paragraphOf("未闭合 **标记")

        assertEquals("未闭合 **标记", paragraph.text.text)
        assertFalse(paragraph.text.hasSpanCovering("标记") { it.fontWeight == FontWeight.SemiBold })
    }

    @Test
    fun spacedAsterisksStayLiteral() {
        val paragraph = paragraphOf("2 * 3 * 4")

        assertEquals("2 * 3 * 4", paragraph.text.text)
        assertTrue(paragraph.text.spanStyles.isEmpty())
    }

    @Test
    fun looseSingleStarPairsAsItalic() {
        val paragraph = paragraphOf("这是 *斜体* 内容")

        assertFalse(paragraph.text.text.contains('*'))
        assertTrue(paragraph.text.hasSpanCovering("斜体") { it.fontStyle == FontStyle.Italic })
    }

    @Test
    fun looseTildePairsAsStrikethrough() {
        val paragraph = paragraphOf("这是 ~~删除线~~ 内容")

        assertFalse(paragraph.text.text.contains('~'))
        assertTrue(paragraph.text.hasSpanCovering("删除线") { it.textDecoration == TextDecoration.LineThrough })
    }

    @Test
    fun parserStrongKeepsWorkingWithoutLoosePairing() {
        val paragraph = paragraphOf("普通 **加粗** 普通")

        assertEquals("普通 加粗 普通", paragraph.text.text)
        assertTrue(paragraph.text.hasSpanCovering("加粗") { it.fontWeight == FontWeight.SemiBold })
    }

    @Test
    fun nestedLooseEmphasisPairsIndependently() {
        val paragraph = paragraphOf("**加粗 *斜体* 结束**接")

        assertFalse(paragraph.text.text.contains('*'))
        assertTrue(paragraph.text.hasSpanCovering("结束") { it.fontWeight == FontWeight.SemiBold })
        assertTrue(paragraph.text.hasSpanCovering("斜体") { it.fontStyle == FontStyle.Italic })
    }

    @Test
    fun streamingPrefixAndFinalTextRenderTheSameBold() {
        val partial = paragraphOf("**它。", isComplete = false)
        val complete = paragraphOf("**它。**但", isComplete = true)

        assertTrue(partial.text.hasSpanCovering("它。") { it.fontWeight == FontWeight.SemiBold })
        assertEquals("它。但", complete.text.text)
        assertTrue(complete.text.hasSpanCovering("它。") { it.fontWeight == FontWeight.SemiBold })
    }

    @Test
    fun kbdTagRendersContentAsInlineCode() {
        val paragraph = paragraphOf("按 <kbd>Ctrl</kbd> 继续")

        assertFalse(paragraph.text.text.contains('<'))
        assertTrue(paragraph.text.text.contains("Ctrl"))
        assertTrue(paragraph.text.hasSpanCovering("Ctrl") { it.fontFamily == FontFamily.Monospace })
    }

    @Test
    fun linksAreUnderlinedToStandOutFromBodyText() {
        val paragraph = paragraphOf("打开 [报告](/workspace/report.pdf) 查看")
        val styled = selectableLinkText(paragraph.text)

        assertTrue(styled.text.contains("报告"))
        val start = styled.text.indexOf("报告")
        assertTrue(styled.spanStyles.any { it.start <= start && it.end >= start + 2 && it.item.textDecoration == TextDecoration.Underline })
    }

    @Test
    fun inlineMathKeepsRawSourceWhenLinksAreStyled() {
        val paragraph = paragraphOf("设\$x + 1\$，查看 [报告](/workspace/report.pdf)")
        val inlineContentTag = "androidx.compose.foundation.text.inlineContent"

        assertEquals("设\$x + 1\$，查看 报告", paragraph.text.text)
        assertEquals("x + 1", paragraph.inlineMath.single().latex)
        val mathId = paragraph.inlineMath.single().id
        assertTrue(paragraph.text.getStringAnnotations(inlineContentTag, 0, paragraph.text.length).any { it.item == mathId })

        val styled = selectableLinkText(paragraph.text)
        assertTrue(styled.getStringAnnotations(inlineContentTag, 0, styled.length).any { it.item == mathId })
        assertTrue(styled.spanStyles.any { it.item.textDecoration == TextDecoration.Underline })
    }

    @Test
    fun boldAndInlineMathKeepIndependentStyles() {
        val paragraph = paragraphOf("**设\$x\$ 成立**")

        assertEquals("设\$x\$ 成立", paragraph.text.text)
        assertEquals("x", paragraph.inlineMath.single().latex)
        assertTrue(paragraph.text.hasSpanCovering("设\$x\$ 成立") { it.fontWeight == FontWeight.SemiBold })
    }

    @Test
    fun streamingUnclosedInlineMathStaysLiteral() {
        val paragraph = paragraphOf("设 \$x + 1", isComplete = false)

        assertEquals("设 \$x + 1", paragraph.text.text)
        assertTrue(paragraph.inlineMath.isEmpty())
    }

    private val mathCache = MarkdownMathLayoutCache(
        engine = { _, _ ->
            DisplayList(width = 1.0, height = 1.0, depth = 0.0, items = emptyList())
        },
    )

    private fun paragraphOf(source: String, isComplete: Boolean = true): MarkdownParagraph =
        DocumentGfmParserSession(mathCache).parse(
            source,
            isComplete = isComplete,
            style = MarkdownInlineStyle(linkColor = Color.Red, codeBackground = Color.Gray),
        )
            .document.blocks.filterIsInstance<MarkdownParagraph>().single()

    private fun AnnotatedString.hasSpanCovering(
        substring: String,
        predicate: (SpanStyle) -> Boolean,
    ): Boolean {
        val start = text.indexOf(substring)
        if (start < 0) return false
        val end = start + substring.length
        return spanStyles.any { range ->
            range.start <= start && range.end >= end && predicate(range.item)
        }
    }
}
