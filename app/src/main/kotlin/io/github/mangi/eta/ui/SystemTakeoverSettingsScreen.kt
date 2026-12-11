package io.github.mangi.eta.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.Settings
import android.service.voice.VoiceInteractionService
import android.widget.Toast
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.Inventory
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SwipeUp
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.capture.AssistantScreenshotBackend
import io.github.mangi.eta.agent.capture.AssistantScreenshotCapture
import io.github.mangi.eta.agent.live.MiuiIslandFocus
import io.github.mangi.eta.agent.voice.EtaScreenSmartRankingSettings
import io.github.mangi.eta.agent.voice.EtaVoiceInteractionService
import io.github.mangi.eta.config.AssistantEntryMode
import io.github.mangi.eta.config.PowerAssistantTarget
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.ModuleConfig
import io.github.mangi.eta.systemizer.GoogleAppSystemizerInstaller
import io.github.mangi.eta.systemizer.RootManager
import io.github.mangi.eta.systemizer.SystemizerInstallResult
import io.github.mangi.eta.ui.adaptive.EtaClickableRow
import io.github.mangi.eta.ui.adaptive.EtaDialog
import io.github.mangi.eta.ui.adaptive.EtaDialogActions
import io.github.mangi.eta.ui.adaptive.EtaDimens
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaLoadingSlot
import io.github.mangi.eta.ui.adaptive.EtaNoticeText
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSegmentedDropdownRow
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSwitchRow
import io.github.mangi.eta.ui.app.EnhancementSettingsHistory
import io.github.mangi.eta.ui.app.rememberDeviceCapabilities
import io.github.mangi.eta.ui.components.PreferenceIcon
import io.github.mangi.eta.ui.components.StreamPerformanceDiagnostics
import io.github.mangi.eta.ui.navigation.AppRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

/**
 * 系统助手接管子页：原先散在设置主页的四个 hook 分组（系统助手接管 / 厂商助手兼容 /
 * Gemini / 一圈即搜）在此按原顺序呈现，主页只留一个入口行。
 *
 * 主页那些需要 hook 进程状态的副作用（RemotePreferences 绑定、连接历史、能力探测、
 * 长按电源键目标、助手活跃状态与系统化安装）一并搬到这里。
 *
 * 四个分组不再按连接状态整组隐藏（模块未连接时整页只剩一项、观感像坏掉）：分组始终呈现，
 * 依赖 hook 的开关按 [prefs]（当前是否连上 LSPosed 服务）置灰，并在页顶给出未连接说明。
 */
@Composable
internal fun SystemTakeoverSettingsScreen(
    context: Context,
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) {
    val coroutineScope = rememberCoroutineScope()
    val capabilities = rememberDeviceCapabilities()
    val enhancementHistory = remember(context.applicationContext) { EnhancementSettingsHistory(context) }
    var hasUsedSystemizer by remember { mutableStateOf(enhancementHistory.hasUsedSystemizer) }
    var showSystemizerDialog by remember { mutableStateOf(false) }
    var installingSystemizer by remember { mutableStateOf(false) }
    // 本次会话内已成功装过模块、只等重启：给行尾一个明确落点，避免装完看不出结果。
    var systemizerInstalled by remember { mutableStateOf(false) }

    // prefs 绑定到 XposedService：service 到达时切换到 RemotePreferences（跨进程提交到
    // LSPosed 数据库）；未就绪时保持 null，UI 禁止修改。
    val initialPreferences = remember {
        val service = EtaApp.serviceInstance
        val initialPrefs = Prefs.remotePreferencesForUi(service)
        InitialServicePreferenceSnapshot(service, initialPrefs)
    }
    var prefs by remember { mutableStateOf(initialPreferences.initialValueForUi()) }
    DisposableEffect(Unit) {
        // Only the immediate notification may reuse the successful initial read.
        // A failed initial read retries, and every subsequent service event refreshes.
        val listener = object : EtaApp.ServiceStateListener {
            override fun onServiceStateChanged(service: io.github.libxposed.service.XposedService?) {
                prefs = initialPreferences.resolve(service) { currentService ->
                    Prefs.remotePreferencesForUi(currentService)
                }
                prefs?.let { connected ->
                    enhancementHistory.captureConnected(connected)
                }
                Prefs.reconcileAgentPreferences(service)
            }
        }
        EtaApp.addServiceStateListener(listener, notifyImmediately = true)
        onDispose { EtaApp.removeServiceStateListener(listener) }
    }

    // Eta 系统助手是否已接管：从系统设置返回时（ON_RESUME）刷新。
    var etaAssistantActive by remember {
        mutableStateOf(StreamPerformanceDiagnostics.measure("settings.permission.assistant.initial") { isEtaAssistantActive(context) })
    }
    // 悬浮窗是系统助手唤起的唯一承载：权限缺失时唤醒服务只会停掉自己（后台通知提示），
    // 用户看到的就是「长按没反应」。和默认助理状态一起在 ON_RESUME 刷新。
    var overlayPermissionGranted by remember {
        mutableStateOf(StreamPerformanceDiagnostics.measure("settings.permission.overlay.initial") { Settings.canDrawOverlays(context) })
    }
    // 超级小爱的「长按电源键唤醒」开关存在它自己的私有存储里，Eta 作为普通应用读不到，
    // 且关闭时电源键事件根本不会派发到可 Hook 的系统层。这里只能在 HyperOS 设备上提示用户自查。
    val isXiaomiDevice = remember { MiuiIslandFocus.isXiaomiDevice() }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                etaAssistantActive =
                    StreamPerformanceDiagnostics.measure("settings.permission.assistant.resume") { isEtaAssistantActive(context) }
                overlayPermissionGranted =
                    StreamPerformanceDiagnostics.measure("settings.permission.overlay.resume") { Settings.canDrawOverlays(context) }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val openAssistantSettings: () -> Unit = {
        val failed = runCatching {
            context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
        }.isFailure
        if (failed) {
            Toast.makeText(context, context.getString(R.string.settings_open_assistant_failed), Toast.LENGTH_SHORT).show()
        }
    }
    val openOverlayPermissionSettings: () -> Unit = {
        val failed = runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}"),
                ),
            )
        }.isFailure
        if (failed) {
            Toast.makeText(
                context,
                context.getString(R.string.settings_open_overlay_permission_failed),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }
    // 小爱没有公开的「电源键唤醒」设置入口，先落到它的应用详情页让用户自行进入设置；
    // 类名未在本仓取证，不凭猜测直接拉起内部 Activity。
    val openXiaoAiSettings: () -> Unit = {
        val failed = runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${ModuleConfig.XIAOAI_PACKAGE}"),
                ),
            )
        }.isFailure
        if (failed) {
            Toast.makeText(
                context,
                context.getString(R.string.settings_open_xiaoai_settings_failed),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    // 长按电源键目标：跟随 hook 侧写入的值刷新（远程提交成功后才改 UI 状态）。
    val powerAssistantTargets = PowerAssistantTarget.entries
    var powerAssistantTarget by remember(prefs) {
        mutableStateOf(prefs?.let(Prefs::powerAssistantTarget) ?: enhancementHistory.powerTarget())
    }
    DisposableEffect(prefs) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            if (key == Prefs.Keys.POWER_KEY_ASSISTANT_TARGET ||
                key == Prefs.Keys.POWER_KEY_TAKEOVER
            ) {
                powerAssistantTarget = Prefs.powerAssistantTarget(changedPrefs)
            }
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val powerAssistantItems = powerAssistantTargets.map { it.displayName(context) }

    // 唤起方式属于 App 进程的入口浮窗行为，写本地 Agent 配置；LSPosed 未连接时也能调整。
    val entryModePreferences = remember(context.applicationContext) { Prefs.localAgentPreferences() }
    var assistantEntryMode by remember(entryModePreferences) {
        mutableStateOf(Prefs.assistantEntryMode(entryModePreferences))
    }
    DisposableEffect(entryModePreferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            if (key == Prefs.Keys.ASSISTANT_ENTRY_MODE) {
                assistantEntryMode = Prefs.assistantEntryMode(changedPrefs)
            }
        }
        entryModePreferences?.registerOnSharedPreferenceChangeListener(listener)
        onDispose { entryModePreferences?.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val assistantEntryModes = AssistantEntryMode.entries
    val assistantEntryItems = assistantEntryModes.map { it.displayName(context) }

    // 屏幕截图方式：助手读屏以无障碍为主，这里配的是「无障碍取不到帧时的兜底后端」。
    // 应用自身能力，走本地 Agent 配置（与唤起方式同库），不依赖 LSPosed 连接。
    val screenshotBackends = AssistantScreenshotBackend.entries
    val screenshotBackendItems = screenshotBackends.map { backend ->
        stringResource(
            when (backend) {
                AssistantScreenshotBackend.AUTO -> R.string.assistant_screenshot_backend_auto
                AssistantScreenshotBackend.ROOT -> R.string.assistant_screenshot_backend_root
                AssistantScreenshotBackend.SHIZUKU -> R.string.assistant_screenshot_backend_shizuku
            },
        )
    }
    var screenshotBackend by remember {
        mutableStateOf(Prefs.assistantScreenshotBackend(Prefs.localAgentPreferences()))
    }
    // Shizuku 授权行只在服务可达且尚未授权时出现；授权结果复查不依赖监听 API
    //（本仓未引入可核验签名的监听入口），点击后轮询 isShizukuAvailable。
    var shizukuReachable by remember { mutableStateOf(AssistantScreenshotCapture.isShizukuReachable()) }
    var shizukuAvailable by remember { mutableStateOf(AssistantScreenshotCapture.isShizukuAvailable()) }
    // 预设智能排序：独立 SharedPreferences（与取码同口径），只被入口浮窗消费。
    // 首次读取放 DisposableEffect 而不是 remember 的初始化块：组合期不做磁盘 IO，
    // 且设置页可能在浮窗之前打开（此时内存里还没有值）。
    var smartRankingEnabled by remember { mutableStateOf(EtaScreenSmartRankingSettings.enabled) }
    DisposableEffect(Unit) {
        EtaScreenSmartRankingSettings.ensureLoaded(context)
        smartRankingEnabled = EtaScreenSmartRankingSettings.enabled
        onDispose { }
    }
    fun requestShizuku() {
        shizukuReachable = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!shizukuReachable) return
        runCatching { Shizuku.requestPermission(SHIZUKU_REQUEST_CODE) }
        coroutineScope.launch {
            repeat(SHIZUKU_POLL_ROUNDS) {
                delay(SHIZUKU_POLL_INTERVAL_MS)
                if (AssistantScreenshotCapture.isShizukuAvailable()) {
                    shizukuAvailable = true
                    return@launch
                }
            }
        }
    }
    // 分组构建器与设置主页共用，位置表是它的必填入参；本页不参与搜索定位，建了不读。
    val anchors = remember { SettingsAnchorIndex() }

    EtaScaffoldPage(
        title = stringResource(R.string.ui_system_assistant_takes_over_f46043),
        onBack = onBack,
    ) {
        anchors.reset()
        // 模块未连接时页内所有依赖 hook 的开关都不可修改：顶部说明原因，分组本身始终呈现，
        // 避免整页看起来只剩「Eta 系统助手」一项。
        if (prefs == null) {
            item(key = "lsposed_notice") {
                EtaNoticeText(
                    title = stringResource(R.string.ui_lsposed_service_is_not_connected_44734d),
                    summary = stringResource(R.string.ui_agent_and_local_tools_can_still_be_used_but_the_syst_b14479),
                    modifier = Modifier.padding(
                        start = EtaGroupHorizontalPadding,
                        end = EtaGroupHorizontalPadding,
                        bottom = EtaSegmentedGroupSpacing,
                    ),
                )
            }
        }

        // ── 默认助手 ────────────────────────────────────────────────
        settingsGroup(
            title = { stringResource(R.string.settings_system_takeover_default_assistant) },
            sectionModifier = Modifier,
            anchors = anchors,
            highlightedKey = null,
        ) {
            row {
                EtaClickableRow(
                    title = stringResource(R.string.ui_eta_system_assistant_003e9b),
                    summary = stringResource(
                        if (etaAssistantActive) {
                            R.string.settings_default_assistant_active
                        } else {
                            R.string.settings_select_default_assistant
                        },
                    ),
                    leading = {
                        PreferenceIcon(
                            icon = Icons.Rounded.AutoAwesome,
                        )
                    },
                    onClick = openAssistantSettings,
                )
            }

            row {
                // 唤醒链路检查：默认助理决定长按是否路由到 Eta，悬浮窗权限决定会话起来后
                // 能否画出界面。HyperOS 上还有第三道门：超级小爱自己的「长按电源键唤醒」
                // 开关关闭时事件根本不会派发到系统层，前两项都正常也唤不醒。该开关读不到，
                // 只能在小米/HyperOS 设备上提示用户自查并给出小爱应用详情页入口。
                EtaClickableRow(
                    title = stringResource(R.string.settings_assistant_wake_check_title),
                    summary = stringResource(
                        when {
                            !etaAssistantActive && !overlayPermissionGranted ->
                                R.string.settings_assistant_wake_check_both_missing
                            !etaAssistantActive ->
                                R.string.settings_assistant_wake_check_assistant_missing
                            !overlayPermissionGranted ->
                                R.string.settings_assistant_wake_check_overlay_missing
                            isXiaomiDevice ->
                                R.string.settings_assistant_wake_check_xiaoai_hint
                            else -> R.string.settings_assistant_wake_check_ok
                        },
                    ),
                    leading = {
                        PreferenceIcon(icon = Icons.Rounded.Bolt)
                    },
                    onClick = {
                        when {
                            !overlayPermissionGranted -> openOverlayPermissionSettings()
                            !etaAssistantActive -> openAssistantSettings()
                            isXiaomiDevice -> openXiaoAiSettings()
                            else -> Toast.makeText(
                                context,
                                context.getString(R.string.settings_assistant_wake_check_ok),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                )
            }

            row {
                SwitchPref(
                    context = context,
                    prefs = prefs,
                    title = stringResource(R.string.ui_automatically_set_default_assistant_f86963),
                    summary = stringResource(R.string.ui_valid_only_for_gemini_and_eta_d5b63d),
                    key = Prefs.Keys.ASSISTANT_AUTO_CONFIG,
                    icon = Icons.Rounded.Settings,
                )
            }

            row {
                EtaSegmentedDropdownRow(
                    title = stringResource(R.string.ui_long_press_the_power_button_1958d0),
                    items = powerAssistantItems,
                    selectedIndex = powerAssistantTargets.indexOf(powerAssistantTarget),
                    onItemSelected = { index ->
                        val target = powerAssistantTargets.getOrNull(index)
                        ?: return@EtaSegmentedDropdownRow
                        val targetPrefs = prefs ?: return@EtaSegmentedDropdownRow
                        if (putStringSync(
                                prefs = targetPrefs,
                                key = Prefs.Keys.POWER_KEY_ASSISTANT_TARGET,
                                value = target.persistedValue,
                            )
                        ) {
                            powerAssistantTarget = target
                            enhancementHistory.recordCommittedTarget(target)
                        } else {
                            Toast.makeText(
                                context.applicationContext,
                                context.getString(R.string.settings_write_failed),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                    icon = Icons.Rounded.PowerSettingsNew,
                    enabled = prefs != null,
                )
            }

            row {
                EtaSegmentedDropdownRow(
                    title = stringResource(R.string.settings_assistant_entry_mode),
                    summary = stringResource(R.string.settings_assistant_entry_mode_summary),
                    items = assistantEntryItems,
                    selectedIndex = assistantEntryModes.indexOf(assistantEntryMode),
                    onItemSelected = { index ->
                        val mode = assistantEntryModes.getOrNull(index)
                            ?: return@EtaSegmentedDropdownRow
                        val targetPrefs = entryModePreferences
                            ?: return@EtaSegmentedDropdownRow
                        if (putStringSync(
                                prefs = targetPrefs,
                                key = Prefs.Keys.ASSISTANT_ENTRY_MODE,
                                value = mode.persistedValue,
                            )
                        ) {
                            assistantEntryMode = mode
                        } else {
                            Toast.makeText(
                                context.applicationContext,
                                context.getString(R.string.settings_write_failed),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                    icon = Icons.Rounded.RecordVoiceOver,
                )
            }
        }

        // ── 厂商助手兼容入口 ──────────────────────────────────────────
        settingsGroup(
            title = { stringResource(R.string.ui_xiaobu_xiaoai_compatible_entrance_ae918a) },
            sectionModifier = Modifier,
            anchors = anchors,
            highlightedKey = null,
        ) {
            row {
                SwitchPref(
                    context = context,
                    prefs = prefs,
                    title = stringResource(R.string.ui_enable_vendor_assistant_custom_models_c8e465),
                    key = Prefs.Keys.AGENT_CUSTOM_MODEL,
                    icon = Icons.Rounded.Memory,
                )
            }

            row {
                SwitchPref(
                    context = context,
                    prefs = prefs,
                    title = stringResource(R.string.ui_only_take_over_with_agent_prefix_d17556),
                    key = Prefs.Keys.AGENT_REQUIRE_PREFIX,
                    icon = Icons.Rounded.Code,
                )
            }
        }

        // ── 屏幕识别截图 ────────────────────────────────────────────
        settingsGroup(
            title = { stringResource(R.string.assistant_screenshot_backend_group) },
            sectionModifier = Modifier,
            anchors = anchors,
            highlightedKey = null,
        ) {
            row {
                EtaSegmentedDropdownRow(
                    title = stringResource(R.string.assistant_screenshot_backend_title),
                    summary = stringResource(R.string.assistant_screenshot_backend_summary),
                    items = screenshotBackendItems,
                    selectedIndex = screenshotBackends.indexOf(screenshotBackend),
                    onItemSelected = { index ->
                        val backend = screenshotBackends.getOrNull(index)
                            ?: return@EtaSegmentedDropdownRow
                        // 与唤起方式同库（本地 Agent 配置），LSPosed 未连接也可写。
                        val targetPrefs = Prefs.localAgentPreferences()
                            ?: return@EtaSegmentedDropdownRow
                        if (putStringSync(
                                prefs = targetPrefs,
                                key = Prefs.Keys.ASSISTANT_SCREENSHOT_BACKEND,
                                value = backend.name,
                            )
                        ) {
                            screenshotBackend = backend
                        } else {
                            Toast.makeText(
                                context.applicationContext,
                                context.getString(R.string.settings_write_failed),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                    icon = Icons.Rounded.DesktopWindows,
                )
            }
            if (shizukuReachable && !shizukuAvailable) {
                row {
                    EtaClickableRow(
                        title = stringResource(R.string.assistant_screenshot_shizuku_grant_title),
                        summary = stringResource(R.string.assistant_screenshot_shizuku_grant_summary),
                        // 同组其余行都有行首图标，这里补「授权」语义的 Key，避免整组断档。
                        leading = {
                            PreferenceIcon(icon = Icons.Rounded.Key)
                        },
                        onClick = { requestShizuku() },
                    )
                }
            }
            row {
                // 智能排序：复用唤醒时的屏幕识别，给入口浮窗的快捷预设定序。
                // 存储与「取码」同口径用独立 SharedPreferences（EtaScreenSmartRankingSettings），
                // 不进 Prefs.Keys 键空间——它只被入口浮窗消费，不需要导出/恢复与 hook 同步。
                EtaSwitchRow(
                    title = stringResource(R.string.assistant_screen_preset_ranking_title),
                    checked = smartRankingEnabled,
                    onCheckedChange = { value ->
                        EtaScreenSmartRankingSettings.setEnabled(context, value)
                        smartRankingEnabled = value
                    },
                    summary = stringResource(R.string.assistant_screen_preset_ranking_summary),
                    summaryOff = stringResource(R.string.assistant_screen_preset_ranking_summary_off),
                    // 行首图标：与同组其余行共用 PreferenceIcon 槽，
                    // 排序语义取官方自动镜像的 Sort（Icons.Rounded.Sort 已废弃别名）。
                    leading = {
                        PreferenceIcon(icon = Icons.AutoMirrored.Rounded.Sort)
                    },
                )
            }
        }

        // ── Gemini ─────────────────────────────────────────────────
        settingsGroup(
            title = { "Gemini" },
            sectionModifier = Modifier,
            anchors = anchors,
            highlightedKey = null,
        ) {
            row {
                SwitchPref(
                    context = context,
                    prefs = prefs,
                    title = stringResource(R.string.ui_maintain_hey_google_detection_after_screen_rest_9d6877),
                    key = Prefs.Keys.HOTWORD_SELF_HEAL,
                    icon = Icons.Rounded.Hearing,
                )
            }

            row {
                SwitchPref(
                    context = context,
                    prefs = prefs,
                    title = stringResource(R.string.ui_lock_screen_evokes_automatic_voice_input_1cde18),
                    key = Prefs.Keys.LOCKSCREEN_VOICE_COMMAND,
                    icon = Icons.Rounded.Lock,
                )
            }

            row {
                SwitchPref(
                    context = context,
                    prefs = prefs,
                    title = stringResource(R.string.ui_bright_screen_evokes_automatic_voice_input_4358fe),
                    key = Prefs.Keys.SCREEN_ON_VOICE_COMMAND,
                    icon = Icons.Rounded.Mic,
                )
            }

            if (capabilities.root.isGranted || hasUsedSystemizer) {
                row {
                    EtaClickableRow(
                        title = stringResource(R.string.ui_convert_google_apps_to_system_apps_0f6d89),
                        // 系统化安装跑 root shell：无进度分母走不定型；底层安装不可中断，取消保持禁用。
                        leading = {
                            if (installingSystemizer) {
                                EtaLoadingSlot(progress = null, size = EtaDimens.DenseIconSize)
                            } else {
                                PreferenceIcon(
                                    icon = Icons.Rounded.Inventory,
                                )
                            }
                        },
                        summary = when {
                            installingSystemizer -> stringResource(R.string.status_processing)
                            !capabilities.root.isGranted -> stringResource(R.string.capability_root_required)
                            systemizerInstalled -> stringResource(R.string.systemizer_installed)
                            else -> null
                        },
                        enabled = !installingSystemizer,
                        holdDownState = showSystemizerDialog,
                        onClick = {
                            if (!capabilities.root.isGranted) {
                                onNavigate(AppRoute.SystemEnhance)
                            } else if (!installingSystemizer) {
                                showSystemizerDialog = true
                            }
                        },
                    )
                }
            }
        }

        // ── 一圈即搜 ────────────────────────────────────────────────
        settingsGroup(
            title = { stringResource(R.string.ui_search_in_one_turn_179584) },
            sectionModifier = Modifier,
            anchors = anchors,
            highlightedKey = null,
        ) {
            row {
                SwitchPref(
                    context = context,
                    prefs = prefs,
                    title = stringResource(R.string.ui_long_press_on_the_gesture_bar_triggers_a_circle_to_s_b80117),
                    key = Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH,
                    icon = Icons.Rounded.SwipeUp,
                )
            }

            row {
                SwitchPref(
                    context = context,
                    prefs = prefs,
                    title = stringResource(R.string.ui_long_press_with_two_fingers_to_trigger_a_circle_sear_ab597a),
                    key = Prefs.Keys.DOUBLE_FINGER_CIRCLE_TO_SEARCH,
                    icon = Icons.Rounded.TouchApp,
                )
            }
        }
    }

    SystemizerConfirmDialog(
        show = showSystemizerDialog,
        installing = installingSystemizer,
        onDismissRequest = {
            if (!installingSystemizer) {
                showSystemizerDialog = false
            }
        },
        onConfirm = {
            if (installingSystemizer) return@SystemizerConfirmDialog
            if (!capabilities.root.isGranted) {
                showSystemizerDialog = false
                onNavigate(AppRoute.SystemEnhance)
                return@SystemizerConfirmDialog
            }
            showSystemizerDialog = false
            installingSystemizer = true
            coroutineScope.launch {
                val result = withContext(Dispatchers.IO) {
                    GoogleAppSystemizerInstaller(context.applicationContext).install()
                }
                installingSystemizer = false
                // 「用过系统化」只在真正装成功后才记：失败也记会让这一行对没 root 的用户永久可见，
                // 掩盖「其实没装上」这件事。
                if (result is SystemizerInstallResult.InstalledRebootRequired) {
                    enhancementHistory.recordSystemizerUse()
                    hasUsedSystemizer = true
                    systemizerInstalled = true
                }
                Toast.makeText(
                    context.applicationContext,
                    result.toToastMessage(context),
                    Toast.LENGTH_LONG,
                ).show()
            }
        },
    )
}

// ── 系统化确认对话框 ─────────────────────────────────────────────────────────

@Composable
private fun SystemizerConfirmDialog(
    show: Boolean,
    installing: Boolean,
    onDismissRequest: () -> Unit,
    onConfirm: () -> Unit,
) {
    EtaDialog(
        show = show,
        title = stringResource(R.string.ui_convert_google_apps_to_system_apps_0f6d89),
        summary = stringResource(R.string.ui_system_applications_have_voice_wake_up_permissions_f_0190f2),
        onDismissRequest = onDismissRequest,
        actions = {
            EtaDialogActions(
                confirmText = if (installing) {
                    stringResource(R.string.status_processing)
                } else {
                    stringResource(R.string.action_confirm)
                },
                cancelEnabled = !installing,
                confirmEnabled = !installing,
                onCancel = onDismissRequest,
                onConfirm = onConfirm,
            )
        },
    ) {
    }
}

private fun isEtaAssistantActive(context: Context): Boolean =
    VoiceInteractionService.isActiveService(
        context,
        ComponentName(context, EtaVoiceInteractionService::class.java),
    )

/** 与澎湃记一致：Shizuku 授权请求用固定 requestCode。 */
private const val SHIZUKU_REQUEST_CODE = 1001

/** Shizuku 授权后的轮询复查参数。 */
private const val SHIZUKU_POLL_ROUNDS = 10
private const val SHIZUKU_POLL_INTERVAL_MS = 1_000L

private fun AssistantEntryMode.displayName(context: Context): String = context.getString(
    when (this) {
        AssistantEntryMode.KEYBOARD -> R.string.settings_assistant_entry_keyboard
        AssistantEntryMode.VOICE -> R.string.settings_assistant_entry_voice
    },
)

private fun SystemizerInstallResult.toToastMessage(context: Context): String =
    when (this) {
        SystemizerInstallResult.AlreadySystemized -> context.getString(R.string.systemizer_already_system)
        SystemizerInstallResult.GoogleAppMissing -> context.getString(R.string.systemizer_google_missing)
        SystemizerInstallResult.UnsupportedRootManager -> context.getString(R.string.systemizer_root_manager_missing)
        SystemizerInstallResult.KernelSuMetamoduleMissing -> context.getString(R.string.systemizer_metamodule_missing)
        SystemizerInstallResult.KernelSuMetamoduleUnusable -> context.getString(R.string.systemizer_metamodule_unusable)
        SystemizerInstallResult.PrivappAllowlistMissing -> context.getString(R.string.systemizer_privapp_allowlist_missing)
        is SystemizerInstallResult.RootPermissionUnavailable -> when (rootManager) {
            RootManager.KERNEL_SU -> context.getString(R.string.systemizer_grant_kernelsu)
            RootManager.MAGISK -> context.getString(R.string.systemizer_grant_magisk)
            RootManager.UNSUPPORTED -> context.getString(R.string.systemizer_root_denied)
        }
        is SystemizerInstallResult.InstalledRebootRequired -> context.getString(R.string.systemizer_installed)
        is SystemizerInstallResult.Failed -> commandOutput
            .lastMeaningfulLine()
            ?.let { "$message：$it" }
            ?: message
    }

/**
 * 取最后一行有实际内容的输出。
 *
 * root 管理器失败时会打印带框线的提示（例如 KernelSU 拦截安装时末尾是
 * `└─────────┘`），直接取「最后一个非空行」会把 Toast 变成一串横线。
 * 这里要求行内至少有一个字母或数字（含中日韩文字），把纯装饰行滤掉。
 */
private fun String.lastMeaningfulLine(): String? =
    lineSequence()
        .map { it.trim() }
        .lastOrNull { line -> line.any { it.isLetterOrDigit() } }
