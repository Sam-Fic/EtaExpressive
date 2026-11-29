"""子代理设置页源码契约：设置页只做全局目录，会话覆盖在对话顶栏的「子代理」页。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[3] / 'src/main/kotlin/io/github/mangi/eta'
RES = Path(__file__).resolve().parents[3] / 'src/main/res'


class SubAgentCatalogUiContractTest(unittest.TestCase):
    def source(self, path):
        return (ROOT / path).read_text()

    def test_settings_page_is_global_catalog_only(self):
        settings = self.source('ui/SubAgentSettingsScreen.kt')
        for needle in (
            'onOpenAgent: (agentId: String, sessionScoped: Boolean) -> Unit',
            'ConversationSubAgentEditor(SubAgentConfigKey.Global, repository)',
            # 列表页只列代理：每行一个 SubAgentSettingsRow + 行尾快捷开关，配置点进详情页。
            'SubAgentSettingsRow(', 'subAgentRoleIcon(profile.role)',
            'catalogEditor.add()', 'onOpenAgent(profile.id, false)',
            'R.string.sas_catalog_title',
        ):
            self.assertIn(needle, settings)
        # 设置页不再消费任何会话编辑器，也不再出现「本会话」区块。
        for gone in ('conversationEditor', 'LocalConversationSubAgentEditor',
                     'R.string.sas_conversation_title', 'R.string.sas_auto_delegation',
                     'R.string.sas_session_visible_for', 'Prefs.Keys.AGENT_SUBAGENT_TOOLS',
                     'conversationEditor.setEnabled', 'conversationEditor.setHidden',
                     'SubAgentProfileRow(', 'settings = true', 'roleEditable = false',
                     'SubAgentProfileDraftSession', 'SubAgentProfileConfigDialog',
                     'SubAgentPresetCatalog', 'appliedPreset', 'presetApplicationToken', 'applyPreset(',
                     'addPreset(', 'SubAgentPresetDetail', 'onOpenPreset', 'SubAgentPresetDirectory',
                     'scoped('):
            self.assertNotIn(gone, settings)
        self.assertFalse((ROOT / 'ui/SubAgentPresetDetailScreen.kt').exists())
        self.assertFalse((ROOT / 'ui/components/SubAgentPresetDirectory.kt').exists())
        self.assertFalse((ROOT / 'agent/delegation/SubAgentPresetCatalog.kt').exists())

    def test_conversation_page_owns_session_configuration(self):
        page = self.source('ui/screens/chat/SubAgentStatusScreen.kt')
        for needle in (
            'conversationEditor: ConversationSubAgentEditor? = LocalConversationSubAgentEditor.current',
            'ConversationSubAgentEditor(SubAgentConfigKey.Global, repository)',
            'onOpenAgent: (agentId: String) -> Unit',
            'onOpenAgent(profile.id)', 'conversationEditor.setEnabled(it)',
            'conversationEditor.setHidden(profile.id, !next)', 'effectiveWith',
            'R.string.sas_conversation_title', 'R.string.sas_session_visible_for',
            'Prefs.Keys.AGENT_SUBAGENT_TOOLS', 'R.string.sas_delegation_global_off',
            'R.string.sas_running_tasks_title', 'R.string.sas_running_tasks_empty',
        ):
            self.assertIn(needle, page)
        # 会话页只消费目录，新增/删除/改名仍只属于设置页的目录详情。
        for gone in ('catalogEditor.add(', 'catalogEditor.remove(', 'SubAgentPresetNameDialog'):
            self.assertNotIn(gone, page)

    def test_detail_page_owns_single_agent_configuration(self):
        detail = self.source('ui/SubAgentDetailScreen.kt')
        for needle in (
            'agentId: String', 'sessionScoped: Boolean',
            'SubAgentProfileRow(', 'settings = true', 'roleEditable = !sessionScoped',
            'SubAgentPresetNameDialog(', 'catalogEditor.remove(', 'sessionEditor.setHidden',
            'sessionEditor.remove(agentId)', 'effectiveWith', 'R.string.sas_agent_missing',
        ):
            self.assertIn(needle, detail)

    def test_editor_uses_sparse_overrides_and_session_visibility(self):
        editor = self.source('ui/components/ConversationSubAgentEditor.kt')
        for needle in ('fun updateProfile', 'catalogProfile(id)', 'normalizedTaskTier()',
                       'fun setHidden(id: String, hidden: Boolean)', 'hiddenProfileIds',
                       'fun remove(id: String)'):
            self.assertIn(needle, editor)
        for gone in ('presetApplicationToken', 'fun scoped(', 'applyPreset', 'applicationMatches'):
            self.assertNotIn(gone, editor)
        speed = editor.split('suspend fun cycleGptSpeed(', 1)[1].split('fun saveModel(', 1)[0]
        self.assertLess(speed.index('providerLookup('), speed.index('confirmedUpdate(id, binding)'))
        self.assertIn('catalogProfile(id)', speed)

    def test_storage_owns_global_catalog_hidden_and_v3_migration(self):
        store = self.source('agent/delegation/ConversationSubAgentPreferences.kt')
        for needle in ('object Global', '"g_"', 'hiddenProfileIds', 'fun effective(',
                       'fun effectiveWith(', 'reset_v3', 'legacyPresetConfigs', 'flattenPresets'):
            self.assertIn(needle, store)
        for gone in ('SubAgentPresetCatalog', 'SubAgentConfigKey.Preset', 'appliedPresetId',
                     'presetApplicationToken'):
            self.assertNotIn(gone, store)

    def test_runtime_uses_effective_catalog_x_session_config(self):
        runtime = self.source('agent/runtime/AgentRuntimeRunExecutor.kt')
        self.assertIn('ConversationSubAgentPreferences().effective(ownerKey)', runtime)

    def test_self_tools_expose_single_catalog_actions(self):
        tools = self.source('agent/tool/AgentSelfSubAgentTools.kt')
        for needle in ('"list"', '"add_agent"', '"update_agent"', '"remove_agent"',
                       '"set_delegation"', '"set_visible"', 'SubAgentConfigKey.Global', 'hiddenProfileIds'):
            self.assertIn(needle, tools)
        for gone in ('create_group', 'rename_group', 'delete_group', '"apply"', 'SubAgentConfigKey.Preset',
                     'SubAgentPreset'):
            self.assertNotIn(gone, tools)
        catalog = self.source('agent/model/AgentSelfSettingsToolCatalog.kt')
        self.assertIn('set_visible', catalog)
        self.assertNotIn('create_group', catalog)

    def test_composer_long_press_reuses_settings_page(self):
        actions = self.source('ui/model/AgentUiActions.kt')
        self.assertIn('data object OpenSubAgentSettings : AgentHomeAction', actions)
        self.assertIn('data object OpenSubAgentSettings : AgentChatAction', actions)
        root = self.source('ui/app/AgentAppRoot.kt')
        self.assertIn('AgentHomeAction.OpenSubAgentSettings -> pushRoute(AppRoute.SubAgents)', root)
        composer = self.source('ui/components/AgentChatComposerM3.kt')
        self.assertIn('onOpenSubAgentSettings: () -> Unit = {}', composer)
        self.assertIn('onLongClick = onOpenSubAgentSettings', composer)
        for path in ROOT.rglob('*.kt'):
            text = path.read_text()
            self.assertNotIn('ConversationCollaborationDialog', text, path)
            self.assertNotIn('OwnerBoundPopup', text, path)

    def test_session_scope_strings_are_aligned_in_three_languages(self):
        keys = ('sas_catalog_title', 'sas_catalog_empty', 'sas_session_visible_for',
                'sas_session_hint', 'sas_session_no_catalog',
                'sas_detail_title', 'sas_agent_missing', 'sas_reset_override',
                'sas_disabled_badge', 'sas_hidden_badge',
                'sas_auto_delegation_off_hint', 'sas_delegation_global_off',
                'sas_running_tasks_title', 'sas_running_tasks_empty',
                'settings_subagent_tools_summary', 'settings_subagent_entry_summary')
        for rel in ('values/strings.xml', 'values-b+zh+Hans/strings.xml', 'values-b+zh+Hant/strings.xml'):
            text = (RES / rel).read_text()
            for key in keys:
                self.assertIn('name="%s"' % key, text, rel)

    def test_detail_route_is_registered_everywhere_and_preset_screen_is_gone(self):
        route = self.source('ui/navigation/AppRoute.kt')
        table = self.source('ui/navigation/AgentNavigator.kt')
        root = self.source('ui/app/AgentAppRoot.kt')
        shell = self.source('ui/app/AgentAppShell.kt')
        frame = self.source('ui/app/FrameDiagnosticRoute.kt')
        for text in (route, table, root, shell, frame):
            self.assertIn('SubAgentDetail', text)
            self.assertNotIn('SubAgentPresetDetail', text)
        self.assertIn('AppRoute.SubAgentDetail::class', table)
        self.assertIn('data class SubAgentDetail(', route)
        self.assertIn('onOpenAgent = { agentId, sessionScoped ->', root)
        self.assertIn('entry<AppRoute.SubAgentDetail>(swipeDismiss = navSwipeDismiss)', root)
        state = self.source('ui/app/AgentAppState.kt')
        self.assertIn('is SubAgentConfigKey.Global -> error("全局目录不能作为会话运行配置")', state)


if __name__ == '__main__':
    unittest.main()
