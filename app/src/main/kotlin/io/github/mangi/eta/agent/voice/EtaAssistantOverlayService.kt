package io.github.mangi.eta.agent.voice

import android.Manifest
import android.app.Service
import android.app.ActivityOptions
import android.app.LocaleManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.capture.AssistantScreenshotCapture
import io.github.mangi.eta.agent.media.AgentChatImageCache
import io.github.mangi.eta.agent.media.AgentImageCodec
import io.github.mangi.eta.agent.media.MAX_AGENT_VIDEO_BYTES
import io.github.mangi.eta.agent.media.SCREEN_CONTEXT_IMAGE_SOURCE
import io.github.mangi.eta.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.eta.agent.model.AgentScreenIntent
import io.github.mangi.eta.agent.model.AgentPickupCodeToolCatalog
import io.github.mangi.eta.agent.pickup.PickupCodeExtractor
import io.github.mangi.eta.agent.pickup.PickupCodeNotifier
import io.github.mangi.eta.agent.pickup.PickupCodeSettings
import io.github.mangi.eta.agent.pickup.ocr.PickupOcrEngine
import io.github.mangi.eta.agent.ocr.TraditionalOcrScene
import io.github.mangi.eta.agent.ocr.TraditionalOcrSettings
import io.github.mangi.eta.agent.ocr.TraditionalOcrTextRecognizer
import io.github.mangi.eta.agent.model.AgentImageTranscription
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.model.AgentContextCompactor
import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.ModelFeature
import io.github.mangi.eta.agent.model.ModelFeaturePreferences
import io.github.mangi.eta.agent.question.AgentQuestionAnswer
import io.github.mangi.eta.agent.question.AgentQuestionCodec
import io.github.mangi.eta.agent.question.AgentQuestionStatus
import io.github.mangi.eta.ui.components.LocalOpenVoiceSettings
import io.github.mangi.eta.ui.model.AgentQuestionMessageUi
import io.github.mangi.eta.ui.app.AgentQuestionProjection
import io.github.mangi.eta.agent.overlay.AgentHapticFeedback
import io.github.mangi.eta.agent.overlay.AgentOverlayVisibilityPolicy
import io.github.mangi.eta.agent.runtime.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.AgentLiveRunHandoff
import io.github.mangi.eta.agent.runtime.AgentRuntimeClient
import io.github.mangi.eta.agent.runtime.AgentRuntimeWire
import io.github.mangi.eta.agent.voice.doubao.DoubaoVoiceConfig
import io.github.mangi.eta.config.AssistantEntryMode
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.app.AgentAppTheme
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.data.repository.PickupCodeRepository
import io.github.mangi.eta.data.repository.PickupCodeSource
import io.github.mangi.eta.ui.app.AgentRunMessageProjector
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.cacheDisplayName
import io.github.mangi.eta.ui.model.toRequestModelImage
import io.github.mangi.eta.ui.model.encodeUserMessageImages
import io.github.mangi.eta.ui.model.ThinkingMessageUi
import io.github.mangi.eta.ui.model.SystemNoticeCode
import io.github.mangi.eta.ui.model.SystemNoticeMessageUi
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.isResumeAfterCompress
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import io.github.mangi.eta.ui.model.TokenUsageUi
import io.github.mangi.eta.ui.model.UserMessageUi
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Eta 数字助理的用户界面窗口。
 *
 * 系统助理会话只负责承接电源键入口；这里固定使用全屏 TYPE_APPLICATION_OVERLAY，
 * 让输入法、动画和厂商助手式浮窗拥有同一个窗口生命周期。
 */
internal class EtaAssistantOverlayService : Service(), LifecycleOwner, SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cancellationExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EtaAssistantRuntimeCancel")
    }
    private val runtimeClient = AgentRuntimeClient(this, AndroidAgentLogger)
    // 生成中追加指令（不附带图片时）无需落盘；带附件时按应用内同一套路径把附件暂存到会话缓存目录。
    // 与下方三个协作者同理：AgentChatImageCache 构造期读取 applicationContext，必须等
    // attachBaseContext 之后创建，否则主进程在 new Service 实例时就 NPE 崩溃，浮窗永远唤不出来。
    private lateinit var chatImageCache: AgentChatImageCache
    private val runMessageProjector = AgentRunMessageProjector()
    private val conversationKey = "eta_assistant_${UUID.randomUUID()}"
    private var conversationHistory = emptyList<AgentModelClient.ConversationMessage>()

    /**
     * 最近一次纯本地取码的反馈素材（识别结果、OCR 原文、入口截图 data URL）。
     *
     * 只在内存里保留到「识别有误」被点击或面板关闭；不写盘，也不进会话历史。
     */
    private var pickupFeedback: EtaPickupFeedback? = null

    /** 预填协程与清理之间的失效令牌：关窗/重新识别后迟到的结果不得再改输入框。 */
    private var pickupFeedbackToken = 0

    /** 下一次提交是否使用 `pickup_rule` 专用工具预设（预填的反馈提示词）。 */
    private var pendingPickupFeedbackPreset = false

    /**
     * 已提交、尚未并入 [conversationHistory] 的本轮用户消息。
     *
     * 正常完成时由终态一次性并入「用户消息 + transcript」；用户停止 / 失败时也必须并入，
     * 否则下一轮请求只带历史，看不到刚发的那条消息与附件，模型会当成用户什么都没说过。
     * 提交瞬间先放预览版兜底（图片尚未重编码），协程准备好真正的 prompt 后再升级一次。
     */
    @Volatile private var pendingUserTurn: PendingUserTurn? = null

    private data class PendingUserTurn(
        val runId: String,
        val text: String,
        val images: List<AgentModelClient.ModelImage>,
    ) {
        fun message(): AgentModelClient.ConversationMessage =
            AgentModelClient.buildUserHistoryMessage(text, images).copy(turnId = runId)
    }

    private var windowManager: WindowManager? = null
    private var windowView: ComposeView? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var detachingWindowView: View? = null
    private val windowDetachCallbacks = mutableListOf<(Boolean) -> Unit>()
    private var backInvokedDispatcher: OnBackInvokedDispatcher? = null
    private var backInvokedCallback: OnBackInvokedCallback? = null
    private var runJob: Job? = null

    /**
     * 对话运行的作用域：独立于浮窗 UI 生命周期。
     *
     * 关闭浮窗只应结束 UI 承载，不应中断已经在 Runtime 中推进的对话。因此 run 不使用
     * [scope]（它随 Service 销毁被取消），而由每次运行自建的 runScope 承载；只有显式
     * 停止（[stopCurrentRun]）才取消它，运行结束（含浮窗已关闭的情况）会在回执结果后
     * 自行回收，结果由 Runtime 归档后进入应用内会话历史。
     */
    private var runScope: CoroutineScope? = null
    private var entryCaptureJob: Job? = null
    private var activeRunId: String? = null

    /**
     * 在跑的 run 的交接信息：关闭浮窗时发布给主程序，让它接管这一单的实时事件。
     *
     * 与 [activeRunId] 同生命周期：run 开跑时写入、终态时清除。runScope 在 IO 线程上结束、
     * 关闭浮窗在主线程上读，所以标 `@Volatile`。
     */
    @Volatile private var activeRunHandoff: AgentLiveRunHandoff.Notice? = null

    private var entryGeneration = 0L
    private var presentedEntryGeneration = -1L
    private var screenContextAttachment: EtaScreenContextAttachment? = null
    /**
     * 当前入口截图是否来自 root/Shizuku 兜底：该路径不经过无障碍的 secure 窗口过滤，
     * 可能截到银行/验证码等受保护界面，因此只作为「可手动选择」的预览，不自动随消息发送。
     */
    private var screenContextAttachmentFromFallback = false
    /**
     * 唤醒时对前台应用窗口的判定（包名 + 是否有密码框）。
     *
     * 点击预设时浮窗已获得焦点，不能再用 `rootInActiveWindow` 重读屏幕（只会读到 Eta 面板），
     * 因此把唤醒时这一帧的判定留到学习环节复用：密码 / 支付页上的点击一律不记频次、不学关联；
     * 关联也记在截图所属的应用上，而不是点击瞬间恰好位于下方的前台应用。
     */
    @Volatile private var entryForegroundPackage: String? = null
    @Volatile private var entryHasPasswordField = false
    private var hiddenForForegroundOperation = false
    private var exitAnimationRequested by mutableStateOf(false)
    private var inputFocusRequestKey by mutableIntStateOf(-1)
    /** 唤起方式=语音识别的听写开录令牌：每次语音唤起 ++；面板在屏时经重组触发重开。 */
    private var dictationStartRequest by mutableIntStateOf(0)
    /** 服务侧显式停听写令牌：预设 chip 提交前收声（听写会话在 composer 内部，
     *  VoiceModeController.stop 不覆盖它；cancel 幂等，面板在屏时经重组触发）。 */
    private var dictationStopRequest by mutableIntStateOf(0)
    /**
     * 系统选择器让位中：附件/权限跳板把选择器 Activity 打到浮窗之下，浮窗必须整体
     * 隐身（alpha 0）且整窗放行触摸（FLAG_NOT_TOUCHABLE），选择器才能被正常操作。
     * 会话结束由跳板的 sessionEndListener 信号恢复（见 [beginPickerYield]）。
     */
    private var pickerYield by mutableStateOf(false)
    private var lastWakeHapticAt = 0L
    private var uiState by mutableStateOf(EtaVoiceUiState())

    /**
     * 浮窗的系统选择器 / 权限结果注册表：Service 窗口没有 `startActivityForResult`，
     * 由透明跳板 Activity 代发并把结果回灌到这里（见 [EtaAssistantOverlayResultRegistry]）。
     *
     * 下面三个协作者都在构造期读取 `context.applicationContext`，而 Service 的字段初始化
     * 早于框架的 `attachBaseContext()`，那一刻 `ContextWrapper` 的基类还是空的，取
     * applicationContext 会直接抛 NPE、把整个进程崩在建 Service 对象这一步，浮窗完全唤不出来。
     * 因此一律推迟到 [onCreate] 里创建。
     */
    private lateinit var overlayResultRegistry: EtaAssistantOverlayResultRegistry

    /** 输入区草稿：由浮窗持有，生命周期与浮窗一致，不写入应用内当前会话。 */
    private val composerTextFieldState = TextFieldState()

    /** 输入区状态持有者：模型 / 助手 / 思考档位 / 附件都独立于应用内会话。 */
    private lateinit var composerState: EtaAssistantComposerState

    /** 语音入口控制器：通用语音对话 / 豆包实时通话都由它驱动。 */
    private lateinit var voiceController: VoiceModeController

    /**
     * 熄屏收声接收器。浮窗不经过 Activity 生命周期，没有 ON_STOP 可挂：锁屏 / 亮屏唤起的
     * 语音输入在用户再按电源键（或自动熄屏）后没有任何自然收尾路径，麦克风会一直占用。
     * 只停语音、不动窗口与运行——锁屏唤起场景屏幕仍亮，不受影响；语音自身持有的播报也随
     * stop() 一并结束。
     */
    private var screenOffReceiver: BroadcastReceiver? = null

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    /** 当前生效的本地化 Resources：attachBaseContext 时派生，每次唤起（showEntry）刷新。 */
    private var localizedResources: Resources? = null

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        localizedResources = deriveLocalizedResources(base)
    }

    /**
     * 浮窗文案跟随应用语言设置（per-app language）。
     *
     * 语言设置走平台 per-app language（LanguageSettingsRepository 直读写
     * `LocaleManager.applicationLocales`），但系统只给 Activity 重置 base config，
     * Service 上下文的 Resources 停在进程启动时的 locale（2026-11-15 米家页实测：
     * applicationContext.getString 不随 per-app locale）。浮窗全部文案都从本服务
     * 上下文解析，不换 Resources 就会停回默认语言：
     * - Compose 面：`ComposeView(this)` 的 LocalContext / LocalResources /
     *   LocalConfiguration 由 view.context 的 getResources() 派生（compose-ui
     *   1.13.0-alpha01 `ComposeViewContext.ProvideCompositionLocals$ui` 字节码取证）；
     * - 服务面：toast、语音预设 prompt、取餐码 OCR 汇总等 getString——Context.getString
     *   为 final（android-37 stub 证实），一律转发 getResources()。
     *
     * 因此覆写 getResources 返回按当前语言派生的配置上下文 Resources：per-app 语言
     * 优先，未设置应用语言时跟随当前系统语言（getSystemLocales，签名经 android-37
     * javap 核实；进程存活期间系统语言可能变过，base 快照不可靠）。服务实例可跨唤起
     * 存活（hideForForegroundOperation 只拆窗不自杀），所以每次 showEntry 都重新派生；
     * 派生只重设 locales，密度等其余配置沿用 base。存储 / IO 路径不取本方法，行为不变。
     */
    override fun getResources(): Resources = localizedResources ?: super.getResources()

    /** 按 per-app 语言（缺省=当前系统语言）从 base 派生本地化 Resources。 */
    private fun deriveLocalizedResources(base: Context): Resources {
        val localeManager = base.getSystemService(LocaleManager::class.java) ?: return base.resources
        val locales = localeManager.applicationLocales
            .takeIf { !it.isEmpty }
            ?: localeManager.systemLocales
        val configuration = Configuration(base.resources.configuration).apply {
            setLocales(locales)
        }
        return base.createConfigurationContext(configuration).resources
    }

    override fun onCreate() {
        super.onCreate()
        // 基类已 attach，这里才允许读取 applicationContext（见上方字段注释）。
        overlayResultRegistry = EtaAssistantOverlayResultRegistry(this)
        chatImageCache = AgentChatImageCache(this)
        composerState = EtaAssistantComposerState(this, scope)
        voiceController = VoiceModeController(this, scope) { text ->
            // 语音回调来自后台协程；提交会操作 WindowManager / Compose 状态，统一切回主线程。
            scope.launch(Dispatchers.Main.immediate) { submitInput(text) }
        }
        val screenOffReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF && ::voiceController.isInitialized) {
                    voiceController.stop()
                }
            }
        }
        // 系统广播（熄屏）按本仓惯例注册为 NOT_EXPORTED；注册失败不阻断浮窗，只失去这条兜底。
        runCatching {
            registerReceiver(
                screenOffReceiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF),
                Context.RECEIVER_NOT_EXPORTED,
            )
            this.screenOffReceiver = screenOffReceiver
        }
        activeService = this
        // 浮窗生命周期内对外暴露结果注册表，供透明跳板 Activity 回灌选择器 / 权限结果。
        EtaAssistantOverlayPickerBridge.registry = overlayResultRegistry
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 唯一动作就是「显示入口浮窗」；空 action / 未知 action 同样按显示处理。
        showEntry()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        screenOffReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenOffReceiver = null
        entryGeneration++
        entryCaptureJob?.cancel()
        entryCaptureJob = null
        screenContextAttachment = null
        // 唤醒识别结果与这一屏绑定，服务销毁后没有任何附件能再对上它，直接丢弃。
        EtaScreenWakeOcrCache.clear()
        // 关闭浮窗只结束 UI 承载，不打断正在 Runtime 中推进的对话：运行协程挂在独立的
        // runScope 上，会在结果回执后自行回收；只有显式停止（stopCurrentRun）才取消运行。
        // onCreate 之前就被销毁（例如启动即失败）时这些对象还不存在，不能直接访问。
        if (::voiceController.isInitialized) voiceController.stop()
        removeWindow()
        // 服务被销毁而 run 还活着（例如被系统回收窗口）：同样把实时流交给主程序。
        handoffActiveRun()
        scope.cancel()
        cancellationExecutor.shutdown()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        if (::overlayResultRegistry.isInitialized &&
            EtaAssistantOverlayPickerBridge.registry === overlayResultRegistry
        ) {
            EtaAssistantOverlayPickerBridge.registry = null
        }
        EtaAssistantOverlayPickerBridge.sessionEndListener = null
        if (activeService === this) activeService = null
        super.onDestroy()
    }

    private fun showEntry() {
        // 服务实例可能跨语言切换存活（隐藏路径只拆窗不自杀），每次唤起先刷新本地化
        // Resources，浮窗文案才不会停在改动前的语言（见 getResources 的 KDoc）。
        localizedResources = deriveLocalizedResources(baseContext)
        if (!Settings.canDrawOverlays(this)) {
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_permission_missing") {
                "Eta assistant overlay permission is missing"
            }
            // 不能静默 stopSelf：这条路径由系统助手会话在后台拉起，用户看到的只是
            // 「长按没反应」。通知带悬浮窗授权入口，关闭通知时退回 Toast。
            AssistantWakeNotifier.notifyOverlayPermissionMissing(this)
            stopSelf()
            return
        }
        // 安全锁屏兜底：若绕过上游漏斗直接进了本服务（少见），改由状态气泡 Activity 承载——
        // 不在锁屏弹完整浮窗、不截屏、不重复震动。route 内部已判安全锁屏，非安全锁屏照常浮窗。
        if (AssistantKeyguardGate.route(this)) {
            stopSelf()
            return
        }
        performWakeHaptic()
        // 主应用界面可见：不再叠一层弹窗——直接在主应用内响应（语音识别 → 聊天输入区听写；
        // 键盘 → 聚焦聊天输入框）。先收起不可见的系统会话（存活会话会经 onBackPressed 吞
        // 主应用 BACK），浮窗若在屏（如应用外唤起后切回主应用）也一并收起——run 挂在
        // Runtime 的独立 runScope 上，继续推进不受影响。
        // 这里判「可见」而不是「resumed」：电源键链路会先拉起透明桥 Activity，它把主页压到
        // pause（但仍可见），按 resumed 记账就会把主页唤醒误判成后台唤起而叠出弹窗。
        if (MainActivity.isVisible) {
            EtaVoiceInteractionSession.requestHideForForegroundOperation(this)
            dismissAndStop()
            if (Prefs.assistantEntryMode() == AssistantEntryMode.VOICE && startVoiceEntry()) {
                MainActivity.requestInAppDictation()
            } else {
                MainActivity.requestInAppFocus()
            }
            return
        }
        // 任何唤醒都先退出选择器让位态（幂等）：让位中浮窗是隐身+整窗穿透的，
        // 唤醒意图表明用户要回到助手，恢复可视可触后走正常续进/重建分支。
        endPickerYield()
        // 唤起即听写的预热：配置里 3 个槽位是 AndroidKeyStore 解密，进程内首次成本可观。
        // 放到截图采集窗口内（IO 线程）先跑，首帧组合里听写 start() 的同步 load 就是纯缓存命中，
        // 不给上浮弹簧的起步帧添主线程负担。
        scope.launch { DoubaoVoiceConfig.load(applicationContext) }
        // 唤起方式=语音识别：本次唤起要让听写开录/重开。令牌 ++ 后——面板在屏时经重组
        // 触发重开，面板重建时随首次组合触发；start() 幂等（在录时空操作）。
        // 麦克风权限缺失时 toast 并整体退回键盘路径；识别方式未配置由听写条原位提示。
        val voiceWake = Prefs.assistantEntryMode() == AssistantEntryMode.VOICE && startVoiceEntry()
        // 浮窗已不再承载语音对话 UI（入口恒为口述）：残留的浮窗实时通话只会隐形占着
        // 进程级麦克风互斥锁（DoubaoDuplexSession 全会话持锁），开录前一律停掉。
        // 空闲态 stop() 是空操作，代价为零。
        voiceController.stop()
        if (voiceWake) dictationStartRequest++
        // 面板已在屏（未在退场、未在前台操作让位中）：重复唤起不重建窗口——
        // removeWindow + addView 会重建 Compose 组合、把入场弹簧从头再播一遍。
        // 顺着当前状态继续：语音识别重开听写（上面令牌已 ++），键盘则重新聚焦。
        if (windowView != null && !exitAnimationRequested && !hiddenForForegroundOperation) {
            if (voiceWake) {
                // 上一段键盘会话可能还留着 IME：开录前收掉，别让它盖住听写条。
                updateSoftInput(visible = false)
            } else {
                showKeyboard()
            }
            return
        }
        // 入口采集尚未结束：忽略紧随其后的重复 SHOW（采集窗口本就短暂）。
        if (entryCaptureJob != null) return
        // 有在途运行：再次唤起只把窗口挂回当前运行的流式状态，绝不取消运行。
        // 关窗与前台操作让位都只是收起 UI，运行归属在 Runtime 的 runScope；
        // 只有用户显式「停止」（[stopCurrentRun]）才允许取消。
        if (activeRunId != null) {
            hiddenForForegroundOperation = false
            exitAnimationRequested = false
            presentEntry(++entryGeneration, voiceWake)
            return
        }
        entryCaptureJob?.cancel()
        removeWindow()
        val generation = ++entryGeneration
        presentedEntryGeneration = -1L
        screenContextAttachment = null
        entryForegroundPackage = null
        entryHasPasswordField = false
        composerTextFieldState.setTextAndPlaceCursorAtEnd("")
        composerState.clearAttachments()
        uiState = EtaVoiceUiState(
            screenContext = EtaScreenContextUiState(
                phase = EtaScreenContextPhase.CAPTURING,
            ),
        )
        hiddenForForegroundOperation = false
        exitAnimationRequested = false
        val accessibility = AgentAccessibilityService.current()
        if (accessibility == null) {
            // 无障碍服务未启用：按「屏幕截图方式」设置兜底（root/Shizuku 静默取帧；
            // 无可用后端保持原 UNAVAILABLE 态）。先挂窗再等兜底帧，入口不被截屏阻塞。
            entryCaptureJob = scope.launch {
                presentEntry(generation, voiceWake)
                val attachment = captureFallbackAttachment()
                finalizeEntryCapture(generation, voiceWake, attachment, fromFallback = true)
            }
            return
        }
        entryCaptureJob = scope.launch {
            val result = accessibility.captureScreenshotExcludingOverlays(
                onWindowsSubmitted = {
                    scope.launch(Dispatchers.Main.immediate) {
                        presentEntry(generation, voiceWake)
                    }
                },
            )
            val bitmap = result.bitmap
            val usedFallback = bitmap == null || result.criticalWindowMissing
            val attachment = if (usedFallback) {
                // 无障碍没拿到帧：按「屏幕截图方式」设置兜底（root/Shizuku）。
                captureFallbackAttachment()
            } else {
                encodeScreenContextAttachment(bitmap)
            }
            finalizeEntryCapture(generation, voiceWake, attachment, fromFallback = usedFallback)
        }
    }

    /**
     * 入口截屏收尾：挂附件、落 AVAILABLE/UNAVAILABLE 态并呈现入口（过期代次丢弃）。
     *
     * 「唤醒即排序」的落点：附件就位就立刻落 AVAILABLE（「添加当前屏幕」保持即时可用，
     * 不为排序多等），排序另开协程补齐——chips 由
     * [EtaScreenContextUiState.presetRankingSettled] 闸门压住，落定后才一次性按最终顺序出现，
     * 不会先按旧顺序亮一帧再跳位。
     */
    private fun finalizeEntryCapture(
        generation: Long,
        voiceWake: Boolean,
        attachment: EtaScreenContextAttachment?,
        fromFallback: Boolean,
    ) {
        scope.launch {
            // 学习顺序在 IO 线程先读好：它只是 chips 的初始底座，不能占主线程做磁盘读。
            // 整个读取必须自带兜底——本 scope 没有 CoroutineExceptionHandler，
            // 排序这个增强项一旦抛异常就会连带跳过 presentEntry、把入口浮窗卡死。
            val learnedOrder = if (attachment == null) {
                emptyList()
            } else {
                readLearnedOrderSafely()
            }
            withContext(Dispatchers.Main.immediate) {
                if (generation != entryGeneration) return@withContext
                entryCaptureJob = null
                screenContextAttachment = attachment
                screenContextAttachmentFromFallback = attachment != null && fromFallback
                uiState = uiState.copy(
                    screenContext = if (attachment == null) {
                        EtaScreenContextUiState(
                            phase = EtaScreenContextPhase.UNAVAILABLE,
                            presetRankingSettled = true,
                        )
                    } else {
                        EtaScreenContextUiState(
                            phase = EtaScreenContextPhase.AVAILABLE,
                            previewDataUrl = attachment.previewDataUrl,
                            // 先摆好已学习顺序（闸门未开，chips 还没显示），
                            // 排序结果回来后覆盖它并揭开闸门。
                            presetOrder = learnedOrder,
                            presetRankingSettled = false,
                        )
                    },
                )
                presentEntry(generation, voiceWake)
            }
            if (attachment == null) return@launch
            settlePresetRanking(generation, attachment)
        }
    }

    /** 读学习顺序；失败退回空表（空表 = UI 侧用固定顺序），绝不向上抛。 */
    private fun readLearnedOrderSafely(): List<ScreenContextPreset> =
        runCatching { EtaScreenPresetOrderStore.read(applicationContext) }
            .onFailure {
                AndroidAgentLogger.warnThrottled("eta_screen_preset_order_read_failed") {
                    "Eta screen preset order read failed: type=${it.javaClass.simpleName}"
                }
            }
            .getOrDefault(emptyList())

    /**
     * 当前屏幕的文本，供排序使用：无障碍树优先，取不到才 OCR。
     *
     * 无障碍树是纯内存遍历，比「解码位图 + 全图推理」便宜一个数量级，而且没有识别误差。
     * 只在 WebView / Canvas / 图片这类读不到文字的页面上才需要走到 OCR。
     * 任何一层失败都返回 null，由排序退回「已学习顺序 + 频次」。
     */
    private suspend fun screenTextForRanking(
        reference: String,
        signal: EtaScreenSignal,
    ): String? = runCatching {
        EtaScreenWakeOcr.screenTextForRanking(
            context = applicationContext,
            reference = reference,
            accessibilityText = signal.text,
        )
    }.onFailure {
        AndroidAgentLogger.warnThrottled("eta_assistant_wake_ocr_failed") {
            "Eta assistant wake OCR failed: type=${it.javaClass.simpleName}"
        }
    }.getOrNull()

    /** 一次采集到的前台应用屏幕：包名 + 排序信号。 */
    private data class CapturedForegroundScreen(
        val packageName: String?,
        val signal: EtaScreenSignal,
    )

    /**
     * 采集前台应用的无障碍信号（包名、文本、密码框）。
     *
     * 必须走 [AgentAccessibilityService.captureForegroundApplicationScreen]，不能读
     * `rootInActiveWindow`：入口浮窗挂出后会获得输入焦点，后者只会返回 Eta 自己的面板，
     * 把浮窗文案当成屏幕内容、让包名先验失效，还会漏掉真正的密码框。
     *
     * 在排序阶段读，而不是复用截屏那次调用：`captureScreenshotExcludingOverlays` 只回
     * 位图，不回节点树，两者没有可复用的中间结果。这次查询经 `runOnMainSync` 投递到
     * 主线程，是纯内存遍历（上限 120 节点），相对 OCR 可忽略。
     *
     * 读不到（无障碍未启用 / 节点被系统裁剪）时返回空信号，排序退回 OCR。
     */
    private fun captureForegroundScreen(): CapturedForegroundScreen =
        runCatching {
            val service = AgentAccessibilityService.current()
                ?: return@runCatching CapturedForegroundScreen(
                    packageName = null,
                    signal = EtaScreenSignal(text = "", hasPasswordField = false),
                )
            val screen = service.captureForegroundApplicationScreen(
                EtaScreenWakeOcr.accessibilityNodeLimit(),
            )
            CapturedForegroundScreen(
                packageName = screen.packageName,
                signal = EtaScreenWakeOcr.screenSignalOf(screen.nodes),
            )
        }.onFailure {
            AndroidAgentLogger.warnThrottled("eta_screen_ranking_a11y_failed") {
                "Eta screen ranking accessibility signal failed: type=${it.javaClass.simpleName}"
            }
        }.getOrDefault(
            CapturedForegroundScreen(
                packageName = null,
                signal = EtaScreenSignal(text = "", hasPasswordField = false),
            ),
        )

    /**
     * 唤醒识别 + 定序，结果回写 UI（闸门置 true 让 chips 亮出）。
     *
     * 信号优先级：前台包名 > 屏幕文字 > 历史频次（见 [EtaScreenPresetRanking]）。
     * 包名判得出来就完全不跑 OCR——这是唤醒延迟最省的一条路径。
     *
     * 识别以 [EtaScreenWakeOcr.RANKING_OCR_TIMEOUT_MS] 封顶：超时就先按已学习顺序 + 频次
     * 收敛出 chips，**识别本身不取消**（[kotlinx.coroutines.async] 不是等待方的子作用域），
     * 跑完后照常写缓存——用户随后点「记取码」仍命中。
     *
     * 全链路兜底：本方法任何位置抛异常都只降级排序，绝不影响已挂好的入口浮窗。
     */
    private suspend fun settlePresetRanking(
        generation: Long,
        attachment: EtaScreenContextAttachment,
    ) {
        try {
            settlePresetRankingInternal(generation, attachment)
        } catch (cancellation: CancellationException) {
            // 服务销毁 / 重新唤起导致的作用域取消：不是失败，交回协程框架。
            throw cancellation
        } catch (error: Throwable) {
            AndroidAgentLogger.warnThrottled("eta_screen_preset_ranking_failed") {
                "Eta screen preset ranking failed: type=${error.javaClass.simpleName}"
            }
            // 排序失败必须揭开闸门，否则 chips 永远不出现——宁可顺序不智能，
            // 也不能让用户看到一排空白。
            withContext(Dispatchers.Main.immediate) {
                if (generation != entryGeneration) return@withContext
                uiState = uiState.copy(
                    screenContext = uiState.screenContext.copy(presetRankingSettled = true),
                )
            }
        }
    }

    /**
     * 把某个固定顺序落到 UI 并揭开闸门。
     *
     * 「放弃智能排序」的三条出口（开关关闭 / 敏感页 / 任何异常）都走这里：顺序直接给定，
     * 不写学习顺序、不记频次——放弃排序的语义就是「这一屏不参与任何推断」。
     */
    private suspend fun settleRanking(
        order: List<ScreenContextPreset>,
        generation: Long,
    ) {
        withContext(Dispatchers.Main.immediate) {
            if (generation != entryGeneration) return@withContext
            uiState = uiState.copy(
                screenContext = uiState.screenContext.copy(
                    presetOrder = order,
                    presetRankingSettled = true,
                ),
            )
        }
    }

    private suspend fun settlePresetRankingInternal(
        generation: Long,
        attachment: EtaScreenContextAttachment,
    ) {
        EtaScreenSmartRankingSettings.ensureLoaded(applicationContext)
        val enabled = EtaScreenSmartRankingSettings.enabled
        // 排序关闭时连屏幕文本都不读：设置页承诺「不读取屏幕内容」（
        // assistant_screen_preset_ranking_summary_off），这里必须整段短路，
        // 不能先读再做判断。回到固定顺序并立即揭开闸门。
        if (!enabled) {
            settleRanking(ScreenContextPreset.entries, generation)
            return
        }
        val learned = readLearnedOrderSafely()
        val usage = runCatching { EtaScreenPresetUsage.scores(applicationContext) }
            .getOrDefault(emptyMap())
        val reference = attachment.image.reference

        // 包名与无障碍信号一次查询、零 OCR，先拿到再决定要不要识别。
        val foregroundScreen = captureForegroundScreen()
        val foregroundPackage = foregroundScreen.packageName
        val signal = foregroundScreen.signal
        // 留给点击学习：浮窗获得焦点后无法再重读这一帧，包名与密码页判定必须在这里记下来。
        entryForegroundPackage = foregroundPackage
        entryHasPasswordField = signal.hasPasswordField

        // 敏感页（支付 / 银行 / 密码框 / 系统设置）整体放弃排序：
        // 屏幕文本等于用户正在做什么，这类页面不推断、不学习、不记频次。
        // 顺序退回「已学习顺序」而不是出厂固定顺序：这也是用户肌肉记忆里的稳定排列，
        // 且不包含任何本屏信息，不会让敏感页每次唤醒都跳一次位。
        if (EtaScreenPresetAffinity.isSensitiveScreen(
                packageName = foregroundPackage,
                hasPasswordField = signal.hasPasswordField,
            )
        ) {
            settleRanking(learned.ifEmpty { ScreenContextPreset.entries }, generation)
            return
        }
        val affinity = runCatching {
            EtaScreenPresetAffinity.affinity(applicationContext, foregroundPackage)
        }.getOrNull()

        // 包名已判出：直接定序，不跑 OCR。这是唤醒延迟最省的一条路径，
        // 也是这次「包名先验」相对纯 OCR 排序的主要收益。
        //
        // 这里必须直接在当前协程里 await，不要再套一层 scope.async：
        // 超时语义是「只放弃等待、不取消识别」，嵌套两层会让外层超时后内层仍在跑，
        // 而抛出的取消会顺着内层 scope 影响缓存写入时机。
        val screenText: String? = if (affinity != null) {
            null
        } else {
            // async 挂在 scope 上而不是本协程下：withTimeoutOrNull 超时只放弃「等待」，
            // 不取消识别；识别跑完仍会把结果写进缓存供「记取码」复用。
            //
            // 注意：screenTextForRanking 内部**不得**再起一层 async。两层叠加时外层超时
            // 只丢弃等待结果，内层继续跑并在稍后写缓存；而外层若因作用域取消而失败，
            // 内层协程的写缓存时机会与下一次唤起的 entryGeneration 检查错位。
            val textJob = scope.async(Dispatchers.IO) {
                screenTextForRanking(reference, signal)
            }
            withTimeoutOrNull(EtaScreenWakeOcr.RANKING_OCR_TIMEOUT_MS) { textJob.await() }
        }

        val interfaceIsChinese = EtaScreenInterfaceLocale.isChinese(this)
        val order = EtaScreenPresetRanking.rank(
            learned = learned,
            screenText = screenText,
            usage = usage,
            enabled = enabled,
            affinity = affinity,
            interfaceIsChinese = interfaceIsChinese,
        )
        // 频次收敛的结果回写学习顺序，下次唤醒从这里继续收敛；上下文信号（包名 / 关键词）
        // 只作用于本次，免得偶发的一屏取码页把这个预设长期钉在首位。
        val nextLearned = EtaScreenPresetRanking.learnedAfterWake(
            learned = learned,
            screenText = screenText,
            usage = usage,
            enabled = enabled,
            affinity = affinity,
            interfaceIsChinese = interfaceIsChinese,
        )
        if (nextLearned != learned) {
            runCatching { EtaScreenPresetOrderStore.write(applicationContext, nextLearned) }
        }

        withContext(Dispatchers.Main.immediate) {
            if (generation != entryGeneration) return@withContext
            uiState = uiState.copy(
                screenContext = uiState.screenContext.copy(
                    presetOrder = order,
                    presetRankingSettled = true,
                ),
            )
        }
    }

    /** 位图 → 屏幕上下文附件：编码失败返回 null（日志只记类型），位图用后即收。 */
    private fun encodeScreenContextAttachment(bitmap: android.graphics.Bitmap): EtaScreenContextAttachment? {
        try {
            return runCatching {
                val image = AgentImageCodec.fromScreenContextBitmap(
                    bitmap,
                    source = SCREEN_CONTEXT_IMAGE_SOURCE,
                )
                val preview = AgentImageCodec.previewFromReference(
                    this,
                    image,
                ) ?: return@runCatching null
                EtaScreenContextAttachment(
                    image = image,
                    previewDataUrl = preview.reference,
                )
            }.onFailure { throwable ->
                AndroidAgentLogger.warn(
                    "Eta assistant entry screenshot encode failed: " +
                        "type=${throwable.javaClass.simpleName}"
                )
            }.getOrNull()
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    /**
     * 无障碍截屏不可用时的兜底：按「屏幕截图方式」设置取帧（root/Shizuku，
     * [AssistantScreenshotCapture.capture] 内部按可用性秒回），再转屏幕上下文附件。
     */
    private suspend fun captureFallbackAttachment(): EtaScreenContextAttachment? =
        AssistantScreenshotCapture.capture()?.let(::encodeScreenContextAttachment)

    private fun presentEntry(generation: Long, voiceWake: Boolean) {
        if (generation != entryGeneration || presentedEntryGeneration == generation) return
        presentedEntryGeneration = generation
        scope.launch {
            // 外观设置来自 DataStore，首帧是异步的。若先用 [AppearanceSettings] 默认值（浅色）
            // 挂窗，深色 / 自定义配色的用户会先看到一帧浅色胶囊，等设置回来再切成深色，
            // 看起来就是「弹一下白」。先取一次真实外观再建窗，保证第一帧就是最终配色；
            // 读取失败才退回默认值（宁可偶发闪白，也不能因为设置读不出来就唤不出浮窗）。
            // 解析（toSettings）留在 IO：唤起路径上不能拿主线程做反序列化。
            val appearance = try {
                AppearanceSettingsRepository.settings()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                AndroidAgentLogger.warnThrottled("eta_assistant_overlay_appearance_failed") {
                    "Eta assistant overlay appearance load failed: ${error.javaClass.simpleName}"
                }
                AppearanceSettings()
            }
            withContext(Dispatchers.Main.immediate) {
                // 等待期间可能被重复 SHOW 重置或被关闭：过期的一代不再挂窗。
                if (generation != entryGeneration || exitAnimationRequested) return@withContext
                showWindow(appearance)
                if (windowView == null) {
                    stopSelf()
                    return@withContext
                }
                // 语音入口不弹键盘：两者同时出现会把系统 IME 的入场动画和语音条打架。
                if (voiceWake) return@withContext
                showKeyboard()
            }
        }
    }

    /**
     * 唤起方式=语音识别时的入口前置检查。
     *
     * 只查麦克风权限：缺失时提示并返回 false，由调用方退回键盘输入。识别本身由
     * 弹窗里 `Material3ComposerBody` 的听写会话在落座时自动开录（dictationStartRequest 令牌）；
     * 识别方式未配置不再走 toast——听写条会原位给出「去配置」提示（与聊天输入区同一套）。
     */
    private fun startVoiceEntry(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, R.string.assistant_entry_voice_permission_missing, Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    /**
     * 电源键唤起时的触感。系统可能在一轮唤起里回调多次（session 重建 / 重复 SHOW），
     * 500ms 内只震一次，避免连震。
     */
    private fun performWakeHaptic() {
        val now = SystemClock.uptimeMillis()
        if (now - lastWakeHapticAt < WAKE_HAPTIC_DEDUPE_MS) return
        lastWakeHapticAt = now
        AgentHapticFeedback.perform(this, AgentHapticFeedback.Type.ASSISTANT_WAKE)
    }

    private fun showWindow(initialAppearance: AppearanceSettings) {
        if (windowView != null) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val view = createComposeView {
            // 首帧必须直接是用户配色：外观已在挂窗前读取一次，这里只负责后续变更同步。
            val appearance by AppearanceSettingsRepository.settingsFlow()
                .collectAsState(initial = initialAppearance)
            val voiceState by voiceController.state.collectAsState()
            AgentAppTheme(
                appearance = appearance,
                applyInterfaceScale = false,
            ) {
                CompositionLocalProvider(
                    // 系统选择器 / 权限请求要拿到注册表 owner：官方组件会用
                    // `rememberLauncherForActivityResult`，没有 owner 会直接抛异常。
                    LocalActivityResultRegistryOwner provides overlayResultRegistry,
                    // 口述未配置的「去配置」圆钮：跳到主程序语音设置页，浮层随跳转收起。
                    LocalOpenVoiceSettings provides ::openVoiceSettings,
                ) {
                    // 语音会话快照：把浮窗当前的流式状态与最新助手消息同步给
                    // [VoiceModeController]，「通用语音对话」说完后才能读到回复。
                    // 同一份快照也驱动回复自动朗读（ReplyReadAloudController）。
                    LaunchedEffect(uiState.messages, uiState.phase) {
                        val lastAssistant = uiState.messages
                            .filterIsInstance<AgentMessageUi>()
                            .lastOrNull()
                        val snapshot = VoiceChatSnapshot(
                            isStreaming = uiState.phase == EtaVoicePhase.PROCESSING,
                            lastAgentId = lastAssistant?.id,
                            lastAgentText = lastAssistant?.content.orEmpty(),
                            // 浮窗有独立的会话标识：与应用内会话靠门禁互斥，避免两边同时读。
                            conversationId = conversationKey,
                            runId = activeRunId.takeIf { uiState.phase == EtaVoicePhase.PROCESSING },
                        )
                        voiceController.updateChat(snapshot)
                        ReplyReadAloudController.updateChat(applicationContext, snapshot)
                    }
                    EtaVoicePanel(
                        state = uiState,
                        textFieldState = composerTextFieldState,
                        composer = composerState,
                        voiceState = voiceState,
                        dictationStartRequest = dictationStartRequest,
                        dictationStopRequest = dictationStopRequest,
                        pickerYield = pickerYield,
                        onSystemPickerLaunch = ::beginPickerYield,
                        inputFocusRequestKey = inputFocusRequestKey,
                        onScreenContextSelect = ::selectScreenContext,
                        onScreenContextRemove = ::removeScreenContext,
                        onScreenContextPreset = ::submitScreenContextPreset,
                        onPickupFeedback = ::requestPickupFeedback,
                        onSubmit = { text -> submitInput(text) },
                        onStop = ::stopCurrentRun,
                        onClose = ::dismissAndStop,
                        exitRequested = exitAnimationRequested,
                        composerConversationId = conversationKey,
                        onStartVoiceMode = { mode -> voiceController.start(mode) },
                        onStopVoiceMode = { voiceController.stop() },
                        onQuestionDraftChanged = ::updateQuestionDraft,
                        onSubmitQuestionAnswer = ::submitQuestionAnswer,
                    )
                }
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            dimAmount = 0f
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            // 只声明「键盘弹起时不重排窗口」。不要带 STATE_ALWAYS_VISIBLE / STATE_ALWAYS_HIDDEN：
            // 入口窗口在 Compose 输入框拿到焦点前没有 InputConnection，窗口级状态会让系统
            // 先弹一次空键盘再收回，等真正聚焦后又弹一次——就是唤起动画里的键盘闪现。
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            title = "EtaAssistantOverlay"
        }
        runCatching { wm.addView(view, params) }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_add_failed") {
                "Eta assistant overlay addView failed: type=${throwable.javaClass.simpleName}"
            }
            return
        }
        windowManager = wm
        windowView = view
        windowParams = params
        registerSystemBackCallback(view)
        view.requestFocus()
    }

    private fun createComposeView(content: @Composable () -> Unit): ComposeView =
        ComposeView(this).apply {
            // 不额外 setLayerType(LAYER_TYPE_HARDWARE)：窗口本身已带
            // FLAG_HARDWARE_ACCELERATED，Compose 内容也全走 RenderNode；再强制 View 级
            // 硬件层会让全屏透明浮窗多出一块离屏纹理，首次弹出与逐帧重绘都要整层刷新，
            // 是唤入场动画掉帧的一个来源。
            isFocusableInTouchMode = true
            setViewTreeLifecycleOwner(this@EtaAssistantOverlayService)
            setViewTreeSavedStateRegistryOwner(this@EtaAssistantOverlayService)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent(content)
        }

    private fun registerSystemBackCallback(view: View) {
        unregisterSystemBackCallback()
        val dispatcher = view.findOnBackInvokedDispatcher()
        if (dispatcher == null) {
            AndroidAgentLogger.warn("Eta assistant overlay back dispatcher unavailable")
            return
        }
        val callback = OnBackInvokedCallback(::dismissAndStop)
        dispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_OVERLAY,
            callback,
        )
        backInvokedDispatcher = dispatcher
        backInvokedCallback = callback
    }

    private fun unregisterSystemBackCallback() {
        val dispatcher = backInvokedDispatcher
        val callback = backInvokedCallback
        backInvokedDispatcher = null
        backInvokedCallback = null
        if (dispatcher != null && callback != null) {
            dispatcher.unregisterOnBackInvokedCallback(callback)
        }
    }

    private fun showKeyboard(status: EtaVoiceStatus = EtaVoiceStatus.InputRequest) {
        uiState = uiState.copy(
            phase = EtaVoicePhase.READY,
            status = status,
        )
        // 只发焦点请求，键盘由面板在输入框真正拿到焦点后统一唤出（见 EtaVoicePanel）。
        // 在这里直接改窗口 softInputMode 会先于 InputConnection 弹出一次空键盘。
        inputFocusRequestKey++
    }

    /**
     * 屏幕取码结果卡的「识别有误」入口：把反馈提示词预填进输入框，并挂上入口截图。
     *
     * 一次性消费：先清 cardId 与素材，防连点；预填协程用 token 作废迟到的结果。
     * 图片先落盘、文本与键盘最后写：文本出现即接近可发送，不能让图片晚于消息。
     */
    private fun requestPickupFeedback() {
        val material = pickupFeedback ?: return
        if (material.cardId != uiState.pickupFeedbackCardId) return
        val token = ++pickupFeedbackToken
        pickupFeedback = null
        pendingPickupFeedbackPreset = true
        uiState = uiState.copy(pickupFeedbackCardId = null)
        val prompt = getString(
            R.string.voice_pickup_feedback_prompt,
            formatPickupFeedbackResults(
                material.recognizedLines,
                getString(R.string.voice_pickup_feedback_no_code),
            ),
            pickupFeedbackRawText(
                material.rawText,
                getString(R.string.voice_pickup_feedback_raw_none),
            ),
        )
        scope.launch {
            material.screenshotReference?.let { composerState.attachImageAwait(it) }
            withContext(Dispatchers.Main.immediate) {
                if (token != pickupFeedbackToken) return@withContext
                composerTextFieldState.setTextAndPlaceCursorAtEnd(prompt)
                showKeyboard()
            }
        }
    }

    /** 任何一次发送、重新识别或关窗都清掉反馈素材与预设，避免入口/工具选择残留。 */
    private fun clearPickupFeedback() {
        pickupFeedback = null
        pendingPickupFeedbackPreset = false
        pickupFeedbackToken++
        if (uiState.pickupFeedbackCardId != null) {
            uiState = uiState.copy(pickupFeedbackCardId = null)
        }
    }

    private fun submitInput(prompt: String) {
        // 取码反馈预填后的第一次提交强制下发 pickup_rule / pickup_code：
        // 普通渐进加载不保证首轮目录里有它，模型只能绕 tools_search。
        val toolPreset = if (pendingPickupFeedbackPreset) {
            AgentVoiceToolPresets.SCREEN_PICKUP_RULE
        } else {
            ""
        }
        clearPickupFeedback()
        // 生成中：与应用内输入区一致。输入框保持可编辑，尾部按钮回到「发送」，
        // 此时提交的内容作为追加指令（steering）送进当前 run，而不是被丢弃。
        val runId = activeRunId
        if (runId != null) {
            steerInput(runId, prompt.trim())
            return
        }
        val normalized = prompt.trim()
        if (normalized.isBlank()) return
        // 唤起即屏幕上下文：指令提到屏幕（或可视指代 + 内容动作）且入口截图就绪时自动
        // 选中——预览卡弹出即功能触发的可见反馈，消息附带入口截图，首轮模型直接看到屏幕
        // （省一次工具往返）。AgentScreenIntent 只在弹窗链路使用；主程序对话不做该判断
        // （硬边界，用户定稿）。
        if (!uiState.screenContext.selected &&
            uiState.screenContext.phase == EtaScreenContextPhase.AVAILABLE &&
            screenContextAttachment != null &&
            !screenContextAttachmentFromFallback &&
            AgentScreenIntent.matches(normalized)
        ) {
            uiState = uiState.copy(
                screenContext = EtaScreenContextStateReducer.select(
                    state = uiState.screenContext,
                    enabled = true,
                    hasAttachment = true,
                ),
            )
        }
        submitPrompt(normalized, toolPreset = toolPreset)
    }

    /**
     * 生成中追加指令：与应用内输入区同一条路径 —— 附件先落盘，正文与引用按同一套编码随
     * `steerRun` 送给运行中的 run（未落盘的 base64 附件运行时无法识别，会整单退回）。
     *
     * 草稿只在真正送达后才清空：落盘失败 / 未送达时正文与附件原样保留，用户可直接重试。
     */
    private fun steerInput(runId: String, prompt: String) {
        val images = composerState.pendingImages
        val pendingReferences = composerState.pendingFileReferences
        if (prompt.isBlank() && images.isEmpty() && pendingReferences.isEmpty()) return
        val references = pendingReferences.map { it.reference }
        val requestId = UUID.randomUUID().toString()
        scope.launch {
            try {
                // 保持位置、整单退回：落盘失败时不能悄悄把某张图挪到别的位置。
                val staged = images.mapIndexed { index, image ->
                    if (image.isVideo) {
                        val file = java.io.File(image.uri.removePrefix("file://"))
                        if (!file.isFile) return@mapIndexed null
                        chatImageCache.stageFromFile(
                            conversationKey,
                            file,
                            image.cacheDisplayName(index),
                            MAX_AGENT_VIDEO_BYTES,
                        )
                    } else {
                        val bytes = AgentChatImageCache.readBytes(image.uri)
                            ?: AgentChatImageCache.readBytes(image.dataUrl)
                            ?: return@mapIndexed null
                        chatImageCache.stage(conversationKey, bytes, image.cacheDisplayName(index))
                    }
                }
                if (staged.size != images.size || staged.any { it == null }) {
                    withContext(Dispatchers.Main) {
                        toast(getString(R.string.appst_steer_attachment_save_failed))
                    }
                    return@launch
                }
                val stagedReferences = staged.filterNotNull()
                val previews = images.mapIndexed { index, image ->
                    if (image.isVideo) {
                        // 视频另存一张预览图：运行时要的是可解码的缩略图，不是视频本体。
                        val bytes = AgentChatImageCache.readBytes(image.dataUrl)
                        val preview = bytes?.let {
                            chatImageCache.stage(conversationKey, it, "preview-${image.id}.jpg")
                        }
                        preview?.absolutePath ?: image.dataUrl
                    } else {
                        stagedReferences[index].absolutePath
                    }
                }
                val imagesJson = encodeUserMessageImages(
                    previews,
                    stagedReferences.map { it.absolutePath },
                    images.map { it.isVideo },
                    images.map { it.durationMs },
                )
                // 附件描述过大时不能塞进 Binder。
                if (imagesJson.length > 64_000) {
                    withContext(Dispatchers.Main) {
                        toast(getString(R.string.appst_steer_preview_save_failed))
                    }
                    return@launch
                }
                val text = AgentFileReferencePromptCodec.format(prompt, references + stagedReferences)
                    .ifBlank { getString(R.string.appst_steer_attachment_fallback) }
                val sent = runtimeClient.steerRun(runId, text, requestId, imagesJson)
                withContext(Dispatchers.Main) {
                    if (!sent) {
                        toast(getString(R.string.appst_steer_not_delivered))
                        return@withContext
                    }
                    // 只有真正送达才清空草稿：正文若已被继续编辑则保留，附件按 id 精确移除
                    // （中途新加的附件不会被误删）。
                    if (composerTextFieldState.text.toString() == prompt) {
                        composerTextFieldState.setTextAndPlaceCursorAtEnd("")
                    }
                    images.forEach { composerState.removePendingImage(it.id) }
                    pendingReferences.forEach { composerState.removePendingFileReference(it.id) }
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                withContext(Dispatchers.Main) {
                    toast(getString(R.string.appst_steer_failed))
                }
            }
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    /**
     * 预览 data URL 直接作为历史里的媒体引用：它们已经是 provider 可接受的
     * `data:` 地址，不需要再解码原图。非预览地址（本地文件 / content URI）
     * 不能写进历史消息，跳过以免触发 `AgentConversationCodec.userMessage` 的引用校验。
     */
    private fun previewHistoryImages(previews: List<String>): List<AgentModelClient.ModelImage> =
        previews.mapNotNull { reference ->
            val media = reference.startsWith("data:image/", ignoreCase = true) ||
                reference.startsWith("data:video/", ignoreCase = true) ||
                reference.startsWith("http://", ignoreCase = true) ||
                reference.startsWith("https://", ignoreCase = true)
            if (!media) return@mapNotNull null
            AgentModelClient.ModelImage(
                reference = reference,
                mimeType = if (reference.startsWith("data:video/", ignoreCase = true)) "video/mp4"
                else "image/jpeg",
                bytes = reference.length,
            )
        }

    private fun submitPrompt(prompt: String, toolPreset: String = "") {
        clearPickupFeedback()
        val normalized = prompt.trim()
        if (normalized.isBlank() || activeRunId != null) return
        val attachment = screenContextAttachment.takeIf { uiState.screenContext.selected }
        // 前置判断没有附图时，唤醒截图不丢：落一份缓存文件随请求交给 Runtime，
        // 模型若发现需要看屏幕，可调用 view_entry_screenshot 取回这张已备好的截图，
        // 不必重新截屏（正则漏判的兜底）。
        val fallbackScreenImage = screenContextAttachment
            ?.takeIf { attachment == null }
            ?.image
        // 待发附件先在 Main 快照，真正编码放到 runJob 的 IO 线程：附件要从原始引用重编码成
        // 「尽量无损」档，不能在主线程上解码大图。屏幕上下文图片本就是原生无损档，原样使用。
        val pendingForRun = composerState.pendingImages
        val supportsVideo = composerState.selectedModel?.supportsVideo == true
        val previewImages = attachment?.let { listOf(it.previewDataUrl) }.orEmpty() +
            pendingForRun.map { it.dataUrl }
        // 文件 / 文件夹引用按应用内同一编码写进用户消息（正文 + 引用信封）。
        val fileReferences = composerState.pendingFileReferences.map { it.reference }
        val runtimePrompt = AgentFileReferencePromptCodec.format(normalized, fileReferences)
        screenContextAttachment = null
        composerTextFieldState.setTextAndPlaceCursorAtEnd("")
        composerState.clearAttachments()
        activeRunId = UUID.randomUUID().toString()
        val runId = activeRunId ?: return
        // 写前历史：停止发生在第一轮模型响应之前时，终态 transcript 为空；这条用户轮
        // 若不在这里落下，下一轮请求就完全看不到它。图片用预览 data URL 兜底，
        // 协程真正物化附件后会在开跑前升级成与请求一致的版本。
        pendingUserTurn = PendingUserTurn(
            runId = runId,
            text = runtimePrompt,
            images = previewHistoryImages(previewImages),
        )
        uiState = uiState.copy(
            phase = EtaVoicePhase.PROCESSING,
            status = EtaVoiceStatus.Reasoning,
            screenContext = EtaScreenContextStateReducer.consume(),
            messages = uiState.messages + UserMessageUi(
                id = "user-$runId",
                content = runtimePrompt,
                images = previewImages,
            ),
        )
        updateSoftInput(visible = false)
        // 本次运行使用独立作用域：关闭浮窗后 Service 的 scope 会被取消，但对话必须继续。
        val runScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        this.runScope = runScope
        val job = runScope.launch {
            // 屏幕上下文图片在前，用户附件图片 / 视频在后，与应用内发送路径的顺序一致。
            val runImages = attachment?.let { listOf(it.image) }.orEmpty() +
                withContext(Dispatchers.IO) {
                    pendingForRun.map { it.toRequestModelImage(this@EtaAssistantOverlayService, supportsVideo) }
                }
            // 兜底截图落盘到缓存目录：run 期间由 Runtime 的 view_entry_screenshot 读取；
            // 不随本次协程结束删除（浮窗关闭后 run 可能仍在 Runtime 里继续），改按
            // ENTRY_SCREEN_FILE_TTL_MS 在下次写入时清理过期文件。
            val fallbackScreenFile = withContext(Dispatchers.IO) {
                fallbackScreenImage?.let { image ->
                    runCatching {
                        val bytes = AgentChatImageCache.readBytes(image.reference)
                            ?: return@runCatching null
                        val directory = java.io.File(cacheDir, ENTRY_SCREEN_CACHE_DIR).apply { mkdirs() }
                        val cutoff = System.currentTimeMillis() - ENTRY_SCREEN_FILE_TTL_MS
                        directory.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
                        java.io.File(directory, "$runId.bin").apply { writeBytes(bytes) }
                    }.getOrNull()
                }
            }
            // 输入区携带的模型 / 助手 / 思考档位 / 工具开关 → 运行时配置；
            // 取不到（理论上不会）时退回默认配置。
            val baseConfig = composerState.buildRunConfig() ?: AgentModelClient.loadConfig()
            // 端侧 OCR 先提字是可选项：默认翻译仍走视觉识别模型，只有用户在
            // 「端侧 OCR 模型 → 图片翻译优先用本地 OCR」开启时才先本地读字；
            // 「整理屏幕内容」同理，本地文字不足时按场景回退（翻译回退视觉识别模型 /
            // 整理回退原截图）。
            val localOcrScene = when (toolPreset) {
                AgentVoiceToolPresets.SCREEN_TRANSLATE -> TraditionalOcrScene.TRANSLATE
                AgentVoiceToolPresets.SCREEN_ORGANIZE -> TraditionalOcrScene.ORGANIZE
                else -> null
            }
            val localScreenText = if (localOcrScene != null && runImages.isNotEmpty() &&
                TraditionalOcrSettings.isEnabledFor(applicationContext, localOcrScene)
            ) {
                runImages.mapNotNull { image ->
                    runCatching {
                        TraditionalOcrTextRecognizer.recognizeReference(
                            context = applicationContext,
                            reference = image.reference,
                            // 唤醒阶段可能已对同一帧跑过 Pass1：直接接上省一次全图推理。
                            existingPass1 = EtaScreenWakeOcrCache.take(image.reference)?.pass1,
                        )
                    }.getOrNull()?.takeIf { it.isNotBlank() }
                }.joinToString("\n\n").ifBlank { null }
            } else {
                null
            }
            val localMinChars = when (localOcrScene) {
                TraditionalOcrScene.TRANSLATE -> TRANSLATE_LOCAL_OCR_MIN_CHARS
                TraditionalOcrScene.ORGANIZE -> ORGANIZE_LOCAL_OCR_MIN_CHARS
                else -> Int.MAX_VALUE
            }
            // 「翻译屏幕」改走专用翻译模型：Index-Translate 这类端到端翻译模型可直接吃
            // 截图、直接吐译文，省掉工具往返。取不到翻译模型时保持原配置不变。
            val config = if (toolPreset == AgentVoiceToolPresets.SCREEN_TRANSLATE) {
                // resolveForTranslation 同时对齐重连策略并把模型按「支持视觉」处理：
                // 端点的 vision:false 不可信，截图必须原样进入翻译模型。
                ModelFeaturePreferences.selection(ModelFeature.TRANSLATE).resolveForTranslation(baseConfig)
                    ?.let { translate ->
                        // 只换「模型」这一层：助手身份与工具开关仍随本次入口配置。
                        translate.copy(
                            assistantId = baseConfig.assistantId,
                            terminalTools = baseConfig.terminalTools,
                            browserTools = baseConfig.browserTools,
                            screenTools = baseConfig.screenTools,
                            deviceTools = baseConfig.deviceTools,
                            personalTools = baseConfig.personalTools,
                        )
                    }
            } else {
                null
            } ?: baseConfig
            // 本地 OCR 文字够用时直接采用；翻译场景本地不足才回退已配置的视觉识别模型。
            val translatedScreenText = localScreenText?.takeIf { it.length >= localMinChars }
                ?: if (toolPreset == AgentVoiceToolPresets.SCREEN_TRANSLATE && runImages.isNotEmpty()) {
                    ModelFeaturePreferences.selection(ModelFeature.TRANSLATE_VISION)
                        .resolveTranscription(baseConfig)
                        ?.let { vision ->
                            runImages.mapNotNull { image ->
                                runCatching {
                                    AgentImageTranscription.transcribe(
                                        config = vision,
                                        imageReference = image.reference,
                                        controller = AgentRunController(),
                                        sessionId = conversationKey,
                                    )
                                }.getOrNull()?.takeIf { it.isNotBlank() }
                            }.joinToString("\n\n").ifBlank { null }
                        }
                } else {
                    null
                }
            val runPrompt = translatedScreenText
                ?.let { "$runtimePrompt\n\n[屏幕文字]\n$it" }
                ?: runtimePrompt
            val runImagesToSend = if (translatedScreenText != null) emptyList() else runImages
            // 附件已按「尽量无损」档物化：把写前兜底的预览版升级成与本次请求一致的
            // 用户轮。视频引用是本地文件路径，不能写进历史消息，按引用能力过滤掉。
            // 只升级仍属于本轮的兜底：停止后可能已被并入历史，不能把旧轮盖到新轮上。
            if (pendingUserTurn?.runId == runId) {
                pendingUserTurn = PendingUserTurn(
                    runId = runId,
                    text = runPrompt,
                    images = runImagesToSend.filter { image ->
                        image.reference.startsWith("data:", ignoreCase = true) ||
                            image.reference.startsWith("http://", ignoreCase = true) ||
                            image.reference.startsWith("https://", ignoreCase = true)
                    },
                )
            }
            val payload = AgentExternalArchivePayload(
                userText = runtimePrompt,
                conversationKey = conversationKey,
                title = normalized.take(40),
                // 归档会话回放时靠这两个字段还原本次 run 的思考档位；缺了会回退到
                // 全局布尔推导的 legacy 默认档，把 HIGH/LOW 等具体档位显示错。
                thinkingEnabled = config.thinkingEnabled,
                reasoningEffort = config.effectiveReasoningEffort,
            )
            // 关闭浮窗后要把这一单交给主程序：先备好交接信息（runId + 首轮输入 + 展示档位），
            // 终态时清掉，避免把已完成的单当成「还在跑」交给应用内。
            activeRunHandoff = AgentLiveRunHandoff.Notice(
                runId = runId,
                source = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
                payload = payload,
                userImagePreviews = previewImages,
                createdAt = System.currentTimeMillis(),
            )
            val result = runtimeClient.run(
                request = AgentRuntimeWire.RunRequest(
                    runId = runId,
                    // 与应用内请求对齐：同一套 turn/session 标识、助手、历史状态与上下文计量。
                    // 语音没有云端回执，calibratedInputTokens 保持 null，等价于应用内「无回执」
                    // 分支；allowUnmeasuredContextSend 同样按该分支置 true。
                    turnId = runId,
                    assistantId = config.assistantId,
                    prompt = runPrompt,
                    config = config,
                    images = runImagesToSend,
                    history = conversationHistory,
                    historyAlreadyCompacted = true,
                    modelSessionId = conversationKey,
                    allowUnmeasuredContextSend = true,
                    // 空串 = 普通对话；快捷功能预设由 Runtime 选择目录构建策略。
                    toolPreset = toolPreset,
                    // 前置判断未附图的唤醒截图：交给 Runtime 的按需工具取用。
                    entryScreenImagePath = fallbackScreenFile?.absolutePath.orEmpty(),
                    handoff = AgentRuntimeWire.EntryHandoff(
                        id = "$conversationKey:$runId",
                        source = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
                        payload = payload.toJson(),
                        dismissEntrySurfaceOnForegroundOperation = true,
                    ),
                ),
                onEvent = { event -> handleRuntimeEvent(runId, event) },
            )
            val shouldStopAfterResult = withContext(Dispatchers.Main.immediate) {
                if (activeRunId != runId) return@withContext false
                activeRunId = null
                runJob = null
                // 已在浮窗里跑完：没有可交接的实时流了，结果由归档进应用内历史。
                if (activeRunHandoff?.runId == runId) activeRunHandoff = null
                // 无论成功还是失败，本轮用户输入都要并入历史：停止 / 失败后用户接着
                // 发下一条时，模型仍能看到上一轮说过什么、带了什么附件。
                commitPendingUserTurn(runId, result.transcript)
                if (result.ok) {
                    uiState = uiState.copy(
                        phase = EtaVoicePhase.READY,
                        status = EtaVoiceStatus.Completed,
                        messages = finishRunMessages(runId, result),
                    )
                } else {
                    uiState = uiState.copy(
                        phase = EtaVoicePhase.ERROR,
                        status = EtaVoiceStatus.Failed(null),
                        messages = finishRunMessages(runId, result),
                    )
                }
                if (!hiddenForForegroundOperation) {
                    updateSoftInput(visible = false)
                }
                hiddenForForegroundOperation
            }
            runtimeClient.ackResult(runId)
            if (shouldStopAfterResult) {
                withContext(Dispatchers.Main.immediate) {
                    if (activeRunId == null) {
                        removeWindow()
                        stopSelf()
                    }
                }
            }
        }
        runJob = job
        job.invokeOnCompletion {
            // 运行结束（无论浮窗是否已经关闭）都回收本次运行独占的作用域。
            if (this@EtaAssistantOverlayService.runScope === runScope) {
                this@EtaAssistantOverlayService.runScope = null
            }
            runScope.cancel()
        }
    }

    private fun updateQuestionDraft(conversationId: String, questionId: String, draft: AgentQuestionAnswer) {
        val question = uiState.messages.filterIsInstance<AgentQuestionMessageUi>().singleOrNull {
            it.request.conversationId == conversationId && it.request.questionId == questionId
        } ?: return
        if (question.request.runId != activeRunId || question.status != AgentQuestionStatus.Waiting || question.submitting) return
        val kind = when {
            draft.kind == "option" -> "option"
            draft.kind == "other" && question.request.allowOther -> "other"
            draft.kind == "delegate" && question.request.allowDelegation -> "delegate"
            else -> return
        }
        val updated = question.copy(answerKind = kind,
            selectedOptionId = draft.optionId?.takeIf { id -> question.request.options.any { it.id == id } },
            otherText = draft.otherText.take(2000), note = if (question.request.allowNote) draft.note.take(2000) else "", error = null)
        uiState = uiState.copy(messages = uiState.messages.map { if (it.id == question.id) updated else it })
    }

    private fun submitQuestionAnswer(conversationId: String, questionId: String) {
        val question = uiState.messages.filterIsInstance<AgentQuestionMessageUi>().singleOrNull {
            it.request.conversationId == conversationId && it.request.questionId == questionId
        } ?: return
        if (question.request.runId != activeRunId || question.status != AgentQuestionStatus.Waiting || question.submitting) return
        val answer = AgentQuestionProjection.draftAnswer(question)
        val validation = AgentQuestionCodec.validateAnswer(question.request, answer)
        if (!validation.accepted) {
            uiState = uiState.copy(messages = uiState.messages.map {
                if (it.id == question.id) question.copy(error = validation.message.ifBlank { validation.code }) else it
            })
            return
        }
        uiState = uiState.copy(messages = uiState.messages.map {
            if (it.id == question.id) question.copy(submitting = true, error = null) else it
        })
        scope.launch(Dispatchers.Main.immediate) {
            val owner = question.request
            val receipt = withContext(Dispatchers.IO) { runtimeClient.submitQuestionAnswer(
                owner.conversationId, owner.runId, owner.questionId, owner.toolCallId, answer) }
            uiState = uiState.copy(messages = uiState.messages.map { m -> if (m is AgentQuestionMessageUi &&
                AgentQuestionProjection.sameOwner(m.request, owner)) AgentQuestionProjection.acknowledged(m, answer, receipt) else m })
            if (receipt.accepted) kotlinx.coroutines.delay(1_000)
            // Terminal projection can close the card before the ACK; still query its exact
            // owner once unless already Answered. The read corrects missed answers, not liveness.
            if (AgentQuestionProjection.needsAuthoritativeQuery(uiState.messages, owner)) {
                val snapshot = withContext(Dispatchers.IO) { runtimeClient.queryQuestion(owner.conversationId,
                    owner.runId, owner.questionId, owner.toolCallId) }
                uiState = uiState.copy(messages = AgentQuestionProjection.reconcileMessages(
                    uiState.messages, owner, snapshot))
            }
        }
    }

    private fun handleRuntimeEvent(runId: String, event: AgentEvent) {
        scope.launch(Dispatchers.Main.immediate) {
            if (activeRunId != runId) return@launch
            if (AgentOverlayVisibilityPolicy.shouldDismissEntrySurfaceFor(event)) {
                hideForForegroundOperation()
            }
            uiState = projectRuntimeEvent(runId, event, uiState)
        }
    }

    private fun projectRuntimeEvent(
        runId: String,
        event: AgentEvent,
        state: EtaVoiceUiState,
    ): EtaVoiceUiState {
        var messages = state.messages
        var status = state.status
        var phase = state.phase
        when (event) {
            // 派发落定与语音表面无关：语音入口不经调度，忽略即可。
            is AgentEvent.DispatchCreated -> Unit
            is AgentEvent.QuestionRequested -> {
                messages = runMessageProjector.requestQuestion(event.request.conversationId, runId, event, messages)
                status = EtaVoiceStatus.WaitingForAnswer
                updateSoftInput(visible = true)
            }
            is AgentEvent.QuestionResolved -> {
                val owner = messages.filterIsInstance<AgentQuestionMessageUi>().singleOrNull {
                    it.request.runId == runId && it.request.questionId == event.questionId
                }?.request?.conversationId
                if (owner != null) messages = runMessageProjector.resolveQuestion(owner, runId, event, messages)
                status = EtaVoiceStatus.Reasoning
            }
            is AgentEvent.AssistantBlockStart -> {
                messages = runMessageProjector.startAssistantBlock(runId, event, messages)
            }

            is AgentEvent.AssistantBlockDelta -> {
                messages = when (event.kind) {
                    AgentEvent.AssistantBlockKind.TEXT ->
                        runMessageProjector.appendTextDelta(
                            runId,
                            event.round,
                            event.index,
                            event.delta,
                            messages,
                        )

                    AgentEvent.AssistantBlockKind.THINKING ->
                        runMessageProjector.appendReasoningDelta(
                            runId,
                            event.round,
                            event.index,
                            event.delta,
                            messages,
                        )

                    AgentEvent.AssistantBlockKind.TOOL_CALL -> messages
                }
            }

            is AgentEvent.AssistantBlockEnd -> {
                messages = when (event.kind) {
                    AgentEvent.AssistantBlockKind.TEXT ->
                        runMessageProjector.finalizeTextBlock(
                            runId,
                            event.round,
                            event.index,
                            event.replacementContent,
                            messages,
                        )

                    AgentEvent.AssistantBlockKind.THINKING ->
                        runMessageProjector.finalizeThinkingBlock(
                            runId,
                            event.round,
                            event.index,
                            event.replacementContent,
                            messages,
                        )

                    AgentEvent.AssistantBlockKind.TOOL_CALL -> messages
                }
            }

            is AgentEvent.UsageReceived -> {
                if (!event.projected) {
                    val assistantPrefix = "assistant-$runId-${event.round}"
                    val usage = TokenUsageUi(
                        contextTokens = event.usage.contextTokens,
                        inputTokens = event.usage.inputTokens,
                        outputTokens = event.usage.outputTokens,
                        reasoningTokens = event.usage.reasoningTokens,
                        cachedTokens = event.usage.cachedTokens,
                    )
                    val targetIndex = messages.indexOfLast { message ->
                        message is AgentMessageUi &&
                            (message.id == assistantPrefix || message.id.startsWith("$assistantPrefix-"))
                    }
                    messages = messages.mapIndexed { index, message ->
                        if (index == targetIndex && message is AgentMessageUi) {
                            message.copy(usage = usage)
                        } else {
                            message
                        }
                    }
                }
            }

            is AgentEvent.UserSupplementReceived -> {
                val id = "user-$runId-supplement-${event.index}"
                if (messages.none { it.id == id }) {
                    messages = messages + UserMessageUi(id = id, content = event.text)
                }
            }

            is AgentEvent.ToolStarted -> {
                status = EtaVoiceStatus.RunningTool(event.name)
                messages = runMessageProjector.startTool(
                    runId,
                    event,
                    runMessageProjector.finalizeTextRound(
                        runId,
                        event.round,
                        runMessageProjector.finalizeThinkingRound(runId, event.round, messages),
                    ),
                )
            }

            is AgentEvent.ToolFinished -> {
                messages = runMessageProjector.finishTool(runId, event, messages)
            }

            is AgentEvent.HostedToolStarted -> {
                status = EtaVoiceStatus.RunningTool(event.name)
                messages = runMessageProjector.startHostedTool(
                    runId,
                    event,
                    runMessageProjector.finalizeTextRound(
                        runId,
                        event.round,
                        runMessageProjector.finalizeThinkingRound(runId, event.round, messages),
                    ),
                )
            }

            is AgentEvent.HostedToolFinished -> {
                messages = runMessageProjector.finishHostedTool(runId, event, messages)
            }

            is AgentEvent.ErrorReconnectChanged -> {
                messages = runMessageProjector.reconnectChanged(runId, event, messages)
                status = EtaVoiceStatus.Reasoning
            }

            is AgentEvent.RunFailed -> {
                phase = EtaVoicePhase.ERROR
                status = EtaVoiceStatus.Failed(null)
                messages = runMessageProjector.terminalFailure(runId, event.reason,
                    runMessageProjector.failRunningTools(event.reason,
                        runMessageProjector.finalizeText(runId,
                            runMessageProjector.finalizeThinking(runId, messages))))
            }

            is AgentEvent.AssistantReceived -> {
                if (event.reasoningContent.isNotBlank()) {
                    messages = runMessageProjector.ensureCompletedThinking(
                        runId = runId,
                        round = event.round,
                        content = event.reasoningContent,
                        messages = messages,
                    )
                }
            }

            is AgentEvent.RunFinished -> {
                messages = runMessageProjector.finalizeText(
                    runId,
                    runMessageProjector.finalizeThinking(runId, messages),
                )
            }

            is AgentEvent.ModelRetryScheduled -> {
                messages = runMessageProjector.scheduleModelRetry(runId, event, messages)
                status = EtaVoiceStatus.Reasoning
            }
            is AgentEvent.ProviderRequestStarted -> status = EtaVoiceStatus.Reasoning
            is AgentEvent.ChildContextUpdated,
            is AgentEvent.GuiControlChanged,
            is AgentEvent.DecisionFallback,
            is AgentEvent.RunStarted,
            is AgentEvent.ProviderResponseStarted,
            is AgentEvent.ToolImagesAttached,
            is AgentEvent.RoundStarted,
            is AgentEvent.AutoCompactWaiting,
            is AgentEvent.ContextCompactionStarted,
            is AgentEvent.ContextCompacted,
            -> Unit
        }
        return state.copy(messages = messages, phase = phase, status = status)
    }

    private fun finishRunMessages(
        runId: String,
        result: AgentRuntimeWire.RunResult,
    ): List<AgentChatMessageUi> {
        var messages = runMessageProjector.finalizeText(
            runId,
            runMessageProjector.finalizeThinking(runId, uiState.messages),
        )
        if (!result.ok) {
            messages = runMessageProjector.failRunningTools(
                result.error ?: SYNTHETIC_RUNTIME_FAILED,
                messages,
            )
        }
        if (!result.ok) {
            messages = if (result.error == LEGACY_STOPPED_ERROR) {
                runMessageProjector.runStopped(runId, messages) +
                    SystemNoticeMessageUi("interrupted-$runId", SystemNoticeCode.Stopped)
            } else runMessageProjector.terminalFailure(runId,
                result.error ?: SYNTHETIC_RUNTIME_FAILED, messages)
            runMessageProjector.clearRun(runId)
            return messages
        }
        val notice = when {
            result.ok && result.content.isBlank() -> SystemNoticeCode.EmptyResult
            !result.ok && result.error == LEGACY_STOPPED_ERROR -> SystemNoticeCode.Stopped
            !result.ok -> SystemNoticeCode.RuntimeFailed
            else -> null
        }
        val lastAssistantIndex = AgentRunMessageProjector.resultTargetIndex(runId, messages)
        val resultTail = AgentRunMessageProjector.completedResultTail(runId, messages, lastAssistantIndex, result.content)
        messages = if (lastAssistantIndex >= 0) {
            val targetRound = (messages[lastAssistantIndex] as AgentMessageUi).id
                .assistantRound(runId)
            val sameRoundBlocks = targetRound?.let { round ->
                messages.count { message ->
                    message is AgentMessageUi && message.id.assistantRound(runId) == round
                }
            } ?: 0
            messages.mapIndexed { index, message ->
                if (index == lastAssistantIndex && message is AgentMessageUi) {
                    if (notice == null) {
                        message.copy(
                            content = if (sameRoundBlocks <= 1) {
                                resultTail
                            } else {
                                message.content.ifBlank { resultTail }
                            },
                            isStreaming = false,
                            renderMarkdown = true,
                        )
                    } else {
                        SystemNoticeMessageUi(
                            id = message.id,
                            code = notice,
                            detail = result.error.takeIf { notice == SystemNoticeCode.RuntimeFailed },
                        )
                    }
                } else {
                    message
                }
            }
        } else {
            if (notice == null) {
                messages + AgentMessageUi(
                    id = AgentRunMessageProjector.resultFallbackId(runId, messages),
                    content = resultTail,
                    isStreaming = false,
                    renderMarkdown = true,
                )
            } else {
                messages + SystemNoticeMessageUi(
                    id = AgentRunMessageProjector.resultFallbackId(runId, messages),
                    code = notice,
                    detail = result.error.takeIf { notice == SystemNoticeCode.RuntimeFailed },
                )
            }
        }
        messages = runMessageProjector.finalizeRun(runId, messages)
        runMessageProjector.clearRun(runId)
        return messages
    }

    private fun String.assistantRound(runId: String): Int? {
        val prefix = "assistant-$runId-"
        return removePrefix(prefix)
            .takeIf { it != this }
            ?.substringBefore('-')
            ?.toIntOrNull()
    }

    /**
     * 把本轮已提交的用户轮并入 [conversationHistory]（可附终态 transcript）。
     * 只在成功时并入会让「停止 / 失败后的下一轮」读不到刚发出的消息。
     */
    private fun commitPendingUserTurn(
        runId: String,
        transcript: List<AgentModelClient.ConversationMessage> = emptyList(),
    ) {
        val pending = pendingUserTurn?.takeIf { it.runId == runId } ?: return
        pendingUserTurn = null
        val base = conversationHistory + pending.message() + transcript
        conversationHistory = base + missingSteerSupplementTurns(runId, base)
    }

    /**
     * 追加指令（steer）已送达时气泡立刻出现，但历史只靠终态 transcript 写入。
     * 浮窗在用户停止时直接取消 run、丢弃终态，失败路径也可能没有这句指令；
     * 这里按轮次把历史里缺失的追加补上，已随 transcript 落地的同文条目不重复。
     */
    private fun missingSteerSupplementTurns(
        runId: String,
        history: List<AgentModelClient.ConversationMessage>,
    ): List<AgentModelClient.ConversationMessage> {
        val supplements = uiState.messages.filterIsInstance<UserMessageUi>()
            // 与 AgentAppState 同一条约束：只补真正的 steer，占位类气泡（resume）入历史时没有被包裹。
            .filter { it.id.startsWith("user-$runId-supplement-") && !it.isResumeAfterCompress() }
        if (supplements.isEmpty()) return emptyList()
        val known = history
            .filter { it.role.equals("user", ignoreCase = true) && it.turnId == runId }
            .mapTo(mutableSetOf()) { AgentConversationCodec.textContent(it).trim() }
        return supplements.mapNotNull { user ->
            val wrapped = AgentContextCompactor.steeringUserContent(user.content).trim()
            if (wrapped in known) return@mapNotNull null
            known += wrapped
            AgentModelClient.buildUserHistoryMessage(
                text = wrapped,
                images = previewHistoryImages(user.images),
            ).copy(turnId = runId)
        }
    }

    private fun stopCurrentRun() {
        val runId = activeRunId
        if (runId != null) {
            activeRunId = null
            requestRuntimeCancellation(runId)
            runJob?.cancel()
            runJob = null
            runScope?.cancel()
            runScope = null
            // 停止发生在第一轮响应之前时 transcript 为空：先把已发出的用户轮写进历史，
            // 否则用户紧接着发下一条，模型会当成上一句从没说过。
            commitPendingUserTurn(runId)
            uiState = uiState.copy(
                phase = EtaVoicePhase.READY,
                status = EtaVoiceStatus.Stopped,
                messages = runMessageProjector.runStopped(runId,
                    runMessageProjector.failRunningTools(SYNTHETIC_STOPPED, uiState.messages)),
            )
            uiState = uiState.copy(messages = runMessageProjector.finalizeRun(runId, uiState.messages))
            runMessageProjector.clearRun(runId)
            updateSoftInput(visible = true)
            inputFocusRequestKey++
        } else {
            dismissAndStop()
        }
    }

    private fun requestRuntimeCancellation(runId: String) {
        runCatching {
            cancellationExecutor.execute { runtimeClient.cancelRun(runId) }
        }
    }

    /**
     * 显式显示 / 隐藏输入法，不再改写窗口的 `softInputMode`。
     *
     * 窗口级 `STATE_ALWAYS_VISIBLE` 会在 Compose 输入框还没有 InputConnection 时先弹一次
     * 键盘，系统随后发现没有输入目标又收回，造成唤起动画里的「键盘闪现」。入口的键盘
     * 统一由 [EtaVoicePanel] 在聚焦后唤出；这里只服务生成中 / 结束后 / 提问卡片这些
     * 窗口已经存在、焦点已建立的场景。
     */
    private fun updateSoftInput(visible: Boolean) {
        val view = windowView ?: return
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        val controller = ViewCompat.getWindowInsetsController(view)
        if (visible) {
            imm?.showSoftInput(view.findFocus() ?: view, 0)
            controller?.show(WindowInsetsCompat.Type.ime())
        } else {
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
            controller?.hide(WindowInsetsCompat.Type.ime())
        }
    }

    /**
     * 选择器让位：附件/权限的跳板把系统选择器 Activity 打到浮窗之下，而浮窗是全屏
     * TYPE_APPLICATION_OVERLAY——不处理的话选择器永远被盖住，点它等于点浮窗空白处
     * （误关弹窗）。这里让浮窗**隐身且整窗放行触摸**：内容 alpha 归零（组合保持存活，
     * launcher 注册不丢、结果回灌管线完好）+ FLAG_NOT_TOUCHABLE（触摸穿透到选择器）。
     *
     * 不走拆窗让位（hideForForegroundOperation）：拆窗即销毁组合、注销结果注册，
     * 选择结果会无人接收。会话结束由跳板 [EtaAssistantOverlayPickerBridge.sessionEndListener]
     * 信号触发恢复；唤醒（[showEntry]）也兜底复位。
     */
    private fun beginPickerYield() {
        if (pickerYield) return
        pickerYield = true
        setWindowTouchable(false)
        EtaAssistantOverlayPickerBridge.sessionEndListener = ::endPickerYield
    }

    /** 从选择器让位态恢复（幂等）：恢复可视与触摸，摘除会话结束信号。 */
    private fun endPickerYield() {
        if (!pickerYield) return
        pickerYield = false
        setWindowTouchable(true)
        EtaAssistantOverlayPickerBridge.sessionEndListener = null
    }

    /** 整窗触摸放行开关：让位时加 FLAG_NOT_TOUCHABLE，恢复时去除。 */
    private fun setWindowTouchable(touchable: Boolean) {
        val view = windowView ?: return
        val params = windowParams ?: return
        params.flags = if (touchable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        runCatching { windowManager?.updateViewLayout(view, params) }
    }

    private fun selectScreenContext() {
        uiState = uiState.copy(
            screenContext = EtaScreenContextStateReducer.select(
                state = uiState.screenContext,
                enabled = activeRunId == null,
                hasAttachment = screenContextAttachment != null,
            ),
        )
    }

    /**
     * 屏幕快捷预设：一次点击就等于「带上当前屏幕截图 + 发送这句预设」，
     * 省掉先点「添加当前屏幕」再打字的两步。
     *
     * 预设 chip 在屏幕未采好时是禁用的；这里再兜一次底，避免竞态下不带图就把
     * 「翻译当前屏幕」这类指令发出去。
     */
    private fun submitScreenContextPreset(preset: ScreenContextPreset) {
        if (activeRunId != null) return
        if (uiState.screenContext.phase != EtaScreenContextPhase.AVAILABLE ||
            screenContextAttachment == null
        ) {
            toast(getString(R.string.voice_screen_unavailable))
            return
        }
        // 语音模式里预设同样常驻：先退出语音（含听写与播报），再把这句话连同屏幕截图发出去，
        // 否则麦克风 / 播报会和这一轮 run 抢同一段音频。
        voiceController.stop()
        // 听写是 composer 内部的另一条会话，VoiceModeController.stop 不覆盖它；
        // 令牌 ++ 让听写条原地收声（× 语义丢弃转写），pickup 预设的 OCR 等待窗口
        // 内麦克风不再占用。对全部预设生效：点 chip 即放弃口述。
        dictationStopRequest++
        // submitPrompt 按 selected 决定是否带图；预设本身就是带屏幕提问，直接选中再发。
        uiState = uiState.copy(
            screenContext = uiState.screenContext.copy(selected = true),
        )
        // 记一次点击：用于「无上下文命中」时的低频换位（EtaScreenPresetUsage）与表外应用的
        // 包名关联学习（EtaScreenPresetAffinity）。落盘一律走 IO，不能落在点击的首帧上。
        scope.launch(Dispatchers.IO) {
            // 优先用唤醒那一帧记下的应用：截图属于它，学习也应记在它名下。
            // 排序关闭时没有采集（设置页承诺不读屏幕内容），才退回窗口枚举取当前应用；
            // 不能用 rootInActiveWindow——点击发生在 Eta 浮窗上，它只会返回 Eta 自己。
            val foregroundPackage = (
                entryForegroundPackage
                    ?: runCatching {
                        AgentAccessibilityService.current()?.foregroundApplicationPackageName()
                    }.getOrNull()
                )?.takeIf { it != applicationContext.packageName }
            // 敏感页上的点击不参与任何学习：那里的行为最能暴露用户私事，
            // 记下来既无助于排序，也不该留下痕迹。密码框判定沿用唤醒时的那一帧。
            if (EtaScreenPresetAffinity.isSensitiveScreen(
                    packageName = foregroundPackage,
                    hasPasswordField = entryHasPasswordField,
                )
            ) {
                return@launch
            }
            runCatching { EtaScreenPresetUsage.record(applicationContext, preset) }
            runCatching {
                EtaScreenPresetAffinity.record(applicationContext, foregroundPackage, preset)
            }
        }
        if (preset == ScreenContextPreset.PICKUP_CODE) {
            submitPickupPresetWithLocalOcr()
            return
        }
        submitPrompt(getString(preset.promptRes), toolPreset = preset.toolPreset)
    }

    /**
     * 「记取码」预设入口：按「纯本地识别」开关二分。
     * - 开（澎湃记同口径）：本地 OCR → 去重入库 → 提醒 → 对话流工具卡收尾，零模型往返；
     * - 关（默认）：本地 OCR 命中时把结构化结果注入 prompt——模型只需调 `pickup_code`
     *   落库，零视觉往返；超时或未命中则按原 prompt 提交，由模型看截图兜底。
     * 注入模式下 OCR 全程不落任何数据，保存动作只经 Agent 工具发生。
     */
    private fun submitPickupPresetWithLocalOcr() {
        val attachment = screenContextAttachment ?: return
        PickupCodeSettings.ensureLoaded(applicationContext)
        if (PickupCodeSettings.localOcrOnly) {
            // 纯本地识别是严格离线链路：端侧 OCR 被关闭时没有模型可回退，直接给出明确失败卡。
            if (!TraditionalOcrSettings.isEnabledFor(applicationContext, TraditionalOcrScene.PICKUP_CODE)) {
                submitPickupPresetOcrDisabled()
                return
            }
            submitPickupPresetPureLocal(attachment)
            return
        }
        val basePrompt = getString(R.string.voice_screen_preset_pickup_prompt)
        scope.launch {
            // 唤醒时已对同一帧跑过 Pass1（见 settlePresetRanking），这里直接接上，
            // 省掉一次全图推理；缓存未命中（识别超时 / 关闭排序）时退回自行识别。
            val cachedPass1 = EtaScreenWakeOcrCache.take(attachment.image.reference)?.pass1
            // 有界等待：首帧冷启动含模型加载也封顶 [PICKUP_OCR_TIMEOUT_MS]，超时走视觉兜底。
            // withTimeoutOrNull 超时返回 null → orEmpty 归一为空列表。
            val localResult = withTimeoutOrNull(PICKUP_OCR_TIMEOUT_MS) {
                runCatching {
                    PickupCodeExtractor.fromScreenContextReference(
                        applicationContext,
                        attachment.image.reference,
                        existingPass1 = cachedPass1,
                    )
                }.onFailure {
                    AndroidAgentLogger.warn(
                        "Eta pickup preset local OCR failed: type=${it.javaClass.simpleName}",
                    )
                }.getOrNull().orEmpty()
            }.orEmpty()
            val prompt = if (localResult.isEmpty()) {
                basePrompt
            } else {
                buildString {
                    append(basePrompt)
                    append("\n\n")
                    append(getString(R.string.voice_screen_preset_pickup_local_result))
                    localResult.forEach { draft ->
                        append("\n- ")
                        append(draft.code)
                        append("（类型：${draft.orderType}")
                        draft.brandName?.takeIf { it.isNotBlank() }?.let { append("，品牌：$it") }
                        draft.pickupLocation?.takeIf { it.isNotBlank() }?.let { append("，位置：$it") }
                        append("）")
                    }
                }
            }
            // OCR 期间用户可能已开新 run；submitPrompt 自带 activeRunId 兜底，但状态
            // 修改必须回主线程（composer/uiState 均为 Main 状态）。
            withContext(Dispatchers.Main.immediate) {
                submitPrompt(prompt, toolPreset = ScreenContextPreset.PICKUP_CODE.toolPreset)
            }
        }
    }

    /**
     * 「纯本地识别」遇到端侧 OCR 关闭：严格离线链路没有模型可回退，直接注入失败卡并说明原因。
     * 屏幕上下文按 submitPrompt 同款口径消费，不额外发起 run。
     */
    private fun submitPickupPresetOcrDisabled() {
        clearPickupFeedback()
        screenContextAttachment = null
        uiState = uiState.copy(
            screenContext = EtaScreenContextStateReducer.consume(),
            messages = uiState.messages + ToolActivityMessageUi(
                id = "pickup-ocr-${UUID.randomUUID()}",
                toolName = AgentPickupCodeToolCatalog.PICKUP_CODE,
                status = ToolActivityStatusUi.Failed,
                argumentsSummary = getString(R.string.pickup_ocr_card_done),
                resultSummary = getString(R.string.pickup_ocr_card_none),
                resultDetail = getString(R.string.pickup_ocr_card_disabled),
            ),
        )
    }

    /**
     * 纯本地识别（严格离线）：对话流先注入一张 `pickup_code` 工具卡（Running 态 =
     * 官方 LoadingIndicator「本地识别中」），OCR + 去重入库 + 提醒全部本地完成后把
     * 同一张卡原位收尾（Success 对勾 + 结果摘要/明细，或 Failed 叉 + 未识别提示）。
     * 不发起 run：[activeRunId] 保持 null、phase 不动；屏幕上下文按 submitPrompt 同款
     * 口径消费。OCR 未命中/超时也 strictly 不碰模型（澎湃记口径），卡片即失败态。
     *
     * 全链路兜底：[scope] 未挂 CoroutineExceptionHandler，任何异常逃逸都会以未捕获
     * 异常杀进程（浮窗直接闪退）——这里把整个协程体包进 try/catch，所有 Throwable
     * （CancellationException 除外）原位收敛为同一张卡的 Failed 态并带根因诊断。
     */
    private fun submitPickupPresetPureLocal(attachment: EtaScreenContextAttachment) {
        val cardId = "pickup-ocr-${UUID.randomUUID()}"
        // 入口截图只在这一帧内存里：卡片收尾时要留给「识别有误」做反馈附件。
        val screenshotReference = attachment.image.reference
        clearPickupFeedback()
        screenContextAttachment = null
        uiState = uiState.copy(
            screenContext = EtaScreenContextStateReducer.consume(),
            messages = uiState.messages + ToolActivityMessageUi(
                id = cardId,
                toolName = AgentPickupCodeToolCatalog.PICKUP_CODE,
                status = ToolActivityStatusUi.Running,
                argumentsSummary = getString(R.string.pickup_ocr_card_running),
            ),
        )
        scope.launch {
            var ocrThrownType: String? = null
            var persistThrownType: String? = null
            try {
                // 唤醒时已对同一帧跑过 Pass1（见 settlePresetRanking），这里直接接上。
                val cachedPass1 = EtaScreenWakeOcrCache.take(attachment.image.reference)?.pass1
                val drafts = withTimeoutOrNull(PICKUP_OCR_TIMEOUT_MS) {
                    runCatching {
                        PickupCodeExtractor.fromScreenContextReference(
                            applicationContext,
                            attachment.image.reference,
                            existingPass1 = cachedPass1,
                        )
                    }.onFailure {
                        ocrThrownType = it.javaClass.simpleName
                        AndroidAgentLogger.warn(
                            "Eta pickup preset pure-local OCR failed: type=${it.javaClass.simpleName}",
                        )
                    }.getOrNull().orEmpty()
                }.orEmpty()
                // 去重入库与提醒逐条走既有链路（通知观察者同口径）；source=AGENT 与
                // 管理页手动截屏识别行一致。单条失败不中断其余条目，也不杀进程。
                var savedCount = 0
                if (drafts.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        val repository = PickupCodeRepository(applicationContext)
                        drafts.forEach { draft ->
                            runCatching {
                                if (repository.findUnfinishedByCode(draft.code) == null) {
                                    repository.insert(
                                        code = draft.code,
                                        orderType = draft.orderType,
                                        brandName = draft.brandName,
                                        pickupLocation = draft.pickupLocation,
                                        source = PickupCodeSource.AGENT,
                                        sourcePackage = packageName,
                                        fullText = draft.fullText,
                                    )
                                    savedCount++
                                }
                                PickupCodeNotifier.notifyNewCode(
                                    context = applicationContext,
                                    code = draft.code,
                                    orderType = draft.orderType,
                                    brandName = draft.brandName,
                                    pickupLocation = draft.pickupLocation,
                                )
                            }.onFailure {
                                persistThrownType = it.javaClass.simpleName
                                AndroidAgentLogger.warn(
                                    "Eta pickup pure-local persist failed: type=${it.javaClass.simpleName}",
                                )
                            }
                        }
                    }
                }
                // 失败诊断直出卡片：按链路分派——提取层异常 → 落库层异常 → 引擎
                // lastError；都为空说明引擎正常跑完但没检出/没命中码。
                val diagnosis = when {
                    drafts.isEmpty() && ocrThrownType != null -> ocrThrownType
                    drafts.isEmpty() -> PickupOcrEngine.getInstance(applicationContext).lastError
                        ?.let { "OCR: $it" }
                        ?: getString(R.string.pickup_ocr_card_no_code_on_screen)
                    else -> persistThrownType
                }
                withContext(Dispatchers.Main.immediate) {
                    // 收尾同时换掉卡片标题：argumentsSummary 是卡头 title（ChatMessageItem
                    // 3785 行口径），停在「正在识别…」会与终态正文自相矛盾。
                    val finishedTitle = getString(R.string.pickup_ocr_card_done)
                    // 反馈素材按本轮 draft 采集：识别成功、全部重复、未识别/异常都可回看截图。
                    // 窗口已拆时只更新卡片状态，不保留截图 data URL（OCR 可能在关窗后才收尾）。
                    val panelAlive = windowView != null
                    if (panelAlive) {
                        pickupFeedback = EtaPickupFeedback(
                            cardId = cardId,
                            recognizedLines = drafts.map { draft ->
                                listOfNotNull(
                                    draft.code,
                                    draft.orderType,
                                    draft.brandName?.takeIf { it.isNotBlank() },
                                    draft.pickupLocation?.takeIf { it.isNotBlank() },
                                ).joinToString(" · ")
                            },
                            rawText = drafts.firstOrNull()?.fullText,
                            screenshotReference = screenshotReference,
                        )
                    }
                    uiState = uiState.copy(
                        pickupFeedbackCardId = cardId.takeIf { panelAlive },
                        messages = uiState.messages.map { message ->
                            if (message !is ToolActivityMessageUi || message.id != cardId) {
                                message
                            } else if (savedCount > 0) {
                                message.copy(
                                    argumentsSummary = finishedTitle,
                                    status = ToolActivityStatusUi.Success,
                                    resultSummary = getString(R.string.pickup_projection_done, savedCount),
                                    resultDetail = drafts.joinToString("\n") { draft ->
                                        listOfNotNull(
                                            draft.code,
                                            draft.orderType,
                                            draft.brandName?.takeIf { it.isNotBlank() },
                                            draft.pickupLocation?.takeIf { it.isNotBlank() },
                                        ).joinToString(" · ")
                                    } + (persistThrownType?.let { "\n保存异常: $it" } ?: ""),
                                )
                            } else if (drafts.isNotEmpty() && persistThrownType == null) {
                                // 识别到了但全部重复（同码未完成已存在）：不是失败，如实说明。
                                message.copy(
                                    argumentsSummary = finishedTitle,
                                    status = ToolActivityStatusUi.Success,
                                    resultSummary = getString(R.string.pickup_ocr_card_dup),
                                    resultDetail = drafts.joinToString("\n") { it.code },
                                )
                            } else {
                                message.copy(
                                    argumentsSummary = finishedTitle,
                                    status = ToolActivityStatusUi.Failed,
                                    resultSummary = getString(R.string.pickup_ocr_card_none),
                                    resultDetail = diagnosis,
                                )
                            }
                        },
                    )
                }
            } catch (error: CancellationException) {
                // 面板销毁/会话取消的正常路径，交回协程框架。
                throw error
            } catch (error: Throwable) {
                AndroidAgentLogger.warn(
                    "Eta pickup pure-local crashed: type=${error.javaClass.simpleName}, " +
                        "message=${error.message.orEmpty().take(200)}",
                )
                withContext(Dispatchers.Main.immediate) {
                    val panelAlive = windowView != null
                    if (panelAlive) {
                        pickupFeedback = EtaPickupFeedback(
                            cardId = cardId,
                            recognizedLines = emptyList(),
                            rawText = null,
                            screenshotReference = screenshotReference,
                        )
                    }
                    uiState = uiState.copy(
                        pickupFeedbackCardId = cardId.takeIf { panelAlive },
                        messages = uiState.messages.map { message ->
                            if (message !is ToolActivityMessageUi || message.id != cardId) {
                                message
                            } else {
                                message.copy(
                                    argumentsSummary = getString(R.string.pickup_ocr_card_done),
                                    status = ToolActivityStatusUi.Failed,
                                    resultSummary = getString(R.string.pickup_ocr_card_none),
                                    resultDetail = error.javaClass.simpleName +
                                        (error.message?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""),
                                )
                            }
                        },
                    )
                }
            }
        }
    }

    private fun removeScreenContext() {
        uiState = uiState.copy(
            screenContext = EtaScreenContextStateReducer.remove(
                state = uiState.screenContext,
                enabled = activeRunId == null,
            ),
        )
    }

    private fun hideForForegroundOperation(onComplete: ((Boolean) -> Unit)? = null) {
        hiddenForForegroundOperation = true
        // 浮窗这一去不再回来（见 shouldStopAfterResult）：run 的后续输出不能只留在看不见的
        // uiState 里，交给主程序接着写。
        handoffActiveRun()
        EtaVoiceInteractionSession.requestHideForForegroundOperation(this)
        removeWindow(onComplete)
    }

    /**
     * 把仍在跑的 run 交给主程序（一次性）。
     *
     * 浮窗消失（用户关闭 / 让位前台操作 / 服务被销毁）时调用；run 已终态则什么都不做——
     * 那种情况结果由 Runtime 归档，走归档导入路径。
     */
    private fun handoffActiveRun() {
        val handoff = activeRunHandoff?.takeIf { it.runId == activeRunId } ?: return
        activeRunHandoff = null
        AgentLiveRunHandoff.publish(handoff)
    }

    private fun removeWindow(onComplete: ((Boolean) -> Unit)? = null) {
        // 入口截图存在内存里：任何拆窗路径都先释放反馈素材，避免迟到的预填把图带回来。
        clearPickupFeedback()
        // 浮窗是语音条唯一的可见承载：任何一条拆窗路径（用户关闭 dismissAndStop / 让位前台
        // 操作 hideForForegroundOperation / 重复唤起重整入口 showEntry / 服务销毁 onDestroy）
        // 都必须连带结束语音。否则浮窗不可见后麦克风继续被占用，且没有任何 UI 能停掉它——
        // hideForForegroundOperation 只拆窗不 stopSelf，服务继续存活，是最典型的漏停路径。
        // stop() 幂等，onDestroy 等处已有的显式停止不受影响。
        if (::voiceController.isInitialized) voiceController.stop()
        unregisterSystemBackCallback()
        detachingWindowView?.let { detachingView ->
            onComplete?.let(windowDetachCallbacks::add)
            if (!detachingView.isAttachedToWindow) {
                finishWindowDetach(success = true)
            }
            return
        }

        val view = windowView
        val wm = windowManager
        if (view == null || wm == null || !view.isAttachedToWindow) {
            windowView = null
            windowParams = null
            windowManager = null
            onComplete?.invoke(true)
            return
        }

        onComplete?.let(windowDetachCallbacks::add)
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit

            override fun onViewDetachedFromWindow(view: View) {
                view.removeOnAttachStateChangeListener(this)
                finishWindowDetach(success = true)
            }
        }
        detachingWindowView = view
        view.addOnAttachStateChangeListener(attachListener)

        val removed = runCatching {
            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(view.windowToken, 0)
            wm.removeView(view)
            true
        }.getOrElse { throwable ->
            view.removeOnAttachStateChangeListener(attachListener)
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_remove_failed") {
                "Eta assistant overlay removeView failed: type=${throwable.javaClass.simpleName}"
            }
            false
        }
        if (!removed) {
            finishWindowDetach(success = false)
            return
        }

        windowView = null
        windowParams = null
        windowManager = null
        if (!view.isAttachedToWindow) {
            view.removeOnAttachStateChangeListener(attachListener)
            finishWindowDetach(success = true)
        }
    }

    private fun finishWindowDetach(success: Boolean) {
        detachingWindowView = null
        val callbacks = windowDetachCallbacks.toList()
        windowDetachCallbacks.clear()
        callbacks.forEach { callback -> callback(success) }
    }

    private fun dismissAndStop() {
        // 先播放退场动画再移除浮窗：退场动画是入场的逆过程（普通非线性曲线）。
        if (exitAnimationRequested) return
        exitAnimationRequested = true
        entryGeneration++
        entryCaptureJob?.cancel()
        entryCaptureJob = null
        // 关闭浮窗只结束 UI 承载：把运行与 UI 解绑但不取消，对话继续在 Runtime 中推进；
        // 有在跑的单就把实时流交给主程序（attach → 事件投影 → 终态落库），
        // 用户接着打开应用能看到它正在写，而不是等终态后一次性冒出全过程。
        handoffActiveRun()
        activeRunId = null
        // 浮窗关闭即收声：自动朗读不跨浮窗生命周期继续。
        ReplyReadAloudController.stop()
        scope.launch(Dispatchers.Main.immediate) {
            delay(EXIT_ANIMATION_DURATION_MS)
            screenContextAttachment = null
            removeWindow()
            stopSelf()
        }
    }

    /**
     * 口述「去配置」：跳到主程序的语音设置页，浮层随跳转收起。
     * 后台启动放行取「浮窗可见时 ALLOW_IF_VISIBLE」；先发意图再收浮层。
     */
    private fun openVoiceSettings() {
        val intent = Intent(this, MainActivity::class.java)
            .setAction(ACTION_OPEN_VOICE_SETTINGS)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION,
            )
        val creatorOptions = ActivityOptions.makeBasic().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                pendingIntentCreatorBackgroundActivityStartMode =
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
            }
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            VOICE_SETTINGS_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            creatorOptions.toBundle(),
        )
        val senderOptions = ActivityOptions.makeBasic().apply {
            pendingIntentBackgroundActivityStartMode =
                if (Build.VERSION.SDK_INT >= 36) {
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE
                } else {
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                }
        }
        runCatching { pendingIntent.send(senderOptions.toBundle()) }
        dismissAndStop()
    }

    internal companion object {
        const val ACTION_SHOW = "io.github.mangi.eta.agent.voice.SHOW"
        const val ACTION_OPEN_VOICE_SETTINGS = "io.github.mangi.eta.agent.voice.OPEN_VOICE_SETTINGS"

        /**
         * 移除浮窗前等待退场动画播完的时长，略大于 [EtaVoicePanel] 的退场动画时长
         * （[AssistantExitDurationMillis] = 220ms），保证动画不被截断。
         */
        private const val EXIT_ANIMATION_DURATION_MS = 240L
        private const val WAKE_HAPTIC_DEDUPE_MS = 500L

        private const val VOICE_SETTINGS_REQUEST_CODE = 0x455442
        private const val LEGACY_STOPPED_ERROR = "已停止"
        private const val SYNTHETIC_STOPPED = "eta_status:stopped"
        private const val SYNTHETIC_RUNTIME_FAILED = "eta_status:runtime_failed"
        private const val FOREGROUND_DISMISS_TIMEOUT_MS = 2_000L
        /** 前置判断未附图时，唤醒截图的临时落盘目录（按 TTL 清理，不随 run 删除）。 */
        private const val ENTRY_SCREEN_CACHE_DIR = "eta-entry-screen"

        /** 「记取餐码」预设本地 OCR 的有界等待：含首次模型加载，超时即走模型视觉兜底。 */
        private const val PICKUP_OCR_TIMEOUT_MS = 6_000L
        /** 翻译屏幕本地 OCR 的最短可用文字：低于该长度视为没读到有效内容，回退视觉识别模型。 */
        private const val TRANSLATE_LOCAL_OCR_MIN_CHARS = 4
        /** 整理屏幕内容本地 OCR 的最短可用文字：太低说明屏幕以图形为主，保留截图给模型。 */
        private const val ORGANIZE_LOCAL_OCR_MIN_CHARS = 12
        /** 唤醒截图临时文件的保留时长：覆盖浮窗关闭后 run 在 Runtime 继续执行的时间。 */
        private const val ENTRY_SCREEN_FILE_TTL_MS = 60 * 60 * 1000L
        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var activeService: EtaAssistantOverlayService? = null

        /**
         * Eta 自己拥有入口浮层，直接关闭并等待具体 View detach；不能按包名猜测，
         * 因为入口、Runtime 与结果浮层都属于同一个包。
         */
        fun dismissForForegroundOperation(context: Context): Boolean {
            val service = activeService
            if (service == null) {
                EtaVoiceInteractionSession.requestHideForForegroundOperation(context)
                return true
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                service.hideForForegroundOperation()
                return service.windowView == null && service.detachingWindowView == null
            }

            val completed = CountDownLatch(1)
            val dismissed = AtomicBoolean(false)
            mainHandler.post {
                val current = activeService
                if (current == null) {
                    EtaVoiceInteractionSession.requestHideForForegroundOperation(context)
                    dismissed.set(true)
                    completed.countDown()
                } else if (current !== service) {
                    completed.countDown()
                } else {
                    current.hideForForegroundOperation { success ->
                        dismissed.set(success)
                        completed.countDown()
                    }
                }
            }
            return try {
                completed.await(FOREGROUND_DISMISS_TIMEOUT_MS, TimeUnit.MILLISECONDS) &&
                    dismissed.get()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }

        /**
         * 请求主进程拉起入口浮窗。
         *
         * @return false 表示 `startService` 被系统拒绝（典型是应用在后台时的启动限制）。
         * 调用方必须自行兜底或给出可见反馈，不能把「没抛异常」当成浮窗一定出现。
         */
        fun show(context: Context): Boolean {
            // 调用方是系统会话进程：应用整体在后台时 startService 可能被后台启动限制拦下。
            // 不能让它把 :voice_session 进程带崩——至少留下可诊断的日志，会话侧照常收尾。
            return runCatching {
                val started = context.applicationContext.startService(
                    Intent(context.applicationContext, EtaAssistantOverlayService::class.java)
                        .setAction(ACTION_SHOW),
                )
                // 服务不存在时系统返回 null；不能把「没有抛异常」当成浮窗一定出现。
                started != null
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("eta_assistant_overlay_start_failed") {
                    "Eta assistant overlay start failed, type=${throwable.javaClass.simpleName}"
                }
            }.getOrDefault(false)
        }

        fun dismiss(context: Context) {
            context.applicationContext.stopService(
                Intent(context.applicationContext, EtaAssistantOverlayService::class.java),
            )
        }
    }
}

private data class EtaScreenContextAttachment(
    val image: AgentModelClient.ModelImage,
    val previewDataUrl: String,
)
