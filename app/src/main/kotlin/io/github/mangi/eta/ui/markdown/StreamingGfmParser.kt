package io.github.mangi.eta.ui.markdown

import com.mikepenz.markdown.model.ReferenceLinkHandlerImpl
import com.mikepenz.markdown.model.State
import org.intellij.markdown.parser.MarkdownParser

/**
 * 面向追加式模型输出的 GFM 解析会话。
 *
 * 每次提交都在调用线程完成一次完整 GFM 解析；调用方应把会话限制在后台串行
 * dispatcher。完整解析让块级语法遵循同一套 CommonMark/GFM 规则，而不是由 UI
 * 猜测节点类型。流尚未结束时，仅在虚拟 EOF 上补齐仍在等待闭合的结构，虚拟字符
 * 不会写回消息，也不会进入最终快照。
 */
internal class StreamingGfmParserSession {
    private val referenceLinkHandler = ReferenceLinkHandlerImpl()
    private var acceptedSource = ""
    private val preparedSession = PreparedMarkdownSession()
    private var previousComplete: Boolean? = null

    fun parse(source: String, isComplete: Boolean, renderSpec: PreparedMarkdownSpec? = null): StreamingGfmSnapshot {
        val source = NumericCitationMarkup.strip(source)
        if (!source.startsWith(acceptedSource)) {
            // 会话恢复或上游修正消息时重新建立基线；解析器本身没有可泄漏到新文档
            // 的语法状态，后续快照仍保持追加式处理。
            acceptedSource = ""
            preparedSession.clear()
        }
        acceptedSource = source
        // A terminal parse must rebuild reference-dependent inputs, even for unchanged text.
        if (previousComplete != isComplete) preparedSession.clear()
        previousComplete = isComplete

        val renderedSource = StreamingGfmProjection.project(
            source = source,
            isComplete = isComplete,
        )
        val root = MarkdownParser(ChatGfmFlavourDescriptor(source)).buildMarkdownTreeFromString(renderedSource)
        return StreamingGfmSnapshot(
            originalSource = source,
            renderedSource = renderedSource,
            isComplete = isComplete,
            renderSpec = renderSpec,
            preparedBlocks = preparedSession.prepare(root, renderedSource, renderSpec),
            state = State.Success(
                node = root,
                content = renderedSource,
                linksLookedUp = false,
                referenceLinkHandler = referenceLinkHandler,
            ),
        )
    }
}

internal data class StreamingGfmSnapshot(
    val originalSource: String,
    val renderedSource: String,
    val isComplete: Boolean,
    val state: State.Success,
    val preparedBlocks: List<PreparedMarkdownBlock> = emptyList(),
    val renderSpec: PreparedMarkdownSpec? = null,
)

/** Returns a snapshot to publish, or null when the visible AST would not change. */
internal fun nextStreamingSnapshot(
    current: StreamingGfmSnapshot?,
    parsed: StreamingGfmSnapshot,
): StreamingGfmSnapshot? {
    if (current == null) return parsed
    if (current.originalSource != parsed.originalSource ||
        current.renderedSource != parsed.renderedSource
    ) {
        return parsed
    }
    if (current.renderSpec != parsed.renderSpec) return parsed
    if (current.isComplete != parsed.isComplete) {
        return if (parsed.renderSpec != null) parsed
            else current.copy(isComplete = parsed.isComplete)
    }
    return null
}

/**
 * 为真实 EOF 和“暂时没有更多字符”的流式 EOF 建立不同语义。
 *
 * - 表格在分隔行确认前不发布候选表头，避免先按普通段落显示竖线。
 * - 未闭合链接保留在解析器缓冲区，避免把半截目标地址暴露给 UI。
 * - 已确认开始的围栏代码、代码 span 和强调结构使用只存在于解析快照中的
 *   虚拟闭合符，使其从第一次可判定时就保持同一种节点类型。
 */
internal object StreamingGfmProjection {
    fun project(source: String, isComplete: Boolean): String {
        if (isComplete || source.isEmpty()) return source

        val tableSafeEnd = ambiguousTableStart(source) ?: source.length
        var projected = source.substring(0, tableSafeEnd)

        val openFence = findOpenFence(projected)
        if (openFence != null) {
            if (!projected.endsWith('\n')) projected += "\n"
            return projected + openFence.marker.toString().repeat(openFence.length)
        }

        val pendingLinkStart = findPendingLinkStart(projected)
        if (pendingLinkStart != null) {
            projected = projected.substring(0, pendingLinkStart)
        }

        val inlineClosures = findInlineClosures(projected)
        return projected + inlineClosures
    }

    private fun ambiguousTableStart(source: String): Int? {
        if (hasOpenDisplayMathBlock(source)) return null
        val lines = source.toLineSlices()
        if (lines.isEmpty()) return null

        val blockStart = lines.indexOfLast { it.text.isBlank() }
            .let { blankIndex -> if (blankIndex == -1) 0 else blankIndex + 1 }
        val blockLines = lines.subList(blockStart, lines.size)
        if (blockLines.isEmpty()) return null

        val confirmedTable = (1 until blockLines.size).any { index ->
            containsUnescapedPipe(blockLines[index - 1].text) &&
                isValidTableDelimiter(blockLines[index].text)
        }
        if (confirmedTable) return null

        val current = blockLines.last()
        val previous = blockLines.getOrNull(blockLines.lastIndex - 1)

        if (previous != null && containsUnescapedPipe(previous.text)) {
            if (current.text.isEmpty()) {
                return if (source.endsWith("\n\n")) null else previous.start
            }
            if (isTableDelimiterCandidate(current.text)) {
                return if (isValidTableDelimiter(current.text)) null else previous.start
            }
        }

        return current.start.takeIf {
            current.text.isNotBlank() && containsUnescapedPipe(current.text)
        }
    }

    private fun findOpenFence(source: String): Fence? {
        var openFence: Fence? = null
        source.toLineSlices().forEach { line ->
            val marker = line.fenceMarker() ?: return@forEach
            val current = openFence
            if (current == null) {
                openFence = marker
            } else if (
                marker.marker == current.marker &&
                marker.length >= current.length &&
                marker.isClosing
            ) {
                openFence = null
            }
        }
        return openFence
    }

    private fun findPendingLinkStart(source: String): Int? {
        val bracketStack = ArrayDeque<Int>()
        var inlineCodeTicks = 0
        var openLinkStart: Int? = null
        var linkParenthesisDepth = 0
        var lastClosedBracketStart: Int? = null
        var lastClosedBracketEnd = -1
        var index = 0

        while (index < source.length) {
            if (source.isUnclosedTexMathTailAt(index)) break
            if (source[index] == '\\') {
                index += 2
                continue
            }
            if (source[index] == '`') {
                val runLength = source.runLengthAt(index, '`')
                inlineCodeTicks = when {
                    inlineCodeTicks == 0 -> runLength
                    inlineCodeTicks == runLength -> 0
                    else -> inlineCodeTicks
                }
                index += runLength
                continue
            }
            if (inlineCodeTicks != 0) {
                index += 1
                continue
            }
            if (source[index] == '$' && openLinkStart == null) {
                val mathEnd = source.consumeMathSpanOrTailAt(index)
                if (mathEnd < 0) break
                if (mathEnd > index) {
                    index = mathEnd
                    continue
                }
            }

            val char = source[index]
            if (openLinkStart != null) {
                when (char) {
                    '(' -> linkParenthesisDepth += 1
                    ')' -> {
                        linkParenthesisDepth -= 1
                        if (linkParenthesisDepth == 0) {
                            openLinkStart = null
                        }
                    }
                }
                index += 1
                continue
            }

            when (char) {
                '[' -> bracketStack.addLast(index)
                ']' -> if (bracketStack.isNotEmpty()) {
                    lastClosedBracketStart = bracketStack.removeLast()
                    lastClosedBracketEnd = index
                }
                '(' -> if (lastClosedBracketEnd == index - 1) {
                    openLinkStart = lastClosedBracketStart
                    linkParenthesisDepth = 1
                }
            }
            index += 1
        }

        val pendingStart = openLinkStart ?: bracketStack.lastOrNull()
        return pendingStart?.let { start ->
            if (start > 0 && source[start - 1] == '!') start - 1 else start
        }
    }

    private fun findInlineClosures(source: String): String {
        var inlineCodeTicks = 0
        val delimiterStack = ArrayDeque<String>()
        var index = 0

        while (index < source.length) {
            if (source.isUnclosedTexMathTailAt(index)) break
            if (source[index] == '\\') {
                index += 2
                continue
            }

            if (source[index] == '`') {
                val runLength = source.runLengthAt(index, '`')
                inlineCodeTicks = when {
                    inlineCodeTicks == 0 -> runLength
                    inlineCodeTicks == runLength -> 0
                    else -> inlineCodeTicks
                }
                index += runLength
                continue
            }
            if (inlineCodeTicks != 0) {
                index += 1
                continue
            }
            if (source[index] == '$') {
                val mathEnd = source.consumeMathSpanOrTailAt(index)
                if (mathEnd < 0) break
                if (mathEnd > index) {
                    index = mathEnd
                    continue
                }
            }

            val delimiter = source.delimiterAt(index)
            if (delimiter == null) {
                index += 1
                continue
            }

            val previous = source.getOrNull(index - 1)
            val next = source.getOrNull(index + delimiter.length)
            val canOpen = next != null && !next.isWhitespace()
            val canClose = previous != null && !previous.isWhitespace()
            val intrawordUnderscore = delimiter.contains('_') &&
                previous?.isLetterOrDigit() == true &&
                next?.isLetterOrDigit() == true

            when {
                canClose && delimiterStack.lastOrNull() == delimiter -> delimiterStack.removeLast()
                canOpen && !intrawordUnderscore -> delimiterStack.addLast(delimiter)
            }
            index += delimiter.length
        }

        return buildString {
            if (inlineCodeTicks != 0) {
                append("`".repeat(inlineCodeTicks))
            }
            delimiterStack.reversed().forEach(::append)
        }
    }

    private fun hasOpenDisplayMathBlock(source: String): Boolean {
        var openFence: Fence? = null
        var displayCloser: String? = null
        for (line in source.toLineSlices()) {
            val marker = line.fenceMarker()
            if (marker != null) {
                val current = openFence
                if (current == null && displayCloser == null) {
                    openFence = marker
                    continue
                } else if (current != null && marker.marker == current.marker &&
                    marker.length >= current.length && marker.isClosing) {
                    openFence = null
                    continue
                }
            }
            if (openFence != null) continue
            val trimmedStart = line.text.trimStart(' ')
            val indent = line.text.length - trimmedStart.length
            if (displayCloser == null) {
                if (indent <= 3 && trimmedStart.startsWith("\\[") &&
                    !trimmedStart.substring(2).endsWithUnescapedTexCloser("\\]")) {
                    displayCloser = "\\]"
                }
                if (indent <= 3 && trimmedStart.startsWith("$$") && !trimmedStart.startsWith("$$$")) {
                    if (!trimmedStart.substring(2).endsWithUnescapedDoubleDollar()) displayCloser = "$$"
                }
            } else if (displayCloser == "$$" && line.text.endsWithUnescapedDoubleDollar()) {
                displayCloser = null
            } else if (displayCloser == "\\]" && line.text.trimEnd(' ', '\t', '\r').endsWithUnescapedTexCloser("\\]")) {
                displayCloser = null
            }
        }
        return displayCloser != null
    }

    private fun String.isUnclosedTexMathTailAt(index: Int): Boolean {
        if (!startsWith("\\(", index) && !startsWith("\\[", index)) return false
        if (index > 0 && this[index - 1] == '\\') return false
        if (startsWith("\\[", index)) {
            val lineStart = lastIndexOf('\n', index - 1) + 1
            if (substring(lineStart, index).isNotBlank()) return false
            var cursor = index + 2
            while (cursor < length) {
                if (this[cursor] == '\\') {
                    if (cursor + 1 < length && this[cursor + 1] == ']') {
                        val lineEnd = indexOf('\n', cursor + 2).let { if (it < 0) length else it }
                        if (substring(cursor + 2, lineEnd).isBlank()) return false
                    }
                    cursor += 2
                } else {
                    if (this[cursor] == '\n') {
                        val nextStart = cursor + 1
                        val nextEnd = indexOf('\n', nextStart).let { if (it < 0) length else it }
                        if (substring(nextStart, nextEnd).fenceMarker() != null) return false
                    }
                    cursor += 1
                }
            }
            return true
        }
        var cursor = index + 2
        while (cursor < length) {
            if (this[cursor] == '\\') {
                if (cursor + 1 < length && this[cursor + 1] == ')') return false
                cursor += 2
            } else {
                if (this[cursor] == '\n') {
                    val nextEnd = indexOf('\n', cursor + 1).let { if (it < 0) length else it }
                    if (substring(cursor + 1, nextEnd).isBlank()) return false
                }
                cursor += 1
            }
        }
        return true
    }

    /** 返回已闭合公式后的下标；末尾未闭合公式返回 -1。 */
    private fun String.consumeMathSpanOrTailAt(index: Int): Int {
        val run = runLengthAt(index, '$')
        if (run > 2) return index + run
        if (run == 2) {
            var cursor = index + 2
            while (cursor + 1 < length) {
                if (this[cursor] == '\\') {
                    cursor += 2
                    continue
                }
                if (this[cursor] == '$' && this[cursor + 1] == '$' && getOrNull(cursor + 2) != '$') {
                    return if (substring(index + 2, cursor).isNotBlank()) cursor + 2 else index + 2
                }
                cursor += 1
            }
            return -1
        }
        val prev = getOrNull(index - 1)
        val next = getOrNull(index + 1)
        if (next == null || next.isWhitespace() || prev.isAsciiWordOrDollar()) return index + 1
        var cursor = index + 1
        while (cursor < length) {
            if (this[cursor] == '\\') {
                cursor += 2
                continue
            }
            if (this[cursor] == '\n') {
                val nextEnd = indexOf('\n', cursor + 1).let { if (it < 0) length else it }
                if (substring(cursor + 1, nextEnd).isBlank()) return index + 1
            }
            if (this[cursor] == '$') {
                val closeRun = runLengthAt(cursor, '$')
                if (closeRun != 1) return index + 1
                val canClose = getOrNull(cursor - 1)?.isWhitespace() == false &&
                    !getOrNull(cursor + 1).isAsciiWordOrDollar()
                return if (canClose && substring(index + 1, cursor).isNotBlank()) cursor + 1 else index + 1
            }
            cursor += 1
        }
        val tail = substring(index + 1)
        val looksLikeStreamingFormula = '\n' !in tail && tail.any {
            it == '\\' || it == '^' || it == '_' || it == '{' || it == '[' || it == '='
        }
        return if (looksLikeStreamingFormula) -1 else index + 1
    }

    private fun String.endsWithUnescapedTexCloser(closer: String): Boolean {
        if (!endsWith(closer)) return false
        var backslashes = 0
        var cursor = length - closer.length
        while (cursor >= 0 && this[cursor] == '\\') {
            backslashes += 1
            cursor -= 1
        }
        return backslashes % 2 == 1
    }

    private fun String.endsWithUnescapedDoubleDollar(): Boolean {
        val trimmed = trimEnd(' ', '\t', '\r')
        if (trimmed.length < 2 || !trimmed.endsWith("$$") || trimmed.endsWith("$$$")) return false
        var backslashes = 0
        var cursor = trimmed.length - 3
        while (cursor >= 0 && trimmed[cursor] == '\\') {
            backslashes += 1
            cursor -= 1
        }
        return backslashes % 2 == 0
    }

    private fun Char?.isAsciiWordOrDollar(): Boolean =
        this != null && (this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_' || this == '$')

    private fun String.delimiterAt(index: Int): String? = when {
        startsWith("**", index) -> "**"
        startsWith("__", index) -> "__"
        startsWith("~~", index) -> "~~"
        this[index] == '*' -> "*"
        this[index] == '_' -> "_"
        else -> null
    }

    private fun String.runLengthAt(start: Int, char: Char): Int {
        var end = start
        while (end < length && this[end] == char) end += 1
        return end - start
    }

    private fun containsUnescapedPipe(line: String): Boolean {
        var escaped = false
        line.forEach { char ->
            when {
                escaped -> escaped = false
                char == '\\' -> escaped = true
                char == '|' -> return true
            }
        }
        return false
    }

    private fun isTableDelimiterCandidate(line: String): Boolean {
        val trimmed = line.trim()
        return trimmed.isNotEmpty() &&
            trimmed.all { char -> char == '|' || char == ':' || char == '-' || char.isWhitespace() }
    }

    private fun isValidTableDelimiter(line: String): Boolean {
        val trimmed = line.trim().removePrefix("|").removeSuffix("|")
        val cells = trimmed.split('|').map(String::trim)
        return cells.isNotEmpty() && cells.all { cell ->
            val withoutColons = cell.removePrefix(":").removeSuffix(":")
            withoutColons.length >= 3 && withoutColons.all { it == '-' }
        }
    }

    private fun String.toLineSlices(): List<LineSlice> {
        val result = mutableListOf<LineSlice>()
        var start = 0
        for (index in indices) {
            if (this[index] != '\n') continue
            val end = if (index > start && this[index - 1] == '\r') index - 1 else index
            result += LineSlice(start = start, text = substring(start, end))
            start = index + 1
        }
        result += LineSlice(start = start, text = substring(start))
        return result
    }

    private fun LineSlice.fenceMarker(): Fence? = text.fenceMarker()

    private fun String.fenceMarker(): Fence? {
        var index = 0
        while (index < length && index < 4 && this[index] == ' ') index += 1
        if (index > 3) return null
        val marker = getOrNull(index)?.takeIf { it == '`' || it == '~' } ?: return null
        val runLength = runLengthAt(index, marker)
        if (runLength < 3) return null
        val suffix = substring(index + runLength)
        return Fence(
            marker = marker,
            length = runLength,
            isClosing = suffix.isBlank(),
        )
    }

    private data class LineSlice(
        val start: Int,
        val text: String,
    )

    private data class Fence(
        val marker: Char,
        val length: Int,
        val isClosing: Boolean,
    )
}


/**
 * Grok 等模型会在段首堆 `[[10]](<url>) [[9]](<url>)`。
 * 链文本只是数字，渲染成 [10] [9] … [1]，观感很差。显示前去掉这类编号引用。
 */
internal object NumericCitationMarkup {
    private val CLUSTER = Regex(
        """(?:[ 	]*\[\[(\d{1,3})\]\](?:\(<[^>
]*>\)|\([^)
]*\)))+[ 	]*""",
    )

    fun strip(source: String): String {
        if (!source.contains("[[")) return source
        return CLUSTER.replace(source, "")
    }
}
