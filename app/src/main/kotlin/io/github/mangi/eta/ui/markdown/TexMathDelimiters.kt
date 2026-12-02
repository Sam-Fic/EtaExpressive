package io.github.mangi.eta.ui.markdown

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.parser.MarkdownParser

/**
 * 模型常用 LaTeX 的 `\(...\)` 与 `\[...\]` 写公式，GFM 不认识它们，反斜杠会被当作转义吃掉，
 * 公式里的 `_`、`\{` 也会被改写。解析前把成对的定界符等长替换为 GFM 已支持的 `$$`：
 * 源码偏移不变，块缓存、reveal key 和流式快照都不受影响。
 *
 * 只替换能确认的公式：跳过代码块与行内代码，不跨空行；`\[...\]` 必须独占一行，
 * 以免把 Markdown 转义的方括号（如 `arr\[0\]`）误判为公式。未闭合的定界符保持原文。
 */
internal object TexMathDelimiters {
    fun normalize(source: String): String {
        if ("\\(" !in source && "\\[" !in source) return source
        // 代码边界交给同一套 CommonMark/GFM AST 判定，覆盖列表、引用与缩进代码，避免手写容器规则漏判。
        val literalRanges = literalRanges(source)
        val codeRanges = literalRanges.blocks
        val output = StringBuilder(source)
        var lineStart = 0
        var index = 0
        var codeRangeIndex = 0
        while (index < source.length) {
            while (codeRangeIndex < codeRanges.size && codeRanges[codeRangeIndex].last < index) {
                codeRangeIndex += 1
            }
            codeRanges.getOrNull(codeRangeIndex)?.let { range ->
                if (index in range) {
                    index = range.last + 1
                    lineStart = if (index == 0 || source.getOrNull(index - 1) == '\n') {
                        index
                    } else {
                        source.indexOf('\n', index).let { next -> if (next < 0) source.length else next + 1 }
                    }
                    return@let
                }
            }
            if (index < lineStart) {
                index += 1
                continue
            }
            // 代码围栏到 EOF 时 range.last + 1 可等于 source.length；循环头的 < 判定在本次
            // 迭代已走过，这里必须重新判界，否则下一行 source[index] 越界（流式收尾常见）。
            if (index >= source.length) break
            val char = source[index]
            // 先消费换行，保证围栏分支跳到行尾时游标一定前进。
            if (char == '\n') {
                index += 1
                lineStart = index
                continue
            }

            when {
                char == '`' -> {
                    val run = source.runLength(index, '`')
                    index = codeSpanEnd(source, index + run, run) ?: (index + run)
                }
                char == '\\' && source.getOrNull(index + 1) == '(' -> {
                    val close = findClose(source, index + 2, ')', codeRanges, literalRanges.inline)
                    if (close == null) {
                        index += 2
                    } else {
                        output.replaceDelimiters(index, close)
                        index = close + 2
                    }
                }
                char == '\\' && source.getOrNull(index + 1) == '[' && source.isLineStart(lineStart, index) -> {
                    val close = findClose(
                        source, index + 2, ']', codeRanges, literalRanges.inline, allowBlankLines = true,
                    )?.takeIf { source.isLineEnd(it + 2) }
                    if (close == null) {
                        index += 2
                    } else {
                        output.replaceDelimiters(index, close)
                        index = close + 2
                    }
                }
                // 其余反斜杠转义（包括 `\\`）整体跳过，避免 `\\(` 被当成定界符。
                char == '\\' -> index += 2
                else -> index += 1
            }
        }
        return output.toString()
    }

    /** 行内公式不跨空行；块公式可含空行，但不吞入后续代码围栏。 */
    private fun findClose(
        source: String,
        from: Int,
        closer: Char,
        codeRanges: List<IntRange>,
        inlineCodeRanges: List<IntRange>,
        allowBlankLines: Boolean = false,
    ): Int? {
        var index = from
        while (index < source.length - 1) {
            if (codeRanges.hasOffset(index) || inlineCodeRanges.hasOffset(index)) return null
            when {
                source[index] == '\n' -> {
                    if (!allowBlankLines && source.isBlankLineAfter(index)) return null
                    index += 1
                }
                source[index] == '\\' && source[index + 1] == closer ->
                    return index.takeIf { source.substring(from, index).isNotBlank() }
                source[index] == '\\' -> index += 2
                else -> index += 1
            }
        }
        return null
    }

    /** 行内代码以等长反引号串闭合；找不到时开头的反引号只是普通字符。 */
    private fun codeSpanEnd(source: String, from: Int, run: Int): Int? {
        var index = from
        while (index < source.length) {
            when {
                source[index] == '\n' && source.isBlankLineAfter(index) -> return null
                source[index] == '`' -> {
                    val length = source.runLength(index, '`')
                    if (length == run) return index + length
                    index += length
                }
                else -> index += 1
            }
        }
        return null
    }

    private fun StringBuilder.replaceDelimiters(open: Int, close: Int) {
        replace(open, open + 2, "$$")
        replace(close, close + 2, "$$")
    }

    private data class LiteralRanges(val blocks: List<IntRange>, val inline: List<IntRange>)

    private fun literalRanges(source: String): LiteralRanges {
        // 当前版本 intellij-markdown 在 CRLF 文档里不识别代码围栏的闭合：实测 `CODE_FENCE`
        // 会一路吃到 EOF，把围栏之后的正文也当成代码（进而漏掉其后的公式归一化，甚至让游标
        // 冲到源码末尾越界）。解析前把 `\r\n` 收敛成 `\n`，再用 origOf 把 AST 偏移映射回原文，
        // 这样 [normalize] 仍在原文上等长替换，块缓存依赖的偏移不受影响。
        val lf = StringBuilder(source.length)
        val origOf = IntArray(source.length + 1)
        var offset = 0
        var lfIndex = 0
        origOf[0] = 0
        while (offset < source.length) {
            if (source[offset] == '\r' && offset + 1 < source.length && source[offset + 1] == '\n') {
                lf.append('\n')
                offset += 2
            } else {
                lf.append(source[offset])
                offset += 1
            }
            lfIndex += 1
            origOf[lfIndex] = offset
        }
        val text = lf.toString()
        val root = MarkdownParser(ChatGfmFlavourDescriptor(text)).buildMarkdownTreeFromString(text)
        val blocks = ArrayList<IntRange>()
        val inline = ArrayList<IntRange>()
        fun visit(node: ASTNode) {
            when (node.type) {
                MarkdownElementTypes.CODE_FENCE, MarkdownElementTypes.CODE_BLOCK -> {
                    blocks += node.mappedRange(text.length, origOf)
                    return
                }
                MarkdownElementTypes.CODE_SPAN -> {
                    inline += node.mappedRange(text.length, origOf)
                    return
                }
                else -> node.children.forEach(::visit)
            }
        }
        root.children.forEach(::visit)
        return LiteralRanges(blocks.sortedBy { it.first }, inline.sortedBy { it.first })
    }

    /** 把在 LF 归一化文本上解析出的节点偏移映射回原文偏移（见 [literalRanges]）。 */
    private fun ASTNode.mappedRange(textLength: Int, origOf: IntArray): IntRange {
        // 流式 EOF 的未闭合围栏与解析器异常都可能返回越界 endOffset；两侧都必须收进文本范围。
        val start = startOffset.coerceIn(0, textLength)
        val end = endOffset.coerceIn(start, textLength)
        return origOf[start] until origOf[end]
    }

    private fun List<IntRange>.hasOffset(offset: Int): Boolean {
        var low = 0
        var high = lastIndex
        while (low <= high) {
            val middle = (low + high) ushr 1
            val range = this[middle]
            when {
                offset < range.first -> high = middle - 1
                offset > range.last -> low = middle + 1
                else -> return true
            }
        }
        return false
    }

    private fun String.runLength(start: Int, char: Char): Int {
        var end = start
        while (end < length && this[end] == char) end += 1
        return end - start
    }

    private fun String.isLineStart(lineStart: Int, index: Int): Boolean =
        substring(lineStart, index).isBlank()

    private fun String.isLineEnd(index: Int): Boolean {
        val lineEnd = indexOf('\n', index).let { if (it < 0) length else it }
        return substring(index, lineEnd).isBlank()
    }

    private fun String.isBlankLineAfter(newline: Int): Boolean {
        val nextEnd = indexOf('\n', newline + 1).let { if (it < 0) length else it }
        return substring(newline + 1, nextEnd).isBlank()
    }
}
