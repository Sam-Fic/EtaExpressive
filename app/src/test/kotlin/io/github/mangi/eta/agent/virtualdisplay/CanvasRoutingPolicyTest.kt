package io.github.mangi.eta.agent.virtualdisplay

import android.view.Display
import io.github.mangi.eta.BuildConfig
import io.github.mangi.eta.agent.virtualdisplay.CanvasRoutingPolicy.CanvasTarget
import io.github.mangi.eta.agent.virtualdisplay.CanvasRoutingPolicy.RequestedDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasRoutingPolicyTest {

    @Test
    fun crossAppDelegationRoutesToVirtualDisplayByDefault() {
        val target = CanvasRoutingPolicy.decideLaunchTarget(
            virtualDisplayEnabled = true,
            backendAvailable = true,
            requested = RequestedDisplay.AUTO,
            targetPackage = "com.sankuai.meituan",
            foregroundPackageOnMainDisplay = "com.tencent.mm",
        )
        assertEquals(CanvasTarget.VIRTUAL_DISPLAY, target)
    }

    @Test
    fun appAlreadyInForegroundOnMainDisplayStaysOnMainDisplayToPreventTaskStealing() {
        val target = CanvasRoutingPolicy.decideLaunchTarget(
            virtualDisplayEnabled = true,
            backendAvailable = true,
            requested = RequestedDisplay.AUTO,
            targetPackage = "com.xingin.xhs",
            foregroundPackageOnMainDisplay = "com.xingin.xhs",
        )
        assertEquals(CanvasTarget.MAIN_DISPLAY, target)
    }

    @Test
    fun systemUiAndEtaOwnPackageAlwaysStayOnMainDisplay() {
        listOf(
            BuildConfig.APPLICATION_ID,
            "com.android.systemui",
            "com.miui.home",
            "com.oppo.launcher",
        ).forEach { pkg ->
            val target = CanvasRoutingPolicy.decideLaunchTarget(
                virtualDisplayEnabled = true,
                backendAvailable = true,
                requested = RequestedDisplay.VIRTUAL,
                targetPackage = pkg,
                foregroundPackageOnMainDisplay = "com.tencent.mm",
            )
            assertEquals(pkg, CanvasTarget.MAIN_DISPLAY, target)
        }
    }

    @Test
    fun explicitMainRequestOrDisabledSettingRoutesToMainDisplay() {
        assertEquals(
            CanvasTarget.MAIN_DISPLAY,
            CanvasRoutingPolicy.decideLaunchTarget(
                virtualDisplayEnabled = true,
                backendAvailable = true,
                requested = RequestedDisplay.MAIN,
                targetPackage = "com.jingdong.app.mall",
                foregroundPackageOnMainDisplay = BuildConfig.APPLICATION_ID,
            ),
        )
        assertEquals(
            CanvasTarget.MAIN_DISPLAY,
            CanvasRoutingPolicy.decideLaunchTarget(
                virtualDisplayEnabled = false,
                backendAvailable = true,
                requested = RequestedDisplay.AUTO,
                targetPackage = "com.jingdong.app.mall",
                foregroundPackageOnMainDisplay = BuildConfig.APPLICATION_ID,
            ),
        )
        assertEquals(
            CanvasTarget.MAIN_DISPLAY,
            CanvasRoutingPolicy.decideLaunchTarget(
                virtualDisplayEnabled = true,
                backendAvailable = false,
                requested = RequestedDisplay.VIRTUAL,
                targetPackage = "com.jingdong.app.mall",
                foregroundPackageOnMainDisplay = BuildConfig.APPLICATION_ID,
            ),
        )
    }

    @Test
    fun requestedDisplayParsesValidModesAndRejectsUnknownValues() {
        assertEquals(RequestedDisplay.AUTO, RequestedDisplay.parse(null))
        assertEquals(RequestedDisplay.AUTO, RequestedDisplay.parse(""))
        assertEquals(RequestedDisplay.AUTO, RequestedDisplay.parse("auto"))
        assertEquals(RequestedDisplay.VIRTUAL, RequestedDisplay.parse("virtual"))
        assertEquals(RequestedDisplay.MAIN, RequestedDisplay.parse("main"))
        assertNull(RequestedDisplay.parse("invalid_display"))
    }

    @Test
    fun isVirtualDisplayDistinguishesVirtualIdsFromDefaultAndInvalidDisplays() {
        assertFalse(CanvasRoutingPolicy.isVirtualDisplay(Display.DEFAULT_DISPLAY))
        assertFalse(CanvasRoutingPolicy.isVirtualDisplay(Display.INVALID_DISPLAY))
        assertTrue(CanvasRoutingPolicy.isVirtualDisplay(2))
    }
}
