---
name: self-improving-agent
description: Built-in self-improvement loop. Use to record non-trivial failures, user corrections, and reusable best practices into structured learnings.
---

# Self Improving Agent

把一次性的失败和纠正变成以后能复用的经验。只在当前步骤已经做完或已经稳定时使用，不要打断用户正在进行的操作。

## 先认清运行方式

- 运行时只自动做两件事：工具回执失败时往 `data/ERRORS.md` 追加一条，以及每轮在系统提示里附上最近若干条摘录。
- 自动条目只含工具名、错误码和报错首行，**不含工具参数**；敏感回执、同一 run 内的重复失败、`skills_*` 与 `memory_*` 的失败都不记。子代理的失败也不记。
- 自动条目的「纠正」一律是「待补充」。纠正规则、可复用做法和记忆晋升要你自己做。
- 写不进去就放弃本次记录并在回复里说明，不要声称已经记下。
- 你改不了自己的系统提示。跨会话仍然成立的规则用 `memory_write` 写进 MEMORY.md，不要写进本日志冒充「已生效」。

## 何时记录

当前步骤已经完成或稳定，并且出现下列情况之一：

1. 命令、工具或设备动作出现非平凡失败（不是一次手滑）
2. 用户纠正了你的理解、路径、规则或项目假设
3. 发现运行环境或项目约定已经过时
4. 找到能明显减少以后重试的绕行办法或做法
5. 同一个错误在同一任务或跨任务重复出现

不记：普通对话、一次性小失误、用户明确要求不要保存的内容。

## 怎么写

日志只有一份：`self-improving-agent` 的 `data/ERRORS.md`，按助手隔离，不与其他助手共享。运行时已经写进去的失败条目不用你重写；你要补的是「纠正」，以及运行时记不到的东西：用户纠正、过时约定、可复用做法、`learning` / `feature` 类型。

用 Linux 终端追加一条（`identity` 不传，用工具默认值）：

```text
terminal(action="open_and_exec", environment="linux", command="<下面这段>")
```

```sh
mkdir -p /var/minis/skills/self-improving-agent/data && cat >> /var/minis/skills/self-improving-agent/data/ERRORS.md <<'EOF'
## 2026-12-11 <一句话标题>
- 触发：<失败的工具 / 命令 / 上下文>
- 症状：<关键报错，一行>
- 纠正：<下次该怎么做，写规则不写现象>
- 类型：error | learning | feature
EOF
```

- 只有 Linux 环境里的 `/var/minis/skills/<id>/data` 挂的是这份持久数据。`run_command` 不进 Linux；`write_file` 与 `read_file` 走 Android 宿主路径，读写的不是这份数据，不要用它们读写本日志。
- 写完用 `skills_read_resource` 读回确认。读不到就说明这次没落到持久数据，按「放弃本次记录」处理。
- Linux 环境不可用（工具返回环境或权限错误）时直接放弃，不要改用别的路径硬写。

## 怎么读

每轮系统提示已经带上最近若干条摘录，不用专门去读。只有这两种情况才读完整记录：

- 摘录里出现与当前任务相关的失败，需要看完整上下文
- 用户问起以前踩过的坑或已有记录

```text
skills_read_resource(skillId="self-improving-agent", relativePath="data/ERRORS.md")
```

- 返回 `RESOURCE_NOT_FOUND` 就当作空日志，不要反复重试。
- 返回 `truncated` 时看 `totalChars`，需要完整内容就加大 `maxChars`（上限 64000）。
- 与当前任务无关的条目直接忽略，不要复述给用户。

## 晋升到记忆

只有同时满足「短、可复用、跨会话仍然成立」的经验才进记忆：用 `memory_write` 更新 MEMORY.md，`revision` 取本轮记忆上下文或最近一次 `memory_get` 给出的值，优先 `replace_section` 修正已有条目。只对当前任务有效的结论留在本日志。

## 纪律

- 每条只写具体的工具 / 命令 / 上下文和纠正后的规则，不写长篇复盘。
- 不记录密钥、Token、验证码和个人隐私。
- 日志必须是纯 UTF-8 文本；运行时在超过约 256 KiB 时会自动丢掉最旧的条目，你手动写时同样别一次塞长篇。
