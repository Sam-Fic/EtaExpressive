package io.github.mangi.eta.data.db

import android.content.Context
import androidx.annotation.VisibleForTesting
import io.github.mangi.eta.core.AndroidAgentLogger
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** schema 版本唯一声明处：@Database 与迁移测试断言都引用它，升版本只改这一行。 */
internal const val ETA_SCHEMA_VERSION = 46

@Database(
    entities = [
        ConversationEntity::class,
        ConversationContextCheckpointEntity::class,
        ConversationMessageEntity::class,
        ConversationStateEntity::class,
        ConversationFolderEntity::class,
        ProviderEntity::class,
        ProviderModelEntity::class,
        RuntimeResultEntity::class,
        RuntimeArchiveRunEntity::class,
        RuntimeArchiveEventEntity::class,
        RuntimeInFlightRunEntity::class,
        RuntimeInFlightEventEntity::class,
        SkillRegistryEntity::class,
        McpServerEntity::class,
        McpServerToolChunkEntity::class,
        MediaIndexEntity::class,
        MediaSourceEntity::class,
        DispatchClaimEntity::class,
    ],
    version = ETA_SCHEMA_VERSION,
    exportSchema = true,
)
internal abstract class EtaDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun providerDao(): ProviderDao
    abstract fun runtimeRunDao(): RuntimeRunDao
    abstract fun skillDao(): SkillDao
    abstract fun mcpServerDao(): McpServerDao
    abstract fun mediaIndexDao(): MediaIndexDao
    abstract fun dispatchClaimDao(): DispatchClaimDao

    companion object {
        @Volatile
        private var instance: EtaDatabase? = null

        fun get(context: Context): EtaDatabase =
            instance ?: synchronized(this) {
                instance ?: build(context.applicationContext).also { instance = it }
            }

        /**
         * 打开数据库时对 room_master_table 的 identity hash 做一次容错。
         *
         * Room 启动时会拿库里的 identity hash 与编译期生成的 hash 比对，不一致就直接抛
         * IllegalStateException，整库打不开——表现为「对话和供应商全都读不到」。典型触发
         * 场景：备份恢复用脚本整文件替换 eta.db、未来再次出现同版本号 schema 漂移。
         *
         * 这里不删库、不清数据：只在确实撞到 identity 校验失败时删掉 room_master_table
         * 并重新打开。Room 随后走「没有 master table」分支，对全部表跑一遍完整 schema
         * 校验，校验通过就写回正确 hash；结构真的不符会抛明确错误而不是静默改库。
         *
         * 注意：为把校验提前到构建阶段，这里会强制触发一次真实打开（磁盘 IO）。
         * get() 的全部调用方都在后台语境（AgentDispatchCoordinator 等），不得从主线程
         * 首次调用 get()。
         */
        private fun build(context: Context): EtaDatabase {
            val create = {
                Room.databaseBuilder(
                    context,
                    EtaDatabase::class.java,
                    "eta.db",
                )
                    .addMigrations(*ALL_MIGRATIONS)
                    // 不再无条件清库。原先的 fallbackToDestructiveMigration 会对**任何**缺失的迁移
                    // 路径静默重建全部表：漏写一个迁移的用户不会看到报错，只会发现历史会话凭空蒸发。
                    // 现在 6→40 区间缺迁移就抛异常，开发期当场暴露（本次 v39 漂移就是被它掩盖后
                    // 一路带到真机才炸的）。唯一保留的例外是 1–5：迁移链从 6 起，那几个版本从未写过
                    // 升级路径，上古库只能重建。参数依次为 dropAllTables 与允许的起始版本；
                    // 这些版本不得与上面 addMigrations 的任何端点重叠（6 已在链中，故不能带上）。
                    .fallbackToDestructiveMigrationFrom(true, 1, 2, 3, 4, 5)
                    .build()
            }
            val first = create()
            return try {
                // 触发一次真正的打开，把 identity 校验提前到构建阶段，好在有兜底的情况下失败。
                first.openHelper.writableDatabase
                first
            } catch (error: IllegalStateException) {
                if (error.message?.contains(IDENTITY_MISMATCH) != true) throw error
                runCatching { first.close() }
                AndroidAgentLogger.warn(
                    "eta.db identity hash mismatch (likely restored eta.db from another build); " +
                        "revalidating schema instead of failing: ${error.message}"
                )
                dropMasterIdentity(context)
                create().also { it.openHelper.writableDatabase }
            }
        }

        private const val IDENTITY_MISMATCH = "verify the data integrity"

        /** Room 实例必须先关闭（避免 WAL 竞态），再对库文件直删 master table。 */
        private fun dropMasterIdentity(context: Context) {
            val file = context.getDatabasePath("eta.db")
            if (!file.isFile) return
            android.database.sqlite.SQLiteDatabase.openDatabase(
                file.path,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
            ).use { database ->
                database.execSQL("DROP TABLE IF EXISTS room_master_table")
            }
        }

        @VisibleForTesting
        internal fun closeForTests() {
            synchronized(this) {
                instance?.close()
                instance = null
            }
        }

        internal val MIGRATION_28_29 = Migration(28, 29) { database ->
            database.execSQL("ALTER TABLE conversation_context_checkpoints ADD COLUMN cloud_usage_json TEXT NOT NULL DEFAULT ''")
        }

        internal val MIGRATION_6_7 = Migration(6, 7) { database ->
            database.execSQL(
                "ALTER TABLE runtime_results ADD COLUMN transcript_json TEXT NOT NULL DEFAULT '[]'"
            )
            database.execSQL(
                "ALTER TABLE runtime_archive_runs ADD COLUMN transcript_json TEXT NOT NULL DEFAULT '[]'"
            )
        }

        internal val MIGRATION_16_17 = Migration(16, 17) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS mcp_servers (" +
                    "id TEXT NOT NULL, " +
                    "name TEXT NOT NULL, " +
                    "url TEXT NOT NULL, " +
                    "enabled INTEGER NOT NULL, " +
                    "protocol_mode TEXT NOT NULL, " +
                    "authorization_type TEXT NOT NULL, " +
                    "tools_json TEXT NOT NULL, " +
                    "enabled_tool_names_json TEXT NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "sort_order INTEGER NOT NULL, " +
                    "last_refreshed_at INTEGER, " +
                    "last_protocol_version TEXT, " +
                    "PRIMARY KEY(id))"
            )
        }

        internal val MIGRATION_17_18 = Migration(17, 18) { database ->
            database.execSQL("ALTER TABLE mcp_servers ADD COLUMN tools_expire_at INTEGER")
        }

        internal val MIGRATION_18_19 = Migration(18, 19) { database ->
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN preferred_reasoning_effort TEXT"
            )
        }

        internal val MIGRATION_19_20 = Migration(19, 20) { database ->
            database.execSQL(
                "ALTER TABLE conversations ADD COLUMN folder_id TEXT NOT NULL DEFAULT ''"
            )
            database.execSQL(
                "ALTER TABLE conversations ADD COLUMN is_pinned INTEGER NOT NULL DEFAULT 0"
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS conversation_folders (" +
                    "id TEXT NOT NULL, " +
                    "name TEXT NOT NULL, " +
                    "sort_index INTEGER NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "PRIMARY KEY(id))"
            )
        }

        internal val MIGRATION_20_21 = Migration(20, 21) { database ->
            database.execSQL(
                "ALTER TABLE conversations ADD COLUMN provider_id TEXT NOT NULL DEFAULT ''"
            )
            database.execSQL(
                "ALTER TABLE conversations ADD COLUMN model_id TEXT NOT NULL DEFAULT ''"
            )
        }

        internal val MIGRATION_21_22 = Migration(21, 22) { database ->
            rebuildModelProvidersWithBalanceOption(database)
        }

        internal val MIGRATION_23_24 = Migration(23, 24) { database ->
            database.execSQL("ALTER TABLE provider_models ADD COLUMN vision_override INTEGER")
            // Older versions mixed user choices and remote metadata in attachment.
            // Preserve existing explicit values; resetting automatic clears only the new override.
            database.execSQL("UPDATE provider_models SET vision_override = attachment WHERE attachment IS NOT NULL")
        }

        internal val MIGRATION_24_25 = Migration(24, 25) { database ->
            if (!tableHasColumn(database, "model_providers", "auth_mode")) {
                database.execSQL(
                    "ALTER TABLE model_providers ADD COLUMN auth_mode TEXT NOT NULL DEFAULT 'api_key'",
                )
            }
        }

        // Version 29 existed in two development lines. Preserve either receipt type.
        internal val MIGRATION_31_32 = Migration(31, 32) { database ->
            database.execSQL("ALTER TABLE conversations ADD COLUMN has_completion_marker INTEGER NOT NULL DEFAULT 0")
        }

        /**
         * Bound legacy runtime event rows before any Room relation can read them.
         * SQLite measures TEXT as characters unless it is explicitly cast to BLOB;
         * the byte check therefore matches the checkpoint codec's UTF-8 limit.
         */
        internal val MIGRATION_32_33 = Migration(32, 33) { database ->
            database.execSQL(
                "ALTER TABLE runtime_inflight_runs ADD COLUMN " +
                    "recovery_incomplete INTEGER NOT NULL DEFAULT 0"
            )
            database.execSQL(
                "UPDATE runtime_inflight_runs SET recovery_incomplete = 1 " +
                    "WHERE run_id IN (" +
                    "SELECT run_id FROM runtime_inflight_events " +
                    "WHERE length(CAST(event_json AS BLOB)) > 65536)"
            )
            database.execSQL(
                "UPDATE runtime_inflight_events SET event_json = " +
                    "'{\"__eta_checkpoint_skipped\":true}' " +
                    "WHERE length(CAST(event_json AS BLOB)) > 65536"
            )
            database.execSQL(
                "UPDATE runtime_archive_events SET event_json = " +
                    "'{\"__eta_checkpoint_skipped\":true}' " +
                    "WHERE length(CAST(event_json AS BLOB)) > 65536"
            )
        }

        // 会话回收站：deleted_at 非空表示在回收站里，等待恢复或永久清理。
        internal val MIGRATION_33_34 = Migration(33, 34) { database ->
            database.execSQL("ALTER TABLE conversations ADD COLUMN deleted_at INTEGER")
        }

        // 工具卡片详情：完整参数、完整返回内容与图片小预览，三列都带默认值，不动既有数据。
        internal val MIGRATION_35_36 = Migration(35, 36) { database ->
            fun addColumnIfMissing(table: String, column: String, definition: String) {
                if (!tableHasColumn(database, table, column)) {
                    database.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
                }
            }
            // 工具卡片展开区：完整参数与返回内容，以及工具读到的图片小预览。
            addColumnIfMissing("conversation_messages", "arguments_detail", "TEXT")
            addColumnIfMissing("conversation_messages", "result_detail", "TEXT")
            addColumnIfMissing("conversation_messages", "media_json", "TEXT NOT NULL DEFAULT '[]'")
        }

        // 媒体语义搜索：仅新建 media_index / media_source 两表，不动既有数据。
        internal val MIGRATION_34_35 = Migration(34, 35) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS media_index (" +
                    "source_key TEXT NOT NULL, " +
                    "model_id TEXT NOT NULL, " +
                    "vector_dim INTEGER NOT NULL, " +
                    "kind TEXT NOT NULL, " +
                    "display_name TEXT NOT NULL, " +
                    "mime TEXT NOT NULL, " +
                    "size_bytes INTEGER NOT NULL, " +
                    "modified_at INTEGER NOT NULL, " +
                    "content_hash TEXT NOT NULL, " +
                    "duration_ms INTEGER, " +
                    "width INTEGER, " +
                    "height INTEGER, " +
                    "frame_time_ms INTEGER, " +
                    "thumb_path TEXT, " +
                    "vector BLOB NOT NULL, " +
                    "indexed_at INTEGER NOT NULL, " +
                    "PRIMARY KEY(source_key, model_id, vector_dim))"
            )
            database.execSQL("CREATE INDEX IF NOT EXISTS index_media_index_kind ON media_index(kind)")
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_media_index_modified_at ON media_index(modified_at)"
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS media_source (" +
                    "id TEXT NOT NULL, " +
                    "type TEXT NOT NULL, " +
                    "uri TEXT NOT NULL, " +
                    "label TEXT NOT NULL, " +
                    "enabled INTEGER NOT NULL, " +
                    "last_scan_at INTEGER, " +
                    "item_count INTEGER NOT NULL, " +
                    "PRIMARY KEY(id))"
            )
        }

        // Agent 日程与闹钟：仅新建 agent_schedules / agent_alarms 两表，不动既有数据。
        internal val MIGRATION_36_37 = Migration(36, 37) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS agent_schedules (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "title TEXT NOT NULL, " +
                    "notes TEXT NOT NULL, " +
                    "start_at INTEGER NOT NULL, " +
                    "end_at INTEGER, " +
                    "reminder_minutes INTEGER NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL)"
            )
            database.execSQL("CREATE INDEX IF NOT EXISTS index_agent_schedules_start_at ON agent_schedules(start_at)")
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS agent_alarms (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "hour INTEGER NOT NULL, " +
                    "minute INTEGER NOT NULL, " +
                    "label TEXT NOT NULL, " +
                    "repeat_days TEXT NOT NULL, " +
                    "enabled INTEGER NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL)"
            )
        }

        // Eta 私有日程/闹钟已下线：日程与闹钟一律走系统应用，这里删除仅存于 Eta 的两张表。
        internal val MIGRATION_37_38 = Migration(37, 38) { database ->
            database.execSQL("DROP TABLE IF EXISTS agent_schedules")
            database.execSQL("DROP TABLE IF EXISTS agent_alarms")
        }

        // 调度台所建的工作会话标记：dispatch_parent_id 非空表示由该调度台会话派生。
        // 两条 ALTER 带存在判断，理由与 MIGRATION_39_40 同型：开发期拿脏工作树装过包的设备，
        // 可能已经把列落在了 user_version 还是 38 的库里（本机正是在 39 上先踩过一次）。
        // 注意这里防的不是「迁移中途失败后重跑」——SQLiteOpenHelper 把 onUpgrade 整个包在事务里，
        // 实测失败后回滚干净（列不残留、行数不变、版本仍是 38），根本不会出现半个 schema。
        internal val MIGRATION_38_39 = Migration(38, 39) { database ->
            if (!tableHasColumn(database, "conversations", "dispatch_parent_id")) {
                database.execSQL("ALTER TABLE conversations ADD COLUMN dispatch_parent_id TEXT")
            }
            if (!tableHasColumn(database, "conversations", "dispatch_managed_at")) {
                database.execSQL("ALTER TABLE conversations ADD COLUMN dispatch_managed_at INTEGER")
            }
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS dispatch_claims (" +
                    "dispatch_id TEXT NOT NULL, " +
                    "conversation_id TEXT NOT NULL, " +
                    "brief TEXT NOT NULL, " +
                    "origin_text TEXT NOT NULL, " +
                    "run_id TEXT, " +
                    "state TEXT NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "PRIMARY KEY(dispatch_id))"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_dispatch_claims_conversation_id " +
                    "ON dispatch_claims(conversation_id)"
            )
        }

        // 补丁：v39 曾被一个「调度半成品」构建落过库——那版 conversations 只有 dispatch_parent_id、
        // dispatch_claims 还没建，Room 就把那个残缺结构写成了 v39 的 identity hash。最终版补齐了列
        // 与表却没推版本号，同版本号 hash 不符时 Room 既不迁移也不清库，冷启动直接抛
        // "Room cannot verify the data integrity"，进程在 EtaApp 创建阶段就死掉（点开即闪退）。
        // 差额以 39→40 补齐；已装完整 v39 的设备与从 38 升上来的设备都走空操作。
        // 只补不重建，会话/消息/API 配置全程原样保留。
        internal val MIGRATION_39_40 = Migration(39, 40) { database ->
            if (!tableHasColumn(database, "conversations", "dispatch_managed_at")) {
                database.execSQL("ALTER TABLE conversations ADD COLUMN dispatch_managed_at INTEGER")
            }
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS dispatch_claims (" +
                    "dispatch_id TEXT NOT NULL, " +
                    "conversation_id TEXT NOT NULL, " +
                    "brief TEXT NOT NULL, " +
                    "origin_text TEXT NOT NULL, " +
                    "run_id TEXT, " +
                    "state TEXT NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "PRIMARY KEY(dispatch_id))"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_dispatch_claims_conversation_id " +
                    "ON dispatch_claims(conversation_id)"
            )
        }

        /**
         * 消息行的前缀缓存归因诊断列：只加一列、带默认值，老数据全部为空串。
         * 与 MIGRATION_39_40 同型加存在判断——开发期脏工作树可能已在 40 上落过列。
         */
        internal val MIGRATION_40_41 = Migration(40, 41) { database ->
            if (!tableHasColumn(database, "conversation_messages", "usage_diagnostics_json")) {
                database.execSQL(
                    "ALTER TABLE conversation_messages ADD COLUMN " +
                        "usage_diagnostics_json TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        /**
         * MCP 服务器级常驻加载列：只加一列、带 0 默认值，旧数据保持既有渐进加载行为。
         * 与 MIGRATION_40_41 同型加存在判断——开发期脏工作树可能已在 42 上落过列。
         */
        internal val MIGRATION_41_42 = Migration(41, 42) { database ->
            if (!tableHasColumn(database, "mcp_servers", "always_load")) {
                database.execSQL(
                    "ALTER TABLE mcp_servers ADD COLUMN always_load INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        internal val MIGRATION_42_43 = Migration(42, 43) { database ->
            if (!tableHasColumn(database, "mcp_servers", "tools_truncation_reason")) {
                database.execSQL("ALTER TABLE mcp_servers ADD COLUMN tools_truncation_reason TEXT")
            }
        }

        internal val MIGRATION_43_44 = Migration(43, 44) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS mcp_server_tool_chunks (" +
                    "server_id TEXT NOT NULL, chunk_index INTEGER NOT NULL, content TEXT NOT NULL, " +
                    "PRIMARY KEY(server_id, chunk_index), " +
                    "FOREIGN KEY(server_id) REFERENCES mcp_servers(id) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)",
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_mcp_server_tool_chunks_server_id " +
                    "ON mcp_server_tool_chunks(server_id)",
            )
        }

        /**
         * 最终回复的轮耗时列：只加一列、可空，老数据与失败轮次保持 null（页脚不显示耗时）。
         * 与 MIGRATION_40_41 同型加存在判断——开发期脏工作树可能已在 44 上落过列。
         */
        internal val MIGRATION_44_45 = Migration(44, 45) { database ->
            if (!tableHasColumn(database, "conversation_messages", "duration_ms")) {
                database.execSQL("ALTER TABLE conversation_messages ADD COLUMN duration_ms INTEGER")
            }
        }

        /**
         * 会话级「纯对话模式」列：只加一列、非空带默认 0（Agent 模式），老数据行为保持不变。
         * 与上面同型加存在性判断——开发期脏工作树可能已在 45 上落过列。
         */
        internal val MIGRATION_45_46 = Migration(45, 46) { database ->
            if (!tableHasColumn(database, "conversations", "pure_chat")) {
                database.execSQL("ALTER TABLE conversations ADD COLUMN pure_chat INTEGER NOT NULL DEFAULT 0")
            }
        }

        internal val MIGRATION_30_31 = Migration(30, 31) { database ->
            database.execSQL(
                "ALTER TABLE model_providers ADD COLUMN session_gateway_json TEXT NOT NULL DEFAULT ''"
            )
        }

        internal val MIGRATION_29_30 = Migration(29, 30) { database ->
            fun addColumnIfMissing(table: String, column: String, definition: String) {
                if (!tableHasColumn(database, table, column)) {
                    database.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
                }
            }
            addColumnIfMissing("conversation_context_checkpoints", "cloud_usage_json", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing("runtime_results", "virtual_delivery_completed", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing("runtime_archive_runs", "virtual_delivery_completed", "INTEGER NOT NULL DEFAULT 0")
        }

        internal val MIGRATION_27_28 = Migration(27, 28) { database ->
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN generated_at_millis INTEGER")
        }

        internal val MIGRATION_26_27 = Migration(26, 27) { database ->
            database.execSQL("ALTER TABLE model_providers ADD COLUMN responses_strip_reasoning_status INTEGER NOT NULL DEFAULT 0")
        }

        internal val MIGRATION_25_26 = Migration(25, 26) { database ->
            if (!tableHasColumn(database, "conversations", "assistant_id")) {
                database.execSQL(
                    "ALTER TABLE conversations ADD COLUMN assistant_id TEXT NOT NULL DEFAULT ''",
                )
            }
        }

        internal val MIGRATION_22_23 = Migration(22, 23) { database ->
            rebuildModelProvidersWithBalanceOption(database)
        }

        private fun tableHasColumn(database: SupportSQLiteDatabase, table: String, column: String): Boolean =
            database.query("PRAGMA table_info($table)").use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                generateSequence { if (cursor.moveToNext()) cursor else null }
                    .any { it.getString(nameIndex) == column }
            }

        private fun rebuildModelProvidersWithBalanceOption(database: SupportSQLiteDatabase) {
            val hasBalance = tableHasColumn(database, "model_providers", "balance_option_json")
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS model_providers_new (" +
                    "id TEXT NOT NULL, " +
                    "type TEXT NOT NULL, " +
                    "name TEXT NOT NULL, " +
                    "base_url TEXT NOT NULL, " +
                    "api_key TEXT NOT NULL, " +
                    "is_enabled INTEGER NOT NULL, " +
                    "is_built_in INTEGER NOT NULL, " +
                    "sort_order INTEGER NOT NULL, " +
                    "system_prompt TEXT, " +
                    "custom_headers_json TEXT NOT NULL, " +
                    "custom_body_json TEXT NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "endpoint_mode TEXT NOT NULL, " +
                    "hosted_web_search_enabled INTEGER NOT NULL DEFAULT 0, " +
                    "anthropic_version TEXT NOT NULL, " +
                    "balance_option_json TEXT NOT NULL DEFAULT '{}', " +
                    "PRIMARY KEY(id))"
            )
            if (hasBalance) {
                database.execSQL(
                    "INSERT INTO model_providers_new (" +
                        "id, type, name, base_url, api_key, is_enabled, is_built_in, " +
                        "sort_order, system_prompt, custom_headers_json, custom_body_json, " +
                        "created_at, endpoint_mode, hosted_web_search_enabled, " +
                        "anthropic_version, balance_option_json) " +
                        "SELECT id, type, name, base_url, api_key, is_enabled, is_built_in, " +
                        "sort_order, system_prompt, custom_headers_json, custom_body_json, " +
                        "created_at, endpoint_mode, hosted_web_search_enabled, " +
                        "anthropic_version, COALESCE(NULLIF(balance_option_json, ''), '{}') " +
                        "FROM model_providers"
                )
            } else {
                database.execSQL(
                    "INSERT INTO model_providers_new (" +
                        "id, type, name, base_url, api_key, is_enabled, is_built_in, " +
                        "sort_order, system_prompt, custom_headers_json, custom_body_json, " +
                        "created_at, endpoint_mode, hosted_web_search_enabled, " +
                        "anthropic_version, balance_option_json) " +
                        "SELECT id, type, name, base_url, api_key, is_enabled, is_built_in, " +
                        "sort_order, system_prompt, custom_headers_json, custom_body_json, " +
                        "created_at, endpoint_mode, hosted_web_search_enabled, " +
                        "anthropic_version, '{}' FROM model_providers"
                )
            }
            database.execSQL("DROP TABLE model_providers")
            database.execSQL("ALTER TABLE model_providers_new RENAME TO model_providers")
        }

        internal val MIGRATION_7_8 = Migration(7, 8) { database ->
            database.execSQL(
                "ALTER TABLE conversations ADD COLUMN " +
                    "applied_runtime_run_ids_json TEXT NOT NULL DEFAULT '[]'"
            )
        }

        internal val MIGRATION_8_9 = Migration(8, 9) { database ->
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN source TEXT NOT NULL DEFAULT 'manual'"
            )
            database.execSQL(
                "UPDATE provider_models SET source = 'catalog' WHERE is_built_in = 1"
            )
            // 旧版“添加自定义模型”会在打开编辑框时提前落下一条空记录。
            database.execSQL("DELETE FROM provider_models WHERE TRIM(model_id) = ''")
            // 只清理由旧版“新建对话”产生、且用户从未真正使用或命名过的占位记录。
            database.execSQL(
                "DELETE FROM conversations " +
                    "WHERE title = '新对话' " +
                    "AND TRIM(history_json) = '[]' " +
                    "AND TRIM(applied_runtime_run_ids_json) = '[]' " +
                    "AND NOT EXISTS (" +
                    "SELECT 1 FROM conversation_messages " +
                    "WHERE conversation_messages.conversation_id = conversations.id)"
            )
            database.execSQL(
                "DELETE FROM conversation_state WHERE selected_conversation_id NOT IN " +
                    "(SELECT id FROM conversations)"
            )
        }

        internal val MIGRATION_9_10 = Migration(9, 10) { database ->
            database.execSQL(
                "ALTER TABLE conversations ADD COLUMN " +
                    "reasoning_effort TEXT NOT NULL DEFAULT 'default'"
            )
            database.execSQL(
                "UPDATE conversations SET reasoning_effort = " +
                    "CASE WHEN thinking_enabled = 1 THEN 'default' ELSE 'off' END"
            )
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN " +
                    "reasoning_capabilities_json TEXT NOT NULL DEFAULT 'null'"
            )
        }

        internal val MIGRATION_10_11 = Migration(10, 11) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS conversation_context_checkpoints (" +
                    "conversation_id TEXT NOT NULL, " +
                    "history_json TEXT NOT NULL, " +
                    "PRIMARY KEY(conversation_id), " +
                    "FOREIGN KEY(conversation_id) REFERENCES conversations(id) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
            database.execSQL(
                "INSERT INTO conversation_context_checkpoints (conversation_id, history_json) " +
                    "SELECT id, CASE " +
                    "WHEN length(CAST(history_json AS BLOB)) <= 131072 THEN history_json " +
                    "ELSE '[]' END FROM conversations"
            )
            // 会话列表不再使用旧字段；及时清空可保证旧版留下的超大行不会继续占用数据库。
            database.execSQL("UPDATE conversations SET history_json = '[]'")
        }

        internal val MIGRATION_11_12 = Migration(11, 12) { database ->
            database.execSQL(
                "ALTER TABLE conversation_messages ADD COLUMN " +
                    "is_edited INTEGER NOT NULL DEFAULT 0"
            )
        }

        internal val MIGRATION_12_13 = Migration(12, 13) { database ->
            database.execSQL(
                "ALTER TABLE model_providers ADD COLUMN " +
                    "hosted_web_search_enabled INTEGER NOT NULL DEFAULT 0"
            )
        }

        internal val MIGRATION_13_14 = Migration(13, 14) { database ->
            database.execSQL(
                "ALTER TABLE runtime_archive_runs ADD COLUMN " +
                    "user_image_previews_json TEXT NOT NULL DEFAULT '[]'"
            )
        }

        internal val MIGRATION_14_15 = Migration(14, 15) { database ->
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN context_window_override INTEGER"
            )
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN reasoning_override INTEGER"
            )
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN " +
                    "reasoning_capabilities_override_json TEXT NOT NULL DEFAULT 'null'"
            )
        }

        internal val MIGRATION_15_16 = Migration(15, 16) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS runtime_inflight_runs (" +
                    "run_id TEXT NOT NULL, " +
                    "owner_instance_id TEXT NOT NULL, " +
                    "handoff_id TEXT NOT NULL, " +
                    "handoff_source TEXT NOT NULL, " +
                    "handoff_payload TEXT NOT NULL, " +
                    "dismiss_entry_surface INTEGER NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL, " +
                    "PRIMARY KEY(run_id))"
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS runtime_inflight_events (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "run_id TEXT NOT NULL, " +
                    "sort_index INTEGER NOT NULL, " +
                    "event_json TEXT NOT NULL, " +
                    "FOREIGN KEY(run_id) REFERENCES runtime_inflight_runs(run_id) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_runtime_inflight_events_run_id " +
                    "ON runtime_inflight_events(run_id)"
            )
            database.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS " +
                    "index_runtime_inflight_events_run_id_sort_index " +
                    "ON runtime_inflight_events(run_id, sort_index)"
            )
        }
        /**
         * 迁移链的单一事实源：生产 builder 与迁移测试共用这一份，升版本时不会再出现
         * 「@Database 已经推到 40、测试清单还数到 38」的漂移——本次闪退排查中就发现
         * EtaDatabaseMigrationTest 的三个用例因这种漂移早已变红。
         * 必须声明在所有 MIGRATION_* 之后：companion 的属性按声明顺序初始化。
         */
        internal val ALL_MIGRATIONS: Array<Migration> = arrayOf(
            // 25 → 40 整库重建：兼容从 3.4.2 及更早版本升上来的老库。
            MIGRATION_25_40,
            MIGRATION_6_7,
            MIGRATION_7_8,
            MIGRATION_8_9,
            MIGRATION_9_10,
            MIGRATION_10_11,
            MIGRATION_11_12,
            MIGRATION_12_13,
            MIGRATION_13_14,
            MIGRATION_14_15,
            MIGRATION_15_16,
            MIGRATION_16_17,
            MIGRATION_17_18,
            MIGRATION_18_19,
            MIGRATION_19_20,
            MIGRATION_20_21,
            MIGRATION_21_22,
            MIGRATION_22_23,
            MIGRATION_23_24,
            MIGRATION_24_25,
            MIGRATION_25_26,
            MIGRATION_26_27,
            MIGRATION_27_28,
            MIGRATION_28_29,
            MIGRATION_29_30,
            MIGRATION_30_31,
            MIGRATION_31_32,
            MIGRATION_32_33,
            MIGRATION_33_34,
            MIGRATION_34_35,
            MIGRATION_35_36,
            MIGRATION_36_37,
            MIGRATION_37_38,
            MIGRATION_38_39,
            MIGRATION_39_40,
            MIGRATION_40_41,
            MIGRATION_41_42,
            MIGRATION_42_43,
            MIGRATION_43_44,
            MIGRATION_44_45,
            MIGRATION_45_46,
        )
    }
}
