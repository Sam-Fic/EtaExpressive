package io.github.mangi.eta.ui.app

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.ui.model.AgentChatHomeUiState
import io.github.mangi.eta.ui.model.PendingImageUi
import io.github.mangi.eta.ui.model.UserMessageUi
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS")
@LooperMode(LooperMode.Mode.PAUSED)
class AgentAppStateDefaultReasoningTest {
    private lateinit var context: Context
    private lateinit var testContext: Context
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Main.immediate)

    @Before
    fun setUp() {
        // Robolectric 没有 AndroidKeyStore：显式允许测试环境明文回退（生产恒拒绝）。
        io.github.mangi.eta.data.db.ProviderSecretCipher.allowPlaintextFallbackForTests = true
        context = RuntimeEnvironment.getApplication()
        testContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            // 状态机测试不连接 Runtime，避免 Robolectric 返回空 Binder。
            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean = false
        }
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
        context.getSharedPreferences("conversation_input_drafts", Context.MODE_PRIVATE).edit().clear().commit()
        Prefs.initLocal(context)
        requireNotNull(Prefs.localAgentPreferences()).edit().clear().commit()
        SettingsDataStore.init(context)
        ProviderRepository.init(context)
        seedProviders()
    }

    @After
    fun tearDown() {
        scope.cancel()
        ShadowLooper.idleMainLooper()
        requireNotNull(Prefs.localAgentPreferences()).edit().clear().commit()
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
    }

    @Test
    fun pureDraftFollowsDefaultsAcrossModels() {
        setDefault(enabled = true, effort = ReasoningEffort.HIGH)
        val app = newDraftApp()
        awaitCondition(app) {
            app.modelPickerState.selectedModel?.id == FULL_ID &&
                app.homeState.reasoningEffort == ReasoningEffort.HIGH &&
                !app.modelPickerState.isChanging
        }

        app.selectModel(OTHER_ID)
        awaitCondition(app) {
            app.homeState.modelId == OTHER_ID &&
                app.homeState.reasoningEffort == ReasoningEffort.HIGH &&
                !app.modelPickerState.isChanging
        }

        app.selectModel(FULL_ID)
        awaitCondition(app) {
            app.homeState.modelId == FULL_ID &&
                app.homeState.reasoningEffort == ReasoningEffort.HIGH &&
                !app.modelPickerState.isChanging
        }
        setDefault(enabled = false, effort = ReasoningEffort.HIGH)
        awaitCondition(app) { app.homeState.reasoningEffort == ReasoningEffort.OFF }
        assertFalse(app.homeState.thinkingEnabled)
    }

    @Test
    fun missingEffortUsesEnabledProviderDefaultInsteadOfOff() {
        requireNotNull(Prefs.localAgentPreferences()).edit()
            .putBoolean(Prefs.Keys.AGENT_THINKING_ENABLED, true)
            .remove(Prefs.Keys.AGENT_DEFAULT_REASONING_EFFORT)
            .commit()
        val app = newDraftApp()
        awaitCondition(app) {
            app.modelPickerState.selectedModel?.id == FULL_ID &&
                app.homeState.reasoningEffort == ReasoningEffort.DEFAULT &&
                !app.modelPickerState.isChanging
        }
        assertTrue(app.homeState.thinkingEnabled)
    }

    @Test
    fun manualDraftChoiceSurvivesDefaultsButDoesNotBecomeModelMemory() {
        setDefault(enabled = false, effort = ReasoningEffort.MAX)
        val app = newDraftApp()
        awaitCondition(app) {
            app.modelPickerState.selectedModel?.id == FULL_ID && !app.modelPickerState.isChanging
        }

        app.updateReasoningEffort(ReasoningEffort.HIGH)
        setDefault(enabled = true, effort = ReasoningEffort.MAX)
        ShadowLooper.idleMainLooper()
        assertEquals(ReasoningEffort.HIGH, app.homeState.reasoningEffort)
        assertTrue(memory(app).isEmpty())

        app.createConversation()
        assertEquals(ReasoningEffort.MAX, app.homeState.reasoningEffort)
        setDefault(enabled = false, effort = ReasoningEffort.MAX)
        ShadowLooper.idleMainLooper()
        assertEquals(ReasoningEffort.MAX, app.homeState.reasoningEffort)
        assertTrue(memory(app).isEmpty())

        app.createConversation()
        assertEquals(ReasoningEffort.OFF, app.homeState.reasoningEffort)
        setDefault(enabled = true, effort = ReasoningEffort.MAX)
        ShadowLooper.idleMainLooper()
        assertEquals(ReasoningEffort.OFF, app.homeState.reasoningEffort)

        app.createConversation()
        assertEquals(ReasoningEffort.MAX, app.homeState.reasoningEffort)
    }

    @Test
    fun choosingTheCurrentDraftValueStillMarksItAsManual() {
        setDefault(enabled = true, effort = ReasoningEffort.HIGH)
        val app = newDraftApp()
        awaitCondition(app) {
            app.modelPickerState.selectedModel?.id == FULL_ID &&
                app.homeState.reasoningEffort == ReasoningEffort.HIGH &&
                !app.modelPickerState.isChanging
        }

        app.updateReasoningEffort(ReasoningEffort.HIGH)
        setDefault(enabled = false, effort = ReasoningEffort.HIGH)
        ShadowLooper.idleMainLooper()
        assertEquals(ReasoningEffort.HIGH, app.homeState.reasoningEffort)
    }

    @Test
    fun typedAndAttachedDraftsDoNotFollowDefaults() {
        setDefault(enabled = true, effort = ReasoningEffort.HIGH)
        val app = newDraftApp()
        awaitCondition(app) {
            app.modelPickerState.selectedModel?.id == FULL_ID && !app.modelPickerState.isChanging
        }

        app.currentDraftField().setTextAndPlaceCursorAtEnd("保留这段草稿")
        setDefault(enabled = false, effort = ReasoningEffort.HIGH)
        ShadowLooper.idleMainLooper()
        assertEquals(ReasoningEffort.HIGH, app.homeState.reasoningEffort)

        app.currentDraftField().setTextAndPlaceCursorAtEnd("")
        val attached = app.homeState.copy(
            pendingImages = listOf(
                PendingImageUi(
                    id = "image",
                    uri = "content://image",
                    dataUrl = "data:image/png;base64,AA==",
                    mimeType = "image/png",
                ),
            ),
        )
        call(app, "updateCurrentConversation", attached)
        setDefault(enabled = true, effort = ReasoningEffort.MAX)
        ShadowLooper.idleMainLooper()
        assertEquals(ReasoningEffort.HIGH, app.homeState.reasoningEffort)

        call(app, "updateCurrentConversation", attached.copy(pendingImages = emptyList()))
        setDefault(enabled = true, effort = ReasoningEffort.XHIGH)
        awaitCondition(app) { app.homeState.reasoningEffort == ReasoningEffort.XHIGH }
    }

    @Test
    fun typedDraftKeepsManualEffortWhenSwitchingModels() {
        setDefault(enabled = false, effort = ReasoningEffort.MAX)
        val app = newDraftApp()
        awaitCondition(app) {
            app.modelPickerState.selectedModel?.id == FULL_ID && !app.modelPickerState.isChanging
        }

        app.updateReasoningEffort(ReasoningEffort.HIGH)
        app.currentDraftField().setTextAndPlaceCursorAtEnd("这段草稿使用手工选择的档位")
        app.selectModel(OFF_ID)
        awaitCondition(app) { app.homeState.modelId == OFF_ID && !app.modelPickerState.isChanging }

        assertEquals(ReasoningEffort.HIGH, app.homeState.reasoningEffort)
        assertEquals(true, field(app, "currentDraftReasoningCustomized"))
        app.selectModel(FULL_ID)
        awaitCondition(app) { app.homeState.modelId == FULL_ID && !app.modelPickerState.isChanging }
        assertEquals(ReasoningEffort.HIGH, app.homeState.reasoningEffort)
    }

    @Test
    fun loadedAndExistingEmptyConversationsKeepTheirOwnEffort() {
        setDefault(enabled = false, effort = ReasoningEffort.MAX)
        saveConversation(
            id = EXISTING_ID,
            state = AgentChatHomeUiState(
                messages = listOf(UserMessageUi("user", "已有消息")),
                history = listOf(AgentModelClient.ConversationMessage(role = "user", content = "已有消息")),
                input = "",
                isStreaming = false,
                thinkingEnabled = true,
                reasoningEffort = ReasoningEffort.LOW,
                providerId = PROVIDER_ID,
                modelId = FULL_ID,
            ),
        )
        val app = AgentAppState(testContext, scope)
        awaitCondition(app) {
            field(app, "conversationsHydrated") == true &&
                app.modelPickerState.selectedModel?.id == FULL_ID &&
                !app.modelPickerState.isChanging
        }
        app.selectConversation(EXISTING_ID)
        awaitCondition(app) {
            app.homeState.modelId == FULL_ID &&
                app.homeState.messages.isNotEmpty() &&
                !app.modelPickerState.isChanging
        }
        assertEquals(ReasoningEffort.LOW, app.homeState.reasoningEffort)

        setDefault(enabled = true, effort = ReasoningEffort.MAX)
        ShadowLooper.idleMainLooper()
        assertEquals(ReasoningEffort.LOW, app.homeState.reasoningEffort)

        app.createConversation()
        assertEquals(ReasoningEffort.MAX, app.homeState.reasoningEffort)
        setDefault(enabled = false, effort = ReasoningEffort.MAX)
        ShadowLooper.idleMainLooper()
        assertEquals(ReasoningEffort.MAX, app.homeState.reasoningEffort)
    }

    @Test
    fun explicitOffModelMemoryWinsAndConversationChoicesAreRemembered() {
        setDefault(enabled = true, effort = ReasoningEffort.HIGH)
        val app = newDraftApp()
        awaitCondition(app) {
            app.modelPickerState.selectedModel?.id == FULL_ID && !app.modelPickerState.isChanging
        }

        app.selectModel(OFF_ID)
        awaitCondition(app) {
            app.homeState.modelId == OFF_ID &&
                app.homeState.reasoningEffort == ReasoningEffort.OFF &&
                !app.modelPickerState.isChanging
        }
        app.selectModel(FULL_ID)
        awaitCondition(app) { app.homeState.reasoningEffort == ReasoningEffort.HIGH }

        app.createConversation()
        app.updateReasoningEffort(ReasoningEffort.LOW)
        app.selectModel(OFF_ID)
        awaitCondition(app) { app.homeState.modelId == OFF_ID && app.homeState.reasoningEffort == ReasoningEffort.OFF }
        app.selectModel(FULL_ID)
        awaitCondition(app) {
            app.homeState.modelId == FULL_ID &&
                app.homeState.reasoningEffort == ReasoningEffort.LOW &&
                !app.modelPickerState.isChanging
        }
    }

    @Test
    fun unknownCapabilitiesKeepRequestedDefaultUntilCapabilitiesArrive() {
        setDefault(enabled = true, effort = ReasoningEffort.HIGH)
        val app = newDraftApp()
        awaitCondition(app) {
            app.modelPickerState.selectedModel?.id == FULL_ID && !app.modelPickerState.isChanging
        }

        app.selectModel(UNKNOWN_ID)
        awaitCondition(app) {
            app.homeState.modelId == UNKNOWN_ID &&
                app.homeState.reasoningEffort == ReasoningEffort.HIGH &&
                !app.modelPickerState.isChanging
        }
    }

    private fun newDraftApp(): AgentAppState {
        val app = AgentAppState(testContext, scope)
        awaitCondition(app) {
            field(app, "conversationsHydrated") == true &&
                app.modelPickerState.selectedModel?.id == FULL_ID &&
                !app.modelPickerState.isChanging
        }
        // 启动水合会选中调度台；显式切到未绑定草稿，避免把系统会话当成默认值用例。
        app.javaClass.getDeclaredField("selectedConversationId").apply { isAccessible = true }.set(app, null)
        val draft = call(app, "newDraftChatState") as AgentChatHomeUiState
        call(app, "updateCurrentConversation", draft)
        return app
    }

    private fun setDefault(enabled: Boolean, effort: ReasoningEffort) {
        requireNotNull(Prefs.localAgentPreferences()).edit()
            .putBoolean(Prefs.Keys.AGENT_THINKING_ENABLED, enabled)
            .putString(Prefs.Keys.AGENT_DEFAULT_REASONING_EFFORT, effort.wireValue)
            .commit()
    }

    private fun saveConversation(id: String, state: AgentChatHomeUiState) = runBlocking {
        AgentConversationStore.save(
            context = context,
            selectedConversationId = id,
            conversationsById = mapOf(id to state),
            titles = mapOf(id to "已有对话"),
            updatedAt = mapOf(id to 1L),
        )
    }

    private fun seedProviders() = runBlocking {
        val capabilities = ModelReasoningCapabilities(
            supportedEfforts = listOf(
                ReasoningEffort.LOW,
                ReasoningEffort.MEDIUM,
                ReasoningEffort.HIGH,
                ReasoningEffort.XHIGH,
                ReasoningEffort.MAX,
            ),
            canDisable = true,
        )
        ProviderRepository.addProvider(
            OpenAiCompatibleProviderSetting(
                id = PROVIDER_ID,
                name = "Reasoning Test",
                baseUrl = "https://example.invalid/v1",
                apiKey = "test-key",
                models = listOf(
                    Model(FULL_ID, "full-reasoning", "Full", reasoningCapabilities = capabilities),
                    Model(
                        OTHER_ID,
                        "other-reasoning",
                        "Other",
                        reasoningCapabilities = capabilities,
                    ),
                    Model(
                        OFF_ID,
                        "off-reasoning",
                        "Off",
                        reasoningCapabilities = capabilities,
                        preferredReasoningEffort = ReasoningEffort.OFF,
                    ),
                    Model(UNKNOWN_ID, "unknown-reasoning-model", "Unknown"),
                ),
            ),
        )
        RuntimeConfigRepository.setSelectedModelId(FULL_ID)
    }

    @Suppress("UNCHECKED_CAST")
    private fun memory(app: AgentAppState): Map<String, ReasoningEffort> =
        field(app, "modelReasoningMemory") as Map<String, ReasoningEffort>

    private fun awaitCondition(app: AgentAppState, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
            Thread.sleep(1)
        }
        assertTrue(
            "条件未满足：binding=${app.homeState.providerId}/${app.homeState.modelId}，" +
                "effort=${app.homeState.reasoningEffort}，selected=${app.modelPickerState.selectedModel?.id}，" +
                "loaded=${app.homeState.conversationContentLoaded}，" +
                "conversation=${field(app, "selectedConversationId")}，" +
                "draftLength=${app.currentDraftField().text.length}，" +
                "images=${app.homeState.pendingImages.size}，" +
                "customized=${field(app, "currentDraftReasoningCustomized")}",
            condition(),
        )
    }

    private fun field(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun call(target: Any, name: String, vararg args: Any?): Any? =
        target.javaClass.declaredMethods.single { it.name == name && it.parameterCount == args.size }
            .apply { isAccessible = true }.invoke(target, *args)

    private companion object {
        const val PROVIDER_ID = "provider-reasoning-test"
        const val FULL_ID = "model-full"
        const val OTHER_ID = "model-other"
        const val OFF_ID = "model-off"
        const val UNKNOWN_ID = "model-unknown"
        const val EXISTING_ID = "conv-existing"
    }
}
