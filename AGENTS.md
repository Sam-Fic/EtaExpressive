# AGENTS.md

Eta — Android Jetpack Compose（Kotlin）+ Material 3 Expressive（material3 1.5.0-alpha29）的 AI 终端 Agent 应用。

## 强制规则

- **除非用户明确要求，否则不要编译**。
- 只用官方 M3 组件与令牌，不自造组件、形状、尺寸。
- 引入或调用 Material3 / Compose / miuix 组件前，必须确认真实签名、参数名与默认值与本仓依赖版本一致（查 sources jar 或 AAR `javap`），不得凭记忆写参数名；结论写进调用处 KDoc。
- 设计护栏、行为红线与取证流程见 `docs/RULES.md`，以该文档为准。
- 代码注释与 KDoc 用中文。
- **容器型按钮直用必须传官方 `shapes`（M3E 按压 morph）**：TextButton 与聊天输入区豁免，细则见 `docs/RULES.md` §2.5。
- **行首图标同组全有或全无**：一个 `settingsGroup` 内不允许部分行带 `PreferenceIcon` / `icon =`；何时整组加、何时整组不加的判据见 `docs/RULES.md` §2.15（R7 执法）。设置主页与搜索索引的图标值只能取 `SettingsIcons.of(key)`（R8 执法）。同一页面内语义不同的行尽量不共用同一图标（语义优先于去重，允许的例外见 §2.15 第 6 条）。**配色一律走 `PreferenceIcon`**（`onSurfaceVariant` / 禁用 38% / `destructive = true`），禁止在行首槽手写 `tint =` 或裸 `Icon`，细则见 §2.15「配色（唯一出处）」。
- **行内副标题能省则省**：标题 + 行尾当前值已说清就不传 `summary`；要写只写一句当前状态；各档差异走 `EtaSegmentedDropdownRow.itemSummaries`（只在菜单第二行显示，不复制到行内），禁止把多档说明拼成一段，细则见 `docs/RULES.md` §2.16。
- **整屏子页必须做成路由**；确实不能路由的页内子页（如共用不可序列化运行态），手补转场必须逐项对齐 NavDisplay 程序化转场（规格 + effects 层缺一不可），细则见 `docs/RULES.md` §3.3。
- **页面 FAB 一律用 `EtaExtendedFab` 并带描述文字**：禁止裸用官方图标 FAB，展开态随列表滚动收起 / 回顶展开，细则见 `docs/RULES.md` §2.19。

## 工程纪律

- **契约测试同步**：`app/src/test/python/` 下的契约测试对 Kotlin 源码做文本级结构断言；改动被断言的源码结构（类名、函数签名、调用形态）必须同步修改对应契约测试。这些测试不在 PR Check 与发版 verify 里跑（只在手动触发的 `Eta Build (Original Signing)` 工作流里执行），提交前请本地跑一遍：`python3 -m pytest app/src/test/python -q`。
- **发版装机**：本地构建安装用 `./gradlew :app:assembleRelease -x prepareSpeechRuntime --console=plain && adb install -r ...`（`-x` 必带，联网拉语音包会 502）；发版全流程见 `docs/RELEASE.md`。
- **多会话并行提交**：只提交自己改动的那部分文件，纯自己的用 `git add`；与他人共改的文件先 `git show HEAD:<path>` 核对，不得用 `git stash`（会卷走并行会话的改动）。
- **大文件不入库**：单文件上限 8 MiB、动图（GIF/WebP）6 MiB，由 `scripts/check-large-files.sh` 把关。clone 后执行一次 `git config core.hooksPath scripts/git-hooks` 启用 pre-commit 拦截；CI 的 `校验无超大文件入库` 会再兜一层。演示视频/动图请走 issue 附件 + README 链接——GitHub 会剥离仓库内相对路径的 `<video>`，只有 user-attachments 地址能内联播放，所以 mp4 放仓库并无收益。体积一旦写进历史只能靠重写全部提交哈希与已发布标签来清除，成本远高于提交前压缩。
- **单测环境**：Gradle 测试 worker 在含中文的 `GRADLE_USER_HOME` 路径下起不来（`ClassNotFoundException: GradleWorkerMain`），定向单测加 `-Dorg.gradle.jvmargs="-Xmx2048m -Dfile.encoding=GBK"`，根治办法是把 Gradle 用户目录挪到纯 ASCII 路径。
