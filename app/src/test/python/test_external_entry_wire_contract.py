"""外部入口（小爱中转器）旧契约的源码守卫；行为覆盖在 Kotlin 单测里。

MiAIPlus 的请求体照 3.4.4 发：不带模型凭证、敏感工具用旧键声明、清理遗留结果时只要结果头。
这三条在源码里被删掉都不会报错，只会让接管方看到一个没有原因的失败，所以在这里钉住。
"""
import pathlib
import unittest

APP = pathlib.Path(__file__).resolve().parents[3]
RUNTIME = APP / 'src/main/kotlin/io/github/mangi/eta/agent/runtime'


class ExternalEntryWireContractTest(unittest.TestCase):
    def test_legacy_tool_keys_fall_back_when_modern_ones_are_absent(self):
        wire = (RUNTIME / 'AgentRuntimeWire.kt').read_text()
        self.assertIn('private const val LEGACY_DEVICE_DIRECT_TOOLS = "device_direct_tools"', wire)
        self.assertIn('private const val LEGACY_DEVICE_SENSITIVE_READ_TOOLS = "device_sensitive_read_tools"', wire)
        self.assertIn('deviceTools = bundle.booleanFlag(', wire)
        self.assertIn('personalTools = bundle.booleanFlag(', wire)
        flag = wire[wire.index('private fun Bundle.booleanFlag('):]
        # 现代键优先，旧键兜底，两者都缺席才用默认值。
        self.assertLess(flag.index('containsKey(modernKey)'), flag.index('containsKey(legacyKey)'))
        self.assertLess(flag.index('containsKey(legacyKey)'), flag.index('else -> default'))

    def test_saved_config_takes_over_when_entry_sends_no_model(self):
        resolver = (RUNTIME / 'AgentRuntimeRequestConfigResolver.kt').read_text()
        requires = resolver[resolver.index('fun requiresSavedRuntimeConfig('):resolver.index('fun requiresRuntimeConfig(')]
        # 判据是「配置是否完整」，不登记入口来源：来源说明是谁调的，不说明它带了什么。
        self.assertIn('baseUrl.isBlank()', requires)
        self.assertIn('model.isBlank()', requires)
        service = (RUNTIME / 'AgentRuntimeService.kt').read_text()
        self.assertLess(
            service.index('AgentRuntimeRequestConfigResolver.requiresSavedRuntimeConfig(request)'),
            service.index('AgentRuntimeRequestConfigResolver.applySavedRuntimeConfig('),
        )
        # 空配置又没有保存模型时给可读原因，而不是让请求走到模型再 401。
        self.assertIn('请先在 Eta 中配置可用的模型', service)

    def test_result_refs_drain_returns_headers_only(self):
        wire = (RUNTIME / 'AgentRuntimeWire.kt').read_text()
        self.assertIn('private const val KEY_COMPLETE_RESULT_REFS = "complete_result_refs"', wire)
        self.assertIn('fun completeResultRefsFromBundle(bundle: Bundle?): Boolean', wire)
        result_to_bundle = wire[wire.index('private fun RunResult.toBundle('):]
        self.assertIn('if (headersOnly) return@apply', result_to_bundle)
        service = (RUNTIME / 'AgentRuntimeService.kt').read_text()
        drain = service[service.index('AgentRuntimeWire.MSG_DRAIN_RESULTS ->'):]
        self.assertIn('AgentRuntimeWire.completeResultRefsFromBundle(msg.data)', drain)
        self.assertIn('headersOnly = headersOnly', service)


if __name__ == '__main__':
    unittest.main()
