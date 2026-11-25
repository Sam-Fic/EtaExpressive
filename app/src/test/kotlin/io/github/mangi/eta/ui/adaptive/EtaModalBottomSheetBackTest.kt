package io.github.mangi.eta.ui.adaptive

import android.app.Application
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * [EtaModalBottomSheet] 的系统返回键回归测试（Robolectric 下的真实对话框窗口）。
 *
 * 复现 miuix `NavDisplay` 的现场：外层显式提供 entry 级
 * [LocalNavigationEventDispatcherOwner]。若面板内容继续继承这个值，返回处理会注册到
 * entry 上，投给对话框窗口的系统返回就无人响应（原 bug）。
 *
 * 断言三件事：
 * 1. 面板内容里读到的是对话框自己的分发器，不是外层的 entry 分发器；
 * 2. 对话框窗口收到返回（`Dialog.onBackPressed()` 与系统返回同一条
 *    `DirectNavigationEventInput` 路径，见 `ComponentDialog.onBackPressed` 字节码）后面板关闭；
 * 3. `canDismissOnBack = { false }` 时返回被吃掉但不关闭（面板内子状态守卫）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EtaModalBottomSheetBackTest {
    @get:Rule
    val compose = createComposeRule()

    /** 模拟 miuix 为每个 Nav entry 显式提供的分发器。 */
    private class FakeEntryOwner : NavigationEventDispatcherOwner {
        override val navigationEventDispatcher = NavigationEventDispatcher()
    }

    @Test
    fun backPressOnDialogDismissesSheetInsteadOfEntryDispatcher() {
        var show by mutableStateOf(true)
        var dismissed = false
        var entryOwner: NavigationEventDispatcherOwner? = null
        var ownerInsideContent: NavigationEventDispatcherOwner? = null

        compose.setContent {
            val fakeEntry = remember { FakeEntryOwner() }
            entryOwner = fakeEntry
            CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides fakeEntry) {
                if (show) {
                    EtaModalBottomSheet(
                        onDismissRequest = {
                            dismissed = true
                            show = false
                        },
                    ) {
                        ownerInsideContent = LocalNavigationEventDispatcherOwner.current
                        Text("sheet-content")
                    }
                }
            }
        }
        compose.waitForIdle()

        val outer = entryOwner
        val inside = ownerInsideContent
        assertNotNull("面板内容未组合", inside)
        assertNotSame("面板内容仍继承 entry 级分发器", outer, inside)
        assertNotSame(
            "面板内容仍用 entry 分发器的实例",
            outer!!.navigationEventDispatcher,
            inside!!.navigationEventDispatcher,
        )

        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("未找到面板对话框窗口", dialog)
        compose.runOnUiThread { dialog.onBackPressed() }
        compose.waitUntil(timeoutMillis = 5_000) { dismissed }
        compose.waitForIdle()
        assertFalse("面板关闭后仍被判定为显示", show)
    }

    @Test
    fun canDismissOnBackFalseSwallowsBackWithoutClosing() {
        var show by mutableStateOf(true)
        var dismissed = false

        compose.setContent {
            CompositionLocalProvider(
                LocalNavigationEventDispatcherOwner provides remember { FakeEntryOwner() },
            ) {
                if (show) {
                    EtaModalBottomSheet(
                        onDismissRequest = {
                            dismissed = true
                            show = false
                        },
                        canDismissOnBack = { false },
                    ) {
                        Text("guarded-content")
                    }
                }
            }
        }
        compose.waitForIdle()

        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        compose.runOnUiThread { dialog.onBackPressed() }
        compose.waitForIdle()
        assertFalse("守卫打开时返回不应关闭面板", dismissed)
        assertTrue("面板应保持显示", show)
    }
}
