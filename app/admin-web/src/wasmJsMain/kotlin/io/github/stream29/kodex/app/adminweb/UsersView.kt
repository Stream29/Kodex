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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.admin.contract.AdminPage
import io.github.stream29.kodex.admin.contract.AdminRoutes
import io.github.stream29.kodex.admin.contract.AdminUserDetail
import io.github.stream29.kodex.admin.contract.AdminUserStatus
import io.github.stream29.kodex.admin.contract.AdminUserSummary
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UsersView(
    api: AdminApiClient,
    initialTenantFilter: TenantId?,
    onClearInitialTenantFilter: () -> Unit,
    onFeedback: (message: String, isError: Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var tenantInput by remember { mutableStateOf(initialTenantFilter?.value.orEmpty()) }
    var appliedTenant by remember { mutableStateOf(initialTenantFilter) }
    var roleFilter by remember { mutableStateOf("") }
    var statusFilter by remember { mutableStateOf("") }
    var queryInput by remember { mutableStateOf("") }
    var appliedQuery by remember { mutableStateOf("") }
    var offset by remember { mutableIntStateOf(0) }
    var reloadTick by remember { mutableIntStateOf(0) }

    var page by remember { mutableStateOf<AdminPage<AdminUserSummary>?>(null) }
    var selectedUserId by remember { mutableStateOf<UserId?>(null) }
    var userDetail by remember { mutableStateOf<AdminUserDetail?>(null) }
    var loading by remember { mutableStateOf(false) }
    var mutating by remember { mutableStateOf(false) }

    var resetTarget by remember { mutableStateOf<AdminUserSummary?>(null) }
    var logoutTarget by remember { mutableStateOf<AdminUserSummary?>(null) }
    var roleTarget by remember { mutableStateOf<AdminUserSummary?>(null) }
    var deleteTarget by remember { mutableStateOf<AdminUserSummary?>(null) }

    LaunchedEffect(initialTenantFilter) {
        if (initialTenantFilter != null) {
            tenantInput = initialTenantFilter.value
            appliedTenant = initialTenantFilter
            offset = 0
            reloadTick++
            onClearInitialTenantFilter()
        }
    }

    LaunchedEffect(appliedTenant, roleFilter, statusFilter, appliedQuery, offset, reloadTick) {
        loading = true
        try {
            val parsedRole = when (roleFilter) {
                "owner" -> TenantRole.Owner
                "admin" -> TenantRole.Admin
                "member" -> TenantRole.Member
                else -> null
            }
            val parsedStatus = when (statusFilter) {
                "active" -> AdminUserStatus.Active
                "deleting" -> AdminUserStatus.Deleting
                else -> null
            }
            page = api.listUsers(appliedTenant, parsedRole, parsedStatus, appliedQuery, AdminRoutes.DefaultPageLimit, offset)
        } catch (failure: AdminApiException) {
            if (!failure.isUnauthenticated) onFeedback(failure.message, true)
        } finally {
            loading = false
        }
    }

    LaunchedEffect(selectedUserId, reloadTick) {
        val id = selectedUserId
        if (id == null) {
            userDetail = null
            return@LaunchedEffect
        }
        try {
            userDetail = api.getUserDetail(id)
        } catch (failure: AdminApiException) {
            if (!failure.isUnauthenticated) onFeedback(failure.message, true)
            userDetail = null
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
            title = "用户治理",
            subtitle = "跨租户检索、重置密码、强登出、角色调整与删除（均支持 409 owner_confirmation_required 二次确认）",
            actions = {
                OutlinedButton(onClick = { reloadTick++ }, enabled = !loading) { Text("刷新") }
            },
        )

        AdminCard {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = queryInput,
                    onValueChange = { queryInput = it },
                    label = { Text("搜索用户名 / 展示名 / 用户 ID") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = tenantInput,
                    onValueChange = { tenantInput = it },
                    label = { Text("按租户 ID 筛选") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = {
                    val parsedTenant = parseOptionalTenantIdInput(tenantInput).getOrElse {
                        onFeedback("租户 ID 须为 36 位小写规范 UUID。", true)
                        return@Button
                    }
                    appliedQuery = queryInput
                    appliedTenant = parsedTenant
                    offset = 0
                    reloadTick++
                }) { Text("检索") }
                TextButton(onClick = {
                    queryInput = ""
                    tenantInput = ""
                    appliedQuery = ""
                    appliedTenant = null
                    roleFilter = ""
                    statusFilter = ""
                    offset = 0
                }) { Text("清空") }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SegmentedChoiceRow(
                    options = listOf("" to "全部角色", "owner" to "Owner", "admin" to "Admin", "member" to "Member"),
                    selectedKey = roleFilter,
                    onSelect = {
                        roleFilter = it
                        offset = 0
                    },
                )
                SegmentedChoiceRow(
                    options = listOf("" to "全部状态", "active" to "活跃", "deleting" to "删除中"),
                    selectedKey = statusFilter,
                    onSelect = {
                        statusFilter = it
                        offset = 0
                    },
                )
            }
        }

        val currentPage = page
        AdminCard {
            if (currentPage == null) {
                EmptyStateText(if (loading) "正在加载用户…" else "暂无用户数据")
            } else if (currentPage.items.isEmpty()) {
                EmptyStateText("未找到匹配的用户")
            } else {
                for ((idx, user) in currentPage.items.withIndex()) {
                    if (idx > 0) HorizontalDivider()
                    val isDeleting = user.status == AdminUserStatus.Deleting
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(user.displayName, style = MaterialTheme.typography.titleSmall)
                                MonoText("@${user.username}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                StatusBadge(user.role.name, if (user.role == TenantRole.Owner) BadgeTone.Info else BadgeTone.Neutral)
                                StatusBadge(
                                    label = if (isDeleting) "删除中" else "活跃",
                                    tone = if (isDeleting) BadgeTone.Error else BadgeTone.Positive,
                                )
                            }
                            Text(
                                text = "租户：${user.tenantName} (${user.tenantId.value})" +
                                    " · 用户 ID：${user.userId.value} · 改密：${formatInstantShort(user.passwordUpdatedAt)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { selectedUserId = user.userId }) { Text("详情") }
                            OutlinedButton(onClick = { resetTarget = user }, enabled = !isDeleting) { Text("改密") }
                            OutlinedButton(onClick = { logoutTarget = user }) { Text("强登出") }
                            OutlinedButton(onClick = { roleTarget = user }, enabled = !isDeleting) { Text("改角色") }
                            TextButton(
                                onClick = { deleteTarget = user },
                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            ) { Text(if (isDeleting) "重入删除" else "删除") }
                        }
                    }
                }
                HorizontalDivider()
                PaginationBar(
                    total = currentPage.total,
                    limit = currentPage.limit,
                    offset = currentPage.offset,
                    busy = loading,
                    onPageChange = { offset = it },
                )
            }
        }

        val currentDetail = userDetail
        if (selectedUserId != null && currentDetail != null) {
            AdminCard {
                SectionHeader(
                    title = "用户详情：${currentDetail.user.displayName}",
                    subtitle = "@${currentDetail.user.username} · ${currentDetail.user.tenantName}",
                    actions = { TextButton(onClick = { selectedUserId = null }) { Text("收起") } },
                )
                HorizontalDivider()
                KeyValueRow("用户名", currentDetail.user.username, monospace = true)
                KeyValueRow("用户 ID", currentDetail.user.userId.value, monospace = true)
                KeyValueRow("租户 ID", currentDetail.user.tenantId.value, monospace = true)
                KeyValueRow("角色", currentDetail.user.role.name)
                KeyValueRow("状态", currentDetail.user.status.wireName())
                KeyValueRow("创建时间", formatInstantShort(currentDetail.user.createdAt), monospace = true)
                KeyValueRow("最近改密", formatInstantShort(currentDetail.user.passwordUpdatedAt), monospace = true)
                KeyValueRow("活跃浏览器会话", currentDetail.activeSessionCount.toString())
                KeyValueRow("活跃设备令牌", currentDetail.activeDeviceTokenCount.toString())
                KeyValueRow("活跃环境", currentDetail.activeEnvironmentCount.toString())
                if (currentDetail.tenantDeletingAt != null) {
                    KeyValueRow("所属租户围栏时间", formatInstantShort(currentDetail.tenantDeletingAt), monospace = true)
                }
            }
        }
    }

    resetTarget?.let { target ->
        ResetPasswordDialog(
            user = target,
            busy = mutating,
            onDismiss = { if (!mutating) resetTarget = null },
            onSubmit = { newPassword ->
                scope.launch {
                    mutating = true
                    try {
                        val res = api.resetUserPassword(target.userId, newPassword)
                        resetTarget = null
                        reloadTick++
                        onFeedback("已重置 @${target.username} 的密码并注销 ${res.revokedCount} 条浏览器会话。", false)
                    } catch (failure: AdminApiException) {
                        if (!failure.isUnauthenticated) onFeedback(failure.message, true)
                    } finally {
                        mutating = false
                    }
                }
            },
        )
    }

    logoutTarget?.let { target ->
        ConfirmActionDialog(
            title = "强制登出全部会话",
            description = "将注销 ${target.displayName}（@${target.username}）的全部活跃浏览器会话并广播跨副本撤销。",
            confirmLabel = "确认强登出",
            destructive = true,
            busy = mutating,
            onDismiss = { if (!mutating) logoutTarget = null },
            onConfirm = {
                scope.launch {
                    mutating = true
                    try {
                        val res = api.logoutAllUserSessions(target.userId)
                        logoutTarget = null
                        reloadTick++
                        onFeedback("已强制登出 @${target.username}（清理 ${res.revokedCount} 条会话）。", false)
                    } catch (failure: AdminApiException) {
                        if (!failure.isUnauthenticated) onFeedback(failure.message, true)
                    } finally {
                        mutating = false
                    }
                }
            },
        )
    }

    roleTarget?.let { target ->
        ChangeRoleDialog(
            user = target,
            api = api,
            onDismiss = { roleTarget = null },
            onSuccess = { updated ->
                roleTarget = null
                reloadTick++
                onFeedback("已将 @${updated.username} 角色调整为 ${updated.role.name}。", false)
            },
            onError = { msg -> onFeedback(msg, true) },
        )
    }

    deleteTarget?.let { target ->
        DeleteUserDialog(
            user = target,
            api = api,
            onDismiss = { deleteTarget = null },
            onAccepted = { message ->
                deleteTarget = null
                reloadTick++
                onFeedback(message, false)
            },
            onError = { msg -> onFeedback(msg, true) },
        )
    }
}

@Composable
private fun ResetPasswordDialog(
    user: AdminUserSummary,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    var password by remember(user.userId) { mutableStateOf("") }
    var localError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = {
            if (!busy) {
                password = ""
                onDismiss()
            }
        },
        title = { Text("重置用户密码", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                KeyValueRow("用户", "${user.displayName} (@${user.username})")
                Text(
                    "重置密码将同时强制注销该用户的全部浏览器会话并广播撤销。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("新密码（12–1024 位）") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (localError != null) {
                    Text(localError!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy,
                onClick = {
                    if (password.length !in 12..1024 || password.isBlank()) {
                        localError = "新密码长度须在 12–1024 字符之间且非纯空白。"
                        return@Button
                    }
                    val submitted = password
                    password = ""
                    localError = null
                    onSubmit(submitted)
                },
            ) { Text(if (busy) "提交中…" else "确认重置") }
        },
        dismissButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    password = ""
                    onDismiss()
                },
            ) { Text("取消") }
        },
    )
}

@Composable
private fun ChangeRoleDialog(
    user: AdminUserSummary,
    api: AdminApiClient,
    onDismiss: () -> Unit,
    onSuccess: (AdminUserSummary) -> Unit,
    onError: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var nextRoleKey by remember(user.userId) { mutableStateOf(user.role.wireName()) }
    var busy by remember { mutableStateOf(false) }
    var confirmationMessage by remember { mutableStateOf<String?>(null) }
    var confirmChecked by remember { mutableStateOf(false) }
    var requireReplaceOwner by remember { mutableStateOf(false) }
    var requireNoOwner by remember { mutableStateOf(false) }

    val selectedRole = when (nextRoleKey) {
        "owner" -> TenantRole.Owner
        "admin" -> TenantRole.Admin
        else -> TenantRole.Member
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("调整用户角色", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                KeyValueRow("用户", "${user.displayName} (@${user.username})")
                KeyValueRow("当前角色", user.role.name)
                SegmentedChoiceRow(
                    options = listOf("owner" to "Owner", "admin" to "Admin", "member" to "Member"),
                    selectedKey = nextRoleKey,
                    onSelect = {
                        nextRoleKey = it
                        confirmationMessage = null
                        confirmChecked = false
                        requireReplaceOwner = false
                        requireNoOwner = false
                    },
                )
                if (confirmationMessage != null) {
                    Text(
                        text = "需要二次确认（HTTP 409 owner_confirmation_required）：\n$confirmationMessage",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = confirmChecked, onCheckedChange = { confirmChecked = it })
                        Text(
                            text = if (requireReplaceOwner) {
                                "我确认原子降级原 Owner 为 Admin 并由该用户接任 Owner"
                            } else {
                                "我确认降级唯一活跃 Owner（租户将暂时无 Owner）"
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            val awaitingConfirm = confirmationMessage != null
            Button(
                enabled = !busy && (!awaitingConfirm || confirmChecked),
                onClick = {
                    scope.launch {
                        busy = true
                        try {
                            val updated = api.changeUserRole(
                                userId = user.userId,
                                role = selectedRole,
                                replaceExistingOwner = requireReplaceOwner && confirmChecked,
                                confirmWithoutOwner = requireNoOwner && confirmChecked,
                            )
                            onSuccess(updated)
                        } catch (failure: AdminApiException) {
                            if (failure.isOwnerConfirmationRequired) {
                                confirmationMessage = failure.message
                                confirmChecked = false
                                if (selectedRole == TenantRole.Owner) {
                                    requireReplaceOwner = true
                                    requireNoOwner = false
                                } else {
                                    requireReplaceOwner = false
                                    requireNoOwner = true
                                }
                            } else if (!failure.isUnauthenticated) {
                                onError(failure.message)
                            }
                        } finally {
                            busy = false
                        }
                    }
                },
            ) {
                Text(
                    when {
                        busy -> "提交中…"
                        awaitingConfirm -> "确认覆盖并执行"
                        else -> "保存角色"
                    },
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } },
    )
}

@Composable
private fun DeleteUserDialog(
    user: AdminUserSummary,
    api: AdminApiClient,
    onDismiss: () -> Unit,
    onAccepted: (String) -> Unit,
    onError: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var confirmationMessage by remember { mutableStateOf<String?>(null) }
    var confirmWithoutOwner by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("删除用户（两阶段围栏 202）", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "将对 ${user.displayName}（@${user.username}）发起两阶段删除围栏，吊销其会话/凭据并由 Worker 异步终删。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (confirmationMessage != null) {
                    Text(
                        text = "需要二次确认（HTTP 409 owner_confirmation_required）：\n$confirmationMessage",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = confirmWithoutOwner, onCheckedChange = { confirmWithoutOwner = it })
                        Text(
                            "我确认删除唯一活跃 Owner（租户将暂时无 Owner，后续可重发 Owner 邀请恢复）",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            val awaitingConfirm = confirmationMessage != null
            Button(
                enabled = !busy && (!awaitingConfirm || confirmWithoutOwner),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                onClick = {
                    scope.launch {
                        busy = true
                        try {
                            val accepted = api.deleteUser(user.userId, confirmWithoutOwner = awaitingConfirm && confirmWithoutOwner)
                            val note = if (accepted.alreadyDeleting) "（已在围栏中，幂等返回）" else ""
                            onAccepted(
                                "已受理用户删除（HTTP 202）$note：${accepted.targetId}，围栏时间 ${formatInstantShort(accepted.deletingAt)}。",
                            )
                        } catch (failure: AdminApiException) {
                            if (failure.isOwnerConfirmationRequired) {
                                confirmationMessage = failure.message
                                confirmWithoutOwner = false
                            } else if (!failure.isUnauthenticated) {
                                onError(failure.message)
                            }
                        } finally {
                            busy = false
                        }
                    }
                },
            ) {
                Text(
                    when {
                        busy -> "提交中…"
                        awaitingConfirm -> "确认覆盖并删除"
                        else -> "发起删除"
                    },
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } },
    )
}
