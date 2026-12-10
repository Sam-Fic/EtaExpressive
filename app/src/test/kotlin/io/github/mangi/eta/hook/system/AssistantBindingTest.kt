package io.github.mangi.eta.hook.system

import io.github.mangi.eta.config.PowerAssistantTarget
import io.github.mangi.eta.core.ModuleConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantBindingTest {
    @Test
    fun `OEM target has no managed assistant binding`() {
        assertNull(assistantBindingFor(PowerAssistantTarget.OEM))
        assertFalse(
            shouldConfigureAssistant(
                autoConfigEnabled = true,
                target = PowerAssistantTarget.OEM,
            ),
        )
    }

    @Test
    fun `Gemini and Eta use their own packages and components`() {
        val gemini = requireNotNull(assistantBindingFor(PowerAssistantTarget.GEMINI))
        val eta = requireNotNull(assistantBindingFor(PowerAssistantTarget.ETA))

        assertEquals(ModuleConfig.GOOGLE_PACKAGE, gemini.packageName)
        assertEquals(ModuleConfig.GOOGLE_ASSISTANT_COMPONENT, gemini.componentName)
        assertEquals(ModuleConfig.ETA_PACKAGE, eta.packageName)
        assertEquals(ModuleConfig.ETA_VOICE_INTERACTION_COMPONENT, eta.componentName)
    }

    @Test
    fun `automatic configuration requires enabled switch and unchanged target`() {
        assertTrue(
            isAssistantConfigurationCurrent(
                autoConfigEnabled = true,
                expectedTarget = PowerAssistantTarget.GEMINI,
                currentTarget = PowerAssistantTarget.GEMINI,
            ),
        )
        assertFalse(
            isAssistantConfigurationCurrent(
                autoConfigEnabled = false,
                expectedTarget = PowerAssistantTarget.GEMINI,
                currentTarget = PowerAssistantTarget.GEMINI,
            ),
        )
        assertFalse(
            isAssistantConfigurationCurrent(
                autoConfigEnabled = true,
                expectedTarget = PowerAssistantTarget.GEMINI,
                currentTarget = PowerAssistantTarget.ETA,
            ),
        )
    }

    @Test
    fun `preference changes configure managed targets and restore OEM`() {
        assertEquals(
            AssistantSelectionAction.CONFIGURE_MANAGED,
            assistantSelectionAction(true, PowerAssistantTarget.GEMINI, explicitSelection = true),
        )
        assertEquals(
            AssistantSelectionAction.CONFIGURE_MANAGED,
            assistantSelectionAction(true, PowerAssistantTarget.ETA, explicitSelection = true),
        )
        assertEquals(
            AssistantSelectionAction.NONE,
            assistantSelectionAction(false, PowerAssistantTarget.GEMINI, explicitSelection = true),
        )
        assertEquals(
            AssistantSelectionAction.RESTORE_OEM,
            assistantSelectionAction(false, PowerAssistantTarget.OEM, explicitSelection = true),
        )
    }

    @Test
    fun `implicit OEM default never restores or clears managed assistant`() {
        // 缺省值 OEM 只表示未配置：开机对账必须放行，用户手动设的系统默认助理不能被清掉。
        assertEquals(
            AssistantSelectionAction.NONE,
            assistantSelectionAction(
                autoConfigEnabled = false,
                target = PowerAssistantTarget.OEM,
                explicitSelection = false,
            ),
        )
        assertEquals(
            AssistantSelectionAction.NONE,
            assistantSelectionAction(
                autoConfigEnabled = true,
                target = PowerAssistantTarget.OEM,
                explicitSelection = false,
            ),
        )
    }
}
