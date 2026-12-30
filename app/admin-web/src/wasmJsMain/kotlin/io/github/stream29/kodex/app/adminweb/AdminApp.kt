@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.adminweb

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.admin.contract.AdminSessionStatus
import io.github.stream29.kodex.identity.TenantId
import kotlin.time.TimeSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private enum class AdminAuthPhase {
    Checking,
    Unauthenticated,
    Authenticated,
}

private enum class AdminAuthOperation {
    CheckingSession,
    LoggingIn,
    LoggingOut,
}

private class AuthOpSequence {
    var value: Long = 0L
}

@Composable
internal fun AdminApp(version: String) {
    val scope = rememberCoroutineScope()
    val authMutex = remember { Mutex() }
    val authOpSeq = remember { AuthOpSequence() }
    var activeAuthOp by remember { mutableStateOf<AdminAuthOperation?>(null) }
    var authPhase by remember { mutableStateOf(AdminAuthPhase.Checking) }
    var sessionEpoch by remember { mutableLongStateOf(0L) }
    var sessionStatus by remember { mutableStateOf<AdminSessionStatus?>(null) }
    var remainingSeconds by remember { mutableStateOf<Long?>(null) }
    var authError by remember { mutableStateOf<String?>(null) }

    var activeTab by remember { mutableStateOf(AdminNavTab.Overview) }
    var pendingTenantUserFilter by remember { mutableStateOf<TenantId?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    fun clearSessionAndAdvanceEpoch(
        nextPhase: AdminAuthPhase,
        nextError: String?,
    ): Long {
        sessionEpoch += 1L
        sessionStatus = null
        remainingSeconds = null
        pendingTenantUserFilter = null
        feedback = null
        authError = nextError
        authPhase = nextPhase
        return sessionEpoch
    }

    fun applyAuthenticatedStatus(status: AdminSessionStatus) {
        val remaining = status.remainingSeconds
        if (remaining != null && remaining <= 0L) {
            clearSessionAndAdvanceEpoch(
                nextPhase = AdminAuthPhase.Unauthenticated,
                nextError = "管理会话已到期，请重新登录。",
            )
            return
        }
        pendingTenantUserFilter = null
        feedback = null
        authError = null
        sessionStatus = status
        remainingSeconds = remaining
        authPhase = AdminAuthPhase.Authenticated
    }

    fun launchAuthOperation(
        op: AdminAuthOperation,
        prepare: () -> Long,
        block: suspend (opEpoch: Long) -> Unit,
    ) {
        if (activeAuthOp != null) return
        activeAuthOp = op
        val myOpId = ++authOpSeq.value
        val opEpoch = prepare()
        scope.launch {
            try {
                authMutex.withLock {
                    currentCoroutineContext().ensureActive()
                    if (opEpoch != sessionEpoch) return@withLock
                    block(opEpoch)
                }
            } finally {
                if (authOpSeq.value == myOpId) {
                    activeAuthOp = null
                }
            }
        }
    }

    val api = remember {
        AdminApiClient(
            currentSessionEpoch = { sessionEpoch },
            onUnauthenticated = { requestEpoch ->
                if (authPhase == AdminAuthPhase.Authenticated && requestEpoch == sessionEpoch) {
                    clearSessionAndAdvanceEpoch(
                        nextPhase = AdminAuthPhase.Unauthenticated,
                        nextError = "管理会话已过期或已注销，请重新登录。",
                    )
                }
            },
        )
    }

    fun refreshSession() {
        if (authPhase == AdminAuthPhase.Authenticated) return
        launchAuthOperation(
            op = AdminAuthOperation.CheckingSession,
            prepare = { clearSessionAndAdvanceEpoch(AdminAuthPhase.Checking, null) },
        ) { opEpoch ->
            try {
                val status = api.getSession()
                currentCoroutineContext().ensureActive()
                if (opEpoch != sessionEpoch) return@launchAuthOperation
                if (status.authenticated) {
                    applyAuthenticatedStatus(status)
                } else {
                    clearSessionAndAdvanceEpoch(
                        nextPhase = AdminAuthPhase.Unauthenticated,
                        nextError = null,
                    )
                }
            } catch (failure: AdminApiException) {
                if (opEpoch != sessionEpoch) return@launchAuthOperation
                clearSessionAndAdvanceEpoch(
                    nextPhase = AdminAuthPhase.Unauthenticated,
                    nextError = failure.message,
                )
            }
        }
    }

    fun submitLogin(rawToken: String) {
        if (authPhase != AdminAuthPhase.Unauthenticated) return
        launchAuthOperation(
            op = AdminAuthOperation.LoggingIn,
            prepare = {
                sessionEpoch += 1L
                authError = null
                sessionEpoch
            },
        ) { opEpoch ->
            try {
                val status = api.login(rawToken)
                currentCoroutineContext().ensureActive()
                if (opEpoch != sessionEpoch) return@launchAuthOperation
                if (status.authenticated) {
                    applyAuthenticatedStatus(status)
                } else {
                    clearSessionAndAdvanceEpoch(
                        nextPhase = AdminAuthPhase.Unauthenticated,
                        nextError = "登录未返回有效会话，请重试。",
                    )
                }
            } catch (failure: AdminApiException) {
                if (opEpoch != sessionEpoch) return@launchAuthOperation
                val message = when {
                    failure.decodeFailed ->
                        "已收到登录响应（HTTP ${failure.status}），但响应体解码失败，请点击“重试会话”核对当前状态。"
                    failure.isOutcomeUnknown ->
                        "登录结果未知（${failure.message}）。请勿盲目重复提交，可先点击“重试会话”核对。"
                    else -> failure.message
                }
                clearSessionAndAdvanceEpoch(
                    nextPhase = AdminAuthPhase.Unauthenticated,
                    nextError = message,
                )
            }
        }
    }

    fun requestLogout() {
        if (authPhase != AdminAuthPhase.Authenticated) return
        launchAuthOperation(
            op = AdminAuthOperation.LoggingOut,
            prepare = { clearSessionAndAdvanceEpoch(AdminAuthPhase.Checking, null) },
        ) { opEpoch ->
            try {
                api.logout()
                currentCoroutineContext().ensureActive()
                if (opEpoch != sessionEpoch) return@launchAuthOperation
                authError = null
                authPhase = AdminAuthPhase.Unauthenticated
            } catch (failure: AdminApiException) {
                if (opEpoch != sessionEpoch) return@launchAuthOperation
                authError = when {
                    failure.isUnauthenticated -> null
                    failure.decodeFailed ->
                        "服务端已响应登出（HTTP ${failure.status}），但响应体解码失败，请按需点击“重试会话”确认。"
                    failure.isOutcomeUnknown ->
                        "本地已退出控制台，但服务端注销结果未知（${failure.message}）。如需确认会话已销毁，请点击“重试会话”。"
                    else ->
                        "本地已退出控制台，但服务端拒绝注销（${failure.message}）。"
                }
                authPhase = AdminAuthPhase.Unauthenticated
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshSession()
    }

    LaunchedEffect(authPhase, sessionEpoch, sessionStatus) {
        if (authPhase != AdminAuthPhase.Authenticated) return@LaunchedEffect
        val effectEpoch = sessionEpoch
        val initialRemaining = sessionStatus?.remainingSeconds ?: return@LaunchedEffect
        if (initialRemaining <= 0L) {
            clearSessionAndAdvanceEpoch(
                nextPhase = AdminAuthPhase.Unauthenticated,
                nextError = "管理会话已到期，请重新登录。",
            )
            return@LaunchedEffect
        }
        remainingSeconds = initialRemaining
        val startedAt = TimeSource.Monotonic.markNow()
        while (true) {
            delay(1_000L)
            if (effectEpoch != sessionEpoch || authPhase != AdminAuthPhase.Authenticated) {
                return@LaunchedEffect
            }
            val elapsed = startedAt.elapsedNow().inWholeSeconds.coerceAtLeast(0L)
            val next = initialRemaining - elapsed
            if (next <= 0L) {
                clearSessionAndAdvanceEpoch(
                    nextPhase = AdminAuthPhase.Unauthenticated,
                    nextError = "管理会话已到期，请重新登录。",
                )
                break
            }
            remainingSeconds = next
        }
    }

    when (authPhase) {
        AdminAuthPhase.Checking -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = if (activeAuthOp == AdminAuthOperation.LoggingOut) "正在退出管理会话…" else "正在校验管理会话…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        AdminAuthPhase.Unauthenticated -> {
            AdminLoginGate(
                version = version,
                errorMessage = authError,
                busy = activeAuthOp != null,
                onRetrySession = { refreshSession() },
                onSubmitToken = { rawToken -> submitLogin(rawToken) },
            )
        }

        AdminAuthPhase.Authenticated -> {
            val authenticatedEpoch = sessionEpoch
            val isCurrentSession: () -> Boolean = {
                authPhase == AdminAuthPhase.Authenticated && sessionEpoch == authenticatedEpoch
            }
            val onSessionFeedback: (String, Boolean) -> Unit = { msg, err ->
                if (isCurrentSession()) {
                    feedback = msg to err
                }
            }
            key(authenticatedEpoch) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text("Kodex 内网管理控制台", style = MaterialTheme.typography.titleMedium)
                                    StatusBadge("v$version", BadgeTone.Info)
                                    StatusBadge("独立同源 Cookie 会话", BadgeTone.Neutral)
                                }
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    val ttl = remainingSeconds
                                    if (ttl != null) {
                                        Text(
                                            text = "会话剩余 ${formatDurationSeconds(ttl)}",
                                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    OutlinedButton(
                                        enabled = activeAuthOp == null,
                                        onClick = {
                                            if (isCurrentSession()) {
                                                requestLogout()
                                            }
                                        },
                                    ) { Text("登出") }
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                SegmentedChoiceRow(
                                    options = AdminNavTab.entries.map { it.name to it.label },
                                    selectedKey = activeTab.name,
                                    onSelect = { key ->
                                        if (isCurrentSession()) {
                                            activeTab = AdminNavTab.entries.first { it.name == key }
                                        }
                                    },
                                )
                            }
                            HorizontalDivider()
                        }
                    }

                    feedback?.let { (message, isError) ->
                        Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)) {
                            FeedbackBanner(
                                message = message,
                                isError = isError,
                                onDismiss = {
                                    if (isCurrentSession()) {
                                        feedback = null
                                    }
                                },
                            )
                        }
                    }

                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        when (activeTab) {
                            AdminNavTab.Overview -> OverviewView(
                                api = api,
                                onFeedback = onSessionFeedback,
                            )
                            AdminNavTab.Tenants -> TenantsView(
                                api = api,
                                onFeedback = onSessionFeedback,
                                onOpenTenantUsers = { tenantId ->
                                    if (isCurrentSession()) {
                                        pendingTenantUserFilter = tenantId
                                        activeTab = AdminNavTab.Users
                                    }
                                },
                            )
                            AdminNavTab.Users -> UsersView(
                                api = api,
                                initialTenantFilter = pendingTenantUserFilter,
                                onClearInitialTenantFilter = {
                                    if (isCurrentSession()) {
                                        pendingTenantUserFilter = null
                                    }
                                },
                                onFeedback = onSessionFeedback,
                            )
                            AdminNavTab.OpsAndAudit -> OpsAndAuditView(
                                api = api,
                                onFeedback = onSessionFeedback,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AdminLoginGate(
    version: String,
    errorMessage: String?,
    busy: Boolean,
    onRetrySession: () -> Unit,
    onSubmitToken: (String) -> Unit,
) {
    var tokenInput by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf<String?>(null) }

    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Surface(
            modifier = Modifier.widthIn(max = 440.dp).fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(
                modifier = Modifier.padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Kodex Admin", style = MaterialTheme.typography.headlineSmall)
                    StatusBadge("v$version", BadgeTone.Info)
                }
                Text(
                    text = "请输入独立运维凭据以换发短时同源 HttpOnly 管理会话 Cookie（与业务 kodex_session 完全隔离）。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val shownError = localError ?: errorMessage
                if (!shownError.isNullOrBlank()) {
                    FeedbackBanner(message = shownError, isError = true, onDismiss = { localError = null })
                }
                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it },
                    label = { Text("运维凭据（Bootstrap Token）") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            val trimmed = tokenInput.trim()
                            if (trimmed.isEmpty()) {
                                localError = "请输入运维凭据。"
                                return@Button
                            }
                            tokenInput = ""
                            localError = null
                            onSubmitToken(trimmed)
                        },
                    ) { Text(if (busy) "验证中…" else "登录") }
                    OutlinedButton(onClick = onRetrySession, enabled = !busy) { Text("重试会话") }
                }
            }
        }
    }
}

private fun formatDurationSeconds(seconds: Long): String {
    val clamped = seconds.coerceAtLeast(0L)
    val mins = clamped / 60L
    val secs = clamped % 60L
    val mm = mins.toString().padStart(2, '0')
    val ss = secs.toString().padStart(2, '0')
    return "$mm:$ss"
}
