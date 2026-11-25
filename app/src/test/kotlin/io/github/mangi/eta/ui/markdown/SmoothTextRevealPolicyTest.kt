package io.github.mangi.eta.ui.markdown

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmoothTextRevealPolicyTest {
    @Test
    fun coordinatorTracksBackgroundAnimationSuspension() {
        val coordinator = SmoothTextRevealCoordinator()

        assertEquals(false, coordinator.isAnimationPaused)
        coordinator.pauseAnimationsAndCatchUp()
        assertEquals(true, coordinator.isAnimationPaused)
        coordinator.resumeAnimationsAfterCatchUp()
        assertEquals(false, coordinator.isAnimationPaused)
    }

    @Test
    fun emptyAndOrdinaryTextExposeEveryGraphemeBoundary() {
        assertArrayEquals(intArrayOf(0), graphemeBoundaries(""))
        assertArrayEquals(intArrayOf(0, 1, 2, 3), graphemeBoundaries("A中B"))
    }

    @Test
    fun emojiSurrogatePairIsOneGrapheme() {
        assertArrayEquals(
            intArrayOf(0, 1, 3, 4),
            graphemeBoundaries("A😀B"),
        )
    }

    @Test
    fun extendedEmojiSequencesAreNeverSplit() {
        assertArrayEquals(
            intArrayOf(0, 1, 12, 13),
            graphemeBoundaries("A👨‍👩‍👧‍👦B"),
        )
        assertArrayEquals(
            intArrayOf(0, 1, 5, 6),
            graphemeBoundaries("A👍🏽B"),
        )
        assertArrayEquals(
            intArrayOf(0, 1, 5, 6),
            graphemeBoundaries("A🇨🇳B"),
        )
    }

    @Test
    fun combiningMarkAndCrLfStayInOneGrapheme() {
        assertArrayEquals(
            intArrayOf(0, 1, 3, 4),
            graphemeBoundaries("Ae\u0301B"),
        )
        assertArrayEquals(
            intArrayOf(0, 1, 3, 4),
            graphemeBoundaries("A\r\nB"),
        )
    }

    @Test
    fun appendedTextOnlyRebuildsTheLastPotentiallyExtendedGrapheme() {
        val familyPrefix = "A👨‍👩"
        val prefixBoundaries = graphemeBoundaries(familyPrefix)
        val family = "$familyPrefix‍👧‍👦B"

        assertArrayEquals(
            graphemeBoundaries(family),
            updateGraphemeBoundaries(familyPrefix, prefixBoundaries, family),
        )
        assertArrayEquals(
            graphemeBoundaries("A\r\nB"),
            updateGraphemeBoundaries("A\r", graphemeBoundaries("A\r"), "A\r\nB"),
        )
    }

    @Test
    fun nonAppendReplacementFallsBackToACompleteBoundaryScan() {
        val previous = "alpha 😀"
        val replacement = "beta 👨‍👩‍👧‍👦"

        assertArrayEquals(
            graphemeBoundaries(replacement),
            updateGraphemeBoundaries(previous, graphemeBoundaries(previous), replacement),
        )
    }

    @Test
    fun replacementSharingPrefixInsideSurrogatePairFallsBackToCompleteScan() {
        // 增量重建只处理纯追加；替换即使共享 UTF-16 前缀也整体重扫，不会切开代理对。
        assertReplacementFallsBackToCompleteScan(previous = "😀 alpha", replacement = "😁 beta")
        assertReplacementFallsBackToCompleteScan(previous = "A😀x", replacement = "A😀y")
        assertReplacementFallsBackToCompleteScan(previous = "first", replacement = "second")
    }

    @Test
    fun changedExtendedGraphemeFallsBackToCompleteScanWithoutSplitting() {
        // “👨‍👩X”与“👨‍👧Y”共享的前缀结束在 ZWJ 序列中间，只能整体重扫而不是复用半截字素。
        val previous = "👨‍👩X"
        val replacement = "👨‍👧Y"

        assertArrayEquals(
            intArrayOf(0, 5, 6),
            updateGraphemeBoundaries(previous, graphemeBoundaries(previous), replacement),
        )
    }

    @Test
    fun markdownDocumentCollapsesSourceBlankLinesIntoSemanticBlocks() {
        val snapshot = DocumentGfmParserSession().parse(
            source = "第一段\n\n\n第二段",
            isComplete = true,
            style = MarkdownInlineStyle(linkColor = Color.Red, codeBackground = Color.Gray),
        )

        val blocks = snapshot.document.blocks
        assertEquals(2, blocks.size)
        assertEquals(listOf("第一段", "第二段"), blocks.map { block -> (block as MarkdownParagraph).text.text })
    }

    @Test
    fun markdownBlockGapBuildsReadableHierarchyWithoutLeadingGap() {
        val first = MarkdownParagraph(0, AnnotatedString("第一段"))
        val second = MarkdownParagraph(4, AnnotatedString("第二段"))
        val heading = MarkdownHeading(8, level = 2, text = AnnotatedString("小节"))
        val subHeading = MarkdownHeading(12, level = 3, text = AnnotatedString("子节"))
        val list = MarkdownList(16, ordered = false, loose = false, items = emptyList())
        val table = MarkdownTable(20, alignments = emptyList(), header = emptyList(), rows = emptyList())

        assertEquals(0.sp, markdownBlockGap(null, first, MarkdownTone.Answer))
        assertEquals(12.sp, markdownBlockGap(first, second, MarkdownTone.Answer))
        assertEquals(22.sp, markdownBlockGap(first, heading, MarkdownTone.Answer))
        assertEquals(18.sp, markdownBlockGap(first, subHeading, MarkdownTone.Answer))
        assertEquals(8.sp, markdownBlockGap(heading, second, MarkdownTone.Answer))
        assertEquals(8.sp, markdownBlockGap(heading, subHeading, MarkdownTone.Answer))
        assertEquals(14.sp, markdownBlockGap(first, list, MarkdownTone.Answer))
        assertEquals(14.sp, markdownBlockGap(table, first, MarkdownTone.Answer))

        // 思考语气的间距整体收敛。
        assertEquals(0.sp, markdownBlockGap(null, first, MarkdownTone.Thinking))
        assertEquals(9.sp, markdownBlockGap(first, second, MarkdownTone.Thinking))
        assertEquals(16.5.sp, markdownBlockGap(first, heading, MarkdownTone.Thinking))
    }

    @Test
    fun listMarkerWaitsForItsOwnContentToStartRevealing() {
        val markerKey = RevealBlockKey(10)

        assertFalse(listMarkerVisible(revealActive = true, markerKey = markerKey, started = emptySet()))
        assertTrue(listMarkerVisible(revealActive = true, markerKey = markerKey, started = setOf(markerKey)))
    }

    @Test
    fun listMarkerStaysHiddenForEmptyItemsUntilRevealEnds() {
        // 图片已降级为行内链接，不再存在“项内无文字但因图片而恒可见”的特例；
        // 空项在流式期间保持隐藏，非流式渲染不再隐藏任何 marker。
        assertFalse(listMarkerVisible(revealActive = true, markerKey = null, started = emptySet()))
        assertTrue(listMarkerVisible(revealActive = false, markerKey = null, started = null))
        assertTrue(listMarkerVisible(revealActive = false, markerKey = RevealBlockKey(10), started = emptySet()))
    }

    @Test
    fun atomicFormulaIsOneRevealStepAndKeepsFollowingText() {
        val text = "设 \$a_1 + b_1\$ 成立"
        val start = text.indexOf('$')
        val end = text.lastIndexOf('$') + 1
        val boundaries = graphemeBoundariesWithAtomicSpans(
            text,
            listOf(RevealAtomicSpan(start, end)),
        )

        assertArrayEquals(
            intArrayOf(0, 1, 2, end, end + 1, end + 2, end + 3),
            boundaries,
        )
        assertEquals(1.4f, mapProgressAcrossAtomicChange(boundaries, 1, 0.4f), 0.001f)
        assertEquals(3f, mapProgressAcrossAtomicChange(boundaries, 6, 0.7f), 0.001f)
    }

    private fun assertReplacementFallsBackToCompleteScan(previous: String, replacement: String) {
        assertArrayEquals(
            graphemeBoundaries(replacement),
            updateGraphemeBoundaries(previous, graphemeBoundaries(previous), replacement),
        )
    }
}
