package io.github.mangi.eta.ui.markdown

import androidx.compose.ui.text.AnnotatedString
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.LinkMap

/**
 * 把 GFM AST 转成 [MarkdownDocument]。
 *
 * 同一会话内连续构建时，源码切片未变的顶层块直接复用上一次的实例：流式输出只改动
 * 尾部块，前面的段落、表格与代码块既不重新生成 AnnotatedString，组合期也因实例相同
 * 而跳过。行内样式变化时缓存整体失效；链接表变化仅保守失效含方括号的块。
 */
internal class MarkdownDocumentBuilder(
    private val mathCache: MarkdownMathLayoutCache = markdownMathLayoutCache,
) {
    private var cache = emptyMap<Int, CachedBlock>()
    private var cacheStyle: MarkdownInlineStyle? = null
    private var cacheLinks: LinkMap? = null

    fun build(
        root: ASTNode,
        source: String,
        originalSource: String = source,
        links: LinkMap?,
        style: MarkdownInlineStyle,
    ): MarkdownDocument {
        val linksChanged = links !== cacheLinks
        if (style != cacheStyle) {
            cache = emptyMap()
            cacheStyle = style
        }
        cacheLinks = links
        val converter = BlockConverter(source, originalSource, links, style, mathCache)
        val nextCache = HashMap<Int, CachedBlock>()
        val blocks = root.children.mapNotNull { node ->
            val slice = source.substring(node.startOffset, node.endOffset)
            val originalSlice = originalSource.originalSlice(node)
            val previous = cache[node.startOffset]
            val reused = previous?.takeIf {
                it.source == slice && it.originalSource == originalSlice && (!linksChanged || !it.dependsOnLinkMap)
            }?.block
            val fresh = reused ?: converter.convert(node) ?: return@mapNotNull null
            val block = if (reused == null && !linksChanged && previous != null) {
                reuseUnchanged(previous.block, fresh)
            } else fresh
            nextCache[node.startOffset] = CachedBlock(slice, originalSlice, block)
            block
        }
        cache = nextCache
        return MarkdownDocument(blocks = blocks, revealKeys = blocks.revealKeys(), inlineStyle = style)
    }

    // Preserve nested identities within their parent; offsets alone are not global keys.
    private fun reuseBlocks(old: List<MarkdownBlock>, fresh: List<MarkdownBlock>): List<MarkdownBlock> {
        val byKey = old.associateBy { it.offset to it::class }
        val merged = fresh.map { block ->
            byKey[block.offset to block::class]?.let { reuseUnchanged(it, block) } ?: block
        }
        return if (old.size == merged.size && merged.indices.all { merged[it] === old[it] }) old else merged
    }

    private fun reuseUnchanged(old: MarkdownBlock, fresh: MarkdownBlock): MarkdownBlock {
        if (old.offset != fresh.offset || old::class != fresh::class) return fresh
        if (old == fresh) return old
        return when {
            old is MarkdownList && fresh is MarkdownList -> {
                val oldItems = old.items.associateBy { it.offset }
                fresh.copy(items = fresh.items.map { item ->
                    val previous = oldItems[item.offset]
                    when {
                        previous == null -> item
                        previous == item -> previous
                        else -> item.copy(blocks = reuseBlocks(previous.blocks, item.blocks))
                    }
                })
            }
            old is MarkdownQuote && fresh is MarkdownQuote -> fresh.copy(blocks = reuseBlocks(old.blocks, fresh.blocks))
            old is MarkdownAlert && fresh is MarkdownAlert -> fresh.copy(blocks = reuseBlocks(old.blocks, fresh.blocks))
            else -> fresh
        }
    }

    private class CachedBlock(val source: String, val originalSource: String, val block: MarkdownBlock) {
        // Reference links and images require '['. Conservatively refresh every
        // bracket-bearing block, including literal brackets and inline links.
        val dependsOnLinkMap: Boolean = '[' in source
    }
}

private class BlockConverter(
    private val source: String,
    private val originalSource: String,
    private val links: LinkMap?,
    private val style: MarkdownInlineStyle,
    private val mathCache: MarkdownMathLayoutCache,
) {
    fun convert(node: ASTNode): MarkdownBlock? = when (node.type) {
        MarkdownTokenTypes.EOL,
        MarkdownTokenTypes.WHITE_SPACE,
        MarkdownTokenTypes.BLOCK_QUOTE,
        MarkdownElementTypes.LINK_DEFINITION,
        -> null

        MarkdownElementTypes.PARAGRAPH -> paragraph(node)
        GFMElementTypes.BLOCK_MATH -> blockMath(node)
        MarkdownElementTypes.ATX_1 -> heading(node, 1, MarkdownTokenTypes.ATX_CONTENT)
        MarkdownElementTypes.ATX_2 -> heading(node, 2, MarkdownTokenTypes.ATX_CONTENT)
        MarkdownElementTypes.ATX_3 -> heading(node, 3, MarkdownTokenTypes.ATX_CONTENT)
        MarkdownElementTypes.ATX_4 -> heading(node, 4, MarkdownTokenTypes.ATX_CONTENT)
        MarkdownElementTypes.ATX_5 -> heading(node, 5, MarkdownTokenTypes.ATX_CONTENT)
        MarkdownElementTypes.ATX_6 -> heading(node, 6, MarkdownTokenTypes.ATX_CONTENT)
        MarkdownElementTypes.SETEXT_1 -> heading(node, 1, MarkdownTokenTypes.SETEXT_CONTENT)
        MarkdownElementTypes.SETEXT_2 -> heading(node, 2, MarkdownTokenTypes.SETEXT_CONTENT)
        MarkdownElementTypes.CODE_FENCE -> codeFence(node)
        MarkdownElementTypes.CODE_BLOCK -> indentedCode(node)
        MarkdownElementTypes.BLOCK_QUOTE -> MarkdownQuote(node.startOffset, children(node))
        GFMElementTypes.ALERT -> alert(node)
        MarkdownElementTypes.UNORDERED_LIST -> list(node, ordered = false)
        MarkdownElementTypes.ORDERED_LIST -> list(node, ordered = true)
        GFMElementTypes.TABLE -> table(node)
        MarkdownTokenTypes.HORIZONTAL_RULE -> MarkdownRule(node.startOffset)
        // 未支持的块（HTML 块等）按原文显示：宁可露出标记，也不能让内容凭空消失。
        else -> raw(node)
    }

    private fun children(node: ASTNode): List<MarkdownBlock> = node.children.mapNotNull(::convert)

    private fun paragraph(node: ASTNode): MarkdownBlock? {
        val meaningful = node.children.filterNot { it.isWhitespaceLike() }
        val math = meaningful.singleOrNull()?.takeIf {
            it.type == GFMElementTypes.BLOCK_MATH && !isInlineParenthesisMath(it)
        }
        if (math != null) {
            return blockMath(math, blockOffset = node.startOffset)
        }
        val content = inline(node.children)
        return if (content.text.isEmpty()) null else MarkdownParagraph(node.startOffset, content.text, content.inlineMath)
    }

    private fun heading(node: ASTNode, level: Int, contentType: org.intellij.markdown.IElementType): MarkdownBlock {
        val nodes = node.child(contentType)?.children.orEmpty()
        val content = inline(nodes)
        return MarkdownHeading(node.startOffset, level, content.text, content.inlineMath)
    }

    /**
     * 围栏内容由 CODE_FENCE_CONTENT 与 EOL 交替组成；列表或引用里的缩进是独立的
     * WHITE_SPACE 节点，属于外层结构，拼接时跳过。
     */
    private fun codeFence(node: ASTNode): MarkdownBlock {
        val language = node.child(MarkdownTokenTypes.FENCE_LANG)
            ?.text()?.trim()?.substringBefore(' ')?.takeIf(String::isNotEmpty)
        val body = StringBuilder()
        var inBody = false
        for (child in node.children) {
            when (child.type) {
                MarkdownTokenTypes.CODE_FENCE_END -> break
                MarkdownTokenTypes.EOL -> if (inBody) body.append('\n') else inBody = true
                MarkdownTokenTypes.CODE_FENCE_CONTENT -> if (inBody) body.append(child.text())
            }
        }
        if (body.endsWith('\n')) body.setLength(body.length - 1)
        return MarkdownCode(node.startOffset, language, AnnotatedString(body.toString()))
    }

    private fun indentedCode(node: ASTNode): MarkdownBlock {
        val body = buildString {
            node.children.forEach { child ->
                when (child.type) {
                    MarkdownTokenTypes.CODE_LINE -> append(child.text().removeIndent(4))
                    MarkdownTokenTypes.EOL -> append('\n')
                }
            }
        }.trimEnd('\n')
        return MarkdownCode(node.startOffset, language = null, text = AnnotatedString(body))
    }

    private fun alert(node: ASTNode): MarkdownBlock {
        val title = node.child(GFMTokenTypes.ALERT_TITLE)?.text().orEmpty()
        val kind = when (title.removeSurrounding("[!", "]").uppercase()) {
            "TIP" -> MarkdownAlertKind.Tip
            "IMPORTANT" -> MarkdownAlertKind.Important
            "WARNING" -> MarkdownAlertKind.Warning
            "CAUTION" -> MarkdownAlertKind.Caution
            else -> MarkdownAlertKind.Note
        }
        val blocks = node.children.filterNot { it.type == GFMTokenTypes.ALERT_TITLE }.mapNotNull(::convert)
        return MarkdownAlert(node.startOffset, kind, blocks)
    }

    private fun list(node: ASTNode, ordered: Boolean): MarkdownBlock {
        val itemNodes = node.children.filter { it.type == MarkdownElementTypes.LIST_ITEM }
        val start = if (ordered) {
            itemNodes.firstOrNull()?.child(MarkdownTokenTypes.LIST_NUMBER)
                ?.text()?.takeWhile(Char::isDigit)?.toIntOrNull() ?: 1
        } else {
            null
        }
        val items = itemNodes.mapIndexed { index, item ->
            val blocks = item.children.mapNotNull { child ->
                when (child.type) {
                    MarkdownTokenTypes.LIST_BULLET,
                    MarkdownTokenTypes.LIST_NUMBER,
                    GFMTokenTypes.CHECK_BOX,
                    -> null
                    else -> convert(child)
                }
            }
            MarkdownListItem(
                offset = item.startOffset,
                number = start?.plus(index),
                checked = item.child(GFMTokenTypes.CHECK_BOX)?.text()?.let { box -> 'x' in box || 'X' in box },
                blocks = blocks,
                markerRevealKey = blocks.firstRevealKey().takeUnless { blocks.containsDocumentImage() },
                containsImage = blocks.containsDocumentImage(),
            )
        }
        val loose = node.hasBlankLine() || itemNodes.any { it.hasBlankLine() }
        return MarkdownList(node.startOffset, ordered, loose, items)
    }

    private fun table(node: ASTNode): MarkdownBlock? {
        val header = node.child(GFMElementTypes.HEADER)?.cells() ?: return null
        val columns = header.size
        val alignments = node.children
            .firstOrNull { it.type == GFMTokenTypes.TABLE_SEPARATOR && '-' in it.text() }
            ?.text()?.parseAlignments(columns)
            ?: List(columns) { MarkdownColumnAlign.Start }
        // GFM：多余的单元格丢弃，缺少的补空，所有行与表头列数一致。
        val rows = node.children.filter { it.type == GFMElementTypes.ROW }.map { row ->
            val cells = row.cells()
            List(columns) { column ->
                cells.getOrNull(column) ?: MarkdownTableCell(row.endOffset, AnnotatedString(""))
            }
        }
        return MarkdownTable(node.startOffset, alignments, header, rows)
    }

    private fun ASTNode.cells(): List<MarkdownTableCell> = children
        .filter { it.type == GFMTokenTypes.CELL }
        .map { cell ->
            val content = inline(cell.children)
            MarkdownTableCell(cell.startOffset, content.text, content.inlineMath)
        }

    private fun raw(node: ASTNode): MarkdownBlock? {
        val text = node.text().trim()
        return if (text.isEmpty()) null else MarkdownParagraph(node.startOffset, AnnotatedString(text))
    }

    private fun inline(nodes: List<ASTNode>): MarkdownInlineContent = inlineContent(
        nodes, source, originalSource, links, style, mathCache,
    )

    private fun blockMath(node: ASTNode, blockOffset: Int = node.startOffset): MarkdownBlock? {
        val extracted = extractBlockMath(node) ?: return null
        return MarkdownMath(
            offset = blockOffset,
            latex = extracted.latex,
            rawSource = extracted.rawSource,
            displayList = mathCache.layout(extracted.latex, displayMode = true),
        )
    }

    private fun isInlineParenthesisMath(node: ASTNode): Boolean {
        val open = node.children.firstOrNull { it.type == GFMTokenTypes.DOLLAR } ?: return false
        return open.startOffset + 2 <= originalSource.length && originalSource.startsWith("\\(", open.startOffset)
    }

    private data class ExtractedMath(val latex: String, val rawSource: String)

    private fun extractBlockMath(node: ASTNode): ExtractedMath? {
        val openIdx = node.children.indexOfFirst { it.type == GFMTokenTypes.DOLLAR }
        val closeIdx = node.children.indexOfLast { it.type == GFMTokenTypes.DOLLAR }
        if (openIdx < 0 || closeIdx <= openIdx) {
            val raw = node.originalText().trim()
            return raw.takeIf(String::isNotEmpty)?.let { ExtractedMath(it, it) }
        }
        val body = buildString {
            for (index in (openIdx + 1) until closeIdx) {
                val child = node.children[index]
                when (child.type) {
                    MarkdownTokenTypes.BLOCK_QUOTE,
                    MarkdownTokenTypes.LIST_BULLET,
                    MarkdownTokenTypes.LIST_NUMBER,
                    GFMTokenTypes.CHECK_BOX,
                    -> Unit
                    MarkdownTokenTypes.EOL -> append('\n')
                    else -> append(child.originalText())
                }
            }
        }
        val latex = body.trim('\n', '\r', ' ', '\t')
        if (latex.isEmpty()) return null
        val rawSource = node.children[openIdx].originalText() + body + node.children[closeIdx].originalText()
        return ExtractedMath(latex, rawSource)
    }

    private fun ASTNode.text(): String = source.substring(startOffset, endOffset)

    private fun ASTNode.originalText(): String = originalSource.originalSlice(this)


    /**
     * 两个连续 EOL 即源码中的空行；出现在列表项之间或列表项内部时，该列表为松散列表。
     * 末尾的空行属于列表之后的内容，不计入。
     */
    private fun ASTNode.hasBlankLine(): Boolean {
        val lastContent = children.indexOfLast { it.type != MarkdownTokenTypes.EOL }
        return (1..lastContent).any { index ->
            children[index - 1].type == MarkdownTokenTypes.EOL && children[index].type == MarkdownTokenTypes.EOL
        }
    }

    private fun ASTNode.isWhitespaceLike(): Boolean =
        type == MarkdownTokenTypes.WHITE_SPACE || type == MarkdownTokenTypes.EOL

}

private fun String.originalSlice(node: ASTNode): String {
    if (node.startOffset >= length) return ""
    return substring(node.startOffset, minOf(node.endOffset, length))
}

private fun String.parseAlignments(columns: Int): List<MarkdownColumnAlign> {
    val specs = trim().removePrefix("|").removeSuffix("|").split('|').map(String::trim)
    return List(columns) { index ->
        val spec = specs.getOrNull(index).orEmpty()
        when {
            spec.startsWith(':') && spec.endsWith(':') -> MarkdownColumnAlign.Center
            spec.endsWith(':') -> MarkdownColumnAlign.End
            else -> MarkdownColumnAlign.Start
        }
    }
}

private fun String.removeIndent(max: Int): String {
    var index = 0
    while (index < length && index < max && this[index] == ' ') index += 1
    return substring(index)
}

internal fun List<MarkdownBlock>.revealKeys(): Set<RevealBlockKey> = buildSet {
    fun collect(block: MarkdownBlock) {
        when (block) {
            is MarkdownTextBlock -> {
                val images = block.text.getStringAnnotations(DOCUMENT_IMAGE_TAG, 0, block.text.length)
                if (images.isEmpty()) {
                    if (block.text.isNotEmpty()) add(block.revealKey)
                } else {
                    // Image paragraphs already displayed selectable captions without reveal.
                    // Do not count placeholders/captions as pending text records.
                }
            }
            is MarkdownQuote -> block.blocks.forEach(::collect)
            is MarkdownAlert -> block.blocks.forEach(::collect)
            is MarkdownList -> block.items.forEach { item -> item.blocks.forEach(::collect) }
            is MarkdownTable -> (block.header + block.rows.flatten()).forEach(::collect)
            is MarkdownRule -> Unit
            is MarkdownMath -> add(block.revealKey)
        }
    }
    this@revealKeys.forEach(::collect)
}

/** 列表项 marker 的显示时机：项内按源码顺序第一个有文字的块开始显现时。 */
private fun List<MarkdownBlock>.firstRevealKey(): RevealBlockKey? = asSequence()
    .mapNotNull { block ->
        when (block) {
            is MarkdownTextBlock -> listOf(block).revealKeys().minOrNull()
            is MarkdownQuote -> block.blocks.firstRevealKey()
            is MarkdownAlert -> block.blocks.firstRevealKey()
            is MarkdownList -> block.items.firstOrNull()?.markerRevealKey
            is MarkdownTable -> block.header.firstOrNull { it.text.isNotEmpty() }?.revealKey
            is MarkdownRule -> null
            is MarkdownMath -> block.revealKey
        }
    }
    .firstOrNull()

internal fun List<MarkdownBlock>.containsDocumentImage(): Boolean = any { block ->
    when (block) {
        is MarkdownTextBlock -> block.text.getStringAnnotations(DOCUMENT_IMAGE_TAG, 0, block.text.length).isNotEmpty()
        is MarkdownQuote -> block.blocks.containsDocumentImage()
        is MarkdownAlert -> block.blocks.containsDocumentImage()
        is MarkdownList -> block.items.any { it.containsImage }
        is MarkdownTable -> (block.header + block.rows.flatten()).containsDocumentImage()
        is MarkdownRule -> false
        is MarkdownMath -> false
    }
}
