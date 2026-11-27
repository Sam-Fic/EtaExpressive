package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.delegation.ConversationSubAgentPreferences
import io.github.mangi.eta.agent.delegation.SubAgentConfigKey
import io.github.mangi.eta.agent.delegation.SubAgentParallelModel
import io.github.mangi.eta.agent.delegation.SubAgentProfile
import io.github.mangi.eta.agent.delegation.SubAgentTaskTier
import io.github.mangi.eta.agent.model.ImageResolutionTier
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ProviderSetting
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.repository.ProviderRepository
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * 管理 Eta 的子代理。
 *
 * 子代理属于一层全局目录（Global owner），所有会话默认继承目录里 enabled 的代理；
 * 当前会话可以关掉自动委派（set_delegation）或逐条隐藏代理（set_visible）。
 * 与设置页复用同一份存储，因此这里的改动与人手编辑完全等价，并从下一次回复生效。
 */
internal class AgentSelfSubAgentTools(private val conversationId: String = "") {

    fun execute(args: JSONObject): String = io {
        // 校验失败（名称不合法、存储耐久性未知）会抛出异常；
        // 工具门禁本身不捕获，所以在这里转成结构化错误回报给模型。
        try {
            when (val action = args.optString("action").trim()) {
                "list" -> list()
                "add_agent" -> addAgent(args)
                "update_agent" -> updateAgent(args)
                "remove_agent" -> removeAgent(args)
                "set_delegation" -> setDelegation(args)
                "set_visible" -> setVisible(args)
                else -> error("INVALID_ARGUMENT", "action 取值无效：$action")
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            error("INTERNAL_ERROR", failure.message ?: "子代理操作失败")
        }
    }

    private suspend fun list(): String {
        val repository = ConversationSubAgentPreferences()
        val providers = ProviderRepository.allProviders()
        val catalog = repository.snapshot(SubAgentConfigKey.Global)
        val session = conversationId.takeIf { it.isNotBlank() }?.let { id ->
            runCatching { repository.snapshot(SubAgentConfigKey.Conversation(id)) }.getOrNull()
        }
        val agents = JSONArray()
        catalog.profiles.forEach { profile ->
            agents.put(
                profileDetail(profile, providers)
                    .put("visible", session?.hiddenProfileIds?.contains(profile.id) != true),
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("action", "list")
            .put("auto_delegation", session?.enabled ?: true)
            .put("sub_agent_count", catalog.profiles.size)
            .put("sub_agents", agents)
            .toString()
    }

    private suspend fun addAgent(args: JSONObject): String {
        val repository = ConversationSubAgentPreferences()
        val catalog = repository.snapshot(SubAgentConfigKey.Global)
        if (catalog.profiles.size >= MAX_AGENTS) return error("CATALOG_FULL", "最多 $MAX_AGENTS 个子代理")
        val name = args.optString("agent_name").trim()
        if (name.isBlank()) return error("INVALID_ARGUMENT", "add_agent 需要提供 agent_name")
        if (name.length > MAX_NAME) return error("INVALID_ARGUMENT", "子代理名称不能超过 $MAX_NAME 个字符")
        val role = args.optString("role").trim().ifBlank { "implementation" }
        if (role !in ROLES) return error("INVALID_ARGUMENT", "role 取值无效：$role")
        if (catalog.profiles.any { it.name.equals(name, ignoreCase = true) }) {
            return error("NAME_TAKEN", "已有同名子代理：$name")
        }
        val base = SubAgentProfile(
            id = UUID.randomUUID().toString(), name = name, role = role,
            enabled = if (args.has("enabled")) args.optBoolean("enabled") else true,
        )
        val providers = ProviderRepository.allProviders()
        return when (val outcome = applyProfileFields(base, args, providers)) {
            is Outcome.Failure -> error(outcome.code, outcome.message)
            is Outcome.Ok -> {
                val result = repository.updateConfirmedProfile(
                    owner = SubAgentConfigKey.Global,
                    profileId = outcome.profile.id,
                    binding = outcome.binding,
                ) { config -> config.copy(profiles = config.profiles + outcome.profile) }
                if (result !is ConversationSubAgentPreferences.WriteResult.Saved) {
                    error("WRITE_FAILED", "写入子代理失败")
                } else {
                    agentResult("add_agent", outcome.profile, providers)
                }
            }
        }
    }

    private suspend fun updateAgent(args: JSONObject): String {
        val repository = ConversationSubAgentPreferences()
        val catalog = repository.snapshot(SubAgentConfigKey.Global)
        val agentInput = args.optString("agent").trim()
        if (agentInput.isBlank()) return error("INVALID_ARGUMENT", "update_agent 需要提供 agent")
        val current = catalog.profiles.firstOrNull { it.id == agentInput || it.name.equals(agentInput, ignoreCase = true) }
            ?: return error("AGENT_NOT_FOUND", "目录中没有子代理：$agentInput")
        val providers = ProviderRepository.allProviders()
        val outcome = when (val value = applyProfileFields(current, args, providers)) {
            is Outcome.Failure -> return error(value.code, value.message)
            is Outcome.Ok -> value
        }
        if (catalog.profiles.any { it.id != current.id && it.name.equals(outcome.profile.name, ignoreCase = true) }) {
            return error("NAME_TAKEN", "已有同名子代理：${outcome.profile.name}")
        }
        val result = repository.updateConfirmedProfile(
            owner = SubAgentConfigKey.Global,
            profileId = current.id,
            binding = outcome.binding,
        ) { config -> config.copy(profiles = config.profiles.map { if (it.id == current.id) outcome.profile else it }) }
        if (result !is ConversationSubAgentPreferences.WriteResult.Saved) return error("WRITE_FAILED", "写入子代理失败")
        return agentResult("update_agent", outcome.profile, providers)
    }

    private fun removeAgent(args: JSONObject): String {
        val repository = ConversationSubAgentPreferences()
        val catalog = repository.snapshot(SubAgentConfigKey.Global)
        val agentInput = args.optString("agent").trim()
        if (agentInput.isBlank()) return error("INVALID_ARGUMENT", "remove_agent 需要提供 agent")
        val current = catalog.profiles.firstOrNull { it.id == agentInput || it.name.equals(agentInput, ignoreCase = true) }
            ?: return error("AGENT_NOT_FOUND", "目录中没有子代理：$agentInput")
        val result = repository.update(SubAgentConfigKey.Global) { config ->
            config.copy(profiles = config.profiles.filterNot { it.id == current.id })
        }
        if (result !is ConversationSubAgentPreferences.WriteResult.Saved) return error("WRITE_FAILED", "删除子代理失败")
        return JSONObject()
            .put("ok", true)
            .put("action", "remove_agent")
            .put("agent_id", current.id)
            .put("agent_name", current.name)
            .put("effect", "next_reply")
            .toString()
    }

    private fun setDelegation(args: JSONObject): String {
        if (!args.has("enabled")) return error("INVALID_ARGUMENT", "set_delegation 需要提供 enabled")
        val owner = sessionOwner() ?: return error("CONVERSATION_UNAVAILABLE", "当前没有可修改的会话")
        val enabled = args.optBoolean("enabled")
        val result = ConversationSubAgentPreferences().update(owner) { it.copy(enabled = enabled) }
        if (result !is ConversationSubAgentPreferences.WriteResult.Saved) return error("WRITE_FAILED", "写入自动委派失败")
        return JSONObject()
            .put("ok", true)
            .put("action", "set_delegation")
            .put("auto_delegation", result.config.enabled)
            .put("effect", "next_reply")
            .toString()
    }

    private fun setVisible(args: JSONObject): String {
        if (!args.has("visible")) return error("INVALID_ARGUMENT", "set_visible 需要提供 visible")
        val owner = sessionOwner() ?: return error("CONVERSATION_UNAVAILABLE", "当前没有可修改的会话")
        val repository = ConversationSubAgentPreferences()
        val agentInput = args.optString("agent").trim()
        if (agentInput.isBlank()) return error("INVALID_ARGUMENT", "set_visible 需要提供 agent")
        val catalog = repository.snapshot(SubAgentConfigKey.Global)
        val agent = catalog.profiles.firstOrNull { it.id == agentInput || it.name.equals(agentInput, ignoreCase = true) }
            ?: return error("AGENT_NOT_FOUND", "目录中没有子代理：$agentInput")
        val visible = args.optBoolean("visible")
        val result = repository.update(owner) { config ->
            config.copy(hiddenProfileIds = if (visible) config.hiddenProfileIds - agent.id
            else config.hiddenProfileIds + agent.id)
        }
        if (result !is ConversationSubAgentPreferences.WriteResult.Saved) return error("WRITE_FAILED", "写入可见性失败")
        return JSONObject()
            .put("ok", true)
            .put("action", "set_visible")
            .put("agent_id", agent.id)
            .put("agent_name", agent.name)
            .put("visible", visible)
            .put("effect", "next_reply")
            .toString()
    }

    private fun sessionOwner(): SubAgentConfigKey.Conversation? =
        conversationId.takeIf { it.isNotBlank() }?.let { SubAgentConfigKey.Conversation(it) }

    /** 把一个 profile 的字段改动落成新值；provider/model 会解析成真实实体并给出运行池绑定。 */
    private fun applyProfileFields(
        current: SubAgentProfile,
        args: JSONObject,
        providers: List<ProviderSetting>,
    ): Outcome {
        var next = current
        if (args.has("agent_name")) {
            val name = args.optString("agent_name").trim()
            if (name.isEmpty()) return Outcome.Failure("INVALID_ARGUMENT", "agent_name 不能为空")
            if (name.length > MAX_NAME) return Outcome.Failure("INVALID_ARGUMENT", "子代理名称不能超过 $MAX_NAME 个字符")
            next = next.copy(name = name)
        }
        if (args.has("enabled")) next = next.copy(enabled = args.optBoolean("enabled"))
        if (args.has("role")) {
            val role = args.optString("role").trim()
            if (role !in ROLES) return Outcome.Failure("INVALID_ARGUMENT", "role 取值无效：$role")
            next = next.withRole(role)
        }
        if (args.has("task_tier")) {
            val raw = args.optString("task_tier").trim()
            if (raw.isEmpty()) {
                next = next.copy(tier = null)
            } else {
                if (!next.supportsTaskTier) return Outcome.Failure("INVALID_ARGUMENT", "task_tier 只适用于 role=implementation")
                val tier = SubAgentTaskTier.fromWireValue(raw)
                    ?: return Outcome.Failure("INVALID_ARGUMENT", "task_tier 取值无效：$raw")
                next = next.copy(tier = tier)
            }
        }
        if (args.has("reasoning")) {
            val raw = args.optString("reasoning").trim()
            if (raw.isEmpty()) {
                next = next.copy(reasoning = null)
            } else {
                val effort = ReasoningEffort.fromWireValue(raw)
                    ?: return Outcome.Failure("INVALID_ARGUMENT", "reasoning 取值无效：$raw")
                next = next.copy(reasoning = effort)
            }
        }
        if (args.has("image_resolution")) {
            val raw = args.optString("image_resolution").trim()
            if (raw.isEmpty()) {
                next = next.copy(imageResolution = null)
            } else {
                if (next.role != "image_generation") {
                    return Outcome.Failure("INVALID_ARGUMENT", "image_resolution 只适用于 role=image_generation")
                }
                if (raw !in ImageResolutionTier.values) return Outcome.Failure("INVALID_ARGUMENT", "image_resolution 取值无效：$raw")
                next = next.copy(imageResolution = raw)
            }
        }
        if (args.has("provider") || args.has("model")) {
            val providerInput = args.optString("provider").trim().ifBlank { next.providerId }
            if (providerInput.isEmpty()) return Outcome.Failure("INVALID_ARGUMENT", "绑定模型需要提供 provider")
            val provider = findProvider(providers, providerInput)
                ?: return Outcome.Failure("PROVIDER_NOT_FOUND", "找不到供应商：$providerInput")
            if (!provider.isEnabled) return Outcome.Failure("PROVIDER_NOT_FOUND", "供应商已禁用：${provider.name}")
            val modelInput = args.optString("model").trim().ifBlank { next.modelId }
            if (modelInput.isEmpty()) return Outcome.Failure("INVALID_ARGUMENT", "绑定模型需要提供 model")
            val model = findModel(provider, modelInput)
                ?: return Outcome.Failure("MODEL_NOT_FOUND", "供应商 ${provider.name} 下找不到模型：$modelInput")
            if (model.modelId.isBlank() || model.supportsSpeechSynthesis ||
                !next.acceptsModel(model.supportsImageGeneration, model.supportsVideoGeneration)
            ) {
                return Outcome.Failure("MODEL_NOT_SUPPORTED", "模型 ${model.modelId} 不能用于 role=${next.role}")
            }
            next = next.copy(providerId = provider.id, modelId = model.id)
            return Outcome.Ok(next.normalizedTaskTier(), SubAgentParallelModel(provider.id, model.modelId))
        }
        return Outcome.Ok(next.normalizedTaskTier(), resolveBinding(next, providers))
    }

    private fun resolveBinding(profile: SubAgentProfile, providers: List<ProviderSetting>): SubAgentParallelModel? {
        if (profile.providerId.isBlank() || profile.modelId.isBlank()) return null
        val provider = providers.firstOrNull { it.id == profile.providerId } ?: return null
        val model = provider.models.firstOrNull { it.id == profile.modelId } ?: return null
        if (model.modelId.isBlank()) return null
        return SubAgentParallelModel(provider.id, model.modelId)
    }

    private fun agentResult(action: String, profile: SubAgentProfile, providers: List<ProviderSetting>): String =
        JSONObject()
            .put("ok", true)
            .put("action", action)
            .put("sub_agent", profileDetail(profile, providers))
            .put("effect", "next_reply")
            .toString()

    private fun profileDetail(profile: SubAgentProfile, providers: List<ProviderSetting>): JSONObject {
        val provider = providers.firstOrNull { it.id == profile.providerId }
        val model = provider?.models?.firstOrNull { it.id == profile.modelId }
        return JSONObject()
            .put("id", profile.id)
            .put("name", profile.name)
            .put("role", profile.role)
            .put("enabled", profile.enabled)
            .put("provider", provider?.name ?: profile.providerId)
            .put("model", model?.modelId ?: profile.modelId)
            .put("task_tier", profile.tier?.wireValue.orEmpty())
            .put("reasoning", profile.reasoning?.wireValue.orEmpty())
            .put("image_resolution", profile.imageResolution.orEmpty())
    }

    private fun findProvider(providers: List<ProviderSetting>, input: String): ProviderSetting? =
        providers.firstOrNull { it.id.equals(input, ignoreCase = true) }
            ?: providers.firstOrNull { it.name.equals(input, ignoreCase = true) }
            ?: providers.firstOrNull { it.name.contains(input, ignoreCase = true) }

    private fun findModel(provider: ProviderSetting, input: String): Model? =
        matchModel(provider.models.filter { it.isEnabled }, input) ?: matchModel(provider.models, input)

    private fun matchModel(models: List<Model>, input: String): Model? =
        models.firstOrNull { it.id.equals(input, ignoreCase = true) }
            ?: models.firstOrNull { it.modelId.equals(input, ignoreCase = true) }
            ?: models.firstOrNull { it.displayName.equals(input, ignoreCase = true) }
            ?: models.firstOrNull { it.modelId.contains(input, ignoreCase = true) }
            ?: models.firstOrNull { it.displayName.contains(input, ignoreCase = true) }

    private sealed interface Outcome {
        data class Ok(val profile: SubAgentProfile, val binding: SubAgentParallelModel?) : Outcome
        data class Failure(val code: String, val message: String) : Outcome
    }

    private fun io(block: suspend () -> String): String = runBlocking(Dispatchers.IO) { block() }

    private fun error(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
            .toString()

    private companion object {
        val ROLES = setOf("implementation", "review", "image_generation", "video_generation")
        const val MAX_NAME = 80
        const val MAX_AGENTS = 24
    }
}
