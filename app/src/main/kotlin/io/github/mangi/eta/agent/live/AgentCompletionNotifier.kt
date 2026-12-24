package io.github.mangi.eta.agent.live

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import io.github.mangi.eta.R
import io.github.mangi.eta.config.LiveActivityStyle
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.haptics.ViewedConversation

/**
 * 任务完成横幅：Agent run 终态的独立系统通知。
 *
 * 与执行卡（[io.github.mangi.eta.agent.runtime.AgentExecutionService]）分开
 * 发布：独立 id 由会话派生，避免同 id 更新被系统静默合并——HyperOS / ColorOS 的岛对
 * 「新 id 首发」才渲染展开横幅。DEFAULT 渠道带声音振动，把终态提示出岛外。
 *
 * 正看着就不响：Eta 在前台且用户看的就是这一路会话时，结果已经摊在眼前；看的是别的会话照发
 * （见 [ViewedConversation]）。未授权通知或开关关闭时静默跳过。
 */
internal object AgentCompletionNotifier {
    private const val TAG = "AgentCompletionNotifier"

    enum class TerminalKind { COMPLETED, FAILED, STOPPED }

    /** 点击横幅或岛回跳会话的 extra；MainActivity 消费后直达该会话。 */
    const val EXTRA_CONVERSATION_ID = "io.github.mangi.eta.extra.LIVE_COMPLETION_CONVERSATION_ID"

    private const val CHANNEL = "eta_completion"
    /** tag 命名空间隔离：会话 hashCode 可能与本应用其他裸 id 通知（如定时发送）撞号。 internal 只为单测按 tag+id 精确取件。 */
    internal const val NOTIFICATION_TAG = "eta_live_completion"
    private const val ID_BASE = 20000
    private const val ID_RANGE = 10000

    /**
     * 终态提醒的唯一入口：先试岛终态，岛真正发出去就到此为止；岛不可用才落普通横幅。
     *
     * conversationId 用于通知 id 派生与点击回跳。真机复现过「完成横幅 + 超级岛双响」，
     * 用户看到两条重复提醒，故岛与横幅互斥而非并行（原并行口径已废弃）。
     *
     * 「完成后提醒」开关（[Prefs.Keys.LIVE_ACTIVITY_COMPLETION_BANNER]）管的是这一族提醒的
     * 整体，不是只管横幅：岛优先只是呈现形态的选择，不是绕过开关的后门。开关关闭后
     * COMPLETED / FAILED / STOPPED 与「等你回答」一条都不发（岛侧的门在 [notifyIslandTerminal]）。
     */
    fun notifyTerminal(context: Context, conversationId: String, kind: TerminalKind, summary: String) {
        // 到终态了，这一路挂着的「等你回答」就作废：无论接下来是发岛、发横幅，还是被开关和
        // 「正看着」抑制掉，都不能把它留在屏幕上——横幅路径靠同 tag+id 原地覆盖，岛路径与
        // 抑制路径没有那次覆盖，必须在这里显式撤（旧口径终态横幅总是发，所以从没暴露过）。
        cancelBanner(context, conversationId)
        // 岛优先去重：岛真正发出去就不叠横幅。两者共用同一道「正看着这一路会话」早退
        // （见 [notifyIslandTerminal]），所以后台完成、稍后回到前台时岛仍在——判定发生在发送时刻。
        if (notifyIslandTerminal(context, kind, conversationId, summary)) return
        if (!Prefs.isEnabled(Prefs.Keys.LIVE_ACTIVITY_ENABLE)) return
        if (!Prefs.isEnabled(Prefs.Keys.LIVE_ACTIVITY_COMPLETION_BANNER)) return
        if (ViewedConversation.isBeingViewed(conversationId)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        ensureChannel(context, manager)
        val id = notificationId(conversationId)
        val open = PendingIntent.getActivity(
            context, id,
            Intent(context, MainActivity::class.java).putExtra(EXTRA_CONVERSATION_ID, conversationId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = context.getString(kind.titleRes)
        // 锁屏公开版只显示状态：摘要是模型输出，可能含对话/代码/个人信息，不上锁屏。
        val publicVersion = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(kind.palette.accentArgb)
            .setContentTitle(title)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(kind.palette.accentArgb)
            .setContentTitle(title)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
        // 横幅摘要上限原先在调用方（postTerminalOverlay），岛去重后统一在这里截，
        // 岛仍拿全量 summary 提首行（见 [notifyIslandTerminal] 的 hintTitle）。
        val text = summary.take(60).trim()
        if (text.isNotBlank()) {
            builder.setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
        }
        manager.notify(NOTIFICATION_TAG, id, builder.build())
    }

    /** 同一会话的终态共用一个 id：迟到重发只刷新横幅，不叠两张。 */
    private fun notificationId(conversationId: String): Int =
        ID_BASE + (conversationId.hashCode() and Int.MAX_VALUE) % ID_RANGE

    // ── 子会话提问提醒（横幅就地叠岛）──────────────────────────────────

    /**
     * 派发子会话调用 ask_user 后的「等你回答」提醒：与终态横幅同一渠道、同一 id 派生，
     * 因此随后的终态横幅会原地覆盖它；[notifyTerminal] 一进来就先显式 [cancelBanner]，
     * 所以走岛或被抑制时也不会把它挂在一个已经结束的任务上。
     * RESOLVED 时由 [cancelQuestionWaiting] 主动撤销。
     * 「完成后提醒」是这一族提醒（含岛终态）的总闸，本档跟着它走，不另设设置面；
     * 只在看的就是这一路会话时静默——调度台卡片与抽屉角标已经在屏幕上。
     *
     * 岛形态就地叠在这同一条通知上（渠道仍是会响铃振动的 eta_completion），因此它既不参与
     * 终态岛的单槽轮换与去重，也不受岛渠道静音的影响：展开与出声同时成立。
     * 点击它同样会经 [dismissOnConversationOpened] 顺手清掉岛槽——通常是空操作，
     * 因为 [cancelIslandTerminal] 已在开跑时清过槽。
     */
    fun notifyQuestionWaiting(context: Context, conversationId: String, summary: String) {
        if (!Prefs.isEnabled(Prefs.Keys.LIVE_ACTIVITY_ENABLE)) return
        if (!Prefs.isEnabled(Prefs.Keys.LIVE_ACTIVITY_COMPLETION_BANNER)) return
        if (ViewedConversation.isBeingViewed(conversationId)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        ensureChannel(context, manager)
        val id = notificationId(conversationId)
        val open = PendingIntent.getActivity(
            context, id,
            Intent(context, MainActivity::class.java).putExtra(EXTRA_CONVERSATION_ID, conversationId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = context.getString(R.string.live_question_waiting_title)
        // 锁屏公开版只提示「有一个问题等你回答」，不展示问题原文。
        val publicVersion = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(IslandPalette.AgentWaiting.accentArgb)
            .setContentTitle(title)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(IslandPalette.AgentWaiting.accentArgb)
            .setContentTitle(title)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
        val text = summary.trim()
        if (text.isNotBlank()) {
            builder.setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
        }
        // 等待回答同样上岛，但**不换渠道**：eta_island 是静音档（岛展开本就不出声），而「需要你
        // 操作、且会一直卡到回答为止」的提醒必须留在会响铃振动的 eta_completion 上——把形态
        // 升级到岛不该以丢掉声音为代价。岛参数只加在这条横幅自身，撤销仍走横幅那套 tag+id
        // （[cancelQuestionWaiting]）：每个会话各占一枚、互不覆盖，也不进终态岛的轮换单槽。
        // 流体云档在这里等于空操作——官方 promoted 只对 ongoing 通知生效，而本档刻意保持可滑走，
        // 于是它退回响铃横幅；真机确认需要常驻再改。
        availableIslandStyle()?.let { style ->
            applyIslandPresentation(
                context = context,
                builder = builder,
                style = style,
                palette = IslandPalette.AgentWaiting,
                islandTitle = context.getString(R.string.island_question_title),
                hintTitle = text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
                    .take(16).ifBlank { context.getString(R.string.app_name) },
                open = open,
                glyphRes = R.drawable.ic_task_state_waiting,
                useProgressStyle = false,
            )
        }
        manager.notify(NOTIFICATION_TAG, id, builder.build())
    }

    /** 子会话提问已回答/取消/中断：撤掉等待横幅（与等待横幅同 tag+id）。 */
    fun cancelQuestionWaiting(context: Context, conversationId: String) = cancelBanner(context, conversationId)

    /**
     * 撤掉本会话在横幅槽（tag + 会话派生 id）上的那一条：完成横幅与等待横幅共用它。
     * 只碰横幅槽，不动岛终态（岛的 id 会轮换，撤销走 [cancelIslandNotifications]）。
     */
    private fun cancelBanner(context: Context, conversationId: String) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)
                ?.cancel(NOTIFICATION_TAG, notificationId(conversationId))
        }
    }

    // ── 岛终态（实时活动提醒）──────────────────────────────────────
    // Number444 fork 真机定稿：岛「展开」只能跟着新 id 首发 alert 走（同 id 更新永不展开），
    // 且需频道在系统设置里开启「悬浮通知」。终态在 eta_island 频道（静音 DEFAULT）首发，
    // HyperOS 渲染为岛展开。既然「同 id 不展开」，连续两单就不能都压在同一个 id 上——
    // 第二单只会就地更新，叠加下面的横幅去重等于彻底静默，因此每次终态换 id 并先撤上一枚
    // （与 AgentExecutionService.beginRun 给执行卡换 id 同源的真机结论）。
    // ongoing 岛滑不掉，撤销有两个入口：点击回跳抵达会话时（[dismissOnConversationOpened]，
    // 由 MainActivity 调用）与新 run 开跑时（[cancelIslandTerminal]，由 beginRun 调用）；不设定时撤销。
    // 三种终态（完成/失败/停止）同一条岛通道，只换文案与语义色（[TerminalKind.islandRes] /
    // [TerminalKind.palette]）——岛优先之后它是终态的主要出口，只放行 COMPLETED 会让失败
    // 悄悄退化成横幅、停止退化成执行卡收尾。岛发成功后普通横幅不再叠加（见 [notifyTerminal]）。
    // 残留：收起态胶囊若走 miui.focus.param 的 targetPage 直启 Activity 可能不带 contentIntent
    // extras，那条手势绕开撤销；下一次 beginRun 必然清槽，存活有界。真机验证后再议 callingActivity。
    // 呈现方式（应用级设置）门控：
    // 原生档不上岛；超级岛档要求小米岛可用；流体云档走纯官方 promoted 通道（Android 16+）。
    // 「完成后提醒」档是整族总闸（岛 + 横幅 + 等待回答），关闭后本函数一律返回 false。

    private const val ISLAND_CHANNEL = "eta_island"
    /** 轮换窗口起点：[ISLAND_NOTIFICATION_ID, +ISLAND_ID_WINDOW)。 */
    private const val ISLAND_NOTIFICATION_ID = 1208
    /** 轮换窗口宽度：只在 [ISLAND_NOTIFICATION_ID, +WINDOW) 内循环，单槽语义下回绕不会撞自己。 */
    private const val ISLAND_ID_WINDOW = 64
    /**
     * 岛终态的 tag 命名空间。id 会轮换，光靠数字段避不开执行卡（1107 起递增）与媒体索引等
     * 裸 id，因此和横幅一样加 tag 隔离；跨槽撤销仍靠渠道清扫兜底（见 [cancelIslandNotifications]）。
     */
    private const val ISLAND_TAG = "eta_live_island"

    /** 当前占槽的岛通知 id，-1 表示没有。仅加速精撤，进程被杀后由渠道清扫接管。 */
    @Volatile
    private var islandNotificationId = -1

    /**
     * 岛终态：完成/失败/停止都上岛展开，只差文案与语义色。
     *
     * 前台抑制按会话判定（[ViewedConversation.isBeingViewed]）：正看着这一路就不发，看的是别的
     * 会话或不在对话页照发——判定在发送时刻，所以「跑的时候人不在、回来后扫一眼」依然能看到。
     *
     * 门控与横幅一致：总开关与「完成后提醒」都开、且呈现方式确实支持岛时才发（原生档与
     * 低版本流体云档在这里返回 false，由 [notifyTerminal] 回落横幅）。
     *
     * @return 是否真正首发成功。[notifyTerminal] 用它做横幅去重门——只有 `true` 才说明
     * 用户已经拿到了岛形态，普通横幅可以省；探测未过/版本不够/`notify` 抛错都必须回落横幅。
     */
    fun notifyIslandTerminal(
        context: Context,
        kind: TerminalKind,
        conversationId: String,
        summary: String,
    ): Boolean {
        if (ViewedConversation.isBeingViewed(conversationId)) return false
        if (!Prefs.isEnabled(Prefs.Keys.LIVE_ACTIVITY_ENABLE)) return false
        // 「完成后提醒」同样闸住岛形态：用户关掉这一档要的是"结束后别打扰我"，
        // 而不是"换一种不打扰的方式继续提醒"。互斥去重之后岛是终态的主要出口，
        // 不接这道门就等于给开关留了个静默失效的后门。
        if (!Prefs.isEnabled(Prefs.Keys.LIVE_ACTIVITY_COMPLETION_BANNER)) return false
        // 呈现方式门控（应用级设置，实时活动页）：原生=不上岛；超级岛=小米可用性；
        // 流体云=官方 promoted 通道（Android 16+），各厂商自行桥接成自家实时活动形态。
        val style = availableIslandStyle() ?: return false
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return false
        ensureIslandChannel(context, manager)
        val text = context.getString(kind.islandRes)
        val summaryText = summary.trim().lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        // requestCode 与执行卡会话入口错开，且固定不随通知 id 轮换：extras 不参与 PendingIntent
        // 相等性比较，同 requestCode + FLAG_UPDATE_CURRENT 才能让最新会话目标盖掉旧的。
        val open = PendingIntent.getActivity(
            context, ISLAND_NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).putExtra(EXTRA_CONVERSATION_ID, conversationId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // 色板跟终态走：完成绿、失败红、停止中性，岛与横幅同一份语义色（[TerminalKind.palette]）。
        val palette = kind.palette
        // 锁屏公开版只显示状态：岛面摘要含会话内容，不上锁屏。
        val publicVersion = Notification.Builder(context, ISLAND_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(palette.accentArgb)
            .setContentTitle(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .build()
        val builder = Notification.Builder(context, ISLAND_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(palette.accentArgb)
            .setContentTitle(text)
            .setContentText(summaryText.ifBlank { context.getString(R.string.app_name) })
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            // 「查看」使用 activity 型 action，点击后回到对应会话并自动收起岛面板。
            .addAction(
                Notification.Action.Builder(null, context.getString(R.string.island_action_view), open).build(),
            )
        // promoted 三件套与模板 16 参数由 [applyIslandPresentation] 按呈现方式分派。
        applyIslandPresentation(
            context = context,
            builder = builder,
            style = style,
            palette = palette,
            islandTitle = text,
            // 大岛后置小字放结果摘要首行，空摘要退回应用名。
            hintTitle = summaryText.take(16).ifBlank { context.getString(R.string.app_name) },
            open = open,
            glyphRes = kind.glyphRes,
            useProgressStyle = true,
        )
        // 每次终态换 id：先撤上一枚再首发，HyperOS 才把它当新通知展开。单槽语义不变。
        val previous = islandNotificationId
        val slot = if (previous < ISLAND_NOTIFICATION_ID) {
            ISLAND_NOTIFICATION_ID
        } else {
            ISLAND_NOTIFICATION_ID + (previous - ISLAND_NOTIFICATION_ID + 1) % ISLAND_ID_WINDOW
        }
        if (previous >= 0) manager.cancel(ISLAND_TAG, previous)
        // notify 抛错（渠道被用户禁用等）不能把横幅兜底一起吃掉：只有真正首发成功才返回 true。
        return runCatching { manager.notify(ISLAND_TAG, slot, builder.build()) }
            .onSuccess { islandNotificationId = slot }
            .onFailure {
                islandNotificationId = -1
                Log.w(TAG, "岛终态首发失败，回落普通横幅: type=${it.safeLogType()}")
            }
            .isSuccess
    }

    /**
     * 当前呈现方式是否真能上岛；不能就返回 null，由调用方落普通横幅。
     *
     * 三档语义（应用级设置「通知方式」）：原生档永不上岛；超级岛档要求机型与焦点协议探测通过；
     * 流体云档要求 Android 16.0 起（纯 LiveUpdate 形态自 16.0 即可被厂商桥接，T30）。
     */
    private fun availableIslandStyle(): LiveActivityStyle? {
        val style = Prefs.liveActivityStyle()
        return when (style) {
            LiveActivityStyle.NATIVE -> null
            LiveActivityStyle.XIAOMI_ISLAND ->
                if (MiuiIslandFocus.islandTerminalSupported()) {
                    style
                } else {
                    Log.w(TAG, "岛呈现跳过：岛不可用（小米判定/焦点协议探测未过）style=$style")
                    null
                }
            LiveActivityStyle.COLOROS_FLUID ->
                if (Build.VERSION.SDK_INT >= 36 &&
                    Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA
                ) {
                    style
                } else {
                    Log.w(TAG, "岛呈现跳过：低于 Android 16.0 style=$style")
                    null
                }
        }
    }

    /**
     * 给已建好的通知叠加岛形态，两档互斥。
     *
     * 小米超级岛档用与取码一致的模板 16 私有参数；流体云档走官方 promoted 通道，参数留给厂商
     * 自家桥接。不得同时叠加——叠了 promoted，HyperOS 会改走 Live Update 管线并忽略
     * miui.focus 参数。
     *
     * promoted API 分层：ProgressStyle / setShortCriticalText 自 16.0（BAKLAVA）可用，
     * setRequestPromotedOngoing 是 16.1（BAKLAVA_1）新增——16.0 设备只带前两者也走
     * LiveUpdate 形态（T30），整档跳过会退化成普通通知（真机实证）。
     *
     * @param useProgressStyle 流体云档是否套 ProgressStyle：终态岛套（跑完的收尾读起来像进度收尾），
     * 「等你回答」不套——等待不是进度，而且 setStyle 会改写横幅自身的大文本样式。
     * @param glyphRes 圆砖里的状态字形：终态/等待各自一颗，形状差分见 [TerminalKind.glyphRes]。
     */
    private fun applyIslandPresentation(
        context: Context,
        builder: Notification.Builder,
        style: LiveActivityStyle,
        palette: IslandPalette,
        islandTitle: String,
        hintTitle: String,
        open: PendingIntent,
        glyphRes: Int,
        useProgressStyle: Boolean,
    ) {
        if (style == LiveActivityStyle.COLOROS_FLUID &&
            Build.VERSION.SDK_INT >= 36 &&
            Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA
        ) {
            if (useProgressStyle) {
                builder.setStyle(Notification.ProgressStyle().setProgressIndeterminate(true))
            }
            builder.setShortCriticalText(islandTitle)
            if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
                builder.setRequestPromotedOngoing(true)
            }
        }
        if (style == LiveActivityStyle.XIAOMI_ISLAND) {
            val contentIcon = MiuiIslandFocus.taskTileIcon(context, palette, glyphRes)
            builder.addExtras(MiuiIslandFocus.buildTemplate16Pics(context, contentIcon))
            builder.addExtras(
                MiuiIslandFocus.buildTemplate16Actions(
                    context.getString(R.string.island_action_view),
                    open,
                ),
            )
            builder.extras.putString(
                "miui.focus.param",
                MiuiIslandFocus.buildTaskFocusParam(
                    ticker = islandTitle,
                    islandTitle = islandTitle,
                    iconTextContent = context.getString(R.string.app_name),
                    hintTitle = hintTitle,
                    actionTitle = context.getString(R.string.island_action_view),
                    targetPage = MainActivity::class.java.name,
                    palette = palette,
                ),
            )
            // 参数写完即开 XMSF 断网窗口：调用方拿到返回后就是 builder.build() + notify，
            // 系统侧的在线白名单校验落在这段窗口里（详见 [XmsfFocusBypass]）。
            XmsfFocusBypass.openWindow(context)
        }
    }

    /** 新 run 开跑时立即撤掉上一单的岛终态，避免与新任务的过程岛并存。 */
    fun cancelIslandTerminal(context: Context) = cancelIslandNotifications(context)

    /**
     * 撤掉全部岛终态通知：先按记录的 (tag,id) 精撤，再按渠道清扫。
     *
     * 清扫不可省：id 轮换后内存里只记得最新一枚，而通知由 SystemUI 持有——进程被杀再回来时
     * 旧 id 仍挂在屏幕上，内存态无从知晓。`activeNotifications` 只返回本应用自己的通知，
     * 不需要额外权限；渠道过滤刻意只认 [ISLAND_CHANNEL]，执行卡（eta_execution_island）是
     * 前台服务通知，绝不能被这里扫掉，取码岛（pickup_code_island_v2）也各归各的撤销路径。
     */
    private fun cancelIslandNotifications(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val tracked = islandNotificationId
        if (tracked >= 0) runCatching { manager.cancel(ISLAND_TAG, tracked) }
        islandNotificationId = -1
        runCatching {
            manager.activeNotifications.orEmpty().forEach { statusBar ->
                val notification = statusBar.notification ?: return@forEach
                if (notification.channelId == ISLAND_CHANNEL) manager.cancel(statusBar.tag, statusBar.id)
            }
        }.onFailure { Log.w(TAG, "岛终态渠道清扫失败: type=${it.safeLogType()}") }
    }

    /**
     * 点击回跳抵达会话时的收尾：撤掉岛终态，并清掉**本会话**的完成/等待横幅。
     *
     * 横幅本身是 autoCancel，点它自己就消失；这里一并 cancel 是为了覆盖「挂着 A 会话的横幅、
     * 点的是 B 会话的岛」这类组合里 B 自己的残留。别的会话的横幅原样留着——用户还没看过。
     * 岛不做会话归属匹配：终态岛始终单槽，抵达时挂在上面的必然属于这一轮；撤销走
     * [cancelIslandNotifications] 的「记录 id + 渠道清扫」双保险，进程被杀后点岛冷启也撤得掉。
     */
    fun dismissOnConversationOpened(context: Context, conversationId: String) {
        cancelBanner(context, conversationId)
        cancelIslandNotifications(context)
    }

    private fun ensureIslandChannel(context: Context, manager: NotificationManager) {
        // 已存在时不重建：该频道在系统设置里的「悬浮通知」开关是岛展开的最终开关，
        // 且 Android 会复活已删频道的用户设置，同 id 重建无法复位。
        if (manager.getNotificationChannel(ISLAND_CHANNEL) != null) return
        val channel = NotificationChannel(
            ISLAND_CHANNEL,
            context.getString(R.string.island_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        channel.setSound(null, null)
        channel.enableVibration(false)
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
    }

    private fun ensureChannel(context: Context, manager: NotificationManager) {
        // 已存在时不重建：Android 会保留用户改过的渠道设置，同 id 重建无法复位。
        if (manager.getNotificationChannel(CHANNEL) != null) return
        val channel = NotificationChannel(
            CHANNEL,
            context.getString(R.string.live_activity_channel),
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        channel.setShowBadge(false)
        channel.enableVibration(true)
        manager.createNotificationChannel(channel)
    }

    private val TerminalKind.titleRes: Int
        get() = when (this) {
            TerminalKind.COMPLETED -> R.string.live_completion_done
            TerminalKind.FAILED -> R.string.live_completion_failed
            TerminalKind.STOPPED -> R.string.live_completion_stopped
        }

    private val TerminalKind.islandRes: Int
        get() = when (this) {
            TerminalKind.COMPLETED -> R.string.island_terminal_done
            TerminalKind.FAILED -> R.string.island_terminal_failed
            TerminalKind.STOPPED -> R.string.island_terminal_stopped
        }

    private val TerminalKind.palette: IslandPalette
        get() = when (this) {
            TerminalKind.COMPLETED -> IslandPalette.AgentCompleted
            TerminalKind.FAILED -> IslandPalette.AgentFailed
            TerminalKind.STOPPED -> IslandPalette.AgentStopped
        }

    /**
     * 岛圆砖里的状态字形：完成对勾、失败叉、停止方块。
     *
     * 与 [palette] 配对使用——胶囊态只露这颗小图，颜色差分开不了「失败」和「又跑完一单」，
     * 形状才扛得住小尺寸。「等你回答」不在终态枚举里，图形在 [notifyQuestionWaiting] 就地指定。
     */
    private val TerminalKind.glyphRes: Int
        get() = when (this) {
            TerminalKind.COMPLETED -> R.drawable.ic_task_state_done
            TerminalKind.FAILED -> R.drawable.ic_task_state_failed
            TerminalKind.STOPPED -> R.drawable.ic_task_state_stopped
        }
}
