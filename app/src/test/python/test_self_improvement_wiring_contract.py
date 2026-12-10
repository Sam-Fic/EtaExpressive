"""self-improving-agent 运行时闭环的接线契约。

这条链路跨四个文件，任何一处被重构掉都会静默退化成「只写不读」或「完全不记」，
而症状和没有这个功能时一模一样，所以用文本断言把接线钉住。
运行时行为由 SelfImprovementRecorderTest 覆盖。
"""
from pathlib import Path
import unittest

APP = Path(__file__).resolve().parents[3]
ETA = APP / "src/main/kotlin/io/github/mangi/eta"
SKILL_MD = APP / "src/main/assets/builtin_skills/self-improving-agent/SKILL.md"


class SelfImprovementWiringContractTest(unittest.TestCase):
    def read(self, path):
        return (ETA / path).read_text()

    def test_recorder_only_logs_failures_and_never_breaks_a_tool_call(self):
        recorder = self.read("agent/skill/SelfImprovementRecorder.kt")
        # 只认显式失败回执，解析不出的纯文本不判失败。
        self.assertIn('if (!json.has("ok") || json.optBoolean("ok", true)) return null', recorder)
        # 敏感回执整条跳过；记录器是旁路，自身异常不能改变工具结果。
        self.assertIn("if (result.sensitive) return result", recorder)
        self.assertIn("runCatching { observe(call, result) }.getOrDefault(result)", recorder)
        # 参数不落盘：条目里只出现工具名、错误码与症状行。
        self.assertIn("（运行时自动记录，未保存参数）", recorder)

    def test_runtime_wires_the_recorder_into_the_main_tool_executor(self):
        runtime = self.read("agent/runtime/AgentRuntimeRunExecutor.kt")
        self.assertIn("SelfImprovementRecorder.forRun(", runtime)
        # 未启用该技能时必须退回原执行器，不能改变既有行为。
        self.assertIn("selfImprovement?.decorate(delegatedExecutor) ?: delegatedExecutor", runtime)
        self.assertIn("toolExecutor = observedToolExecutor", runtime)
        # 读侧：首轮与每轮 provider 都要带上摘录，否则本 run 刚记的失败下一轮看不到。
        self.assertEqual(2, runtime.count("selfImprovement?.learningsExcerpt().orEmpty()"))

    def test_prompt_side_injects_the_excerpt_only_when_present(self):
        models = self.read("agent/skill/SkillModels.kt")
        self.assertIn('val selfImprovementLearnings: String = ""', models)
        builder = self.read("agent/model/AgentPromptBuilder.kt")
        self.assertIn("skillContext.selfImprovementLearnings.trim()", builder)
        self.assertIn("if (learnings.isNotEmpty())", builder)
        self.assertIn("relativePath=data/ERRORS.md", builder)

    def test_skill_doc_matches_the_runtime(self):
        doc = SKILL_MD.read_text()
        # 文档曾经声称「没有自动记录」，而运行时其实会自动落盘——这类漂移必须挡住。
        self.assertNotIn("没有自动记录", doc)
        self.assertIn("运行时只自动做两件事", doc)
        self.assertIn("不含工具参数", doc)
        self.assertIn("待补充", doc)


if __name__ == "__main__":
    unittest.main()
