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
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.admin.contract.AdminAuditLogFilter
import io.github.stream29.kodex.admin.contract.AdminAuditLogRecord
import io.github.stream29.kodex.admin.contract.AdminAuditOutcome
import io.github.stream29.kodex.admin.contract.AdminAuditTargetType
import io.github.stream29.kodex.admin.contract.AdminBrowserSessionFilter
import io.github.stream29.kodex.admin.contract.AdminBrowserSessionRecord
import io.github.stream29.kodex.admin.contract.AdminDeviceTokenFilter
import io.github.stream29.kodex.admin.contract.AdminDeviceTokenRecord
import io.github.stream29.kodex.admin.contract.AdminEnvironmentFilter
import io.github.stream29.kodex.admin.contract.AdminEnvironmentRecord
import io.github.stream29.kodex.admin.contract.AdminPage
import io.github.stream29.kodex.admin.contract.AdminPageQuery
import io.github.stream29.kodex.admin.contract.AdminPageRequest
import io.github.stream29.kodex.admin.contract.AdminRevokeResponse
import io.github.stream29.kodex.admin.contract.AdminRoutes
import io.github.stream29.kodex.admin.contract.AdminSystemPolicy
import io.github.stream29.kodex.admin.contract.AdminSystemStatus
import io.github.stream29.kodex.admin.contract.parseAdminAuditOutcomeOrNull
import io.github.stream29.kodex.admin.contract.parseAdminAuditTargetTypeOrNull
import io.github.stream29.kodex.admin.contract.parseAdminInstantOrNull
import io.github.stream29.kodex.admin.contract.parseTokenRoleOrNull
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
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

private data class PendingRevoke<Q, T>(
    val target: T,
    val sourceQuery: Q,
    val sourceGeneration: Long,
)

private fun <Q, T> isPendingRevokeFresh(
    state: ReadState<Q, AdminPage<T>>,
    pending: PendingRevoke<Q, T>,
    matchesActiveItem: (T, T) -> Boolean,
): Boolean =
    state.isFresh &&
        state.query == pending.sourceQuery &&
        state.generation == pending.sourceGeneration &&
        state.value?.items?.any { matchesActiveItem(it, pending.target) } == true

private fun <Q, T> tryOpenRevokeDialog(
    slot: ReadSlot<Q, AdminPage<T>>,
    actionsEnabled: Boolean,
    mutatingState: MutableState<Boolean>,
    revokeTargetState: MutableState<PendingRevoke<Q, T>?>,
    item: T,
    matchesActiveItem: (T, T) -> Boolean,
) {
    val liveState = slot.state
    if (
        !actionsEnabled ||
        !liveState.isFresh ||
        mutatingState.value ||
        revokeTargetState.value != null ||
        liveState.value?.items?.any { matchesActiveItem(it, item) } != true
    ) {
        return
    }
    revokeTargetState.value = PendingRevoke(
        target = item,
        sourceQuery = liveState.query,
        sourceGeneration = liveState.generation,
    )
}

private fun <Q, T> launchRevokeAction(
    scope: CoroutineScope,
    slot: ReadSlot<Q, AdminPage<T>>,
    pending: PendingRevoke<Q, T>,
    mutatingState: MutableState<Boolean>,
    revokeTargetState: MutableState<PendingRevoke<Q, T>?>,
    targetLabel: String,
    matchesActiveItem: (T, T) -> Boolean,
    invokeRevoke: suspend (T) -> AdminRevokeResponse,
    formatResult: (T, AdminRevokeResponse) -> Pair<String, Boolean>,
    onFeedback: (String, Boolean) -> Unit,
) {
    if (mutatingState.value || !scope.isActive) return
    if (!isPendingRevokeFresh(slot.state, pending, matchesActiveItem)) {
        if (revokeTargetState.value === pending) {
            revokeTargetState.value = null
        }
        onFeedback("当前列表状态已变化或已失效，已取消本次 $targetLabel 的吊销确认，请刷新核对。", true)
        return
    }
    mutatingState.value = true
    val job = scope.launch {
        try {
            val res = invokeRevoke(pending.target)
            currentCoroutineContext().ensureActive()
            if (revokeTargetState.value === pending) {
                revokeTargetState.value = null
            }
            slot.invalidateAndReload()
            val (message, isError) = formatResult(pending.target, res)
            onFeedback(message, isError)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: AdminApiException) {
            currentCoroutineContext().ensureActive()
            if (revokeTargetState.value === pending) {
                revokeTargetState.value = null
            }
            when {
                failure.isUnauthenticated -> Unit
                failure.decodeFailed -> {
                    val message = "已收到服务端响应（HTTP ${failure.status}），但 $targetLabel 吊销回执解码失败；请勿重复提交，请刷新列表核对。"
                    slot.revokeFreshness(message)
                    onFeedback(message, true)
                }
                failure.isOutcomeUnknown -> {
                    val message = "$targetLabel 吊销结果未知（${failure.message}）；请勿重复提交，请刷新列表核对。"
                    slot.revokeFreshness(message)
                    onFeedback(message, true)
                }
                failure.isNotFound -> {
                    slot.invalidateAndReload()
                    onFeedback(failure.message, true)
                }
                else -> onFeedback(failure.message, true)
            }
        } finally {
            mutatingState.value = false
        }
    }
    job.invokeOnCompletion { cause ->
        if (cause != null) {
            mutatingState.value = false
        }
    }
}

private fun matchesActiveEnvironment(row: AdminEnvironmentRecord, target: AdminEnvironmentRecord): Boolean =
    row.environmentId == target.environmentId && row.revokedAt == null

private fun matchesActiveDeviceToken(row: AdminDeviceTokenRecord, target: AdminDeviceTokenRecord): Boolean =
    row.tokenId == target.tokenId && row.revokedAt == null

private fun matchesActiveBrowserSession(row: AdminBrowserSessionRecord, target: AdminBrowserSessionRecord): Boolean =
    row.sessionIdHash == target.sessionIdHash && row.revokedAt == null

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EnvironmentsSection(
    api: AdminApiClient,
    onFeedback: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val initialQuery = remember { AdminPageQuery(filter = AdminEnvironmentFilter()) }
    var tenantInput by remember { mutableStateOf("") }
    var userInput by remember { mutableStateOf("") }
    val mutatingState = remember { mutableStateOf(false) }
    var mutating by mutatingState
    val revokeTargetState = remember {
        mutableStateOf<PendingRevoke<AdminPageQuery<AdminEnvironmentFilter>, AdminEnvironmentRecord>?>(null)
    }
    var revokeTarget by revokeTargetState

    val slot = rememberAdminReadSlot<AdminPageQuery<AdminEnvironmentFilter>, AdminPage<AdminEnvironmentRecord>>(
        initialQuery = initialQuery,
        key = api,
        load = { query ->
            val page = api.listEnvironments(
                tenantId = query.filter.tenantId,
                userId = query.filter.userId,
                includeRevoked = query.filter.includeRevoked,
                limit = query.page.limit,
                offset = query.page.offset,
            )
            requireValidAdminPageStrict(query.page, page)
        },
        onError = { _, message -> onFeedback(message, true) },
    )

    LaunchedEffect(slot) {
        slot.reload()
    }

    val readState = slot.state
    val activeQuery = readState.query
    val loading = readState.phase is ReadPhase.Loading
    val errorMessage = (readState.phase as? ReadPhase.Failed)?.message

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
                Checkbox(
                    checked = activeQuery.filter.includeRevoked,
                    onCheckedChange = { checked ->
                        val current = slot.state.query
                        slot.request(
                            current.copy(
                                filter = current.filter.copy(includeRevoked = checked),
                                page = current.page.copy(offset = 0),
                            ),
                        )
                    },
                )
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
                val current = slot.state.query
                slot.request(
                    current.copy(
                        filter = current.filter.copy(
                            tenantId = parsedTenant,
                            userId = parsedUser,
                        ),
                        page = current.page.copy(offset = 0),
                    ),
                )
            }) { Text("筛选") }
            OutlinedButton(onClick = {
                tenantInput = ""
                userInput = ""
                slot.request(AdminPageQuery(filter = AdminEnvironmentFilter()))
            }) { Text("清空") }
            OutlinedButton(
                onClick = { slot.reload() },
                enabled = !loading && readState.phase !is ReadPhase.Idle,
            ) { Text("刷新") }
        }
        Text(
            text = "当前查询：租户 ${activeQuery.filter.tenantId?.value ?: "全部"} · 用户 ${activeQuery.filter.userId?.value ?: "全部"} · " +
                "${if (activeQuery.filter.includeRevoked) "包含已吊销" else "不含已吊销"} · " +
                "每页 ${activeQuery.page.limit} · 偏移 ${activeQuery.page.offset}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    AdminCard {
        AdminPagedContent(
            requestedPage = activeQuery.page,
            page = readState.value,
            isFresh = readState.isFresh,
            loading = loading,
            errorMessage = errorMessage,
            loadingMessage = "正在加载环境…",
            emptyMessage = "未找到匹配的环境",
            onPageChange = { nextOffset ->
                if (nextOffset >= 0 && slot.state.isFresh) {
                    val current = slot.state.query
                    slot.request(current.copy(page = current.page.copy(offset = nextOffset)))
                }
            },
            onRetry = { slot.reload() },
        ) { items, actionsEnabled ->
            for ((idx, env) in items.withIndex()) {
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
                            onClick = {
                                tryOpenRevokeDialog(
                                    slot = slot,
                                    actionsEnabled = actionsEnabled,
                                    mutatingState = mutatingState,
                                    revokeTargetState = revokeTargetState,
                                    item = env,
                                    matchesActiveItem = ::matchesActiveEnvironment,
                                )
                            },
                            enabled = actionsEnabled && !mutating,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) { Text("吊销") }
                    }
                }
            }
        }
    }

    val pendingRevoke = revokeTarget
    val pendingRevokeFresh = pendingRevoke != null && isPendingRevokeFresh(
        state = readState,
        pending = pendingRevoke,
        matchesActiveItem = ::matchesActiveEnvironment,
    )
    LaunchedEffect(pendingRevoke, pendingRevokeFresh, mutating) {
        if (pendingRevoke != null && !mutating && !pendingRevokeFresh) {
            revokeTarget = null
        }
    }
    if (pendingRevoke != null && (mutating || pendingRevokeFresh)) {
        val env = pendingRevoke.target
        ConfirmActionDialog(
            title = "吊销环境 / Daemon",
            description = "将吊销环境「${env.displayName}」（${env.environmentId.value}）及绑定 Agent 令牌，" +
                "并触发跨副本 EnvironmentRevoked 立即断连（Daemon 不再退避重连）。确认继续？",
            confirmLabel = "确认吊销",
            destructive = true,
            busy = mutating,
            onDismiss = { if (!mutating) revokeTarget = null },
            onConfirm = {
                launchRevokeAction(
                    scope = scope,
                    slot = slot,
                    pending = pendingRevoke,
                    mutatingState = mutatingState,
                    revokeTargetState = revokeTargetState,
                    targetLabel = "环境 ${env.environmentId.value}",
                    matchesActiveItem = ::matchesActiveEnvironment,
                    invokeRevoke = { target -> api.revokeEnvironment(target.environmentId) },
                    formatResult = { target, res ->
                        if (res.revoked) {
                            "环境 ${target.environmentId.value} 已吊销（关联吊销令牌 ${res.revokedCount} 个）。" to false
                        } else {
                            "环境 ${target.environmentId.value} 不存在或已吊销。" to true
                        }
                    },
                    onFeedback = onFeedback,
                )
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
    val initialQuery = remember { AdminPageQuery(filter = AdminDeviceTokenFilter()) }
    var tenantInput by remember { mutableStateOf("") }
    var userInput by remember { mutableStateOf("") }
    var envInput by remember { mutableStateOf("") }
    val mutatingState = remember { mutableStateOf(false) }
    var mutating by mutatingState
    val revokeTargetState = remember {
        mutableStateOf<PendingRevoke<AdminPageQuery<AdminDeviceTokenFilter>, AdminDeviceTokenRecord>?>(null)
    }
    var revokeTarget by revokeTargetState

    val slot = rememberAdminReadSlot<AdminPageQuery<AdminDeviceTokenFilter>, AdminPage<AdminDeviceTokenRecord>>(
        initialQuery = initialQuery,
        key = api,
        load = { query ->
            val page = api.listDeviceTokens(
                tenantId = query.filter.tenantId,
                userId = query.filter.userId,
                environmentId = query.filter.environmentId,
                role = query.filter.role,
                includeRevoked = query.filter.includeRevoked,
                limit = query.page.limit,
                offset = query.page.offset,
            )
            requireValidAdminPageStrict(query.page, page)
        },
        onError = { _, message -> onFeedback(message, true) },
    )

    LaunchedEffect(slot) {
        slot.reload()
    }

    val readState = slot.state
    val activeQuery = readState.query
    val loading = readState.phase is ReadPhase.Loading
    val errorMessage = (readState.phase as? ReadPhase.Failed)?.message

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
                Checkbox(
                    checked = activeQuery.filter.includeRevoked,
                    onCheckedChange = { checked ->
                        val current = slot.state.query
                        slot.request(
                            current.copy(
                                filter = current.filter.copy(includeRevoked = checked),
                                page = current.page.copy(offset = 0),
                            ),
                        )
                    },
                )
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
                val parsedEnv = parseOptionalEnvironmentIdInput(envInput).getOrElse {
                    onFeedback("环境 ID 长度须不超过 128 字符且不能包含空字符（NUL）。", true)
                    return@Button
                }
                val current = slot.state.query
                slot.request(
                    current.copy(
                        filter = current.filter.copy(
                            tenantId = parsedTenant,
                            userId = parsedUser,
                            environmentId = parsedEnv,
                        ),
                        page = current.page.copy(offset = 0),
                    ),
                )
            }) { Text("筛选") }
            OutlinedButton(onClick = {
                tenantInput = ""
                userInput = ""
                envInput = ""
                slot.request(AdminPageQuery(filter = AdminDeviceTokenFilter()))
            }) { Text("清空") }
            OutlinedButton(
                onClick = { slot.reload() },
                enabled = !loading && readState.phase !is ReadPhase.Idle,
            ) { Text("刷新") }
        }
        SegmentedChoiceRow(
            options = listOf("" to "全部角色") + TokenRole.entries.map { it.name to it.name },
            selectedKey = activeQuery.filter.role?.name.orEmpty(),
            onSelect = { key ->
                val current = slot.state.query
                val nextRole = if (key.isEmpty()) null else parseTokenRoleOrNull(key) ?: return@SegmentedChoiceRow
                slot.request(
                    current.copy(
                        filter = current.filter.copy(role = nextRole),
                        page = current.page.copy(offset = 0),
                    ),
                )
            },
        )
        Text(
            text = "当前查询：租户 ${activeQuery.filter.tenantId?.value ?: "全部"} · 用户 ${activeQuery.filter.userId?.value ?: "全部"} · " +
                "环境 ${activeQuery.filter.environmentId?.value ?: "全部"} · 角色 ${activeQuery.filter.role?.name ?: "全部"} · " +
                "${if (activeQuery.filter.includeRevoked) "包含已吊销" else "不含已吊销"} · " +
                "每页 ${activeQuery.page.limit} · 偏移 ${activeQuery.page.offset}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    AdminCard {
        AdminPagedContent(
            requestedPage = activeQuery.page,
            page = readState.value,
            isFresh = readState.isFresh,
            loading = loading,
            errorMessage = errorMessage,
            loadingMessage = "正在加载设备令牌…",
            emptyMessage = "未找到匹配的设备令牌",
            onPageChange = { nextOffset ->
                if (nextOffset >= 0 && slot.state.isFresh) {
                    val current = slot.state.query
                    slot.request(current.copy(page = current.page.copy(offset = nextOffset)))
                }
            },
            onRetry = { slot.reload() },
        ) { items, actionsEnabled ->
            for ((idx, tok) in items.withIndex()) {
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
                            StatusBadge(if (tok.revokedAt != null) "已吊销" else "未吊销", if (tok.revokedAt != null) BadgeTone.Error else BadgeTone.Positive)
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
                            onClick = {
                                tryOpenRevokeDialog(
                                    slot = slot,
                                    actionsEnabled = actionsEnabled,
                                    mutatingState = mutatingState,
                                    revokeTargetState = revokeTargetState,
                                    item = tok,
                                    matchesActiveItem = ::matchesActiveDeviceToken,
                                )
                            },
                            enabled = actionsEnabled && !mutating,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) { Text("吊销") }
                    }
                }
            }
        }
    }

    val pendingRevoke = revokeTarget
    val pendingRevokeFresh = pendingRevoke != null && isPendingRevokeFresh(
        state = readState,
        pending = pendingRevoke,
        matchesActiveItem = ::matchesActiveDeviceToken,
    )
    LaunchedEffect(pendingRevoke, pendingRevokeFresh, mutating) {
        if (pendingRevoke != null && !mutating && !pendingRevokeFresh) {
            revokeTarget = null
        }
    }
    if (pendingRevoke != null && (mutating || pendingRevokeFresh)) {
        val tok = pendingRevoke.target
        ConfirmActionDialog(
            title = "吊销设备令牌",
            description = "将吊销令牌「${tok.label}」（${tok.tokenId}）并注销关联会话；若绑定环境，将同时唤醒相关 WS 重验。",
            confirmLabel = "确认吊销",
            destructive = true,
            busy = mutating,
            onDismiss = { if (!mutating) revokeTarget = null },
            onConfirm = {
                launchRevokeAction(
                    scope = scope,
                    slot = slot,
                    pending = pendingRevoke,
                    mutatingState = mutatingState,
                    revokeTargetState = revokeTargetState,
                    targetLabel = "设备令牌 ${tok.tokenId}",
                    matchesActiveItem = ::matchesActiveDeviceToken,
                    invokeRevoke = { target -> api.revokeDeviceToken(target.tokenId) },
                    formatResult = { target, res ->
                        if (res.revoked) {
                            "设备令牌 ${target.tokenId} 已吊销（关联会话 ${res.revokedCount} 条）。" to false
                        } else {
                            "设备令牌 ${target.tokenId} 不存在或已吊销。" to true
                        }
                    },
                    onFeedback = onFeedback,
                )
            },
        )
    }
}

private fun parseOptionalEnvironmentIdInput(raw: String): Result<EnvironmentId?> {
    val value = raw.trim()
    if (value.isEmpty()) return Result.success(null)
    if ('\u0000' in value) {
        return Result.failure(IllegalArgumentException("EnvironmentId must not contain NUL characters"))
    }
    return runCatching { EnvironmentId(value) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BrowserSessionsSection(
    api: AdminApiClient,
    onFeedback: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val initialQuery = remember { AdminPageQuery(filter = AdminBrowserSessionFilter()) }
    var tenantInput by remember { mutableStateOf("") }
    var userInput by remember { mutableStateOf("") }
    val mutatingState = remember { mutableStateOf(false) }
    var mutating by mutatingState
    val revokeTargetState = remember {
        mutableStateOf<PendingRevoke<AdminPageQuery<AdminBrowserSessionFilter>, AdminBrowserSessionRecord>?>(null)
    }
    var revokeTarget by revokeTargetState

    val slot = rememberAdminReadSlot<AdminPageQuery<AdminBrowserSessionFilter>, AdminPage<AdminBrowserSessionRecord>>(
        initialQuery = initialQuery,
        key = api,
        load = { query ->
            val page = api.listBrowserSessions(
                tenantId = query.filter.tenantId,
                userId = query.filter.userId,
                includeRevoked = query.filter.includeRevoked,
                limit = query.page.limit,
                offset = query.page.offset,
            )
            requireValidAdminPageStrict(query.page, page)
        },
        onError = { _, message -> onFeedback(message, true) },
    )

    LaunchedEffect(slot) {
        slot.reload()
    }

    val readState = slot.state
    val activeQuery = readState.query
    val loading = readState.phase is ReadPhase.Loading
    val errorMessage = (readState.phase as? ReadPhase.Failed)?.message

    AdminCard {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(value = tenantInput, onValueChange = { tenantInput = it }, label = { Text("租户 ID") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(value = userInput, onValueChange = { userInput = it }, label = { Text("用户 ID") }, singleLine = true, modifier = Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = activeQuery.filter.includeRevoked,
                    onCheckedChange = { checked ->
                        val current = slot.state.query
                        slot.request(
                            current.copy(
                                filter = current.filter.copy(includeRevoked = checked),
                                page = current.page.copy(offset = 0),
                            ),
                        )
                    },
                )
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
                val current = slot.state.query
                slot.request(
                    current.copy(
                        filter = current.filter.copy(
                            tenantId = parsedTenant,
                            userId = parsedUser,
                        ),
                        page = current.page.copy(offset = 0),
                    ),
                )
            }) { Text("筛选") }
            OutlinedButton(onClick = {
                tenantInput = ""
                userInput = ""
                slot.request(AdminPageQuery(filter = AdminBrowserSessionFilter()))
            }) { Text("清空") }
            OutlinedButton(
                onClick = { slot.reload() },
                enabled = !loading && readState.phase !is ReadPhase.Idle,
            ) { Text("刷新") }
        }
        Text(
            text = "当前查询：租户 ${activeQuery.filter.tenantId?.value ?: "全部"} · 用户 ${activeQuery.filter.userId?.value ?: "全部"} · " +
                "${if (activeQuery.filter.includeRevoked) "包含已吊销" else "不含已吊销"} · " +
                "每页 ${activeQuery.page.limit} · 偏移 ${activeQuery.page.offset}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    AdminCard {
        AdminPagedContent(
            requestedPage = activeQuery.page,
            page = readState.value,
            isFresh = readState.isFresh,
            loading = loading,
            errorMessage = errorMessage,
            loadingMessage = "正在加载浏览器会话…",
            emptyMessage = "未找到匹配的浏览器会话",
            onPageChange = { nextOffset ->
                if (nextOffset >= 0 && slot.state.isFresh) {
                    val current = slot.state.query
                    slot.request(current.copy(page = current.page.copy(offset = nextOffset)))
                }
            },
            onRetry = { slot.reload() },
        ) { items, actionsEnabled ->
            for ((idx, session) in items.withIndex()) {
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
                            StatusBadge(if (session.revokedAt != null) "已吊销" else "未吊销", if (session.revokedAt != null) BadgeTone.Error else BadgeTone.Positive)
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
                            onClick = {
                                tryOpenRevokeDialog(
                                    slot = slot,
                                    actionsEnabled = actionsEnabled,
                                    mutatingState = mutatingState,
                                    revokeTargetState = revokeTargetState,
                                    item = session,
                                    matchesActiveItem = ::matchesActiveBrowserSession,
                                )
                            },
                            enabled = actionsEnabled && !mutating,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) { Text("吊销") }
                    }
                }
            }
        }
    }

    val pendingRevoke = revokeTarget
    val pendingRevokeFresh = pendingRevoke != null && isPendingRevokeFresh(
        state = readState,
        pending = pendingRevoke,
        matchesActiveItem = ::matchesActiveBrowserSession,
    )
    LaunchedEffect(pendingRevoke, pendingRevokeFresh, mutating) {
        if (pendingRevoke != null && !mutating && !pendingRevokeFresh) {
            revokeTarget = null
        }
    }
    if (pendingRevoke != null && (mutating || pendingRevokeFresh)) {
        val session = pendingRevoke.target
        ConfirmActionDialog(
            title = "吊销浏览器会话",
            description = "将按 sessionIdHash (${session.sessionIdHash}) 吊销用户 ${session.userId.value} 的单条浏览器会话并广播撤销。",
            confirmLabel = "确认吊销",
            destructive = true,
            busy = mutating,
            onDismiss = { if (!mutating) revokeTarget = null },
            onConfirm = {
                // Backend expects sessionIdHash as the {sessionId} path parameter.
                launchRevokeAction(
                    scope = scope,
                    slot = slot,
                    pending = pendingRevoke,
                    mutatingState = mutatingState,
                    revokeTargetState = revokeTargetState,
                    targetLabel = "浏览器会话 ${session.sessionIdHash}",
                    matchesActiveItem = ::matchesActiveBrowserSession,
                    invokeRevoke = { target -> api.revokeBrowserSession(target.sessionIdHash) },
                    formatResult = { target, res ->
                        if (res.revoked) {
                            "已吊销浏览器会话 ${target.sessionIdHash}。" to false
                        } else {
                            "会话不存在或已吊销。" to true
                        }
                    },
                    onFeedback = onFeedback,
                )
            },
        )
    }
}

private data class PendingPolicyToggle(
    val nextEnabled: Boolean,
    val sourceGeneration: Long,
)

@Composable
private fun SystemPolicySection(
    api: AdminApiClient,
    onFeedback: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val policyMutatingState = remember(api) { mutableStateOf(false) }
    val pendingPolicyToggleState = remember(api) { mutableStateOf<PendingPolicyToggle?>(null) }
    val updatingPolicy = policyMutatingState.value
    val pendingPolicyToggle = pendingPolicyToggleState.value

    val statusSlot = rememberAdminReadSlot<Unit, AdminSystemStatus>(
        initialQuery = Unit,
        key = api,
        load = { api.getSystemStatus() },
        onError = { _, message -> onFeedback("系统状态读取失败：$message", true) },
    )
    // GET/PUT 互斥：写入期间阻止 policy GET 发起或发布；updatedAt 仅作展示，不作 CAS 版本。
    val policySlot = rememberAdminReadSlot<Unit, AdminSystemPolicy>(
        initialQuery = Unit,
        key = api,
        load = {
            if (policyMutatingState.value) {
                throw CancellationException("策略写入进行中，已暂停并发读取。")
            }
            val loaded = api.getSystemPolicy()
            if (policyMutatingState.value) {
                throw CancellationException("策略写入进行中，忽略并发读取结果。")
            }
            loaded
        },
        onError = { _, message -> onFeedback("全局策略读取失败：$message", true) },
    )

    LaunchedEffect(statusSlot) {
        statusSlot.reload()
    }
    LaunchedEffect(policySlot) {
        policySlot.reload()
    }

    val statusState = statusSlot.state
    val statusLoading = statusState.phase is ReadPhase.Loading
    val statusErrorMessage = (statusState.phase as? ReadPhase.Failed)?.message

    val policyState = policySlot.state
    val policyLoading = policyState.phase is ReadPhase.Loading
    val policyErrorMessage = (policyState.phase as? ReadPhase.Failed)?.message

    fun reloadPolicy() {
        if (policyMutatingState.value) return
        val current = policySlot.state
        if (current.phase is ReadPhase.Loading || current.phase is ReadPhase.Idle) return
        policySlot.reload()
    }

    fun reloadStatus() {
        val current = statusSlot.state
        if (current.phase is ReadPhase.Loading || current.phase is ReadPhase.Idle) return
        statusSlot.reload()
    }

    AdminCard {
        SectionHeader(
            title = "全局邀请注册总开关",
            subtitle = "关闭后将即时拦截所有邀请注册（accept 与 pending 预检），不影响后台既有成员管理",
            actions = {
                OutlinedButton(
                    onClick = { reloadPolicy() },
                    enabled = !updatingPolicy && !policyLoading && policyState.phase !is ReadPhase.Idle,
                ) { Text("刷新") }
            },
        )
        HorizontalDivider()
        val currentPolicy = policyState.value
        if (currentPolicy == null) {
            when (policyState.phase) {
                is ReadPhase.Loading -> EmptyStateText("正在读取全局策略…")
                is ReadPhase.Failed -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = policyErrorMessage ?: "全局策略读取失败。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        OutlinedButton(
                            onClick = { reloadPolicy() },
                            enabled = !updatingPolicy,
                        ) { Text("重试") }
                    }
                }
                else -> EmptyStateText("暂无策略信息")
            }
        } else {
            if (updatingPolicy) {
                Text(
                    text = "正在提交策略变更，已暂停并发读取与重复提交…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (policyState.isRefreshing) {
                Text(
                    text = "正在刷新全局策略，操作已暂时禁用…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (policyState.isStaleAfterRefreshFailure) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "当前策略可能已过期：${policyErrorMessage.orEmpty()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = { reloadPolicy() },
                        enabled = !updatingPolicy,
                    ) { Text("刷新核对") }
                }
            }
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
                    enabled = policyState.isFresh && !updatingPolicy,
                    onCheckedChange = { next ->
                        if (policyMutatingState.value) return@Switch
                        val current = policySlot.state
                        if (!current.isFresh || current.value?.invitationsEnabled == next) return@Switch
                        pendingPolicyToggleState.value = PendingPolicyToggle(
                            nextEnabled = next,
                            sourceGeneration = current.generation,
                        )
                    },
                )
            }
        }
    }

    AdminCard {
        SectionHeader(
            title = "后台实例只读状态",
            subtitle = "脱敏后的运行参数、软件版本、数据库结构版本与实体计数",
            actions = {
                OutlinedButton(
                    onClick = { reloadStatus() },
                    enabled = !statusLoading && statusState.phase !is ReadPhase.Idle,
                ) { Text("刷新") }
            },
        )
        HorizontalDivider()
        val snap = statusState.value
        if (snap == null) {
            when (statusState.phase) {
                is ReadPhase.Loading -> EmptyStateText("正在读取系统状态…")
                is ReadPhase.Failed -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = statusErrorMessage ?: "系统状态读取失败。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        OutlinedButton(
                            onClick = { reloadStatus() },
                            enabled = !statusLoading,
                        ) { Text("重试") }
                    }
                }
                else -> EmptyStateText("暂无系统状态")
            }
        } else {
            if (statusState.isRefreshing) {
                Text(
                    text = "正在刷新系统状态…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (statusState.isStaleAfterRefreshFailure) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "当前系统状态可能已过期：${statusErrorMessage.orEmpty()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = { reloadStatus() },
                        enabled = !statusLoading,
                    ) { Text("重试") }
                }
            }
            val schemaVersion = snap.schemaVersion
            val hasCompleteCounts = snap.postgresHealthy &&
                schemaVersion != null &&
                snap.invitationsEnabled != null &&
                snap.tenantCount != null &&
                snap.activeUserCount != null &&
                snap.deletingUserCount != null &&
                snap.activeDeviceTokenCount != null &&
                snap.activeSessionCount != null &&
                snap.pendingInvitationCount != null
            val pgStatusText = when {
                !snap.postgresHealthy -> "未连通"
                schemaVersion == null -> "已连通（结构版本与统计不可用）"
                !hasCompleteCounts -> "已连通（统计不可用）"
                else -> "已连通（健康）"
            }
            val schemaVersionText = when {
                !snap.postgresHealthy -> "不可用（数据库未连通）"
                schemaVersion != null -> schemaVersion
                else -> "不可用"
            }
            val countsStatusText = when {
                !snap.postgresHealthy -> "不可用（数据库未连通）"
                hasCompleteCounts -> "可用"
                schemaVersion == null -> "不可用（结构版本未通过核验或不可用）"
                else -> "不可用"
            }
            KeyValueRow("软件版本", snap.version, monospace = true)
            KeyValueRow("数据库结构版本", schemaVersionText, monospace = snap.postgresHealthy && schemaVersion != null)
            KeyValueRow("监听地址", "${snap.bindHost}:${snap.bindPort}", monospace = true)
            KeyValueRow("TLS", if (snap.tlsEnabled) "已启用" else "未启用")
            KeyValueRow("显式 insecureHttp", if (snap.insecureHttp) "是" else "否")
            KeyValueRow("可信代理数", snap.trustedProxyCount.toString())
            KeyValueRow("管理会话 TTL", "${snap.sessionTtlSeconds} 秒")
            KeyValueRow("PostgreSQL", pgStatusText)
            KeyValueRow("Redis", if (snap.redisHealthy) "健康" else "异常")
            HorizontalDivider()
            val tenantCount = if (hasCompleteCounts) snap.tenantCount else null
            val activeUserCount = if (hasCompleteCounts) snap.activeUserCount else null
            val deletingUserCount = if (hasCompleteCounts) snap.deletingUserCount else null
            val activeDeviceTokenCount = if (hasCompleteCounts) snap.activeDeviceTokenCount else null
            val activeSessionCount = if (hasCompleteCounts) snap.activeSessionCount else null
            val pendingInvitationCount = if (hasCompleteCounts) snap.pendingInvitationCount else null
            val userCountsText = if (activeUserCount != null && deletingUserCount != null) {
                "$activeUserCount / $deletingUserCount"
            } else {
                "不可用"
            }
            KeyValueRow("实体统计状态", countsStatusText)
            KeyValueRow("租户数", tenantCount?.toString() ?: "不可用")
            KeyValueRow("活跃 / 删除中用户", userCountsText)
            KeyValueRow("活跃设备令牌", activeDeviceTokenCount?.toString() ?: "不可用")
            KeyValueRow("活跃浏览器会话", activeSessionCount?.toString() ?: "不可用")
            KeyValueRow("待用邀请", pendingInvitationCount?.toString() ?: "不可用")
        }
    }

    pendingPolicyToggle?.let { pending ->
        val nextEnabled = pending.nextEnabled
        val sourceStillFresh = policyState.isFresh &&
            policyState.generation == pending.sourceGeneration &&
            policyState.value?.invitationsEnabled != nextEnabled
        val description = buildString {
            if (nextEnabled) {
                append("将全局邀请注册开关设为开启（invitationsEnabled = true），允许有效邀请链接继续注册。")
            } else {
                append("将全局邀请注册开关设为关闭（invitationsEnabled = false），立即拦截所有新邀请接受请求。")
            }
            if (!sourceStillFresh && !updatingPolicy) {
                append("\n\n当前策略状态已变化、正在刷新或已失效，已禁止直接提交；请关闭弹窗并刷新核对后再操作。")
            }
        }
        AlertDialog(
            onDismissRequest = { if (!policyMutatingState.value) pendingPolicyToggleState.value = null },
            title = {
                Text(
                    if (nextEnabled) "开启全局邀请注册" else "关闭全局邀请注册",
                    style = MaterialTheme.typography.titleLarge,
                )
            },
            text = {
                Text(
                    description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    enabled = !updatingPolicy && sourceStillFresh,
                    colors = if (!nextEnabled) {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                    onClick = {
                        // 同步复核忙态与来源新鲜权，并在 launch 前同步置忙防双击重入。
                        if (policyMutatingState.value) return@Button
                        if (pendingPolicyToggleState.value != pending) return@Button
                        val current = policySlot.state
                        if (!current.isFresh || current.generation != pending.sourceGeneration) {
                            pendingPolicyToggleState.value = null
                            onFeedback("当前策略状态已变化、正在刷新或已失效，已取消提交；请刷新核对后再操作。", true)
                            return@Button
                        }
                        if (current.value?.invitationsEnabled == nextEnabled) {
                            pendingPolicyToggleState.value = null
                            onFeedback("全局邀请注册总开关已处于目标状态，无需重复提交。", false)
                            return@Button
                        }
                        policyMutatingState.value = true
                        scope.launch {
                            try {
                                val updated = api.updateSystemPolicy(nextEnabled)
                                policySlot.adopt(Unit, updated)
                                if (pendingPolicyToggleState.value == pending) {
                                    pendingPolicyToggleState.value = null
                                }
                                // 策略槽已接纳 PUT 权威返回值；仅按需刷新独立状态槽。
                                statusSlot.reload()
                                onFeedback(
                                    "全局邀请注册总开关已${if (updated.invitationsEnabled) "开启" else "关闭"}。",
                                    false,
                                )
                            } catch (failure: CancellationException) {
                                throw failure
                            } catch (failure: AdminApiException) {
                                if (pendingPolicyToggleState.value == pending) {
                                    pendingPolicyToggleState.value = null
                                }
                                when {
                                    failure.isUnauthenticated -> Unit
                                    failure.decodeFailed -> {
                                        val message = "已收到策略更新响应（HTTP ${failure.status}），但响应体解码失败，实际状态需刷新核对；请勿直接重复提交。"
                                        policySlot.revokeFreshness(message)
                                        statusSlot.revokeFreshness("策略更新响应解码失败，状态可能已变更，请刷新核对。")
                                        onFeedback(message, true)
                                    }
                                    failure.isOutcomeUnknown || failure.status !in 400..499 -> {
                                        val message = "${failure.message}（写入结果未知，请勿自动或直接重试提交；请刷新核对实际状态。）"
                                        policySlot.revokeFreshness(message)
                                        statusSlot.revokeFreshness("策略更新结果未知，状态可能已变更，请刷新核对。")
                                        onFeedback(message, true)
                                    }
                                    else -> {
                                        onFeedback("策略更新被拒绝：${failure.message}", true)
                                    }
                                }
                            } catch (failure: Exception) {
                                if (pendingPolicyToggleState.value == pending) {
                                    pendingPolicyToggleState.value = null
                                }
                                val message = "策略更新发生异常（${failure.message ?: "请检查"}），写入结果未知，请刷新核对且勿直接重复提交。"
                                policySlot.revokeFreshness(message)
                                statusSlot.revokeFreshness("策略更新结果未知，状态可能已变更，请刷新核对。")
                                onFeedback(message, true)
                            } finally {
                                policyMutatingState.value = false
                            }
                        }
                    },
                ) {
                    Text(
                        if (updatingPolicy) "处理中…" else if (nextEnabled) "确认开启" else "确认关闭",
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { if (!policyMutatingState.value) pendingPolicyToggleState.value = null },
                    enabled = !updatingPolicy,
                ) { Text("取消") }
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
    val initialQuery = remember { AdminPageQuery(filter = AdminAuditLogFilter()) }
    var actionInput by remember { mutableStateOf("") }
    var targetIdInput by remember { mutableStateOf("") }
    var fromInput by remember { mutableStateOf("") }
    var toInput by remember { mutableStateOf("") }

    val slot = rememberAdminReadSlot<AdminPageQuery<AdminAuditLogFilter>, AdminPage<AdminAuditLogRecord>>(
        initialQuery = initialQuery,
        key = api,
        load = { query ->
            val page = api.listAuditLogs(
                from = query.filter.from,
                to = query.filter.to,
                action = query.filter.action,
                targetType = query.filter.targetType,
                targetId = query.filter.targetId,
                outcome = query.filter.outcome,
                limit = query.page.limit,
                offset = query.page.offset,
            )
            requireValidAdminPageStrict(query.page, page)
        },
        onError = { _, message -> onFeedback(message, true) },
    )

    LaunchedEffect(slot) {
        slot.reload()
    }

    val readState = slot.state
    val activeQuery = readState.query
    val loading = readState.phase is ReadPhase.Loading
    val errorMessage = (readState.phase as? ReadPhase.Failed)?.message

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
                val parsedAction = actionInput.trim().takeIf(String::isNotEmpty)
                if (parsedAction != null && '\u0000' in parsedAction) {
                    onFeedback("Action 不能包含 NUL 字符。", true)
                    return@Button
                }
                val parsedTargetId = targetIdInput.trim().takeIf(String::isNotEmpty)
                if (parsedTargetId != null && '\u0000' in parsedTargetId) {
                    onFeedback("Target ID 不能包含 NUL 字符。", true)
                    return@Button
                }
                val parsedFrom = fromInput.trim().takeIf(String::isNotEmpty)?.let { raw ->
                    parseAdminInstantOrNull(raw) ?: run {
                        onFeedback("起始时间格式无效，请使用 ISO-8601（例如 2026-12-27T00:00:00Z）。", true)
                        return@Button
                    }
                }
                val parsedTo = toInput.trim().takeIf(String::isNotEmpty)?.let { raw ->
                    parseAdminInstantOrNull(raw) ?: run {
                        onFeedback("结束时间格式无效，请使用 ISO-8601（例如 2026-12-27T23:59:59Z）。", true)
                        return@Button
                    }
                }
                if (parsedFrom != null && parsedTo != null && parsedFrom > parsedTo) {
                    onFeedback("起始时间不能晚于结束时间。", true)
                    return@Button
                }
                val current = slot.state.query
                slot.request(
                    AdminPageQuery(
                        filter = current.filter.copy(
                            from = parsedFrom,
                            to = parsedTo,
                            action = parsedAction,
                            targetId = parsedTargetId,
                        ),
                        page = AdminPageRequest(limit = current.page.limit, offset = 0),
                    ),
                )
            }) { Text("检索") }
            OutlinedButton(onClick = {
                actionInput = ""
                targetIdInput = ""
                fromInput = ""
                toInput = ""
                slot.request(
                    AdminPageQuery(
                        filter = AdminAuditLogFilter(),
                        page = AdminPageRequest(limit = AdminRoutes.DefaultPageLimit, offset = 0),
                    ),
                )
            }) { Text("清空") }
            OutlinedButton(
                onClick = { slot.reload() },
                enabled = !loading && readState.phase !is ReadPhase.Idle,
            ) { Text("刷新") }
        }
        SegmentedChoiceRow(
            options = listOf("" to "全部对象") + AdminAuditTargetType.entries.map { it.wireName() to it.wireName() },
            selectedKey = activeQuery.filter.targetType?.wireName().orEmpty(),
            onSelect = { key ->
                val nextTargetType = if (key.isEmpty()) {
                    null
                } else {
                    parseAdminAuditTargetTypeOrNull(key) ?: return@SegmentedChoiceRow
                }
                val current = slot.state.query
                slot.request(
                    current.copy(
                        filter = current.filter.copy(targetType = nextTargetType),
                        page = AdminPageRequest(limit = current.page.limit, offset = 0),
                    ),
                )
            },
        )
        SegmentedChoiceRow(
            options = listOf("" to "全部结果") + AdminAuditOutcome.entries.map { it.wireName() to it.wireName() },
            selectedKey = activeQuery.filter.outcome?.wireName().orEmpty(),
            onSelect = { key ->
                val nextOutcome = if (key.isEmpty()) {
                    null
                } else {
                    parseAdminAuditOutcomeOrNull(key) ?: return@SegmentedChoiceRow
                }
                val current = slot.state.query
                slot.request(
                    current.copy(
                        filter = current.filter.copy(outcome = nextOutcome),
                        page = AdminPageRequest(limit = current.page.limit, offset = 0),
                    ),
                )
            },
        )
        Text(
            text = "当前查询：Action ${activeQuery.filter.action ?: "全部"} · " +
                "对象 ${activeQuery.filter.targetType?.wireName() ?: "全部"} · " +
                "Target ID ${activeQuery.filter.targetId ?: "全部"} · " +
                "结果 ${activeQuery.filter.outcome?.wireName() ?: "全部"} · " +
                "起始 ${formatInstantShort(activeQuery.filter.from)} · " +
                "结束 ${formatInstantShort(activeQuery.filter.to)} · " +
                "每页 ${activeQuery.page.limit} · 偏移 ${activeQuery.page.offset}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    AdminCard {
        AdminPagedContent(
            requestedPage = activeQuery.page,
            page = readState.value,
            isFresh = readState.isFresh,
            loading = loading,
            errorMessage = errorMessage,
            loadingMessage = "正在加载审计日志…",
            emptyMessage = "未找到匹配的审计日志",
            onPageChange = { nextOffset ->
                if (nextOffset >= 0 && slot.state.isFresh) {
                    val current = slot.state.query
                    slot.request(current.copy(page = AdminPageRequest(limit = current.page.limit, offset = nextOffset)))
                }
            },
            onRetry = { slot.reload() },
        ) { items, _ ->
            for ((idx, row) in items.withIndex()) {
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
        }
    }
}
