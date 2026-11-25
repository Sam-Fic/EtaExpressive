package io.github.mangi.eta.agent.device

import android.app.Application
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.core.AgentLogger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.util.ReflectionHelpers
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RootUiAutomatorFallbackTest {
    @Test
    fun connectedAccessibilityWaitForTextNeverInvokesRootDump() {
        val serviceController = Robolectric.buildService(AgentAccessibilityService::class.java).create()
        try {
            ReflectionHelpers.callInstanceMethod<Unit>(serviceController.get(), "onServiceConnected")
            val device = RootShellDeviceController(
                logger = NoOpLogger,
                rootAvailable = { error("无障碍在线时 waitForText 不应回退 Root dump") },
            )
            val result = JSONObject(device.waitForText("不存在", 500, true, "contains"))
            assertFalse(result.getBoolean("ok"))
            assertEquals("TIMEOUT", result.getString("code"))
        } finally {
            serviceController.destroy()
        }
    }

    @Test
    fun virtualDisplayWithoutAccessibilityNeverInvokesRootDump() {
        val device = RootShellDeviceController(
            logger = NoOpLogger,
            rootAvailable = { error("虚拟屏无障碍缺失时不应调用 Root uiautomator") },
        )
        val scrollResult = JSONObject(device.scroll("down", displayId = 3))
        assertFalse(scrollResult.getBoolean("ok"))
        assertEquals("ACCESSIBILITY_UNAVAILABLE", scrollResult.getString("code"))

        val waitResult = JSONObject(device.waitForText("目标", 500, true, "contains", displayId = 3))
        assertFalse(waitResult.getBoolean("ok"))
        assertEquals("ACCESSIBILITY_UNAVAILABLE", waitResult.getString("code"))
    }

    @Test
    fun primaryDisplayStillEntersRootFallback() {
        var rootChecked = false
        val device = RootShellDeviceController(
            logger = NoOpLogger,
            rootAvailable = { rootChecked = true; true },
        )
        val result = JSONObject(device.waitForText("目标", 500, true, "contains"))
        assertTrue(rootChecked)
        assertFalse(result.getBoolean("ok"))
        assertEquals("TIMEOUT", result.getString("code"))
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
