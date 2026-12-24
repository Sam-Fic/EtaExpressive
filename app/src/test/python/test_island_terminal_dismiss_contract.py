import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
NOTIFIER = ROOT / "app/src/main/kotlin/io/github/mangi/eta/agent/live/AgentCompletionNotifier.kt"
RUNTIME = ROOT / "app/src/main/kotlin/io/github/mangi/eta/agent/runtime/AgentRuntimeService.kt"
ACTIVITY = ROOT / "app/src/main/kotlin/io/github/mangi/eta/ui/MainActivity.kt"
SETTINGS = ROOT / "app/src/main/kotlin/io/github/mangi/eta/ui/LiveActivitySettingsScreen.kt"


class IslandTerminalDismissContractTest(unittest.TestCase):
    """终态提醒的结构不变量：岛优先、前台抑制按会话、抵达会话才撤岛，Service 不再直调岛。

    这三条都是「静默失效」型约束——顺序挪一位或某个调用漏掉，测试断言的只是行为结果，
    而真机上表现为「双响」或「岛挂死」，因此在源码层面钉住调用形态。
    """

    def test_notify_terminal_clears_the_stale_question_alert_before_choosing_a_form(self):
        body = NOTIFIER.read_text().split("fun notifyTerminal(", 1)[1].split("\n    private fun", 1)[0]
        cancel = body.index("cancelBanner(context, conversationId)")
        island = body.index("if (notifyIslandTerminal(")
        self.assertLess(cancel, island, "终态必须先把这一路的「等你回答」撤掉，再决定发什么形态——"
                                       "被开关或「正看着」抑制时没有那次覆盖，漏撤就会挂到用户点开")

    def test_foreground_suppression_is_per_conversation(self):
        """前台抑制只看「正看着这一路会话」，不再整应用一刀切。

        一刀切的旧口径会把多会话并跑时其它会话的终态一起吞掉；登记侧必须只在 Home 路由
        生效，离开对话页要复位成 null，否则「看过一眼」会永久静音这一路会话。
        """
        source = NOTIFIER.read_text()
        self.assertNotIn("AppForeground", source, "整应用级早退回来了")
        self.assertEqual(3, source.count("ViewedConversation.isBeingViewed(conversationId)"))
        # 岛侧的判定必须是函数第一句：排在门控之后就只剩误导性的跳过日志。
        first_line = source.split("): Boolean {", 1)[1].splitlines()[1]
        self.assertIn("ViewedConversation.isBeingViewed(conversationId)", first_line)
        root = (ROOT / "app/src/main/kotlin/io/github/mangi/eta/ui/app/AgentAppRoot.kt").read_text()
        effect = root.split(
            "DisposableEffect(currentRoute, agentState.conversationPaneState.selectedConversationId) {",
            1,
        )[1].split("\n    }", 1)[0]
        self.assertIn("currentRoute is AppRoute.Home", effect)
        self.assertIn("onDispose { ViewedConversation.conversationId = null }", effect)

    def test_island_terminal_reports_post_success_as_boolean(self):
        source = NOTIFIER.read_text()
        head = source.split("fun notifyIslandTerminal(", 1)[1]
        # 返回类型跟在括号外：split 命中即证明签名是 `): Boolean {`（跨行写法也一起锁住）。
        signature, matched, _ = head.partition("): Boolean {")
        self.assertTrue(matched)
        self.assertIn("summary: String", signature)
        # 只有真正首发成功才算「已提醒」，抛错必须回落横幅。
        self.assertIn(".isSuccess", source)
        # 三种终态共用岛通道：既不得出现「只放行 COMPLETED」的早退，色板也必须跟终态走。
        self.assertNotIn("kind != TerminalKind.COMPLETED", NOTIFIER.read_text())
        island_body = source.split("): Boolean {", 1)[1].split("\n    /**", 1)[0]
        self.assertIn("val palette = kind.palette", island_body)
        self.assertNotIn("IslandPalette.AgentCompleted", island_body)

    def test_arrival_at_conversation_is_the_only_dismiss_hook_and_it_lives_in_the_activity(self):
        activity = ACTIVITY.read_text()
        updater = activity.split("private fun updateNotificationTarget(", 1)[1].split("\n    private fun", 1)[0]
        self.assertIn("AgentCompletionNotifier.dismissOnConversationOpened(this, conversationId)", updater)
        dismiss = NOTIFIER.read_text().split("fun dismissOnConversationOpened(", 1)[1].split("\n    private fun", 1)[0]
        self.assertIn("cancelBanner(context, conversationId)", dismiss)
        self.assertIn("cancelIslandNotifications(context)", dismiss)
        # 横幅与等待横幅共用一个槽，撤销只能有一处出处。
        self.assertIn(
            "fun cancelQuestionWaiting(context: Context, conversationId: String) = cancelBanner(context, conversationId)",
            NOTIFIER.read_text(),
        )

    def test_island_rotates_ids_and_sweeps_by_channel(self):
        source = NOTIFIER.read_text()
        # 同 id 更新永不展开 → 每次终态换 id，并先撤上一枚，保持单槽。
        slot = source.split("// 每次终态换 id", 1)[1].split("\n    }", 1)[0]
        self.assertIn("manager.cancel(ISLAND_TAG, previous)", slot)
        self.assertIn("manager.notify(ISLAND_TAG, slot, builder.build())", slot)
        # 清扫按渠道兜底（进程被杀后只剩 SystemUI 上的旧 id），且必须只认终态岛渠道：
        # eta_execution_island 是前台服务通知，被扫掉会连带掀掉执行卡。
        sweep = source.split("private fun cancelIslandNotifications(", 1)[1].split("\n    }", 1)[0]
        self.assertIn("if (notification.channelId == ISLAND_CHANNEL) manager.cancel(statusBar.tag, statusBar.id)", sweep)
        self.assertNotIn("eta_execution_island", sweep)
        # 清扫只能有这一处：全文件的 activeNotifications 调用点仅此一个（另一处在它的 KDoc 里）。
        self.assertEqual(1, sweep.count("manager.activeNotifications"))
        self.assertNotIn("manager.activeNotifications", source.replace(sweep, ""))

    def test_runtime_service_keeps_a_single_terminal_notifier_call(self):
        runtime = RUNTIME.read_text()
        overlay = runtime.split("private fun postTerminalOverlay(", 1)[1].split("\n    private fun", 1)[0]
        self.assertIn("AgentCompletionNotifier.notifyTerminal(", overlay)
        self.assertNotIn("AgentCompletionNotifier.notifyIslandTerminal", overlay)
        # 新 run 清槽的入口仍留在执行服务里（进程内单槽，开跑即复位）。
        self.assertIn(
            "AgentCompletionNotifier.cancelIslandTerminal(context)",
            (ROOT / "app/src/main/kotlin/io/github/mangi/eta/agent/runtime/AgentExecutionService.kt").read_text(),
        )

    def test_completion_alert_toggle_gates_the_whole_family(self):
        """「完成后提醒」是整族总闸：岛终态与等待横幅都必须读同一个 key。

        岛与横幅互斥之后，岛是完成态的主要出口——只在横幅分支查开关会让"关掉提醒"
        变成"换成不打声音的岛继续提醒"，属于静默失效型回归。
        """
        source = NOTIFIER.read_text()
        island_gates = source.split("fun notifyIslandTerminal(", 1)[1].split("\n    val manager", 1)[0]
        self.assertIn("Prefs.Keys.LIVE_ACTIVITY_ENABLE", island_gates)
        self.assertIn("Prefs.Keys.LIVE_ACTIVITY_COMPLETION_BANNER", island_gates)
        question_gates = source.split("fun notifyQuestionWaiting(", 1)[1].split("\n    val manager", 1)[0]
        self.assertIn("Prefs.Keys.LIVE_ACTIVITY_COMPLETION_BANNER", question_gates)
        # 开关的显示文案要跟上语义：设置面写着「横幅」、实际闸住整族会误导用户。
        for locale, keyword in (
            ("values", "island"),
            ("values-b+zh+Hans", "岛"),
            ("values-b+zh+Hant", "島"),
        ):
            summary = self.summary_line(ROOT / f"app/src/main/res/{locale}/live_activity.xml", "live_completion_enable_summary")
            self.assertIn(keyword, summary, f"{locale} 的文案没说明本档也管岛")
            self.assertNotIn("响铃", summary, f"{locale} 的文案仍在承诺「只关声音」")

    def test_question_alert_stacks_island_on_the_ringing_channel(self):
        """等待回答可以上岛，但不能挪到静音的 eta_island 渠道——岛参数叠在同一条会响铃的横幅上。"""
        source = NOTIFIER.read_text()
        question = source.split("fun notifyQuestionWaiting(", 1)[1].split("\n    /**", 1)[0]
        self.assertIn("Notification.Builder(context, CHANNEL)", question)
        self.assertNotIn("ISLAND_CHANNEL", question, "换到岛渠道会让「需要你回答」的提醒彻底不出声")
        self.assertIn("applyIslandPresentation(", question)
        # 等待不是进度：提问提醒不得套 ProgressStyle（它会顶掉横幅自己的 BigTextStyle）。
        self.assertIn("useProgressStyle = false", question)
        # 岛形态只有一处实现：终态与提问共用同一个分派函数，两档参数不各写一份。
        self.assertEqual(1, source.count("private fun applyIslandPresentation("))
        self.assertEqual(1, source.count("ProgressStyle()"))
        self.assertEqual(2, source.count("useProgressStyle ="))  # 两处调用：终态 true / 提问 false
        self.assertEqual(3, source.count("applyIslandPresentation("))  # 1 处定义 + 2 处调用

    def test_island_state_glyphs_are_differentiated_per_state(self):
        """终态/等待各用一颗字形：胶囊态只露小图，砖色差不开失败与「又跑完一单」。"""
        source = NOTIFIER.read_text()
        glyph_block = source.split("private val TerminalKind.glyphRes", 1)[1]
        for name in ("ic_task_state_done", "ic_task_state_failed", "ic_task_state_stopped"):
            self.assertIn(name, glyph_block, f"TerminalKind.glyphRes 缺 {name}")
        # 岛参数分派必须真的把字形传下去，两处调用各自指定。
        self.assertIn("glyphRes = kind.glyphRes", source)
        self.assertIn("glyphRes = R.drawable.ic_task_state_waiting", source)
        self.assertIn("MiuiIslandFocus.taskTileIcon(context, palette, glyphRes)", source)
        # 运行卡沿用 AI 字形：taskTileIcon 的默认值仍是 ic_task_type_agent。
        focus = (ROOT / "app/src/main/kotlin/io/github/mangi/eta/agent/live/MiuiIslandFocus.kt").read_text()
        self.assertIn("glyphRes: Int = R.drawable.ic_task_type_agent", focus)
        # 四颗 vector 素材必须在库里（引用没落地的图标名 = 静默退回应用图标）。
        for name in ("done", "failed", "stopped", "waiting"):
            self.assertTrue((ROOT / f"app/src/main/res/drawable/ic_task_state_{name}.xml").exists(), name)

    def test_running_card_settings_are_grouped_away_from_the_alert_gate(self):
        """「前台收起运行卡」只作用于执行期间那条常驻卡，必须与整族总闸分屏两组。

        两条都带「前台」字样却管着互不相干的东西（可恢复的呈现 vs 发送即丢弃的门控），
        同屏相邻会让用户以为开上它就等于结束提醒也安静了。分组之外还要钉住文案：
        summary 的宾语只能是运行卡，不能再出现「前台」这种通用词。
        """
        screen = SETTINGS.read_text()
        groups = screen.split("EtaSegmentedColumn(")[1:]
        self.assertEqual(3, len(groups), "运行中、提醒、小米超级岛应各自成组")
        running, alerts, island = groups
        self.assertIn("live_activity_group_running_title", running)
        self.assertIn("live_activity_enable_title", running)
        self.assertIn("live_suppress_enable_title", running)
        self.assertNotIn("live_completion_enable_title", running)
        self.assertIn("live_activity_group_alerts_title", alerts)
        self.assertIn("live_completion_enable_title", alerts)
        self.assertIn("live_activity_notify_style_title", alerts)
        self.assertIn("alerts_device_capability", alerts)
        self.assertIn("live_activity_group_island_title", island)
        self.assertIn("live_activity_xmsf_bypass_title", island)
        self.assertIn("live_activity_shizuku_grant_title", island)
        # 多个 EtaSegmentedColumn 摊进同一个 LazyColumn，条目 key 重复会直接崩。
        keys = [part.split('"', 1)[0] for part in screen.split('item(key = "')[1:]]
        self.assertEqual(10, len(keys), "10 = 3 个组容器条目 + 7 行设置项（含当前设备实时通知状态）")
        self.assertEqual(len(keys), len(set(keys)), f"设置项 key 重复：{keys}")
        for locale, keyword in (
            ("values", "running card"),
            ("values-b+zh+Hans", "运行卡"),
            ("values-b+zh+Hant", "執行卡"),
        ):
            path = ROOT / f"app/src/main/res/{locale}/live_activity.xml"
            copy = path.read_text()
            self.assertNotIn('<string name="live_activity_group_title">', copy, f"{locale} 还留着旧的合并组名")
            self.assertIn('<string name="live_activity_group_running_title">', copy)
            self.assertIn('<string name="live_activity_group_alerts_title">', copy)
            summary = self.summary_line(path, "live_suppress_enable_summary")
            self.assertIn(keyword, summary, "summary 没说清撤的是运行卡，读起来像通用静音")
            self.assertNotIn("前台", summary)
            self.assertNotIn("前景", summary)

    @staticmethod
    def summary_line(path, name: str) -> str:
        prefix = f'<string name="{name}">'
        for line in path.read_text().splitlines():
            if line.strip().startswith(prefix):
                return line.strip().removeprefix(prefix).removesuffix("</string>")
        raise AssertionError(f"{path} 缺少 {name}")


if __name__ == "__main__":
    unittest.main()
