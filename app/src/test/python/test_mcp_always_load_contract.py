from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

APP = Path(__file__).resolve().parents[3]
BASE = APP / "src/main/kotlin/io/github/mangi/eta"


class McpAlwaysLoadContractTest(unittest.TestCase):
    def test_tool_meta_is_parsed_for_always_load_and_search_hint(self):
        client = (BASE / "agent/mcp/McpHttpClient.kt").read_text()
        self.assertIn('const val META_ALWAYS_LOAD = "anthropic/alwaysLoad"', client)
        self.assertIn('const val META_SEARCH_HINT = "anthropic/searchHint"', client)
        parse = client.split("private fun parseTool(", 1)[1].split("private fun request(", 1)[0]
        self.assertIn("alwaysLoad = meta?.nullableBoolean(META_ALWAYS_LOAD) == true", parse)
        self.assertIn("searchHint = meta?.optString(META_SEARCH_HINT)", parse)

    def test_server_column_and_migration_are_declared(self):
        entities = (BASE / "data/db/McpEntities.kt").read_text()
        self.assertIn('@ColumnInfo(name = "always_load")', entities)
        database = (BASE / "data/db/EtaDatabase.kt").read_text()
        self.assertIn("internal const val ETA_SCHEMA_VERSION = 42", database)
        self.assertIn("MIGRATION_41_42", database)
        self.assertIn("ADD COLUMN always_load INTEGER NOT NULL DEFAULT 0", database)
        self.assertIn("MIGRATION_41_42,", database)

    def test_suffix_mode_renders_always_load_tools(self):
        model = (BASE / "agent/model/AgentModelClient.kt").read_text()
        self.assertIn("fun appendAlwaysTools(destination: JSONArray)", model)
        self.assertIn("mcpProjection.appendAlwaysTools(tools)", model)
        snapshot = (BASE / "agent/mcp/McpRunContext.kt").read_text()
        self.assertIn("override fun appendAlwaysTools(", snapshot)
        self.assertIn("server.alwaysLoad || it.definition.alwaysLoad", snapshot)
        # 常驻工具不属于延迟组，避免历史直接调用把组误标为已打开。
        self.assertIn("val deferredTools = serverTools.filterNot { it.definition.alwaysLoad }", snapshot)
        self.assertIn("if (server.alwaysLoad || deferredTools.isEmpty())", snapshot)
        self.assertIn("override fun toolAliases()", snapshot)
        self.assertIn("override fun unavailableServers()", snapshot)

    def test_search_supports_aliases_hints_and_unavailable_servers(self):
        search = (BASE / "agent/model/AgentToolSearch.kt").read_text()
        self.assertIn("val aliases: List<String> = emptyList()", search)
        self.assertIn("candidate.aliases.any", search)
        self.assertIn('payload.put("unavailable_servers"', search)
        tools = (BASE / "agent/tool/AgentLocalTools.kt").read_text()
        self.assertIn("searchHint = hints[name]", tools)
        self.assertIn("aliases = if (mcp) mcpToolAliases(name)", tools)
        self.assertIn("unavailableServers = mcpUnavailableServers()", tools)
        self.assertIn("requested in mcpAlwaysLoadNames()", tools)

    def test_compaction_preserves_tool_docs_marker(self):
        marker = (BASE / "agent/model/AgentToolDocsMarker.kt").read_text()
        self.assertIn('const val PREFIX = "[Eta opened tool docs v1]"', marker)
        loop = (BASE / "agent/model/AgentLoop.kt").read_text()
        self.assertIn("compactionDocsMarker = AgentToolDocsMarker.marker(", loop)
        self.assertLess(
            loop.index("keptJson.forEach(messages::put)"),
            loop.index("listOfNotNull(compactionMarker, compactionDocsMarker)"),
        )
        app_state = (BASE / "ui/app/AgentAppState.kt").read_text()
        self.assertIn("AgentToolDocsMarker.marker(", app_state)

    def test_server_switch_and_strings_exist_in_all_locales(self):
        screen = (BASE / "ui/screens/mcp/McpServersScreen.kt").read_text()
        self.assertIn("R.string.mcp_always_load", screen)
        self.assertIn("server.copy(alwaysLoad = enabled)", screen)
        # 逐个扫描所有含 strings.xml 的资源目录，避免把语言目录名写死在测试里。
        locales = sorted(
            path
            for path in (APP / "src/main/res").iterdir()
            if (path / "strings.xml").exists()
        )
        self.assertGreaterEqual(len(locales), 3)
        for directory in locales:
            tree = ET.parse(directory / "strings.xml")
            names = {node.attrib.get("name") for node in tree.getroot()}
            self.assertIn("mcp_always_load", names, directory.name)
            self.assertIn("mcp_always_load_summary", names, directory.name)


if __name__ == "__main__":
    unittest.main()
