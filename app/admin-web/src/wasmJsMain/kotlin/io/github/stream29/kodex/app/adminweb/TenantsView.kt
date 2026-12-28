@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.adminweb

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import io.github.stream29.kodex.admin.contract.AdminCreateTenantMode
import io.github.stream29.kodex.admin.contract.AdminCreateTenantRequest
import io.github.stream29.kodex.admin.contract.AdminIssuedInvitation
import io.github.stream29.kodex.admin.contract.AdminPage
import io.github.stream29.kodex.admin.contract.AdminRoutes
import io.github.stream29.kodex.admin.contract.AdminTenantDetail
import io.github.stream29.kodex.admin.contract.AdminTenantSummary
import io.github.stream29.kodex.admin.contract.AdminUserStatus
import io.github.stream29.kodex.admin.contract.canIssueAdminOwnerInvite
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.rpc.models.LoginIdentity
import io.github.stream29.kodex.rpc.models.normalizeDisplayName
import io.github.stream29.kodex.rpc.models.parseLoginIdentity
import kotlinx.coroutines.launch

@Composable
internal fun TenantsView(
    api: AdminApiClient,
    onFeedback: (message: String, isError: Boolean) -> Unit,
    onOpenTenantUsers: (TenantId) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var appliedQuery by remember { mutableStateOf("") }
    var includeDeleting by remember { mutableStateOf(true) }
    var offset by remember { mutableIntStateOf(0) }
    var reloadTick by remember { mutableIntStateOf(0) }
    var page by remember { mutableStateOf<AdminPage<AdminTenantSummary>?>(null) }
    var selectedId by remember { mutableStateOf<TenantId?>(null) }
    var detail by remember { mutableStateOf<AdminTenantDetail?>(null) }
    var loading by remember { mutableStateOf(false) }
    var detailLoading by remember { mutableStateOf(false) }
    var mutating by remember { mutableStateOf(false) }

    var showCreateDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<AdminTenantSummary?>(null) }
    var deleteTarget by remember { mutableStateOf<AdminTenantSummary?>(null) }
    var inviteTarget by remember { mutableStateOf<AdminTenantSummary?>(null) }
    var revokeInviteTarget by remember { mutableStateOf<Pair<TenantId, String>?>(null) }
    var oneTimeInvitation by remember { mutableStateOf<Pair<String, AdminIssuedInvitation>?>(null) }

    LaunchedEffect(appliedQuery, includeDeleting, offset, reloadTick) {
        loading = true
        try {
            page = api.listTenants(appliedQuery, includeDeleting, AdminRoutes.DefaultPageLimit, offset)
        } catch (failure: AdminApiException) {
            if (!failure.isUnauthenticated) onFeedback(failure.message, true)
        } finally {
            loading = false
        }
    }

    LaunchedEffect(selectedId, reloadTick) {
        val id = selectedId
        if (id == null) {
            detail = null
            return@LaunchedEffect
        }
        detailLoading = true
        try {
            detail = api.getTenantDetail(id)
        } catch (failure: AdminApiException) {
            if (!failure.isUnauthenticated) onFeedback(failure.message, true)
            detail = null
        } finally {
            detailLoading = false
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
            title = "租户治理",
            subtitle = "跨租户检索、创建（直设首任 Owner 或一次性 Owner 邀请链接）、改名、邀请管理与两阶段围栏删除",
            actions = {
                Button(onClick = { showCreateDialog = true }) { Text("新建租户") }
                OutlinedButton(onClick = { reloadTick++ }, enabled = !loading) { Text("刷新") }
            },
        )

        AdminCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("按租户 ID 或名称搜索") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = includeDeleting,
                        onCheckedChange = {
                            includeDeleting = it
                            offset = 0
                        },
                    )
                    Text("包含删除中", style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = {
                    appliedQuery = query
                    offset = 0
                    reloadTick++
                }) { Text("检索") }
            }
        }

        val currentPage = page
        AdminCard {
            if (currentPage == null) {
                EmptyStateText(if (loading) "正在加载租户…" else "暂无租户数据")
            } else if (currentPage.items.isEmpty()) {
                EmptyStateText("未找到匹配的租户")
            } else {
                for ((idx, tenant) in currentPage.items.withIndex()) {
                    if (idx > 0) HorizontalDivider()
                    val isDeleting = tenant.deletingAt != null
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(tenant.name, style = MaterialTheme.typography.titleSmall)
                                MonoText(tenant.tenantId.value, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (isDeleting) {
                                    StatusBadge("删除围栏中", BadgeTone.Error)
                                } else if (tenant.ownerUserId == null) {
                                    StatusBadge("无活跃 Owner", BadgeTone.Warning)
                                }
                            }
                            val ownerDisplay = tenant.ownerDisplayName
                            val ownerUsername = tenant.ownerUsername
                            val ownerUserId = tenant.ownerUserId
                            val ownerLabel = when {
                                ownerDisplay != null && ownerUsername != null -> "$ownerDisplay (@$ownerUsername)"
                                ownerUsername != null -> "@$ownerUsername"
                                ownerDisplay != null -> ownerDisplay
                                ownerUserId != null -> ownerUserId.value
                                else -> "无"
                            }
                            Text(
                                text = "活跃成员 ${tenant.activeMemberCount} · 删除中 ${tenant.deletingMemberCount}" +
                                    " · Owner：$ownerLabel" +
                                    (tenant.deletingAt?.let { " · 围栏时间：${formatInstantShort(it)}" } ?: ""),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { selectedId = tenant.tenantId }) { Text("详情") }
                            OutlinedButton(onClick = { onOpenTenantUsers(tenant.tenantId) }) { Text("成员") }
                            OutlinedButton(onClick = { renameTarget = tenant }, enabled = !isDeleting) { Text("改名") }
                            OutlinedButton(onClick = { inviteTarget = tenant }, enabled = !isDeleting) { Text("发邀请") }
                            TextButton(
                                onClick = { deleteTarget = tenant },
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

        val currentDetail = detail
        if (selectedId != null) {
            AdminCard {
                SectionHeader(
                    title = "租户详情：${currentDetail?.tenant?.name ?: selectedId!!.value}",
                    subtitle = currentDetail?.tenant?.tenantId?.value,
                    actions = {
                        TextButton(onClick = { selectedId = null }) { Text("收起详情") }
                    },
                )
                HorizontalDivider()
                if (detailLoading || currentDetail == null) {
                    EmptyStateText(if (detailLoading) "正在加载详情…" else "无法加载租户详情")
                } else {
                    val res = currentDetail.resources
                    Text(
                        text = "资源计数：环境 ${res.environments} · Provider ${res.providers} · MCP ${res.mcpServers}" +
                            " · ACP ${res.acpConfigs} · Agent ${res.agents} · 待用邀请 ${res.pendingInvitations}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    HorizontalDivider()
                    Text("成员（${currentDetail.members.size}）", style = MaterialTheme.typography.titleSmall)
                    if (currentDetail.members.isEmpty()) {
                        EmptyStateText("暂无成员")
                    } else {
                        for (member in currentDetail.members) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(member.displayName, style = MaterialTheme.typography.bodySmall)
                                    MonoText("@${member.username}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    StatusBadge(member.role.name, if (member.role == TenantRole.Owner) BadgeTone.Info else BadgeTone.Neutral)
                                    if (member.status == AdminUserStatus.Deleting) {
                                        StatusBadge("删除中", BadgeTone.Error)
                                    }
                                }
                                Text(
                                    formatInstantShort(member.createdAt),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    HorizontalDivider()
                    Text("邀请记录（${currentDetail.invitations.size}）", style = MaterialTheme.typography.titleSmall)
                    if (currentDetail.invitations.isEmpty()) {
                        EmptyStateText("暂无邀请记录")
                    } else {
                        for (inv in currentDetail.invitations) {
                            val accepted = inv.acceptedAt != null
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        MonoText(inv.inviteId)
                                        StatusBadge(inv.role.name, BadgeTone.Info)
                                        StatusBadge(if (accepted) "已接受" else "待使用", if (accepted) BadgeTone.Positive else BadgeTone.Warning)
                                    }
                                    Text(
                                        text = "到期：${formatInstantShort(inv.expiresAt)}" +
                                            (inv.acceptedUserId?.let { " · 接受者：${it.value}" } ?: ""),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (!accepted) {
                                    TextButton(
                                        onClick = { revokeInviteTarget = currentDetail.tenant.tenantId to inv.inviteId },
                                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                    ) { Text("吊销") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        CreateTenantDialog(
            busy = mutating,
            onDismiss = { if (!mutating) showCreateDialog = false },
            onSubmit = { request ->
                scope.launch {
                    mutating = true
                    try {
                        val response = api.createTenant(request)
                        showCreateDialog = false
                        selectedId = response.tenant.tenantId
                        reloadTick++
                        val issued = response.issuedInvitation
                        if (issued != null) {
                            oneTimeInvitation = "租户已创建（一次性 Owner 邀请）" to issued
                        } else {
                            val ownerLabel = response.tenant.ownerUsername?.let { "@$it" }
                                ?: response.ownerUserId?.value
                                ?: ""
                            onFeedback("租户「${response.tenant.name}」（${response.tenant.tenantId.value}）与首任 Owner $ownerLabel 已创建。", false)
                        }
                    } catch (failure: AdminApiException) {
                        if (!failure.isUnauthenticated) onFeedback(failure.message, true)
                    } finally {
                        mutating = false
                    }
                }
            },
        )
    }

    renameTarget?.let { target ->
        RenameTenantDialog(
            tenant = target,
            busy = mutating,
            onDismiss = { if (!mutating) renameTarget = null },
            onSubmit = { newName ->
                scope.launch {
                    mutating = true
                    try {
                        val updated = api.renameTenant(target.tenantId, newName)
                        renameTarget = null
                        reloadTick++
                        onFeedback("租户 ${updated.tenantId.value} 已改名为「${updated.name}」。", false)
                    } catch (failure: AdminApiException) {
                        if (!failure.isUnauthenticated) onFeedback(failure.message, true)
                    } finally {
                        mutating = false
                    }
                }
            },
        )
    }

    inviteTarget?.let { target ->
        CreateInvitationDialog(
            tenant = target,
            busy = mutating,
            onDismiss = { if (!mutating) inviteTarget = null },
            onSubmit = { role, hours ->
                scope.launch {
                    mutating = true
                    try {
                        val issued = api.createInvitation(target.tenantId, role, hours)
                        inviteTarget = null
                        selectedId = target.tenantId
                        reloadTick++
                        oneTimeInvitation = "邀请已签发（仅展示一次）" to issued
                    } catch (failure: AdminApiException) {
                        if (!failure.isUnauthenticated) onFeedback(failure.message, true)
                    } finally {
                        mutating = false
                    }
                }
            },
        )
    }

    revokeInviteTarget?.let { (tenantId, inviteId) ->
        ConfirmActionDialog(
            title = "吊销邀请",
            description = "确定吊销租户 ${tenantId.value} 下的邀请 $inviteId？吊销后链接将立即失效。",
            confirmLabel = "确认吊销",
            destructive = true,
            busy = mutating,
            onDismiss = { if (!mutating) revokeInviteTarget = null },
            onConfirm = {
                scope.launch {
                    mutating = true
                    try {
                        val res = api.revokeInvitation(tenantId, inviteId)
                        revokeInviteTarget = null
                        reloadTick++
                        onFeedback(if (res.revoked) "邀请 $inviteId 已吊销。" else "邀请不存在或已失效。", !res.revoked)
                    } catch (failure: AdminApiException) {
                        if (!failure.isUnauthenticated) onFeedback(failure.message, true)
                    } finally {
                        mutating = false
                    }
                }
            },
        )
    }

    deleteTarget?.let { target ->
        ConfirmActionDialog(
            title = "发起租户两阶段删除（202）",
            description = "将对租户「${target.name}」（${target.tenantId.value}）写入 deleting_at 围栏，" +
                "同时围栏全部活跃成员、删除待用邀请、吊销全部租户/用户环境与凭据，并由 Worker 异步完成终删与缓存失效。确认继续？",
            confirmLabel = "确认发起删除",
            destructive = true,
            busy = mutating,
            onDismiss = { if (!mutating) deleteTarget = null },
            onConfirm = {
                scope.launch {
                    mutating = true
                    try {
                        val accepted = api.deleteTenant(target.tenantId)
                        deleteTarget = null
                        reloadTick++
                        val note = if (accepted.alreadyDeleting) "（已在围栏中，幂等返回）" else ""
                        onFeedback(
                            "已受理删除请求（HTTP 202）$note：${accepted.targetId}，围栏时间 ${formatInstantShort(accepted.deletingAt)}。",
                            false,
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

    oneTimeInvitation?.let { (title, issued) ->
        OneTimeInvitationDialog(
            title = title,
            issued = issued,
            onDismiss = { oneTimeInvitation = null },
        )
    }
}

@Composable
private fun CreateTenantDialog(
    busy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (AdminCreateTenantRequest) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf("direct_owner") }
    var ownerUsername by remember { mutableStateOf("") }
    var ownerDisplayName by remember { mutableStateOf("") }
    var ownerPassword by remember { mutableStateOf("") }
    var expiresInHours by remember { mutableStateOf("24") }
    var localError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = {
            if (!busy) {
                ownerPassword = ""
                onDismiss()
            }
        },
        title = { Text("新建租户", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("租户名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                SegmentedChoiceRow(
                    options = listOf("direct_owner" to "直设首任 Owner", "owner_invite" to "空租户 + Owner 邀请"),
                    selectedKey = mode,
                    onSelect = {
                        mode = it
                        localError = null
                    },
                )
                if (mode == "direct_owner") {
                    OutlinedTextField(
                        value = ownerUsername,
                        onValueChange = { ownerUsername = it },
                        label = { Text("首任 Owner 用户名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = ownerDisplayName,
                        onValueChange = { ownerDisplayName = it },
                        label = { Text("展示名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = ownerPassword,
                        onValueChange = { ownerPassword = it },
                        label = { Text("初始密码（12–1024 位）") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "租户 ID 与首任 Owner 用户 ID 由数据库自动生成；此处不收集邮箱，可由本人在登录后自行绑定。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    OutlinedTextField(
                        value = expiresInHours,
                        onValueChange = { expiresInHours = it.filter(Char::isDigit) },
                        label = { Text("邀请有效期（小时，1–720）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "租户 ID 由数据库自动生成；创建后将返回一次性 invitePath，关闭弹窗后无法再次查看。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (localError != null) {
                    Text(localError!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy,
                onClick = {
                    val tname = name.trim()
                    if (tname.isEmpty() || '\u0000' in name) {
                        localError = "租户名称不能为空，且不能包含 NUL 字符。"
                        return@Button
                    }
                    if (mode == "direct_owner") {
                        val canonicalUsername = (parseLoginIdentity(ownerUsername) as? LoginIdentity.Username)?.value
                        if (canonicalUsername == null) {
                            localError = "用户名须为 1–64 位小写 ASCII（字母或数字开头，可含 . _ -，且不能为 UUID 格式）。"
                            return@Button
                        }
                        val normalizedDisplay = normalizeDisplayName(ownerDisplayName)
                        if (normalizedDisplay == null) {
                            localError = "展示名不能为空，且不能包含控制字符。"
                            return@Button
                        }
                        if (ownerPassword.length !in 12..1024 || ownerPassword.isBlank()) {
                            localError = "初始密码长度须在 12–1024 字符之间且非纯空白。"
                            return@Button
                        }
                        val pwd = ownerPassword
                        ownerPassword = ""
                        localError = null
                        onSubmit(
                            AdminCreateTenantRequest(
                                name = tname,
                                mode = AdminCreateTenantMode.DirectOwner(canonicalUsername, normalizedDisplay, pwd),
                            ),
                        )
                    } else {
                        val hours = expiresInHours.toIntOrNull()
                        if (hours == null || hours !in 1..720) {
                            localError = "邀请有效期须在 1–720 小时之间。"
                            return@Button
                        }
                        localError = null
                        onSubmit(
                            AdminCreateTenantRequest(
                                name = tname,
                                mode = AdminCreateTenantMode.OwnerInvite(hours),
                            ),
                        )
                    }
                },
            ) { Text(if (busy) "创建中…" else "创建") }
        },
        dismissButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    ownerPassword = ""
                    onDismiss()
                },
            ) { Text("取消") }
        },
    )
}

@Composable
private fun RenameTenantDialog(
    tenant: AdminTenantSummary,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    var nextName by remember(tenant.tenantId) { mutableStateOf(tenant.name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("修改租户名称", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                KeyValueRow("租户 ID", tenant.tenantId.value, monospace = true)
                OutlinedTextField(
                    value = nextName,
                    onValueChange = { nextName = it },
                    label = { Text("新名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSubmit(nextName.trim()) }, enabled = !busy && nextName.isNotBlank()) {
                Text(if (busy) "保存中…" else "保存")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } },
    )
}

@Composable
private fun CreateInvitationDialog(
    tenant: AdminTenantSummary,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (TenantRole, Int) -> Unit,
) {
    val ownerAllowed = canIssueAdminOwnerInvite(
        tenantDeleting = tenant.deletingAt != null,
        hasActiveOwner = tenant.ownerUserId != null,
    )
    var roleKey by remember(tenant.tenantId) { mutableStateOf(if (ownerAllowed) "owner" else "member") }
    var hoursText by remember(tenant.tenantId) { mutableStateOf("24") }
    var localError by remember { mutableStateOf<String?>(null) }

    val roleOptions = buildList {
        if (ownerAllowed) add("owner" to "Owner")
        add("admin" to "Admin")
        add("member" to "Member")
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("签发租户邀请", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                KeyValueRow("租户", tenant.tenantId.value, monospace = true)
                SegmentedChoiceRow(options = roleOptions, selectedKey = roleKey, onSelect = { roleKey = it })
                if (!ownerAllowed) {
                    Text(
                        "当前租户已有活跃 Owner，不可再签发 Owner 邀请。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = hoursText,
                    onValueChange = { hoursText = it.filter(Char::isDigit) },
                    label = { Text("有效期（小时，1–720）") },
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
                    val hours = hoursText.toIntOrNull()
                    if (hours == null || hours !in 1..720) {
                        localError = "有效期须在 1–720 小时之间。"
                        return@Button
                    }
                    val role = when (roleKey) {
                        "owner" -> TenantRole.Owner
                        "admin" -> TenantRole.Admin
                        else -> TenantRole.Member
                    }
                    onSubmit(role, hours)
                },
            ) { Text(if (busy) "签发中…" else "签发") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } },
    )
}
