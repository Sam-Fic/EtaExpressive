package io.github.mangi.eta.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderModelSelectionTest {
    @Test
    fun rememberedModelWinsEvenIfItIsNotFirst() {
        val provider = provider(
            model("qwen3.7-plus", sortOrder = 0),
            model("glm-5.2", sortOrder = 1),
        )

        assertEquals("glm-5.2", provider.selectedOrFirstModel(provider.models[1].id)?.modelId)
    }

    @Test
    fun fallbackSkipsModelsWithoutChatScene() {
        // 远端目录全量后第一条可能是 embedding / ASR，默认模型不能落在它们身上。
        val provider = provider(
            model("text-embedding-v4", sortOrder = 0),
            model("whisper-1", sortOrder = 1),
            model("qwen3.7-plus", sortOrder = 2),
        )

        assertEquals("qwen3.7-plus", provider.selectedOrFirstModel(null)?.modelId)
    }

    @Test
    fun fallbackUsesGenerationModelWhenProviderHasNoChatModel() {
        val provider = provider(
            model("text-embedding-v4", sortOrder = 0),
            model("qwen-image-2.0-pro", sortOrder = 1),
        )

        assertEquals("qwen-image-2.0-pro", provider.selectedOrFirstModel(null)?.modelId)
    }

    private fun provider(vararg models: Model) = CustomProviderSetting(
        id = "provider",
        name = "Provider",
        baseUrl = "https://example.com",
        models = models.toList(),
    )

    private fun model(modelId: String, sortOrder: Int) = Model(
        id = modelId,
        modelId = modelId,
        displayName = modelId,
        sortOrder = sortOrder,
    )
}