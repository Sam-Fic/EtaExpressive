package io.github.mangi.eta.ui.markdown

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import io.github.mangi.eta.R

/**
 * 选择容器独占长按、拖选与点击，不在文本内叠加可点击子组件。
 *
 * BasicText 签名取证：androidx.compose.foundation:foundation-android 1.13.0-alpha01
 * AAR（gradle cache `foundation-android/1.13.0-alpha01/.../foundation.aar`）内
 * `androidx.compose.foundation.text.BasicTextKt.BasicText-CL7eQgs`：
 * AnnotatedString 重载含 `Map<String, InlineTextContent>`、`onTextLayout`、`softWrap`。
 */
@Composable
internal fun ChatSelectableText(
    text: AnnotatedString,
    style: TextStyle,
    modifier: Modifier = Modifier,
    onTextLayout: (TextLayoutResult) -> Unit = {},
    softWrap: Boolean = true,
    inlineContent: Map<String, InlineTextContent> = emptyMap(),
) {
    val links = remember(text) { text.getLinkAnnotations(0, text.length) }
    val selectable = remember(text) { selectableLinkText(text) }
    val layout = remember { arrayOfNulls<TextLayoutResult>(1) }
    val handler = LocalUriHandler.current
    val context = LocalContext.current
    fun open(link: LinkAnnotation) {
        if (link.linkInteractionListener != null) link.linkInteractionListener!!.onClick(link)
        else if (link is LinkAnnotation.Url) handler.openUri(link.url)
    }
    BasicText(
        text = selectable,
        style = style,
        softWrap = softWrap,
        inlineContent = inlineContent,
        modifier = modifier.then(if (links.isEmpty()) Modifier else Modifier
            .semantics {
                customActions = links.map { range ->
                    CustomAccessibilityAction(context.getString(R.string.cst_open_label, text.text.substring(range.start, range.end))) {
                        open(range.item)
                        true
                    }
                }
            }
            .pointerInput(text, handler) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    var moved = false
                    var end = down
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        end = event.changes.firstOrNull { it.id == down.id } ?: break
                        if ((end.position - down.position).getDistance() > viewConfiguration.touchSlop || event.changes.size > 1) moved = true
                    } while (end.pressed)
                    if (!end.pressed && !moved && end.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis) {
                        layout[0]?.let { result ->
                            val offset = result.getOffsetForPosition(end.position)
                            val hit = links.firstOrNull { offset >= it.start && offset < it.end }
                            if (hit != null && result.getBoundingBox(offset).contains(end.position)) open(hit.item)
                        }
                    }
                    // Never consume the down/up: selection, scrolling and toolbar must see them.
                }
            }),
        onTextLayout = { layout[0] = it; onTextLayout(it) },
    )
}

internal fun selectableLinkText(text: AnnotatedString): AnnotatedString {
    // SelectionContainer 独占长按、拖选与点击；移除 LinkAnnotation，避免 BasicText 再接管同一手势。
    // 通过注解映射保留 inline-content 等附加注解，只把链接样式复制到普通 SpanStyle。
    val selectableText = text.flatMapAnnotations { range ->
        if (range.item is LinkAnnotation) emptyList() else listOf(range)
    }
    val builder = AnnotatedString.Builder(selectableText)
    text.getLinkAnnotations(0, text.length).forEach { range ->
        range.item.styles?.style?.let { builder.addStyle(it, range.start, range.end) }
    }
    return builder.toAnnotatedString()
}
