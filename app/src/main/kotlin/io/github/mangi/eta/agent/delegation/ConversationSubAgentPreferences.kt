package io.github.mangi.eta.agent.delegation

import android.content.SharedPreferences
import io.github.mangi.eta.agent.model.ImageResolutionTier
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.model.ReasoningEffort
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

/**
 * 子代理配置的所有者。
 *
 * - [Conversation] / [Draft]：会话作用域，`profiles` 是按 id 的稀疏覆盖（只存被改过的执行字段），
 *   另带本会话可见性（[ConversationSubAgentConfig.hiddenProfileIds]）。
 * - [Global]：全局目录本体，是所有会话的默认来源。
 */
internal sealed class SubAgentConfigKey {
    abstract val value: String
    data class Conversation(override val value: String) : SubAgentConfigKey() { init { require(value.isNotBlank()) } }
    data class Draft(override val value: String) : SubAgentConfigKey() { init { require(value.isNotBlank()) } }
    object Global : SubAgentConfigKey() { override val value: String = "global" }
}

/** The legacy hash and new pool key both use provider ID + API model (not model selection ID). */
internal data class SubAgentParallelModel(val providerId: String, val apiModel: String) {
    init { require(providerId.isNotBlank() && apiModel.isNotBlank()) }
    fun legacyKey(): String = "agent_model_parallel_" + MessageDigest.getInstance("SHA-256")
        .digest((providerId + "\u0000" + apiModel).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

internal data class ConversationSubAgentConfig(
    val profiles: List<SubAgentProfile>,
    val enabled: Boolean = true,
    val parallelLimits: Map<SubAgentParallelModel, Int> = emptyMap(),
    val legacyParallelLimits: Map<String, Int> = emptyMap(),
    /** 会话级排除列表：目录里 enabled 的代理默认可见，列在这里的 id 在本会话不下发。 */
    val hiddenProfileIds: Set<String> = emptySet(),
) {
    fun detached(): ConversationSubAgentConfig = copy(
        profiles = profiles.map { it.copy(reasoningByModel = it.reasoningByModel.toMap(), gptSpeedByModel = it.gptSpeedByModel.toMap()) }.toList(),
        parallelLimits = parallelLimits.toMap(), legacyParallelLimits = legacyParallelLimits.toMap(),
        hiddenProfileIds = hiddenProfileIds.toSet())
    fun parallelLimit(model: SubAgentParallelModel): Int =
        parallelLimits[model] ?: legacyParallelLimits[model.legacyKey()] ?: 1

    /**
     * 以 [catalog] 为目录、本配置为会话覆盖，组装运行时/展示用的生效配置。
     *
     * 只合并执行字段（模型、推理强度、任务分工、分辨率、各模型记忆）；名称、职责、启用状态
     * 永远来自目录，避免会话覆盖悄悄改了代理身份。目录里 disabled 或被本会话隐藏的代理不出现。
     */
    fun effectiveWith(catalog: ConversationSubAgentConfig): ConversationSubAgentConfig {
        val overrides = profiles.associateBy { it.id }
        val merged = catalog.profiles.filter { it.enabled && it.id !in hiddenProfileIds }.map { base ->
            overrides[base.id]?.let { override ->
                base.copy(
                    providerId = override.providerId, modelId = override.modelId, reasoning = override.reasoning,
                    tier = override.tier, imageResolution = override.imageResolution,
                    reasoningByModel = override.reasoningByModel, gptSpeedByModel = override.gptSpeedByModel,
                ).normalizedTaskTier()
            } ?: base
        }
        return ConversationSubAgentConfig(
            profiles = merged,
            enabled = enabled,
            // 目录里的并行上限是默认值，会话可为同一模型覆盖。
            parallelLimits = catalog.parallelLimits + parallelLimits,
            legacyParallelLimits = catalog.legacyParallelLimits + legacyParallelLimits,
            hiddenProfileIds = hiddenProfileIds,
        ).detached()
    }

    fun validate() {
        require(profiles.map { it.id }.distinct().size == profiles.size) { "Duplicate profile IDs" }
        require(hiddenProfileIds.all { it.isNotBlank() }) { "Invalid hidden profile IDs" }
        profiles.forEach { profile ->
            require(profile.role == "implementation" || profile.tier == null)
            require(profile.imageResolution == null || profile.imageResolution in ImageResolutionTier.values) {
                "Invalid profile image resolution"
            }
            require(profile.reasoningByModel.keys.all { key ->
                val parts = key.split('\u0000')
                parts.size == 2 && parts.all { it.isNotBlank() }
            }) { "Invalid reasoning-memory model key" }
            require(profile.gptSpeedByModel.keys.all { key ->
                val parts = key.split('\u0000')
                parts.size == 2 && parts.all { it.isNotBlank() }
            }) { "Invalid GPT-speed-memory model key" }
        }
        require(parallelLimits.values.all { it >= 0 })
        require(legacyParallelLimits.all { (key, limit) -> key.matches(Regex("agent_model_parallel_[0-9a-f]{64}")) && limit >= 0 })
    }

    fun poolKey(owner: SubAgentConfigKey, model: SubAgentParallelModel): String =
        "subagent:v1:" + when (owner) {
            is SubAgentConfigKey.Conversation -> "c:"
            is SubAgentConfigKey.Draft -> "d:"
            is SubAgentConfigKey.Global -> "g:"
        } +
            Base64.getUrlEncoder().withoutPadding().encodeToString(owner.value.toByteArray(Charsets.UTF_8)) + ":" +
            Base64.getUrlEncoder().withoutPadding().encodeToString(model.providerId.toByteArray(Charsets.UTF_8)) + ":" +
            Base64.getUrlEncoder().withoutPadding().encodeToString(model.apiModel.toByteArray(Charsets.UTF_8))
}

/** Instances using the same preferences share a lock, durability fence, and per-owner versions. */
internal class ConversationSubAgentPreferences(
    private val preferences: SharedPreferences = requireNotNull(Prefs.localAgentPreferences()) { "Initialize Prefs first" },
    private val canEdit: (SubAgentConfigKey) -> Boolean = { true },
) {
    companion object {
        internal const val SEED_KEY = "agent_conversation_child_seed_v1"
        internal const val OWNER_PREFIX = "agent_conversation_child_owner_v1_"
        internal const val BIND_PREFIX = "agent_conversation_child_binding_v1_"
        internal const val RESET_MARKER_KEY = "agent_subagent_configuration_reset_v3"
        internal const val UI_DRAFT_KEY = "agent_conversation_child_ui_draft_v1"
        private const val LEGACY_RESET_MARKER_V2 = "agent_subagent_configuration_reset_v2"
        private const val LEGACY_CATALOG_KEY = "agent_conversation_child_preset_catalog_v1"
        private const val VERSION = 1
        private val lock = Any()
        private class SharedState {
            val changes = MutableStateFlow(0L)
            val owners = mutableMapOf<SubAgentConfigKey, MutableStateFlow<Long>>()
            // Typed originals survive failed commits/rollbacks (legacy switches may be Boolean/Int).
            var pending: Map<String, Any?>? = null
        }
        private val states = java.util.WeakHashMap<SharedPreferences, SharedState>()
        private fun stateFor(preferences: SharedPreferences): SharedState = synchronized(lock) {
            states.getOrPut(preferences) { SharedState() }
        }
    }
    sealed class WriteResult {
        data class Saved(val revision: Long, val config: ConversationSubAgentConfig) : WriteResult()
        object Rejected : WriteResult()
    }
    private val state = stateFor(preferences)
    /** Global notification only; use revision(owner) for owner-specific concurrency checks. */
    val revision: StateFlow<Long> get() = state.changes
    fun revision(owner: SubAgentConfigKey): StateFlow<Long> = synchronized(lock) {
        state.owners.getOrPut(owner) { MutableStateFlow(0L) }
    }
    data class OwnerState(val revision: Long, val exists: Boolean)
    /** Read-only fence for suspendable edits; an absent Conversation may still be explicitly saved. */
    fun ownerState(owner: SubAgentConfigKey): OwnerState = synchronized(lock) {
        ensureClean()
        OwnerState(revision(owner).value, stored(key(owner)) != null)
    }
    fun flow(owner: SubAgentConfigKey) = state.changes.map { snapshot(owner) }.distinctUntilChanged()
    private fun key(owner: SubAgentConfigKey): String = OWNER_PREFIX +
        when (owner) {
            is SubAgentConfigKey.Conversation -> "c_"
            is SubAgentConfigKey.Draft -> "d_"
            is SubAgentConfigKey.Global -> "g_"
        } +
        Base64.getUrlEncoder().withoutPadding().encodeToString(owner.value.toByteArray(Charsets.UTF_8))
    private fun binding(conversation: SubAgentConfigKey.Conversation) = BIND_PREFIX + key(conversation).removePrefix(OWNER_PREFIX)
    private fun ensureClean() { check(state.pending == null) { "Sub-agent storage durability unknown; call recoverDurability() before accessing configs" } }

    /** Explicit retry of the ORIGINAL values; never treat an in-memory contains() as proof of durability. */
    fun recoverDurability(): Boolean = synchronized(lock) {
        val original = state.pending ?: return@synchronized true
        val restored = try {
            val edit = preferences.edit()
            original.forEach { (name, value) -> putRaw(edit, name, value) }
            edit.commit() && original.all { (name, value) -> preferences.all[name] == value }
        } catch (_: Exception) { false }
        if (restored) state.pending = null
        restored
    }
    private fun storedUnchecked(name: String): String? {
        if (!preferences.contains(name)) return null
        return preferences.getString(name, null) ?: error("Invalid config value type: $name")
    }
    private fun stored(name: String): String? { ensureClean(); return storedUnchecked(name) }
    private fun putRaw(edit: SharedPreferences.Editor, name: String, value: Any?) {
        when (value) {
            null -> edit.remove(name)
            is String -> edit.putString(name, value)
            is Boolean -> edit.putBoolean(name, value)
            is Int -> edit.putInt(name, value)
            is Long -> edit.putLong(name, value)
            is Float -> edit.putFloat(name, value)
            is Set<*> -> {
                require(value.all { it is String }) { "Invalid preference set: $name" }
                edit.putStringSet(name, value.map { it as String }.toSet())
            }
            else -> error("Unsupported preference type: $name")
        }
    }
    private fun transaction(changes: Map<String, String?>, vararg owners: SubAgentConfigKey) {
        ensureClean()
        val values = preferences.all
        val old = changes.keys.associateWith { name ->
            values[name].let { if (it is Set<*>) it.toSet() else it }
        }
        try {
            val edit = preferences.edit()
            changes.forEach { (name, value) -> if (value == null) edit.remove(name) else edit.putString(name, value) }
            check(edit.commit()) { "Sub-agent config commit failed" }
        } catch (failure: Exception) {
            state.pending = old
            // commit(false) may already have changed memory. A rollback is best effort;
            // only explicit recoverDurability() with a successful commit lifts the fence.
            try {
                val rollback = preferences.edit()
                old.forEach { (name, value) -> putRaw(rollback, name, value) }
                rollback.commit()
            } catch (_: Exception) { /* pending originals still held */ }
            throw failure
        }
        owners.distinct().forEach { owner ->
            val flow = state.owners.getOrPut(owner) { MutableStateFlow(0L) }
            flow.value = flow.value + 1
        }
        state.changes.value = state.changes.value + 1
    }
    /** Explicit lifecycle admission only; never called by a repository read. */
    fun isConfigurationResetComplete(): Boolean = synchronized(lock) {
        stored(RESET_MARKER_KEY)?.let { require(it == "1") { "Invalid sub-agent reset marker" }; true } ?: false
    }

    /**
     * 一次性迁移到「全局目录 + 会话稀疏覆盖」。
     *
     * v3 会把旧的 p_ 预设组、各会话 appliedPreset 指向的组摊平进 Global 目录（按
     * provider+model+role+name 去重，重名加组名前缀），会话只保留自动委派与并行上限，
     * 然后删除所有 p_/目录键。重复执行是幂等的。
     */
    fun resetLegacyConfigurationOnce(): Boolean = synchronized(lock) {
        ensureClean()
        if (isConfigurationResetComplete()) return@synchronized true
        val names = preferences.all.keys.filter { name ->
            name == SEED_KEY || name == SubAgentPreferences.PROFILES_KEY || name == LEGACY_CATALOG_KEY ||
                name == UI_DRAFT_KEY || name == SubAgentModelDefaults.KEY || name == LEGACY_RESET_MARKER_V2 ||
                name.startsWith(OWNER_PREFIX + "c_") || name.startsWith(OWNER_PREFIX + "d_") ||
                name.startsWith(OWNER_PREFIX + "p_") || name.startsWith(OWNER_PREFIX + "g_") ||
                name.startsWith(BIND_PREFIX) ||
                name.matches(Regex("agent_child_[0-3]_(provider|model|reasoning|task_tier|image_resolution|enabled)")) ||
                name.matches(Regex("agent_model_parallel_[0-9a-f]{64}")) || name.startsWith("agent_collaboration_")
        }
        // 先读取旧数据，再统一清空并写回新结构。
        val legacyPresets = legacyPresetConfigs()
        val catalogProfiles = flattenPresets(legacyPresets)
        val sessionPayloads = preferences.all.keys
            .filter { it.startsWith(OWNER_PREFIX + "c_") || it.startsWith(OWNER_PREFIX + "d_") }
            .mapNotNull { name ->
                val config = runCatching { decode(storedUnchecked(name)!!) }.getOrNull() ?: return@mapNotNull null
                // 会话只保留自动委派与并行上限；代理改为目录 + 覆盖，不再有整份拷贝。
                val next = ConversationSubAgentConfig(
                    profiles = emptyList(),
                    enabled = config.enabled,
                    parallelLimits = config.parallelLimits,
                    legacyParallelLimits = config.legacyParallelLimits,
                )
                name to encode(next)
            }
            .toMap()
        val changes = names.associateWith { null as String? }.toMutableMap()
        changes[RESET_MARKER_KEY] = "1"
        // Empty local tombstones prevent Prefs fallback from resurrecting an old remote pointer/list.
        changes[UI_DRAFT_KEY] = ""
        changes[SubAgentPreferences.PROFILES_KEY] = JSONObject().put("version", 1).put("agents", JSONArray()).toString()
        changes[SEED_KEY] = encode(ConversationSubAgentConfig(emptyList()))
        changes[SubAgentModelDefaults.KEY] = SubAgentModelDefaults.encode(emptyMap())
        changes[key(SubAgentConfigKey.Global)] = encode(ConversationSubAgentConfig(catalogProfiles, enabled = true))
        sessionPayloads.forEach { (name, payload) -> changes[name] = payload }
        // transaction's typed originals and durability fence also cover legacy non-string values.
        transaction(changes, *state.owners.keys.toTypedArray())
        true
    }

    /** 兼容 v2 的预设目录（id, name）读取；目录不存在时返回空。 */
    private fun legacyCatalogEntries(): List<Pair<String, String>> = try {
        val raw = storedUnchecked(LEGACY_CATALOG_KEY).orEmpty()
        if (raw.isBlank()) emptyList() else {
            val array = JSONObject(raw).optJSONArray("presets") ?: JSONArray()
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val id = item.opt("id") as? String ?: return@mapNotNull null
                val name = item.opt("name") as? String ?: return@mapNotNull null
                if (id.isBlank() || name.isBlank()) null else id to name
            }
        }
    } catch (_: Exception) { emptyList() }

    private fun legacyPresetConfigs(): List<Pair<String, ConversationSubAgentConfig>> =
        legacyCatalogEntries().mapNotNull { (id, name) ->
            val raw = storedUnchecked(OWNER_PREFIX + "p_" + encodeId(id)) ?: return@mapNotNull null
            val config = runCatching { decode(raw) }.getOrNull() ?: return@mapNotNull null
            name to config
        }

    /** 摊平预设组：同 provider+model+role+name 去重，重名加组名前缀，id 冲突时另生成。 */
    private fun flattenPresets(presets: List<Pair<String, ConversationSubAgentConfig>>): List<SubAgentProfile> {
        val usedIds = mutableSetOf<String>()
        val seen = mutableSetOf<String>()
        val result = mutableListOf<SubAgentProfile>()
        presets.forEach { (presetName, config) ->
            config.profiles.forEach { profile ->
                val id = if (usedIds.add(profile.id)) profile.id
                    else UUID.randomUUID().toString().also { usedIds.add(it) }
                var candidate = profile.copy(id = id)
                fun identity(p: SubAgentProfile) = listOf(p.providerId, p.modelId, p.role, p.name).joinToString("\u0000")
                if (!seen.add(identity(candidate))) {
                    candidate = candidate.copy(name = "$presetName/${profile.name}".take(80))
                    seen.add(identity(candidate))
                }
                result.add(candidate)
            }
        }
        return result
    }

    private fun encodeId(id: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(id.toByteArray(Charsets.UTF_8))

    private fun initial(owner: SubAgentConfigKey): ConversationSubAgentConfig = ConversationSubAgentConfig(emptyList())

    private fun read(owner: SubAgentConfigKey): ConversationSubAgentConfig =
        stored(key(owner))?.let(::decode) ?: initial(owner)

    /**
     * 运行时/展示用的生效配置：Global 直接返回目录本体；其余读取目录 + 本 owner 的稀疏覆盖并合并。
     * Missing owner 按空覆盖处理（新会话默认自动委派开启）。
     */
    fun effective(owner: SubAgentConfigKey): ConversationSubAgentConfig = synchronized(lock) {
        if (owner is SubAgentConfigKey.Global) return@synchronized read(owner).detached()
        read(owner).detached().effectiveWith(read(SubAgentConfigKey.Global).detached())
    }

    fun snapshot(owner: SubAgentConfigKey): ConversationSubAgentConfig = synchronized(lock) { read(owner).detached() }
    /** Same owner/legacy selection as runtime, without initializing or persisting anything. */
    fun previewSnapshot(owner: SubAgentConfigKey): ConversationSubAgentConfig = synchronized(lock) {
        stored(key(owner))?.let(::decode) ?: initial(owner).detached()
    }.detached()
    /** No seed fallback: pointer recovery must distinguish absence from unreadable storage. */
    fun existingDraftOrNull(owner: SubAgentConfigKey.Draft): ConversationSubAgentConfig? = synchronized(lock) {
        stored(key(owner))?.let { decode(it).detached() }
    }

    fun createConversation(owner: SubAgentConfigKey.Conversation, source: SubAgentConfigKey? = null): ConversationSubAgentConfig = synchronized(lock) {
        stored(key(owner))?.let { return@synchronized decode(it).detached() }
        val config = (source?.let { read(it) } ?: initial(owner)).detached()
        transaction(mapOf(key(owner) to encode(config)), owner)
        config.detached()
    }
    fun createDraft(source: SubAgentConfigKey? = null): SubAgentConfigKey.Draft = synchronized(lock) {
        val config = (source?.let { read(it) } ?: initial(SubAgentConfigKey.Draft("draft"))).detached()
        val owner = SubAgentConfigKey.Draft(UUID.randomUUID().toString())
        transaction(mapOf(key(owner) to encode(config)), owner)
        owner
    }
    private fun bindings(): Map<String, String> = preferences.all.keys.filter { it.startsWith(BIND_PREFIX) }
        .associateWith { stored(it) ?: error("Missing binding") }
    private fun assertUnshared(draft: SubAgentConfigKey.Draft, conversation: SubAgentConfigKey.Conversation) {
        require(bindings().none { (name, value) -> value == draft.value && name != binding(conversation) }) {
            "Draft is already bound to a different conversation"
        }
    }
    /** Persist owner and association atomically; only caller may confirm after Room commit. */
    fun bindDraft(draft: SubAgentConfigKey.Draft, conversation: SubAgentConfigKey.Conversation): ConversationSubAgentConfig = synchronized(lock) {
        ensureClean()
        assertUnshared(draft, conversation)
        val existingBinding = stored(binding(conversation))
        if (existingBinding != null) require(existingBinding == draft.value) { "Conversation bound to another draft" }
        stored(key(conversation))?.let {
            require(existingBinding == draft.value) { "Existing conversation is not bound to this draft" }
            require(stored(key(draft)) != null) { "Bound draft missing" }
            return@synchronized decode(it).detached()
        }
        require(existingBinding == null) { "Bound conversation config missing" }
        val data = stored(key(draft)) ?: error("Draft is absent: ${draft.value}")
        val config = decode(data)
        transaction(mapOf(key(conversation) to encode(config), binding(conversation) to draft.value), conversation)
        config.detached()
    }
    fun confirmBoundDraft(draft: SubAgentConfigKey.Draft, conversation: SubAgentConfigKey.Conversation): Boolean = synchronized(lock) {
        ensureClean()
        if (stored(binding(conversation)) != draft.value) return@synchronized false
        assertUnshared(draft, conversation)
        decode(stored(key(conversation)) ?: error("Bound conversation config missing"))
        decode(stored(key(draft)) ?: error("Draft config missing"))
        transaction(mapOf(key(draft) to null, binding(conversation) to null), draft, conversation)
        true
    }
    fun update(owner: SubAgentConfigKey, change: (ConversationSubAgentConfig) -> ConversationSubAgentConfig): WriteResult = synchronized(lock) {
        ensureClean()
        if (!canEdit(owner)) return@synchronized WriteResult.Rejected
        val next = change(read(owner).detached()).detached()
        next.validate()
        transaction(mapOf(key(owner) to encode(next)), owner)
        WriteResult.Saved(revision(owner).value, next.detached())
    }
    /** Read-only model confirmation memory. Absence is empty; corrupt data throws. */
    fun modelDefaults(profile: SubAgentProfile): SubAgentModelDefaults.Entry? = synchronized(lock) {
        defaults()[SubAgentProfile.modelReasoningKey(profile.providerId, profile.modelId)]
    }
    private fun defaults(): Map<String, SubAgentModelDefaults.Entry> =
        stored(SubAgentModelDefaults.KEY)?.let(SubAgentModelDefaults::decode).orEmpty()

    /** Owner payload and last confirmation are one transaction, including its rollback/fence.
     * A resolved API binding is supplied by the editor AFTER its lock-free provider lookup.
     * Legacy synchronous shortcuts may use an already confirmed API binding, but never modelId as API name.
     */
    fun updateConfirmedProfile(
        owner: SubAgentConfigKey,
        profileId: String,
        binding: SubAgentParallelModel? = null,
        canCommit: () -> Boolean = { true },
        expectedOwnerState: OwnerState? = null,
        change: (ConversationSubAgentConfig) -> ConversationSubAgentConfig,
    ): WriteResult = synchronized(lock) {
        ensureClean()
        if (!canCommit() || !canEdit(owner) ||
            (owner is SubAgentConfigKey.Draft && stored(key(owner)) == null) ||
            (expectedOwnerState != null && ownerState(owner) != expectedOwnerState)) return@synchronized WriteResult.Rejected
        val next = change(read(owner).detached()).detached()
        next.validate()
        val profile = next.profiles.singleOrNull { it.id == profileId } ?: return@synchronized WriteResult.Rejected
        val changes = mutableMapOf<String, String?>(key(owner) to encode(next))
        if (profile.providerId.isNotBlank() && profile.modelId.isNotBlank()) {
            val entries = defaults()
            val identity = SubAgentProfile.modelReasoningKey(profile.providerId, profile.modelId)
            val previous = entries[identity]
            require(binding == null || binding.providerId == profile.providerId) { "Profile/provider binding mismatch" }
            val resolved = binding ?: previous?.apiModel?.let { SubAgentParallelModel(profile.providerId, it) }
            val remembered = SubAgentModelDefaults.confirmed(profile, previous, resolved, resolved?.let(next::parallelLimit))
            changes[SubAgentModelDefaults.KEY] = SubAgentModelDefaults.encode(entries + (identity to remembered))
        }
        if (!canCommit() || !canEdit(owner) ||
            (owner is SubAgentConfigKey.Draft && stored(key(owner)) == null) ||
            (expectedOwnerState != null && ownerState(owner) != expectedOwnerState)) return@synchronized WriteResult.Rejected
        transaction(changes, owner)
        WriteResult.Saved(revision(owner).value, next.detached())
    }
    fun legacyProfiles(): List<SubAgentProfile> = synchronized(lock) {
        val raw = stored(SubAgentPreferences.PROFILES_KEY) ?: return@synchronized emptyList()
        if (raw.isBlank()) return@synchronized emptyList()
        val json = JSONObject(raw)
        require(int(json, "version") == VERSION) { "Invalid legacy profile version" }
        val agents = array(json, "agents")
        val profiles = (0 until agents.length()).map { profile(agents.getJSONObject(it)) }
        ConversationSubAgentConfig(profiles).validate()
        profiles
    }
    /** Compatibility writes retain the same durability boundary as owner editor writes. */
    fun saveLegacyConfiguration(
        profiles: List<SubAgentProfile>? = null,
        confirmedProfile: SubAgentProfile? = null,
        binding: SubAgentParallelModel? = null,
        parallelLimit: Int? = null,
    ) = synchronized(lock) {
        ensureClean()
        val changes = mutableMapOf<String, String?>()
        profiles?.let {
            ConversationSubAgentConfig(it).validate()
            changes[SubAgentPreferences.PROFILES_KEY] = JSONObject().put("version", 1)
                .put("agents", JSONArray(it.map(SubAgentProfile::toJson))).toString()
        }
        require(parallelLimit == null || (binding != null && parallelLimit >= 0))
        if (parallelLimit != null) changes[binding!!.legacyKey()] = parallelLimit.toString()
        var entries = defaults()
        confirmedProfile?.takeIf { it.providerId.isNotBlank() && it.modelId.isNotBlank() }?.let { profile ->
            require(binding == null || binding.providerId == profile.providerId)
            val identity = SubAgentProfile.modelReasoningKey(profile.providerId, profile.modelId)
            val previous = entries[identity]
            val api = binding ?: previous?.apiModel?.let { SubAgentParallelModel(profile.providerId, it) }
            val limit = parallelLimit ?: api?.let { model ->
                val raw = preferences.all[model.legacyKey()]
                when (raw) {
                    null -> previous?.parallelLimit ?: 1
                    is Int -> raw
                    is String -> raw.toIntOrNull() ?: error("Invalid legacy parallel limit")
                    else -> error("Invalid legacy parallel limit type")
                }.also { require(it == null || it >= 0) }
            }
            entries = entries + (identity to SubAgentModelDefaults.confirmed(profile, previous, api, limit))
        }
        if (parallelLimit != null && binding != null) entries = entries.mapValues { (_, entry) ->
            if (entry.providerId == binding.providerId && entry.apiModel == binding.apiModel)
                entry.copy(parallelLimit = parallelLimit) else entry
        }
        if (confirmedProfile != null || parallelLimit != null) changes[SubAgentModelDefaults.KEY] = SubAgentModelDefaults.encode(entries)
        transaction(changes)
    }
    fun delete(owner: SubAgentConfigKey): Boolean = synchronized(lock) {
        ensureClean()
        if (owner is SubAgentConfigKey.Draft) require(bindings().values.none { it == owner.value }) { "Draft still bound" }
        if (stored(key(owner)) == null) return@synchronized false
        val names = mutableMapOf<String, String?>(key(owner) to null as String?)
        if (owner is SubAgentConfigKey.Conversation && stored(binding(owner)) != null) names[binding(owner)] = null
        transaction(names, owner)
        true
    }
    fun export(owner: SubAgentConfigKey): String = synchronized(lock) { encode(read(owner)) }
    /** Strict, read-only archive validation; no seed creation or writes. */
    fun validateArchive(raw: String) { decode(raw) }
    fun importOwner(owner: SubAgentConfigKey, archive: String, overwrite: Boolean = false): Boolean = synchronized(lock) {
        ensureClean()
        require(owner !is SubAgentConfigKey.Global) { "Global catalog is not imported as a conversation archive" }
        val config = decode(archive)
        if (!overwrite && stored(key(owner)) != null) {
            decode(stored(key(owner))!!)
            return@synchronized false
        }
        transaction(mapOf(key(owner) to encode(config.detached())), owner)
        true
    }
    private fun ownerFromSuffix(suffix: String): SubAgentConfigKey {
        require(suffix.take(2) in setOf("c_", "d_", "g_")) { "Invalid owner key" }
        val encoded = suffix.substring(2)
        val value = String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8)
        require(value.isNotBlank() && Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8)) == encoded)
        return when (suffix.take(2)) {
            "c_" -> SubAgentConfigKey.Conversation(value)
            "d_" -> SubAgentConfigKey.Draft(value)
            "g_" -> { require(value == SubAgentConfigKey.Global.value); SubAgentConfigKey.Global }
            else -> error("Invalid owner key")
        }
    }

    /** Raw string payloads from an archive, never the current store. Safe before destructive restore. */
    fun validatePreferenceArchives(values: Map<String, String>) {
        values[RESET_MARKER_KEY]?.let { require(it == "1") { "Invalid sub-agent reset marker" } }
        values[SubAgentModelDefaults.KEY]?.let(SubAgentModelDefaults::validate)
        values[SEED_KEY]?.let(::decode)
        values.filterKeys { it.startsWith(OWNER_PREFIX) }.forEach { (name, payload) ->
            val suffix = name.removePrefix(OWNER_PREFIX)
            // Legacy p_ preset payloads predate the global catalog; they are dropped on restore.
            if (suffix.startsWith("p_")) return@forEach
            ownerFromSuffix(suffix)
            decode(payload)
        }
        val boundDrafts = mutableSetOf<String>()
        values.filterKeys { it.startsWith(BIND_PREFIX) }.forEach { (name, draftId) ->
            val owner = ownerFromSuffix(name.removePrefix(BIND_PREFIX))
            require(owner is SubAgentConfigKey.Conversation && values.containsKey(key(owner))) { "Bound conversation missing" }
            require(draftId.isNotBlank() && boundDrafts.add(draftId) && values.containsKey(key(SubAgentConfigKey.Draft(draftId)))) {
                "Invalid or shared bound draft association"
            }
        }
    }

    fun validateRestoredPreferences() = synchronized(lock) {
        ensureClean()
        val values = preferences.all.keys.filter {
            it == SEED_KEY || it == SubAgentModelDefaults.KEY || it == RESET_MARKER_KEY ||
                (it.startsWith(OWNER_PREFIX) && !it.removePrefix(OWNER_PREFIX).startsWith("p_")) ||
                it.startsWith(BIND_PREFIX)
        }.associateWith { stored(it) ?: error("Missing sub-agent value: $it") }
        validatePreferenceArchives(values)
    }
    fun refreshAfterRestore() = synchronized(lock) {
        validateRestoredPreferences()
        state.changes.value = state.changes.value + 1
        // Restore is a global replacement; invalidate all previously observed owner versions.
        state.owners.values.forEach { it.value = it.value + 1 }
    }
    private fun encode(config: ConversationSubAgentConfig): String {
        config.validate()
        return JSONObject().put("version", VERSION).put("enabled", config.enabled)
            .put("hidden", JSONArray(config.hiddenProfileIds.toList()))
            .put("agents", JSONArray(config.profiles.map { it.toJson() }))
            .put("parallel_limits", JSONArray(config.parallelLimits.map { (model, limit) ->
                JSONObject().put("provider", model.providerId).put("api_model", model.apiModel).put("limit", limit)
            }))
            .put("legacy_parallel_limits", JSONArray(config.legacyParallelLimits.map { (hash, limit) ->
                JSONObject().put("hash", hash).put("limit", limit)
            })).toString()
    }
    private fun string(j: JSONObject, name: String): String {
        require(j.has(name) && j.opt(name) is String) { "Invalid string: $name" }
        return j.getString(name)
    }
    private fun bool(j: JSONObject, name: String): Boolean {
        require(j.has(name) && j.opt(name) is Boolean) { "Invalid boolean: $name" }
        return j.getBoolean(name)
    }
    private fun int(j: JSONObject, name: String): Int {
        require(j.has(name) && j.opt(name) is Int) { "Invalid integer: $name" }
        return j.getInt(name)
    }
    private fun array(j: JSONObject, name: String): JSONArray {
        require(j.has(name) && j.opt(name) is JSONArray) { "Invalid array: $name" }
        return j.getJSONArray(name)
    }
    private fun profile(j: JSONObject): SubAgentProfile {
        require(string(j, "id").isNotBlank() && string(j, "name").isNotBlank())
        require(string(j, "role") in setOf("implementation", "review", "image_generation", "video_generation"))
        bool(j, "enabled")
        string(j, "provider"); string(j, "model")
        val tier = string(j, "tier")
        require(tier.isEmpty() || (j.getString("role") == "implementation" && SubAgentTaskTier.fromWireValue(tier) != null))
        val effort = string(j, "reasoning")
        require(effort.isEmpty() || ReasoningEffort.fromWireValue(effort) != null)
        val resolution = string(j, "image_resolution")
        require(resolution.isEmpty() || resolution in ImageResolutionTier.values)
        val memory = array(j, "reasoning_memory")
        val pairs = mutableSetOf<Pair<String, String>>()
        for (i in 0 until memory.length()) {
            val item = memory.getJSONObject(i)
            val provider = string(item, "provider"); val model = string(item, "model")
            require(provider.isNotBlank() && model.isNotBlank() && '\u0000' !in provider && '\u0000' !in model)
            require(pairs.add(provider to model))
            require(ReasoningEffort.fromWireValue(string(item, "reasoning")) != null)
        }
        // Absent in older archives. Present malformed fields must not silently lose user settings.
        if (j.has("gpt_speed_memory")) {
            val speeds = array(j, "gpt_speed_memory")
            val speedPairs = mutableSetOf<Pair<String, String>>()
            for (i in 0 until speeds.length()) {
                val item = speeds.getJSONObject(i)
                val provider = string(item, "provider"); val model = string(item, "model")
                require(provider.isNotBlank() && model.isNotBlank() && '\u0000' !in provider && '\u0000' !in model)
                require(speedPairs.add(provider to model))
                val speed = string(item, "speed")
                require(io.github.mangi.eta.data.model.GptSpeedMode.entries.any { it.name == speed })
            }
        }
        return SubAgentProfile.fromJson(j)
    }
    private fun decode(raw: String): ConversationSubAgentConfig {
        val json = JSONObject(raw)
        require(int(json, "version") == VERSION) { "Unsupported sub-agent config version" }
        val agents = array(json, "agents")
        val limits = array(json, "parallel_limits")
        val models = (0 until limits.length()).map { index ->
            val item = limits.getJSONObject(index)
            SubAgentParallelModel(string(item, "provider"), string(item, "api_model")) to int(item, "limit")
        }
        require(models.map { it.first }.distinct().size == models.size)
        // Earlier archives did not include this field; wrong-typed PRESENT values are never ignored.
        val legacy = if (json.has("legacy_parallel_limits")) array(json, "legacy_parallel_limits") else JSONArray()
        val hashes = (0 until legacy.length()).map { index ->
            val item = legacy.getJSONObject(index)
            string(item, "hash") to int(item, "limit")
        }
        require(hashes.map { it.first }.distinct().size == hashes.size)
        // Older archives predate the global catalog and have no hidden list.
        val hidden = if (json.has("hidden")) {
            val array = array(json, "hidden")
            (0 until array.length()).map { index ->
                require(array.opt(index) is String) { "Invalid hidden entry" }
                array.getString(index)
            }.toSet()
        } else emptySet()
        val config = ConversationSubAgentConfig(
            profiles = (0 until agents.length()).map { index -> profile(agents.getJSONObject(index)) },
            enabled = bool(json, "enabled"), parallelLimits = models.toMap(),
            // Retired diagnostics_enabled is deliberately ignored, including absent/wrong-typed
            // legacy values. Only the global diagnostic logger controls child diagnostics.
            legacyParallelLimits = hashes.toMap(),
            hiddenProfileIds = hidden)
        config.validate()
        return config.detached()
    }
}
