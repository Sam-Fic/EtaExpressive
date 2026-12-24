package io.github.mangi.eta.data.repository

import io.github.mangi.eta.agent.auth.ProviderAuthException
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ModelSource
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderSetting
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object ModelRepository {
    fun modelsByProviderFlow(providerId: String): Flow<List<Model>> =
        allModelsByProviderFlow(providerId).map { models ->
            models.filter { it.isEnabled }.sortedBy { it.sortOrder }
        }

    fun allModelsByProviderFlow(providerId: String): Flow<List<Model>> =
        ProviderRepository.providersFlow().map { providers ->
            providers.firstOrNull { it.id == providerId }
                ?.models
                ?.sortedBy { it.sortOrder }
                .orEmpty()
        }

    suspend fun modelsByProvider(providerId: String): List<Model> =
        ProviderRepository.providerById(providerId)
            ?.models
            ?.sortedBy { it.sortOrder }
            .orEmpty()

    suspend fun saveModel(providerId: String, draft: Model): Model = ProviderRepository.mutationMutex.withLock {
        val models = currentModels(providerId)
        val modelId = draft.modelId.trim()
        val displayName = draft.displayName.trim()
        require(modelId.isNotEmpty()) { "Model ID 不能为空" }
        require(displayName.isNotEmpty()) { "展示名称不能为空" }
        require(draft.contextWindowOverride == null || draft.contextWindowOverride > 0) {
            "上下文长度必须是正整数"
        }
        require(
            models.none { existing ->
                existing.id != draft.id && existing.modelId.trim().equals(modelId, ignoreCase = true)
            }
        ) { "Model ID 已存在" }

        val existing = models.firstOrNull { it.id == draft.id }
        val saved = if (existing == null) {
            draft.copy(
                id = draft.id.ifBlank(::newId),
                modelId = modelId,
                displayName = displayName,
                isBuiltIn = false,
                sortOrder = (models.maxOfOrNull { it.sortOrder } ?: -1) + 1,
                source = ModelSource.MANUAL,
            )
        } else {
            draft.copy(
                id = existing.id,
                modelId = modelId,
                displayName = displayName,
                isBuiltIn = existing.isBuiltIn,
                sortOrder = existing.sortOrder,
                source = existing.source,
                createdAt = existing.createdAt,
            )
        }
        ProviderRepository.replaceModels(
            providerId,
            models.filterNot { it.id == saved.id } + saved,
        )
        saved
    }

    suspend fun deleteModel(providerId: String, modelId: String) {
        ProviderRepository.mutationMutex.withLock {
            ProviderRepository.replaceModels(
                providerId,
                currentModels(providerId).filterNot { it.id == modelId },
            )
        }
        ProviderRepository.repairSelection()
    }

    suspend fun deleteModels(providerId: String, modelIds: Set<String>) {
        if (modelIds.isEmpty()) return
        ProviderRepository.mutationMutex.withLock {
            ProviderRepository.replaceModels(
                providerId,
                currentModels(providerId).filterNot { it.id in modelIds },
            )
        }
        ProviderRepository.repairSelection()
    }

    suspend fun syncRemoteCatalog(
        catalog: RemoteModelCatalog,
        adoptedModelIds: Set<String> = catalog.models.mapTo(mutableSetOf()) { it.modelId },
    ): RemoteModelSyncResult = withContext(Dispatchers.IO) {
        val result = ProviderRepository.mutationMutex.withLock {
            val provider = requireNotNull(ProviderRepository.providerById(catalog.connection.id)) { "Provider 不存在" }
            require(catalog.matches(provider)) { "服务商连接已变更，请重新拉取模型" }
            val binding = catalog.accountBinding
            if (ProviderAuthModes.isOAuth(provider.authMode)) {
                if (binding == null || binding.providerId != provider.id || binding.authMode != provider.authMode ||
                    !ProviderCredentialRepository.isCurrent(binding)
                ) {
                    throw ProviderAuthException("oauth_session_changed", "登录状态已变更，请重新拉取模型")
                }
            } else {
                require(binding == null) { "API Key 模型目录不能携带账号绑定" }
            }
            applyRemoteModels(provider, catalog.models, adoptedModelIds)
        }
        if (result.applied) ProviderRepository.repairSelection()
        result
    }

    private suspend fun applyRemoteModels(
        provider: ProviderSetting,
        fetched: List<Model>,
        adoptedModelIds: Set<String>,
    ): RemoteModelSyncResult {
        val merged = reconcileRemoteModels(
            existing = provider.models.sortedBy { it.sortOrder },
            fetched = fetched.map { it.copy(id = it.id.ifBlank(::newId)) },
            adoptedModelIds = adoptedModelIds,
            authMode = provider.authMode,
        )
        if (merged.result.applied) ProviderRepository.replaceModels(provider.id, merged.models)
        return merged.result
    }

    suspend fun syncRemoteModels(
        providerId: String,
        fetched: List<Model>,
        includeNewModels: Boolean = true,
    ): RemoteModelSyncResult =
        ProviderRepository.mutationMutex.withLock {
            val remoteByKey = fetched
                .asSequence()
                .filter { it.modelId.isNotBlank() }
                .distinctBy { it.modelId.normalizedModelId() }
                .associateBy { it.modelId.normalizedModelId() }
            if (remoteByKey.isEmpty()) {
                return@withLock RemoteModelSyncResult(applied = false)
            }

            val existing = currentModels(providerId)
            // API Key 目录只增不减：远端不再返回的自动导入条目保留成 REMOTE_STALE，
            // 由管理页标注「远端已下架」。账号目录（OAuth）是权威快照，仍按旧规则删除。
            val retainMissing = !ProviderAuthModes.isOAuth(
                requireNotNull(ProviderRepository.providerById(providerId)) { "Provider 不存在" }.authMode
            )
            val consumed = mutableSetOf<String>()
            val merged = buildList {
                existing.forEach { stored ->
                    val key = stored.modelId.normalizedModelId()
                    val remote = remoteByKey[key]
                    when {
                        remote != null -> {
                            consumed += key
                            add(
                                remote.copy(
                                    id = stored.id,
                                    modelId = remote.modelId.trim(),
                                    displayName = remote.displayName.trim().ifBlank { remote.modelId.trim() },
                                    isEnabled = stored.isEnabled,
                                    isBuiltIn = stored.isBuiltIn || remote.isBuiltIn,
                                    customHeaders = stored.customHeaders,
                                    customBody = stored.customBody,
                                    contextWindowOverride = stored.contextWindowOverride,
                                    reasoningOverride = stored.reasoningOverride,
                                    visionOverride = stored.visionOverride,
                                    reasoningCapabilitiesOverride = stored.reasoningCapabilitiesOverride,
                                    preferredReasoningEffort = stored.preferredReasoningEffort,
                                    // 远端重新返回即恢复成 REMOTE，手工来源保持不变。
                                    source = if (stored.source == ModelSource.MANUAL) {
                                        ModelSource.MANUAL
                                    } else {
                                        ModelSource.REMOTE
                                    },
                                    createdAt = stored.createdAt,
                                )
                            )
                        }
                        retainMissing && stored.source == ModelSource.REMOTE ->
                            add(stored.copy(source = ModelSource.REMOTE_STALE))
                        stored.source != ModelSource.REMOTE -> add(stored)
                    }
                }
                remoteByKey.forEach { (key, remote) ->
                    if (includeNewModels && key !in consumed) {
                        add(
                            remote.copy(
                                id = remote.id.ifBlank(::newId),
                                modelId = remote.modelId.trim(),
                                displayName = remote.displayName.trim().ifBlank { remote.modelId.trim() },
                                isBuiltIn = false,
                                source = ModelSource.REMOTE,
                            )
                        )
                    }
                }
            }.mapIndexed { index, model -> model.copy(sortOrder = index) }

            ProviderRepository.replaceModels(providerId, merged)
            ProviderRepository.repairSelection()
            val newlyMissing = existing.count { stored ->
                stored.source == ModelSource.REMOTE &&
                    stored.modelId.normalizedModelId() !in remoteByKey
            }
            RemoteModelSyncResult(
                applied = true,
                fetchedCount = remoteByKey.size,
                addedCount = merged.count { model -> existing.none { it.id == model.id } },
                // removedCount 只统计真正被删掉的条目（OAuth 账号目录）；API Key 路径恒为 0。
                removedCount = if (retainMissing) 0 else newlyMissing,
                // 本次新下架数：此前是 REMOTE、这次远端目录不再返回。已标记过的 STALE 不重复计数。
                missingCount = if (retainMissing) newlyMissing else 0,
            )
        }

    suspend fun addSelectedRemoteModels(providerId: String, selected: List<Model>): Int =
        ProviderRepository.mutationMutex.withLock {
            val existing = currentModels(providerId)
            val existingKeys = existing.map { it.modelId.normalizedModelId() }.toSet()
            val fresh = selected
                .asSequence()
                .filter { it.modelId.isNotBlank() }
                .distinctBy { it.modelId.normalizedModelId() }
                .filter { it.modelId.normalizedModelId() !in existingKeys }
                .map { remote ->
                    remote.copy(
                        id = remote.id.ifBlank(::newId),
                        modelId = remote.modelId.trim(),
                        displayName = remote.displayName.trim().ifBlank { remote.modelId.trim() },
                        isBuiltIn = false,
                        source = ModelSource.REMOTE,
                    )
                }
                .toList()
            if (fresh.isEmpty()) return@withLock 0
            ProviderRepository.replaceModels(
                providerId,
                (existing + fresh).mapIndexed { index, model -> model.copy(sortOrder = index) },
            )
            ProviderRepository.repairSelection()
            fresh.size
        }

    suspend fun reorderModels(providerId: String, ids: List<String>) {
        ProviderRepository.mutationMutex.withLock {
            val models = currentModels(providerId)
            val byId = models.associateBy { it.id }
            val orderedIds = ids.toSet()
            val reordered = ids.mapNotNull { byId[it] } + models.filterNot { it.id in orderedIds }
            ProviderRepository.replaceModels(
                providerId,
                reordered.mapIndexed { index, model -> model.copy(sortOrder = index) },
            )
        }
    }

    fun newId(): String = UUID.randomUUID().toString()

    private suspend fun currentModels(providerId: String): List<Model> =
        requireNotNull(ProviderRepository.providerById(providerId)) { "Provider 不存在" }
            .models
            .sortedBy { it.sortOrder }

    private fun String.normalizedModelId(): String = trim().lowercase()
}

internal data class RemoteModelSyncResult(
    val applied: Boolean,
    val fetchedCount: Int = 0,
    val addedCount: Int = 0,
    /** 真正被删掉的条目（仅 OAuth 账号目录）。 */
    val removedCount: Int = 0,
    /** 本次新标记为远端已下架、但仍保留在本地的条目（仅 API Key 目录）。 */
    val missingCount: Int = 0,
)
