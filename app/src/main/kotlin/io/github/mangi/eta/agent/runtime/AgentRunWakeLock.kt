package io.github.mangi.eta.agent.runtime

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType

/**
 * run 存活期间的 CPU 唤醒锁：息屏后模型请求与工具调用仍要继续推进。
 *
 * 只持 [PowerManager.PARTIAL_WAKE_LOCK]（不点亮屏幕），与常亮窗口同一判定口径：
 * 未取消、未暂停的 run 才算存活。带超时租约并定时续租——超时既是 Lint 的硬要求，
 * 也是「忘了释放」时的兜底；服务销毁必须 [setHeld]`(false)` 交还。
 *
 * Root 回退入口没有前台服务保护（见 `AgentRuntimeService.startRunPrepared` 的
 * `allowBoundFallback`），息屏后能否继续全靠这把锁，因此它同时覆盖 P5 场景。
 */
internal class AgentRunWakeLock(context: Context) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val renew = Runnable { acquireQuietly() }
    private var lock: PowerManager.WakeLock? = null

    /** 幂等：重复 true 只续租，重复 false 只释放。只能在主线程调用。 */
    fun setHeld(held: Boolean) {
        if (held) {
            if (lock == null) {
                lock = (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG)
                    ?.apply { setReferenceCounted(false) }
            }
            acquireQuietly()
        } else {
            handler.removeCallbacks(renew)
            lock?.let { wakeLock -> if (wakeLock.isHeld) runCatching { wakeLock.release() } }
            lock = null
        }
    }

    private fun acquireQuietly() {
        val wakeLock = lock ?: return
        runCatching { wakeLock.acquire(LEASE_MS) }
            .onFailure { failure ->
                AndroidAgentLogger.warn("Agent run wake lock failed: type=${failure.safeLogType()}")
            }
        // 续租：非引用计数的重复 acquire 只重置超时，不会叠加计数。
        handler.removeCallbacks(renew)
        handler.postDelayed(renew, RENEW_INTERVAL_MS)
    }

    private companion object {
        const val TAG = "eta:agent-run"
        /** 单次租约时长；到期前由 [renew] 续租。 */
        const val LEASE_MS = 10 * 60 * 1000L
        const val RENEW_INTERVAL_MS = 5 * 60 * 1000L
    }
}
