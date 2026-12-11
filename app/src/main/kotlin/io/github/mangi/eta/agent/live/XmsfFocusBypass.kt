package io.github.mangi.eta.agent.live

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import io.github.mangi.eta.agent.capture.AssistantScreenshotCapture
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.safeLogType
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.lang.reflect.Method

/**
 * Shizuku 路径的小米焦点通知白名单绕过，与
 * [io.github.mangi.eta.hook.system.SystemUiFocusHooks] 的 SystemUI Hook 互补。
 *
 * 机制（星间晞 StarIs 首发，NexioSchedule / FeiNiuMusic / Capsulyric 同法）：HyperOS 在渲染
 * `miui.focus` 参数前会经小米服务框架 `com.xiaomi.xmsf` 向服务端校验包名是否在焦点通知白名单内，
 * **该校验取不到网络时按放行处理**。于是在发通知前用 Shizuku（shell 身份）把 XMSF 的 uid 防火墙
 * 规则临时置为 DENY，发送后延迟一小段再 ALLOW，岛就能出现。
 *
 * 与 Hook 的分工：Hook 改的是 SystemUI 进程内 `canShowFocus` / `checkSignatures` 的返回值，
 * 需要模块启用并勾选 SystemUI 作用域；本类只依赖 Shizuku，覆盖未装模块、模块未连接或 ROM 类名
 * 漂移的设备。两条路任一生效即可上岛，同时开着也不冲突。
 *
 * 代价与兜底：
 * - uid 解析依赖清单里对 `com.xiaomi.xmsf` 的 `<queries>` 声明：Android 11+ 的包可见性限制下，
 *   不声明就 `NameNotFoundException`，绕过会静默失效（`resolveXmsfUid` 拿不到 uid 直接返回）。
 * - 窗口期内 XMSF（MiPush / 小米云服务）不能联网，推送可能延迟，因此调用点放在**确实写入
 *   `miui.focus.param` 的分支里**（原生档 / 流体云档路径根本不开窗），窗口压到 [WINDOW_MS]，
 *   同一批通知共用窗口（后到的只顺延到期时间，不重复断网）。
 * - DENY 规则由 ConnectivityService 持有，进程被杀不会自动回滚：写 [KEY_PENDING_UID] 落盘，
 *   [restorePending] 在下次启动时重新 ALLOW；uid 防火墙规则不持久化，重启系统同样清除。
 *
 * 参考实现：[NexioSchedule](https://gitee.com/com_haooz_account/nexio_schedule) 的
 * `ShizukuManager` / `IslandNotificationHelper.withShizukuBypass`（AGPL-3.0，登记见
 * `docs/THIRD_PARTY_NOTICES.md`）。本文件为独立实现：反射与 binder 调用不阻塞通知发送线程、
 * 窗口可合并、残留规则有落盘兜底。
 */
internal object XmsfFocusBypass {
    private const val TAG = "EtaIslandBypass"

    /** 焦点通知白名单校验由该包在线完成，断它的网即触发离线放行。 */
    private const val XMSF_PACKAGE = "com.xiaomi.xmsf"

    /** AOSP `ConnectivityManager.FIREWALL_CHAIN_OEM_DENY`：OEM 用的按 uid 拦截链。 */
    private const val FIREWALL_CHAIN_OEM_DENY = 9
    private const val RULE_ALLOW = 0
    private const val RULE_DENY = 2

    /** 焦点参数在 `notify` 后由 SystemUI 同步消费，400ms 足够覆盖校验；再长只放大推送延迟。 */
    private const val WINDOW_MS = 400L

    /** 恢复失败后的重试节奏：给 Shizuku 重新就绪留时间，最坏 60 秒后交由下次启动兜底。 */
    private const val RESTORE_RETRY_MS = 5_000L
    private const val RESTORE_RETRY_LIMIT = 12

    private const val STATE_FILE = "island_xmsf_bypass"
    private const val KEY_PENDING_UID = "pending_allow_uid"

    /** 尚未探测过 XMSF uid；0 = 本机没有小米服务框架，负数 = 未知。 */
    private const val UID_UNKNOWN = -1

    private val lock = Any()

    /** uid 解析结果缓存：PM 查询不该进通知热路径。 */
    @Volatile
    private var xmsfUid = UID_UNKNOWN

    @Volatile
    private var deniedUid = -1

    @Volatile
    private var restoreAttempts = 0

    /** 挂起中的恢复任务；开新窗口时撤掉旧任务，把到期时间顺延而不是叠加。 */
    @Volatile
    private var pendingRestore: Runnable? = null

    /** 缓存的 `IConnectivityManager` 代理与方法；Shizuku 重启后调用会失败并自动重解析。 */
    @Volatile
    private var connectivityProxy: Any? = null

    @Volatile
    private var firewallMethods: Pair<Method, Method>? = null

    private val worker: Handler by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        HandlerThread("xmsf-focus-bypass").apply { start() }.let { thread ->
            Handler(thread.looper)
        }
    }

    /** 当前进程是否真会拦截网络：小米机型 + 开关开启 + Shizuku 已授权。 */
    fun isEngaged(): Boolean =
        MiuiIslandFocus.isXiaomiDevice() &&
            Prefs.isEnabled(Prefs.Keys.ISLAND_XMSF_BYPASS) &&
            AssistantScreenshotCapture.isShizukuAvailable()

    /**
     * 焦点参数写入点调用：打开（或顺延）XMSF 断网窗口，到期自动恢复。
     *
     * 拦截动作是同步 binder 调用（毫秒级），必须在 `notify` / `startForeground` **之前**返回，
     * 否则窗口落在校验之后；恢复排到独立线程，通知发送线程不参与延时。任何失败都只写日志，
     * 不影响通知照发。三条岛链路（运行卡 [io.github.mangi.eta.agent.runtime.AgentExecutionService]、
     * 终态与等待岛 [AgentCompletionNotifier]、取码岛 [io.github.mangi.eta.agent.pickup.PickupCodeNotifier]）
     * 都在写完 `miui.focus.param` 后立即调用本函数。
     */
    fun openWindow(context: Context) {
        if (!isEngaged()) return
        val app = context.applicationContext
        val uid = resolveXmsfUid(app)
        if (uid <= 0) return
        synchronized(lock) {
            val firstWindow = deniedUid < 0
            if (firstWindow && !setFirewallRule(uid, allow = false)) return
            restoreAttempts = 0
            if (firstWindow) {
                deniedUid = uid
                persistPending(app, uid)
                Log.i(TAG, "已临时拦截小米服务框架联网（uid=$uid），焦点通知走离线放行")
            }
            scheduleRestore(app, WINDOW_MS)
        }
    }

    /**
     * 应用启动兜底：上个进程可能在 DENY 与 ALLOW 之间被杀，规则会留在 ConnectivityService 里。
     * Shizuku 此刻未必就绪，恢复失败按 [RESTORE_RETRY_MS] 重试若干次，仍失败则保留标记等下次启动。
     */
    fun restorePending(context: Context) {
        val app = context.applicationContext
        // 磁盘读与 binder 调用都不占主线程：启动路径只排队。
        worker.post {
            val uid = stateStore(app).getInt(KEY_PENDING_UID, -1)
            if (uid >= 0) {
                synchronized(lock) {
                    if (deniedUid < 0) deniedUid = uid
                }
                Log.i(TAG, "发现上次残留的 XMSF 拦截规则，尝试恢复联网")
                restoreNow(app)
            }
        }
    }

    /**
     * 恢复只保留一个挂起任务：同一批岛更新共用同一扇窗口，后到的通知把到期时间顺延，
     * 而不是让先排的恢复提前把网络放开、把还没被 SystemUI 校验的那条通知漏掉。
     */
    private fun scheduleRestore(context: Context, delayMs: Long) {
        pendingRestore?.let { worker.removeCallbacks(it) }
        val task = Runnable {
            pendingRestore = null
            restoreNow(context)
        }
        pendingRestore = task
        worker.postDelayed(task, delayMs)
    }

    private fun restoreNow(context: Context) {
        val uid = synchronized(lock) { deniedUid }
        if (uid < 0) return
        if (!AssistantScreenshotCapture.isShizukuAvailable()) {
            retryRestore(context, uid)
            return
        }
        if (!setFirewallRule(uid, allow = true)) {
            retryRestore(context, uid)
            return
        }
        synchronized(lock) { deniedUid = -1 }
        stateStore(context).edit().remove(KEY_PENDING_UID).apply()
        Log.i(TAG, "小米服务框架联网已恢复")
    }

    private fun retryRestore(context: Context, uid: Int) {
        val attempts = synchronized(lock) {
            restoreAttempts += 1
            restoreAttempts
        }
        if (attempts >= RESTORE_RETRY_LIMIT) {
            Log.e(TAG, "XMSF 联网恢复失败（uid=$uid），保留待恢复标记：下次启动或重启系统后自动放行")
            return
        }
        scheduleRestore(context, RESTORE_RETRY_MS)
    }

    private fun resolveXmsfUid(context: Context): Int {
        val cached = xmsfUid
        if (cached != UID_UNKNOWN) return cached
        val uid = runCatching { context.packageManager.getPackageUid(XMSF_PACKAGE, 0) }.getOrDefault(0)
        xmsfUid = uid
        return uid
    }

    /**
     * 走 `IConnectivityManager` 的防火墙接口：`setFirewallChainEnabled` 先把 OEM 拦截链打开，
     * 再按 uid 置 ALLOW / DENY。 binder 经 [ShizukuBinderWrapper] 包一层，服务端看到的调用方是
     * shell，才有权限碰这两条隐藏 API。
     */
    private fun setFirewallRule(uid: Int, allow: Boolean): Boolean {
        val proxy = resolveConnectivityProxy() ?: return false
        val methods = firewallMethods ?: resolveFirewallMethods(proxy) ?: return false
        return runCatching {
            methods.first.invoke(proxy, FIREWALL_CHAIN_OEM_DENY, true)
            methods.second.invoke(
                proxy,
                FIREWALL_CHAIN_OEM_DENY,
                uid,
                if (allow) RULE_ALLOW else RULE_DENY,
            )
            true
        }.getOrElse { failure ->
            Log.w(TAG, "设置 XMSF 防火墙规则失败 allow=$allow: type=${failure.safeLogType()}")
            resetReflection()
            false
        }
    }

    private fun resolveConnectivityProxy(): Any? {
        connectivityProxy?.let { return it }
        return runCatching {
            // 隐藏 API：IConnectivityManager 与 SystemServiceHelper 都要先豁免才能反射。
            HiddenApiBypass.addHiddenApiExemptions("Landroid/net/")
            val raw = SystemServiceHelper.getSystemService("connectivity") ?: return null
            val stub = Class.forName("android.net.IConnectivityManager\$Stub")
            val asInterface = stub.getMethod("asInterface", IBinder::class.java)
            asInterface.invoke(null, ShizukuBinderWrapper(raw))
        }.onFailure { failure ->
            Log.w(TAG, "取得 connectivity 代理失败: type=${failure.safeLogType()}")
            resetReflection()
        }.getOrNull()?.also { connectivityProxy = it }
    }

    private fun resolveFirewallMethods(proxy: Any): Pair<Method, Method>? = runCatching {
        val chain = proxy.javaClass.getMethod(
            "setFirewallChainEnabled",
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        val rule = proxy.javaClass.getMethod(
            "setUidFirewallRule",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        chain to rule
    }.onFailure { failure ->
        Log.w(TAG, "焦点通知白名单绕过不可用，缺少防火墙接口: type=${failure.safeLogType()}")
        resetReflection()
    }.getOrNull()?.also { firewallMethods = it }

    private fun resetReflection() {
        connectivityProxy = null
        firewallMethods = null
    }

    private fun stateStore(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE)

    private fun persistPending(context: Context, uid: Int) {
        stateStore(context).edit().putInt(KEY_PENDING_UID, uid).apply()
    }
}
