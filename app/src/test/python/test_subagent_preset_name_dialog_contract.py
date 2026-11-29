"""共享名称表单契约：仍用于子代理改名，M3-only 宿主与输入行为不变。"""
from pathlib import Path
import unittest

SRC = Path(__file__).resolve().parents[2]
MAIN = SRC / 'main/kotlin/io/github/mangi/eta'


class SubAgentNameDialogContractTest(unittest.TestCase):
    def test_real_name_form_uses_existing_window_host_and_preserves_input_and_actions(self):
        form = (MAIN / 'ui/components/SubAgentPresetNameDialog.kt').read_text()
        # M3-only：弹窗宿主走自适应 EtaDialog（官方 AlertDialog 包装），动作行走共享 EtaDialogActions。
        self.assertIn('import io.github.mangi.eta.ui.adaptive.EtaDialog', form)
        self.assertIn('import io.github.mangi.eta.ui.adaptive.EtaDialogActions', form)
        for needle in ('EtaDialog(', 'show = true', 'Column(Modifier.fillMaxWidth())',
                       'EtaFormTextField(', 'value = name', 'onValueChange = { onNameChange(it.take(80)) }',
                       'fieldHint: String = stringResource(R.string.spn_group_name)', 'hint = fieldHint',
                       'singleLine = true', 'onDismissRequest = onDismiss',
                       'EtaDialogActions(',
                       'confirmText = stringResource(R.string.action_save)',
                       'cancelText = stringResource(R.string.action_cancel)',
                       'confirmEnabled = saveEnabled', 'onCancel = onDismiss', 'onConfirm = onSave'):
            self.assertIn(needle, form)
        self.assertNotIn('import top.yukonga.miuix.kmp.window.WindowDialog', form)
        self.assertNotIn('WindowDialog(', form)
        self.assertNotIn('import androidx.compose.material3.AlertDialog', form)
        self.assertNotIn('OutlinedTextField(', form)  # Retain the shared production input styling.
        self.assertNotIn('BasicTextField(', form)
        self.assertNotIn('weight(', form)

    def test_detail_page_renames_catalog_agents_through_the_editor(self):
        detail = (MAIN / 'ui/SubAgentDetailScreen.kt').read_text()
        dialog = detail.split('if (nameDialog && catalogProfile != null) {', 1)[1].split('if (deleteDialog', 1)[0]
        self.assertIn('SubAgentPresetNameDialog(', dialog)
        self.assertIn('title = stringResource(R.string.sas_rename_agent)', dialog)
        self.assertIn('onNameChange = {', dialog)
        self.assertIn('catalogEditor.updateProfile(agentId) { it.copy(name = name.trim()) }', dialog)
        # 不再有组名新增/重命名写入口。
        for screen in (detail, (MAIN / 'ui/SubAgentSettingsScreen.kt').read_text()):
            self.assertNotIn('addPreset(', screen)
            self.assertNotIn('renamePreset(', screen)


if __name__ == '__main__':
    unittest.main()
