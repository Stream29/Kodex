@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.adminweb

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.admin.contract.AdminActiveTurnRecord
import io.github.stream29.kodex.admin.contract.AdminRuntimeOverview
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OverviewView(
    api: AdminApiClient,
    onFeedback: (message: String, isError: Boolean) -> Unit,
) {
    var overview by remember { mutableStateOf<AdminRuntimeOverview?>(null) }
    var activeTurns by remember { mutableStateOf<List<AdminActiveTurnRecord>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var autoRefresh by remember { mutableStateOf(true) }
    var refreshTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(refreshTick) {
        loading = true
        try {
            val nextOverview = api.runtimeOverview()
            val nextTurns = api.runtimeActiveTurns()
            overview = nextOverview
            activeTurns = nextTurns
        } catch (failure: AdminApiException) {
            if (!failure.isUnauthenticated) onFeedback(failure.message, true)
        } finally {
            loading = false
        }
    }

    LaunchedEffect(autoRefresh) {
        while (autoRefresh) {
            delay(10_000L)
            if (!loading) refreshTick++
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SectionHeader(
            title = "总览与集群运行态",
            subtitle = "实时聚合 PostgreSQL、Redis 实例心跳与全局活跃 Agent/Turn 状态",
            actions = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = autoRefresh, onCheckedChange = { autoRefresh = it })
                    Text("10s 自动刷新", style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = { refreshTick++ }, enabled = !loading) {
                    Text(if (loading) "刷新中…" else "刷新")
                }
            },
        )

        val snap = overview
        if (snap == null) {
            EmptyStateText(if (loading) "正在加载运行态…" else "暂无运行态数据")
            return@Column
        }

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            KpiCard(
                label = "PostgreSQL",
                value = if (snap.postgresHealthy) "健康" else "异常",
                subtitle = "Schema v${snap.schemaVersion ?: "?"}",
                tone = if (snap.postgresHealthy) BadgeTone.Positive else BadgeTone.Error,
            )
            KpiCard(
                label = "Redis",
                value = if (snap.redisHealthy) "健康" else "异常",
                subtitle = "实例心跳 ${snap.instances.size} 个",
                tone = if (snap.redisHealthy) BadgeTone.Positive else BadgeTone.Error,
            )
            KpiCard(
                label = "活跃 SSE 流",
                value = snap.totalSseStreams.toString(),
                subtitle = "全集群实时汇总",
                tone = BadgeTone.Info,
            )
            KpiCard(
                label = "活跃 Turn",
                value = snap.activeTurnCount.toString(),
                subtitle = "RedisTurnStore",
                tone = if (snap.activeTurnCount > 0L) BadgeTone.Info else BadgeTone.Neutral,
            )
            KpiCard(
                label = "在线环境",
                value = "${snap.onlineEnvironmentCount} / ${snap.totalEnvironmentCount}",
                subtitle = "在线 / 未吊销总数",
                tone = BadgeTone.Neutral,
            )
            KpiCard(
                label = "租户",
                value = snap.tenantCount.toString(),
                subtitle = "删除中 ${snap.deletingTenantCount}",
                tone = if (snap.deletingTenantCount > 0L) BadgeTone.Warning else BadgeTone.Neutral,
            )
            KpiCard(
                label = "活跃用户",
                value = snap.activeUserCount.toString(),
                subtitle = "删除中 ${snap.deletingUserCount}",
                tone = if (snap.deletingUserCount > 0L) BadgeTone.Warning else BadgeTone.Neutral,
            )
        }

        AdminCard {
            SectionHeader(
                title = "集群实例心跳（${snap.instances.size}）",
                subtitle = "来自 Redis TTL 30s 心跳键（10s 刷新，优雅退出时主动清除）",
            )
            HorizontalDivider()
            if (snap.instances.isEmpty()) {
                EmptyStateText("当前未检测到在线 api / worker / all 实例心跳")
            } else {
                for ((idx, instance) in snap.instances.withIndex()) {
                    if (idx > 0) HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                MonoText(instance.instanceId)
                                StatusBadge(instance.role, BadgeTone.Info)
                                StatusBadge("v${instance.version}", BadgeTone.Neutral)
                                StatusBadge(
                                    label = when {
                                        instance.draining -> "排空中"
                                        instance.ready -> "就绪"
                                        else -> "未就绪"
                                    },
                                    tone = when {
                                        instance.draining -> BadgeTone.Warning
                                        instance.ready -> BadgeTone.Positive
                                        else -> BadgeTone.Error
                                    },
                                )
                            }
                            Text(
                                text = "启动：${formatInstantShort(instance.startedAt)} · 最近心跳：${formatInstantShort(instance.updatedAt)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("SSE ${instance.sseStreams}", style = MaterialTheme.typography.labelLarge)
                            Text(
                                "本地活跃 Agent ${instance.activeAgentsLocal}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        AdminCard {
            SectionHeader(
                title = "活跃 Agent / Turn（${activeTurns.size}）",
                subtitle = "展示全局运行中 Turn 的租户归属与租约信息",
                actions = {
                    OutlinedButton(onClick = { refreshTick++ }, enabled = !loading) { Text("刷新列表") }
                },
            )
            HorizontalDivider()
            if (activeTurns.isEmpty()) {
                EmptyStateText("当前无活跃 Turn")
            } else {
                for ((idx, turn) in activeTurns.withIndex()) {
                    if (idx > 0) HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                MonoText("Agent #${turn.agentId}")
                                StatusBadge(
                                    label = turn.state,
                                    tone = if (turn.state == "not_active") BadgeTone.Neutral else BadgeTone.Info,
                                )
                            }
                            Text(
                                text = "租户：${turn.tenantId?.value ?: "—"} · 用户：${turn.ownerUserId?.value ?: "—"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            MonoText(
                                text = turn.leaseId ?: "无租约",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (turn.expiresAt != null) {
                                Text(
                                    text = "到期：${formatInstantShort(turn.expiresAt)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
