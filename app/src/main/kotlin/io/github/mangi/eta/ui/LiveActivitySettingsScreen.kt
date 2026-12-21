package io.github.mangi.eta.ui

import android.widget.Toast
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.PictureInPicture
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.config.LiveActivityStyle
import io.github.mangi.eta.ui.components.PreferenceIcon
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedDropdownRow
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSwitchRow

/**
 * 实时活动设置，分两组，别混读：
 *
 * - 「运行中」管的是执行期间那条常驻卡——是否上岛（[Prefs.Keys.LIVE_ACTIVITY_ENABLE]）、
 *   Eta 界面可见时是否收起它（[Prefs.Keys.LIVE_ACTIVITY_FOREGROUND_SUPPRESS]）。后者只撤卡，
 *   租约与提醒链路都不受它影响（消费方见 AgentExecutionService.suppressionActive）。
 * - 「提醒」管任务结束时发不发（[Prefs.Keys.LIVE_ACTIVITY_COMPLETION_BANNER]，整族总闸：
 *   岛终态 + 完成/失败/停止横幅 + 等待回答横幅，关闭后一条都不发）与呈现方式
 *   （[Prefs.Keys.LIVE_ACTIVITY_STYLE]，取码提醒等非运行类提醒也消费它，故不随总开关置灰）。
 *
 * 全部走本地 Agent 配置（[Prefs.Keys.LOCAL_AGENT_KEYS] 同库），消费方在通知链路上各自尊重。
 */
@Composable
internal fun LiveActivitySettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    // 总开关提升到页级：细分开关的可用性跟着它走。Prefs 无观察流，行内自持状态即可。
    var masterEnabled by remember { mutableStateOf(Prefs.isEnabled(Prefs.Keys.LIVE_ACTIVITY_ENABLE)) }
    // 提醒呈现方式不随总开关置灰：取码提醒等通知类提醒独立于运行实时活动消费该值。
    var notifyStyle by remember { mutableStateOf(Prefs.liveActivityStyle()) }
    val notifyStyleItems = LiveActivityStyle.entries.map { style ->
        stringResource(
            when (style) {
                LiveActivityStyle.NATIVE -> R.string.live_activity_notify_style_native
                LiveActivityStyle.XIAOMI_ISLAND -> R.string.live_activity_notify_style_island
                LiveActivityStyle.COLOROS_FLUID -> R.string.live_activity_notify_style_fluid
            },
        )
    }
    EtaScaffoldPage(
        title = stringResource(R.string.live_activity_settings_title),
        onBack = onBack,
    ) {
        // ① 运行中：两条都只作用于执行期间那条常驻卡，与下面「提醒」组的发不发无关。
        item(key = "live_activity_running_group") {
            EtaSegmentedColumn(
                modifier = Modifier.padding(
                    start = EtaGroupHorizontalPadding,
                    end = EtaGroupHorizontalPadding,
                    bottom = EtaSegmentedGroupSpacing,
                ),
                title = stringResource(R.string.live_activity_group_running_title),
            ) {
                item(key = "running_enable") {
                    EtaSwitchRow(
                        title = stringResource(R.string.live_activity_enable_title),
                        summary = stringResource(R.string.live_activity_enable_summary),
                        leading = { PreferenceIcon(icon = Icons.Rounded.PictureInPicture) },
                        checked = masterEnabled,
                        onCheckedChange = { value ->
                            masterEnabled = value
                            Prefs.putBoolean(Prefs.Keys.LIVE_ACTIVITY_ENABLE, value)
                        },
                    )
                }
                item(key = "running_suppress") {
                    var checked by remember {
                        mutableStateOf(Prefs.isEnabled(Prefs.Keys.LIVE_ACTIVITY_FOREGROUND_SUPPRESS))
                    }
                    EtaSwitchRow(
                        title = stringResource(R.string.live_suppress_enable_title),
                        summary = stringResource(R.string.live_suppress_enable_summary),
                        leading = { PreferenceIcon(icon = Icons.Rounded.NotificationsOff) },
                        checked = checked,
                        enabled = masterEnabled,
                        onCheckedChange = { value ->
                            checked = value
                            Prefs.putBoolean(Prefs.Keys.LIVE_ACTIVITY_FOREGROUND_SUPPRESS, value)
                        },
                    )
                }
            }
        }
        // ② 提醒：总闸决定结束/等待时发不发，呈现方式决定它（含取码提醒）长什么样。
        item(key = "live_activity_alerts_group") {
            EtaSegmentedColumn(
                modifier = Modifier.padding(
                    start = EtaGroupHorizontalPadding,
                    end = EtaGroupHorizontalPadding,
                    bottom = EtaSegmentedGroupSpacing,
                ),
                title = stringResource(R.string.live_activity_group_alerts_title),
            ) {
                item(key = "alerts_completion") {
                    var checked by remember {
                        mutableStateOf(Prefs.isEnabled(Prefs.Keys.LIVE_ACTIVITY_COMPLETION_BANNER))
                    }
                    EtaSwitchRow(
                        title = stringResource(R.string.live_completion_enable_title),
                        summary = stringResource(R.string.live_completion_enable_summary),
                        leading = { PreferenceIcon(icon = Icons.Rounded.NotificationsActive) },
                        checked = checked,
                        enabled = masterEnabled,
                        onCheckedChange = { value ->
                            checked = value
                            Prefs.putBoolean(Prefs.Keys.LIVE_ACTIVITY_COMPLETION_BANNER, value)
                        },
                    )
                }
                item(key = "alerts_notify_style") {
                    EtaSegmentedDropdownRow(
                        title = stringResource(R.string.live_activity_notify_style_title),
                        summary = stringResource(R.string.live_activity_notify_style_summary),
                        icon = Icons.Rounded.Notifications,
                        items = notifyStyleItems,
                        selectedIndex = LiveActivityStyle.entries.indexOf(notifyStyle),
                        onItemSelected = { index ->
                            val style = LiveActivityStyle.entries.getOrNull(index)
                                ?: return@EtaSegmentedDropdownRow
                            if (putStringSync(
                                    prefs = Prefs.localAgentPreferences()
                                        ?: return@EtaSegmentedDropdownRow,
                                    key = Prefs.Keys.LIVE_ACTIVITY_STYLE,
                                    value = style.persistedValue,
                                )
                            ) {
                                notifyStyle = style
                            } else {
                                Toast.makeText(
                                    context.applicationContext,
                                    context.getString(R.string.settings_write_failed),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                    )
                }
                item(key = "alerts_device_capability") {
                    val isXiaomi = io.github.mangi.eta.agent.live.MiuiIslandFocus.isXiaomiDevice()
                    val islandReady = io.github.mangi.eta.agent.live.MiuiIslandFocus.islandTerminalSupported()
                    val promotedReady = android.os.Build.VERSION.SDK_INT >= 36 &&
                        android.os.Build.VERSION.SDK_INT_FULL >= android.os.Build.VERSION_CODES_FULL.BAKLAVA
                    val statusSummary = when (notifyStyle) {
                        LiveActivityStyle.NATIVE -> "当前为原生普通通知，不启用胶囊/岛形态"
                        LiveActivityStyle.XIAOMI_ISLAND ->
                            if (islandReady) "当前设备支持小米超级岛"
                            else if (isXiaomi) "小米焦点协议未就绪或未授权"
                            else "非小米机型，建议切到「官方实时活动 / 流体云」"
                        LiveActivityStyle.COLOROS_FLUID ->
                            if (promotedReady) "当前设备支持 Android 16+ 官方实时活动"
                            else "系统版本低于 Android 16，已自动退回原生通知"
                    }
                    io.github.mangi.eta.ui.adaptive.EtaClickableRow(
                        title = "当前设备实时通知状态",
                        summary = statusSummary,
                        leading = { PreferenceIcon(icon = Icons.Rounded.HealthAndSafety) },
                        showChevron = false,
                    )
                }
            }
        }
    }
}
