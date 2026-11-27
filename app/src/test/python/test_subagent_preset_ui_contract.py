"""子代理设置页源码契约：一层全局目录 + 本会话稀疏覆盖；不再有预设组。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[3] / 'src/main/kotlin/io/github/mangi/eta'
RES = Path(__file__).resolve().parents[3] / 'src/main/res'


class SubAgentCatalogUiContractTest(unittest.TestCase):
    def source(self, path):
        return (ROOT / path).read_text()

    def test_settings_page_is_one_global_catalog_plus_session_section(self):
        shell = self.source('ui/SubAgentSettingsScreen.kt')
        for needle in (
            'conversationEditor: ConversationSubAgentEditor? = LocalConversationSubAgentEditor.current',
            'ConversationSubAgentEditor(SubAgentConfigKey.Global, repository)',
            'LocalConversationSubAgentEditor provides catalogEditor',
            'SubAgentProfileRow(', 'settings = true', 'roleEditable = false',
            'conversationEditor.setEnabled(it)', 'conversationEditor.setHidden(profile.id, !next)',
            'R.string.sas_catalog_title', 'R.string.sas_conversation_title',
            'R.string.sas_session_visible_for',
        ):
            self.assertIn(needle, shell)
        # 组列表、应用组、组详情路由都必须消失。
        for gone in ('SubAgentPresetCatalog', 'appliedPreset', 'presetApplicationToken', 'applyPreset(',
                     'addPreset(', 'SubAgentPresetDetail', 'onOpenPreset', 'SubAgentPresetDirectory',
                     'scoped('):
            self.assertNotIn(gone, shell)
        self.assertFalse((ROOT / 'ui/SubAgentPresetDetailScreen.kt').exists())
        self.assertFalse((ROOT / 'ui/components/SubAgentPresetDirectory.kt').exists())
        self.assertFalse((ROOT / 'agent/delegation/SubAgentPresetCatalog.kt').exists())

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
                'sas_session_hint', 'sas_session_no_catalog')
        for rel in ('values/strings.xml', 'values-b+zh+Hans/strings.xml', 'values-b+zh+Hant/strings.xml'):
            text = (RES / rel).read_text()
            for key in keys:
                self.assertIn('name="%s"' % key, text, rel)

    def test_detail_route_and_preset_screen_are_gone(self):
        route = self.source('ui/navigation/AppRoute.kt')
        table = self.source('ui/navigation/AgentNavigator.kt')
        root = self.source('ui/app/AgentAppRoot.kt')
        self.assertNotIn('SubAgentPresetDetail', route)
        self.assertNotIn('SubAgentPresetDetail', table)
        self.assertNotIn('SubAgentPresetDetail', root)
        state = self.source('ui/app/AgentAppState.kt')
        self.assertIn('is SubAgentConfigKey.Global -> error("全局目录不能作为会话运行配置")', state)


if __name__ == '__main__':
    unittest.main()
