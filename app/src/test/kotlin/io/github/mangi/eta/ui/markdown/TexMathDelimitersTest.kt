package io.github.mangi.eta.ui.markdown

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import io.ratex.DisplayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TexMathDelimitersTest {
    /** 测试用中性样式：Default 已删除，颜色必须显式给定（与生产一致）。 */
    private val testStyle = MarkdownInlineStyle(
        linkColor = Color.Red,
        codeBackground = Color.Gray,
    )

    private val mathCache = MarkdownMathLayoutCache(
        engine = { _, _ -> DisplayList(width = 1.0, height = 1.0, depth = 0.0, items = emptyList()) },
    )

    @Test
    fun inlineParenthesesKeepLatexSourceIntact() {
        val paragraph = blocks("行内 \\(a_i + b_j = \\frac{1}{2}\\) 结束").single() as MarkdownParagraph

        val formula = "a_i + b_j = \\frac{1}{2}"
        assertEquals(1, paragraph.inlineMath.size)
        assertEquals(formula, paragraph.inlineMath.single().latex)
        assertTrue(paragraph.text.text.contains("\\($formula\\)"))
        assertTrue(paragraph.text.getStringAnnotations("androidx.compose.foundation.text.inlineContent", 0, paragraph.text.length).isNotEmpty())
    }

    @Test
    fun displayBracketsBecomeMathBlockWithoutLosingEscapes() {
        val math = blocks("\\[\n\\sum_{i=1}^{n} a_i = \\{x \\mid x > 0\\}\n\\]").single() as MarkdownMath

        assertEquals("\\sum_{i=1}^{n} a_i = \\{x \\mid x > 0\\}", math.latex)
    }

    @Test
    fun singleLineDisplayBracketsAreMath() {
        val math = blocks("推导如下：\n\n\\[ E = mc^2 \\]").last() as MarkdownMath
        assertEquals("E = mc^2", math.latex)
    }

    @Test
    fun normalizationPreservesOffsets() {
        val source = "a \\(x\\) b\n\n\\[\ny\n\\]"
        assertEquals(source.length, TexMathDelimiters.normalize(source).length)
    }

    @Test
    fun escapedMarkdownBracketsAndCodeAreNotMath() {
        listOf(
            "数组 arr\\[0\\] 的值",
            "`\\(x\\)` 是行内代码",
            "```latex\n\\[\nx\n\\]\n```",
            "转义反斜杠 \\\\(x\\\\) 不是公式",
            "未闭合 \\(x 后面没有了",
            "跨空行 \\(x\n\ny\\) 不是公式",
        ).forEach { source ->
            assertEquals(source, TexMathDelimiters.normalize(source))
        }
    }

    @Test
    fun listQuoteAndIndentedCodeKeepTexDelimitersLiteral() {
        val sources = listOf(
            "- ~~~tex\n  \\(a_i\\)\n  \\[b_j\\]\n  ~~~\n\n\\(outside\\)",
            "> ```tex\n> \\(a_i\\)\n> \\[b_j\\]\n> ```\n\n\\(outside\\)",
            "    \\(a_i\\)\n    \\[b_j\\]\n\n\\(outside\\)",
        )
        sources.forEach { source ->
            assertEquals(source.replace("\\(outside\\)", "\$\$outside\$\$"), TexMathDelimiters.normalize(source))
        }
    }

    @Test
    fun inlineCodeCannotOpenMathOrSupplyItsCloser() {
        assertEquals(
            "行内 `\\(literal\\)` 后 \$\$outside\$\$",
            TexMathDelimiters.normalize("行内 `\\(literal\\)` 后 \\(outside\\)"),
        )
        assertEquals("未闭合 \\(x `\\)` y", TexMathDelimiters.normalize("未闭合 \\(x `\\)` y"))
    }

    @Test
    fun indentedCodeRendersOriginalTexSource() {
        val source = "    \\(a_i\\)\n    \\[b_j\\]"
        val code = blocks(source).single() as MarkdownCode
        assertEquals("\\(a_i\\)\n\\[b_j\\]", code.text.text)
    }

    @Test
    fun unclosedTexOpenersRenderWithBackslashes() {
        listOf("未闭合 \\(x", "未闭合 \\[x").forEach { source ->
            val paragraph = blocks(source).single() as MarkdownParagraph
            assertEquals(source, paragraph.text.text)
            assertTrue(paragraph.inlineMath.isEmpty())
        }
        val paragraph = blocks("转义 \\\\(x 与数组 arr\\[0\\]").single() as MarkdownParagraph
        assertEquals("转义 \\(x 与数组 arr[0]", paragraph.text.text)
    }

    @Test(timeout = 1_000)
    fun fencedBlankLinesPreserveCodeAndNormalizeSurroundingMath() {
        listOf("```", "~~~").forEach { fence ->
            listOf("\n", "\r\n").forEach { newline ->
                val code = listOf("\\(a_i\\)", "", "", " ", "\t", "\\[", "b_j", "\\]")
                    .joinToString(newline)
                val fenced = "${fence}latex$newline$code$newline$fence"
                val source = "\\(before\\)$newline$fenced$newline\\[after\\]"
                val expected = "\$\$before\$\$$newline$fenced$newline\$\$after\$\$"

                assertEquals(fenced, TexMathDelimiters.normalize(fenced))
                assertEquals(expected, TexMathDelimiters.normalize(source))
            }
        }
    }

    @Test(timeout = 1_000)
    fun unclosedFencesPreserveBlankLinesThroughEof() {
        listOf("```", "~~~").forEach { fence ->
            listOf("", "\n", "\n\n").forEach { ending ->
                val source = "${fence}latex\n\n\n\\(literal\\)$ending"

                assertEquals(source, TexMathDelimiters.normalize(source))
            }
        }
    }

    @Test(timeout = 1_000)
    fun shortOrMismatchedFencesDoNotExposeCodeToMathNormalization() {
        listOf("````" to "~~~", "~~~~" to "```").forEach { (fence, otherFence) ->
            val code = "${fence}latex\n\n${fence.dropLast(1)}\n\\(a_i\\)\n\n" +
                "$otherFence\n\\[b_j\\]\n\n$fence${fence.first()}"
            val source = "$code\n\\(after\\)"

            assertEquals("$code\n\$\$after\$\$", TexMathDelimiters.normalize(source))
        }
    }

    @Test
    fun unmatchedBacktickDoesNotHideLaterFormula() {
        val normalized = TexMathDelimiters.normalize("单个 ` 反引号，然后 \\(x\\)")
        assertEquals("单个 ` 反引号，然后 \$\$x\$\$", normalized)
    }

    @Test
    fun dollarMathAndCurrencyStayUnchanged() {
        listOf("价格 \$4 和 \$20 每百万", "行内 \$E=mc^2\$ 结束").forEach { source ->
            assertEquals(source, TexMathDelimiters.normalize(source))
        }
        val paragraph = blocks("价格 \$4 和 \$20 每百万").single() as MarkdownParagraph
        assertFalse(paragraph.text.spanStyles.any { it.item.fontFamily == FontFamily.Monospace })
    }

    // 只有 DocumentGfmParserSession 会跑 TeX 预处理，流式那两例用它配 isComplete = false。
    @Test
    fun streamingUnclosedDisplayMathConvertsOnceClosed() {
        val session = DocumentGfmParserSession(mathCache)
        val partial = session.parse("\\[\n\\frac{a}{b}", isComplete = false, style = testStyle).document.blocks
        assertFalse(partial.any { it is MarkdownMath })
        val complete = session.parse("\\[\n\\frac{a}{b}\n\\]", isComplete = true, style = testStyle).document.blocks
        assertEquals("\\frac{a}{b}", (complete.single() as MarkdownMath).latex)
    }

    @Test(timeout = 5_000)
    fun streamingFencedBlankLinesKeepCodeAndResumeMathAfterClosing() {
        listOf("```", "~~~").forEach { fence ->
            val session = DocumentGfmParserSession(mathCache)
            val code = "\\(a_i\\)\n\n\n\\[\nb_j\n\\]"
            val openSource = "前 \\(before\\)\n\n${fence}latex\n$code"
            val source = "$openSource\n$fence\n\n\\[after\\]"

            for (end in 0..source.length) {
                val prefix = source.substring(0, end)
                val partial = session.parse(prefix, isComplete = false, style = testStyle)
                assertEquals(prefix, partial.originalSource)
                if (end == openSource.length) {
                    val partialCode = partial.document.blocks.filterIsInstance<MarkdownCode>().single()
                    assertEquals(code, partialCode.text.text)
                }
            }

            val complete = session.parse(source, isComplete = true, style = testStyle)
            assertEquals(source, complete.originalSource)
            assertEquals(
                "前 \$\$before\$\$\n\n${fence}latex\n$code\n$fence\n\n\$\$after\$\$",
                complete.renderedSource,
            )
            val codeBlocks = complete.document.blocks.filterIsInstance<MarkdownCode>()
            val fencedCode = codeBlocks.single()
            assertEquals("latex", fencedCode.language)
            assertEquals(code, fencedCode.text.text)
            assertEquals(source.indexOf(fence), fencedCode.offset)
            val math = complete.document.blocks.filterIsInstance<MarkdownMath>().single()
            assertEquals("after", math.latex)
            assertEquals(source.indexOf("\\[after\\]"), math.offset)
        }
    }

    private fun blocks(source: String): List<MarkdownBlock> =
        DocumentGfmParserSession(mathCache).parse(source, isComplete = true, style = testStyle).document.blocks
}
