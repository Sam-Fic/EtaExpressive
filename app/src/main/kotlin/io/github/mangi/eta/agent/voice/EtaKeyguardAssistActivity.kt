package io.github.mangi.eta.agent.voice

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.overlay.AgentHapticFeedback
import io.github.mangi.eta.agent.runtime.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.AgentLiveRunHandoff
import io.github.mangi.eta.agent.runtime.AgentRuntimeClient
import io.github.mangi.eta.agent.runtime.AgentRuntimeWire
import io.github.mangi.eta.config.AssistantEntryMode
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.app.AgentAppTheme
import io.github.mangi.eta.ui.components.ComposerDictation
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** 锁屏气泡三态（文件级私有枚举，供 Activity 与气泡 composable 共用）。 */
private enum class KeyguardBubble {
    /** 语音正在录入中。 */
    CAPTURING,

    /** 已录完并派发到 Runtime，等解锁看结果。 */
    WAIT_RESULT,

    /** 不满足锁屏可用条件（键盘模式 / 未配置 / 无权限 / 录音失败），需解锁后用。 */
    UNLOCK_ONLY,
}

/**
 * 安全锁屏（有 PIN/图案/密码）唤醒时的助手「状态气泡」载体。
 *
 * 设计约束（与 [AssistantKeyguardGate] 同源）：
 * - 用带 `showWhenLocked` + `turnScreenOn` 的 Activity 承载，而非复用浮窗 overlay——后者在安全
 *   keyguard 上的可见性不是框架承诺，且后台 `startService` 会被限制拦下，正是原 bug 根因。
 * - **只示意、不展示任何结果**：气泡文本恒为固定 string，锁屏期间绝不渲染转写文本 / 助手回复，
 *   也不截屏、不 TTS 朗读（这些都是把结果带上锁屏的泄露面）。
 * - 语音模式：进入即 [ComposerDictation.start] 开始采集（同 Google 助手锁屏录入），气泡显
 *   「正在录入」；说完（识别自然结束拿到 autoCommit）即在进程级作用域把这一单交给 Runtime 跑，
 *   气泡切「解锁后查看结果」，结果经 [AgentLiveRunHandoff] 留待解锁后主 App 续画/落库。
 * - 键盘模式 / 未配置识别 / 无录音权限：不开输入法，直接显「需解锁后才能使用」。
 * - 解锁（[Intent.ACTION_USER_PRESENT]，仅凭据校验通过才发）：自动拉起 [MainActivity] 并接上
 *   本次会话（跑完走归档、在跑走 live handoff、没录到则应用内补录/聚焦）。
 *
 * 窗口置 `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE`：IME 物理弹不出来，触摸穿透给下层 PIN 键盘，
 * 用户仍能正常输入解锁。
 */
internal class EtaKeyguardAssistActivity : ComponentActivity() {

    /** 解锁后要把主 App 带到哪种入口态（语音已派发完则无需令牌，结果自动回流）。 */
    private enum class UnlockFallback { NONE, DICTATION, FOCUS }

    private val bubble = mutableStateOf(KeyguardBubble.UNLOCK_ONLY)
    private val unlockFallback = mutableStateOf(UnlockFallback.NONE)
    private var dictation: ComposerDictation? = null
    private var controlReceiver: BroadcastReceiver? = null
    private var dispatched = false
    private var finished = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // showWhenLocked/turnScreenOn 走代码而非仅 manifest：既保证盖住安全锁屏，也让熄屏唤起
        // 时点亮屏幕（overlay 路径两者都缺，是原 bug 的直接成因）。
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        )
        AgentHapticFeedback.perform(this, AgentHapticFeedback.Type.ASSISTANT_WAKE)

        when {
            Prefs.assistantEntryMode() == AssistantEntryMode.VOICE && hasRecordPermission() -> {
                // 语音模式且已授麦克风：锁屏未解锁即开始采集。未配置/失败在观测里回落 UNLOCK_ONLY。
                val session = ComposerDictation(this)
                dictation = session
                session.start()
                bubble.value = KeyguardBubble.CAPTURING
                unlockFallback.value = UnlockFallback.DICTATION
            }
            Prefs.assistantEntryMode() == AssistantEntryMode.VOICE -> {
                // 语音模式但无麦克风权限：不在锁屏弹权限框（会破坏穿透），解锁后应用内补录。
                bubble.value = KeyguardBubble.UNLOCK_ONLY
                unlockFallback.value = UnlockFallback.DICTATION
            }
            else -> {
                // 键盘模式：锁屏不开输入法，解锁后回主页聚焦输入框。
                bubble.value = KeyguardBubble.UNLOCK_ONLY
                unlockFallback.value = UnlockFallback.FOCUS
            }
        }

        registerControlReceivers()

        setContent {
            val appearance by AppearanceSettingsRepository.settingsFlow()
                .collectAsState(initial = AppearanceSettings())
            AgentAppTheme(appearance = appearance, applyInterfaceScale = false) {
                KeyguardStatusBubble(bubble.value)
                ObserveDictation()
            }
        }

        // 兜底：长时间停在这种只示意的气泡上无意义，5 分钟自动收起（run 若已派发不受影响）。
        lifecycleScope.launch {
            delay(AUTO_DISMISS_MS)
            finishAndMark()
        }
    }

    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** 在 Activity 自己的组合里观测听写快照态：拿到 autoCommit 即派发并切态，异常则回落 UNLOCK_ONLY。 */
    @Composable
    private fun ObserveDictation() {
        val session = dictation ?: return
        LaunchedEffect(session) {
            snapshotFlow {
                Triple(session.autoCommit, session.outcome, session.notice)
            }.collect { (commit, outcome, notice) ->
                if (!dispatched && !commit.isNullOrBlank()) {
                    val text = commit
                    session.consumeAutoCommit()
                    dispatched = true
                    // 先派发（内部会提前挂 live handoff），再切态——切态后这单结果不再上锁屏。
                    dispatchTurn(text)
                    unlockFallback.value = UnlockFallback.NONE
                    bubble.value = KeyguardBubble.WAIT_RESULT
                }
                // 未配置识别 / 录音出错 / 空录音：统一回落 UNLOCK_ONLY + 解锁后应用内补录，
                // 失败细节只进日志，绝不上锁屏。
                if (!dispatched && (outcome != null || notice != null)) {
                    bubble.value = KeyguardBubble.UNLOCK_ONLY
                    unlockFallback.value = UnlockFallback.DICTATION
                }
            }
        }
    }

    /**
     * 把这一句作为一次独立对话交给 Runtime：先挂 live handoff，再在进程级作用域阻塞跑 run。
     *
     * 复用系统语音浮窗同一条 external-entry 通路（source=[AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE]），
     * 助手身份由 Runtime 侧 `withPlainAssistantForExternalEntry` 自动归一，解锁后主 App 靠同一条总线
     * 续画（在跑）或走归档导入（已完成）。全程不在本 Activity 渲染任何事件（onEvent 丢弃）。
     */
    private fun dispatchTurn(text: String) {
        val runId = UUID.randomUUID().toString()
        val conversationKey = "eta_assistant_${UUID.randomUUID()}"
        val config = AgentModelClient.loadConfig()
        val payload = AgentExternalArchivePayload(
            userText = text,
            conversationKey = conversationKey,
            title = text.take(40),
            thinkingEnabled = config.thinkingEnabled,
            reasoningEffort = config.effectiveReasoningEffort,
        )
        // 派发前就公告这一单：解锁瞬间 MainActivity 构造即可 collect 到并 attach 续画。
        AgentLiveRunHandoff.publish(
            AgentLiveRunHandoff.Notice(
                runId = runId,
                source = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
                payload = payload,
                userImagePreviews = emptyList(),
                createdAt = System.currentTimeMillis(),
            ),
        )
        keyguardRunScope.launch {
            val client = AgentRuntimeClient(applicationContext, AndroidAgentLogger)
            runCatching {
                client.run(
                    request = AgentRuntimeWire.RunRequest(
                        runId = runId,
                        turnId = runId,
                        prompt = text,
                        config = config,
                        images = emptyList(),
                        history = emptyList(),
                        modelSessionId = conversationKey,
                        allowUnmeasuredContextSend = true,
                        handoff = AgentRuntimeWire.EntryHandoff(
                            id = "$conversationKey:$runId",
                            source = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
                            payload = payload.toJson(),
                            dismissEntrySurfaceOnForegroundOperation = true,
                        ),
                    ),
                    // 锁屏绝不展示结果：事件一律丢弃。
                    onEvent = {},
                )
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("eta_keyguard_run_failed") {
                    "Eta keyguard assistant run failed, type=${throwable.javaClass.simpleName}"
                }
            }
            runCatching { client.ackResult(runId) }
        }
    }

    private fun registerControlReceivers() {
        // USER_PRESENT=解锁；SCREEN_OFF=用户按灭/自动熄屏，气泡此时没有继续存在的意义。
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_USER_PRESENT -> {
                        openMainActivity()
                        finishAndMark()
                    }
                    Intent.ACTION_SCREEN_OFF -> finishAndMark()
                }
            }
        }
        controlReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        runCatching { registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED) }
    }

    private fun openMainActivity() {
        runCatching {
            startActivity(
                Intent(this, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION,
                ),
            )
        }
        // 解锁后的入口态：已派发的语音单靠 live handoff/归档自动回流，无需令牌；
        // 键盘模式聚焦输入框、语音未录到则应用内补录。
        when (unlockFallback.value) {
            UnlockFallback.NONE -> Unit
            UnlockFallback.DICTATION -> MainActivity.requestInAppDictation()
            UnlockFallback.FOCUS -> MainActivity.requestInAppFocus()
        }
    }

    private fun finishAndMark() {
        if (finished) return
        finished = true
        finish()
    }

    override fun onDestroy() {
        controlReceiver?.let { runCatching { unregisterReceiver(it) } }
        controlReceiver = null
        // 气泡消失即停麦（已派发出去的转写在 keyguardRunScope 里继续，不受影响）。
        dictation?.cancel()
        dictation = null
        super.onDestroy()
    }

    companion object {
        /** 进程级作用域：run 独立于 Activity 生命周期，Activity 因解锁/熄屏销毁后仍跑完。 */
        private val keyguardRunScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private const val AUTO_DISMISS_MS = 5 * 60 * 1000L

        /**
         * 从唤醒链路拉起本 Activity（主进程、`showWhenLocked`）。
         *
         * @return false 表示启动被拒（个别 ROM 后台 Activity 启动限制），调用方 [AssistantKeyguardGate.route]
         * 据此回落原有浮窗/会话链路，不让唤醒彻底无响应。
         */
        fun launch(context: Context): Boolean = runCatching {
            context.startActivity(
                Intent(context, EtaKeyguardAssistActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            true
        }.getOrElse { throwable ->
            AndroidAgentLogger.warnThrottled("eta_keyguard_launch_failed") {
                "Eta keyguard assist launch failed, type=${throwable.javaClass.simpleName}"
            }
            false
        }
    }
}

/**
 * 锁屏状态气泡：悬浮在屏幕上方的胶囊，文本恒为固定 string（无 String 参数、不接任何转写/回复
 * 内容），从机制上杜绝把结果带上锁屏。只借用浮窗气泡的视觉语言（圆角 Surface + 状态点）。
 */
@Composable
private fun KeyguardStatusBubble(bubble: KeyguardBubble) {
    val text = when (bubble) {
        KeyguardBubble.CAPTURING -> stringResource(R.string.assistant_keyguard_capturing)
        KeyguardBubble.WAIT_RESULT -> stringResource(R.string.assistant_keyguard_wait_result)
        KeyguardBubble.UNLOCK_ONLY -> stringResource(R.string.assistant_keyguard_unlock_required)
    }
    val dotColor = when (bubble) {
        KeyguardBubble.CAPTURING -> MaterialTheme.colorScheme.primary
        KeyguardBubble.WAIT_RESULT -> MaterialTheme.colorScheme.tertiary
        KeyguardBubble.UNLOCK_ONLY -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        modifier = Modifier.fillMaxSize().padding(top = 48.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Surface(
            shape = RoundedCornerShape(percent = 50),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .background(color = dotColor, shape = CircleShape),
                )
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}
