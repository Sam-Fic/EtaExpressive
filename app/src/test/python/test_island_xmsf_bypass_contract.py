import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
SRC = ROOT / "app/src/main/kotlin/io/github/mangi/eta"
BYPASS = SRC / "agent/live/XmsfFocusBypass.kt"
RUNTIME = SRC / "agent/runtime/AgentExecutionService.kt"
COMPLETION = SRC / "agent/live/AgentCompletionNotifier.kt"
PICKUP = SRC / "agent/pickup/PickupCodeNotifier.kt"
PREFS = SRC / "config/Prefs.kt"
APP = SRC / "EtaApp.kt"
SCREEN = SRC / "ui/LiveActivitySettingsScreen.kt"
LOCALES = {
    "en": ROOT / "app/src/main/res/values/live_activity.xml",
    "zh-Hans": ROOT / "app/src/main/res/values-b+zh+Hans/live_activity.xml",
    "zh-Hant": ROOT / "app/src/main/res/values-b+zh+Hant/live_activity.xml",
}

ISLAND_STRINGS = (
    "live_activity_group_island_title",
    "live_activity_shizuku_grant_title",
    "live_activity_shizuku_grant_summary",
    "live_activity_shizuku_missing_title",
    "live_activity_shizuku_missing_summary",
    "live_activity_xmsf_bypass_title",
    "live_activity_xmsf_bypass_summary",
)


class IslandXmsfBypassContractTest(unittest.TestCase):
    """Shizuku 绕过小米焦点白名单的结构不变量。

    这些约束失效都是静默的：拦错 uid 或链号不对，岛照样退回普通通知；窗口忘记恢复，
    小米推送会被长期断网；调用点挪到 notify 之后，校验早于拦截发生，绕过整体作废。
    """

    def test_uses_the_oem_deny_firewall_chain_on_xmsf_uid(self):
        source = BYPASS.read_text()
        self.assertIn('XMSF_PACKAGE = "com.xiaomi.xmsf"', source)
        # 包可见性：Android 11+ 不声明 <queries> 就查不到 xmsf 的 uid，绕过会静默失效。
        manifest = (ROOT / "app/src/main/AndroidManifest.xml").read_text()
        self.assertIn('<package android:name="com.xiaomi.xmsf" />', manifest)
        # AOSP FIREWALL_CHAIN_OEM_DENY = 9，规则值 0 = ALLOW / 2 = DENY。
        self.assertIn("FIREWALL_CHAIN_OEM_DENY = 9", source)
        self.assertIn("RULE_ALLOW = 0", source)
        self.assertIn("RULE_DENY = 2", source)
        self.assertIn('"setFirewallChainEnabled"', source)
        self.assertIn('"setUidFirewallRule"', source)
        self.assertIn('SystemServiceHelper.getSystemService("connectivity")', source)
        self.assertIn("ShizukuBinderWrapper(", source)
        self.assertIn("android.net.IConnectivityManager", source)
        # 隐藏 API 必须先豁免，否则反射在 Android 12+ 上直接抛异常。
        self.assertIn("HiddenApiBypass.addHiddenApiExemptions(", source)

    def test_gated_on_xiaomi_device_pref_and_shizuku_grant(self):
        source = BYPASS.read_text()
        engaged = source.split("fun isEngaged()", 1)[1].split("fun openWindow", 1)[0]
        self.assertIn("MiuiIslandFocus.isXiaomiDevice()", engaged)
        self.assertIn("Prefs.isEnabled(Prefs.Keys.ISLAND_XMSF_BYPASS)", engaged)
        self.assertIn("AssistantScreenshotCapture.isShizukuAvailable()", engaged)
        self.assertIn("if (!isEngaged()) return", source)

    def test_window_is_short_and_keeps_one_pending_restore(self):
        source = BYPASS.read_text()
        self.assertIn("WINDOW_MS = 400L", source)
        # 同一批岛更新只保留一个恢复任务：先撤旧任务再顺延，避免早恢复漏掉后到的校验。
        schedule = source.split("private fun scheduleRestore", 1)[1].split("private fun restoreNow", 1)[0]
        self.assertIn("worker.removeCallbacks(", schedule)
        self.assertIn("worker.postDelayed(", schedule)
        # 进程被杀不回滚：待恢复 uid 落盘 + 重试上限，规则本身不持久化。
        self.assertIn('KEY_PENDING_UID = "pending_allow_uid"', source)
        self.assertIn("persistPending(app, uid)", source)
        self.assertIn("RESTORE_RETRY_LIMIT", source)

    def test_window_opens_right_after_the_focus_param_is_written(self):
        """三条岛链路都要在写完 miui.focus.param 后立刻开窗，且在发送之前。"""
        for path in (RUNTIME, COMPLETION, PICKUP):
            source = path.read_text()
            self.assertIn("XmsfFocusBypass.openWindow(", source, path.name)
            self.assertLess(
                source.index('"miui.focus.param"'),
                source.index("XmsfFocusBypass.openWindow("),
                f"{path.name}: 开窗必须晚于焦点参数写入",
            )
        # 运行卡：开窗点在 notification() 内的小米分支里，通知构建完就交给发送方。
        runtime = RUNTIME.read_text()
        self.assertEqual(1, runtime.count("XmsfFocusBypass.openWindow("))
        declaration = runtime.index("private fun notification(): Notification {")
        guard = runtime.index("if (useXiaomiIsland) {", declaration)
        opened = runtime.index("XmsfFocusBypass.openWindow(", guard)
        self.assertLess(guard, opened)
        self.assertIn("val built = preBuilt ?: notification()", runtime)
        self.assertIn("startForeground(notificationId, built,", runtime)
        self.assertIn("notify(notificationId, built)", runtime)
        pickup = PICKUP.read_text()
        self.assertLess(
            pickup.index("XmsfFocusBypass.openWindow("),
            pickup.index("manager.notify(", pickup.index("XmsfFocusBypass.openWindow(")),
            "PickupCodeNotifier: 开窗必须早于 notify",
        )

    def test_native_and_fluid_paths_do_not_open_the_window(self):
        """非小米档不该断 XMSF 的网：开窗只出现在超级岛分支里。"""
        completion = COMPLETION.read_text()
        body = completion.split("private fun applyIslandPresentation(", 1)[1]
        island_branch = body.split("if (style == LiveActivityStyle.XIAOMI_ISLAND)", 1)[1]
        self.assertIn("XmsfFocusBypass.openWindow(", island_branch)
        # 流体云分支（promoted 三件套）不得顺带断网。
        fluid_branch = body.split("if (style == LiveActivityStyle.COLOROS_FLUID", 1)[1].split(
            "if (style == LiveActivityStyle.XIAOMI_ISLAND)", 1
        )[0]
        self.assertNotIn("XmsfFocusBypass", fluid_branch)

        runtime = RUNTIME.read_text()
        island_guard = runtime.split("if (useXiaomiIsland) {", 1)[1]
        self.assertIn("XmsfFocusBypass.openWindow(", island_guard.split("\n            }", 1)[0])

    def test_pref_key_defaults_on_and_stays_local(self):
        source = PREFS.read_text()
        self.assertIn('const val ISLAND_XMSF_BYPASS = "island_xmsf_bypass"', source)
        defaults = source.split("val BOOLEAN_DEFAULTS", 1)[1].split(")", 1)[0]
        self.assertIn("ISLAND_XMSF_BYPASS to true,", defaults)
        local = source.split("val LOCAL_AGENT_KEYS", 1)[1].split(")", 1)[0]
        self.assertIn("ISLAND_XMSF_BYPASS,", local)

    def test_startup_recovers_a_stranded_deny_rule(self):
        source = APP.read_text()
        self.assertIn("XmsfFocusBypass.restorePending(this)", source)
        gate = source.index("if (!AppProcessPolicy.shouldInitializeFullRuntime(")
        self.assertLess(gate, source.index("XmsfFocusBypass.restorePending(this)"))

    def test_settings_row_and_shizuku_grant_entry(self):
        source = SCREEN.read_text()
        self.assertIn("MiuiIslandFocus.isXiaomiDevice()", source)
        self.assertIn("Prefs.Keys.ISLAND_XMSF_BYPASS", source)
        self.assertIn("Shizuku.requestPermission(", source)
        self.assertIn("AssistantScreenshotCapture.isShizukuAvailable()", source)
        self.assertIn("if (islandOnly)", source)
        # 分组不能跟着 Shizuku 状态整组消失：用户需要一个能看到「去装/去授权」的入口。
        self.assertNotIn("if (islandOnly && shizukuReachable)", source)
        self.assertIn("R.string.live_activity_shizuku_missing_title", source)
        for name in ISLAND_STRINGS:
            self.assertIn(f"R.string.{name}", source)

    def test_island_strings_exist_in_every_locale(self):
        for name in ISLAND_STRINGS:
            for locale, path in LOCALES.items():
                self.assertIn(f'name="{name}"', path.read_text(), f"{locale}: 缺少 {name}")

    def test_shizuku_dependency_is_available_without_aidl(self):
        """参考实现用 Shizuku user service（需要 AIDL）；Eta 走 binder 包装，不该引入 aidl 构建。"""
        self.assertIn("rikka.shizuku.ShizukuBinderWrapper", BYPASS.read_text())
        gradle = (ROOT / "app/build.gradle.kts").read_text()
        self.assertNotIn("aidl = true", gradle)


if __name__ == "__main__":
    unittest.main()
