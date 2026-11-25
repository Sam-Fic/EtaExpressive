package io.github.mangi.eta.design

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 设计系统执法测试（零新依赖的文件扫描版；未来可升级为 Konsist 反射规则）。
 *
 * 这里只放**当前为真**的约束——
 * 每条规则都必须此刻全绿，禁止「先写失败规则等修复」；存量债务用白名单钉住，
 * 白名单外新增即失败。
 */
class DesignSystemRulesTest {

    private val repoRoot: File by lazy {
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null && !File(dir, "settings.gradle.kts").isFile) {
            dir = dir.parentFile
        }
        val root = checkNotNull(dir) { "找不到仓库根目录（缺 settings.gradle.kts）" }
        root
    }

    /** 主源码（app/src/main/kotlin）下的全部 .kt 文件，相对路径 + 文本。 */
    private val mainSources: List<Pair<String, String>> by lazy {
        val dir = File(repoRoot, "app/src/main/kotlin")
        check(dir.isDirectory) { "缺主源码目录：$dir" }
        dir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.relativeTo(repoRoot).invariantSeparatorsPath to it.readText() }
            .toList()
    }

    private fun violations(pattern: Regex, allowed: (String) -> Boolean = { false }): List<String> =
        mainSources.flatMap { (path, text) ->
            if (allowed(path)) {
                emptyList<String>()
            } else {
                text.lineSequence()
                    .withIndex()
                    .filter { pattern.containsMatchIn(it.value) }
                    .map { "$path:${it.index + 1}: ${it.value.trim()}" }
                    .toList()
            }
        }

    /**
     * R1：颜色字面量只允许出现在「定义颜色的地方」——主题工厂的强调色种子、移植
     * 主题（iOS 浏览器）的固定色板、浮窗覆盖层的固定色、Markdown 默认样式。
     * UI 组件一律引用官方 colorScheme 角色（eta* 取色助手），不得写字面量。
     */
    @Test
    fun `color literals stay inside color definition sites`() {
        val colorDefinitionSites = listOf(
            "app/src/main/kotlin/io/github/mangi/eta/agent/browser/ported/ui/theme/",
            "app/src/main/kotlin/io/github/mangi/eta/agent/overlay/AgentOverlayContent.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/AppearanceSettingsScreen.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/app/EtaColorSchemeFactory.kt",
            // success 语义色：动态配色没有稳定 success 角色，深浅两档色值与对比度在此固定。
            "app/src/main/kotlin/io/github/mangi/eta/ui/adaptive/EtaStatus.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/components/ThinkingSpeedAnimation.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/markdown/MarkdownInline.kt",
        )
        val hits = violations(
            Regex("""Color\(0x"""),
            allowed = { path -> colorDefinitionSites.any { path.removePrefix("/").startsWith(it) } },
        )
        assertTrue(
            "发现组件层硬编码颜色，请改用 MaterialTheme.colorScheme 角色；" +
                "确属「颜色的定义处」（主题工厂/固定色板）请把文件加入本测试白名单：\n" +
                hits.joinToString("\n"),
            hits.isEmpty(),
        )
    }

    /**
     * R2：工具元数据单一数据源。图标与显示名只允许在 ToolPresentation.kt 定义；
     * 迁移前的 iconForTool / toolDisplayNameResource 两张旧表不得在任何地方复活。
     */
    @Test
    fun `tool presentation metadata stays in ToolPresentation`() {
        val hits = violations(Regex("""\bfun\s+(iconForTool|toolDisplayNameResource)\b"""))
        assertTrue(
            "工具图标/显示名映射只能在 agent/tool/ToolPresentation.kt 维护：\n" +
                hits.joinToString("\n"),
            hits.isEmpty(),
        )
    }

    /**
     * R3：私有设计令牌 helper 不再扩散。令牌形的 `private fun chat…Color/Style/Shape/Border`
     * 只允许留在两个存量文件（白名单钉死）；新文件的排版走 ChatTypography.kt，
     * 颜色走 ui/adaptive 的 eta* 取色，尺寸走 EtaDimens。
     */
    @Test
    fun `private chat design helpers stay pinned to legacy files`() {
        val legacy = listOf(
            "app/src/main/kotlin/io/github/mangi/eta/ui/components/ChatMessageItem.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/components/AgentChatBody.kt",
        )
        val hits = violations(
            Regex("""private\s+fun\s+chat[A-Za-z]*(Color|Style|Shape|Border)\b"""),
            allowed = { path -> path.removePrefix("/") in legacy },
        )
        assertTrue(
            "私有 chat* 设计助手只能在白名单文件中定义（新增请放 ChatTypography.kt / EtaDimens）：\n" +
                hits.joinToString("\n"),
            hits.isEmpty(),
        )
    }

    /**
     * R4：进度/加载指示器必须走封装。业务文件禁止直接实例化
     * `CircularProgressIndicator` / `LinearProgressIndicator` / wavy 变体 /
     * `LoadingIndicator` / `ContainedMorphLoadingIndicator`——一律通过
     * `ui/adaptive/EtaLoading.kt` 的 `EtaLoadingSlot` / `EtaProgressBar`，
     * 调用点只传 `progress: Float?`（null 不定型、非 null 确定型）。
     *
     * 白名单 = 封装自身、`ui/components` 里存量「状态标记」/同心圆、
     * browser 移植层与 Doubao 三步 stepper；这些按普查结论明确不迁。
     */
    @Test
    fun `progress and loading indicators go through EtaLoading wrappers`() {
        val wrapper = "app/src/main/kotlin/io/github/mangi/eta/ui/adaptive/EtaLoading.kt"
        val legacy = setOf(
            "app/src/main/kotlin/io/github/mangi/eta/ui/components/ContainedMorphLoadingIndicator.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/components/AgentChatBody.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/components/AgentChatComposerM3.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/components/AgentChatInputBar.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/components/AgentStatusCard.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/components/ChatImagePreview.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/components/ChatMessageItem.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/components/ConversationSidePaneScaffold.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/components/SpeechPlaybackButton.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/screens/terminal/ConsoleScreen.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/screens/terminal/SharedFoldersScreen.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/screens/virtualdisplay/VirtualDisplaySections.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/screens/virtualdisplay/VirtualDisplayStage.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/screens/browser/AgentBrowserScreen.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/screens/search/MediaSearchScreen.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/ContextCompressionDialogs.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/ContextCompressionSettingsScreen.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/DoubaoVoiceSettings.kt",
            "app/src/main/kotlin/io/github/mangi/eta/ui/OfflineSpeechPackColumn.kt",
            "app/src/main/kotlin/io/github/mangi/eta/agent/overlay/AgentOverlayCapsule.kt",
            "app/src/main/kotlin/io/github/mangi/eta/agent/voice/EtaVoicePanel.kt",
        )
        val hits = violations(
            Regex(
                """\b(ContainedMorphLoadingIndicator|ContainedLoadingIndicator|""" +
                    """CircularProgressIndicator|LinearProgressIndicator|""" +
                    """CircularWavyProgressIndicator|LinearWavyProgressIndicator|LoadingIndicator)\s*\(""",
            ),
            allowed = { path ->
                val clean = path.removePrefix("/")
                clean == wrapper ||
                    clean in legacy ||
                    clean.startsWith("app/src/main/kotlin/io/github/mangi/eta/agent/browser/ported/")
            },
        )
        assertTrue(
            "禁止在业务文件直接实例化进度/加载指示器：请改用 EtaLoadingSlot / EtaProgressBar，" +
                "调用点只传 progress: Float?（null 不定型、非 null 确定型）；" +
                "确属明确不迁的存量请在白名单登记：\n" +
                hits.joinToString("\n"),
            hits.isEmpty(),
        )
    }

    /**
     * R5：长按提示气泡只有一个出处。`TooltipBox` / `PlainTooltip` / `RichTooltip` /
     * `rememberTooltipState` 只能在 `ui/adaptive/EtaTooltips.kt` 调用，业务页面一律用
     * `EtaTooltip`。
     */
    @Test
    fun `tooltip implementation stays in the adaptive wrapper`() {
        val wrapper = "app/src/main/kotlin/io/github/mangi/eta/ui/adaptive/EtaTooltips.kt"
        val hits = violations(
            Regex("""\b(TooltipBox|PlainTooltip|RichTooltip|rememberTooltipState)\s*\("""),
            allowed = { path -> path.removePrefix("/") == wrapper },
        )
        assertTrue(
            "长按提示只能通过 ui/adaptive/EtaTooltips.kt 的 EtaTooltip / EtaTooltipIconButton 提供，" +
                "业务页面禁止手写 TooltipBox / PlainTooltip：\n" +
                hits.joinToString("\n"),
            hits.isEmpty(),
        )
    }

    /**
     * R6：空态两档（RULES §2.14）。轻量档 `ListEmptyState` 禁止裸用——必须包在
     * `EtaSegmentedItemContainer`（分段卡片）里；整页零态走 `EtaStatusPage`，本测试
     * 只执法可判定的一半（卡片包裹），零态判据与选型靠评审自查。
     *
     * 判定方式：从每个 `ListEmptyState(` 调用点向前配平花括号，逐层检查候选包裹块
     * 的块头符号是否为 `EtaSegmentedItemContainer`——容器内再嵌 if/else 分支包空态
     * （如 WorkspaceScreen 的 loading 门控块）同样合规；多行参数与 modifier 链不受
     * 影响（先配平圆括号再取块头符号）。
     */
    @Test
    fun `list empty states sit inside segmented containers`() {
        val hits = mainSources.flatMap { (path, text) ->
            val out = mutableListOf<String>()
            for (match in Regex("""ListEmptyState\(""").findAll(text)) {
                val head = text.substring(0, match.range.first)
                // `fun ListEmptyState(` 是定义不是调用。
                if (head.endsWith("fun ")) continue
                if (!insideSegmentedContainer(text, match.range.first)) {
                    out += "$path:${head.count { it == '\n' } + 1}"
                }
            }
            out
        }
        assertTrue(
            "ListEmptyState 禁止裸用（RULES R6 / §2.14）：必须包在 EtaSegmentedItemContainer " +
                "分段卡片里；整页零态（页面无其他常驻条目）请改用 EtaStatusPage：\n" +
                hits.joinToString("\n"),
            hits.isEmpty(),
        )
    }

    /**
     * R7：同一 `settingsGroup` 分组内，行首图标必须**全有或全无**（细则 §2.15）。
     *
     * 行单位取 DSL 的 `row { … }` / `row(key = …) { … }`；一行算「有行首图标」需满足其一：
     * 1. 块内出现 `PreferenceIcon(`；2. 块内传了 `icon = …`（`SwitchPref` / `EtaSegmentedDropdownRow`）；
     * 3. 块内直接调用的自定义行组件，其定义体里含图标（如 `SettingsProviderEntry`、
     *    `ToolReviewModeRow`）——`EtaSwitchRow` / `EtaClickableRow` 等基础行本身有
     *    `leading` 形参但体内不画图标，必须排除在回溯之外，否则未传 `leading` 也会被判为有图标。
     *
     * 只执法 `settingsGroup`（设置主页 / 系统助手接管这类标准设置页）：`EtaSegmentedColumn`
     * 的 item 层还混着空态、编辑器、展开子项与内容列表，判据靠评审（§2.15 第 2、3 条）。
     */
    @Test
    fun `leading icons stay consistent inside a settings group`() {
        val baseRows = setOf(
            "EtaSwitchRow", "EtaClickableRow", "EtaSegmentedDropdownRow",
            "EtaSegmentedCheckboxRow", "EtaSegmentedRadioRow", "EtaConnectedGroupRow",
            "SwitchPref", "SwitchPreference", "ArrowPreference",
        )
        // 组件定义体会画行首图标的那些名字，供自定义行组件回溯。
        val iconBearing = mainSources.flatMap { (_, text) ->
            FunDef.findAll(text).mapNotNull { m ->
                val body = blockAfterCall(text, m.range.last) ?: return@mapNotNull null
                val snippet = text.substring(body.first, body.last + 1)
                val drawsIcon = snippet.contains("PreferenceIcon(") ||
                    IconArgument.containsMatchIn(snippet)
                if (drawsIcon) m.groupValues[1] else null
            }.toList()
        }.toSet()

        val hits = mainSources.flatMap { (path, text) ->
            val out = mutableListOf<String>()
            for (group in SettingsGroupCall.findAll(text)) {
                val body = blockAfterCall(text, group.range.last) ?: continue
                val groupText = text.substring(body.first, body.last + 1)
                val rows = mutableListOf<String>()
                var cursor = 0
                while (cursor < groupText.length) {
                    val match = RowCall.find(groupText, cursor) ?: break
                    var brace = match.range.last
                    if (groupText[brace] == '(') {
                        brace = skipWhitespace(groupText, matching(groupText, brace) + 1)
                    }
                    if (brace < groupText.length && groupText[brace] == '{') {
                        val end = matching(groupText, brace)
                        rows += groupText.substring(brace, end + 1)
                        cursor = end + 1
                    } else {
                        cursor = match.range.last + 1
                    }
                }
                if (rows.size < 2) continue
                val flags = rows.map { row -> rowHasLeadingIcon(row, iconBearing, baseRows) }
                if (flags.any { it } && !flags.all { it }) {
                    val line = text.substring(0, body.first).count { it == '\n' } + 1
                    val missing = flags.count { !it }
                    out += "$path:$line（$missing/${flags.size} 行缺行首图标）"
                }
            }
            out
        }
        assertTrue(
            "同一 settingsGroup 内的行首图标必须全有或全无（RULES §2.15 / R7）：" +
                "整组要么每行都传 leading（`PreferenceIcon(...)`）/ `icon = ...`，" +
                "要么整组都不传；补图标请先确认该组属于「导航入口 / 实体选择器 / 混排行类型」：" +
                "\n" + hits.joinToString("\n"),
            hits.isEmpty(),
        )
    }

    /**
     * R8：设置行首图标单源（`SettingsIcons.of(key)`）。
     *
     * 主页（`SettingsScreen` 的 `row(key = …)` 块）与设置搜索索引（`SettingsCatalog` 的
     * `SettingsEntry`）是两套结构：主页是带状态的控件树，索引是可在不组合 Compose 时枚举的
     * 纯数据。图标曾各写一份，已实测漂移 5 次（深度思考 / 记忆 / 系统增强 / 审查档位 /
     * 审查引擎），其中两处藏在 wrapper 组件内部、连扫描都抓不到。收编到 `SettingsIcons`
     * 之后，本规则禁止两处再直接写 `Icons.*`，从结构上消掉这类漂移。
     *
     * 覆盖三处：索引的每个 `SettingsEntry`、主页每个 `row` 块、两个仍自带图标的偏好
     * wrapper（`LanguagePreference` / `TrashRetentionPreference`）。
     */
    @Test
    fun `settings row icons come from SettingsIcons`() {
        val hits = mutableListOf<String>()

        // ① 索引条目：`icon = …` 必须是 SettingsIcons.of(…)
        mainSources.filter { it.first.endsWith("ui/SettingsCatalog.kt") }.forEach { (path, text) ->
            for (m in Regex("""SettingsEntry\s*\(""").findAll(text)) {
                val body = text.substring(m.range.first, matching(text, m.range.last.coerceAtLeast(0)) + 1)
                val iconArg = Regex("""icon\s*=\s*([^\n,]+)""").find(body) ?: continue
                if (!iconArg.groupValues[1].trimStart().startsWith("SettingsIcons.of(")) {
                    val line = text.substring(0, m.range.first).count { it == '\n' } + 1
                    hits += "$path:$line 索引条目直接写了图标"
                }
            }
        }

        // ② 主页 row 块：不得直接出现 Icons.*
        mainSources.filter { it.first.endsWith("ui/SettingsScreen.kt") }.forEach { (path, text) ->
            for (m in Regex("""row\s*\(\s*key\s*=\s*SettingsKeys\.\w+\s*\)\s*\{""").findAll(text)) {
                val body = text.substring(m.range.first, matching(text, m.range.last) + 1)
                if (Regex("""(?<![\w.])Icons\.""").containsMatchIn(body)) {
                    val line = text.substring(0, m.range.first).count { it == '\n' } + 1
                    hits += "$path:$line 主页行直接写了图标"
                }
            }
        }

        // ③ 自带图标的偏好 wrapper：同样只能走 SettingsIcons
        mainSources
            .filter {
                it.first.endsWith("ui/components/LanguagePreference.kt") ||
                    it.first.endsWith("ui/components/TrashRetentionPreference.kt")
            }
            .forEach { (path, text) ->
                if (Regex("""(?<![\w.])Icons\.""").containsMatchIn(text)) {
                    hits += "$path 偏好 wrapper 直接写了图标"
                }
            }

        assertTrue(
            "设置行首图标只能来自 SettingsIcons.of(key)（RULES §2.15 / R8）：" +
                "主页与设置搜索索引都引用同一份映射，禁止任一处再直接写 Icons.*；" +
                "新增设置项请先在 SettingsIcons 登记：\n" + hits.joinToString("\n"),
            hits.isEmpty(),
        )
    }

    /** 行块是否画了行首图标：直接图标 → `icon =` 参数 → 自定义行组件回溯。 */
    private fun rowHasLeadingIcon(
        row: String,
        iconBearing: Set<String>,
        baseRows: Set<String>,
    ): Boolean {
        if (row.contains("PreferenceIcon(")) return true
        if (IconArgument.containsMatchIn(row)) return true
        val firstCall = CapitalCallOrDef.find(row) ?: return false
        val name = firstCall.groupValues[1]
        return name in iconBearing && name !in baseRows
    }

    /** 从 `(` 或 `{` 起配平，返回对应的闭合下标（无匹配时回退到末尾）。 */
    private fun matching(text: String, openIndex: Int): Int {
        val open = text[openIndex]
        val close = when (open) {
            '(' -> ')'
            '{' -> '}'
            else -> return openIndex
        }
        var depth = 0
        var i = openIndex
        while (i < text.length) {
            when (text[i]) {
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return text.length - 1
    }

    private fun skipWhitespace(text: String, from: Int): Int {
        var i = from
        while (i < text.length && text[i].isWhitespace()) i++
        return i
    }

    /** `call(` 之后紧跟的 `{ … }` 区间；没有尾随 lambda 时返回 null。 */
    private fun blockAfterCall(text: String, parenIndex: Int): IntRange? {
        val close = matching(text, parenIndex)
        val brace = skipWhitespace(text, close + 1)
        if (brace >= text.length || text[brace] != '{') return null
        return brace..matching(text, brace)
    }

    private val FunDef = Regex("""(?<![\w.])fun\s+([A-Z]\w+)\s*\(""")
    private val SettingsGroupCall = Regex("""(?<![\w.])settingsGroup\s*\(""")
    private val RowCall = Regex("""(?<![\w.])row\s*[({]""")
    private val CapitalCallOrDef = Regex("""(?<![\w.])([A-Z]\w+)\s*\(""")
    private val IconArgument = Regex("""(?<![\w.])icon\s*=""")

    /** 调用点向前配平花括号：逐层候选包裹块的块头符号是 `EtaSegmentedItemContainer` 即合规。 */
    private fun insideSegmentedContainer(text: String, callStart: Int): Boolean {
        var depth = 0
        var i = callStart - 1
        while (i >= 0) {
            when (text[i]) {
                '}' -> depth++
                '{' -> {
                    if (depth > 0) {
                        depth--
                    } else if (headIdentifier(text, i) == "EtaSegmentedItemContainer") {
                        return true
                    }
                }
            }
            i--
        }
        return false
    }

    /**
     * 取 `{` 块头的符号名：跳过空白与注释；紧邻是 `)`（带参调用 / 修饰符链）时先向后
     * 配平圆括号再取其前的符号。用于区分 `EtaSegmentedItemContainer(...) {` 与
     * if / else 等普通块。
     */
    private fun headIdentifier(text: String, braceIndex: Int): String {
        var i = braceIndex - 1
        while (i >= 0) {
            val c = text[i]
            when {
                c.isWhitespace() -> i--
                c == '/' && i > 0 && text[i - 1] == '/' -> {
                    // 行注释：退回行首。
                    while (i >= 0 && text[i] != '\n') i--
                }
                c == '/' && i > 0 && text[i - 1] == '*' -> {
                    // 块注释：跳到 `/*` 之前（Kotlin 块注释不嵌套）。
                    var d = i - 2
                    while (d >= 1 && !(text[d] == '/' && text[d - 1] == '*')) d--
                    i = d - 1
                }
                c == ')' -> {
                    var parenDepth = 1
                    i--
                    while (i >= 0 && parenDepth > 0) {
                        when (text[i]) {
                            ')' -> parenDepth++
                            '(' -> parenDepth--
                        }
                        i--
                    }
                }
                else -> {
                    var start = i
                    while (start >= 0 && (text[start].isLetterOrDigit() || text[start] == '_')) start--
                    return text.substring(start + 1, i + 1)
                }
            }
        }
        return ""
    }
}
