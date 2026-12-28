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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.admin.contract.AdminAuditLogRecord
import io.github.stream29.kodex.admin.contract.AdminAuditOutcome
import io.github.stream29.kodex.admin.contract.AdminAuditTargetType
import io.github.stream29.kodex.admin.contract.AdminBrowserSessionRecord
import io.github.stream29.kodex.admin.contract.AdminDeviceTokenRecord
import io.github.stream29.kodex.admin.contract.AdminEnvironmentRecord
import io.github.stream29.kodex.admin.contract.AdminPage
import io.github.stream29.kodex.admin.contract.AdminRoutes
import io.github.stream29.kodex.admin.contract.AdminSystemPolicy
import io.github.stream29.kodex.admin.contract.AdminSystemStatus
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import kotlin.time.Instant
import kotlinx.coroutines.launch

@Composable
internal fun OpsAndAuditView(
    api: AdminApiClient,
    onFeedback: (message: String, isError: Boolean) -> Unit,
) {
    var subTab by remember { mutableStateOf("environments") }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SectionHeader(
            title = "环境/凭据与系统审计",
            subtitle = "跨租户环境与 Daemon、设备令牌、浏览器会话吊销，系统运行参数与全局邀请总开关，以及操作审计检索",
        )
        SegmentedChoiceRow(
            options = listOf(
                "environments" to "环境 / Daemon",
                "tokens" to "设备令牌",
                "sessions" to "浏览器会话",
                "system" to "系统状态与策略",
                "audit" to "审计日志",
            ),
            selectedKey = subTab,
            onSelect = { subTab = it },
        )
        when (subTab) {
            "environments" -> EnvironmentsSection(api, onFeedback)
            "tokens" -> DeviceTokensSection(api, onFeedback)
            "sessions" -> BrowserSessionsSection(api, onFeedback)
            "system" -> SystemPolicySection(api, onFeedback)
            else -> AuditLogsSection(api, onFeedback)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EnvironmentsSection(
    api: AdminApiClient,
    onFeedback: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var tenantInput by remember { mutableStateOf("") }
    var userInput by remember { mutableStateOf("") }
    var appliedTenant by remember { mutableStateOf<TenantId?>(null) }
    var appliedUser by remember { mutableStateOf<UserId?>(null) }
    var includeRevoked by remember { mutableStateOf(true) }
    var offset by remember { mutableIntStateOf(0) }
    var reloadTick by remember { mutableIntStateOf(0) }
    var page by remember { mutableStateOf<AdminPage<AdminEnvironmentRecord>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var mutating by remember { mutableStateOf(false) }
    var revokeTarget by remember { mutableStateOf<AdminEnvironmentRecord?>(null) }

    LaunchedEffect(appliedTenant, appliedUser, includeRevoked, offset, reloadTick) {
        loading = true
        try {
            page = api.listEnvironments(appliedTenant, appliedUser, includeRevoked, AdminRoutes.DefaultPageLimit, offset)
        } catch (failure: AdminApiException) {
            if (!failure.isUnauthenticated) onFeedback(failure.message, true)
        } finally {
            loading = false
        }
    }

    AdminCard {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = tenantInput,
                onValueChange = { tenantInput = it },
                label = { Text("租户 ID") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = userInput,
                onValueChange = { userInput = it },
                label = { Text("用户 ID") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = includeRevoked, onCheckedChange = { includeRevoked = it; offset = 0 })
                Text("包含已吊销", style = MaterialTheme.typography.bodySmall)
            }
            Button(onClick = {
                val parsedTenant = parseOptionalTenantIdInput(tenantInput).getOrElse {
                    onFeedback("租户 ID 须为 36 位小写规范 UUID。", true)
                    return@Button
                }
                val parsedUser = parseOptionalUserIdInput(userInput).getOrElse {
                    onFeedback("用户 ID 须为 36 位小写规范 UUID。", true)
                    return@Button
                }
                appliedTenant = parsedTenant
                appliedUser = parsedUser
                offset = 0
                reloadTick++
            }) { Text("筛选") }
            OutlinedButton(onClick = { reloadTick++ }, enabled = !loading) { Text("刷新") }
        }
    }

    AdminCard {
        val current = page
        if (current == null) {
            EmptyStateText(if (loading) "正在加载环境…" else "暂无环境数据")
        } else if (current.items.isEmpty()) {
            EmptyStateText("未找到匹配的环境")
        } else {
            for ((idx, env) in current.items.withIndex()) {
                if (idx > 0) HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(env.displayName, style = MaterialTheme.typography.titleSmall)
                            MonoText(env.environmentId.value, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            StatusBadge(env.ownerKind, BadgeTone.Neutral)
                            StatusBadge(env.osPlatform.name, BadgeTone.Neutral)
                            StatusBadge(
                                label = when {
                                    env.revokedAt != null -> "已吊销"
                                    env.online -> "在线"
                                    else -> "离线"
                                },
                                tone = when {
                                    env.revokedAt != null -> BadgeTone.Error
                                    env.online -> BadgeTone.Positive
                                    else -> BadgeTone.Warning
                                },
                            )
                        }
                        Text(
                            text = "主机：${env.hostname} · 租户：${env.tenantId.value} · 用户：${env.ownerUserId?.value ?: "租户级"}" +
                                " · 代次 ${env.nextConnectionGeneration} · 宿主副本：${env.ownerInstanceId ?: "—"}" +
                                " · 心跳：${formatInstantShort(env.lastHeartbeatAt)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (env.revokedAt == null) {
                        TextButton(
                            onClick = { revokeTarget = env },
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) { Text("吊销") }
                    }
                }
            }
            HorizontalDivider()
            PaginationBar(current.total, current.limit, current.offset, loading) { offset = it }
        }
    }

    revokeTarget?.let { env ->
        ConfirmActionDialog(
            title = "吊销环境 / Daemon",
            description = "将吊销环境「${env.displayName}」（${env.environmentId.value}）及绑定 Agent 令牌，" +
                "并触发跨副本 EnvironmentRevoked 立即断连（Daemon 不再退避重连）。确认继续？",
            confirmLabel = "确认吊销",
            destructive = true,
            busy = mutating,
            onDismiss = { if (!mutating) revokeTarget = null },
            onConfirm = {
                scope.launch {
                    mutating = true
                    try {
                        val res = api.revokeEnvironment(env.environmentId)
                        revokeTarget = null
                        reloadTick++
                        onFeedback("环境 ${env.environmentId.value} 已吊销（关联吊销令牌 ${res.revokedCount} 个）。", false)
                    } catch (failure: AdminApiException) {
                        if (!failure.isUnauthenticated) onFeedback(failure.message, true)
                    } finally {
                        mutating = false
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeviceTokensSection(
    api: AdminApiClient,
    onFeedback: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var tenantInput by remember { mutableStateOf("") }
    var userInput by remember { mutableStateOf("") }
    var envInput by remember { mutableStateOf("") }
    var roleFilter by remember { mutableStateOf("") }
    var appliedTenant by remember { mutableStateOf<TenantId?>(null) }
    var appliedUser by remember { mutableStateOf<UserId?>(null) }
    var appliedEnv by remember { mutableStateOf<EnvironmentId?>(null) }
    var includeRevoked by remember { mutableStateOf(true) }
    var offset by remember { mutableIntStateOf(0) }
    var reloadTick by remember { mutableIntStateOf(0) }
    var page by remember { mutableStateOf<AdminPage<AdminDeviceTokenRecord>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var mutating by remember { mutableStateOf(false) }
    var revokeTarget by remember { mutableStateOf<AdminDeviceTokenRecord?>(null) }

    LaunchedEffect(appliedTenant, appliedUser, appliedEnv, roleFilter, includeRevoked, offset, reloadTick) {
        loading = true
        try {
            val role = TokenRole.entries.firstOrNull { it.name == roleFilter }
            page = api.listDeviceTokens(appliedTenant, appliedUser, appliedEnv, role, includeRevoked, AdminRoutes.DefaultPageLimit, offset)
        } catch (failure: AdminApiException) {
            if (!failure.isUnauthenticated) onFeedback(failure.message, true)
        } finally {
            loading = false
        }
    }

    AdminCard {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(value = tenantInput, onValueChange = { tenantInput = it }, label = { Text("租户 ID") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(value = userInput, onValueChange = { userInput = it }, label = { Text("用户 ID") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(value = envInput, onValueChange = { envInput = it }, label = { Text("环境 ID") }, singleLine = true, modifier = Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = includeRevoked, onCheckedChange = { includeRevoked = it; offset = 0 })
                Text("包含已吊销", style = MaterialTheme.typography.bodySmall)
            }
            Button(onClick = {
                val parsedTenant = parseOptionalTenantIdInput(tenantInput).getOrElse {
                    onFeedback("租户 ID 须为 36 位小写规范 UUID。", true)
                    return@Button
                }
                val parsedUser = parseOptionalUserIdInput(userInput).getOrElse {
                    onFeedback("用户 ID 须为 36 位小写规范 UUID。", true)
                    return@Button
                }
                appliedTenant = parsedTenant
                appliedUser = parsedUser
                appliedEnv = envInput.trim().takeIf(String::isNotEmpty)?.let(::EnvironmentId)
                offset = 0
                reloadTick++
            }) { Text("筛选") }
            OutlinedButton(onClick = { reloadTick++ }, enabled = !loading) { Text("刷新") }
        }
        SegmentedChoiceRow(
            options = listOf("" to "全部角色") + TokenRole.entries.map { it.name to it.name },
            selectedKey = roleFilter,
            onSelect = { roleFilter = it; offset = 0 },
        )
    }

    AdminCard {
        val current = page
        if (current == null) {
            EmptyStateText(if (loading) "正在加载设备令牌…" else "暂无令牌数据")
        } else if (current.items.isEmpty()) {
            EmptyStateText("未找到匹配的设备令牌")
        } else {
            for ((idx, tok) in current.items.withIndex()) {
                if (idx > 0) HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(tok.label, style = MaterialTheme.typography.titleSmall)
                            MonoText(tok.tokenId, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            StatusBadge(tok.role.name, BadgeTone.Info)
                            StatusBadge(if (tok.revokedAt != null) "已吊销" else "有效", if (tok.revokedAt != null) BadgeTone.Error else BadgeTone.Positive)
                        }
                        Text(
                            text = "租户：${tok.tenantId?.value ?: "—"} · 用户：${tok.userId?.value ?: "—"}" +
                                " · 绑定环境：${tok.boundEnvironmentId?.value ?: "—"}" +
                                " · 最近使用：${formatInstantShort(tok.lastUsedAt)} · 到期：${formatInstantShort(tok.expiresAt)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (tok.revokedAt == null) {
                        TextButton(
                            onClick = { revokeTarget = tok },
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) { Text("吊销") }
                    }
                }
            }
            HorizontalDivider()
            PaginationBar(current.total, current.limit, current.offset, loading) { offset = it }
        }
    }

    revokeTarget?.let { tok ->
        ConfirmActionDialog(
            title = "吊销设备令牌",
            description = "将吊销令牌「${tok.label}」（${tok.tokenId}）并注销关联会话；若绑定环境，将同时唤醒相关 WS 重验。",
            confirmLabel = "确认吊销",
            destructive = true,
            busy = mutating,
            onDismiss = { if (!mutating) revokeTarget = null },
            onConfirm = {
                scope.launch {
                    mutating = true
                    try {
                        val res = api.revokeDeviceToken(tok.tokenId)
                        revokeTarget = null
                        reloadTick++
                        onFeedback("设备令牌 ${tok.tokenId} 已吊销（关联会话 ${res.revokedCount} 条）。", false)
                    } catch (failure: AdminApiException) {
                        if (!failure.isUnauthenticated) onFeedback(failure.message, true)
                    } finally {
                        mutating = false
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BrowserSessionsSection(
    api: AdminApiClient,
    onFeedback: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var tenantInput by remember { mutableStateOf("") }
    var userInput by remember { mutableStateOf("") }
    var appliedTenant by remember { mutableStateOf<TenantId?>(null) }
    var appliedUser by remember { mutableStateOf<UserId?>(null) }
    var includeRevoked by remember { mutableStateOf(false) }
    var offset by remember { mutableIntStateOf(0) }
    var reloadTick by remember { mutableIntStateOf(0) }
    var page by remember { mutableStateOf<AdminPage<AdminBrowserSessionRecord>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var mutating by remember { mutableStateOf(false) }
    var revokeTarget by remember { mutableStateOf<AdminBrowserSessionRecord?>(null) }

    LaunchedEffect(appliedTenant, appliedUser, includeRevoked, offset, reloadTick) {
        loading = true
        try {
            page = api.listBrowserSessions(appliedTenant, appliedUser, includeRevoked, AdminRoutes.DefaultPageLimit, offset)
        } catch (failure: AdminApiException) {
            if (!failure.isUnauthenticated) onFeedback(failure.message, true)
        } finally {
            loading = false
        }
    }

    AdminCard {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(value = tenantInput, onValueChange = { tenantInput = it }, label = { Text("租户 ID") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(value = userInput, onValueChange = { userInput = it }, label = { Text("用户 ID") }, singleLine = true, modifier = Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = includeRevoked, onCheckedChange = { includeRevoked = it; offset = 0 })
                Text("包含已吊销", style = MaterialTheme.typography.bodySmall)
            }
            Button(onClick = {
                val parsedTenant = parseOptionalTenantIdInput(tenantInput).getOrElse {
                    onFeedback("租户 ID 须为 36 位小写规范 UUID。", true)
                    return@Button
                }
                val parsedUser = parseOptionalUserIdInput(userInput).getOrElse {
                    onFeedback("用户 ID 须为 36 位小写规范 UUID。", true)
                    return@Button
                }
                appliedTenant = parsedTenant
                appliedUser = parsedUser
                offset = 0
                reloadTick++
            }) { Text("筛选") }
            OutlinedButton(onClick = { reloadTick++ }, enabled = !loading) { Text("刷新") }
        }
    }

    AdminCard {
        val current = page
        if (current == null) {
            EmptyStateText(if (loading) "正在加载浏览器会话…" else "暂无会话数据")
        } else if (current.items.isEmpty()) {
            EmptyStateText("未找到匹配的浏览器会话")
        } else {
            for ((idx, session) in current.items.withIndex()) {
                if (idx > 0) HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            MonoText(session.userId.value)
                            StatusBadge(session.authMethod, BadgeTone.Neutral)
                            StatusBadge(if (session.revokedAt != null) "已吊销" else "活跃", if (session.revokedAt != null) BadgeTone.Error else BadgeTone.Positive)
                        }
                        MonoText("sessionIdHash: ${session.sessionIdHash}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            text = "租户：${session.tenantId.value} · 创建：${formatInstantShort(session.createdAt)}" +
                                " · 最近活跃：${formatInstantShort(session.lastSeenAt)} · 到期：${formatInstantShort(session.expiresAt)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (session.revokedAt == null) {
                        TextButton(
                            onClick = { revokeTarget = session },
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) { Text("吊销") }
                    }
                }
            }
            HorizontalDivider()
            PaginationBar(current.total, current.limit, current.offset, loading) { offset = it }
        }
    }

    revokeTarget?.let { session ->
        ConfirmActionDialog(
            title = "吊销浏览器会话",
            description = "将按 sessionIdHash (${session.sessionIdHash}) 吊销用户 ${session.userId.value} 的单条浏览器会话并广播撤销。",
            confirmLabel = "确认吊销",
            destructive = true,
            busy = mutating,
            onDismiss = { if (!mutating) revokeTarget = null },
            onConfirm = {
                scope.launch {
                    mutating = true
                    try {
                        // Backend expects sessionIdHash as the {sessionId} path parameter.
                        val res = api.revokeBrowserSession(session.sessionIdHash)
                        revokeTarget = null
                        reloadTick++
                        onFeedback(
                            if (res.revoked) "已吊销浏览器会话 ${session.sessionIdHash}。" else "会话不存在或已吊销。",
                            !res.revoked,
                        )
                    } catch (failure: AdminApiException) {
                        if (!failure.isUnauthenticated) onFeedback(failure.message, true)
                    } finally {
                        mutating = false
                    }
                }
            },
        )
    }
}

@Composable
private fun SystemPolicySection(
    api: AdminApiClient,
    onFeedback: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<AdminSystemStatus?>(null) }
    var policy by remember { mutableStateOf<AdminSystemPolicy?>(null) }
    var reloadTick by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var pendingPolicyToggle by remember { mutableStateOf<Boolean?>(null) }
    var updatingPolicy by remember { mutableStateOf(false) }

    LaunchedEffect(reloadTick) {
        loading = true
        try {
            status = api.getSystemStatus()
            policy = api.getSystemPolicy()
        } catch (failure: AdminApiException) {
            if (!failure.isUnauthenticated) onFeedback(failure.message, true)
        } finally {
            loading = false
        }
    }

    AdminCard {
        SectionHeader(
            title = "全局邀请注册总开关",
            subtitle = "关闭后将即时拦截所有邀请注册（accept 与 pending 预检），不影响后台既有成员管理",
            actions = {
                OutlinedButton(onClick = { reloadTick++ }, enabled = !loading) { Text("刷新") }
            },
        )
        HorizontalDivider()
        val currentPolicy = policy
        if (currentPolicy == null) {
            EmptyStateText(if (loading) "正在读取全局策略…" else "暂无策略信息")
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("invitationsEnabled", style = MaterialTheme.typography.titleSmall)
                        StatusBadge(
                            if (currentPolicy.invitationsEnabled) "已开启" else "已关闭",
                            if (currentPolicy.invitationsEnabled) BadgeTone.Positive else BadgeTone.Warning,
                        )
                    }
                    Text(
                        "最近更新：${formatInstantShort(currentPolicy.updatedAt)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = currentPolicy.invitationsEnabled,
                    enabled = !updatingPolicy,
                    onCheckedChange = { next -> pendingPolicyToggle = next },
                )
            }
        }
    }

    AdminCard {
        SectionHeader(title = "后台实例只读状态", subtitle = "脱敏后的运行参数、数据库版本与实体计数")
        HorizontalDivider()
        val snap = status
        if (snap == null) {
            EmptyStateText(if (loading) "正在读取系统状态…" else "暂无系统状态")
        } else {
            KeyValueRow("版本", snap.version, monospace = true)
            KeyValueRow("监听地址", "${snap.bindHost}:${snap.bindPort}", monospace = true)
            KeyValueRow("TLS", if (snap.tlsEnabled) "已启用" else "未启用")
            KeyValueRow("显式 insecureHttp", if (snap.insecureHttp) "是" else "否")
            KeyValueRow("可信代理数", snap.trustedProxyCount.toString())
            KeyValueRow("管理会话 TTL", "${snap.sessionTtlSeconds} 秒")
            KeyValueRow("PostgreSQL", if (snap.postgresHealthy) "健康 (Schema v${snap.schemaVersion ?: "?"})" else "异常")
            KeyValueRow("Redis", if (snap.redisHealthy) "健康" else "异常")
            HorizontalDivider()
            KeyValueRow("租户数", snap.tenantCount.toString())
            KeyValueRow("活跃 / 删除中用户", "${snap.activeUserCount} / ${snap.deletingUserCount}")
            KeyValueRow("活跃设备令牌", snap.activeDeviceTokenCount.toString())
            KeyValueRow("活跃浏览器会话", snap.activeSessionCount.toString())
            KeyValueRow("待用邀请", snap.pendingInvitationCount.toString())
        }
    }

    pendingPolicyToggle?.let { nextEnabled ->
        ConfirmActionDialog(
            title = if (nextEnabled) "开启全局邀请注册" else "关闭全局邀请注册",
            description = if (nextEnabled) {
                "将全局邀请注册开关设为开启（invitationsEnabled = true），允许有效邀请链接继续注册。"
            } else {
                "将全局邀请注册开关设为关闭（invitationsEnabled = false），立即拦截所有新邀请接受请求。"
            },
            confirmLabel = if (nextEnabled) "确认开启" else "确认关闭",
            destructive = !nextEnabled,
            busy = updatingPolicy,
            onDismiss = { if (!updatingPolicy) pendingPolicyToggle = null },
            onConfirm = {
                scope.launch {
                    updatingPolicy = true
                    try {
                        val updated = api.updateSystemPolicy(nextEnabled)
                        policy = updated
                        pendingPolicyToggle = null
                        reloadTick++
                        onFeedback(
                            "全局邀请注册总开关已${if (updated.invitationsEnabled) "开启" else "关闭"}。",
                            false,
                        )
                    } catch (failure: AdminApiException) {
                        if (!failure.isUnauthenticated) onFeedback(failure.message, true)
                    } finally {
                        updatingPolicy = false
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AuditLogsSection(
    api: AdminApiClient,
    onFeedback: (String, Boolean) -> Unit,
) {
    var actionInput by remember { mutableStateOf("") }
    var targetIdInput by remember { mutableStateOf("") }
    var fromInput by remember { mutableStateOf("") }
    var toInput by remember { mutableStateOf("") }
    var targetTypeFilter by remember { mutableStateOf("") }
    var outcomeFilter by remember { mutableStateOf("") }

    var appliedAction by remember { mutableStateOf<String?>(null) }
    var appliedTargetId by remember { mutableStateOf<String?>(null) }
    var appliedFrom by remember { mutableStateOf<Instant?>(null) }
    var appliedTo by remember { mutableStateOf<Instant?>(null) }
    var offset by remember { mutableIntStateOf(0) }
    var reloadTick by remember { mutableIntStateOf(0) }
    var page by remember { mutableStateOf<AdminPage<AdminAuditLogRecord>?>(null) }
    var loading by remember { mutableStateOf(false) }

    LaunchedEffect(appliedAction, appliedTargetId, appliedFrom, appliedTo, targetTypeFilter, outcomeFilter, offset, reloadTick) {
        loading = true
        try {
            val type = AdminAuditTargetType.entries.firstOrNull { it.wireName() == targetTypeFilter }
            val outcome = AdminAuditOutcome.entries.firstOrNull { it.wireName() == outcomeFilter }
            page = api.listAuditLogs(
                from = appliedFrom,
                to = appliedTo,
                action = appliedAction,
                targetType = type,
                targetId = appliedTargetId,
                outcome = outcome,
                limit = AdminRoutes.DefaultPageLimit,
                offset = offset,
            )
        } catch (failure: AdminApiException) {
            if (!failure.isUnauthenticated) onFeedback(failure.message, true)
        } finally {
            loading = false
        }
    }

    AdminCard {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(value = actionInput, onValueChange = { actionInput = it }, label = { Text("Action（如 tenant.create）") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(value = targetIdInput, onValueChange = { targetIdInput = it }, label = { Text("Target ID") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(value = fromInput, onValueChange = { fromInput = it }, label = { Text("起始 ISO 时间") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(value = toInput, onValueChange = { toInput = it }, label = { Text("结束 ISO 时间") }, singleLine = true, modifier = Modifier.weight(1f))
            Button(onClick = {
                val parsedFrom = fromInput.trim().takeIf(String::isNotEmpty)?.let {
                    runCatching { Instant.parse(it) }.getOrElse {
                        onFeedback("起始时间格式无效，请使用 ISO-8601（例如 2026-12-27T00:00:00Z）。", true)
                        return@Button
                    }
                }
                val parsedTo = toInput.trim().takeIf(String::isNotEmpty)?.let {
                    runCatching { Instant.parse(it) }.getOrElse {
                        onFeedback("结束时间格式无效，请使用 ISO-8601（例如 2026-12-27T23:59:59Z）。", true)
                        return@Button
                    }
                }
                appliedAction = actionInput.trim().takeIf(String::isNotEmpty)
                appliedTargetId = targetIdInput.trim().takeIf(String::isNotEmpty)
                appliedFrom = parsedFrom
                appliedTo = parsedTo
                offset = 0
                reloadTick++
            }) { Text("检索") }
            OutlinedButton(onClick = { reloadTick++ }, enabled = !loading) { Text("刷新") }
        }
        SegmentedChoiceRow(
            options = listOf("" to "全部对象") + AdminAuditTargetType.entries.map { it.wireName() to it.wireName() },
            selectedKey = targetTypeFilter,
            onSelect = { targetTypeFilter = it; offset = 0 },
        )
        SegmentedChoiceRow(
            options = listOf("" to "全部结果") + AdminAuditOutcome.entries.map { it.wireName() to it.wireName() },
            selectedKey = outcomeFilter,
            onSelect = { outcomeFilter = it; offset = 0 },
        )
    }

    AdminCard {
        val current = page
        if (current == null) {
            EmptyStateText(if (loading) "正在加载审计日志…" else "暂无审计日志")
        } else if (current.items.isEmpty()) {
            EmptyStateText("未找到匹配的审计日志")
        } else {
            for ((idx, row) in current.items.withIndex()) {
                if (idx > 0) HorizontalDivider()
                val outcomeTone = when (row.outcome) {
                    AdminAuditOutcome.Succeeded -> BadgeTone.Positive
                    AdminAuditOutcome.Accepted -> BadgeTone.Info
                    AdminAuditOutcome.Rejected -> BadgeTone.Warning
                    AdminAuditOutcome.Failed -> BadgeTone.Error
                }
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            MonoText("#${row.auditId}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            MonoText(row.action)
                            StatusBadge(row.outcome.wireName(), outcomeTone)
                            StatusBadge(row.targetType.wireName(), BadgeTone.Neutral)
                            MonoText(row.targetId, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            "${formatInstantShort(row.occurredAt)} · ${row.sourceIp}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (row.detail.isNotEmpty()) {
                        MonoText(
                            text = row.detail.toString(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 4,
                        )
                    }
                }
            }
            HorizontalDivider()
            PaginationBar(current.total, current.limit, current.offset, loading) { offset = it }
        }
    }
}
