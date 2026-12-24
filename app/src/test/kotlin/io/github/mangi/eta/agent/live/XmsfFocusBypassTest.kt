package io.github.mangi.eta.agent.live

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * XMSF 断网窗口的护栏：不满足条件时**一条防火墙规则都不写**，也不留下待恢复标记。
 *
 * 这里钉的是「误伤面」：一旦在非小米机型或未授权 Shizuku 的情况下开了窗，用户得到的是
 * 白白断掉的小米服务框架联网（推送延迟），却没有任何岛收益。Robolectric 的
 * `Build.BRAND` 是 `robolectric`，天然落在非小米分支上，正好验证早退路径。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class XmsfFocusBypassTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `非小米机型判定为未启用`() {
        assertFalse(XmsfFocusBypass.isEngaged())
    }

    @Test
    fun `未启用时开窗不写待恢复标记`() {
        XmsfFocusBypass.openWindow(app)
        assertFalse(pendingUidStore().contains(KEY_PENDING_UID))
    }

    @Test
    fun `启动兜底在无残留标记时不改动状态`() {
        // restorePending 把磁盘读与 binder 调用都排到自有线程，给它一点时间跑完再复查。
        XmsfFocusBypass.restorePending(app)
        Thread.sleep(200L)
        assertFalse(pendingUidStore().contains(KEY_PENDING_UID))
    }

    private fun pendingUidStore() =
        app.applicationContext.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE)

    private companion object {
        /** 与 [XmsfFocusBypass] 内部常量保持一致（那边是 private，测试按字面量核对）。 */
        const val STATE_FILE = "island_xmsf_bypass"
        const val KEY_PENDING_UID = "pending_allow_uid"
    }
}
