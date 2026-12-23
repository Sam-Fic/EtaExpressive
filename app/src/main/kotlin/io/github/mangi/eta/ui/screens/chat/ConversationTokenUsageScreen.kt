package io.github.mangi.eta.ui.screens.chat

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.data.repository.formatTokenCount
import io.github.mangi.eta.ui.adaptive.EtaGroupHorizontalPadding
import io.github.mangi.eta.ui.adaptive.EtaScaffoldPage
import io.github.mangi.eta.ui.adaptive.EtaSegmentedColumn
import io.github.mangi.eta.ui.adaptive.EtaSegmentedGroupSpacing
import io.github.mangi.eta.ui.adaptive.EtaSegmentedItemContainer
import io.github.mangi.eta.ui.adaptive.EtaSegmentedRow
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.model.ConversationTokenUsageUi
import io.github.mangi.eta.ui.screens.stats.formatCacheHitRate

/**
 * 当前会话的 token 用量页。
 *
 * 从顶栏溢出菜单「Token usage」跳入；数据由调用方按当前会话实时投影，所以页面留在返回栈上
 * 也会随对话继续增长。行样式与统计页的指标行一致（标签 + 尾部数值的分段行），
 * 无用量时走共享空态组件。
 */
@Composable
internal fun ConversationTokenUsageScreen(
    usage: ConversationTokenUsageUi,
    onBack: () -> Unit,
) {
    EtaScaffoldPage(
        title = stringResource(R.string.action_token_usage),
        onBack = onBack,
    ) {
        if (!usage.hasUsage) {
            // 非整页零态走分段卡片做底板（全仓空态两档约定）。
            item(key = "empty") {
                EtaSegmentedItemContainer(
                    modifier = Modifier
                        .padding(horizontal = EtaGroupHorizontalPadding)
                        .padding(bottom = EtaSegmentedGroupSpacing),
                ) {
                    ListEmptyState(
                        title = stringResource(R.string.token_usage_empty),
                    )
                }
            }
        } else {
            // 未配置会话粘滞时，0% 不能当作「缓存没生效」的证据：请求可能被网关分片到
            // 不同节点。这类 0 值显示占位，并在下方给出原因，而不是甩一个误导的 0.0%。
            val unattributedZero = usage.cachedReported && usage.cachedTokens == 0L &&
                usage.cacheKeyState == "none"
            val shardHint = usage.cacheShardSuspected && !usage.cacheAnomaly
            item(key = "usage") {
                EtaSegmentedColumn(
                    modifier = Modifier.padding(
                        start = EtaGroupHorizontalPadding,
                        end = EtaGroupHorizontalPadding,
                        bottom = EtaSegmentedGroupSpacing,
                    ),
                ) {
                    item(key = "context") {
                        // 上下文是「最近一轮请求的输入」，不是各轮累加；后者会被前缀重发放大多倍。
                        TokenUsageRow(
                            label = stringResource(R.string.token_usage_context),
                            value = formatTokenCount(usage.lastInputTokens),
                        )
                    }
                    item(key = "fresh-input") {
                        TokenUsageRow(
                            label = stringResource(R.string.stats_page_fresh_input_tokens),
                            value = formatTokenCount(usage.freshInputTokens),
                        )
                    }
                    item(key = "output") {
                        TokenUsageRow(
                            label = stringResource(R.string.stats_page_output_tokens),
                            value = formatTokenCount(usage.outputTokens),
                        )
                    }
                    item(key = "cached") {
                        TokenUsageRow(
                            label = stringResource(R.string.stats_page_cached_tokens),
                            // 未上报时不能显示 0：那会被读成「一次都没命中」。
                            value = if (usage.cachedReported && !usage.cacheAnomaly) {
                                formatTokenCount(usage.cachedTokens)
                            } else {
                                NO_VALUE
                            },
                        )
                    }
                    // 缓存写入只有 Anthropic 一类 provider 会回报；OpenAI 兼容接口永远是 0，
                    // 一行恒为 0 的指标只是噪音，没有该项时就整行不显示。
                    if (usage.cacheCreationTokens > 0) {
                        item(key = "cache-writes") {
                            TokenUsageRow(
                                label = stringResource(R.string.stats_page_cache_creation_tokens),
                                value = formatTokenCount(usage.cacheCreationTokens),
                            )
                        }
                    }
                    item(key = "cache-rate") {
                        TokenUsageRow(
                            label = stringResource(R.string.stats_model_cache_hit_rate),
                            value = formatCacheHitRate(
                                usage.cachedTokens,
                                usage.inputTokens,
                                reported = usage.cachedReported && !usage.cacheAnomaly && !unattributedZero,
                            ),
                        )
                    }
                    // 会话粘滞决定「同一会话的请求会不会落回同一份前缀缓存」；
                    // 没有它时，命中率低往往不是前缀被改写，而是请求被分片。
                    usage.cacheKeyState?.let { state ->
                        item(key = "cache-affinity") {
                            TokenUsageRow(
                                label = stringResource(R.string.token_usage_cache_affinity),
                                value = when (state) {
                                    "official" -> stringResource(R.string.token_usage_cache_affinity_official)
                                    "rule" -> stringResource(R.string.token_usage_cache_affinity_rule)
                                    else -> stringResource(R.string.token_usage_cache_affinity_none)
                                },
                            )
                        }
                    }
                    item(key = "total") {
                        TokenUsageRow(
                            label = stringResource(R.string.token_usage_total),
                            value = formatTokenCount(usage.totalTokens),
                        )
                    }
                }
            }
            // 说明放在分组下方整段展示：指标行是单行省略，长句会被截断。
            if (usage.cacheAnomaly || unattributedZero || shardHint) {
                item(key = "cache-note") {
                    Text(
                        text = when {
                            usage.cacheAnomaly -> stringResource(R.string.token_usage_cache_anomaly)
                            shardHint -> stringResource(R.string.token_usage_cache_shard_hint)
                            else -> stringResource(R.string.token_usage_cache_unattributed)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(
                            start = EtaGroupHorizontalPadding,
                            end = EtaGroupHorizontalPadding,
                            top = EtaSegmentedGroupSpacing,
                        ),
                    )
                }
            }
        }
    }
}

/** 指标缺值占位：与统计页命中率的口径一致，不拿 0 冒充「没有命中」。 */
private const val NO_VALUE = "—"

/** 标签 / 数值指标行：非交互，用分段行呈现（与统计页指标行同款）。 */
@Composable
private fun TokenUsageRow(label: String, value: String) {
    EtaSegmentedRow(
        content = { Text(text = label) },
        trailingContent = {
            Text(
                text = value,
                // 这里不用组件默认字号：本行不是列表选项，而是数据展示，
                // 数值与左侧标签属于同一层级，字号跟主标题（bodyLarge）保持一致。
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}
