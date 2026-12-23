package io.github.mangi.eta.agent.voice

import android.content.Context
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.CancelPresentation
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Feedback
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.Quiz
import androidx.compose.material.icons.rounded.Summarize
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Text as M3Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.components.AgentConversationMessages
import io.github.mangi.eta.ui.components.ChatImagePreviewHost
import io.github.mangi.eta.ui.components.ChatInputPopupMargin
import io.github.mangi.eta.ui.components.ComposerMorphDpSpec
import io.github.mangi.eta.ui.components.ComposerVoiceBarWidth
import io.github.mangi.eta.ui.components.ComposerVoiceEntry
import io.github.mangi.eta.ui.components.composerVoiceBarVisibleWidth
import io.github.mangi.eta.ui.components.Material3ComposerBody
import io.github.mangi.eta.ui.components.PendingFileReferenceStrip
import io.github.mangi.eta.ui.components.PendingImageStrip
import io.github.mangi.eta.ui.components.collectPreviewableChatImages
import io.github.mangi.eta.ui.components.horizontalScrollEdgeFade
import io.github.mangi.eta.ui.components.rememberDataUrlBitmap
import io.github.mangi.eta.ui.components.rememberImeVisible
import io.github.mangi.eta.ui.components.settleListToBottomAfterSubmit
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.ConversationMentionInputUi
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import io.github.mangi.eta.ui.adaptive.EtaMotion
import io.github.mangi.eta.ui.adaptive.EtaTooltip

internal enum class EtaVoicePhase {
    READY,
    PROCESSING,
    ERROR,
}

internal data class EtaVoiceUiState(
    val messages: List<AgentChatMessageUi> = emptyList(),
    val phase: EtaVoicePhase = EtaVoicePhase.READY,
    val status: EtaVoiceStatus = EtaVoiceStatus.InputRequest,
    val screenContext: EtaScreenContextUiState = EtaScreenContextUiState(),
    /**
     * 最近一次纯本地取码卡可反馈时非空（值为卡片 id）。
     *
     * 不用布尔值：发送、重新识别、关窗都只需把 cardId 置空，反馈素材与入口天然一起失效，
     * 不会出现「入口还在、素材已清」的半状态。
     */
    val pickupFeedbackCardId: String? = null,
)

internal sealed interface EtaVoiceStatus {
    data object InputRequest : EtaVoiceStatus
    data object WaitingForAnswer : EtaVoiceStatus
    data object Reasoning : EtaVoiceStatus
    data object Completed : EtaVoiceStatus
    data class RunningTool(val name: String) : EtaVoiceStatus
    data class Failed(val detail: String?) : EtaVoiceStatus
    data object Stopped : EtaVoiceStatus
}

internal enum class EtaScreenContextPhase {
    CAPTURING,
    AVAILABLE,
    UNAVAILABLE,
    CONSUMED,
}

internal data class EtaScreenContextUiState(
    val phase: EtaScreenContextPhase = EtaScreenContextPhase.CONSUMED,
    val previewDataUrl: String? = null,
    val selected: Boolean = false,
    /**
     * 快捷预设的当前顺序（排序后）。空 = 用 [ScreenContextPreset.entries] 的固定顺序。
     *
     * 只在「一次唤起只定一次」的时机写入，见 [EtaAssistantOverlayService] 的入口采集收尾：
     * chips 首次亮相就是最终顺序，不在用户眼前二次跳位。
     */
    val presetOrder: List<ScreenContextPreset> = emptyList(),
    /**
     * 排序归位闸门：true = 排序已经落定（或已降级），chips 可以出现。
     *
     * 唤醒后「正在准备当前屏幕」这段时间里排序还在跑，此时先不出 chips，
     * 避免先按旧顺序亮一帧再跳位。识别超时也会置 true（降级为频次排序）。
     */
    val presetRankingSettled: Boolean = false,
)

internal object EtaScreenContextStateReducer {
    fun select(
        state: EtaScreenContextUiState,
        enabled: Boolean,
        hasAttachment: Boolean,
    ): EtaScreenContextUiState =
        if (enabled && hasAttachment && state.phase == EtaScreenContextPhase.AVAILABLE) {
            state.copy(selected = true)
        } else {
            state
        }

    fun remove(
        state: EtaScreenContextUiState,
        enabled: Boolean,
    ): EtaScreenContextUiState =
        if (enabled && state.selected) state.copy(selected = false) else state

    fun consume(): EtaScreenContextUiState = EtaScreenContextUiState(
        phase = EtaScreenContextPhase.CONSUMED,
    )
}

/**
 * 当前屏幕的快捷预设。
 *
 * 一次点击就等价于「带上屏幕截图 + 发送这句话」，省掉先点「添加当前屏幕」再打字的两步；
 * 自定义问题仍然可以走原来的屏幕 chip。点击时若屏幕已采好但未选中，入口服务会自动选中。
 */
internal enum class ScreenContextPreset(
    @StringRes val labelRes: Int,
    @StringRes val promptRes: Int,
    /** Runtime 侧预设 id：让目录构建按快捷功能直下工具，不靠解析 prompt 文案判断。 */
    val toolPreset: String,
    val icon: ImageVector,
) {
    TRANSLATE(
        labelRes = R.string.voice_screen_preset_translate,
        promptRes = R.string.voice_screen_preset_translate_prompt,
        toolPreset = AgentVoiceToolPresets.SCREEN_TRANSLATE,
        icon = Icons.Rounded.Translate,
    ),
    ADD_CALENDAR(
        labelRes = R.string.voice_screen_preset_calendar,
        promptRes = R.string.voice_screen_preset_calendar_prompt,
        toolPreset = AgentVoiceToolPresets.SCREEN_CALENDAR,
        icon = Icons.Rounded.CalendarMonth,
    ),
    ORGANIZE(
        labelRes = R.string.voice_screen_preset_organize,
        promptRes = R.string.voice_screen_preset_organize_prompt,
        toolPreset = AgentVoiceToolPresets.SCREEN_ORGANIZE,
        icon = Icons.Rounded.Summarize,
    ),
    PICKUP_CODE(
        labelRes = R.string.voice_screen_preset_pickup,
        promptRes = R.string.voice_screen_preset_pickup_prompt,
        toolPreset = AgentVoiceToolPresets.SCREEN_PICKUP_CODE,
        icon = Icons.AutoMirrored.Rounded.ReceiptLong,
    ),
    /**
     * 解答屏幕上的题目：与「翻译 / 整理」同为纯对话预设，零工具，截图直接随消息附图。
     *
     * 图标取证：`Icons.Rounded.Quiz` 来自本仓 `material-icons-extended:1.7.8`
     * （`gradle/libs.versions.toml` 的 `materialIcons`），已在该 AAR 的 `jars/classes.jar`
     * 中确认存在 `androidx/compose/material/icons/rounded/QuizKt.class`。
     */
    SOLVE(
        labelRes = R.string.voice_screen_preset_solve,
        promptRes = R.string.voice_screen_preset_solve_prompt,
        toolPreset = AgentVoiceToolPresets.SCREEN_SOLVE,
        icon = Icons.Rounded.Quiz,
    ),
}

/**
 * 内容面板的高度档位：半屏 / 全屏两档。
 *
 * 只允许在这两档之间切换，不提供任意中间高度：拖拽跟手，松手按位置与惯性吸附到
 * 最近一档；档位切换动画统一走官方 M3E 空间弹簧（见 [AssistantPanel]）。
 */
internal enum class AssistantSheetMode {
    HALF,
    FULL,
}

/**
 * 半屏档高度占可用高度的比例；全屏档即可用高度的 100%。
 * 可用高度 = 整窗高度 − 顶部余量 − 状态栏 − 导航栏（见 [EtaVoicePanel]）。
 */
private const val AssistantHalfSheetFraction = 0.5f

/** 官方底部面板顶部圆角（M3 `BottomSheetDefaults` 同款 28dp）。 */
private val AssistantSheetTopCorner = 28.dp

/** 屏幕上下文 chip 行两端淡出带的宽度，与抽屉胶囊行同档（24dp）。 */
private val ScreenContextChipEdgeFadeWidth = 24.dp

/**
 * 入口弹出时面板在自身高度之外额外藏到屏幕下缘之外的余量。
 *
 * 起始位移按面板实测高度 + 本值计算（见下方 graphicsLayer），保证第一帧（进度 0）
 * 连顶边圆角与 1px 取整误差都完全在屏幕外，不会一上来就闪现半截面板。
 */
private val AssistantEntryOffscreenMargin = 16.dp

/**
 * 退场时在整窗高度之上额外多推出去的余量：保证动画结束时连边角都不残留，
 * 而不是滑到一半等窗口被移除时「闪现消失」。
 */
private val AssistantExitOvershoot = 48.dp

/**
 * 退场动画时长：与 [EtaAssistantOverlayService] 里移除浮窗前等待的时长对应，
 * 反向平移回去、用普通非线性曲线（不用弹簧）。
 */
private const val AssistantExitDurationMillis = 220

/** 半屏档继续下拉超过该距离即关闭浮层（下拉关闭阈值）。 */
private val AssistantDismissThreshold = 92.dp

/** 甩动速度阈值：快速下滑关闭、快速上滑展开，超过即按惯性翻档。 */
private val AssistantFlingVelocity = 900.dp

/**
 * 空态（仅浮动输入胶囊）时输入区下方渐变压暗的**最小**高度。实际高度跟随输入区
 * 实测高度（见 [AssistantInputBackdropExtraHeight]）：输入区早已不是单行，而是
 * 「屏幕上下文 chip + M3E 浮动工具栏（+ 附件预览条 / 语音聆听条）」。
 */
private val AssistantInputBackdropHeight = 104.dp

/** 渐变压暗在输入区实测高度之上再多出一小截，让顶端透明段落在输入框上方可见。 */
private val AssistantInputBackdropExtraHeight = 16.dp

// ── 屏幕上下文预览卡的几何 ──
//
// 同心圆角：外层卡片圆角 = 内层图片圆角 + 两层间距（EtaDimens 的圆角同心规则）。
// 四个几何值互相派生，避免「改了卡片高却忘了改图」或两个 4dp 各自漂移。

/** 预览卡总高。 */
private val ScreenContextPreviewCardHeight = 60.dp

/** 卡片内边距，同时是内外圆角的差值。 */
private val ScreenContextPreviewInset = 4.dp

/** 卡片容器圆角（15dp）：非分段列表 / 按钮组那两档，属聊天域卡片自有值，就近命名。 */
private val ScreenContextPreviewCardCorner = 15.dp

/** 内层图片边长：横纵都内缩一个内边距，四段弧线才与卡片同圆心。 */
private val ScreenContextPreviewImageSize =
    ScreenContextPreviewCardHeight - ScreenContextPreviewInset * 2

/** 内层图片圆角 = 卡片圆角 − 内边距，弧心与卡片圆角圆心重合。 */
private val ScreenContextPreviewImageCorner =
    ScreenContextPreviewCardCorner - ScreenContextPreviewInset

/**
 * 取码反馈 chip 专属间距收敛量。
 *
 * 当前浮窗把这枚 suggestion chip 放在 composer 首行，卡片底 → chip 顶的间距由
 * `ConversationComposerGap(14) + 消息列表 bottomInset(8) + 输入区 top padding(8)`
 * 合成 30dp；项目内「建议芯片 → 上方正文」是 `TurnInnerEdge(2) + RowBaseHalf(8) = 10dp`。
 * 差出的 20dp 只从这枚 chip 自身占位里吃掉：chip 上提 20dp、同时把占位高度减少 20dp，
 * 后续输入区位置不变。全局 14dp 裁剪线、bottomInset 与 composer padding 都不动。
 */
private val PickupFeedbackGapCollapse = 20.dp

/**
 * 上提内容并等量缩短自身占位：后续兄弟节点仍紧贴内容底边，视觉上只吞掉顶部空隙。
 * 量到 0 时自动让位（动画收起阶段 placeable 高度不足 20dp 时按实际高度收敛）。
 */
private fun Modifier.collapseTopGap(amount: Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val collapse = amount.roundToPx().coerceAtMost(placeable.height)
    layout(placeable.width, placeable.height - collapse) {
        placeable.placeRelative(0, -collapse)
    }
}

/**
 * 面板主体（手势条 + 消息区）的可见高度。
 *
 * 两路输入都在测量期读取，不进入组合作用域：
 * - [targetHeightPx]：拖拽跟手与吸附动画的 [Animatable] 当前值，逐帧推进只重测；
 * - [imeInsets] / [navigationBarInsets]：键盘动画逐帧变化，只在测量期取重叠量封顶，
 *   避免每帧重组整棵面板树（与胶囊宽度/文本 morph 同一修法：布局期读值）。
 */
private fun Modifier.visibleSheetHeight(
    imeInsets: WindowInsets,
    navigationBarInsets: WindowInsets,
    maxContentHeightPx: Float,
    targetHeightPx: () -> Float,
): Modifier = layout { measurable, constraints ->
    val targetPx = targetHeightPx()
    // 空态（目标高 0）不解 IME inset：键盘动画逐帧改 inset 时此节点不订阅该状态，
    // 不会每帧被无效化重测（唤入场正是空态 + 键盘弹出的同一时间窗）。
    val heightPx = if (targetPx <= 0f) {
        constraints.constrainHeight(0)
    } else {
        val imeOverlapPx = (imeInsets.getBottom(this) - navigationBarInsets.getBottom(this))
            .coerceAtLeast(0)
        constraints.constrainHeight(
            targetPx
                .coerceAtMost((maxContentHeightPx - imeOverlapPx).coerceAtLeast(0f))
                .roundToInt(),
        )
    }
    val placeable = measurable.measure(
        constraints.copy(minHeight = heightPx, maxHeight = heightPx),
    )
    layout(placeable.width, placeable.height) {
        placeable.placeRelative(0, 0)
    }
}

/**
 * 输入区底沿给 IME / 导航栏让出的空间：测量期读 [imeInsets] / [navigationBarInsets] 像素值，
 * 但用**未变化的约束**测量子内容；只有「子内容 + 底部占位」超出可用高度（多行草稿 /
 * 附件条撑高到顶到键盘上沿）才退回压缩约束重测一次。
 *
 * 官方 `windowInsetsPadding` 每帧把缩小后的约束下传给整棵子内容：键盘动画逐帧改
 * inset 时输入区子树（屏幕上下文 chip 行 + M3 输入框 + 按钮）连带文字排版每帧重测。
 * 这里约束在键盘动画期间保持不变，子内容可直接命中 Compose 的测量缓存，逐帧只重测
 * 本修饰符与父 Column 的位置 / 高度。不消费 inset（子树没有其他人读已消费值）。
 */
private fun Modifier.bottomInsetSpace(
    imeInsets: WindowInsets,
    navigationBarInsets: WindowInsets,
): Modifier = layout { measurable, constraints ->
    val bottomPx = imeInsets.getBottom(this)
        .coerceAtLeast(navigationBarInsets.getBottom(this))
    val placeable = measurable.measure(constraints)
    val totalHeight = placeable.height + bottomPx
    if (totalHeight <= constraints.maxHeight) {
        layout(placeable.width, totalHeight) {
            placeable.placeRelative(0, 0)
        }
    } else {
        val clamped = measurable.measure(
            constraints.copy(
                minHeight = 0,
                maxHeight = (constraints.maxHeight - bottomPx).coerceAtLeast(0),
            ),
        )
        layout(clamped.width, clamped.height + bottomPx) {
            clamped.placeRelative(0, 0)
        }
    }
}

@Composable
internal fun EtaVoicePanel(
    state: EtaVoiceUiState,
    textFieldState: TextFieldState,
    composer: EtaAssistantComposerState,
    voiceState: VoiceModeState,
    inputFocusRequestKey: Int,
    exitRequested: Boolean,
    composerConversationId: String?,
    onStartVoiceMode: (VoiceEntryMode) -> Unit,
    onStopVoiceMode: () -> Unit,
    dictationStartRequest: Int,
    dictationStopRequest: Int = 0,
    /** 系统选择器让位中：整窗内容隐身+触摸穿透（服务侧窗口 flags），选择器 Activity 在浮窗之下交互。 */
    pickerYield: Boolean,
    /** 附件/权限跳板发起信号：服务据此让位（隐身+穿透），跳板结束信号负责恢复。 */
    onSystemPickerLaunch: () -> Unit,
    onScreenContextSelect: () -> Unit,
    onScreenContextRemove: () -> Unit,
    onScreenContextPreset: (ScreenContextPreset) -> Unit,
    /** 屏幕取码结果卡的「识别有误」入口：服务侧负责预填提示词与截图。 */
    onPickupFeedback: () -> Unit,
    onSubmit: (String) -> Unit,
    onStop: () -> Unit,
    onClose: () -> Unit,
    onQuestionDraftChanged: (String, String, io.github.mangi.eta.agent.question.AgentQuestionAnswer) -> Unit,
    onSubmitQuestionAnswer: (String, String) -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val view = LocalView.current
    val density = LocalDensity.current
    val focusRequester = remember { FocusRequester() }
    val panelEntry = remember { Animatable(0f) }
    val exitProgress = remember { Animatable(0f) }
    // 整窗高度（px）：退场要按它把内容完全推出屏幕，动画结束时任何内容都不再可见。
    var windowHeightPx by remember { mutableIntStateOf(0) }

    // 弹出：内容面板从屏幕底部完全屏外上浮到位（纯平移入场），全程不掺透明度变化。
    // 曲线用 EtaMotion 的反指数缓动：速度与减速度同步按指数衰减（起步快、后半程
    // 越走越缓），没有官方 spatial 弹簧的过冲回弹与长尾。
    // 时长 / 曲线统一取 EtaMotion 单一出处。
    val panelEntrySpec = tween<Float>(
        durationMillis = EtaMotion.AssistantPanelEnterDurationMillis,
        easing = EtaMotion.AssistantPanelEnterEasing,
    )
    LaunchedEffect(Unit) {
        panelEntry.animateTo(
            targetValue = 1f,
            animationSpec = panelEntrySpec,
        )
    }

    // 退场：点空白处 / 返回键 / 交接时，面板**整体向下平移出屏**（压暗层同步淡出）。
    // 与入场相反，这里用普通非线性曲线而不用弹簧；位移量按整窗高度 + 余量计算，
    // 保证动画结束时所有内容都已经滑出屏幕，而不是走一半等窗口被移除时「闪现消失」。
    // 全程只有位移、不做淡出。
    LaunchedEffect(exitRequested) {
        if (!exitRequested) return@LaunchedEffect
        exitProgress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = AssistantExitDurationMillis,
                easing = FastOutSlowInEasing,
            ),
        )
    }

    // 选择器让位的隐身/恢复：动画与关闭退场完全同款——面板整体下滑出屏（同曲线
    // 同时长，压暗层同步淡出），跳板结束信号触发后按同一动画反向滑回。让位期间
    // 窗口 FLAG_NOT_TOUCHABLE、组合保持存活（launcher 注册不丢），选择器 Activity
    // 在浮窗之下正常交互；恢复中途被打断（再唤醒）由 showEntry 的兜底复位接管。
    val pickerYieldProgress = remember { Animatable(0f) }
    LaunchedEffect(pickerYield) {
        pickerYieldProgress.animateTo(
            targetValue = if (pickerYield) 1f else 0f,
            animationSpec = tween(
                durationMillis = AssistantExitDurationMillis,
                easing = FastOutSlowInEasing,
            ),
        )
    }

    LaunchedEffect(inputFocusRequestKey) {
        if (inputFocusRequestKey < 0 || state.phase == EtaVoicePhase.PROCESSING) return@LaunchedEffect
        // 入口浮窗刚 addView 时还没有窗口焦点，此时 requestFocus / keyboard.show 会被系统
        // 忽略；等焦点真正到窗口后再让输入框聚焦并唤键盘，否则只会在键盘入射动画播放到
        // 一半时被系统收回，看起来就是「键盘闪现一下又浮起」。
        awaitWindowFocus(view)
        repeat(2) {
            withFrameNanos { }
            runCatching { focusRequester.requestFocus() }
            keyboard?.show()
            ViewCompat.getWindowInsetsController(view)?.show(WindowInsetsCompat.Type.ime())
            delay(48)
        }
    }

    // Bottom Sheet 压暗层：官方 M3 scrim 角色 @ 32%（模态底部面板标准规格），与主程序
    // 同一取色链。只在有消息（面板可见）时压暗用户界面；空态仅一枚浮动输入胶囊，不遮挡。
    // 退场时随面板退场一起淡出，避免窗口被移除时压暗「闪现消失」。
    val scrimColor = MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f)
    val scrimAlpha by animateFloatAsState(
        targetValue = if (exitRequested || pickerYield || state.messages.isEmpty()) 0f else 1f,
        // 压暗层只变透明度，走 M3E Effects 弹簧（临界阻尼、无过冲），
        // 不掺 Spatial 的过冲，避免压暗层在淡入末尾「闪一下」。
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "assistant_scrim",
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { windowHeightPx = it.height },
    ) {
        // 压暗 + 点击空白处关闭：绘制在内容面板之下，只透出面板上下的用户界面区域。
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind { drawRect(color = scrimColor, alpha = scrimAlpha) }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClose,
                ),
        )

        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
        ) {
            val navigationBottom = WindowInsets.navigationBars.getBottom(density)
            val statusTop = WindowInsets.statusBars.getTop(density)
            val maxContentHeightPx = with(density) {
                (maxHeight - 88.dp).toPx() - statusTop - navigationBottom
            }.coerceAtLeast(with(density) { 220.dp.toPx() })
            // 入场 / 退场只做位移，不做透明度渐变：移动过程中输入框始终是不透明的，
            // 不会在位移途中把下层用户界面透出来。
            // 位移层挂在面板 Surface 本体（而不是整屏 Box）：图层按面板实测尺寸分配，
            // 空态唤起时只有底部输入区那一块参与逐帧变换，不再让整窗全屏图层每帧更新。
            val panelMotionModifier = Modifier.graphicsLayer {
                translationY = when {
                    exitRequested ->
                        // 退场：一次性把内容推过窗口下缘（再加一段余量），完全离开屏幕。
                        exitProgress.value * (windowHeightPx + AssistantExitOvershoot.toPx())
                    // 选择器让位隐身 / 恢复：与关闭退场同一动画（整体下滑出屏，
                    // 恢复按同一曲线滑回）。进度未归零前持续走本分支，保证从
                    // 让位态到常驻态的位移连续（否则恢复瞬间会跳回原位）。
                    pickerYield || pickerYieldProgress.value > 0f ->
                        pickerYieldProgress.value * (windowHeightPx + AssistantExitOvershoot.toPx())
                    else ->
                        // 入场：按面板自身实测高度（+ 屏外余量）从底部完全屏外上浮到位；
                        // size 取当前图层实测尺寸，首帧即已是整块面板高度，不会闪现半截。
                        (1f - panelEntry.value) *
                            (size.height + AssistantEntryOffscreenMargin.toPx())
                }
            }
            // 图片预览宿主：与应用内（AgentChatBody）同款。消息里的图片与输入区待发缩略图
            // 都依赖 LocalOpenChatImagePreview，没有宿主时点击没有任何反应。
            // 预览统一由独立窗口的 Dialog 承载，面板被 maxContentHeightPx 限高也能整屏显示。
            ChatImagePreviewHost(
                gallery = collectPreviewableChatImages(state.messages, composer.pendingImages),
                onAttachImageToConversation = composer::attachImage,
                onAttachVideoToConversation = composer::attachVideo,
            ) {
                AssistantPanel(
                    state = state,
                    textFieldState = textFieldState,
                    composer = composer,
                    voiceState = voiceState,
                    dictationStartRequest = dictationStartRequest,
                    dictationStopRequest = dictationStopRequest,
                    onSystemPickerLaunch = onSystemPickerLaunch,
                    focusRequester = focusRequester,
                    maxContentHeightPx = maxContentHeightPx,
                    panelMotionModifier = panelMotionModifier,
                    composerConversationId = composerConversationId,
                    onStartVoiceMode = onStartVoiceMode,
                    onStopVoiceMode = onStopVoiceMode,
                    onScreenContextSelect = onScreenContextSelect,
                    onScreenContextRemove = onScreenContextRemove,
                    onScreenContextPreset = onScreenContextPreset,
                    onPickupFeedback = onPickupFeedback,
                    onSubmit = {
                        keyboard?.hide()
                        onSubmit(it)
                    },
                    onStop = onStop,
                    onClose = onClose,
                    onQuestionDraftChanged = onQuestionDraftChanged,
                    onSubmitQuestionAnswer = onSubmitQuestionAnswer,
                )
            }
        }
    }
}

/**
 * 等宿主 View 拿到窗口焦点。入口浮窗从 `addView` 到可接收输入之间有一小段空白期，
 * 这期间对输入框的任何聚焦 / 弹键盘请求都会被系统丢弃；超时兜底，避免窗口始终不
 * 聚焦时把整次键盘请求挂住。
 */
private suspend fun awaitWindowFocus(
    view: View,
    timeoutMillis: Long = 600L,
) {
    if (view.hasWindowFocus()) return
    suspendCancellableCoroutine { continuation ->
        val observer = view.viewTreeObserver
        val listener = object : ViewTreeObserver.OnWindowFocusChangeListener {
            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                if (!hasWindowFocus || !continuation.isActive) return
                if (observer.isAlive) observer.removeOnWindowFocusChangeListener(this)
                continuation.resume(Unit)
            }
        }
        observer.addOnWindowFocusChangeListener(listener)
        view.postDelayed({
            if (continuation.isActive) {
                if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
                continuation.resume(Unit)
            }
        }, timeoutMillis)
        continuation.invokeOnCancellation {
            if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
        }
    }
}

@Composable
private fun BoxScope.AssistantPanel(
    state: EtaVoiceUiState,
    textFieldState: TextFieldState,
    composer: EtaAssistantComposerState,
    voiceState: VoiceModeState,
    dictationStartRequest: Int,
    dictationStopRequest: Int = 0,
    onSystemPickerLaunch: () -> Unit,
    focusRequester: FocusRequester,
    maxContentHeightPx: Float,
    /** 面板入场 / 退场 / 让位位移层；见 [EtaVoicePanel] 的 graphicsLayer 注释。 */
    panelMotionModifier: Modifier,
    composerConversationId: String?,
    onStartVoiceMode: (VoiceEntryMode) -> Unit,
    onStopVoiceMode: () -> Unit,
    onScreenContextSelect: () -> Unit,
    onScreenContextRemove: () -> Unit,
    onScreenContextPreset: (ScreenContextPreset) -> Unit,
    onPickupFeedback: () -> Unit,
    onSubmit: (String) -> Unit,
    onStop: () -> Unit,
    onClose: () -> Unit,
    onQuestionDraftChanged: (String, String, io.github.mangi.eta.agent.question.AgentQuestionAnswer) -> Unit,
    onSubmitQuestionAnswer: (String, String) -> Unit,
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    // 两档高度：半屏 / 全屏。拖拽跟手，松手按位置与惯性吸附到最近一档，
    // 不存在任意中间高度；档位切换统一走官方 M3E 空间弹簧。
    val halfSheetHeightPx = maxContentHeightPx * AssistantHalfSheetFraction
    var sheetMode by remember { mutableStateOf(AssistantSheetMode.HALF) }
    var draggedHeightPx by remember { mutableStateOf<Float?>(null) }
    var dismissPullPx by remember { mutableFloatStateOf(0f) }
    var keepBottomAnchored by remember { mutableStateOf(true) }
    val dismissThresholdPx = with(density) { AssistantDismissThreshold.toPx() }
    val flingVelocityPx = with(density) { AssistantFlingVelocity.toPx() }
    val hasMessages = state.messages.isNotEmpty()
    val targetHeightPx = if (hasMessages) {
        when (sheetMode) {
            AssistantSheetMode.HALF -> halfSheetHeightPx
            AssistantSheetMode.FULL -> maxContentHeightPx
        }
    } else {
        0f
    }
    // 只在这里取 WindowInsets 实例（组合期 @Composable getter），具体像素值延迟到
    // layout / 绘制阶段读取：键盘弹出动画期间 inset 逐帧变化，组合期读会让整棵面板树
    // 每帧重组，正好撞在入场动画上（掉帧源）。见下方 .visibleSheetHeight。
    val imeInsets = WindowInsets.ime
    val navigationBarInsets = WindowInsets.navigationBars
    // 高度唯一来源：[Animatable]。拖拽时 snapTo 直接写当前值（跟手），松手时
    // animateTo 从**当前手指位置**续接到目标档 —— 不会先跳回旧档位再播放。
    // 弹簧规格须在组合期读取（MaterialTheme.motionScheme 是 @Composable getter）。
    val sheetHeight = remember { Animatable(0f) }
    val sheetHeightSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    // 面板底与消息显现都只联动透明度：按 M3E 分类取 Effects 弹簧（临界阻尼、无过冲），
    // 入场用 default、收起用 fast，避免在大块面板上出现 alpha 过冲。
    val sheetEffectsSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val sheetBackgroundAlpha = animateFloatAsState(
        targetValue = if (hasMessages) 1f else 0f,
        animationSpec = sheetEffectsSpec,
        label = "assistant_sheet_background",
    )
    val messageRevealProgress = animateFloatAsState(
        targetValue = if (hasMessages) 1f else 0f,
        animationSpec = if (hasMessages) {
            sheetEffectsSpec
        } else {
            MaterialTheme.motionScheme.fastEffectsSpec()
        },
        label = "assistant_message_reveal",
    )
    /**
     * 吸附到目标高度：从 [sheetHeight] 的当前值（即手指松手位置）开始续接播放，
     * 并把松手瞬间的甩动速度作为初速度，运动状态与手指连贯、无跳跃。
     */
    fun settleSheet(target: Float, velocityY: Float = 0f) {
        scope.launch {
            sheetHeight.animateTo(
                targetValue = target,
                animationSpec = sheetHeightSpec,
                initialVelocity = -velocityY,
            )
        }
    }

    // 这里刻意不按 state.messages.size 重锚定：服务注入的助手消息会在输出途中不断把
    // 用户上翻阅读的位置一帧拽回底部。重锚只挂在用户自己的提交入口（见 onSubmit）。
    // 首条消息出现（面板从无到有）：从 0 长起到当前档位。
    LaunchedEffect(hasMessages) {
        if (hasMessages && draggedHeightPx == null) {
            settleSheet(targetHeightPx)
        }
    }

    /**
     * 拖拽跟手：按当前基准高度与手指位移请求新高度（上拉变大、下拉变小），
     * 同时刷新「半屏档继续下拉（关闭）」的越界量。
     * 高度直接写 [sheetHeight] 当前值（不播放动画），松手后由 [settleSheet] 从此处续接。
     */
    fun dragBy(deltaY: Float): Float {
        if (state.messages.isEmpty()) return 0f
        val base = draggedHeightPx ?: sheetHeight.value
        val requested = base - deltaY
        val clamped = requested.coerceIn(0f, maxContentHeightPx)
        draggedHeightPx = clamped
        dismissPullPx = (halfSheetHeightPx - requested).coerceAtLeast(0f)
        scope.launch { sheetHeight.snapTo(clamped) }
        return deltaY
    }

    /**
     * 松手：先判「继续下拉关闭」，其余按位置与惯性在两档之间吸附。
     * 吸附一律从松手位置续接（见 [settleSheet]），不再有「跳回原位再播放」。
     * 速度判据只对面板自身拖拽生效，避免消息列表的甩动被误判成翻档 / 关闭。
     */
    fun finishDrag(velocityY: Float = 0f) {
        if (state.messages.isEmpty()) return
        val wasDragging = draggedHeightPx != null
        val current = draggedHeightPx ?: sheetHeight.value
        draggedHeightPx = null
        val dismissPull = dismissPullPx
        dismissPullPx = 0f
        val flingUp = wasDragging && velocityY <= -flingVelocityPx
        val flingDown = wasDragging && velocityY >= flingVelocityPx
        val pastMidpoint = current >= (halfSheetHeightPx + maxContentHeightPx) / 2f
        when {
            // 半屏档继续下拉：关闭浮层（或快速下甩）。
            dismissPull >= dismissThresholdPx ||
                (flingDown && current < halfSheetHeightPx) ->
                onClose()
            pastMidpoint || flingUp -> {
                sheetMode = AssistantSheetMode.FULL
                settleSheet(maxContentHeightPx, velocityY)
            }
            else -> {
                sheetMode = AssistantSheetMode.HALF
                settleSheet(halfSheetHeightPx, velocityY)
            }
        }
    }

    val dragByState = rememberUpdatedState<(Float) -> Float>(::dragBy)
    val finishDragState = rememberUpdatedState<(Float) -> Unit>(::finishDrag)
    val nestedScrollConnection = remember(
        halfSheetHeightPx,
        maxContentHeightPx,
        listState,
    ) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val current = draggedHeightPx ?: sheetHeight.value
                // 未到全屏时上滑先长高、到顶后下滑先收缩（半屏档继续下滑即下拉关闭），
                // 两档之外不消费，交还列表自身滚动。
                val shouldResize = (available.y < 0f && current < maxContentHeightPx) ||
                    (available.y > 0f && current > halfSheetHeightPx && !listState.canScrollBackward)
                return if (shouldResize) {
                    Offset(0f, dragByState.value(available.y))
                } else {
                    Offset.Zero
                }
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (available.y == 0f) return Offset.Zero
                val current = draggedHeightPx ?: sheetHeight.value
                val atUpperEdge = available.y < 0f && current >= maxContentHeightPx * 0.98f
                val atLowerEdge = available.y > 0f && current <= halfSheetHeightPx
                return if (atUpperEdge || atLowerEdge) {
                    Offset(0f, dragByState.value(available.y))
                } else {
                    Offset.Zero
                }
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                finishDragState.value(available.y)
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                finishDragState.value(available.y)
                return Velocity.Zero
            }
        }
    }

    val messageRevealOffsetPx = with(density) { 12.dp.toPx() }
    // 官方底部面板形状：顶部 28dp 圆角（M3 BottomSheetDefaults 同款）。
    val sheetShape = RoundedCornerShape(
        topStart = AssistantSheetTopCorner,
        topEnd = AssistantSheetTopCorner,
    )
    // 面板底色：官方 surfaceContainer 角色（与主程序聊天背景同一取色、同一条动态取色链），
    // 全不透明。有消息时整块面板自消息区到屏幕底沿同色衔接，不叠任何渐变。
    val sheetSurface = MaterialTheme.colorScheme.surfaceContainer
    // 空态渐变：与模态压暗同色（官方 scrim 角色 @ 32%），Brush 只建一次、按帧复用。
    val inputBackdropColor = MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f)
    val inputBackdropBrush = remember(inputBackdropColor) {
        Brush.verticalGradient(colors = listOf(Color.Transparent, inputBackdropColor))
    }
    Surface(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .then(panelMotionModifier),
        shape = sheetShape,
        color = Color.Transparent,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .drawBehind {
                    // 空态（仅浮动输入胶囊）：输入区下方渐变压暗，把胶囊「压」在用户界面上；
                    // 有消息时被上方不透明面板底色完全盖住，并随底色淡入同步淡出，
                    // 不会重现「输入框下面一块灰」的断裂带。
                    val backdropFade = 1f - sheetBackgroundAlpha.value
                    if (backdropFade > 0f) {
                        // 空态本 Column 高度即输入区总高；直接取绘制期 size，不再经
                        // onSizeChanged 写 state（IME 动画逐帧改高度会逐帧触发状态写入
                        // 与重绘失效）。有消息时渐变随 sheetBackgroundAlpha 淡出。
                        val scrimHeightPx = maxOf(
                            AssistantInputBackdropHeight.toPx(),
                            size.height + AssistantInputBackdropExtraHeight.toPx(),
                        )
                        drawRect(
                            brush = inputBackdropBrush,
                            topLeft = Offset(x = 0f, y = size.height - scrimHeightPx),
                            size = Size(size.width, scrimHeightPx),
                            alpha = backdropFade,
                        )
                    }
                    // 有消息（Bottom Sheet 可见）：整块面板只用 surfaceContainer 实色，
                    // 自消息区到屏幕底沿同色衔接。
                    drawRect(color = sheetSurface, alpha = sheetBackgroundAlpha.value)
                },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    // 目标高度与 IME 封顶都在测量期读取：拖拽吸附 / 键盘动画逐帧变化
                    // 只触发重测，不重组面板树。
                    .visibleSheetHeight(
                        imeInsets = imeInsets,
                        navigationBarInsets = navigationBarInsets,
                        maxContentHeightPx = maxContentHeightPx,
                        targetHeightPx = { draggedHeightPx ?: sheetHeight.value },
                    )
                    .nestedScroll(nestedScrollConnection),
            ) {
                // 手势条只在有消息（面板可见）时出现；空态只有一枚浮动输入胶囊。
                if (hasMessages) {
                    DragHandle(
                        modifier = Modifier.pointerInput(halfSheetHeightPx, maxContentHeightPx) {
                            detectVerticalDragGestures(
                                onDragStart = { draggedHeightPx = sheetHeight.value },
                                onVerticalDrag = { change, dragAmount ->
                                    change.consume()
                                    dragBy(dragAmount)
                                },
                                onDragEnd = { finishDrag() },
                                onDragCancel = { finishDrag() },
                            )
                        },
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .graphicsLayer {
                            alpha = messageRevealProgress.value
                            translationY = (1f - messageRevealProgress.value) * messageRevealOffsetPx
                        },
                ) {
                    if (hasMessages) {
                        AgentConversationMessages(
                            visibleMessages = state.messages,
                            scrollState = listState,
                            isStreaming = state.phase == EtaVoicePhase.PROCESSING,
                            bottomInset = 8.dp,
                            keepBottomAnchored = keepBottomAnchored,
                            onBottomAnchorChanged = { keepBottomAnchored = it },
                            onQuestionDraftChanged = onQuestionDraftChanged,
                            onSubmitQuestionAnswer = onSubmitQuestionAnswer,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
            AssistantComposer(
                state = state,
                textFieldState = textFieldState,
                composer = composer,
                voiceState = voiceState,
                dictationStartRequest = dictationStartRequest,
                // 停听写令牌必须接进 composer：AssistantComposer 参数默认 0，漏传则
                // AgentChatComposerM3 的 LaunchedEffect(dictationStopRequest) 永不触发，
                // 预设 chip（含「记取码」）提交后听写条继续占麦（b2209f559 漏接的一跳）。
                dictationStopRequest = dictationStopRequest,
                onSystemPickerLaunch = onSystemPickerLaunch,
                focusRequester = focusRequester,
                composerConversationId = composerConversationId,
                onStartVoiceMode = onStartVoiceMode,
                onStopVoiceMode = onStopVoiceMode,
                onScreenContextSelect = onScreenContextSelect,
                onScreenContextRemove = onScreenContextRemove,
                onScreenContextPreset = onScreenContextPreset,
                onPickupFeedback = onPickupFeedback,
                onSubmit = { text ->
                    // 发送即重新锚定底部（对齐主界面 onSubmit 的语义）：用户主动发送要回到
                    // 末尾；服务注入的新消息不再重锚，上翻阅读不会被拽回去。
                    keepBottomAnchored = true
                    onSubmit(text)
                    // 与主界面共用同一段提交回底（掐惯性 → 落一帧 → 重锚 → 平滑赶到底）。
                    // 只置标志回不了底的原因见 settleListToBottomAfterSubmit 的 KDoc。
                    scope.launch {
                        settleListToBottomAfterSubmit(listState) { keepBottomAnchored = true }
                    }
                },
                onStop = onStop,
                modifier = Modifier
                    .fillMaxWidth()
                    // 键盘 / 导航栏底沿取大者：测量期读 inset 像素值，键盘动画逐帧变化时
                    // 只重测本修饰符与父 Column 的位置，输入区子树约束不变可复用测量缓存
                    // （官方 windowInsetsPadding 会每帧把缩小后的约束传给整棵子树，
                    // 连 M3 输入框 / chip 行的测量都跟着每帧重跑）。
                    .bottomInsetSpace(
                        imeInsets = imeInsets,
                        navigationBarInsets = navigationBarInsets,
                    )
                    .padding(
                        start = 16.dp,
                        end = 16.dp,
                        top = 8.dp,
                        bottom = 10.dp,
                    ),
            )
        }
    }
}

@Composable
private fun AssistantComposer(
    state: EtaVoiceUiState,
    textFieldState: TextFieldState,
    composer: EtaAssistantComposerState,
    voiceState: VoiceModeState,
    dictationStartRequest: Int,
    dictationStopRequest: Int = 0,
    onSystemPickerLaunch: () -> Unit,
    focusRequester: FocusRequester,
    composerConversationId: String?,
    onStartVoiceMode: (VoiceEntryMode) -> Unit,
    onStopVoiceMode: () -> Unit,
    onScreenContextSelect: () -> Unit,
    onScreenContextRemove: () -> Unit,
    onScreenContextPreset: (ScreenContextPreset) -> Unit,
    onPickupFeedback: () -> Unit,
    onSubmit: (String) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val processing = state.phase == EtaVoicePhase.PROCESSING
    // 尾部按钮槽只在一个条件下会腾出语音入口：sendMode == "idle" 且无内容。sendMode 由
    // canSend 推导，所以 canSend 必须和应用内一样把「草稿有可发送内容」算进去，
    // 否则空草稿也判定为可发送，发送按钮会一直占住尾部，语音入口永远不出现。
    val hasDraftContent = textFieldState.text.isNotBlank() ||
        composer.pendingImages.isNotEmpty() ||
        composer.pendingFileReferences.isNotEmpty()
    val density = LocalDensity.current
    val view = LocalView.current
    // Not snapshot state: the panel reports its position on every layout, and the IME moves
    // it during the keyboard animation. Observing that here would recompose the panel per
    // keyboard frame; the value is read on demand when the popup is composed instead.
    val inputContainerTopPx = remember { intArrayOf(0) }
    // 「助手与模型」选择弹窗向上展开的最大高度：到状态栏为止，与应用内输入区同一套算法
    // （浮窗没有抽屉，直接用窗口内容顶到状态栏的距离）。
    // 状态栏顶部在组合期读取一次：`WindowInsets.statusBars` 是 @Composable getter，
    // 不能放进延迟到弹窗组合时才执行的 lambda 里。
    // 注意浮窗是 TYPE_APPLICATION_OVERLAY 且不套系统窗内边距，Compose 侧的
    // `WindowInsets.statusBars` 在这里恒为 0——按它算预算等于不给菜单顶部留任何空间，
    // 长菜单会顶到屏幕最上沿、盖住悬浮在更高层的运行胶囊窗口。改读当前窗口度量里
    // 忽略可见性的系统栏顶沿（display 真值，与主应用几何对齐）。
    val statusBarTopPx = remember {
        runCatching {
            val wm = view.context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            wm?.currentWindowMetrics?.windowInsets
                ?.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars())
                ?.top
        }.getOrNull() ?: 0
    }
    val thinkingPopupMaxHeight: () -> Dp = remember(density, statusBarTopPx) {
        {
            with(density) {
                (inputContainerTopPx[0] - statusBarTopPx).coerceAtLeast(0).toDp()
            }.minus(ChatInputPopupMargin * 2)
                .coerceAtLeast(50.dp)
        }
    }

    // 输入区进出场动效统一取与应用内输入区同一套官方 Expressive 弹簧规格。
    // 按 M3E 分类：淡入淡出是透明度，走 Effects（临界阻尼、无过冲）；
    // 附件条的高度展开收缩是尺寸变化，走 Spatial（轻微过冲）。
    val fadeEnterSpec: FiniteAnimationSpec<Float> = MaterialTheme.motionScheme.defaultEffectsSpec()
    val fadeExitSpec: FiniteAnimationSpec<Float> = MaterialTheme.motionScheme.fastEffectsSpec()
    val shrinkTallSpec: FiniteAnimationSpec<IntSize> = MaterialTheme.motionScheme.defaultSpatialSpec()
    // 听写进行中屏幕上下文快捷行不收起：只听写时把整行收窄到语音条的**可见**宽度
    // （听写 284 = 300 外框 − 两端 8dp 内容内边距；✓ 收尾 236 = 252 − 16）。
    // 目标外框宽由 ComposerBody 回传；首帧按唤起令牌播种，避免先闪一帧全宽再收窄。
    var voiceBarWidthCap by remember(dictationStartRequest) {
        mutableStateOf<Dp?>(if (dictationStartRequest > 0) ComposerVoiceBarWidth else null)
    }
    // 快捷预设只在屏幕已采好、且输入区还是空的时候出现：一点即发，不抢用户正在打的草稿。
    // 语音进行中也保留（点预设会先退出语音再发送），与「添加当前屏幕」同排常驻。
    // 排序归位闸门：[EtaScreenContextUiState.presetRankingSettled] 为 false 时先不出 chips，
    // 等排序落定再一次性按最终顺序亮相，避免先按旧顺序亮一帧再跳位。
    val showScreenPresets = state.screenContext.phase == EtaScreenContextPhase.AVAILABLE &&
        state.screenContext.presetRankingSettled &&
        !hasDraftContent
    // 取码结果页的反馈入口：只在最近一次纯本地取码卡可反馈、输入区没草稿、也没在跑的时候出现。
    // 已有草稿时不显示，避免一键覆盖用户正在打的内容。
    val showPickupFeedback = state.pickupFeedbackCardId != null &&
        !hasDraftContent &&
        !processing
    // 与 chip 自己的 expand/shrink 同步收敛，避免入场前几帧整块被抬出可视区。
    val feedbackGapCollapse by animateDpAsState(
        targetValue = if (showPickupFeedback) PickupFeedbackGapCollapse else 0.dp,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "pickup_feedback_gap",
    )
    Column(modifier = modifier) {
        AnimatedVisibility(
            visible = showPickupFeedback,
            modifier = Modifier.collapseTopGap(feedbackGapCollapse),
            enter = fadeIn(fadeEnterSpec) + expandVertically(shrinkTallSpec),
            exit = fadeOut(fadeExitSpec) + shrinkVertically(shrinkTallSpec),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
            ) {
                PickupFeedbackChip(
                    enabled = !processing,
                    onClick = onPickupFeedback,
                )
            }
        }
        ScreenContextAttachment(
            state = state.screenContext,
            enabled = !processing,
            showPresets = showScreenPresets,
            voiceBarWidthCap = voiceBarWidthCap,
            onSelect = onScreenContextSelect,
            onRemove = onScreenContextRemove,
            onPreset = onScreenContextPreset,
        )
        // 听写中快捷行仍在场（只是收窄），间距始终保留。
        if (state.screenContext.phase != EtaScreenContextPhase.CONSUMED) {
            Spacer(Modifier.height(8.dp))
        }
        // 附件预览条：与应用内输入区一致，文件引用在上、图片 / 视频在下，都渲染在输入框之上；
        // 进出场也与应用内同款（淡入淡出 + 纵向展开/收缩）。
        // （`Material3ComposerBody` 自身不渲染预览条，需由调用方提供。）
        AnimatedVisibility(
            visible = composer.pendingFileReferences.isNotEmpty(),
            enter = fadeIn(fadeEnterSpec),
            exit = fadeOut(fadeExitSpec) + shrinkVertically(shrinkTallSpec),
        ) {
            PendingFileReferenceStrip(
                references = composer.pendingFileReferences,
                onRemoveReference = composer::removePendingFileReference,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        AnimatedVisibility(
            visible = composer.pendingImages.isNotEmpty(),
            enter = fadeIn(fadeEnterSpec),
            exit = fadeOut(fadeExitSpec) + shrinkVertically(shrinkTallSpec),
        ) {
            PendingImageStrip(
                images = composer.pendingImages,
                onRemoveImage = composer::removePendingImage,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        Material3ComposerBody(
            textFieldState = textFieldState,
            focusRequester = focusRequester,
            imeVisible = rememberImeVisible(),
            // 入口浮层没有「编辑消息」与「暂停运行」，这些槽位按不适用处理。
            isEditingMessage = false,
            isStreaming = processing,
            isPaused = false,
            isCompressingContext = false,
            canContinueDisconnected = false,
            contextSendBlocked = false,
            canSend = composer.canSend(hasDraftContent),
            usage = composer.usage,
            popupMaxHeight = thinkingPopupMaxHeight,
            // 助手浮窗不套系统窗内边距（Compose 侧 statusBars 恒 0），地板取 display 真值。
            popupTopFloorPx = statusBarTopPx,
            onPositionedTopPx = { inputContainerTopPx[0] = it },
            // 传入浮窗会话 key，避免空 key 触发「保存草稿 / 定时发送」的额外副作用。
            conversationId = composerConversationId,
            assistantId = composer.assistantId,
            modelPickerState = composer.modelPickerState,
            reasoningEffort = composer.reasoningEffort,
            availableReasoningEfforts = composer.availableReasoningEfforts,
            gptSpeedMode = composer.gptSpeedMode,
            gptSpeedSupported = composer.gptSpeedSupported,
            // 入口浮层不放「助手与模型」按钮：这里没有模型切换的上下文，发送走当前全局默认选择。
            showModelPicker = false,
            voiceState = voiceState,
            dictationStartRequest = dictationStartRequest,
            dictationStopRequest = dictationStopRequest,
            onDictationBarWidthChange = { voiceBarWidthCap = it },
            // 让位由服务侧窗口 flags + 面板整体退位动画承接；输入区只需在发起选择器/权限
            // 跳板前上报 onSystemPickerLaunch，不需要再持有让位状态。
            onSystemPickerLaunch = onSystemPickerLaunch,
            // 口述入口与聊天输入区同一套：mic → 流光听写条（× 丢弃 / ✓ 回填输入框 /
            // 说完停顿直接发送）。语音对话仍从主程序语音浮层进入，浮窗不再承载对话聆听条。
            voiceEntry = ComposerVoiceEntry.DICTATION,
            // 失败旁路：ERROR 阶段加载圆钮立即让位，错误反馈不被最短可见滞留盖住。
            showMorphLoading = processing,
            morphLoadingFailVisible = state.phase == EtaVoicePhase.ERROR,
            pendingImages = composer.pendingImages,
            pendingFileReferences = composer.pendingFileReferences,
            conversationMentions = ConversationMentionInputUi(),
            onStartVoiceMode = onStartVoiceMode,
            onStopVoiceMode = onStopVoiceMode,
            onCancelMessageEdit = {},
            onAttachImage = composer::attachImage,
            onAttachVideo = composer::attachVideo,
            onAttachFiles = composer::attachFiles,
            onAttachFolder = composer::attachFolder,
            onAttachFilePath = composer::attachFilePath,
            // 浮层没有助手编辑器入口，也不承载协作设置。
            onEditAssistant = {},
            onAssistantSelected = composer::selectAssistant,
            onModelSelected = composer::selectModel,
            onReasoningEffortChange = composer::updateReasoningEffort,
            onCycleGptSpeedMode = composer::cycleGptSpeedMode,
            onSubmit = onSubmit,
            onStop = onStop,
            // 入口浮层没有失败续跑的去处。
            onContinue = {},
        )
    }
}

/**
 * 屏幕上下文操作行：「添加当前屏幕」与快捷预设排在同一行，横向滚动避免窄屏或大字号
 * 把最后一枚 chip 挤出屏幕。所有 chip 共用 [ScreenContextActionChip] 的外观。
 *
 * 听写进行中整行不消失，但总宽收窄到语音条的可见宽度（外框宽减两端 8dp 内容内边距：
 * 听写 284dp、✓ 收尾 236dp），与语音条同一时长、同一曲线同步 morph。
 */
@Composable
private fun ScreenContextActionRow(
    state: EtaScreenContextUiState,
    enabled: Boolean,
    showPresets: Boolean,
    showAddChip: Boolean,
    /** 听写进行中：非空 = 语音条目标外框宽（听写 300 / ✓ 收尾 252），整行按可见宽收窄。 */
    voiceBarWidthCap: Dp?,
    onSelect: () -> Unit,
    onPreset: (ScreenContextPreset) -> Unit,
) {
    // 展开 / 收起是尺寸变化，走 Spatial；淡入淡出走 Effects。规格在组合期先读好。
    val fadeEnterSpec: FiniteAnimationSpec<Float> = MaterialTheme.motionScheme.defaultEffectsSpec()
    val fadeExitSpec: FiniteAnimationSpec<Float> = MaterialTheme.motionScheme.fastEffectsSpec()
    val sizeSpec: FiniteAnimationSpec<IntSize> = MaterialTheme.motionScheme.defaultSpatialSpec()
    val scrollState = rememberScrollState()
    // 排序结果只影响 chip 之间的先后，不改变 chip 身份：用 key 让 Compose 按预设复用节点，
    // 顺序变化只是换位，不会重建每个 chip 的涟漪 / 交互状态。
    val presetOrder = state.presetOrder.ifEmpty { ScreenContextPreset.entries }
    // 两端淡出带：滚动到中间时，被视口切一半的 chip 会留下硬切边。浮窗背景是透明的，
    // 不能盖一层同色渐变，这里用 DstIn 蒙版直接淡化内容本身（见 horizontalScrollEdgeFade）。
    // 只在对应方向真的还有内容可滚时才出现，停在两端时不会把完整可见的 chip 罩暗。
    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth(),
        // 听写中收窄后与语音条一样水平居中，两条视觉起点对齐。
        contentAlignment = Alignment.Center,
    ) {
        val rowWidth by animateDpAsState(
            targetValue = voiceBarWidthCap?.let { cap ->
                // 与语音条可见总宽逐 dp 对齐：min(可用宽, 目标外框宽) − 两端 8dp 内容内边距。
                composerVoiceBarVisibleWidth(maxWidth, cap)
            } ?: maxWidth,
            animationSpec = ComposerMorphDpSpec,
            label = "screen_context_chip_row_width",
        )
        Row(
            modifier = Modifier
                .width(rowWidth)
                .horizontalScrollEdgeFade(scrollState, ScreenContextChipEdgeFadeWidth)
                .horizontalScroll(scrollState),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AnimatedVisibility(
                visible = showAddChip,
                enter = fadeIn(fadeEnterSpec) + expandHorizontally(sizeSpec),
                exit = fadeOut(fadeExitSpec) + shrinkHorizontally(sizeSpec),
            ) {
                AddScreenContextChip(
                    state = state,
                    enabled = enabled,
                    onSelect = onSelect,
                )
            }
            AnimatedVisibility(
                visible = showPresets,
                enter = fadeIn(fadeEnterSpec) + expandHorizontally(sizeSpec),
                exit = fadeOut(fadeExitSpec) + shrinkHorizontally(sizeSpec),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    presetOrder.forEach { preset ->
                        key(preset) {
                            ScreenContextActionChip(
                                label = stringResource(preset.labelRes),
                                enabled = enabled,
                                onClick = { onPreset(preset) },
                                icon = {
                                    Icon(
                                        imageVector = preset.icon,
                                        contentDescription = null,
                                        modifier = Modifier.size(SuggestionChipDefaults.IconSize),
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 「添加当前屏幕」chip：文案与图标随采集进度变化，外观与快捷预设完全一致。
 *
 * 采集阶段分两段：截屏（phase=CAPTURING）与排序（AVAILABLE 但闸门未开）。两段对外都
 * 呈现同一个加载态——否则截屏刚结束、排序还在跑的那一小段时间里，这一行只有它一枚
 * chip 且已变成可点的「添加当前屏幕」，紧接着 chips 整排弹出，观感是跳动而非加载。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AddScreenContextChip(
    state: EtaScreenContextUiState,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    // 截屏中，或截屏完成但排序未落定：都还没到「可以添加」的时点。
    val preparing = state.phase == EtaScreenContextPhase.CAPTURING ||
        (state.phase == EtaScreenContextPhase.AVAILABLE && !state.presetRankingSettled)
    ScreenContextActionChip(
        label = when {
            preparing -> stringResource(R.string.voice_screen_preparing)
            state.phase == EtaScreenContextPhase.AVAILABLE -> stringResource(R.string.voice_screen_add)
            state.phase == EtaScreenContextPhase.UNAVAILABLE -> stringResource(R.string.voice_screen_unavailable)
            else -> ""
        },
        enabled = state.phase == EtaScreenContextPhase.AVAILABLE &&
            state.presetRankingSettled &&
            enabled,
        onClick = onSelect,
        icon = {
            when {
                preparing -> LoadingIndicator(
                    modifier = Modifier.size(SuggestionChipDefaults.IconSize),
                    color = LocalContentColor.current,
                )
                state.phase == EtaScreenContextPhase.AVAILABLE -> Icon(
                    imageVector = Icons.Rounded.DesktopWindows,
                    contentDescription = null,
                    modifier = Modifier.size(SuggestionChipDefaults.IconSize),
                )
                state.phase == EtaScreenContextPhase.UNAVAILABLE -> Icon(
                    imageVector = Icons.Rounded.CancelPresentation,
                    contentDescription = null,
                    modifier = Modifier.size(SuggestionChipDefaults.IconSize),
                )
                else -> Unit
            }
        },
    )
}

@Composable
private fun PickupFeedbackChip(
    enabled: Boolean,
    onClick: () -> Unit,
) {
    ScreenContextActionChip(
        label = stringResource(R.string.pickup_rules_record_feedback),
        enabled = enabled,
        onClick = onClick,
        icon = {
            Icon(
                imageVector = Icons.Rounded.Feedback,
                contentDescription = null,
                modifier = Modifier.size(SuggestionChipDefaults.IconSize),
            )
        },
    )
}

/**
 * 屏幕上下文 chip 的统一外观：官方 [SuggestionChip]，但把默认透明底换成实色容器。
 *
 * 浮窗外层是透明的，官方默认的透明底、以及禁用态 `onSurface.copy(alpha = 0.38f)`
 * 都会把下层用户界面透出来；这里容器与前景都用实色（禁用态前景再合成一次底色兜底）。
 */
@Composable
private fun ScreenContextActionChip(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val disabledContainer = scheme.surfaceContainerHigh
    val disabledContent = scheme.onSurfaceVariant.compositeOver(disabledContainer)
    SuggestionChip(
        onClick = onClick,
        enabled = enabled,
        // 实色底不需要描边，去掉官方默认的 outline 边线。
        border = null,
        colors = SuggestionChipDefaults.suggestionChipColors(
            containerColor = scheme.secondaryContainer,
            labelColor = scheme.onSecondaryContainer,
            iconContentColor = scheme.onSecondaryContainer,
            disabledContainerColor = disabledContainer,
            disabledLabelColor = disabledContent,
            disabledIconContentColor = disabledContent,
        ),
        // Chip 家族默认不合并子节点语义，显式合并后读屏才能把提示语当按钮名播报。
        modifier = Modifier.semantics(mergeDescendants = true) { },
        icon = icon,
        label = {
            M3Text(
                text = label,
                maxLines = 1,
                softWrap = false,
            )
        },
    )
}

@Composable
private fun ScreenContextAttachment(
    state: EtaScreenContextUiState,
    enabled: Boolean,
    showPresets: Boolean,
    /** 听写进行中：快捷行仍在场，但总宽按语音条的目标外框宽收窄。 */
    voiceBarWidthCap: Dp?,
    onSelect: () -> Unit,
    onRemove: () -> Unit,
    onPreset: (ScreenContextPreset) -> Unit,
) {
    if (state.phase == EtaScreenContextPhase.CONSUMED) return
    // 选中后预览卡从操作行上方展开：高度变化走 Spatial，透明度走 Effects。
    val fadeSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val sizeSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntSize>()
    Column {
        AnimatedVisibility(
            visible = state.selected,
            enter = fadeIn(fadeSpec) + expandVertically(sizeSpec),
            exit = fadeOut(fadeSpec) + shrinkVertically(sizeSpec),
        ) {
            Column {
                SelectedScreenContext(
                    previewDataUrl = state.previewDataUrl,
                    enabled = enabled,
                    onRemove = onRemove,
                )
                // 有预设行跟在下面时才需要这一档间距，避免收起预设后多出一段留白。
                if (showPresets) Spacer(Modifier.height(8.dp))
            }
        }
        // 快捷行始终在场：听写进行中由行内把总宽收窄到语音条宽度（见 ScreenContextActionRow），
        // 不再整行淡出——保留「一拍即可发」的入口，也避免行高跳变把胶囊往下挤。
        ScreenContextActionRow(
            state = state,
            enabled = enabled,
            showPresets = showPresets,
            // 选中屏幕后 chip 让位给上面的预览卡，操作行只剩快捷预设。
            showAddChip = !state.selected,
            voiceBarWidthCap = voiceBarWidthCap,
            onSelect = onSelect,
            onPreset = onPreset,
        )
    }
}

@Composable
private fun SelectedScreenContext(
    previewDataUrl: String?,
    enabled: Boolean,
    onRemove: () -> Unit,
) {
    val previewBitmap = previewDataUrl?.let { rememberDataUrlBitmap(it) }
    // 取色与主程序一致：文案走官方 M3 角色（surfaceContainerHigh 卡片底、onSurface /
    // onSurfaceVariant 前景），深浅色与动态取色自动适配；删除钮的颜色由官方
    // IconButton 的 enabled / disabled 内容色负责。
    val scheme = MaterialTheme.colorScheme
    val titleColor = scheme.onSurface
    val summaryColor = scheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .height(ScreenContextPreviewCardHeight)
            // 卡片圆角 15dp：与 [ScreenContextPreviewInset] 一起给内层图片定同心基准。
            .background(
                scheme.surfaceContainerHigh,
                RoundedCornerShape(ScreenContextPreviewCardCorner),
            )
            .padding(ScreenContextPreviewInset),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        previewBitmap?.let { bitmap ->
            Image(
                bitmap = bitmap,
                contentDescription = stringResource(R.string.voice_screen_preview),
                modifier = Modifier
                    // 边长按「卡片高 − 上下内边距」派生：横纵内缩一致，四段弧线才与卡片同圆心
                    // （旧值 50 在纵向上缩 5dp ≠ 横向 4dp，同心被破坏）。
                    .size(ScreenContextPreviewImageSize)
                    // 同心：图片圆角 = 卡片圆角 − 内边距，弧心与卡片圆角圆心重合
                    // （与输入条图框同一套「半径差 = 间距」的同心规则）。
                    .clip(RoundedCornerShape(ScreenContextPreviewImageCorner)),
                contentScale = ContentScale.Crop,
            )
        }
        Column(
            // weight(1f) 把 × 钉在卡片右端：无 weight 时长摘要（大字体）按序排布会把
            // 删除钮顶出卡片边界——「没有删除按钮」的根因。两行文案各占一行、超长省略。
            modifier = Modifier
                .weight(1f)
                .padding(start = 8.dp, end = 4.dp),
        ) {
            M3Text(
                text = stringResource(R.string.voice_screen_title),
                color = titleColor,
                fontSize = MaterialTheme.typography.bodySmall.fontSize,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            M3Text(
                text = stringResource(R.string.voice_screen_context_summary),
                color = summaryColor,
                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val removeDescription = stringResource(R.string.voice_screen_remove)
        EtaTooltip(text = removeDescription) {
            // 官方 M3E IconButton：40dp 圆形容器 + 24dp 图标（SmallIconButtonTokens），
            // 按压在官方 shapes 的 CornerFull ↔ CornerSmall 之间 morph。
            // 不覆盖 size——组件内部已按 token 定尺寸（此前 30dp/18dp 是自造尺寸）。
            // 卡片内边距 4dp + 容器最小交互尺寸比可见圆大 4dp，上下居中后可见圆距卡片
            // 上下各 10dp；右端再补 2dp，使右间距与上下一致（4 + 4 + 2 = 10）。
            IconButton(
                onClick = onRemove,
                enabled = enabled,
                modifier = Modifier.padding(end = 2.dp),
                shapes = IconButtonDefaults.shapes(),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = removeDescription,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
    }
}

@Composable
private fun DragHandle(modifier: Modifier = Modifier) {
    // 官方底部面板手势条：onSurfaceVariant @ 40%（M3 BottomSheetDefaults.DragHandle 同款取色），
    // 走主题调色板，深浅色与动态取色自动适配，与主程序保持一致。
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(34.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = 36.dp, height = 4.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
        )
    }
}

