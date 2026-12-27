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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class AdminAuthPhase {
    Checking,
    Unauthenticated,
    Authenticated,
}

@Composable
internal fun AdminApp(version: String) {
    val scope = rememberCoroutineScope()
    var authPhase by remember { mutableStateOf(AdminAuthPhase.Checking) }
    var sessionStatus by remember { mutableStateOf<AdminSessionStatus?>(null) }
    var remainingSeconds by remember { mutableStateOf<Long?>(null) }
    var authError by remember { mutableStateOf<String?>(null) }
    var loginBusy by remember { mutableStateOf(false) }

    var activeTab by remember { mutableStateOf(AdminNavTab.Overview) }
    var pendingTenantUserFilter by remember { mutableStateOf<TenantId?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    val api = remember {
        AdminApiClient(
            onUnauthenticated = {
                sessionStatus = null
                remainingSeconds = null
                authPhase = AdminAuthPhase.Unauthenticated
                authError = "管理会话已过期或已注销，请重新登录。"
            },
        )
    }

    suspend fun refreshSession() {
        authPhase = AdminAuthPhase.Checking
        authError = null
        try {
            val status = api.getSession()
            if (status.authenticated) {
                sessionStatus = status
                remainingSeconds = status.remainingSeconds
                authPhase = AdminAuthPhase.Authenticated
            } else {
                sessionStatus = null
                remainingSeconds = null
                authPhase = AdminAuthPhase.Unauthenticated
            }
        } catch (failure: AdminApiException) {
            authPhase = AdminAuthPhase.Unauthenticated
            authError = failure.message
        }
    }

    LaunchedEffect(Unit) {
        refreshSession()
    }

    LaunchedEffect(authPhase, sessionStatus) {
        if (authPhase != AdminAuthPhase.Authenticated) return@LaunchedEffect
        while (true) {
            delay(1_000L)
            val current = remainingSeconds ?: continue
            if (current <= 0L) {
                sessionStatus = null
                remainingSeconds = null
                authPhase = AdminAuthPhase.Unauthenticated
                authError = "管理会话已到期，请重新登录。"
                break
            }
            remainingSeconds = current - 1L
        }
    }

    when (authPhase) {
        AdminAuthPhase.Checking -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("正在校验管理会话…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        AdminAuthPhase.Unauthenticated -> {
            AdminLoginGate(
                version = version,
                errorMessage = authError,
                busy = loginBusy,
                onRetrySession = { scope.launch { refreshSession() } },
                onSubmitToken = { rawToken ->
                    scope.launch {
                        loginBusy = true
                        authError = null
                        try {
                            val status = api.login(rawToken)
                            if (status.authenticated) {
                                sessionStatus = status
                                remainingSeconds = status.remainingSeconds
                                feedback = null
                                authPhase = AdminAuthPhase.Authenticated
                            } else {
                                authError = "登录未返回有效会话，请重试。"
                            }
                        } catch (failure: AdminApiException) {
                            authError = failure.message
                        } finally {
                            loginBusy = false
                        }
                    }
                },
            )
        }

        AdminAuthPhase.Authenticated -> {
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
                                OutlinedButton(onClick = {
                                    scope.launch {
                                        runCatching { api.logout() }
                                        sessionStatus = null
                                        remainingSeconds = null
                                        feedback = null
                                        authError = null
                                        authPhase = AdminAuthPhase.Unauthenticated
                                    }
                                }) { Text("登出") }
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
                                    activeTab = AdminNavTab.entries.first { it.name == key }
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
                            onDismiss = { feedback = null },
                        )
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when (activeTab) {
                        AdminNavTab.Overview -> OverviewView(
                            api = api,
                            onFeedback = { msg, err -> feedback = msg to err },
                        )
                        AdminNavTab.Tenants -> TenantsView(
                            api = api,
                            onFeedback = { msg, err -> feedback = msg to err },
                            onOpenTenantUsers = { tenantId ->
                                pendingTenantUserFilter = tenantId
                                activeTab = AdminNavTab.Users
                            },
                        )
                        AdminNavTab.Users -> UsersView(
                            api = api,
                            initialTenantFilter = pendingTenantUserFilter,
                            onClearInitialTenantFilter = { pendingTenantUserFilter = null },
                            onFeedback = { msg, err -> feedback = msg to err },
                        )
                        AdminNavTab.OpsAndAudit -> OpsAndAuditView(
                            api = api,
                            onFeedback = { msg, err -> feedback = msg to err },
                        )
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
