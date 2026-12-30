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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.admin.contract.AdminPage
import io.github.stream29.kodex.admin.contract.AdminPageQuery
import io.github.stream29.kodex.admin.contract.AdminPageRequest
import io.github.stream29.kodex.admin.contract.AdminRoutes
import io.github.stream29.kodex.admin.contract.AdminUserDetail
import io.github.stream29.kodex.admin.contract.AdminUserFilter
import io.github.stream29.kodex.admin.contract.AdminUserStatus
import io.github.stream29.kodex.admin.contract.AdminUserSummary
import io.github.stream29.kodex.admin.contract.parseAdminUserStatusOrNull
import io.github.stream29.kodex.admin.contract.parseTenantRoleOrNull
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
    val initialQuery = remember {
        AdminPageQuery(
            filter = AdminUserFilter(tenantId = initialTenantFilter),
            page = AdminPageRequest(limit = AdminRoutes.DefaultPageLimit, offset = 0),
        )
    }
    val currentClearInitialTenantFilter by rememberUpdatedState(onClearInitialTenantFilter)

    var tenantInput by remember { mutableStateOf(initialTenantFilter?.value.orEmpty()) }
    var queryInput by remember { mutableStateOf("") }

    val listSlot = rememberAdminReadSlot<AdminPageQuery<AdminUserFilter>, AdminPage<AdminUserSummary>>(
        initialQuery = initialQuery,
        key = api,
        load = { targetQuery ->
            val result = api.listUsers(
                tenantId = targetQuery.filter.tenantId,
                role = targetQuery.filter.role,
                status = targetQuery.filter.status,
                query = targetQuery.filter.query,
                limit = targetQuery.page.limit,
                offset = targetQuery.page.offset,
            )
            requireValidAdminPageStrict(targetQuery.page, result)
        },
    )

    val detailSlot = rememberAdminReadSlot<UserId?, AdminUserDetail>(
        initialQuery = null,
        key = api,
        initialPhase = ReadPhase.Idle,
        treatNotFoundAsMissing = true,
        load = { targetUserId ->
            val userId = requireNotNull(targetUserId) { "详情读取缺少用户 ID。" }
            api.getUserDetail(userId)
        },
        onNotFound = { targetUserId, message ->
            if (targetUserId != null) {
                listSlot.invalidateAndReload()
                onFeedback("用户 ${targetUserId.value} 已不存在：$message", true)
            }
        },
        onError = { _, message ->
            onFeedback(message, true)
        },
    )

    var mutating by remember { mutableStateOf(false) }

    var resetTarget by remember { mutableStateOf<AdminUserSummary?>(null) }
    var logoutTarget by remember { mutableStateOf<AdminUserSummary?>(null) }
    var roleTarget by remember { mutableStateOf<AdminUserSummary?>(null) }
    var deleteTarget by remember { mutableStateOf<AdminUserSummary?>(null) }

    LaunchedEffect(listSlot) {
        listSlot.reload()
    }

    LaunchedEffect(Unit) {
        if (initialQuery.filter.tenantId != null) {
            currentClearInitialTenantFilter()
        }
    }

    val listState = listSlot.state
    val isListLoading = listState.phase is ReadPhase.Loading
    val listErrorMessage = (listState.phase as? ReadPhase.Failed)?.message
    val detailState = detailSlot.state
    fun hasActiveDialog(): Boolean =
        resetTarget != null || logoutTarget != null || roleTarget != null || deleteTarget != null

    LaunchedEffect(resetTarget, logoutTarget, roleTarget, deleteTarget, listState.isFresh, listState.value, mutating) {
        if (mutating) return@LaunchedEffect
        resetTarget?.let { target ->
            if (!isDialogSourceValid(listState, target, forbidDeleting = true)) {
                resetTarget = null
                onFeedback("用户列表来源已失效或对象状态已变化，已关闭改密弹窗，请刷新核对后重试。", true)
            }
        }
        logoutTarget?.let { target ->
            if (!isDialogSourceValid(listState, target)) {
                logoutTarget = null
                onFeedback("用户列表来源已失效或对象状态已变化，已关闭强登出弹窗，请刷新核对后重试。", true)
            }
        }
        roleTarget?.let { target ->
            if (!isDialogSourceValid(listState, target, forbidDeleting = true)) {
                roleTarget = null
                onFeedback("用户列表来源已失效或对象状态已变化，已关闭改角色弹窗，请刷新核对后重试。", true)
            }
        }
        deleteTarget?.let { target ->
            if (!isDialogSourceValid(listState, target)) {
                deleteTarget = null
                onFeedback("用户列表来源已失效或对象状态已变化，已关闭删除弹窗，请刷新核对后重试。", true)
            }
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
                OutlinedButton(
                    onClick = {
                        if (listSlot.state.phase !is ReadPhase.Loading) {
                            listSlot.reload()
                        }
                        if (detailSlot.state.query != null) {
                            detailSlot.reload()
                        }
                    },
                    enabled = !isListLoading,
                ) { Text("刷新") }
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
                    val activeQuery = listSlot.state.query
                    listSlot.request(
                        AdminPageQuery(
                            filter = activeQuery.filter.copy(
                                tenantId = parsedTenant,
                                query = queryInput.trim().takeIf(String::isNotEmpty),
                            ),
                            page = AdminPageRequest(limit = activeQuery.page.limit, offset = 0),
                        ),
                    )
                }) { Text("检索") }
                TextButton(onClick = {
                    queryInput = ""
                    tenantInput = ""
                    listSlot.request(
                        AdminPageQuery(
                            filter = AdminUserFilter(),
                            page = AdminPageRequest(limit = AdminRoutes.DefaultPageLimit, offset = 0),
                        ),
                    )
                }) { Text("清空") }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SegmentedChoiceRow(
                    options = listOf("" to "全部角色", "owner" to "Owner", "admin" to "Admin", "member" to "Member"),
                    selectedKey = listState.query.filter.role?.wireName().orEmpty(),
                    onSelect = { key ->
                        val activeQuery = listSlot.state.query
                        val nextRole = if (key.isEmpty()) null else parseTenantRoleOrNull(key)
                        listSlot.request(
                            activeQuery.copy(
                                filter = activeQuery.filter.copy(role = nextRole),
                                page = AdminPageRequest(limit = activeQuery.page.limit, offset = 0),
                            ),
                        )
                    },
                )
                SegmentedChoiceRow(
                    options = listOf("" to "全部状态", "active" to "活跃", "deleting" to "删除中"),
                    selectedKey = listState.query.filter.status?.wireName().orEmpty(),
                    onSelect = { key ->
                        val activeQuery = listSlot.state.query
                        val nextStatus = if (key.isEmpty()) null else parseAdminUserStatusOrNull(key)
                        listSlot.request(
                            activeQuery.copy(
                                filter = activeQuery.filter.copy(status = nextStatus),
                                page = AdminPageRequest(limit = activeQuery.page.limit, offset = 0),
                            ),
                        )
                    },
                )
            }
        }

        AdminCard {
            AdminPagedContent(
                requestedPage = listState.query.page,
                page = listState.value,
                isFresh = listState.isFresh,
                loading = isListLoading,
                errorMessage = listErrorMessage,
                loadingMessage = "正在加载用户…",
                emptyMessage = "未找到匹配的用户",
                onPageChange = { nextOffset ->
                    if (nextOffset >= 0 && listSlot.state.isFresh) {
                        val activeQuery = listSlot.state.query
                        listSlot.request(
                            activeQuery.copy(
                                page = AdminPageRequest(limit = activeQuery.page.limit, offset = nextOffset),
                            ),
                        )
                    }
                },
                onRetry = { listSlot.reload() },
            ) { items, actionsEnabled ->
                val rowActionsEnabled = actionsEnabled && !mutating
                for ((idx, user) in items.withIndex()) {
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
                            OutlinedButton(
                                onClick = {
                                    if (listSlot.state.isFresh && !mutating &&
                                        (detailSlot.state.query != user.userId || detailSlot.state.phase !is ReadPhase.Loading)
                                    ) {
                                        detailSlot.select(user.userId)
                                    }
                                },
                                enabled = rowActionsEnabled,
                            ) { Text("详情") }
                            OutlinedButton(
                                onClick = {
                                    if (listSlot.state.isFresh && !mutating && !isDeleting && !hasActiveDialog()) {
                                        resetTarget = user
                                    }
                                },
                                enabled = rowActionsEnabled && !isDeleting,
                            ) { Text("改密") }
                            OutlinedButton(
                                onClick = {
                                    if (listSlot.state.isFresh && !mutating && !hasActiveDialog()) {
                                        logoutTarget = user
                                    }
                                },
                                enabled = rowActionsEnabled,
                            ) { Text("强登出") }
                            OutlinedButton(
                                onClick = {
                                    if (listSlot.state.isFresh && !mutating && !isDeleting && !hasActiveDialog()) {
                                        roleTarget = user
                                    }
                                },
                                enabled = rowActionsEnabled && !isDeleting,
                            ) { Text("改角色") }
                            TextButton(
                                onClick = {
                                    if (listSlot.state.isFresh && !mutating && !hasActiveDialog()) {
                                        deleteTarget = user
                                    }
                                },
                                enabled = rowActionsEnabled,
                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            ) { Text(if (isDeleting) "重入删除" else "删除") }
                        }
                    }
                }
            }
        }

        val detailId = detailState.query
        val currentDetail = detailState.value
        val detailPhase = detailState.phase
        if (detailId != null && detailPhase !is ReadPhase.Idle) {
            AdminCard {
                SectionHeader(
                    title = if (currentDetail != null) "用户详情：${currentDetail.user.displayName}" else "用户详情",
                    subtitle = if (currentDetail != null) {
                        "@${currentDetail.user.username} · ${currentDetail.user.tenantName}"
                    } else {
                        detailId.value
                    },
                    actions = {
                        OutlinedButton(
                            onClick = {
                                if (detailSlot.state.phase !is ReadPhase.Loading) {
                                    detailSlot.reload()
                                }
                            },
                            enabled = detailPhase !is ReadPhase.Loading,
                        ) { Text("刷新") }
                        TextButton(onClick = { detailSlot.clear(null) }) { Text("收起") }
                    },
                )
                HorizontalDivider()
                if (currentDetail == null) {
                    when (detailPhase) {
                        is ReadPhase.Loading -> EmptyStateText("正在加载用户详情…")
                        is ReadPhase.Failed -> {
                            if (detailPhase.notFound) {
                                Text(
                                    text = "对象已不存在（${detailId.value}）",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            DetailRetryBanner(
                                message = detailPhase.message.ifBlank {
                                    if (detailPhase.notFound) "该用户已不存在，已触发列表刷新。" else "读取用户详情失败，请重试。"
                                },
                                onRetry = {
                                    if (detailSlot.state.phase !is ReadPhase.Loading) {
                                        detailSlot.reload()
                                    }
                                },
                            )
                        }
                        is ReadPhase.Ready -> EmptyStateText("暂无用户详情数据")
                        is ReadPhase.Idle -> Unit
                    }
                } else {
                    when (detailPhase) {
                        is ReadPhase.Loading -> Text(
                            text = "正在刷新当前用户详情，以下内容为上次结果…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        is ReadPhase.Failed -> DetailRetryBanner(
                            message = "刷新失败，当前详情可能已过期：${detailPhase.message.ifBlank { "未知错误" }}",
                            onRetry = {
                                if (detailSlot.state.phase !is ReadPhase.Loading) {
                                    detailSlot.reload()
                                }
                            },
                        )
                        is ReadPhase.Ready, is ReadPhase.Idle -> Unit
                    }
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
    }

    resetTarget?.let { target ->
        ResetPasswordDialog(
            user = target,
            busy = mutating,
            isBusy = { mutating },
            onDismiss = { if (!mutating) resetTarget = null },
            onSubmit = { newPassword ->
                if (mutating) return@ResetPasswordDialog
                if (!isDialogSourceValid(listSlot.state, target, forbidDeleting = true)) {
                    resetTarget = null
                    onFeedback("用户列表来源已失效或对象状态已变化，已关闭改密弹窗，请刷新核对后重试。", true)
                    return@ResetPasswordDialog
                }
                mutating = true
                scope.launch {
                    try {
                        val res = api.resetUserPassword(target.userId, newPassword)
                        resetTarget = null
                        listSlot.invalidateAndReload()
                        if (detailSlot.state.query == target.userId) {
                            detailSlot.invalidateAndReload()
                        }
                        onFeedback("已重置 @${target.username} 的密码并注销 ${res.revokedCount} 条浏览器会话。", false)
                    } catch (failure: AdminApiException) {
                        when {
                            failure.isUnauthenticated -> Unit
                            failure.decodeFailed || failure.isOutcomeUnknown -> {
                                resetTarget = null
                                val revokeMessage = formatSlotRevokeMessage("改密", failure)
                                listSlot.revokeFreshness(revokeMessage)
                                if (detailSlot.state.query == target.userId) {
                                    detailSlot.revokeFreshness(revokeMessage)
                                }
                                onFeedback(
                                    formatWriteUncertaintyFeedback("改密", failure, pausedFreshness = true),
                                    true,
                                )
                            }
                            failure.isNotFound -> {
                                resetTarget = null
                                listSlot.invalidateAndReload()
                                if (detailSlot.state.query == target.userId) {
                                    detailSlot.invalidateAndReload()
                                }
                                onFeedback(failure.message, true)
                            }
                            else -> onFeedback(failure.message, true)
                        }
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
                if (mutating) return@ConfirmActionDialog
                if (!isDialogSourceValid(listSlot.state, target)) {
                    logoutTarget = null
                    onFeedback("用户列表来源已失效或对象状态已变化，已关闭强登出弹窗，请刷新核对后重试。", true)
                    return@ConfirmActionDialog
                }
                mutating = true
                scope.launch {
                    try {
                        val res = api.logoutAllUserSessions(target.userId)
                        logoutTarget = null
                        if (detailSlot.state.query == target.userId) {
                            detailSlot.invalidateAndReload()
                        }
                        onFeedback("已强制登出 @${target.username}（清理 ${res.revokedCount} 条会话）。", false)
                    } catch (failure: AdminApiException) {
                        when {
                            failure.isUnauthenticated -> Unit
                            failure.decodeFailed || failure.isOutcomeUnknown -> {
                                logoutTarget = null
                                val affectsDetail = detailSlot.state.query == target.userId &&
                                    detailSlot.state.phase !is ReadPhase.Idle
                                if (affectsDetail) {
                                    detailSlot.revokeFreshness(formatSlotRevokeMessage("强登出", failure))
                                }
                                onFeedback(
                                    formatWriteUncertaintyFeedback("强登出", failure, pausedFreshness = affectsDetail),
                                    true,
                                )
                            }
                            failure.isNotFound -> {
                                logoutTarget = null
                                listSlot.invalidateAndReload()
                                if (detailSlot.state.query == target.userId) {
                                    detailSlot.invalidateAndReload()
                                }
                                onFeedback(failure.message, true)
                            }
                            else -> onFeedback(failure.message, true)
                        }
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
            busy = mutating,
            isBusy = { mutating },
            onDismiss = { if (!mutating) roleTarget = null },
            onSubmit = { nextRole, replaceExistingOwner, confirmWithoutOwner, onRequireConfirmation ->
                if (mutating) return@ChangeRoleDialog
                if (!isDialogSourceValid(listSlot.state, target, forbidDeleting = true)) {
                    roleTarget = null
                    onFeedback("用户列表来源已失效或对象状态已变化，已关闭改角色弹窗，请刷新核对后重试。", true)
                    return@ChangeRoleDialog
                }
                mutating = true
                scope.launch {
                    try {
                        val updated = api.changeUserRole(
                            userId = target.userId,
                            role = nextRole,
                            replaceExistingOwner = replaceExistingOwner,
                            confirmWithoutOwner = confirmWithoutOwner,
                        )
                        roleTarget = null
                        listSlot.invalidateAndReload()
                        if (shouldAffectDetailForRoleChange(detailSlot.state, target.userId, target.tenantId)) {
                            detailSlot.invalidateAndReload()
                        }
                        onFeedback("已将 @${updated.username} 角色调整为 ${updated.role.name}。", false)
                    } catch (failure: AdminApiException) {
                        when {
                            failure.isUnauthenticated -> Unit
                            failure.isOwnerConfirmationRequired -> {
                                if (roleTarget == target) {
                                    onRequireConfirmation(failure.message)
                                }
                            }
                            failure.decodeFailed || failure.isOutcomeUnknown -> {
                                roleTarget = null
                                val revokeMessage = formatSlotRevokeMessage("改角色", failure)
                                listSlot.revokeFreshness(revokeMessage)
                                if (shouldAffectDetailForRoleChange(detailSlot.state, target.userId, target.tenantId)) {
                                    detailSlot.revokeFreshness(revokeMessage)
                                }
                                onFeedback(
                                    formatWriteUncertaintyFeedback("改角色", failure, pausedFreshness = true),
                                    true,
                                )
                            }
                            failure.isNotFound -> {
                                roleTarget = null
                                listSlot.invalidateAndReload()
                                if (detailSlot.state.query == target.userId) {
                                    detailSlot.invalidateAndReload()
                                }
                                onFeedback(failure.message, true)
                            }
                            else -> onFeedback(failure.message, true)
                        }
                    } finally {
                        mutating = false
                    }
                }
            },
        )
    }

    deleteTarget?.let { target ->
        DeleteUserDialog(
            user = target,
            busy = mutating,
            isBusy = { mutating },
            onDismiss = { if (!mutating) deleteTarget = null },
            onSubmit = { confirmWithoutOwner, onRequireConfirmation ->
                if (mutating) return@DeleteUserDialog
                if (!isDialogSourceValid(listSlot.state, target)) {
                    deleteTarget = null
                    onFeedback("用户列表来源已失效或对象状态已变化，已关闭删除弹窗，请刷新核对后重试。", true)
                    return@DeleteUserDialog
                }
                mutating = true
                scope.launch {
                    try {
                        val accepted = api.deleteUser(target.userId, confirmWithoutOwner = confirmWithoutOwner)
                        deleteTarget = null
                        listSlot.invalidateAndReload()
                        if (detailSlot.state.query == target.userId) {
                            detailSlot.invalidateAndReload()
                        }
                        val note = if (accepted.alreadyDeleting) "（已在围栏中，幂等返回）" else ""
                        onFeedback(
                            "已受理用户删除（HTTP 202）$note：${accepted.targetId}，围栏时间 ${formatInstantShort(accepted.deletingAt)}。",
                            false,
                        )
                    } catch (failure: AdminApiException) {
                        when {
                            failure.isUnauthenticated -> Unit
                            failure.isOwnerConfirmationRequired -> {
                                if (deleteTarget == target) {
                                    onRequireConfirmation(failure.message)
                                }
                            }
                            failure.decodeFailed || failure.isOutcomeUnknown -> {
                                deleteTarget = null
                                val revokeMessage = formatSlotRevokeMessage("删除用户", failure)
                                listSlot.revokeFreshness(revokeMessage)
                                if (detailSlot.state.query == target.userId) {
                                    detailSlot.revokeFreshness(revokeMessage)
                                }
                                onFeedback(
                                    formatWriteUncertaintyFeedback("删除用户", failure, pausedFreshness = true),
                                    true,
                                )
                            }
                            failure.isNotFound -> {
                                deleteTarget = null
                                listSlot.invalidateAndReload()
                                if (detailSlot.state.query == target.userId) {
                                    detailSlot.invalidateAndReload()
                                }
                                onFeedback(failure.message, true)
                            }
                            else -> onFeedback(failure.message, true)
                        }
                    } finally {
                        mutating = false
                    }
                }
            },
        )
    }
}

private fun isDialogSourceValid(
    listState: ReadState<AdminPageQuery<AdminUserFilter>, AdminPage<AdminUserSummary>>,
    target: AdminUserSummary,
    forbidDeleting: Boolean = false,
): Boolean {
    if (!listState.isFresh) return false
    if (forbidDeleting && target.status == AdminUserStatus.Deleting) return false
    return listState.value?.items?.any { it == target } == true
}

private fun shouldAffectDetailForRoleChange(
    detailState: ReadState<UserId?, AdminUserDetail>,
    targetUserId: UserId,
    targetTenantId: TenantId,
): Boolean {
    val currentPhase = detailState.phase
    if (detailState.query == null || currentPhase is ReadPhase.Idle) return false
    if (detailState.query == targetUserId) return true
    if (currentPhase is ReadPhase.Failed && currentPhase.notFound) return false
    val loadedDetail = detailState.value ?: return true
    return loadedDetail.user.tenantId == targetTenantId
}

private fun formatSlotRevokeMessage(actionLabel: String, failure: AdminApiException): String = when {
    failure.decodeFailed ->
        "已收到${actionLabel}响应（HTTP ${failure.status}）但解码失败，请手动刷新核对。"
    failure.status == 0 ->
        "${actionLabel}网络失败，结果未知，请手动刷新核对。"
    else ->
        "${actionLabel}服务端异常（HTTP ${failure.status}），结果未知，请手动刷新核对。"
}

private fun formatWriteUncertaintyFeedback(
    actionLabel: String,
    failure: AdminApiException,
    pausedFreshness: Boolean,
): String {
    val suffix = if (pausedFreshness) {
        "未自动重放写请求，已暂停受影响视图操作权，请手动刷新核对。"
    } else {
        "未自动重放写请求，请打开或刷新该用户详情核对。"
    }
    return when {
        failure.decodeFailed ->
            "已收到${actionLabel}响应（HTTP ${failure.status}），但响应体解码失败。$suffix"
        failure.status == 0 ->
            "${actionLabel}网络请求失败，结果未知（${failure.message}）。$suffix"
        else ->
            "${actionLabel}服务端异常（HTTP ${failure.status}），结果未知（${failure.message}）。$suffix"
    }
}

@Composable
private fun DetailRetryBanner(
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

@Composable
private fun ResetPasswordDialog(
    user: AdminUserSummary,
    busy: Boolean,
    isBusy: () -> Boolean,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    var password by remember(user.userId) { mutableStateOf("") }
    var localError by remember(user.userId) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = {
            if (!busy && !isBusy()) {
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
                    onValueChange = { if (!busy && !isBusy()) password = it },
                    label = { Text("新密码（12–1024 位）") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    enabled = !busy,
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
                    if (busy || isBusy()) return@Button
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
                    if (busy || isBusy()) return@TextButton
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
    busy: Boolean,
    isBusy: () -> Boolean,
    onDismiss: () -> Unit,
    onSubmit: (
        nextRole: TenantRole,
        replaceExistingOwner: Boolean,
        confirmWithoutOwner: Boolean,
        onRequireConfirmation: (message: String) -> Unit,
    ) -> Unit,
) {
    val roleDraft = remember(user.userId) { mutableStateOf(user.role) }
    var confirmationMessage by remember(user.userId) { mutableStateOf<String?>(null) }
    var confirmChecked by remember(user.userId) { mutableStateOf(false) }

    val selectedRole = roleDraft.value
    val toOwner = selectedRole == TenantRole.Owner

    AlertDialog(
        onDismissRequest = { if (!busy && !isBusy()) onDismiss() },
        title = { Text("调整用户角色", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                KeyValueRow("用户", "${user.displayName} (@${user.username})")
                KeyValueRow("当前角色", user.role.name)
                SegmentedChoiceRow(
                    options = TenantRole.entries.map { it to it.name },
                    selectedKey = selectedRole,
                    onSelect = {
                        if (busy || isBusy()) return@SegmentedChoiceRow
                        roleDraft.value = it
                        confirmationMessage = null
                        confirmChecked = false
                    },
                )
                if (confirmationMessage != null) {
                    Text(
                        text = "需要二次确认（HTTP 409 owner_confirmation_required）：\n$confirmationMessage",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = confirmChecked,
                            enabled = !busy,
                            onCheckedChange = { if (!busy && !isBusy()) confirmChecked = it },
                        )
                        Text(
                            text = if (toOwner) {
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
            fun canSubmit() = !busy && (confirmationMessage == null || confirmChecked)
            Button(
                enabled = canSubmit(),
                onClick = {
                    if (!canSubmit() || isBusy() || roleDraft.value != selectedRole) return@Button
                    val confirmed = confirmationMessage != null && confirmChecked
                    onSubmit(selectedRole, confirmed && toOwner, confirmed && !toOwner) { message ->
                        confirmationMessage = message
                        confirmChecked = false
                    }
                },
            ) {
                Text(
                    when {
                        busy -> "提交中…"
                        confirmationMessage != null -> "确认覆盖并执行"
                        else -> "保存角色"
                    },
                )
            }
        },
        dismissButton = { TextButton(onClick = { if (!busy && !isBusy()) onDismiss() }, enabled = !busy) { Text("取消") } },
    )
}

@Composable
private fun DeleteUserDialog(
    user: AdminUserSummary,
    busy: Boolean,
    isBusy: () -> Boolean,
    onDismiss: () -> Unit,
    onSubmit: (
        confirmWithoutOwner: Boolean,
        onRequireConfirmation: (message: String) -> Unit,
    ) -> Unit,
) {
    var confirmationMessage by remember(user.userId) { mutableStateOf<String?>(null) }
    var confirmWithoutOwner by remember(user.userId) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!busy && !isBusy()) onDismiss() },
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
                        Checkbox(
                            checked = confirmWithoutOwner,
                            enabled = !busy,
                            onCheckedChange = { if (!busy && !isBusy()) confirmWithoutOwner = it },
                        )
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
            val canSubmit = !busy && (!awaitingConfirm || confirmWithoutOwner)
            Button(
                enabled = canSubmit,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                onClick = {
                    if (!canSubmit || isBusy()) return@Button
                    onSubmit(awaitingConfirm && confirmWithoutOwner) { message ->
                        confirmationMessage = message
                        confirmWithoutOwner = false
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
        dismissButton = { TextButton(onClick = { if (!busy && !isBusy()) onDismiss() }, enabled = !busy) { Text("取消") } },
    )
}
