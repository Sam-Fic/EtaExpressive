package io.github.mangi.eta.ui.markdown

import android.content.Context
import android.graphics.Typeface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.ratex.DisplayItem
import io.ratex.DisplayList
import io.ratex.RaTeXColor
import io.ratex.RaTeXEngine
import io.ratex.RaTeXException
import io.ratex.RaTeXFontLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun interface MathLayoutEngine {
    fun layout(latex: String, displayMode: Boolean): DisplayList?
}

/** 透明色哨兵让布局跨主题复用，绘制时再绑定当前墨色。 */
internal object RaTeXMathLayoutEngine : MathLayoutEngine {
    private val nativeUnavailable = AtomicBoolean(false)

    override fun layout(latex: String, displayMode: Boolean): DisplayList? {
        val normalized = latex.trim()
        if (normalized.isEmpty() || '\u0000' in normalized || nativeUnavailable.get()) return null
        return try {
            RaTeXEngine.parseBlocking(normalized, displayMode, 0)
        } catch (_: RaTeXException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (error: LinkageError) {
            if (nativeUnavailable.compareAndSet(false, true)) {
                AndroidAgentLogger.warn("Eta markdown math native engine unavailable: type=${error.safeLogType()}")
            }
            null
        }
    }
}

internal val markdownMathLayoutCache = MarkdownMathLayoutCache()

/** 有界 access-order LRU；成功和失败都缓存，超长公式不占用固定预算。 */
internal class MarkdownMathLayoutCache(
    private val engine: MathLayoutEngine = RaTeXMathLayoutEngine,
    private val maxEntries: Int = 256,
    private val maxCacheableChars: Int = 4_096,
) {
    init {
        require(maxEntries > 0 && maxCacheableChars > 0)
    }

    private data class Key(val latex: String, val displayMode: Boolean)
    private sealed interface Entry {
        data class Hit(val displayList: DisplayList) : Entry
        data object Miss : Entry
    }

    private val lock = Any()
    private val map = object : LinkedHashMap<Key, Entry>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Entry>?): Boolean = size > maxEntries
    }

    fun layout(latex: String, displayMode: Boolean): DisplayList? {
        val trimmed = latex.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length > maxCacheableChars) return engine.layout(trimmed, displayMode)
        val key = Key(trimmed, displayMode)
        synchronized(lock) {
            when (val cached = map[key]) {
                is Entry.Hit -> return cached.displayList
                Entry.Miss -> return null
                null -> Unit
            }
        }
        val computed = engine.layout(trimmed, displayMode)
        synchronized(lock) {
            map[key] = if (computed != null) Entry.Hit(computed) else Entry.Miss
        }
        return computed
    }
}

/** 只替换透明 item 的默认色，显式公式颜色保留并继承整体透明度。 */
internal fun DisplayList.bindDefaultColor(defaultColor: Color): DisplayList {
    if (items.isEmpty()) return this
    val fallback = RaTeXColor(defaultColor.red, defaultColor.green, defaultColor.blue, defaultColor.alpha)
    return copy(items = items.map { item ->
        when (item) {
            is DisplayItem.GlyphPath -> item.copy(color = item.color.resolveWith(fallback))
            is DisplayItem.Line -> item.copy(color = item.color.resolveWith(fallback))
            is DisplayItem.Rect -> item.copy(color = item.color.resolveWith(fallback))
            is DisplayItem.Path -> item.copy(color = item.color.resolveWith(fallback))
        }
    })
}

private fun RaTeXColor.resolveWith(fallback: RaTeXColor): RaTeXColor = when {
    a <= 0f -> fallback
    fallback.a >= 0.999f -> this
    else -> copy(a = (a * fallback.a).coerceIn(0f, 1f))
}

internal object RaTeXFontRegistry {
    private const val ASSET_FONT_DIR = "fonts"
    private val loaded = AtomicBoolean(false)
    private val loadLock = Any()
    private val supplementalCache = ConcurrentHashMap<String, Typeface>()
    private val readyState = mutableStateOf(false)

    @Composable
    fun rememberFontsReady(): Boolean {
        val ready by readyState
        if (ready) return true
        val context = LocalContext.current.applicationContext
        LaunchedEffect(context) {
            withContext(Dispatchers.IO) { ensureLoadedBlocking(context) }
        }
        return ready
    }

    fun ensureLoadedBlocking(context: Context) {
        if (loaded.get()) return
        synchronized(loadLock) {
            if (loaded.get()) return
            runCatching { RaTeXFontLoader.ensureLoaded(context.applicationContext, ASSET_FONT_DIR) }
            runCatching {
                Typeface.createFromAsset(context.assets, "$ASSET_FONT_DIR/KaTeX_Caligraphic-Bold.ttf")
            }.getOrNull()?.let { supplementalCache["Caligraphic-Bold"] = it }
            loaded.set(true)
            readyState.value = true
        }
    }

    fun resolveTypeface(fontId: String): Typeface? =
        RaTeXFontLoader.getTypeface(fontId) ?: supplementalCache[fontId] ?: Typeface.DEFAULT
}
