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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
    var autoRefresh by remember { mutableStateOf(true) }

    val overviewSlot = rememberAdminReadSlot<Unit, AdminRuntimeOverview>(
        initialQuery = Unit,
        key = api,
        load = { api.runtimeOverview() },
    )
    val activeTurnsSlot = rememberAdminReadSlot<Unit, List<AdminActiveTurnRecord>>(
        initialQuery = Unit,
        key = api,
        load = { api.runtimeActiveTurns() },
    )

    LaunchedEffect(overviewSlot) {
        overviewSlot.reload()
    }
    LaunchedEffect(activeTurnsSlot) {
        activeTurnsSlot.reload()
    }

    LaunchedEffect(autoRefresh, overviewSlot, activeTurnsSlot) {
        while (autoRefresh) {
            delay(10_000L)
            val overviewPhase = overviewSlot.state.phase
            if (overviewPhase !is ReadPhase.Loading && overviewPhase !is ReadPhase.Idle) {
                overviewSlot.reload()
            }
            val turnsPhase = activeTurnsSlot.state.phase
            if (turnsPhase !is ReadPhase.Loading && turnsPhase !is ReadPhase.Idle) {
                activeTurnsSlot.reload()
            }
        }
    }

    val overviewState = overviewSlot.state
    val overviewLoading = overviewState.phase is ReadPhase.Loading
    val overviewIdle = overviewState.phase is ReadPhase.Idle
    val overviewFresh = overviewState.isFresh
    val overviewRefreshing = overviewState.isRefreshing
    val overviewStaleFailed = overviewState.isStaleAfterRefreshFailure
    val overviewErrorMessage = (overviewState.phase as? ReadPhase.Failed)?.message?.ifBlank { "读取失败，请重试。" }

    val activeTurnsState = activeTurnsSlot.state
    val activeTurnsLoading = activeTurnsState.phase is ReadPhase.Loading
    val activeTurnsIdle = activeTurnsState.phase is ReadPhase.Idle
    val activeTurnsFresh = activeTurnsState.isFresh
    val activeTurnsRefreshing = activeTurnsState.isRefreshing
    val activeTurnsStaleFailed = activeTurnsState.isStaleAfterRefreshFailure
    val activeTurnsErrorMessage = (activeTurnsState.phase as? ReadPhase.Failed)?.message?.ifBlank { "读取失败，请重试。" }

    val canRefreshOverview = !overviewLoading && !overviewIdle
    val canRefreshTurns = !activeTurnsLoading && !activeTurnsIdle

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
                Button(
                    onClick = {
                        if (canRefreshOverview) overviewSlot.reload()
                        if (canRefreshTurns) activeTurnsSlot.reload()
                    },
                    enabled = canRefreshOverview || canRefreshTurns,
                ) {
                    Text(if (overviewLoading && activeTurnsLoading) "刷新中…" else "刷新")
                }
            },
        )

        val snap = overviewState.value
        if (snap == null) {
            AdminCard {
                SectionHeader(
                    title = "运行态概览",
                    subtitle = "PostgreSQL、Redis、在线环境、租户/用户统计与集群实例心跳",
                    actions = {
                        OverviewPhaseBadge(hasValue = false, phase = overviewState.phase)
                        OutlinedButton(
                            onClick = { overviewSlot.reload() },
                            enabled = canRefreshOverview,
                        ) {
                            Text(if (overviewLoading) "刷新中…" else "刷新概览")
                        }
                    },
                )
                HorizontalDivider()
                when (overviewState.phase) {
                    ReadPhase.Loading -> EmptyStateText("正在加载运行态概览…")
                    is ReadPhase.Failed -> OverviewInlineBanner(
                        message = overviewErrorMessage ?: "运行态概览读取失败，请重试。",
                        isError = true,
                        onRetry = { overviewSlot.reload() },
                    )
                    ReadPhase.Idle, ReadPhase.Ready -> EmptyStateText("暂无运行态概览数据")
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("运行态概览", style = MaterialTheme.typography.titleMedium)
                        OverviewPhaseBadge(hasValue = true, phase = overviewState.phase)
                    }
                    OutlinedButton(
                        onClick = { overviewSlot.reload() },
                        enabled = canRefreshOverview,
                    ) {
                        Text(if (overviewLoading) "刷新中…" else "刷新概览")
                    }
                }

                when {
                    overviewRefreshing -> OverviewInlineBanner(
                        message = "正在刷新运行态概览，以下数值与实例心跳为上次结果，暂非最新。",
                        isError = false,
                        onRetry = null,
                    )
                    overviewStaleFailed -> OverviewInlineBanner(
                        message = "运行态概览刷新失败，以下数值与实例心跳可能已过期（非最新结果）：${overviewErrorMessage ?: "未知错误"}",
                        isError = true,
                        onRetry = { overviewSlot.reload() },
                    )
                    !overviewFresh -> OverviewInlineBanner(
                        message = "运行态概览当前未就绪，以下数值与实例心跳可能已过期。",
                        isError = false,
                        onRetry = null,
                    )
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val schemaVersion = snap.schemaVersion
                    val hasCompleteCounts = snap.postgresHealthy &&
                        schemaVersion != null &&
                        snap.tenantCount != null &&
                        snap.deletingTenantCount != null &&
                        snap.activeUserCount != null &&
                        snap.deletingUserCount != null
                    val tenantCount = if (hasCompleteCounts) snap.tenantCount else null
                    val deletingTenantCount = if (hasCompleteCounts) snap.deletingTenantCount else null
                    val activeUserCount = if (hasCompleteCounts) snap.activeUserCount else null
                    val deletingUserCount = if (hasCompleteCounts) snap.deletingUserCount else null
                    val pgValue = when {
                        !snap.postgresHealthy -> "未连通"
                        hasCompleteCounts -> "健康"
                        else -> "状态受限"
                    }
                    val pgSubtitle = when {
                        !snap.postgresHealthy -> "结构版本与统计不可用"
                        hasCompleteCounts -> "已连通 · 结构版本 $schemaVersion"
                        schemaVersion == null -> "已连通 · 结构版本与统计不可用"
                        else -> "已连通 · 结构版本 $schemaVersion · 统计不可用"
                    }
                    val pgTone = when {
                        !overviewFresh -> BadgeTone.Neutral
                        !snap.postgresHealthy -> BadgeTone.Error
                        hasCompleteCounts -> BadgeTone.Positive
                        else -> BadgeTone.Warning
                    }
                    KpiCard(
                        label = "PostgreSQL",
                        value = pgValue,
                        subtitle = pgSubtitle,
                        tone = pgTone,
                    )
                    KpiCard(
                        label = "Redis",
                        value = if (snap.redisHealthy) "健康" else "异常",
                        subtitle = "实例心跳 ${snap.instances.size} 个",
                        tone = if (!overviewFresh) BadgeTone.Neutral else if (snap.redisHealthy) BadgeTone.Positive else BadgeTone.Error,
                    )
                    KpiCard(
                        label = "活跃 SSE 流",
                        value = snap.totalSseStreams.toString(),
                        subtitle = "全集群实时汇总",
                        tone = if (!overviewFresh) BadgeTone.Neutral else BadgeTone.Info,
                    )
                    KpiCard(
                        label = "活跃 Turn",
                        value = snap.activeTurnCount.toString(),
                        subtitle = "RedisTurnStore",
                        tone = if (!overviewFresh) BadgeTone.Neutral else if (snap.activeTurnCount > 0L) BadgeTone.Info else BadgeTone.Neutral,
                    )
                    KpiCard(
                        label = "在线环境（采样）",
                        value = "${snap.onlineEnvironmentCount} / ${snap.totalEnvironmentCount}",
                        subtitle = "近期未吊销采样 / 后端总数",
                        tone = BadgeTone.Neutral,
                    )
                    KpiCard(
                        label = "租户",
                        value = if (tenantCount != null && deletingTenantCount != null) tenantCount.toString() else "不可用",
                        subtitle = if (tenantCount != null && deletingTenantCount != null) "删除中 $deletingTenantCount" else "统计不可用",
                        tone = if (!overviewFresh || tenantCount == null || deletingTenantCount == null) {
                            BadgeTone.Neutral
                        } else if (deletingTenantCount > 0L) {
                            BadgeTone.Warning
                        } else {
                            BadgeTone.Neutral
                        },
                    )
                    KpiCard(
                        label = "活跃用户",
                        value = if (activeUserCount != null && deletingUserCount != null) activeUserCount.toString() else "不可用",
                        subtitle = if (activeUserCount != null && deletingUserCount != null) "删除中 $deletingUserCount" else "统计不可用",
                        tone = if (!overviewFresh || activeUserCount == null || deletingUserCount == null) {
                            BadgeTone.Neutral
                        } else if (deletingUserCount > 0L) {
                            BadgeTone.Warning
                        } else {
                            BadgeTone.Neutral
                        },
                    )
                }
            }

            AdminCard {
                SectionHeader(
                    title = if (overviewFresh) {
                        "集群实例心跳（${snap.instances.size}）"
                    } else {
                        "集群实例心跳（上次结果：${snap.instances.size}）"
                    },
                    subtitle = "来自 Redis TTL 30s 心跳键（10s 刷新，优雅退出时主动清除）",
                    actions = {
                        OverviewPhaseBadge(hasValue = true, phase = overviewState.phase)
                        if (overviewStaleFailed) {
                            OutlinedButton(onClick = { overviewSlot.reload() }) { Text("重试") }
                        }
                    },
                )
                HorizontalDivider()
                if (snap.instances.isEmpty()) {
                    EmptyStateText(
                        when {
                            overviewFresh -> "当前未检测到在线 api / worker / all 实例心跳"
                            overviewRefreshing -> "上次结果未检测到在线 api / worker / all 实例心跳（正在刷新，暂非最新）"
                            else -> "上次结果未检测到在线 api / worker / all 实例心跳（可能已过期）"
                        },
                    )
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
                                    StatusBadge(instance.role, if (overviewFresh) BadgeTone.Info else BadgeTone.Neutral)
                                    StatusBadge("v${instance.version}", BadgeTone.Neutral)
                                    StatusBadge(
                                        label = when {
                                            instance.draining -> "排空中"
                                            instance.ready -> "就绪"
                                            else -> "未就绪"
                                        },
                                        tone = when {
                                            !overviewFresh -> BadgeTone.Neutral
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
        }

        val activeTurns = activeTurnsState.value
        AdminCard {
            SectionHeader(
                title = when {
                    activeTurns == null -> "活跃 Agent / Turn"
                    activeTurnsFresh -> "活跃 Agent / Turn（${activeTurns.size}）"
                    else -> "活跃 Agent / Turn（上次结果：${activeTurns.size}）"
                },
                subtitle = "展示全局运行中 Turn 的租户归属与租约信息",
                actions = {
                    OverviewPhaseBadge(hasValue = activeTurns != null, phase = activeTurnsState.phase)
                    OutlinedButton(
                        onClick = { activeTurnsSlot.reload() },
                        enabled = canRefreshTurns,
                    ) { Text(if (activeTurnsLoading) "刷新中…" else "刷新列表") }
                },
            )
            HorizontalDivider()
            if (activeTurns == null) {
                when (activeTurnsState.phase) {
                    ReadPhase.Loading -> EmptyStateText("正在加载活跃 Agent / Turn…")
                    is ReadPhase.Failed -> OverviewInlineBanner(
                        message = activeTurnsErrorMessage ?: "活跃 Agent / Turn 读取失败，请重试。",
                        isError = true,
                        onRetry = { activeTurnsSlot.reload() },
                    )
                    ReadPhase.Idle, ReadPhase.Ready -> EmptyStateText("暂无活跃 Turn 数据")
                }
            } else {
                when {
                    activeTurnsRefreshing -> OverviewInlineBanner(
                        message = "正在刷新活跃 Agent / Turn，以下列表为上次结果，暂非最新。",
                        isError = false,
                        onRetry = null,
                    )
                    activeTurnsStaleFailed -> OverviewInlineBanner(
                        message = "活跃 Agent / Turn 刷新失败，以下列表可能已过期（非最新结果）：${activeTurnsErrorMessage ?: "未知错误"}",
                        isError = true,
                        onRetry = { activeTurnsSlot.reload() },
                    )
                    !activeTurnsFresh -> OverviewInlineBanner(
                        message = "活跃 Agent / Turn 当前未就绪，以下列表可能已过期。",
                        isError = false,
                        onRetry = null,
                    )
                }

                if (activeTurns.isEmpty()) {
                    EmptyStateText(
                        when {
                            activeTurnsFresh -> "当前无活跃 Turn"
                            activeTurnsRefreshing -> "上次结果无活跃 Turn（正在刷新，暂非最新）"
                            else -> "上次结果无活跃 Turn（可能已过期）"
                        },
                    )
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
                                        tone = if (!activeTurnsFresh || turn.state == "not_active") BadgeTone.Neutral else BadgeTone.Info,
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
}

@Composable
private fun OverviewPhaseBadge(
    hasValue: Boolean,
    phase: ReadPhase,
) {
    val (label, tone) = when (phase) {
        ReadPhase.Idle -> "未加载" to BadgeTone.Neutral
        ReadPhase.Loading -> if (hasValue) "刷新中（上次结果）" to BadgeTone.Warning else "加载中" to BadgeTone.Info
        ReadPhase.Ready -> if (hasValue) "已就绪" to BadgeTone.Positive else "未加载" to BadgeTone.Neutral
        is ReadPhase.Failed -> if (hasValue) "刷新失败 · 可能已过期" to BadgeTone.Error else "读取失败" to BadgeTone.Error
    }
    StatusBadge(label = label, tone = tone)
}

@Composable
private fun OverviewInlineBanner(
    message: String,
    isError: Boolean,
    onRetry: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val bg = if (isError) colors.errorContainer else colors.surfaceContainerHigh
    val fg = if (isError) colors.onErrorContainer else colors.onSurfaceVariant
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = bg,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            SelectionContainer(modifier = Modifier.weight(1f)) {
                Text(message, style = MaterialTheme.typography.bodySmall, color = fg)
            }
            if (onRetry != null) {
                TextButton(
                    onClick = onRetry,
                    colors = ButtonDefaults.textButtonColors(contentColor = fg),
                ) { Text("重试") }
            }
        }
    }
}
