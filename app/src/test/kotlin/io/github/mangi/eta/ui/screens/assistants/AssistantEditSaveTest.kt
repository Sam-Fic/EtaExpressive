package io.github.mangi.eta.ui.screens.assistants

import android.app.Application
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import io.github.mangi.eta.R
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.AssistantPrompt
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.AssistantRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 助手编辑页保存回归（issue #4：v5.7.0「人格」页改名/改提示词后无法保存）。
 *
 * 根因是顶栏动作槽只捕获了外层算好的 `dirty`/`saveEnabled`：槽位自身不读 `name`/`prompt`，
 * 文本变化不会让它重组，保存按钮永远停在首次组合的禁用态，点击时 `save()` 拿到的还是
 * 旧的 `dirty=false` 并静默返回。现在槽位与 `save()` 都现读 `dirtyDraft`，这里用真实
 * 点击（而非直接跑语义动作）复现「打字 → 保存 → 落盘 → 返回」全链路。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantEditSaveTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        java.io.File(context.filesDir, "eta-assistants").deleteRecursively()
        Prefs.initLocal(context)
        SettingsDataStore.init(context)
        AgentMemoryRepository.init(context)
        AssistantRepository.init(context)
    }

    @Test
    fun savingNameAndPromptPersists() {
        var backed = false
        compose.setContent {
            MaterialExpressiveTheme(motionScheme = MotionScheme.expressive()) {
                AssistantEditScreen(AssistantPrompt.DEFAULT_ID, onBack = { backed = true })
            }
        }
        compose.waitForIdle()

        // 0 = 名称，1 = 人格提示词，2 = MEMORY.md。
        val fields = compose.onAllNodes(hasSetTextAction())
        fields[0].performTextReplacement("我的主助手")
        fields[1].performTextReplacement("你是一个测试助手。")
        compose.waitForIdle()

        // 真实触摸点击：按钮若仍停在初始禁用态，这一下不会触发保存。
        compose.onNodeWithContentDescription(context.getString(R.string.action_save)).performClick()

        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && !backed) {
            Thread.sleep(50)
            compose.waitForIdle()
        }
        val saved = requireNotNull(AssistantRepository.profile(AssistantPrompt.DEFAULT_ID))
        assertEquals("我的主助手", saved.name)
        assertEquals("你是一个测试助手。", saved.prompt)
        assertTrue("保存成功后应返回上一页", backed)
    }
}