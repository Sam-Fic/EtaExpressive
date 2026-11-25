package io.github.mangi.eta.ui.adaptive

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import androidx.navigationevent.findViewTreeNavigationEventDispatcherOwner
import kotlinx.coroutines.launch

/**
 * 全仓底部面板的唯一外壳：官方 [ModalBottomSheet] + 可用的系统返回键关闭。
 *
 * 为什么必须包这一层（material3 1.5.0-alpha29 / activity 1.13.0 / navigationevent 1.1.2 /
 * miuix-nav 0.9.4，均按本仓解析到的 AAR 用 `javap` 核对）：
 *
 * 1. [ModalBottomSheet] 在 Android 上始终由 `ModalBottomSheetDialogWrapper`（继承
 *    `androidx.activity.ComponentDialog`）以独立窗口承载，且把 `cancel()` 重写为空操作——
 *    返回键不是靠 `Dialog.cancel()` 关闭的。
 * 2. 它把 `properties.shouldDismissOnBackPress`（默认 `true`）交给内部 `BottomSheet` 的
 *    `PredictiveBackHandler`；该处理最终读 `LocalNavigationEventDispatcherOwner`，
 *    并在**对话框的子组合**里注册。
 * 3. miuix `NavDisplay` 会为每个 entry 用 `ProvideNavEntryBackScope` 显式提供
 *    `LocalNavigationEventDispatcherOwner`（entry 级分发器）。对话框内容是以调用方
 *    `CompositionContext` 建的子组合，会**继承**这个显式值，于是内置返回处理注册到了
 *    entry（Activity 窗口链）上。
 * 4. 系统返回事件只投给最顶层窗口（该面板的对话框）自己的 OnBackInvoked / OnBackPressed
 *    分发器，那里没有任何处理者，落到 `Dialog.onBackPressed()` → `cancel()`（空实现），
 *    表现就是「按返回键完全没反应」。
 *
 * 因此这里在 content 内部用对话框自己的 view 从 ViewTree 取回对话框的
 * [androidx.navigationevent.NavigationEventDispatcherOwner]（`ComponentDialog` 在
 * `initializeViewTreeOwners` 里把它打在 decorView 上），显式重绑 CompositionLocal，
 * 并挂一个 [NavigationBackHandler]。注意 [ModalBottomSheet] 的内置处理在 content 外层，
 * 改 Local 影响不到它，必须自带处理。
 *
 * 用到的 API 均按 navigationevent 1.1.2 的 AAR `javap` 核对过签名：
 * `LocalNavigationEventDispatcherOwner` 是带 `getCurrent` / `provides` 的 object；
 * `rememberNavigationEventState(info, backInfo, forwardInfo)`（后两个有默认值，只传 info 即可）；
 * `NavigationBackHandler(state, isBackEnabled, onBackCancelled, onBackCompleted)`
 * （`onBackCancelled` 有默认值）；`findViewTreeNavigationEventDispatcherOwner()` 是
 * `androidx.navigationevent` 的 View 扩展（`ViewTreeNavigationEventDispatcherOwner` 门面类）。
 *
 * 参数与既有面板的对应关系：所有调用点原本只传 `onDismissRequest` / `modifier` /
 * `sheetState`，这里保持同形，便于逐点替换。
 *
 * @param canDismissOnBack 内容层有子状态（如面板内的删除确认）时返回 `false`：
 *   此时返回键不关闭面板，也不会先滑落，避免「面板已隐藏但宿主不卸载」留下吞触摸的空窗口。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EtaModalBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberEtaSheetState(),
    canDismissOnBack: () -> Boolean = { true },
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        sheetState = sheetState,
    ) {
        // 对话框窗口内的 LocalView 就是 ModalBottomSheetDialogLayout；
        // 沿 ViewTree 向上能找到 ComponentDialog 打上的 owner。
        val sheetView = LocalView.current
        val dialogDispatcherOwner = remember(sheetView) {
            sheetView.findViewTreeNavigationEventDispatcherOwner()
        }
        if (dialogDispatcherOwner == null) {
            // 理论不可达（ComponentDialog 一定会打 tag）；保守退化为官方默认行为。
            content()
        } else {
            CompositionLocalProvider(
                LocalNavigationEventDispatcherOwner provides dialogDispatcherOwner,
            ) {
                EtaSheetBackDismiss(
                    sheetState = sheetState,
                    canDismissOnBack = canDismissOnBack,
                    onDismissRequest = onDismissRequest,
                )
                content()
            }
        }
    }
}

/**
 * 面板返回键处理：只在「确实要关」时先滑落到 Hidden，再请宿主卸载组合。
 *
 * 与点遮罩同款：`hide()` 走锚点动画；即使 `hide()` 因锚点未就绪直接返回，
 * [onDismissRequest] 也必须无条件调用，否则面板会卡在打开态。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EtaSheetBackDismiss(
    sheetState: SheetState,
    canDismissOnBack: () -> Boolean,
    onDismissRequest: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var dismissing by remember { mutableStateOf(false) }
    val backState = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(
        state = backState,
        isBackEnabled = !dismissing,
        onBackCompleted = {
            if (!dismissing && canDismissOnBack()) {
                dismissing = true
                scope.launch {
                    runCatching { sheetState.hide() }
                    onDismissRequest()
                }
            }
        },
    )
}
