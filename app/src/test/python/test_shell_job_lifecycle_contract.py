"""后台 shell job 会话级生命周期的静态接线守卫（不编译 Kotlin、不跑引擎）。

钉住四件事：
- run 关闭路径（closeAllInternal）绝不触碰会话宿主——SUCCESS 后 job 存活的结构保证；
- job 登记走 transferActiveProcess 临界区内的 jobHost.register，租约申请在锁外；
- 取消路径三处必杀：executor finally 非 SUCCESS 分支、助手删除、技能撤销；
- job_list 已同时登记进目录 enum、风险策略（含只读组）与诊断枚举。

注意：新增断言务必先 revert-test（临时注释改动确认会变红）；本仓共享正则
对含 "*/*" 的文件会吞后续代码，这里全部用 split 取段而不是正则。
"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[4]
KOTLIN = ROOT / 'app/src/main/kotlin/io/github/mangi/eta'


def read(path):
    return (KOTLIN / path).read_text(encoding='utf-8')


class ShellJobLifecycleContractTest(unittest.TestCase):
    def test_run_close_never_touches_shell_job_host(self):
        controller = read('agent/terminal/RootShellTerminalController.kt')
        body = controller.split('private fun closeAllInternal()', 1)[1].split(
            'private fun closeSession(', 1)[0]
        code = '\n'.join(line for line in body.splitlines() if '//' not in line)
        # close/interruptAll 的共用回收体（去注释）里不允许出现 jobHost——job 生死归会话宿主。
        self.assertNotIn('jobHost', code)
        self.assertIn('run 关闭不再终止后台任务', body)

    def test_job_registration_hands_off_inside_transfer_and_keepalive_outside(self):
        controller = read('agent/terminal/RootShellTerminalController.kt')
        start = controller.split('private fun startAsyncCommand(', 1)[1]
        self.assertIn('jobHost.register(job)', start)
        # 租约申请必须在 transferActiveProcess 之后（AgentExecutionService.acquire 会回调 onStop）。
        self.assertLess(start.index('jobHost.register(job)'),
                        start.index('jobHost.ensureKeepAlive(job)'))
        # waiter 收尾通知宿主做租约空闲检查。
        self.assertIn('jobHost.onJobTerminated(job)', start)
        # 登记后进程即脱离 run 回收网：controller 不再持有本地 job 表。
        self.assertNotIn('asyncJobs', controller)

    def test_cancel_paths_kill_shell_jobs(self):
        # 1) 执行器 finally 的非 SUCCESS 分支。
        executor = read('agent/runtime/AgentRuntimeRunExecutor.kt')
        abort = executor.split('// No automatic delivery after provider failure or user stop.', 1)[1].split(
            'session.childCompactor = null', 1)[0]
        self.assertIn('localTools?.killShellJobs()', abort)
        # 2) 助手删除与技能撤销两处工具侧钩子（外加 killShellJobs 自身的一次委托，共 3 处）。
        tools = read('agent/tool/AgentLocalTools.kt')
        self.assertEqual(tools.count('shellJobHost.killAll()'), 3)
        deleted = tools.split('terminalController.stopOwnedDaemons()', 1)[1].split('\n', 2)
        self.assertIn('shellJobHost.killAll()', deleted[1])
        # 3) 活 job 与活守护任务共同钉住 run 技能目录。
        self.assertIn('terminalController.hasRunningOwnedDaemons() || retainJobs', tools)

    def test_success_keeps_jobs_and_survives_into_next_run_prompt(self):
        tools = read('agent/tool/AgentLocalTools.kt')
        close = tools.split('override fun close()', 1)[1].split('rootCommandExecutor.close()', 1)[0]
        # close 只关 controller/webTools，不允许出现 killAll。
        self.assertNotIn('killAll', close)
        # 新 run 的 prompt 必须经会话宿主注入旧 job 摘要。
        executor = read('agent/runtime/AgentRuntimeRunExecutor.kt')
        self.assertIn('AgentShellJobHandoff.appendToPrompt(', executor)
        self.assertIn('executor.shellJobHost', executor)
        handoff = read('agent/runtime/AgentShellJobHandoff.kt')
        self.assertIn('handoffSummary()', handoff)
        # 宿主按会话复用，终态淘汰与在册上限防驻留泄漏。
        host = read('agent/terminal/AsyncShellJobHost.kt')
        self.assertIn('internal object AgentShellJobHosts', host)
        self.assertIn('MAX_TRACKED_JOBS', host)

    def test_job_list_registered_in_catalog_risk_and_diagnostics(self):
        catalog = read('agent/model/AgentTerminalToolCatalog.kt')
        self.assertIn('.put("job_list")', catalog)
        risk = read('agent/tool/AgentRiskPolicy.kt')
        actions = risk.split('private val TERMINAL_ACTIONS = setOf(', 1)[1].split(')', 1)[0]
        reads = risk.split('private val TERMINAL_READ_ACTIONS = setOf(', 1)[1].split(')', 1)[0]
        self.assertIn('"job_list"', actions)
        # 只读动作组：job_list 不许漏，否则每次列 job 都会打断用户。
        self.assertIn('"job_list"', reads)
        diagnostics = read('agent/model/AgentToolCallDiagnostics.kt')
        enum_line = next(line for line in diagnostics.splitlines() if 'val ACTIONS = setOf(' in line)
        self.assertIn('"job_list"', enum_line)


if __name__ == '__main__':
    unittest.main()
