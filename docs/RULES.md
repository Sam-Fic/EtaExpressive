# Eta 强制规则

只放可执行、可判定的硬规矩；不记录实现叙事、时间轴与行号，引用一律用文件 + 符号。细则小节按「每条 = 一句硬规矩」组织。

## 1. 组件与 API 取证

### 1.1 必须取证

1. 首次引入组件或库；不确定组件家族、内置组合槽、该用哪个变体。
2. 写参数名、默认值、枚举档位、lambda 形参或自定义类型（如 `progress: () -> Float`、`Stroke`）。
3. 依赖边界行为：测量、溢出、裁剪、约束异常（如 `maxWidth must be >= minWidth`）。
4. 为崩溃、异常布局或错误默认值定因。
5. 判断「有没有内置动画 / 内置尺寸 / 内置槽」这类只能证伪的问题；不能只按文件名找类。
6. 升级依赖版本后沿用旧结论——版本一变，旧结论作废。

纯业务逻辑、已由本仓封装层定型的调用、仅传 `Modifier` / `onClick` 这类语义稳定的参数，不必取证；组件选型始终属第 1 条。

### 1.2 取证顺序

1. **官方在线文档**（`m3.material.io`、`developer.android.com`）：定语义、选型与推荐用法。网页讲的是最新版本，不能证明本仓版本的实现。
2. **版本一致的 sources jar**：定真实签名、默认值、KDoc、内置组合槽与设计令牌。版本以本仓依赖解析结果为准（`gradle/libs.versions.toml` 加传递依赖）。
3. **AAR 解包 + `javap`**：sources 缺失，或要确认默认值、常量与负面结论（「确实没有别的分支」）。Windows 必须完整解包 AAR → `classes.jar` 再 `javap`。

三层冲突时，以本仓依赖解析出的源码 / 字节码为准。

### 1.3 结论元数据

取证结论写进调用处 KDoc 或 §1.5 的解包索引，至少含：

- 库坐标 + 版本；
- 证据文件路径（sources jar 解包目录或 AAR 路径）；
- 类名 / 函数名（行号可选，升级后必须复核）；
- 关键代码片段（几行即可）。

不合格写法：「官方文档说要这样」「M3 默认就是这样」「我记得参数叫 xxx」。

### 1.4 禁止做法

1. 凭记忆写参数名或默认值——alpha 库改名频繁。
2. 拿 HEAD 或「最新稳定版」源码当依赖版本。
3. 只看文件名找类——多个类常合并进 `*Kt`（如 `SegmentedListItem` 在 `ListItemKt`）。
4. 把「官方默认」当「此处默认」——同一参数在工厂默认、专用变体、调用点可能不同。
5. 用 `-Xours` / `-Xtheirs` 一把梭解决冲突，连他人的取证结论一起抹掉。
6. 看到类被 R8 裁掉就以为必崩——`usage.txt` 里的合成 lambda / 内联后方法属正常。
7. 只读 `commonMain` 或只读 `androidMain`——KMP 同一个类可能两边都有实现。
8. 把 `@sample` 名字当成看过实现——samples 不在 sources jar 里。

### 1.5 复用工具链

```powershell
# 拉取脚本默认清单（升级依赖后必须同步脚本内的模块清单）
powershell -ExecutionPolicy Bypass -File tools\fetch-maven-sources.ps1

# 只拉指定坐标
powershell -ExecutionPolicy Bypass -File tools\fetch-maven-sources.ps1 -Modules androidx.compose.material3:material3:<version>

# 重新下载并重新解包
powershell -ExecutionPolicy Bypass -File tools\fetch-maven-sources.ps1 -Refresh
```

- 解包目录：`~/.gradle/sources/<group>_<name>_<version>/`，索引在 `index.tsv`；先查索引再按符号搜索。
- 脚本保持 **UTF-8 with BOM**：PowerShell 5.1 会把无 BOM 的 UTF-8 当 GBK 读，破坏中文与数组。
- KMP 库先读 `commonMain`，平台特有行为再看 `androidMain`。
- Android Studio 不自动关联，需手动 `Choose Sources…` 指向解包目录或 sources jar。
- `GRADLE_USER_HOME` 含中文路径会导致 Kotlin 测试 worker 起不来：改用 ASCII 路径的 junction，不要直接指向中文目录。

## 2. 设计护栏

R1–R8 由 `DesignSystemRulesTest` 执法；规则变更先改测试，再改本文。

| 规则 | 硬规矩 |
| --- | --- |
| R1 | 颜色字面量只允许出现在颜色的定义处（白名单钉死） |
| R2 | 工具元数据单源：图标与显示名只在 `ToolPresentation` 维护，旧映射表不得复活 |
| R3 | 私有令牌 helper：`private fun chat…Color/Style/Shape/Border` 只允许留在白名单，新文件禁止 |
| R4 | 进度/加载指示器必须走 `EtaLoadingSlot` / `EtaProgressBar`，业务文件禁止直接实例化任何指示器 |
| R5 | Tooltip 单源：`TooltipBox` / `PlainTooltip` / `RichTooltip` / `rememberTooltipState` 只允许在 `EtaTooltips` 实现内部调用 |
| R6 | 空态卡片包裹：`ListEmptyState` 禁止裸用，必须包在 `EtaSegmentedItemContainer` 里（细则 §2.14） |
| R7 | 行首图标一致性：同一 `settingsGroup` 内必须全有或全无（细则 §2.15） |
| R8 | 设置行图标单源：主页与设置搜索索引只能引用 `SettingsIcons.of(key)`，禁止直写 `Icons.*`（细则 §2.15） |

### 2.1 状态色

- 固定映射：`Running → primary`、`Success → etaConnectedColor()`、`Warning → tertiary`、`Failed → error`、`Unknown → onSurfaceVariant`。
- `Success` 禁止写成 `primary`；强调度降档用 alpha，不改语义。

### 2.2 Tooltip

- `EtaTooltip` 实际签名 `(text, modifier, enabled, content)`，**没有** `anchor` 参数；气泡位置由内部固定为 `Above`。
- 业务页面只用 `EtaTooltip` / `EtaTooltipIconButton`；文案走 `stringResource`，禁止硬编码中文。
- 长按触发时长取系统 `ViewConfiguration.longPressTimeoutMillis`（默认约 500ms，可被系统设置改变），不硬编码。

### 2.3 尺寸与圆角令牌

1. Loading 相关尺寸只能取 `EtaDimens`：`StatusIconSize=16`、`DenseIconSize=20`、`InlineLoadingSize=18`、`RowLeadingLoadingSize=24`、`BlockLoadingSize=28`；不在文件里定义私有尺寸常量。
2. 圆角先对照 `EtaDimens` 圆角索引找同语义值（索引只记符号与出处，值就近归属：分段列表 `EtaSegmentedList`、连接式按钮组 `EtaExpressiveKit`）；确实全新才就近命名。同心圆角规则：外层容器圆角 = 内层圆角 + 两层间距。不新增一次性圆角字面量。

### 2.4 Loading 选型

调用点只传 `progress: Float?` 一个判据；不得在业务文件各自判断组件。

1. 有分母（下载 / 索引 / 安装 / 传输）→ wavy 确定型：`EtaProgressBar(progress)` 或 `EtaLoadingSlot(progress)`。
2. 无分母（登录 / 连接 / 保存 / 同步）→ `EtaLoadingSlot(progress = null)`；块级用 `EtaLoadingSlot(contained = true)`。
3. 可能 50ms 完成的短操作 → `EtaLoadingGate` / `rememberEtaLoadingShown`（显示延迟 120ms、最短可见 400ms）。
4. 系统通知 → `Notification.Builder.setProgress`。

### 2.5 按压形状 morph

官方 Expressive 按下行为 = 涟漪 + 形状 morph +（ButtonGroup 内）挤宽；plain 重载没有 morph。morph 终值：Button / IconButton 按下 = CornerSmall（8dp，`ButtonSmallTokens` / `SmallIconButtonTokens.PressedContainerShape`）；ToggleButton 按下 = RoundedCornerShape(6dp)（`defaultToggleButtonShapes` 硬编码）；时长 = DefaultEffects ≈170ms。

1. **容器型按钮直用必须传官方 `shapes`**：Button / FilledTonalButton / OutlinedButton / ElevatedButton → `ButtonDefaults.shapes()`；IconButton 家族 → `IconButtonDefaults.shapes()`；ToggleButton / IconToggleButton → `ToggleButtonDefaults.shapesFor(ButtonDefaults.MinHeight)`；相连位置 → `ButtonGroupDefaults.connected*ButtonShapes()` 或 `etaConnectedButtonShapes(position)`。
2. **TextButton 豁免**：无容器，morph 不可见，plain 重载即规范。
3. **聊天输入区豁免**：composer 圆钮保持全圆（CornerFull）不 morph——同心设计依赖全圆形。例外：口述态 ✓ / × 与失败提示态 × 传官方 `IconButtonDefaults.shapes()` 参与按压 morph（听写态为 40×56 竖直胶囊、失败 × 为 40×40 同心圆钮；静息保持 CornerFull，按下压向 CornerSmall）；mic 触发圆钮（40×40 圆）不例外：plain 重载、无按压 morph；其余 composer 圆钮（含提示态齿轮）保持豁免。
4. **禁止自制按压视觉**：发送 / 停止 / 继续圆钮不得加按压缩放等自绘效果，按下只保留官方涟漪。
5. 相连 toggle 的选中态形状由 `connected*ButtonShapes()` 的 `checkedShape` 自带，勿自行拼装。

### 2.6 资源文案末尾标点

1. `res/values*/strings.xml` 及 `speech.xml` / `tts.xml` 等同类用户可见资源按**单句**写：句末不加 `。` / `.` / `：`；句内标点照常。简体、繁体、英文三套同时遵守，新增或改写任意语言条目都要遵守。
2. 例外只影响末句标点，不动句内标点：
   - 多句段落式说明（≥2 句，排查 / 诊断 / 权限引导类长文案）保留末句句号；
   - `1.` `2.` 编号开头的分条步骤，编号点与末句句号都保留；
   - `etc.`、URL、路径、文件名、版本号中的点不是句末标点，保持原样；
   - 格式占位符（`%1$s`、`%2$d`）不改变判定，仍按句数决定末尾是否加标点。
3. 本条无测试执法，靠评审自查（`DesignSystemRulesTest` 没有字符串标点检查）。

### 2.7 透明度弱化

「禁用 / 未授权 / 不可用」内容的弱化统一用 `EtaAlphas.DisabledContent`（0.38，官方禁用态规范），不得散落字面量；非禁用语义出现的 0.38 属巧合值，不引用本令牌。

### 2.8 动效规格

1. 官方 `MaterialTheme.motionScheme`（spatial / effects 弹簧）优先；官方没有的项目自有时间轴只在 `EtaMotion` 登记单一出处（每个值带成文理由），不得在他处写第二份。
2. 页面级导航转场（含不能路由的页内子页的手补转场）规格见 §3.3；`EtaMotion.NavigationFallbackDurationMillis` 是转场时长单一出处。

### 2.9 顶栏动作

- 顶栏（大标题栏右上角）动作按钮一律走 `ui/components/TopBarIconButton.kt`（唯一实现，内置 tooltip、触觉、破坏色），禁止手搓 `IconButton` + `Icon`。
- 顶栏动作一律纯图标不用文字按钮，破坏性动作传 `destructive = true`。
- 二级页「保存」放顶栏动作位，返回即取消（不弹确认）。

### 2.10 滚动截断淡出

滚动区边缘淡出统一走 `ui/components/ScrollEdgeFade.kt`，修饰符放在滚动修饰符**之前**。自绘类似效果必须同样遵守：

1. **DstIn 蒙版必须落在独立离屏纹理**（`CompositingStrategy.Offscreen`）：共画布会把 DstIn 削到窗底透出纯黑。
2. 盖板类渐变（浮在内容之上的渐隐层）必须把 DstIn 下沉到内容层，不能只削盖板自身。

### 2.11 UI 文案与产品名

用户可见 UI 文案禁止写死「Eta」字样：统一用 `_named` 后缀的文案资源 + `LocalRemoteAgentName`（`ui/remote/`）在组合期解析产品名，保证远端智能体可自定义名称时文案跟随。

### 2.12 宽屏判定

1. 宽屏 / 双栏布局的宽度阈值判定单一出处 `ui/layout/AdaptivePageLayout.kt` 的 `WideScreenMinWidth`（600dp）；禁止自设断点或用 `BoxWithConstraints` 自判宽屏。
2. 设置页宽屏形态 = 标准 list-detail（左栏 `SettingsScreen`、右栏独立 `NavDisplay`，默认栈底 = 模型提供方页）；左右栏共用同一套 entry 注册，禁止复制 entry 列表。

### 2.13 表单输入框落点

`OutlinedTextField` 及其本仓封装（`EtaTextField`、`EtaFormTextField`、`ProviderField`、`McpTextField` 等）自带描边圆角与浮动标签，已是完整容器，**禁止再包分段卡片 / 容器底板**（`EtaSegmentedItemContainer`、`Surface` 垫底等）形成卡中卡。合法形态只有两种：

1. **裸落**：直接放在页面背景、弹窗内容或列表 item 上；需要组标题时挂 `EtaSegmentedColumn` 的 `item(surface = false)`——非卡片条目不绘制底色、不参与首末圆角（`EtaSegmentedList.kt` 的 `EtaSegmentedScope.item`）。
2. **嵌入分段行**：无边框输入嵌成分段行统一走 `EtaSegmentedTextField`（行即输入框，KernelSU 同款），只用于分段组内。

豁免：聊天 / 终端输入区；bottomBar 输入条面板（输入框 + 按钮的功能面板）。样板：`AgentMemoryScreen` 的 MEMORY.md 编辑框、`ModelProviderDetailScreen` 连接配置组、`AssistantEditScreen` 提示词框。无测试执法，靠评审自查（同 §2.6）。

### 2.14 空态两档

「没有内容」的空态只有两种合法形态，按页面结构二选一（官方 material3 没有空态/状态页组件——alpha29 classes.jar 全类清单与 release notes 双重取证为空集，出现官方组件前不得自造形状尺寸）：

1. **整页零态**（页面除去顶栏 / FAB / 底栏后没有其他任何常驻条目——设置行、分组、计数行均无）→ `ui/components/EtaStatusPage.kt` 的 `EtaStatusPage`：装饰形状垫语义图标 + 主标语（可选 summary / action 槽）。LazyColumn 里作 `fillParentMaxSize()` 的 item，非列表宿主 `fillMaxSize()`；计数行在零态失去意义，收进非空分支；图标复用该页行首或页面语义图标，不新造。
2. **其余一切空态**（分组级、筛选无结果、子区域、弹窗）→ 分段卡片做底板：`EtaSegmentedItemContainer` 包 `ListEmptyState`，禁止裸文案直接落页面背景。LazyColumn 顶层 item 外层挂 `padding(horizontal = EtaGroupHorizontalPadding)` 与行同宽；`EtaSegmentedColumn` DSL 内部照 `McpServersScreen` 详情页先例不带 padding。

R6（`ListEmptyState` 必须在分段卡片内）由 `DesignSystemRulesTest` 执法；「是否整页零态」的判据与 `EtaStatusPage` 选型靠评审自查（同 §2.6）。引导 / 占位形态不属于「无条目空态」，不在本条射程：聊天主页空态（Hero 标语 + M3E 色块建议网格）、终端引导态（带动作按钮）、VirtualDisplay 占位态（loading 语义）。

### 2.15 行首图标

行首图标的唯一职责是**路标**：让用户不读标题也能认出「这行是哪个类别 / 哪个实体」。它不承担装饰，也不表达开关状态；一组的图标一旦退化成近义符号的重复，就整组去掉。

**整组都加**（命中任一条即成立）：

1. 导航入口组：每行进入不同的子页（设置主页 LLM 提供商 / 上下文压缩 / 工具能力 / 通用…）。
2. 实体或参数选择器：模型、来源、后端、职责、档位、思考强度——行之间有明确维度差异，图标直接对应维度。
3. 同组混排了不同类型的行（下拉选择 / 开关 / 时效动作）：图标提前暴露「这行是选还是开」。
4. 页面偏目录性质、语义跨度大（系统助手接管、关于页）。

**整组都不加**（命中任一条即成立）：

1. 语义同质的批量布尔开关（一排震动 / 提示开关）：会变成一排近义符号，只剩噪音。
2. 标题已自解释、每行只有一个维度的参数设置（向量维度、超时、自动更新间隔）。
3. 表单字段（名称 / 主机 / 端口 / 令牌）：字段名本身就是标签。
4. 内容列表（会话、文件、设备、搜索结果）：前导位属于头像 / 文件类型 / 缩略图。

**铁律**：

1. **同组全有或全无**：一个 `settingsGroup` 内不允许「两行有、一行没有」。R7 执法；`EtaSegmentedColumn` 的 item 层因混有空态、编辑器与展开子项，不机械执法，靠评审。
2. **子项不加**：展开后的子设置、`dense` 行不加图标，层级由缩进表达；父行已有图标时尤其不能补，否则父子读起来像兄弟。
3. **前导位被占用的行不加**：`EtaSegmentedCheckboxRow` / `EtaSegmentedRadioRow` 的前导槽是勾选框 / 单选圈，没有第二个位置放图标（`DataBackupScreen` 的勾选组即因此整组无图标）。
4. **状态位不算类别图标**：`EtaLoadingSlot`、成功 / 失败 `Icon` 挂在 `leading` 上只表达「进行中 / 成功 / 失败」，不参与「本组要不要图标」的判断；反过来也不能因为某行有状态图标就给整组补类别图标。
5. **图标必须可区分**：找不到几个互不重复、互不歧义的图标（例如渐进加载的「按工具 / 按组 / 关闭」三档）就整组不用，禁止硬配近义图标凑数。
6. **同页不同行尽量不共用同一图标**：同一页面（同一 Composable 屏幕）内，语义不同的两行不要共用同一图标——用户会把它们当成同一类；语义本来就相同的行共用反而正确（决策模型总开关与升级开关同为 `Psychology`）。改图标时先通读本页图标清单再定，不要只看本行。允许的例外：空态页复用该页行首图标（§2.14 已定）；同一行的不同状态分支（多选态 / 普通态）共用；同一实体在列表行与详情页各出现一次；图标池确实没有第二个贴切表达（如「模型」只有 `Memory` 一个合适语义）。本条无测试执法（判据含语义且允许特例），用「同文件内图标名重复」做初筛即可。

**实现要点**：

- 图标统一走 `PreferenceIcon(icon, enabled = …)`（24dp 官方几何、`onSurfaceVariant` 着色、禁用态 38%、宽屏选中行吃 `LocalEtaSegmentedRowContentColor`）；破坏性行走 `PreferenceIcon(destructive = true)`。
- `EtaSegmentedDropdownRow` / `SwitchPref` 用 `icon = …` 参数，`EtaClickableRow` / `EtaSwitchRow` 用 `leading = { PreferenceIcon(…) }`；位置由分段行的 `leadingContent` 槽与官方 `ItemBetweenSpace` 决定，**不要再包 `padding`**。行组件内部已走 `PreferenceIcon`，调用方不要另传 tint。
- 图标名先取证再写：material3 的自动镜像集是 `Icons.AutoMirrored.Rounded.*`（如 `Sort`、`ReceiptLong`、`Assignment`、`MenuOpen`），其余仍是 `Icons.Rounded.*`；1.7.8 里部分图标（如 `UnfoldLess`）没有 AutoMirrored 变体。
- **图标单源：`SettingsIcons.of(key)`**（`ui/SettingsIcons.kt`）。设置主页每行、设置搜索索引的 `SettingsEntry.icon`、以及仍自带图标的偏好 wrapper（`LanguagePreference` / `TrashRetentionPreference` / `SettingsProviderEntry` / `ToolReviewModeRow` / `ToolReviewEngineRow`）都从这张表取，改图标只改一处。新增设置项的顺序：`SettingsKeys` 登记常量 → `SettingsIcons` 登记图标 → 索引加一条 → 主页加一行。R8 禁止索引与主页再直接写 `Icons.*`（曾因两份定义漂移 5 次，其中两处在 wrapper 内部，人工核对抓不到）。
- 仍双写的只有 `title`（两处取同一个 `R.string`，语义天然一致）、`group` 与显隐门控——改门控时两边都要动，否则搜索能命中一个实际渲染不出来的行。

**配色（唯一出处）**：

1. **行首类别图标一律 `PreferenceIcon`**：正常 `onSurfaceVariant`、禁用 `onSurface × 0.38`、破坏性 `error`。**禁止在行首槽写 `tint = …`**——硬编码 tint 会绕开官方禁用档，出现「标题/摘要已置灰、图标仍全亮」的脱节（历史问题：硬编码 `primary` 的组图标在开关关掉后仍亮）。
2. 裸 `Icon(...)` 不带 tint 也不行：它吃 `LocalContentColor`（`onSurface`），比同一页用 `PreferenceIcon` 的行（`onSurfaceVariant`）亮一档，同组会明显分层。
3. **只有「状态位」才允许显式着色**，且必须取 §2.1 的语义角色：进行中 / 已启用 → `primary`；成功 / 在线 → `etaConnectedColor()`；警告 → `tertiary`；失败 / 需要授权 → `error`。不得写字面量色（R1 执法）。
4. 「添加 / 新建」这类动作强调行可用 `primary`；**纯信息展示行必须中性**，不得用 `primary` 抢强调。
5. 头像、服务商 logo、连接状态点不走 `PreferenceIcon`（由各自组件负责配色），它们不算类别图标。

**特例（已在代码里注明理由，评审不再单独讨论）**：`SubAgentSettingsScreen` 的会话委派组（通知 / 提示项与带说明注释「自动委派是属性开关，不是条目类别」的开关混排）；`AppearanceSettingsScreen` 展开项下的子开关。

### 2.16 行内副标题：能省则省，详情进选项

列表行的副标题（官方 `List item` 的 supporting text，含设置行与选择行）是**可选项**，默认目标是最少、最短：用户在行内一眼看懂「现在是什么」，具体解释展开菜单再看。

1. **默认不写**：标题 + 行尾当前值已经说清时不传 `summary`。下拉行、开关行、点击行同等对待；宁可没有副标题，也不要补一句复述标题的话。
2. **要写就一句**：只写当前状态的一句话，用日常语言；不写实现细节、不写背景知识、不写「为什么」。能少写就少写，别把行内当说明文档。
3. **详情进选项**：各档差异走 `itemSummaries`，只出现在菜单项第二行（`EtaRows.kt` 走官方 `SelectableDropdownMenuItem.supportingText` 槽），**不复制到行内**。样板：`AppearanceSettingsScreen` 回答后收起、`MobileActionsSettingsScreen` / `MediaIndexSettingsScreen` 推理后端、`DecisionModelSettingsScreen` 升级置信度——行内无副标题，菜单里各档一句。
4. **禁止拼盘**：不得把多个档位的说明拼成一段静态 `summary`（旧版「普通档……；激进档……；不折叠则……」与此前把全部接口写进一行的写法都属违规）。
5. **整体性短句可以留**：与档位无关的边界信息压成一句时可留在行内（例：`ContextCompressionDialogs` 的「仅用于摘要；Anthropic / Codex 不受影响」）。
6. **运行态提示优先**：回退 / 失败这类事实只写一句，并且替换而不是拼接档位说明（例：`MediaIndexSettingsScreen` 的「当前生效：CPU（初始化失败已回退）」）。
7. **开关行**：副标题只讲当前状态（或用 `SwitchPref` 的 `summaryOff`），不写「开启后……；关闭后……」。
8. **不重复选项标签**：标签已写「只看当前输入」，副标题就不要再解释「0 表示只看当前输入」。
9. **空串等同没有副标题**：禁止用 `summary = ""` 占位。行组件按 `isNullOrBlank()` 归一（`EtaSwitchRow`、`EtaClickableRow`、`EtaSegmentedDropdownRow`、`EtaSegmentedCheckboxRow`、`EtaSegmentedRadioRow`、`M3PreferenceRow`），因为空 `Text` 仍占一行，会把「无副标题」的行撑成双行文字高度。布局回归见 `EtaSwitchRowSummaryTest`。

本条无测试执法，靠评审自查（同 §2.6；第 9 条由 `EtaSwitchRowSummaryTest` 兜底）。

### 2.17 组合期状态捕获：槽位现读，`::localFun` 别读捕获值

面板/页面的 `actions`、`bottomBar` 等槽位**只在自身读到状态时才会重组**；Compose 还会把本地函数的引用（`::fun`）连同其捕获的普通值一起记住。

1. **派生值进槽位要现读**：`enabled`、随输入变化的文案等，必须在槽位内部现读 `State`（`State.value` / `derivedStateOf.value`），不得把页面外层算好的 `Boolean` / `String` 捕获进去——否则槽位不订阅输入状态，按钮会停在首次组合的禁用态。
2. **`::localFun` 会冻结捕获的普通值**：在 `@Composable` 内定义的本地函数被当作 `::fun` 传给 `onClick` 等回调时，函数体里读到的捕获 `Boolean` / `String` 是首次组合的值；如须在函数体内做「能否保存」这类判断，必须现读 `State`（委托读取或 `state.value`）。
3. 样板：`AssistantEditScreen` 的 `dirtyDraft`（`derivedStateOf`）+ 槽位/`save()` 现读；回归见 `AssistantEditSaveTest`（issue #4）。外层算好的派生值若用**内联 lambda** 捕获则不受影响，问题只出在 `::localFun` 上。

### 2.18 多选态行尾与行内动作

同一选择组进入多选态后，行只承担勾选与必要的信息展示：

1. **导航箭头必须消失**：不得保留暗示「进入详情 / 编辑」的 chevron。`EtaClickableRow` 的 `showChevron` 默认是 `true`，即使 `endActions` 已换成 `Checkbox` 也仍会追加箭头；多选态必须显式传 `showChevron = false` 或 `showChevron = !selectionMode`。
2. **单条日常操作必须让位**：编辑、删除、播放、菜单、开关、置顶 / 恢复等操作由批量操作栏或勾选动作承接，不得与选择控件同时出现；连接状态点等非必要行尾标记同样隐藏，避免挤占标题与摘要。
3. **有效例外可保留**：多选态仍服务于当前列表操作的控件不属残留，例如用于展开 / 收起成员的分组箭头；不属于本次选择范围的其他设置组、页面级入口也不必禁用或隐藏。
4. 选择控件的位置遵循各列表既有形态：放在行尾时，行尾只保留勾选控件；放在行首时，行尾不再补导航或单条动作。

通用语义靠评审；远程智能体页的 `showChevron` 漏传由 `test_manage_pages_multiselect_contract.py` 结构测试兜底。

### 2.19 页面 FAB：一律 `EtaExtendedFab`，必须带描述文字

页面右下角的主操作浮动按钮**禁止裸用** `androidx.compose.material3.FloatingActionButton` / `ExtendedFloatingActionButton`（孤零零一个加号图标），**必须统一走 `ui/adaptive/EtaButtons.kt` 的 `EtaExtendedFab`**：

1. **必须传描述文字**：`text` 走 `stringResource`（新增类如「新建定时任务」，导入类如「导入配方」），不得只给图标；折叠态由组件自动把同一文案落到图标 `contentDescription`，无障碍与视觉共用一份标签。
2. **必须接滚动状态机**：`expanded = rememberFabExpandedState(listState)` 由 `EtaScaffoldPage` 同一份 `listState` 驱动，滚动收起、回顶展开，不得常驻展开写死。
3. **宿主与形态对齐**：位置与底部安全区交给 `EtaScaffoldPage(floatingActionButton = …)`；多选态按 §2.18 隐藏 FAB 让位批量操作栏。
4. 现行样板：MCP 服务器页（`McpServersScreen`）、助手页、技能页、配方页、工作区页、远程设备页、会话管理页；`ScheduledTasksScreen` 曾裸用图标 FAB，已按本条整改，作为反例存档。

## 3. 行为红线

### 3.1 内置助手

- `default` 与 `builtin-dispatcher` **禁止删除**（`AssistantPrompt.isBuiltIn` 判定，删除接口必须拦截）。
- `builtin-dispatcher` **禁止改名**，id 与名称均锁定；提示词、记忆、技能、工具、头像等字段可正常编辑。
- 默认助手与调度台缺失时**启动补种**；已存在的用户编辑不得覆盖。

### 3.2 断点续传

- `.part` 与 `.meta` 分离存放；半截文件不得改名成正式文件。
- 校验通过才原子改名，并删除 `.meta`。
- 续传必须做响应头二次校验：`ETag` / `Last-Modified` / `Content-Range` 起点与总长，任一与 `.meta` 不符即丢弃断点重下。
- 弱 ETag 不参与 `If-Range`；不能只靠 `If-Range`（服务端可能忽略或回整包）。
- 取消不删 `.part`；只有显式删除模型 / 缓存淘汰才清理断点。

### 3.3 导航

- 容器固定为 miuix `NavDisplay` + `NavBackStack`（`AppRoute : NavKey`）；**不得再引入 `androidx.navigation`**。
- 被覆盖条目仅在 1 层内保持组合（`opaqueDepth = 1`）。
- 一次性副作用不得挂在 entry：回到窗口内时 `LaunchedEffect(Unit)` 会重跑。
- **整屏子页必须做成路由**：静态内容（无表单草稿、owner 票据等不可序列化状态）禁止用 `EtaPageSurface` 或页内布尔开关承载；`EtaPageSurface` 只留给状态无法序列化进路由的编辑器。新增路由按既有五处登记（`AppRoute` 声明、`AgentAppRoot` 的 `entry<AppRoute.X>`、`AgentNavigator` 的 `appRouteTypes` 表、`AgentAppShell` 的 `titleForRoute`、`FrameDiagnosticRoute.kt` 的 `frameDiagnosticPage()`）。前三处由 `test_app_route_entry_parity_contract.py` 校验（需本地运行）；后两处是穷尽 `when`，漏登记由编译器报错。
- **确实不能路由的页内子页（如浏览器设置与浏览器共用 `BrowserTabPool`），手补转场必须逐项对齐 NavDisplay 程序化转场**，缺任何一项就是可感知的「页内侧滑感」：
  1. 位移与进度统一 `tween(EtaMotion.NavigationFallbackDurationMillis, NavProgrammaticEasing)`；禁止 M3E Spatial 弹簧（自带过冲、时长不定）。
  2. **顶页全程不透明**：给顶页加 fadeIn / fadeOut 会在运动中透出底页。
  3. **effects 层两样（转场几何之外的正交层，缺一不可）**：被盖页全屏黑 scrim，alpha = `NavDisplayEffects.Default.dimAmount`(0.5) × coverProgress，画在进入页之下；进入页运动期间 leading 角圆角裁切，半径取 `rememberNavSystemCornerRadius()`，仅转场进度在开区间内生效（起止满屏时圆角与物理屏角重合，除裁切不可见）。
  4. `AnimatedContent` 变体按方向逐格对齐：推入 = 新页整屏不透明推入 + 旧页 1/4 视差淡到 0.9；弹出 = 旧页整屏不透明滑出**且置顶层**（`ContentTransform.targetContentZIndex = -1f`；此版本没有 `targetContentOnTop`）+ 被盖页从视差位复位淡入。
  5. 被盖页固定 1/4 视差 + alpha 淡到 0.9；所有随进度变化的读取走 `graphicsLayer` 延迟块，逐帧零重组。
  6. 底部 `ModalBottomSheet` 与系统弹窗动画属 Sheet / 弹窗语义，不适用本条。
- 样板：`BrowserSheet.kt`（AnimatedVisibility 版）、`DoubaoVoiceSettings.kt`（AnimatedContent 版）。

### 3.3.1 边缘横滑返回（miuix）

- 页面级横滑返回手势用 miuix `NavBackStack` 的 `entry<T>(swipeDismiss = direction)`，**不自研手势层**。
- 方向参数必须在 builder 外读成普通值再传入（builder 内读 State 会破坏快照一致性）。
- Home 页固定 `swipeDismiss = None`。
- 外观设置里的 `appearance_swipe_back_enabled` 开关走 DataStore，不得被 API 版本门槛包住（低版本也要能关）。

### 3.3.2 底部面板与返回键

- **全仓 `ModalBottomSheet` 一律经 `EtaModalBottomSheet`（`ui/adaptive`）打开**，调用点不得直接用 material3 `ModalBottomSheet`；由 `test_bottom_sheet_back_contract.py` 把关。
- 原因（material3 1.5.0-alpha29 / activity 1.13.0 / navigationevent 1.1.2 / miuix-nav 0.9.4，均按 AAR `javap` 核对）：面板由 `ModalBottomSheetDialogWrapper`（继承 `ComponentDialog`）以独立窗口承载，`cancel()` 被重写为空；返回键靠内部 `PredictiveBackHandler`，它读 `LocalNavigationEventDispatcherOwner`。miuix `NavDisplay` 为每个 entry **显式**提供该 Local，对话框内容是以调用方 `CompositionContext` 建的子组合，会继承这个显式值，处理者就注册到 entry 上；系统返回只投给顶层对话框窗口，那里没有处理者，于是完全无响应。
- 外壳因此在 content 内用 `LocalView.current.findViewTreeNavigationEventDispatcherOwner()` 取回对话框自己的分发器，`CompositionLocalProvider` 重绑后自带 `NavigationBackHandler`（先 `sheetState.hide()`，再**无条件** `onDismissRequest()`）。M3 内置处理在 content 外层，重绑影响不到它，这一层不能省。
- 面板内有子状态（如原位删除确认）时用 `canDismissOnBack = { ... }` 直接拦住返回；不要「先 hide 再让宿主守卫拒绝」——那会留下已隐藏却未卸载、吞触摸的空窗口。

### 3.4 胶囊动画与窗口

- 主轴 `CapsuleExpandDurationMillis = 320ms`，禁止弹簧长尾。豁免：窗沿 clearance 的 `defaultSpatialSpec`；外层入场 / 整窗退场 scale（一次性，非 morph 轴）；状态文字 `SizeTransform` 的 `snap()`；仅 alpha / 颜色的 effects spec 保持官方 `defaultEffectsSpec` / `fastEffectsSpec`。**不得表述为「所有轴一律 320ms」**。
- 窗口尺寸「早涨晚缩」：涨立即上报目标 + 6px；缩等静默 150ms 后上报；禁止逐帧改窗。
- 胶囊窗口必须带 `FLAG_LAYOUT_NO_LIMITS`，否则甩不出屏幕。

### 3.5 浮窗主题

- 四个浮窗统一走 `AppearanceSettingsRepository.settingsFlow()` + `AgentAppTheme(applyInterfaceScale = false)`，不得自带深浅或配色判断。
- 浮窗窗口尺寸由宿主按平台 dp→px 计算；不得应用界面缩放，避免内容超出窗口被裁。
