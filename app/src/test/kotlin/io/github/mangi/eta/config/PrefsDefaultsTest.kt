package io.github.mangi.eta.config

import android.content.SharedPreferences
import io.github.mangi.eta.data.model.ReasoningEffort
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PrefsDefaultsTest {
    @Test
    fun trashRetentionParsingCoversChoiceValuesAndJunk() {
        // 目录四个选项：7/30/90/never。
        assertEquals(7, Prefs.trashRetentionDays("7"))
        assertEquals(30, Prefs.trashRetentionDays("30"))
        assertEquals(90, Prefs.trashRetentionDays("90"))
        assertEquals(0, Prefs.trashRetentionDays("never"))
        // 兼容 eta_set_settings 可能写入的 "0" 表示永不清理。
        assertEquals(0, Prefs.trashRetentionDays("0"))
        // 大小写与空白容忍。
        assertEquals(0, Prefs.trashRetentionDays("  NEVER "))
        assertEquals(14, Prefs.trashRetentionDays(" 14 "))
        // 非整数视为非法回落默认 30 天；越界夹取到 [1, 3650]。
        assertEquals(30, Prefs.trashRetentionDays("0.5"))
        assertEquals(3650, Prefs.trashRetentionDays("99999"))
        assertEquals(30, Prefs.trashRetentionDays("soon"))
        assertEquals(30, Prefs.trashRetentionDays(""))
        assertEquals(1, Prefs.trashRetentionDays("-3"))
    }

    @Test
    @Suppress("DEPRECATION") // 断言的正是「退役开关不再出现在生效表里」，必须引用它们。
    fun defaultsMatchRecommendedInitialSettings() {
        assertEquals(
            mapOf(
                Prefs.Keys.POWER_KEY_TAKEOVER to false,
                Prefs.Keys.ASSISTANT_AUTO_CONFIG to false,
                Prefs.Keys.HOTWORD_SELF_HEAL to false,
                Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH to true,
                Prefs.Keys.DOUBLE_FINGER_CIRCLE_TO_SEARCH to false,
                Prefs.Keys.LOCKSCREEN_VOICE_COMMAND to false,
                Prefs.Keys.SCREEN_ON_VOICE_COMMAND to false,
                Prefs.Keys.AGENT_CUSTOM_MODEL to true,
                Prefs.Keys.AGENT_REQUIRE_PREFIX to false,
                Prefs.Keys.AGENT_TERMINAL_TOOLS to true,
                Prefs.Keys.AGENT_SHELL_TOOLS to true,
                Prefs.Keys.AGENT_BROWSER_TOOLS to true,
                Prefs.Keys.AGENT_SCREEN_TOOLS to true,
                Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED to true,
                Prefs.Keys.AGENT_BASIC_TOOLS to true,
                Prefs.Keys.AGENT_DEVICE_TOOLS to true,
                Prefs.Keys.AGENT_PERSONAL_TOOLS to true,
                Prefs.Keys.AGENT_EXTENSIONS_TOOLS to true,
                Prefs.Keys.AGENT_SUBAGENT_TOOLS to true,
                Prefs.Keys.AGENT_CONFIRM_DANGEROUS_TOOLS to false,
                Prefs.Keys.AGENT_THINKING_ENABLED to true,
                Prefs.Keys.AGENT_AUTO_COMPRESS_ENABLED to false,
                Prefs.Keys.AGENT_COMPRESS_CUSTOM_MODEL_ENABLED to false,
                Prefs.Keys.AGENT_DECISION_MODEL_ENABLED to false,
                // 影子模式默认开：即使总开关被打开，也先只记录不生效。
                Prefs.Keys.AGENT_DECISION_SHADOW to true,
                Prefs.Keys.AGENT_DECISION_ESCALATION_ENABLED to false,
                // 默认开：control 漏选时保留 tools_use_group，让模型拿到解释性错误而不是死胡同。
                Prefs.Keys.AGENT_DECISION_EMPTY_GROUP_RESCUE to true,
                // 默认开：闲聊轮折叠技能/派发/朗读三族 schema。
                Prefs.Keys.AGENT_CHAT_PILOT_CATALOG to true,
                Prefs.Keys.AGENT_TTS_AUTO_READ to false,
                Prefs.Keys.AGENT_TTS_STREAM_SYNTH to true,
                Prefs.Keys.AGENT_TTS_AUTO_READ_BACKGROUND to false,
                Prefs.Keys.HAPTIC_TOUCH_FEEDBACK to true,
                Prefs.Keys.HAPTIC_TAP to true,
                Prefs.Keys.HAPTIC_LONG_PRESS to true,
                Prefs.Keys.HAPTIC_KEYBOARD to true,
                Prefs.Keys.HAPTIC_MESSAGE_GENERATION to true,
                Prefs.Keys.HAPTIC_TYPING to true,
                Prefs.Keys.HAPTIC_TOOL_STEPS to true,
                Prefs.Keys.HAPTIC_REASONING_DONE to true,
                Prefs.Keys.HAPTIC_BACKGROUND to true,
                Prefs.Keys.HAPTIC_BACKGROUND_REASONING to true,
                Prefs.Keys.LIVE_ACTIVITY_ENABLE to true,
                Prefs.Keys.LIVE_ACTIVITY_COMPLETION_BANNER to true,
                // 前台收起常驻运行卡改变了现有视觉基线，默认关。
                Prefs.Keys.LIVE_ACTIVITY_FOREGROUND_SUPPRESS to false,
                // 只在小米机型 + 超级岛档 + Shizuku 已授权时才真正生效。
                Prefs.Keys.ISLAND_XMSF_BYPASS to true,
            ),
            Prefs.Keys.BOOLEAN_DEFAULTS,
        )
        assertFalse(
            Prefs.Keys.BOOLEAN_DEFAULTS.containsKey(Prefs.Keys.POWER_KEY_ASSISTANT_TARGET),
        )
        // 退役的细分开关只由迁移读取（按 true 取旧值），不该再出现在生效开关表里：
        // 否则增强页历史快照会把它们当成在用的开关继续同步。
        listOf(
            Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS,
            Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS,
            Prefs.Keys.AGENT_PERSONAL_DATA_READ_TOOLS,
            Prefs.Keys.AGENT_DEVICE_STATE_READ_TOOLS,
            Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS,
            Prefs.Keys.AGENT_SELF_SETTINGS_TOOLS,
        ).forEach { assertFalse("$it 已退役", Prefs.Keys.BOOLEAN_DEFAULTS.containsKey(it)) }
    }

    @Test
    fun localAgentKeysMatchRuntimeOwnedSettings() {
        assertEquals(
            setOf(
                Prefs.Keys.AGENT_TERMINAL_TOOLS,
                Prefs.Keys.AGENT_SHELL_TOOLS,
                Prefs.Keys.AGENT_BROWSER_TOOLS,
                Prefs.Keys.AGENT_SCREEN_TOOLS,
                Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED,
                Prefs.Keys.AGENT_BASIC_TOOLS,
                Prefs.Keys.AGENT_DEVICE_TOOLS,
                Prefs.Keys.AGENT_PERSONAL_TOOLS,
                Prefs.Keys.AGENT_EXTENSIONS_TOOLS,
                Prefs.Keys.AGENT_SUBAGENT_TOOLS,
                Prefs.Keys.AGENT_CONFIRM_DANGEROUS_TOOLS,
                Prefs.Keys.AGENT_THINKING_ENABLED,
                Prefs.Keys.AGENT_AUTO_COMPRESS_ENABLED,
                Prefs.Keys.AGENT_COMPRESS_CUSTOM_MODEL_ENABLED,
                Prefs.Keys.AGENT_DECISION_MODEL_ENABLED,
                Prefs.Keys.AGENT_DECISION_SHADOW,
                Prefs.Keys.AGENT_DECISION_ESCALATION_ENABLED,
                Prefs.Keys.AGENT_DECISION_EMPTY_GROUP_RESCUE,
                Prefs.Keys.AGENT_CHAT_PILOT_CATALOG,
                Prefs.Keys.AGENT_TTS_AUTO_READ,
                Prefs.Keys.AGENT_TTS_STREAM_SYNTH,
                Prefs.Keys.AGENT_TTS_AUTO_READ_BACKGROUND,
                Prefs.Keys.HAPTIC_TOUCH_FEEDBACK,
                Prefs.Keys.HAPTIC_TAP,
                Prefs.Keys.HAPTIC_LONG_PRESS,
                Prefs.Keys.HAPTIC_KEYBOARD,
                Prefs.Keys.HAPTIC_MESSAGE_GENERATION,
                Prefs.Keys.HAPTIC_TYPING,
                Prefs.Keys.HAPTIC_TOOL_STEPS,
                Prefs.Keys.HAPTIC_REASONING_DONE,
                Prefs.Keys.HAPTIC_BACKGROUND,
                Prefs.Keys.HAPTIC_BACKGROUND_REASONING,
                Prefs.Keys.LIVE_ACTIVITY_ENABLE,
                Prefs.Keys.LIVE_ACTIVITY_COMPLETION_BANNER,
                Prefs.Keys.LIVE_ACTIVITY_FOREGROUND_SUPPRESS,
                Prefs.Keys.ISLAND_XMSF_BYPASS,
            ),
            Prefs.Keys.LOCAL_AGENT_KEYS,
        )
    }

    @Test
    fun defaultReasoningEffortUsesOnlyValidNonOffValues() {
        assertEquals(ReasoningEffort.DEFAULT, Prefs.defaultReasoningEffort(null))
        listOf(null, "", "off", "none", "unknown").forEach { raw ->
            assertEquals(raw, ReasoningEffort.DEFAULT, Prefs.defaultReasoningEffort(stringPreferences(raw)))
        }
        listOf(
            "low" to ReasoningEffort.LOW,
            " HIGH " to ReasoningEffort.HIGH,
            "x-high" to ReasoningEffort.XHIGH,
            "max" to ReasoningEffort.MAX,
        ).forEach { (raw, expected) ->
            assertEquals(raw, expected, Prefs.defaultReasoningEffort(stringPreferences(raw)))
        }
        assertFalse(Prefs.Keys.BOOLEAN_DEFAULTS.containsKey(Prefs.Keys.AGENT_DEFAULT_REASONING_EFFORT))
        assertFalse(Prefs.Keys.LOCAL_AGENT_KEYS.contains(Prefs.Keys.AGENT_DEFAULT_REASONING_EFFORT))
    }

    private fun stringPreferences(value: String?): SharedPreferences =
        Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "getString" -> value
                "equals" -> proxy === arguments?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "StringSharedPreferences"
                else -> error("Unexpected SharedPreferences method: ${method.name}")
            }
        } as SharedPreferences
}
