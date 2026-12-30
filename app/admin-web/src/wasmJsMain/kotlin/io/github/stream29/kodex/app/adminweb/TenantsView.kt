@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.adminweb

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import io.github.stream29.kodex.admin.contract.AdminErrorCode
import io.github.stream29.kodex.admin.contract.AdminIssuedInvitation
import io.github.stream29.kodex.admin.contract.AdminPage
import io.github.stream29.kodex.admin.contract.AdminPageQuery
import io.github.stream29.kodex.admin.contract.AdminPageRequest
import io.github.stream29.kodex.admin.contract.AdminRoutes
import io.github.stream29.kodex.admin.contract.AdminTenantDetail
import io.github.stream29.kodex.admin.contract.AdminTenantFilter
import io.github.stream29.kodex.admin.contract.AdminTenantSummary
import io.github.stream29.kodex.admin.contract.AdminUserStatus
import io.github.stream29.kodex.admin.contract.canIssueAdminOwnerInvite
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.rpc.models.LoginIdentity
import io.github.stream29.kodex.rpc.models.normalizeDisplayName
import io.github.stream29.kodex.rpc.models.parseLoginIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
internal fun TenantsView(
    api: AdminApiClient,
    onFeedback: (message: String, isError: Boolean) -> Unit,
    onOpenTenantUsers: (TenantId) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val initialQuery = remember {
        AdminPageQuery(
            filter = AdminTenantFilter(),
            page = AdminPageRequest(limit = AdminRoutes.DefaultPageLimit, offset = 0),
        )
    }
    var queryInput by remember { mutableStateOf("") }

    val listSlot = rememberAdminReadSlot<AdminPageQuery<AdminTenantFilter>, AdminPage<AdminTenantSummary>>(
        initialQuery = initialQuery,
        key = api,
        load = { targetQuery ->
            val result = api.listTenants(
                query = targetQuery.filter.query,
                includeDeleting = targetQuery.filter.includeDeleting,
                limit = targetQuery.page.limit,
                offset = targetQuery.page.offset,
            )
            requireValidAdminPageStrict(targetQuery.page, result)
        },
        onError = { _, message -> onFeedback(message, true) },
    )

    var mutating by remember { mutableStateOf(false) }

    var showCreateDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<AdminTenantSummary?>(null) }
    var deleteTarget by remember { mutableStateOf<AdminTenantSummary?>(null) }
    var inviteTarget by remember { mutableStateOf<AdminTenantSummary?>(null) }
    var revokeInviteTarget by remember { mutableStateOf<Pair<TenantId, String>?>(null) }
    var oneTimeInvitation by remember { mutableStateOf<Pair<String, AdminIssuedInvitation>?>(null) }

    fun clearDialogsForTenant(tenantId: TenantId) {
        if (revokeInviteTarget?.first == tenantId) revokeInviteTarget = null
        if (renameTarget?.tenantId == tenantId) renameTarget = null
        if (inviteTarget?.tenantId == tenantId) inviteTarget = null
        if (deleteTarget?.tenantId == tenantId) deleteTarget = null
    }

    val detailSlot = rememberAdminReadSlot<TenantId?, AdminTenantDetail>(
        initialQuery = null,
        key = api,
        initialPhase = ReadPhase.Idle,
        treatNotFoundAsMissing = true,
        load = { tenantId ->
            val id = checkNotNull(tenantId) { "未选中租户详情目标。" }
            api.getTenantDetail(id)
        },
        onNotFound = { missingId, message ->
            if (missingId != null) {
                clearDialogsForTenant(missingId)
                listSlot.invalidateAndReload()
                onFeedback("租户 ${missingId.value} 已不存在（$message），已重新加载租户列表。", true)
            }
        },
        onError = { _, message -> onFeedback(message, true) },
    )

    fun selectDetail(tenantId: TenantId) {
        if (!mutating && revokeInviteTarget?.first != tenantId) {
            revokeInviteTarget = null
        }
        detailSlot.select(tenantId)
    }

    fun reloadDetailIfViewing(tenantId: TenantId) {
        val current = detailSlot.state
        if (current.query == tenantId && current.phase !is ReadPhase.Idle) {
            detailSlot.invalidateAndReload()
        }
    }

    fun selectAndReloadDetail(tenantId: TenantId) {
        if (revokeInviteTarget?.first != tenantId) {
            revokeInviteTarget = null
        }
        val current = detailSlot.state
        if (current.query == tenantId && current.phase !is ReadPhase.Idle) {
            detailSlot.invalidateAndReload()
        } else {
            detailSlot.select(tenantId)
        }
    }

    fun revokeDetailFreshnessIfViewing(tenantId: TenantId, message: String) {
        val current = detailSlot.state
        if (current.query == tenantId && current.phase !is ReadPhase.Idle) {
            detailSlot.revokeFreshness(message)
        }
    }

    fun launchMutation(block: suspend () -> Unit) {
        if (mutating || !scope.isActive) return
        mutating = true
        val job = scope.launch {
            try {
                block()
            } catch (failure: CancellationException) {
                throw failure
            } finally {
                mutating = false
            }
        }
        if (job.isCancelled && mutating) {
            mutating = false
        }
    }

    fun launchListRowMutation(
        targetId: TenantId,
        requireNotDeleting: Boolean,
        closeDialog: () -> Unit,
        block: suspend () -> Unit,
    ) {
        if (mutating || !scope.isActive) return
        val listSnapshot = listSlot.state
        val currentRow = listSnapshot.value?.items?.firstOrNull { it.tenantId == targetId }
        if (!listSnapshot.isFresh || currentRow == null || (requireNotDeleting && currentRow.deletingAt != null)) {
            closeDialog()
            onFeedback("租户列表状态已变化，请刷新核对后再操作。", true)
            return
        }
        launchMutation(block)
    }

    fun launchDetailInviteMutation(
        tenantId: TenantId,
        inviteId: String,
        closeDialog: () -> Unit,
        block: suspend () -> Unit,
    ) {
        if (mutating || !scope.isActive) return
        val detailSnapshot = detailSlot.state
        val inviteExists = detailSnapshot.value?.invitations?.any {
            it.inviteId == inviteId && it.acceptedAt == null
        } == true
        if (!detailSnapshot.isFresh || detailSnapshot.query != tenantId || !inviteExists) {
            closeDialog()
            onFeedback("租户详情状态已变化，请刷新核对后再操作。", true)
            return
        }
        launchMutation(block)
    }

    fun handleMutationFailure(
        failure: AdminApiException,
        actionLabel: String,
        affectsList: Boolean,
        targetTenantId: TenantId?,
        decodeFailedMessage: String? = null,
        closeDialog: () -> Unit,
        onInvalidated: (() -> Unit)? = null,
    ) {
        if (failure.isUnauthenticated) return
        when {
            failure.decodeFailed -> {
                closeDialog()
                val msg = decodeFailedMessage
                    ?: "已收到${actionLabel}响应（HTTP ${failure.status}），但响应体解码失败。操作可能已生效，请勿重复提交，请刷新核对。"
                if (affectsList) {
                    listSlot.revokeFreshness(msg)
                }
                if (targetTenantId != null) {
                    revokeDetailFreshnessIfViewing(targetTenantId, msg)
                }
                onFeedback(msg, true)
            }

            failure.isOutcomeUnknown -> {
                closeDialog()
                val msg = "${actionLabel}结果未知（${failure.message}）。请勿自动或盲目重复提交，请刷新核对。"
                if (affectsList) {
                    listSlot.revokeFreshness(msg)
                }
                if (targetTenantId != null) {
                    revokeDetailFreshnessIfViewing(targetTenantId, msg)
                }
                onFeedback(msg, true)
            }

            failure.isNotFound || failure.code == AdminErrorCode.TenantDeleting -> {
                closeDialog()
                if (onInvalidated != null) {
                    onInvalidated()
                } else {
                    listSlot.invalidateAndReload()
                    if (targetTenantId != null) {
                        reloadDetailIfViewing(targetTenantId)
                    }
                }
                onFeedback(failure.message, true)
            }

            else -> onFeedback(failure.message, true)
        }
    }

    LaunchedEffect(listSlot) {
        listSlot.reload()
    }

    val listState = listSlot.state
    val activeQuery = listState.query
    val isListLoading = listState.phase is ReadPhase.Loading
    val listErrorMessage = (listState.phase as? ReadPhase.Failed)?.message

    val detailState = detailSlot.state
    val selectedId = detailState.query
    val detailPhase = detailState.phase
    val currentDetail = detailState.value
    val isDetailLoading = detailPhase is ReadPhase.Loading
    val hasDetailTarget = selectedId != null && detailPhase !is ReadPhase.Idle
    val detailActionsEnabled = detailState.isFresh && !mutating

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
                Button(
                    onClick = { if (!mutating) showCreateDialog = true },
                    enabled = !mutating,
                ) { Text("新建租户") }
                OutlinedButton(
                    onClick = {
                        if (listSlot.state.phase !is ReadPhase.Loading && listSlot.state.phase !is ReadPhase.Idle) {
                            listSlot.reload()
                        }
                        if (detailSlot.state.query != null &&
                            detailSlot.state.phase !is ReadPhase.Idle &&
                            detailSlot.state.phase !is ReadPhase.Loading
                        ) {
                            detailSlot.reload()
                        }
                    },
                    enabled = (!isListLoading && listState.phase !is ReadPhase.Idle) ||
                        (hasDetailTarget && !isDetailLoading),
                ) { Text("刷新") }
            },
        )

        AdminCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = queryInput,
                    onValueChange = { queryInput = it },
                    label = { Text("按租户 ID 或名称搜索") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = activeQuery.filter.includeDeleting,
                        onCheckedChange = { checked ->
                            val current = listSlot.state.query
                            listSlot.request(
                                current.copy(
                                    filter = current.filter.copy(includeDeleting = checked),
                                    page = AdminPageRequest(limit = current.page.limit, offset = 0),
                                ),
                            )
                        },
                    )
                    Text("包含删除中", style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = {
                    if ('\u0000' in queryInput) {
                        onFeedback("搜索关键词不能包含 NUL 字符。", true)
                        return@Button
                    }
                    val current = listSlot.state.query
                    listSlot.request(
                        AdminPageQuery(
                            filter = current.filter.copy(
                                query = queryInput.trim().takeIf(String::isNotEmpty),
                            ),
                            page = AdminPageRequest(limit = current.page.limit, offset = 0),
                        ),
                    )
                }) { Text("检索") }
            }
            Text(
                text = "当前查询：关键词 ${activeQuery.filter.query ?: "全部"} · " +
                    "${if (activeQuery.filter.includeDeleting) "包含删除中" else "不含删除中"} · " +
                    "每页 ${activeQuery.page.limit} · 偏移 ${activeQuery.page.offset}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        AdminCard {
            AdminPagedContent(
                requestedPage = activeQuery.page,
                page = listState.value,
                isFresh = listState.isFresh,
                loading = isListLoading,
                errorMessage = listErrorMessage,
                loadingMessage = "正在加载租户…",
                emptyMessage = "未找到匹配的租户",
                onPageChange = { nextOffset ->
                    if (nextOffset >= 0 && listSlot.state.isFresh) {
                        val current = listSlot.state.query
                        listSlot.request(
                            current.copy(
                                page = AdminPageRequest(limit = current.page.limit, offset = nextOffset),
                            ),
                        )
                    }
                },
                onRetry = { listSlot.reload() },
            ) { items, actionsEnabled ->
                for ((idx, tenant) in items.withIndex()) {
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
                            OutlinedButton(
                                onClick = { if (actionsEnabled && listSlot.state.isFresh) selectDetail(tenant.tenantId) },
                                enabled = actionsEnabled,
                            ) { Text("详情") }
                            OutlinedButton(
                                onClick = { if (actionsEnabled && listSlot.state.isFresh) onOpenTenantUsers(tenant.tenantId) },
                                enabled = actionsEnabled,
                            ) { Text("成员") }
                            OutlinedButton(
                                onClick = { if (actionsEnabled && listSlot.state.isFresh && !isDeleting && !mutating) renameTarget = tenant },
                                enabled = actionsEnabled && !isDeleting && !mutating,
                            ) { Text("改名") }
                            OutlinedButton(
                                onClick = { if (actionsEnabled && listSlot.state.isFresh && !isDeleting && !mutating) inviteTarget = tenant },
                                enabled = actionsEnabled && !isDeleting && !mutating,
                            ) { Text("发邀请") }
                            TextButton(
                                onClick = { if (actionsEnabled && listSlot.state.isFresh && !mutating) deleteTarget = tenant },
                                enabled = actionsEnabled && !mutating,
                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            ) { Text(if (isDeleting) "重入删除" else "删除") }
                        }
                    }
                }
            }
        }

        if (selectedId != null && detailPhase !is ReadPhase.Idle) {
            AdminCard {
                SectionHeader(
                    title = "租户详情：${currentDetail?.tenant?.name ?: selectedId.value}",
                    subtitle = currentDetail?.tenant?.tenantId?.value,
                    actions = {
                        OutlinedButton(
                            onClick = {
                                if (detailSlot.state.query != null && detailSlot.state.phase !is ReadPhase.Loading) {
                                    detailSlot.reload()
                                }
                            },
                            enabled = !isDetailLoading,
                        ) { Text("刷新详情") }
                        TextButton(onClick = {
                            if (revokeInviteTarget?.first == selectedId) revokeInviteTarget = null
                            detailSlot.clear(null)
                        }) { Text("收起详情") }
                    },
                )
                HorizontalDivider()
                when (detailPhase) {
                    is ReadPhase.Idle -> Unit
                    is ReadPhase.Loading -> {
                        if (currentDetail == null) {
                            EmptyStateText("正在加载详情…")
                        } else {
                            Text(
                                text = "正在刷新当前租户详情，操作暂不可用…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    is ReadPhase.Failed -> {
                        val bannerMessage = when {
                            detailPhase.notFound -> "对象已不存在：${detailPhase.message}（已联动重新加载租户列表）"
                            currentDetail != null -> "当前详情可能已过期：${detailPhase.message}"
                            else -> detailPhase.message
                        }
                        TenantDetailStatusBanner(
                            message = bannerMessage,
                            onRetry = { detailSlot.reload() },
                        )
                    }
                    is ReadPhase.Ready -> {
                        if (currentDetail == null) {
                            TenantDetailStatusBanner(
                                message = "无法加载租户详情",
                                onRetry = { detailSlot.reload() },
                            )
                        }
                    }
                }
                if (currentDetail != null && !(detailPhase is ReadPhase.Failed && detailPhase.notFound)) {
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
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(member.displayName, style = MaterialTheme.typography.bodySmall)
                                    MonoText("@${member.username}", color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = Int.MAX_VALUE)
                                }
                                StatusBadge(member.role.name, if (member.role == TenantRole.Owner) BadgeTone.Info else BadgeTone.Neutral)
                                if (member.status == AdminUserStatus.Deleting) {
                                    StatusBadge("删除中", BadgeTone.Error)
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
                        val membersById = currentDetail.members.associateBy { it.userId }
                        for (inv in currentDetail.invitations) {
                            val accepted = inv.acceptedAt != null
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    MonoText(inv.inviteId, maxLines = Int.MAX_VALUE)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        StatusBadge(inv.role.name, BadgeTone.Info)
                                        StatusBadge(if (accepted) "已接受" else "未接受", if (accepted) BadgeTone.Positive else BadgeTone.Warning)
                                    }
                                    Text(
                                        text = "到期：${formatInstantShort(inv.expiresAt)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    val acceptedUserId = inv.acceptedUserId
                                    if (accepted) {
                                        val member = acceptedUserId?.let { membersById[it] }
                                        val recipient = when {
                                            acceptedUserId == null -> "接受者用户 ID 不可用"
                                            member == null -> "本次成员名单中无匹配用户"
                                            else -> "接受者：${member.displayName}"
                                        }
                                        Text(recipient, style = MaterialTheme.typography.bodySmall)
                                        if (member != null) {
                                            MonoText(
                                                "@${member.username}",
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = Int.MAX_VALUE,
                                            )
                                            if (member.status == AdminUserStatus.Deleting) {
                                                StatusBadge("删除中", BadgeTone.Error)
                                            }
                                        }
                                    }
                                    if (acceptedUserId != null) {
                                        val label = if (accepted) "接受者用户 ID" else "acceptedUserId"
                                        MonoText(
                                            "$label：${acceptedUserId.value}",
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = Int.MAX_VALUE,
                                        )
                                    }
                                }
                                if (!accepted) {
                                    TextButton(
                                        onClick = {
                                            if (detailSlot.state.isFresh && !mutating && detailSlot.state.query == currentDetail.tenant.tenantId) {
                                                revokeInviteTarget = currentDetail.tenant.tenantId to inv.inviteId
                                            }
                                        },
                                        enabled = detailActionsEnabled,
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
                launchMutation {
                    try {
                        val response = api.createTenant(request)
                        showCreateDialog = false
                        listSlot.invalidateAndReload()
                        selectAndReloadDetail(response.tenant.tenantId)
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
                        handleMutationFailure(
                            failure = failure,
                            actionLabel = "创建租户",
                            affectsList = true,
                            targetTenantId = null,
                            decodeFailedMessage = "已收到创建租户响应（HTTP ${failure.status}），但响应体解码失败。操作可能已生效（若为邀请模式，一次性链接可能无法恢复），请勿重复提交，请刷新租户列表核对。",
                            closeDialog = { showCreateDialog = false },
                            onInvalidated = { listSlot.invalidateAndReload() },
                        )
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
                launchListRowMutation(
                    targetId = target.tenantId,
                    requireNotDeleting = true,
                    closeDialog = { renameTarget = null },
                ) {
                    try {
                        val updated = api.renameTenant(target.tenantId, newName)
                        renameTarget = null
                        listSlot.invalidateAndReload()
                        reloadDetailIfViewing(target.tenantId)
                        onFeedback("租户 ${updated.tenantId.value} 已改名为「${updated.name}」。", false)
                    } catch (failure: AdminApiException) {
                        handleMutationFailure(
                            failure = failure,
                            actionLabel = "租户改名",
                            affectsList = true,
                            targetTenantId = target.tenantId,
                            closeDialog = { renameTarget = null },
                        )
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
                launchListRowMutation(
                    targetId = target.tenantId,
                    requireNotDeleting = true,
                    closeDialog = { inviteTarget = null },
                ) {
                    try {
                        val issued = api.createInvitation(target.tenantId, role, hours)
                        inviteTarget = null
                        selectAndReloadDetail(target.tenantId)
                        oneTimeInvitation = "邀请已签发（仅展示一次）" to issued
                    } catch (failure: AdminApiException) {
                        handleMutationFailure(
                            failure = failure,
                            actionLabel = "签发邀请",
                            affectsList = false,
                            targetTenantId = target.tenantId,
                            decodeFailedMessage = "已收到签发邀请响应（HTTP ${failure.status}），但响应体解码失败。邀请可能已签发且一次性链接可能无法恢复，请勿重复提交，请刷新租户详情核对。",
                            closeDialog = { inviteTarget = null },
                        )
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
                launchDetailInviteMutation(
                    tenantId = tenantId,
                    inviteId = inviteId,
                    closeDialog = { revokeInviteTarget = null },
                ) {
                    try {
                        val res = api.revokeInvitation(tenantId, inviteId)
                        revokeInviteTarget = null
                        reloadDetailIfViewing(tenantId)
                        onFeedback(if (res.revoked) "邀请 $inviteId 已吊销。" else "邀请不存在或已失效。", !res.revoked)
                    } catch (failure: AdminApiException) {
                        handleMutationFailure(
                            failure = failure,
                            actionLabel = "吊销邀请",
                            affectsList = false,
                            targetTenantId = tenantId,
                            closeDialog = { revokeInviteTarget = null },
                        )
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
                launchListRowMutation(
                    targetId = target.tenantId,
                    requireNotDeleting = false,
                    closeDialog = { deleteTarget = null },
                ) {
                    try {
                        val accepted = api.deleteTenant(target.tenantId)
                        deleteTarget = null
                        if (revokeInviteTarget?.first == target.tenantId) revokeInviteTarget = null
                        listSlot.invalidateAndReload()
                        reloadDetailIfViewing(target.tenantId)
                        val note = if (accepted.alreadyDeleting) "（已在围栏中，幂等返回）" else ""
                        onFeedback(
                            "已受理删除请求（HTTP 202）$note：${accepted.targetId}，围栏时间 ${formatInstantShort(accepted.deletingAt)}。",
                            false,
                        )
                    } catch (failure: AdminApiException) {
                        handleMutationFailure(
                            failure = failure,
                            actionLabel = "租户删除",
                            affectsList = true,
                            targetTenantId = target.tenantId,
                            closeDialog = { deleteTarget = null },
                        )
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
private fun TenantDetailStatusBanner(
    message: String,
    onRetry: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = colors.errorContainer,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            SelectionContainer(modifier = Modifier.weight(1f)) {
                Text(message, style = MaterialTheme.typography.bodySmall, color = colors.onErrorContainer)
            }
            TextButton(
                onClick = onRetry,
                colors = ButtonDefaults.textButtonColors(contentColor = colors.onErrorContainer),
            ) { Text("重试") }
        }
    }
}

private const val INVALID_INVITATION_HOURS = "邀请有效期须为整数，范围为 1–720 小时。"

/** @return 邀请有效期的小时数；输入不是 1–720 范围内的整数时返回 `null`。 */
private fun parseInvitationHours(text: String): Int? =
    text.trim().toIntOrNull()?.takeIf { it in 1..720 }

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
                        onValueChange = { expiresInHours = it },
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
                        val hours = parseInvitationHours(expiresInHours)
                        if (hours == null) {
                            localError = INVALID_INVITATION_HOURS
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
    var role by remember(tenant.tenantId) { mutableStateOf(if (ownerAllowed) TenantRole.Owner else TenantRole.Member) }
    var hoursText by remember(tenant.tenantId) { mutableStateOf("24") }
    var localError by remember { mutableStateOf<String?>(null) }

    val roleOptions = TenantRole.entries.mapNotNull {
        if (it == TenantRole.Owner && !ownerAllowed) null else it to it.name
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("签发租户邀请", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                KeyValueRow("租户", tenant.tenantId.value, monospace = true)
                SegmentedChoiceRow(options = roleOptions, selectedKey = role, onSelect = { role = it })
                if (!ownerAllowed) {
                    Text(
                        "当前租户已有活跃 Owner，不可再签发 Owner 邀请。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = hoursText,
                    onValueChange = { hoursText = it },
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
                    val hours = parseInvitationHours(hoursText)
                    if (hours == null) {
                        localError = INVALID_INVITATION_HOURS
                        return@Button
                    }
                    localError = null
                    onSubmit(role, hours)
                },
            ) { Text(if (busy) "签发中…" else "签发") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } },
    )
}
