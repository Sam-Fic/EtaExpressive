"""安全锁屏「状态气泡」的静态接线守卫（不编译 Kotlin、不跑引擎）。

钉住四件事：
- manifest 里的锁屏 Activity 带 showWhenLocked+turnScreenOn、主进程、不导出；
- 唤醒链路四道入口都先过 AssistantKeyguardGate.route（任一命中即分流到气泡）；
- 承载 Activity 不渲染任何结果内容（无 transcript / messages / 面板 / 事件）；
- 三条气泡文案在三份语言齐全。

注意：manifest 含 mimeType="*/*"，文本级正则易被注释剥离吞掉其后代码，这里一律用 XML 解析；
新增断言务必先 revert-test（临时注释改动确认会变红）。
"""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[4]
KOTLIN = ROOT / 'app/src/main/kotlin/io/github/mangi/eta'
ANDROID_NS = '{http://schemas.android.com/apk/res/android}'


def read(path):
    path = Path(path)
    return (path if path.is_absolute() else KOTLIN / path).read_text(encoding='utf-8')


class AssistantKeyguardBubbleContractTest(unittest.TestCase):
    def test_manifest_declares_lockscreen_activity(self):
        root = ET.parse(ROOT / 'app/src/main/AndroidManifest.xml').getroot()
        activity = next(
            (element for element in root.iter('activity')
             if element.get(ANDROID_NS + 'name') == '.agent.voice.EtaKeyguardAssistActivity'),
            None,
        )
        self.assertIsNotNone(activity, '锁屏气泡 Activity 未在 manifest 注册')
        # 安全锁屏可见性靠这两项框架保证；缺任一就回到「盖不住安全锁屏」的老问题。
        self.assertEqual(activity.get(ANDROID_NS + 'showWhenLocked'), 'true')
        self.assertEqual(activity.get(ANDROID_NS + 'turnScreenOn'), 'true')
        self.assertEqual(activity.get(ANDROID_NS + 'exported'), 'false')
        self.assertEqual(activity.get(ANDROID_NS + 'excludeFromRecents'), 'true')
        self.assertEqual(activity.get(ANDROID_NS + 'theme'), '@style/Theme.EtaVoiceAssistBridge')
        # 主进程：不声明 android:process，以便直读 run/听写状态、零跨进程。
        self.assertIsNone(activity.get(ANDROID_NS + 'process'))

    def test_route_wired_at_all_four_wake_funnels(self):
        service = read('agent/voice/EtaVoiceInteractionService.kt')
        # 1) 锁屏原语回调；2) 透明桥 onCreate（ACTION_ASSIST 系统直起，最稳一环）。
        launch = service.split('override fun onLaunchVoiceAssistFromKeyguard()', 1)[1].split(
            'private fun showEtaSession()', 1)[0]
        self.assertIn('AssistantKeyguardGate.route(this)', launch)
        bridge = service.split('class EtaVoiceAssistActivity', 1)[1]
        self.assertIn('AssistantKeyguardGate.route(this)', bridge)

        # 3) 会话 onShow。
        session = read('agent/voice/EtaVoiceInteractionSession.kt')
        on_show = session.split('override fun onShow(', 1)[1].split('override fun onBackPressed()', 1)[0]
        self.assertIn('AssistantKeyguardGate.route(context)', on_show)

        # 4) 浮窗服务 showEntry 兜底，且必须在 performWakeHaptic 之前（不重复震动、不弹 panel）。
        overlay = read('agent/voice/EtaAssistantOverlayService.kt')
        entry = overlay.split('private fun showEntry()', 1)[1].split('performWakeHaptic()', 1)[0]
        self.assertIn('AssistantKeyguardGate.route(this)', entry)

    def test_keyguard_activity_never_renders_result_content(self):
        source = read('agent/voice/EtaKeyguardAssistActivity.kt')
        # 承载体本身必须锁屏可见 + 点亮屏幕 + 靠解锁事件收尾。
        self.assertIn('setShowWhenLocked(true)', source)
        self.assertIn('setTurnScreenOn(true)', source)
        self.assertIn('Intent.ACTION_USER_PRESENT', source)
        # 隐私红线：绝不引用会带出对话结果的现成件/字段。
        for forbidden in (
            'AgentConversationMessages',
            'Material3ComposerBody',
            'EtaVoicePanel',
            'state.messages',
            'dictation.transcript',
            'session.transcript',
            '.transcript',
            'onCommitText',
        ):
            self.assertNotIn(forbidden, source, f'锁屏 Activity 不应出现结果渲染面：{forbidden}')
        # run 事件一律丢弃（不把流式回答带上锁屏）。
        self.assertIn('onEvent = {}', source)
        # 文本只取固定 string。
        self.assertIn('R.string.assistant_keyguard_capturing', source)
        self.assertIn('R.string.assistant_keyguard_wait_result', source)
        self.assertIn('R.string.assistant_keyguard_unlock_required', source)

    def test_keyguard_activity_dispatches_like_voice_overlay(self):
        source = read('agent/voice/EtaKeyguardAssistActivity.kt')
        # 复用同一条 external-entry 交接通路：派发前先 publish，解锁后主 App 靠它续画。
        self.assertIn('AgentLiveRunHandoff.publish(', source)
        self.assertIn('AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE', source)
        self.assertIn('AgentRuntimeWire.EntryHandoff(', source)
        # 未解锁即开录，走应用内同款听写实体而非 panel 令牌。
        self.assertIn('ComposerDictation(this)', source)
        self.assertIn('.start()', source)

    def test_lockscreen_strings_exist_in_every_locale(self):
        keys = (
            'assistant_keyguard_capturing',
            'assistant_keyguard_wait_result',
            'assistant_keyguard_unlock_required',
        )
        for directory in ('values', 'values-b+zh+Hans', 'values-b+zh+Hant'):
            root = ET.parse(ROOT / 'app/src/main/res' / directory / 'strings.xml').getroot()
            names = [element.get('name') for element in root]
            for key in keys:
                self.assertIn(key, names, f'{directory}/strings.xml 缺 {key}')


if __name__ == '__main__':
    unittest.main()
