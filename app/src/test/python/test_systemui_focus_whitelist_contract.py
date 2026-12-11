import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
HOOKS = ROOT / "app/src/main/kotlin/io/github/mangi/eta/hook/system/SystemUiFocusHooks.kt"
POLICY = ROOT / "app/src/main/kotlin/io/github/mangi/eta/hook/system/FocusWhitelistPolicy.kt"
SYSTEM_UI = ROOT / "app/src/main/kotlin/io/github/mangi/eta/hook/system/SystemUiHooks.kt"


class SystemUiFocusWhitelistContractTest(unittest.TestCase):
    """超级岛放行的结构不变量：只放行 Eta 自己，且与 OCR Hook 互不阻塞。

    这两条都是「静默失效」型约束：放行范围写成前缀匹配会影响其它应用；焦点 Hook 挂在
    OCR 的提前返回之后则会在非 OPLUS 机型上整组消失，岛又退回普通通知。
    """

    def test_targets_xiaomi_permission_and_signature_checks(self):
        source = HOOKS.read_text()
        for class_name in (
            "miui.systemui.notification.NotificationSettingsManager",
            "com.miui.systemui.notification.NotificationSettingsManager",
            "miui.systemui.notification.focus.SignatureChecker",
            "com.miui.systemui.notification.focus.SignatureChecker",
        ):
            self.assertIn(class_name, source)
        for method in ("canShowFocus", "canCustomFocus", "checkSignatures"):
            self.assertIn(f'"{method}"', source)
        # 插件 APK 场景：焦点类可能只在插件 ClassLoader 里。
        self.assertIn(r"PluginInstance\$PluginFactory", source)
        self.assertIn("createPluginContext", source)

    def test_only_eta_package_is_whitelisted(self):
        source = HOOKS.read_text()
        self.assertIn("ModuleConfig.ETA_PACKAGE", source)
        # 禁止在 Hook 文件里写死别的包名或前缀匹配。
        self.assertNotIn('"io.github.mangi.eta"', source, "请使用 ModuleConfig.ETA_PACKAGE")
        self.assertNotIn("startsWith(ModuleConfig.ETA_PACKAGE", source)

        policy = POLICY.read_text()
        self.assertIn("== packageName", policy)
        # 只禁实际调用形态；文件头 KDoc 解释「不能用前缀匹配」时会出现这些词。
        self.assertNotIn("startsWith(", policy)
        self.assertNotIn("contains(", policy)

    def test_signature_window_is_narrow_and_only_for_signature_checks(self):
        source = HOOKS.read_text()
        self.assertIn("ARM_WINDOW_MS = 2_000L", source)
        # 只有 checkSignatures 允许时间窗兜底，且只在拿不到任何包名载体时生效。
        self.assertIn("method.name == SIGNATURE_METHOD", source)
        self.assertIn("!FocusWhitelistPolicy.hasPackageArgument(args) && recentlyArmed()", source)
        self.assertIn("if (!byPackage && !byWindow)", source)
        # 无参重载只对签名校验开放；权限查询必须靠参数里的包名。
        self.assertIn("allowNoArgs = true", source)
        self.assertIn("allowNoArgs = false", source)

    def test_focus_hook_install_is_independent_of_ocr_early_return(self):
        source = SYSTEM_UI.read_text()
        self.assertIn("HookInstallation.combine(", source)
        self.assertIn("SystemUiFocusHooks.install", source)
        self.assertLess(
            source.index("SystemUiFocusHooks.install"),
            source.index("installOcr("),
            "焦点放行必须先于 OCR 安装并单独组合，不能被 OCR 的 return@install 跳过",
        )
        # OCR 自己的提前返回仍只作用于 installOcr 内部。
        ocr_body = source.split("private fun installOcr(", 1)[1]
        self.assertIn("return@install", ocr_body)
        before_ocr = source.split("private fun installOcr(", 1)[0]
        self.assertNotIn("return@install", before_ocr)

    def test_hooker_falls_through_for_non_eta_notifications(self):
        source = HOOKS.read_text()
        self.assertGreaterEqual(source.count("chain.proceed()"), 4)
        for hook_name in ("createPluginContext", "generateInnerNotifBean"):
            self.assertIn(hook_name, source)
        # 未命中包名时必须走原逻辑，不能无条件返回 true。
        self.assertIn("if (!byPackage && !byWindow)", source)


if __name__ == "__main__":
    unittest.main()