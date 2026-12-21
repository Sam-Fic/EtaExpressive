package io.github.mangi.eta.agent.live

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Looper
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.overlay.AgentOverlayStatus
import io.github.mangi.eta.agent.pickup.PickupCodeCompleteReceiver
import io.github.mangi.eta.agent.pickup.PickupCodeNotifier
import io.github.mangi.eta.agent.runtime.AgentExecutionService
import io.github.mangi.eta.agent.runtime.AgentRuntimeService
import io.github.mangi.eta.config.LiveActivityStyle
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.haptics.AppForeground
import io.github.mangi.eta.ui.haptics.ViewedConversation
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import java.time.Duration
import kotlin.math.pow

/**
 * 小米超级岛统一使用 param_v2 模板 16；运行卡按通知方式在私有焦点与官方 promoted 间互斥分流。
 * 字段值锚定 badnng/Hyper-pick-up-code 的模板 16 真机工作样本；思维流预览截断规则。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentLiveIslandTest {

    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        Prefs.initLocal(context)
        Prefs.localAgentPreferences()?.edit()?.clear()?.commit()
        Prefs.initLocal(context)
        ShadowBuild.reset()
        ShadowBuild.setBrand("Xiaomi")
        ShadowBuild.setManufacturer("Xiaomi")
        // 每个用例都回到「未 install」的单测默认态，避免 forceAppBackground 的残留跨用例泄漏。
        setForegroundState(installed = false)
        ViewedConversation.conversationId = null
        setExecutionState(null, null)
        AgentCompletionNotifier.cancelIslandTerminal(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        // 单测里系统级「通知总开关」默认关闭，通知链路的 areNotificationsEnabled() 门会静默
        // return——显式开启，否则横幅用例断言的是一条根本没执行的路径。
        shadowOf(manager).setNotificationsEnabled(true)
        manager.cancelAll()
    }

    @After
    fun tearDown() {
        setForegroundState(installed = false)
        ViewedConversation.conversationId = null
        setExecutionState(null, null)
        AgentCompletionNotifier.cancelIslandTerminal(context)
        context.getSystemService(NotificationManager::class.java).cancelAll()
        ShadowBuild.reset()
    }

    @Test
    fun pickupFocusParamMatchesTemplate16() {
        val v2 = JSONObject(
            MiuiIslandFocus.buildPickupFocusParam(
                ticker = "取码 1234",
                islandTitle = "1234",
                iconTextContent = "示例餐厅",
                hintTitle = "请及时取餐",
                actionTitle = "已取",
                targetPage = MainActivity::class.java.name,
                palette = IslandPalette.PickupFood,
            ),
        ).getJSONObject("param_v2")
        assertEquals(3, v2.getInt("protocol"))
        assertEquals("pickup", v2.getString("business"))
        assertFalse(v2.has("notifyId"))
        assertTrue(v2.getBoolean("enableFloat"))
        assertTrue(v2.getBoolean("isShowNotification"))
        assertTrue(v2.getBoolean("islandFirstFloat"))
        assertEquals(MiuiIslandFocus.PIC_PROFILE, v2.getString("aodPic"))
        assertEquals(2, v2.getJSONObject("param_island").getInt("islandProperty"))
        assertEquals("1234", v2.getJSONObject("iconTextInfo").getString("title"))
        assertEquals("示例餐厅", v2.getJSONObject("iconTextInfo").getString("content"))
        assertEquals("请及时取餐", v2.getJSONObject("hintInfo").getString("title"))
        assertPalette(v2, IslandPalette.PickupFood)
        assertEquals(MiuiIslandFocus.ACT_HINT_V2, v2.getJSONObject("hintInfo").getJSONObject("actionInfo").getString("action"))
        assertEquals(MainActivity::class.java.name, v2.getJSONObject("smallWindowInfo").getString("targetPage"))
    }

    @Test
    fun taskFocusParamUsesSameTemplate16WithAgentBusiness() {
        val v2 = JSONObject(
            MiuiIslandFocus.buildTaskFocusParam(
                ticker = "思考中",
                islandTitle = "思考中",
                iconTextContent = "Eta",
                hintTitle = "正在整理任务步骤",
                actionTitle = "补充",
                targetPage = MainActivity::class.java.name,
                palette = IslandPalette.AgentRunning,
            ),
        ).getJSONObject("param_v2")
        assertEquals(3, v2.getInt("protocol"))
        assertEquals("agent_task", v2.getString("business"))
        val smallArea = v2.getJSONObject("param_island").getJSONObject("smallIslandArea")
        assertEquals("思考中", smallArea.getJSONObject("imageTextInfoRight").getJSONObject("textInfo").getString("title"))
        assertEquals("正在整理任务步骤", v2.getJSONObject("hintInfo").getString("title"))
        assertEquals("补充", v2.getJSONObject("hintInfo").getJSONObject("actionInfo").getString("actionTitle"))
        assertPalette(v2, IslandPalette.AgentRunning)
    }

    @Test
    fun semanticPalettesAreDistinctAndReadable() {
        val palettes = listOf(
            IslandPalette.AgentRunning,
            IslandPalette.AgentCompleted,
            IslandPalette.AgentFailed,
            IslandPalette.AgentStopped,
            IslandPalette.PickupFood,
            IslandPalette.PickupDrink,
            IslandPalette.PickupExpress,
        )
        assertEquals(palettes.size, palettes.map { it.accentArgb }.toSet().size)
        assertEquals(palettes.size, palettes.map { it.containerArgb }.toSet().size)
        palettes.forEach { palette ->
            assertTrue(
                "按钮白字对比度不足：${palette.accentHex}",
                contrastRatio(palette.accentArgb, 0xFFFFFFFF.toInt()) >= 4.5,
            )
            assertTrue(
                "深色图形对比度不足：${palette.contentDarkHex}",
                contrastRatio(palette.containerArgb, palette.contentDarkArgb) >= 4.5,
            )
            assertTrue(
                "浅色主题提示对比度不足：${palette.contentLightHex}",
                contrastRatio(palette.containerArgb, palette.contentLightArgb) >= 4.5,
            )
        }
    }

    @Test
    fun template16ExtrasUseSingleWrapper() {
        val open = PendingIntent.getActivity(
            context,
            1,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val pics = MiuiIslandFocus.buildTemplate16Pics(context, null)
        assertEquals(1, pics.size())
        val innerPics = requireNotNull(pics.getBundle("miui.focus.pics"))
        assertTrue(innerPics.containsKey(MiuiIslandFocus.PIC_PROFILE))
        assertTrue(innerPics.containsKey(MiuiIslandFocus.PIC_ISLAND))
        assertTrue(innerPics.containsKey(MiuiIslandFocus.PIC_LARGE_V2))
        assertTrue(innerPics.containsKey(MiuiIslandFocus.PIC_HINT_CONTENT_V2))

        val actions = MiuiIslandFocus.buildTemplate16Actions("补充", open)
        assertEquals(1, actions.size())
        val innerActions = requireNotNull(actions.getBundle("miui.focus.actions"))
        assertTrue(innerActions.containsKey(MiuiIslandFocus.ACT_HINT_V2))
    }

    @Test
    fun executionUsesTemplate16WithoutPromotedOnXiaomi() {
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        val notification = executionNotification(AgentOverlayStatus.Reasoning)
        val param = notification.extras.getString("miui.focus.param")
        assertNotNull(param)
        val v2 = JSONObject(requireNotNull(param)).getJSONObject("param_v2")
        assertEquals(3, v2.getInt("protocol"))
        assertEquals("agent_task", v2.getString("business"))
        assertEquals(Notification.CATEGORY_PROGRESS, notification.category)
        assertNotEquals(
            context.getString(R.string.app_name),
            v2.getJSONObject("hintInfo").getString("title"),
        )
        assertEquals(IslandPalette.AgentRunning.accentArgb, notification.color)
        assertPalette(v2, IslandPalette.AgentRunning)
        assertTrue(notification.extras.containsKey("miui.focus.pics"))
        assertTrue(notification.extras.containsKey("miui.focus.actions"))
        assertFalse(notification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING))
        assertNull(notification.shortCriticalText)
        assertEquals(3, notification.actions.size)
        assertEquals("eta_execution_island", notification.channelId)
        assertEquals(
            NotificationManager.IMPORTANCE_HIGH,
            context.getSystemService(NotificationManager::class.java)
                .getNotificationChannel(notification.channelId).importance,
        )
        val pics = requireNotNull(notification.extras.getBundle("miui.focus.pics"))
        val taskIcon = requireNotNull(pics.getParcelable(MiuiIslandFocus.PIC_ISLAND, Icon::class.java))
        assertEquals(Icon.TYPE_BITMAP, taskIcon.type)
        assertEquals(taskIcon, pics.getParcelable(MiuiIslandFocus.PIC_PROFILE, Icon::class.java))
    }

    @Test
    fun newRunUsesFreshNotificationIdSoProcessIslandCanExpand() {
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        val service = controller.get()
        try {
            val idleId = shadowOf(service).lastForegroundNotificationId
            AgentExecutionService.beginRun(context, "conversation-one")
            shadowOf(Looper.getMainLooper()).idle()
            val firstRunId = shadowOf(service).lastForegroundNotificationId
            assertNotEquals(idleId, firstRunId)
            val firstRun = requireNotNull(shadowOf(service).lastForegroundNotification)
            assertNotNull(firstRun.extras.getString("miui.focus.param"))
            val firstOpen = shadowOf(requireNotNull(firstRun.contentIntent)).savedIntent
            assertEquals(MainActivity::class.java.name, firstOpen.component?.className)
            assertEquals(
                "conversation-one",
                firstOpen.getStringExtra(AgentCompletionNotifier.EXTRA_CONVERSATION_ID),
            )
            assertEquals(context.getString(R.string.live_pause), firstRun.actions[0].title.toString())
            assertEquals(context.getString(R.string.live_supplement), firstRun.actions[1].title.toString())
            assertEquals(context.getString(R.string.execution_stop), firstRun.actions[2].title.toString())
            assertEquals(
                AgentRuntimeService::class.java.name,
                shadowOf(firstRun.actions[0].actionIntent).savedIntent.component?.className,
            )
            assertEquals(
                AgentRuntimeService::class.java.name,
                shadowOf(firstRun.actions[1].actionIntent).savedIntent.component?.className,
            )
            assertEquals(
                AgentExecutionService::class.java.name,
                shadowOf(firstRun.actions[2].actionIntent).savedIntent.component?.className,
            )

            setExecutionState(null, null)
            AgentExecutionService.beginRun(context, "conversation-two")
            shadowOf(Looper.getMainLooper()).idle()
            val secondRunId = shadowOf(service).lastForegroundNotificationId
            assertNotEquals(firstRunId, secondRunId)
            val secondOpen = shadowOf(
                requireNotNull(requireNotNull(shadowOf(service).lastForegroundNotification).contentIntent),
            ).savedIntent
            assertEquals(
                "conversation-two",
                secondOpen.getStringExtra(AgentCompletionNotifier.EXTRA_CONVERSATION_ID),
            )
            assertNull(shadowOf(service.getSystemService(NotificationManager::class.java)).getNotification(firstRunId))
        } finally {
            setExecutionState(null, null)
            controller.destroy()
        }
    }

    @Test
    fun generatingAnswerKeepsProcessIslandAndStreamHint() {
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        val stream = AgentRunStreamTracker.Snapshot(
            phase = AgentRunStreamTracker.Phase.GENERATING,
            detail = "正在生成回答",
            expanded = "正在生成回答",
            startedAtElapsedRealtime = 1L,
            showChronometer = false,
        )
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        try {
            setExecutionState(AgentOverlayStatus.GeneratingAnswer, stream)
            val method = AgentExecutionService::class.java.declaredMethods.single { it.name == "notification" }
            method.isAccessible = true
            val notification = method.invoke(controller.get()) as Notification
            val v2 = JSONObject(requireNotNull(notification.extras.getString("miui.focus.param")))
                .getJSONObject("param_v2")
            val smallArea = v2.getJSONObject("param_island").getJSONObject("smallIslandArea")
            val title = smallArea.getJSONObject("imageTextInfoRight").getJSONObject("textInfo")
                .getString("title")
            assertEquals(context.getString(R.string.execution_chip_answering), title)
            assertEquals("正在生成回答", v2.getJSONObject("hintInfo").getString("title"))
        } finally {
            setExecutionState(null, null)
            controller.destroy()
        }
    }

    @Test
    fun executionUsesOnlyOfficialPromotedStyleForFluidCloud() {
        Prefs.putLiveActivityStyle(LiveActivityStyle.COLOROS_FLUID)
        val notification = executionNotification(AgentOverlayStatus.Reasoning)
        assertNull(notification.extras.getString("miui.focus.param"))
        assertFalse(notification.extras.containsKey("miui.focus.pics"))
        assertFalse(notification.extras.containsKey("miui.focus.actions"))
        assertNotNull(notification.shortCriticalText)
    }

    @Test
    fun executionNativeStyleAndDisabledMasterDoNotPromote() {
        Prefs.putLiveActivityStyle(LiveActivityStyle.NATIVE)
        assertNativeExecution(executionNotification(AgentOverlayStatus.Reasoning))

        Prefs.putLiveActivityStyle(LiveActivityStyle.COLOROS_FLUID)
        Prefs.putBoolean(Prefs.Keys.LIVE_ACTIVITY_ENABLE, false)
        assertNativeExecution(executionNotification(AgentOverlayStatus.Reasoning))
    }

    @Test
    fun executionFallsBackToNativeOnNonXiaomiDevice() {
        ShadowBuild.setBrand("google")
        ShadowBuild.setManufacturer("Google")
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        assertNativeExecution(executionNotification(AgentOverlayStatus.Reasoning))
    }

    @Test
    fun completionUsesTemplate16WithoutPromotedOnXiaomi() {
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        AgentCompletionNotifier.notifyIslandTerminal(
            context,
            AgentCompletionNotifier.TerminalKind.COMPLETED,
            "conversation",
            "任务完成",
        )
        val notification = requireNotNull(islandNotification())
        val param = notification.extras.getString("miui.focus.param")
        assertNotNull(param)
        val v2 = JSONObject(requireNotNull(param)).getJSONObject("param_v2")
        assertEquals(3, v2.getInt("protocol"))
        assertEquals("agent_task", v2.getString("business"))
        assertEquals(IslandPalette.AgentCompleted.accentArgb, notification.color)
        assertPalette(v2, IslandPalette.AgentCompleted)
        assertTrue(notification.extras.containsKey("miui.focus.pics"))
        assertTrue(notification.extras.containsKey("miui.focus.actions"))
        assertFalse(notification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING))
        assertNull(notification.shortCriticalText)
        val pics = requireNotNull(notification.extras.getBundle("miui.focus.pics"))
        val taskIcon = requireNotNull(pics.getParcelable(MiuiIslandFocus.PIC_ISLAND, Icon::class.java))
        assertEquals(Icon.TYPE_BITMAP, taskIcon.type)
        val open = shadowOf(requireNotNull(notification.contentIntent)).savedIntent
        assertEquals(
            "conversation",
            open.getStringExtra(AgentCompletionNotifier.EXTRA_CONVERSATION_ID),
        )
        val view = requireNotNull(
            notification.actions.singleOrNull { it.title.toString() == context.getString(R.string.island_action_view) },
        )
        assertEquals(
            "conversation",
            shadowOf(view.actionIntent).savedIntent.getStringExtra(AgentCompletionNotifier.EXTRA_CONVERSATION_ID),
        )
    }

    @Test
    fun completionIslandStaysUntilExplicitlyCancelled() {
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        AgentCompletionNotifier.notifyIslandTerminal(
            context,
            AgentCompletionNotifier.TerminalKind.COMPLETED,
            "conversation",
            "任务完成",
        )
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertNotNull(islandNotification())

        AgentCompletionNotifier.cancelIslandTerminal(context)
        assertNull(islandNotification())
    }

    @Test
    fun completionFluidCloudUsesOnlyOfficialPromotedStyle() {
        Prefs.putLiveActivityStyle(LiveActivityStyle.COLOROS_FLUID)
        assertTrue(
            AgentCompletionNotifier.notifyIslandTerminal(
                context,
                AgentCompletionNotifier.TerminalKind.COMPLETED,
                "conversation",
                "任务完成",
            ),
        )
        val notification = requireNotNull(islandNotification())
        assertNull(notification.extras.getString("miui.focus.param"))
        assertFalse(notification.extras.containsKey("miui.focus.pics"))
        assertFalse(notification.extras.containsKey("miui.focus.actions"))
        assertNotNull(notification.shortCriticalText)
    }

    // ── 岛/横幅互斥与点击收尾 ──────────────────────────────────────────

    @Test
    fun islandTerminalReportsUnavailableAndPostsNothing() {
        // 原生档：不上岛。
        Prefs.putLiveActivityStyle(LiveActivityStyle.NATIVE)
        assertFalse(postIsland("conversation"))
        // 超级岛档但非小米：焦点协议判定不过，同样落回「没发出去」。
        ShadowBuild.setBrand("google")
        ShadowBuild.setManufacturer("Google")
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        assertFalse(postIsland("conversation"))
        assertNull(islandNotification())
    }

    @Test
    fun islandSuccessSuppressesCompletionBanner() {
        // 真机复现过的双响场景：岛发成功就到此为止，不再叠一条普通横幅。
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        forceAppBackground()
        AgentCompletionNotifier.notifyTerminal(
            context,
            "conversation",
            AgentCompletionNotifier.TerminalKind.COMPLETED,
            "任务完成",
        )
        val manager = context.getSystemService(NotificationManager::class.java)
        assertEquals(1, islandPosts().size)
        assertNull(bannerNotification("conversation"))
        assertEquals(1, shadowOf(manager).allNotifications.size)
    }

    @Test
    fun nativeStyleStillPostsBannerOnly() {
        Prefs.putLiveActivityStyle(LiveActivityStyle.NATIVE)
        forceAppBackground()
        AgentCompletionNotifier.notifyTerminal(
            context,
            "conversation",
            AgentCompletionNotifier.TerminalKind.COMPLETED,
            "任务完成",
        )
        val manager = context.getSystemService(NotificationManager::class.java)
        val banner = requireNotNull(bannerNotification("conversation"))
        // autoCancel 没有公开 getter，只能查标志位（Notification.FLAG_AUTO_CANCEL）。
        assertTrue(banner.flags and Notification.FLAG_AUTO_CANCEL != 0)
        assertEquals(
            "conversation",
            shadowOf(requireNotNull(banner.contentIntent)).savedIntent
                .getStringExtra(AgentCompletionNotifier.EXTRA_CONVERSATION_ID),
        )
        assertTrue(islandPosts().isEmpty())
        assertEquals(1, shadowOf(manager).allNotifications.size)
    }

    @Test
    fun failedAndStoppedPostIslandWithTheirOwnPalette() {
        // 三种终态同一条岛通道，只换文案与语义色；岛发成功就不再叠横幅。
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        forceAppBackground()
        listOf(
            AgentCompletionNotifier.TerminalKind.FAILED to IslandPalette.AgentFailed,
            AgentCompletionNotifier.TerminalKind.STOPPED to IslandPalette.AgentStopped,
        ).forEach { (kind, palette) ->
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.cancelAll()
            AgentCompletionNotifier.cancelIslandTerminal(context)
            AgentCompletionNotifier.notifyTerminal(context, "conversation-$kind", kind, "收尾")
            val island = requireNotNull(islandPosts().singleOrNull()) { kind.toString() }
            assertEquals(kind.toString(), palette.accentArgb, island.color)
            assertEquals(
                kind.toString(),
                context.getString(
                    when (kind) {
                        AgentCompletionNotifier.TerminalKind.FAILED -> R.string.island_terminal_failed
                        else -> R.string.island_terminal_stopped
                    },
                ),
                island.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            )
            assertTrue(kind.toString(), island.extras.containsKey("miui.focus.param"))
            assertNull(kind.toString(), bannerNotification("conversation-$kind"))
            assertEquals(kind.toString(), 1, shadowOf(manager).allNotifications.size)
        }
    }

    @Test
    fun notificationTapDismissesIslandAndOwnConversationBanner() {
        // 点岛/点横幅进会话：本轮的岛与横幅一起收掉（抵达路径只有 updateNotificationTarget）。
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        forceAppBackground()
        AgentCompletionNotifier.notifyTerminal(context, "conversation", AgentCompletionNotifier.TerminalKind.COMPLETED, "任务完成")
        // 旁支：另一个会话还挂着「等你回答」横幅，不该被这一次点击顺带抹掉。
        AgentCompletionNotifier.notifyQuestionWaiting(context, "other", "在等回答")
        val manager = context.getSystemService(NotificationManager::class.java)
        assertEquals(2, shadowOf(manager).allNotifications.size)

        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val update = MainActivity::class.java.getDeclaredMethod("updateNotificationTarget", Intent::class.java)
            .apply { isAccessible = true }
        val conversationTarget = MainActivity::class.java.getDeclaredMethod("getLiveTargetConversationId")
            .apply { isAccessible = true }
        val tap = Intent().putExtra(AgentCompletionNotifier.EXTRA_CONVERSATION_ID, "conversation")
        update.invoke(activity, tap)

        assertFalse(tap.hasExtra(AgentCompletionNotifier.EXTRA_CONVERSATION_ID))
        assertEquals("conversation", conversationTarget.invoke(activity))
        // 岛是固定单槽：无条件撤；横幅按派生 id 精确撤，别的会话的原样留着。
        assertTrue(islandPosts().isEmpty())
        assertNull(bannerNotification("conversation"))
        assertNotNull(bannerNotification("other"))
        assertEquals(1, shadowOf(manager).allNotifications.size)
    }

    @Test
    fun questionWaitingBannerIsNotSubjectToIslandSuppression() {
        // 等待提醒自带岛形态（同一条通知），与终态岛各走各的槽，因此不受岛去重影响。
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        forceAppBackground()
        AgentCompletionNotifier.notifyQuestionWaiting(context, "conversation", "在等回答")
        assertNotNull(bannerNotification("conversation"))
    }

    @Test
    fun questionWaitingStacksIslandOntoTheRingingBanner() {
        // 上岛但不换渠道：eta_island 是静音档，「需要你回去处理」的提醒必须留在会响铃振动的
        // eta_completion 上，岛参数就地叠在同一条通知里；也不占终态岛的轮换单槽。
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        forceAppBackground()
        AgentCompletionNotifier.notifyQuestionWaiting(context, "conversation", "要选哪个方案？")
        val notification = requireNotNull(bannerNotification("conversation"))
        assertEquals("eta_completion", notification.channelId)
        assertEquals(IslandPalette.AgentWaiting.accentArgb, notification.color)
        // 可滑走：等待提醒不该做成 ongoing 常驻（回答/取消由 cancelQuestionWaiting 精确撤）。
        assertEquals(0, notification.flags and Notification.FLAG_ONGOING_EVENT)
        val param = requireNotNull(notification.extras.getString("miui.focus.param"))
        val v2 = JSONObject(param).getJSONObject("param_v2")
        assertEquals("agent_task", v2.getString("business"))
        assertEquals(
            context.getString(R.string.island_question_title),
            v2.getJSONObject("iconTextInfo").getString("title"),
        )
        // 只有一枚，且它不在岛渠道上——不存在「静音岛 + 响铃横幅」双份。
        assertTrue(islandPosts().isEmpty())
        assertEquals(1, shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.size)
    }

    @Test
    fun questionWaitingFallsBackToPlainBannerWhenIslandUnavailable() {
        // 原生档拿不到岛形态，横幅必须原样可用（不带焦点参数、也不套 promoted）。
        Prefs.putLiveActivityStyle(LiveActivityStyle.NATIVE)
        forceAppBackground()
        AgentCompletionNotifier.notifyQuestionWaiting(context, "plain", "在等回答")
        val notification = requireNotNull(bannerNotification("plain"))
        assertNull(notification.extras.getString("miui.focus.param"))
        assertFalse(notification.extras.containsKey(Notification.EXTRA_REQUEST_PROMOTED_ONGOING))
        assertEquals("eta_completion", notification.channelId)
    }

    @Test
    fun islandTerminalSupersedesStaleQuestionBanner() {
        // 派发子会话还没答时挂着「等你回答」横幅；父 run 完成改走岛、不再发横幅，
        // 但同一 tag+id 的旧横幅必须显式收掉——旧口径是终态横幅原地覆盖它，漏了就会挂到用户点开。
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        forceAppBackground()
        AgentCompletionNotifier.notifyQuestionWaiting(context, "conversation", "在等回答")
        assertNotNull(bannerNotification("conversation"))
        AgentCompletionNotifier.notifyTerminal(
            context,
            "conversation",
            AgentCompletionNotifier.TerminalKind.COMPLETED,
            "任务完成",
        )
        assertNull(bannerNotification("conversation"))
        assertEquals(1, islandPosts().size)
        assertEquals(1, shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.size)
    }

    @Test
    fun completionAlertToggleSilencesIslandAndEveryBanner() {
        // 「完成后提醒」关掉的是整族提醒：岛优先只是形态选择，不是绕过开关的后门。
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        Prefs.putBoolean(Prefs.Keys.LIVE_ACTIVITY_COMPLETION_BANNER, false)
        forceAppBackground()
        assertFalse(postIsland("conversation"))
        listOf(
            AgentCompletionNotifier.TerminalKind.COMPLETED,
            AgentCompletionNotifier.TerminalKind.FAILED,
            AgentCompletionNotifier.TerminalKind.STOPPED,
        ).forEach { kind ->
            AgentCompletionNotifier.notifyTerminal(context, "conversation", kind, "收尾")
        }
        AgentCompletionNotifier.notifyQuestionWaiting(context, "conversation", "在等回答")
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue(islandPosts().isEmpty())
        assertNull(bannerNotification("conversation"))
        assertEquals(0, shadowOf(manager).allNotifications.size)
    }

    @Test
    fun consecutiveTerminalsRotateIslandIdSoSecondOneStillExpands() {
        // 真机定稿：同 id 更新永不展开。连续两单若都压在同一 id 上，加上横幅已被去重，
        // 第二单就彻底静默——所以每次终态换 id，并且仍然只留一枚（单槽）。
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        forceAppBackground()
        assertTrue(postIsland("conversation-one"))
        val first = trackedIslandId()
        assertEquals(1, islandPosts().size)

        assertTrue(postIsland("conversation-two"))
        val second = trackedIslandId()
        assertNotEquals(first, second)
        assertEquals(1, islandPosts().size)
    }

    @Test
    fun islandDismissSweepsChannelEvenWhenTrackedIdIsLost() {
        // 进程被杀后内存里的占槽 id 没了，通知仍挂在 SystemUI 上：清扫必须按渠道兜底。
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        forceAppBackground()
        assertTrue(postIsland("conversation"))
        assertEquals(1, islandPosts().size)

        setTrackedIslandId(-1)
        AgentCompletionNotifier.dismissOnConversationOpened(context, "conversation")
        assertTrue(islandPosts().isEmpty())
    }

    /**
     * 挂在岛渠道上的通知。
     *
     * 岛终态带 tag 且 id 会轮换，`getNotification(id)`（null tag）取不到，一律按渠道取件。
     * 执行卡走 eta_execution_island、取码岛走 pickup_code_island_v2，都不会混进来。
     */
    private fun islandPosts(): List<Notification> =
        shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications
            .filter { it.channelId == "eta_island" }

    /** 内存里记录的占槽 id（-1 表示没有）。 */
    private fun trackedIslandId(): Int = islandIdField().getInt(AgentCompletionNotifier)

    private fun setTrackedIslandId(value: Int) = islandIdField().setInt(AgentCompletionNotifier, value)

    private fun islandIdField(): java.lang.reflect.Field =
        AgentCompletionNotifier::class.java.getDeclaredField("islandNotificationId").apply { isAccessible = true }

    /**
     * 按 tag+id 取完成/等待横幅。
     *
     * Robolectric 把带 tag 的通知单独存键，`getNotification(id)`（null tag）取不到，
     * 早先的断言因此恒为 null——看着像「横幅没发」，其实是断言查错了抽屉。
     */
    private fun bannerNotification(conversationId: String): Notification? =
        context.getSystemService(NotificationManager::class.java)
            .let { shadowOf(it).getNotification(AgentCompletionNotifier.NOTIFICATION_TAG, bannerId(conversationId)) }

    /** 岛终态首发（COMPLETED），返回是否真正上岛。 */
    private fun postIsland(conversationId: String): Boolean =
        AgentCompletionNotifier.notifyIslandTerminal(
            context,
            AgentCompletionNotifier.TerminalKind.COMPLETED,
            conversationId,
            "任务完成",
        )

    /** 完成横幅的派生 id（与 AgentCompletionNotifier.notificationId 同式）。 */
    private fun bannerId(conversationId: String): Int =
        20000 + (conversationId.hashCode() and Int.MAX_VALUE) % 10000

    @Test
    fun viewingThisConversationSuppressesIslandAndBanner() {
        // 前台抑制从「整个应用在前台」收窄到「正看着这一路会话」：看的就是它时岛与横幅都不发。
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        setForegroundViewing("conversation")
        AgentCompletionNotifier.notifyTerminal(
            context,
            "conversation",
            AgentCompletionNotifier.TerminalKind.COMPLETED,
            "任务完成",
        )
        AgentCompletionNotifier.notifyQuestionWaiting(context, "conversation", "在等回答")
        assertFalse(postIsland("conversation"))
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue(islandPosts().isEmpty())
        assertNull(bannerNotification("conversation"))
        assertEquals(0, shadowOf(manager).allNotifications.size)
    }

    @Test
    fun otherConversationsStillNotifyWhileViewingOne() {
        // 看的是 A，B 的终态/提问照发——旧口径「前台一律不发」会把多会话并跑的结果全吞掉。
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        setForegroundViewing("viewing")
        AgentCompletionNotifier.notifyTerminal(
            context,
            "background-run",
            AgentCompletionNotifier.TerminalKind.COMPLETED,
            "任务完成",
        )
        assertEquals(1, islandPosts().size)
        AgentCompletionNotifier.notifyQuestionWaiting(context, "waiting", "在等回答")
        assertNotNull(bannerNotification("waiting"))
        assertNull(bannerNotification("viewing"))
    }

    /** 强制「Eta 在前台且正看着 [conversationId]」：可见集非空 + 登记查看会话。 */
    private fun setForegroundViewing(conversationId: String?) {
        AppForeground::class.java.getDeclaredField("installed")
            .apply { isAccessible = true }.setBoolean(AppForeground, true)
        @Suppress("UNCHECKED_CAST")
        val visible = AppForeground::class.java.getDeclaredField("visible")
            .apply { isAccessible = true }.get(AppForeground) as MutableSet<Int>
        visible.clear()
        visible.add(1)
        ViewedConversation.conversationId = conversationId
    }

    /**
     * 强制「Eta 在后台」：[AppForeground] 未 install 时 isForeground 恒 true，
     * 横幅链路会在前台早退上静默返回，测试就会断言到一条空路径。
     * installed 置真 + visible 清空即为后台；只碰字段，不注册真实的生命周期回调。
     */
    private fun forceAppBackground() {
        setForegroundState(installed = true)
    }

    private fun setForegroundState(installed: Boolean) {
        AppForeground::class.java.getDeclaredField("installed")
            .apply { isAccessible = true }.setBoolean(AppForeground, installed)
        @Suppress("UNCHECKED_CAST")
        val visible = AppForeground::class.java.getDeclaredField("visible")
            .apply { isAccessible = true }.get(AppForeground) as MutableSet<Int>
        visible.clear()
    }

    @Test
    fun islandStateGlyphsBuildTilesWithoutFallingBackToAppIcon() {
        // 四种状态各一颗字形：能解析、能画进圆砖。typeTileIcon 拿不到图形会返回 null，
        // 调用方随即退回 ic_notification（TYPE_RESOURCE）——所以下面这条 TYPE_BITMAP 断言
        // 同时钉住「资源名没写错」和「vector 没写坏」，这两类错误在真机上只表现为图标不变。
        val glyphs = listOf(
            R.drawable.ic_task_type_agent,
            R.drawable.ic_task_state_done,
            R.drawable.ic_task_state_failed,
            R.drawable.ic_task_state_stopped,
            R.drawable.ic_task_state_waiting,
        )
        assertEquals(5, glyphs.distinct().size)
        glyphs.forEach { glyph ->
            val icon = requireNotNull(
                MiuiIslandFocus.typeTileIcon(context, glyph, IslandPalette.AgentCompleted),
                { context.resources.getResourceName(glyph) },
            )
            assertEquals(context.resources.getResourceName(glyph), Icon.TYPE_BITMAP, icon.type)
        }
    }

    private fun assertNativeExecution(notification: Notification) {
        assertEquals(IslandPalette.AgentRunning.accentArgb, notification.color)
        assertNull(notification.extras.getString("miui.focus.param"))
        assertFalse(notification.extras.containsKey("miui.focus.pics"))
        assertFalse(notification.extras.containsKey("miui.focus.actions"))
        assertFalse(notification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING))
        assertNull(notification.shortCriticalText)
        assertEquals("eta_execution", notification.channelId)
    }

    private fun executionNotification(status: AgentOverlayStatus): Notification {
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        return try {
            setExecutionState(status, null)
            val method = AgentExecutionService::class.java.declaredMethods.single { it.name == "notification" }
            method.isAccessible = true
            method.invoke(controller.get()) as Notification
        } finally {
            setExecutionState(null, null)
            controller.destroy()
        }
    }

    private fun setExecutionState(
        status: AgentOverlayStatus?,
        stream: AgentRunStreamTracker.Snapshot?,
        conversationId: String? = null,
    ) {
        AgentExecutionService::class.java.getDeclaredField("runStatus")
            .apply { isAccessible = true }.set(null, status)
        AgentExecutionService::class.java.getDeclaredField("runStream")
            .apply { isAccessible = true }.set(null, stream)
        AgentExecutionService::class.java.getDeclaredField("runConversationId")
            .apply { isAccessible = true }.set(null, conversationId)
    }

    private fun islandNotification(): Notification? =
        shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.singleOrNull()

    @Test
    fun pickupIslandUsesOrderTypePaletteEverywhere() {
        Prefs.putLiveActivityStyle(LiveActivityStyle.XIAOMI_ISLAND)
        val manager = context.getSystemService(NotificationManager::class.java)
        val cases = listOf(
            "餐食" to IslandPalette.PickupFood,
            "饮品" to IslandPalette.PickupDrink,
            "快递" to IslandPalette.PickupExpress,
        )
        cases.forEach { (orderType, palette) ->
            val code = "code-$orderType"
            PickupCodeNotifier.notifyNewCode(context, code, orderType, "示例品牌", null)
            val notification = requireNotNull(shadowOf(manager).getNotification(code.hashCode()))
            assertEquals(palette.accentArgb, notification.color)
            val v2 = JSONObject(requireNotNull(notification.extras.getString("miui.focus.param")))
                .getJSONObject("param_v2")
            assertPalette(v2, palette)
            val pics = requireNotNull(notification.extras.getBundle("miui.focus.pics"))
            assertEquals(
                Icon.TYPE_BITMAP,
                requireNotNull(pics.getParcelable(MiuiIslandFocus.PIC_ISLAND, Icon::class.java)).type,
            )
        }
    }

    @Test
    fun nativePickupUsesOrderTypeAccent() {
        Prefs.putLiveActivityStyle(LiveActivityStyle.NATIVE)
        val manager = context.getSystemService(NotificationManager::class.java)
        val cases = listOf(
            "餐食" to IslandPalette.PickupFood,
            "饮品" to IslandPalette.PickupDrink,
            "快递" to IslandPalette.PickupExpress,
            "未知品类" to IslandPalette.PickupFood,
        )
        cases.forEach { (orderType, palette) ->
            val code = "native-$orderType"
            PickupCodeNotifier.notifyNewCode(context, code, orderType, null, null)
            assertEquals(palette.accentArgb, requireNotNull(shadowOf(manager).getNotification(code.hashCode())).color)
        }
    }

    @Test
    fun pickupNotificationOpensListWhileDoneActionStaysBroadcast() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val cases = listOf(
            LiveActivityStyle.NATIVE to "pickup-open-native",
            LiveActivityStyle.XIAOMI_ISLAND to "pickup-open-island",
            LiveActivityStyle.COLOROS_FLUID to "pickup-open-fluid",
        )
        cases.forEach { (style, code) ->
            manager.cancelAll()
            Prefs.putLiveActivityStyle(style)
            PickupCodeNotifier.notifyNewCode(context, code, "餐食", "示例品牌", null)
            val notification = requireNotNull(shadowOf(manager).getNotification(code.hashCode()))
            val open = shadowOf(requireNotNull(notification.contentIntent)).savedIntent
            assertEquals(MainActivity::class.java.name, open.component?.className)
            assertTrue(open.getBooleanExtra(PickupCodeNotifier.EXTRA_OPEN_PICKUP_CODES, false))

            when (style) {
                LiveActivityStyle.NATIVE -> {
                    val done = notification.actions.single()
                    assertEquals(context.getString(R.string.pickup_action_mark_done), done.title.toString())
                    assertPickupDoneAction(done, code)
                }
                LiveActivityStyle.XIAOMI_ISLAND -> {
                    val actions = requireNotNull(notification.extras.getBundle("miui.focus.actions"))
                    val done = requireNotNull(
                        actions.getParcelable(MiuiIslandFocus.ACT_HINT_V2, Notification.Action::class.java),
                    )
                    assertEquals(context.getString(R.string.pickup_island_action_done), done.title.toString())
                    assertPickupDoneAction(done, code)
                }
                LiveActivityStyle.COLOROS_FLUID -> {
                    val done = notification.actions.single {
                        it.title.toString() == context.getString(R.string.pickup_action_mark_done)
                    }
                    assertPickupDoneAction(done, code)
                    val view = notification.actions.single {
                        it.title.toString() == context.getString(R.string.island_action_view)
                    }
                    assertTrue(
                        shadowOf(view.actionIntent).savedIntent
                            .getBooleanExtra(PickupCodeNotifier.EXTRA_OPEN_PICKUP_CODES, false),
                    )
                }
            }
        }
    }

    @Test
    fun notificationTargetExtrasAreConsumedOnceAndRepeatPickupClicksAdvanceToken() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val update = MainActivity::class.java.getDeclaredMethod("updateNotificationTarget", Intent::class.java)
            .apply { isAccessible = true }
        val pickupToken = MainActivity::class.java.getDeclaredMethod("getOpenPickupCodesRequest")
            .apply { isAccessible = true }
        val conversationTarget = MainActivity::class.java.getDeclaredMethod("getLiveTargetConversationId")
            .apply { isAccessible = true }

        val pickupIntent = Intent().putExtra(PickupCodeNotifier.EXTRA_OPEN_PICKUP_CODES, true)
        update.invoke(activity, pickupIntent)
        assertFalse(pickupIntent.hasExtra(PickupCodeNotifier.EXTRA_OPEN_PICKUP_CODES))
        assertEquals(1, pickupToken.invoke(activity))
        update.invoke(activity, pickupIntent)
        assertEquals(1, pickupToken.invoke(activity))
        update.invoke(activity, Intent().putExtra(PickupCodeNotifier.EXTRA_OPEN_PICKUP_CODES, true))
        assertEquals(2, pickupToken.invoke(activity))

        val conversationIntent = Intent()
            .putExtra(AgentCompletionNotifier.EXTRA_CONVERSATION_ID, "conversation-target")
        update.invoke(activity, conversationIntent)
        assertFalse(conversationIntent.hasExtra(AgentCompletionNotifier.EXTRA_CONVERSATION_ID))
        assertEquals("conversation-target", conversationTarget.invoke(activity))
    }

    private fun assertPickupDoneAction(action: Notification.Action, code: String) {
        val intent = shadowOf(action.actionIntent).savedIntent
        assertEquals(PickupCodeCompleteReceiver::class.java.name, intent.component?.className)
        assertEquals(PickupCodeCompleteReceiver.ACTION, intent.action)
        assertEquals(code, intent.getStringExtra(PickupCodeCompleteReceiver.EXTRA_CODE))
        assertFalse(intent.getBooleanExtra(PickupCodeNotifier.EXTRA_OPEN_PICKUP_CODES, false))
    }

    private fun assertPalette(v2: JSONObject, palette: IslandPalette) {
        val hint = v2.getJSONObject("hintInfo")
        assertEquals(palette.contentLightHex, hint.getString("colorContent"))
        assertEquals(palette.contentDarkHex, hint.getString("colorContentDark"))
        assertEquals(palette.containerHex, hint.getString("colorContentBg"))
        val action = hint.getJSONObject("actionInfo")
        assertEquals(palette.accentHex, action.getString("actionBgColor"))
        assertEquals(palette.accentHex, action.getString("actionBgColorDark"))
    }

    private fun contrastRatio(firstArgb: Int, secondArgb: Int): Double {
        fun luminance(argb: Int): Double {
            fun linearize(channel: Int): Double {
                val value = channel / 255.0
                return if (value <= 0.04045) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
            }
            val red = linearize((argb shr 16) and 0xFF)
            val green = linearize((argb shr 8) and 0xFF)
            val blue = linearize(argb and 0xFF)
            return 0.2126 * red + 0.7152 * green + 0.0722 * blue
        }
        val first = luminance(firstArgb)
        val second = luminance(secondArgb)
        return (maxOf(first, second) + 0.05) / (minOf(first, second) + 0.05)
    }

    @Test
    fun previewTakesLastNonBlankLineWithTailEllipsis() {
        assertEquals("hello", AgentRunStreamTracker.extractSingleLinePreview("first\nsecond\nhello"))
        assertEquals("", AgentRunStreamTracker.extractSingleLinePreview("   "))
        val preview = AgentRunStreamTracker.extractSingleLinePreview("x".repeat(100))
        assertEquals(43, preview.length) // "…" + 42
        assertTrue(preview.startsWith("…"))
    }

    @Test
    fun tailTruncatesWithEllipsisPrefix() {
        val tail = AgentRunStreamTracker.extractTail("y".repeat(400))
        assertEquals(321, tail.length) // "…" + 320
        assertTrue(tail.startsWith("…"))
        assertEquals("y".repeat(320), tail.drop(1))
        assertEquals(300, AgentRunStreamTracker.extractTail("y".repeat(300)).length)
    }

    @Test
    fun toolPreviewPrefersCommandAndCollapsesLines() {
        assertEquals("adb shell ls", AgentRunStreamTracker.formatToolPreview("adb\nshell ls", "args"))
        assertEquals("args", AgentRunStreamTracker.formatToolPreview(null, "args"))
        assertEquals("", AgentRunStreamTracker.formatToolPreview(null, "  "))
        val preview = AgentRunStreamTracker.formatToolPreview("z".repeat(50), "")
        assertEquals("z".repeat(42) + "…", preview)
    }
}
