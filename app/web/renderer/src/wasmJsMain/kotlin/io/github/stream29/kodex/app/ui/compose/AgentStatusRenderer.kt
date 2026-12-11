package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.agent.contract.AgentWorkspaceSyncState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.cli.app.AgentEnvironmentStatus
import io.github.stream29.kodex.cli.app.AgentHistorySeparatorRenderer
import io.github.stream29.kodex.cli.app.AgentStatusMetrics
import io.github.stream29.kodex.cli.app.AgentStatusRenderer
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationMenu
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationMenuContent
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeMenuEntry
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.cli.workingdirectory.workspaceDirectoryButtonLabel
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import androidx.compose.material3.Text as MaterialText

internal val LocalFlatStatusControls = staticCompositionLocalOf { false }

@Composable
internal fun rememberComposeAgentStatusRenderer(
    workspaceSyncState: AgentWorkspaceSyncState = AgentWorkspaceSyncState.Synced,
    onRetryWorkspaceSync: () -> Unit = {},
    heroComposer: Boolean = false,
    onOperationFailure: (Throwable) -> Unit = { throw it },
    isConfigurationCurrent: () -> Boolean = { true },
): AgentStatusRenderer {
    val currentSyncState = rememberUpdatedState(workspaceSyncState)
    val currentRetry = rememberUpdatedState(onRetryWorkspaceSync)
    val report = rememberUpdatedState(onOperationFailure)
    val configurationCurrent = rememberUpdatedState(isConfigurationCurrent)
    return remember(heroComposer) {
        ComposeAgentStatusRenderer(currentSyncState, currentRetry, heroComposer, report, configurationCurrent)
    }
}

@Composable
internal fun rememberComposeAgentHistorySeparatorRenderer(): AgentHistorySeparatorRenderer =
    remember { ComposeAgentHistorySeparatorRenderer() }

@Composable
internal fun RuntimeConfigurationFields(menu: RuntimeConfigurationMenu, enabled: Boolean = true) {
    menu.controls.forEachIndexed { index, control ->
        key(control.id) {
            RuntimeMenuButton(
                field = control.fieldLabel,
                label = control.triggerLabel,
                roots = control.roots,
                enabled = enabled && control.enabled,
                warning = control.warning,
                modifier = if (index == 0) Modifier.layoutId(StatusBarRuntimePairStart) else Modifier,
            )
        }
    }
}

@Composable
internal fun RuntimeMenuButton(
    field: String,
    label: String,
    roots: List<RuntimeMenuEntry>,
    enabled: Boolean,
    modifier: Modifier,
    fillWidth: Boolean = false,
    warning: Boolean = false,
) {
    var expanded by remember { mutableStateOf(false) }
    // RuntimeConfigurationMenuContent keys this renderer invocation by its borrowed VM.
    val owner = remember { Any() }
    val triggerFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val available by rememberUpdatedState(enabled)
    val colors = MaterialTheme.colorScheme
    val flat = LocalFlatStatusControls.current
    Box(modifier) {
        CompactTextButton(
            onClick = { expanded = true }, enabled = enabled && roots.isNotEmpty(),
            shape = if (flat) RoundedCornerShape(50) else RoundedCornerShape(8.dp),
            colors = ButtonDefaults.textButtonColors(
                containerColor = when {
                    warning -> colors.errorContainer.copy(alpha = 0.45f)
                    flat -> Color.Transparent
                    else -> colors.surfaceContainer
                },
                contentColor = when {
                    warning -> colors.onErrorContainer
                    flat -> colors.onSurfaceVariant
                    else -> colors.onSurface
                },
                disabledContainerColor = if (warning) colors.errorContainer.copy(alpha = 0.45f) else Color.Transparent,
                disabledContentColor = if (warning) colors.onErrorContainer else colors.onSurface.copy(alpha = 0.38f),
            ),
            border = if (flat && !warning) null else BorderStroke(
                1.dp, if (warning) colors.error.copy(alpha = 0.5f) else colors.outlineVariant.copy(alpha = 0.6f),
            ),
            modifier = (if (fillWidth) Modifier.fillMaxWidth() else Modifier)
                .focusRequester(triggerFocus)
                .semantics { contentDescription = "$field: $label" },
        ) {
            MaterialText(
                label,
                modifier = if (fillWidth) Modifier.weight(1f) else Modifier,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                ToolWindowIcon.ChevronDown.vector,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = if (warning) colors.onErrorContainer else colors.onSurfaceVariant,
            )
        }
        RuntimeCascadeMenu(
            owner = owner,
            field = field,
            roots = roots,
            enabled = enabled,
            expanded = expanded,
            onDismiss = { expanded = false },
            restoreTriggerFocus = {
                scope.launch {
                    // Let the underlying DOM editor finish its ordinary overlay restoration
                    // before taking focus for the menu's explicit keyboard return target.
                    withFrameNanos { }
                    withFrameNanos { }
                    if (available && !expanded) triggerFocus.requestFocus()
                }
            },
        )
    }
}

private class ComposeAgentStatusRenderer(
    private val workspaceSyncState: State<AgentWorkspaceSyncState>,
    private val onRetryWorkspaceSync: State<() -> Unit>,
    private val heroComposer: Boolean,
    private val onOperationFailure: State<(Throwable) -> Unit>,
    private val isConfigurationCurrent: State<() -> Boolean>,
) : AgentStatusRenderer {
    @Composable
    override fun Frame(regular: @Composable () -> Unit, settings: @Composable () -> Unit) {
        StatusBarLayout(regular, settings)
    }

    @Composable
    override fun Text(value: String) {
        val colors = MaterialTheme.colorScheme
        Box(Modifier.defaultMinSize(minHeight = 32.dp), contentAlignment = Alignment.CenterStart) {
            MaterialText(
                value,
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
            )
        }
    }

    @Composable
    override fun Metrics(metrics: AgentStatusMetrics) {
        val label = metrics.fullLabel()
        if (label.isNotEmpty()) ToolWindowTooltip(metrics.tooltipText()) { Text(label) }
    }

    @Composable
    override fun Action(label: String, enabled: Boolean, onClick: () -> Unit) {
        val colors = MaterialTheme.colorScheme
        CompactTextButton(
            onClick = onClick,
            enabled = enabled,
            colors = ButtonDefaults.textButtonColors(
                containerColor = colors.surfaceContainerLow,
                contentColor = colors.primary,
            ),
        ) { MaterialText(label) }
    }

    @Composable
    override fun Configuration(viewModel: RuntimeConfigurationViewModel) {
        RuntimeConfigurationMenuContent(
            viewModel,
            filterRuntimeConfigurationFailure(onOperationFailure.value),
            isConfigurationCurrent.value,
        ) { menu ->
            RuntimeConfigurationFields(menu)
        }
    }

    @Composable
    override fun Environment(environment: AgentEnvironmentStatus) {
        val colors = MaterialTheme.colorScheme
        val isOffline = environment.status == EnvironmentStatus.Offline
        val isRevoked = environment.status == EnvironmentStatus.Revoked
        val statusText = environment.status.statusLabel()
        val containerColor = when {
            isRevoked -> colors.errorContainer
            isOffline -> colors.errorContainer.copy(alpha = 0.45f)
            else -> colors.surfaceContainerHigh
        }
        val contentColor = when {
            isRevoked || isOffline -> colors.onErrorContainer
            else -> colors.onSurfaceVariant
        }
        val dotColor = environmentStatusDotColor(environment.status, colors)
        val badgeText = when {
            isOffline || isRevoked -> "env: ${environment.displayName} ($statusText)"
            else -> "env: ${environment.displayName}"
        }
        Surface(
            shape = RoundedCornerShape(4.dp),
            color = containerColor,
            modifier = Modifier
                .defaultMinSize(minHeight = 32.dp)
                .semantics(mergeDescendants = true) {
                    contentDescription = "Environment: ${environment.displayName} ($statusText)"
                    stateDescription = statusText
                },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                EnvironmentStatusDot(dotColor)
                MaterialText(
                    text = badgeText,
                    style = MaterialTheme.typography.labelLarge,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }

    @Composable
    override fun EnvironmentSelector(
        selectedEnvironmentId: String,
        environments: List<EnvironmentDescriptor>,
        onSelectEnvironment: (String) -> Unit,
    ) {
        val resolvedId = selectedEnvironmentId.trim()
        val selectedDescriptor = environments.firstOrNull { it.environmentId.value == resolvedId }
        val displayName = selectedDescriptor?.displayName?.takeIf(String::isNotBlank)
            ?: resolvedId.ifEmpty { "No daemon selected" }
        val status = selectedDescriptor?.status
        val statusText = status.statusLabel()
        val onlineEnvironments = environments.filter { it.status == EnvironmentStatus.Online }
        val enabled = onlineEnvironments.isNotEmpty()
        var expanded by remember { mutableStateOf(false) }
        var mounted by remember { mutableStateOf(true) }
        val currentOnline by rememberUpdatedState(onlineEnvironments)
        val currentSelect by rememberUpdatedState(onSelectEnvironment)
        val triggerFocus = remember { FocusRequester() }
        val scope = rememberCoroutineScope()
        DisposableEffect(Unit) { onDispose { mounted = false } }
        LaunchedEffect(enabled) { if (!enabled) expanded = false }
        fun restoreTrigger() {
            scope.launch {
                withFrameNanos { }
                withFrameNanos { }
                if (mounted && currentOnline.isNotEmpty() && !expanded) {
                    try { triggerFocus.requestFocus() } catch (_: IllegalStateException) { }
                }
            }
        }
        val colors = MaterialTheme.colorScheme
        Box {
            CompactTextButton(
                onClick = { expanded = true },
                enabled = enabled,
                modifier = Modifier.focusRequester(triggerFocus).semantics {
                    contentDescription = if (resolvedId.isEmpty()) displayName else "Environment: $displayName ($statusText)"
                    if (resolvedId.isNotEmpty()) stateDescription = statusText
                },
            ) {
                EnvironmentStatusDot(environmentStatusDotColor(status, colors))
                Spacer(Modifier.width(6.dp))
                MaterialText(
                    text = if (resolvedId.isEmpty()) displayName else "$displayName ($statusText)",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            EditorDropdownMenu(
                expanded = expanded,
                onDismissRequest = {
                    expanded = false
                    restoreTrigger()
                },
            ) {
                val initialFocusKey = (onlineEnvironments.firstOrNull { it.environmentId.value == resolvedId }
                    ?: onlineEnvironments.firstOrNull())?.environmentId?.value
                onlineEnvironments.forEach { env ->
                    val envId = env.environmentId.value
                    key(envId) {
                        val isSelected = envId == resolvedId
                        val optionName = env.displayName.ifBlank { envId }
                        val optionStatus = env.status.statusLabel()
                        val details = buildList {
                            add(env.osPlatform.platformLabel())
                            if (env.hostname.isNotBlank()) add(env.hostname)
                            add(optionStatus)
                        }.joinToString("\n")
                        EnvironmentDropdownItem(
                            environmentId = envId,
                            displayName = optionName,
                            details = details,
                            status = env.status,
                            selected = isSelected,
                            autoFocus = envId == initialFocusKey,
                            enabled = expanded,
                            onClick = {
                                if (mounted && expanded && currentOnline.any { it.environmentId.value == envId }) {
                                    expanded = false
                                    currentSelect(envId)
                                    restoreTrigger()
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    @Composable
    override fun Directory(directory: String, onBrowse: () -> Unit) {
        val colors = MaterialTheme.colorScheme
        val flat = LocalFlatStatusControls.current
        CompactTextButton(
            onClick = onBrowse, enabled = LocalGraphicalHostCapabilities.current.directoryBrowsing,
            shape = if (flat) RoundedCornerShape(50) else RoundedCornerShape(8.dp),
            colors = ButtonDefaults.textButtonColors(
                containerColor = if (flat) Color.Transparent else colors.surfaceContainerLow,
                contentColor = if (flat) colors.onSurfaceVariant else colors.onSurface,
            ),
            border = if (flat) null else BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.6f)),
            modifier = Modifier
                .semantics { contentDescription = "Working directory: $directory" },
        ) {
            MaterialText(directory, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    @Composable
    override fun Workspace(
        environmentName: String?, directory: String, status: EnvironmentStatus?, onBrowse: () -> Unit,
    ) {
        val syncState = workspaceSyncState.value
        val isSynced = syncState is AgentWorkspaceSyncState.Synced
        val isUnsynced = syncState is AgentWorkspaceSyncState.Unsynced
        val isRefreshing = syncState is AgentWorkspaceSyncState.Refreshing
        val label = workspaceDirectoryButtonLabel(environmentName, directory).ifBlank { "Select directory" }
        val warning = status == EnvironmentStatus.Offline || status == EnvironmentStatus.Revoked || isUnsynced
        val colors = MaterialTheme.colorScheme
        val flat = LocalFlatStatusControls.current
        val canBrowse = LocalGraphicalHostCapabilities.current.directoryBrowsing && isSynced
        val syncLabel = when (syncState) {
            AgentWorkspaceSyncState.Synced -> null
            AgentWorkspaceSyncState.Refreshing -> "Refreshing"
            is AgentWorkspaceSyncState.Unsynced -> "Unsynced"
        }
        val stateDesc = listOfNotNull(status?.statusLabel(), syncLabel).joinToString(", ").ifEmpty { null }
        val button: @Composable () -> Unit = {
            CompactTextButton(
                onClick = { if (workspaceSyncState.value is AgentWorkspaceSyncState.Synced) onBrowse() },
                enabled = canBrowse,
                shape = if (flat) RoundedCornerShape(50) else RoundedCornerShape(8.dp),
                colors = ButtonDefaults.textButtonColors(
                    containerColor = when {
                        warning -> colors.errorContainer.copy(alpha = 0.45f)
                        flat -> Color.Transparent
                        else -> colors.surfaceContainerLow
                    },
                    contentColor = when {
                        warning -> colors.onErrorContainer
                        flat -> colors.onSurfaceVariant
                        else -> colors.onSurface
                    },
                    disabledContainerColor = when {
                        isUnsynced -> colors.errorContainer.copy(alpha = 0.35f)
                        isRefreshing -> if (flat) Color.Transparent else colors.surfaceContainerLow
                        else -> Color.Transparent
                    },
                    disabledContentColor = when {
                        isUnsynced -> colors.onErrorContainer
                        isRefreshing -> colors.onSurfaceVariant
                        else -> colors.onSurface.copy(alpha = 0.38f)
                    },
                ),
                border = if (flat && !warning) null else BorderStroke(
                    1.dp,
                    if (warning) colors.error.copy(alpha = 0.5f) else colors.outlineVariant.copy(alpha = 0.6f),
                ),
                modifier = Modifier.semantics {
                    contentDescription = "Working directory: $label"
                    if (stateDesc != null) stateDescription = stateDesc
                },
            ) {
                if (status != null) {
                    EnvironmentStatusDot(environmentStatusDotColor(status, colors))
                    Spacer(Modifier.width(6.dp))
                }
                MaterialText(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (isUnsynced || isRefreshing) {
            val tip = if (isUnsynced) {
                "Workspace is unsynced. Retry workspace sync before changing the working directory."
            } else {
                "Refreshing workspace…"
            }
            ToolWindowTooltip(tip) { button() }
        } else {
            button()
        }
        when (syncState) {
            AgentWorkspaceSyncState.Synced -> Unit
            AgentWorkspaceSyncState.Refreshing -> WorkspaceSyncStatusPill(
                summary = "Refreshing workspace…",
                tooltip = "Refreshing workspace…",
                isError = false,
                retryEnabled = false,
                onRetry = {},
            )
            is AgentWorkspaceSyncState.Unsynced -> {
                val summary = formatWorkspaceUnsyncedSummary(syncState)
                val detail = formatWorkspaceUnsyncedDetail(syncState)
                WorkspaceSyncStatusPill(
                    summary = summary,
                    tooltip = detail,
                    isError = true,
                    retryEnabled = true,
                    onRetry = {
                        if (workspaceSyncState.value is AgentWorkspaceSyncState.Unsynced) {
                            onRetryWorkspaceSync.value()
                        }
                    },
                )
            }
        }
    }

    @Composable
    override fun Settings(onOpen: () -> Unit) {
        if (heroComposer) SettingsEntry(onOpen, label = "Session settings", iconOnly = true)
        else SettingsEntry(onOpen, Modifier.semantics { contentDescription = "Session settings" })
    }
}

private class ComposeAgentHistorySeparatorRenderer : AgentHistorySeparatorRenderer {
    @Composable
    override fun Separator(label: String?, showScrollToLatest: Boolean, onScrollToLatest: () -> Unit) {
        ComposeHistorySeparator(label, showScrollToLatest, "Scroll to latest", onScrollToLatest)
    }
}

@Composable
internal fun ComposeHistorySeparator(
    label: String?,
    showScrollToLatest: Boolean,
    actionDescription: String,
    onScrollToLatest: () -> Unit,
) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val gap = if (showScrollToLatest) minOf(maxWidth, 40.dp) else 0.dp
            val labelWidth = if (showScrollToLatest) ((maxWidth - gap) / 2).coerceAtLeast(0.dp) else maxWidth
            Row(Modifier.fillMaxWidth().align(Alignment.Center), verticalAlignment = Alignment.CenterVertically) {
                HorizontalDivider(Modifier.weight(1f).testTag("history-separator-left"))
                if (showScrollToLatest) {
                    Spacer(Modifier.width(gap))
                    HorizontalDivider(Modifier.weight(1f).testTag("history-separator-right"))
                }
            }
            if (label != null) {
                MaterialText(
                    label,
                    modifier = Modifier.align(Alignment.CenterStart).widthIn(max = labelWidth)
                        .background(MaterialTheme.colorScheme.surface),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (showScrollToLatest) {
                var focused by remember { mutableStateOf(false) }
                CompactTextButton(
                    onClick = onScrollToLatest,
                    modifier = Modifier.align(Alignment.Center).width(gap)
                        .onFocusChanged { focused = it.isFocused }
                        .border(1.dp, if (focused) MaterialTheme.colorScheme.primary else Color.Transparent)
                        .semantics { contentDescription = actionDescription },
                ) { MaterialText("↓") }
            }
        }
}

@Composable
internal fun EnvironmentStatusDot(color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(6.dp)
            .background(color, CircleShape),
    )
}

internal fun environmentStatusDotColor(status: EnvironmentStatus?, colors: ColorScheme): Color = when (status) {
    EnvironmentStatus.Online -> colors.primary
    EnvironmentStatus.Offline, EnvironmentStatus.Revoked -> colors.error
    null -> colors.outline
}

internal fun EnvironmentStatus?.statusLabel(): String = when (this) {
    EnvironmentStatus.Online -> "Online"
    EnvironmentStatus.Offline -> "Offline"
    EnvironmentStatus.Revoked -> "Revoked"
    null -> "Unknown"
}

private fun OsPlatform.platformLabel(): String = when (this) {
    OsPlatform.Linux -> "Linux"
    OsPlatform.Macos -> "macOS"
    OsPlatform.Windows -> "Windows"
}

@Composable
private fun EnvironmentDropdownItem(
    environmentId: String,
    displayName: String,
    details: String,
    status: EnvironmentStatus,
    selected: Boolean,
    autoFocus: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val admitted by rememberUpdatedState(enabled)
    val invoke by rememberUpdatedState(onClick)
    var focused by remember { mutableStateOf(false) }
    var mounted by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { mounted = false } }
    val colors = MaterialTheme.colorScheme
    val isWarning = status == EnvironmentStatus.Offline || status == EnvironmentStatus.Revoked
    Row(
        modifier = rememberInitialFocusModifier(autoFocus, enabled)
            .fillMaxWidth()
            .widthIn(min = 200.dp, max = 360.dp)
            .defaultMinSize(minHeight = 36.dp)
            .onFocusChanged { focused = it.isFocused }
            .border(
                width = 1.dp,
                color = if (focused && enabled) colors.primary else Color.Transparent,
                shape = RoundedCornerShape(4.dp),
            )
            .semantics {
                this.contentDescription = "Select environment $environmentId: $displayName ($details)"
                this.selected = selected
            }
            .clickable(enabled = enabled, role = Role.Button) { if (mounted && admitted) invoke() }
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EnvironmentStatusDot(environmentStatusDotColor(status, colors))
        Column(Modifier.weight(1f)) {
            MaterialText(
                text = displayName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                color = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.38f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            MaterialText(
                text = details,
                style = MaterialTheme.typography.bodySmall,
                color = if (isWarning) colors.error else colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) {
            MaterialText(
                text = "✓",
                style = MaterialTheme.typography.labelLarge,
                color = colors.primary,
            )
        }
    }
}

internal fun filterRuntimeConfigurationFailure(onOperationFailure: (Throwable) -> Unit): (Throwable) -> Unit = { failure ->
    if (failure !is IllegalStateException || failure.message != "Configuration applied.") {
        onOperationFailure(failure)
    }
}

internal fun formatWorkspaceUnsyncedSummary(state: AgentWorkspaceSyncState.Unsynced): String {
    val code = state.errorCode?.trim()?.takeIf(String::isNotBlank)
    val requestId = state.requestId?.trim()?.takeIf(String::isNotBlank)
    val meta = listOfNotNull(
        code,
        requestId?.let { "req $it" },
    ).joinToString(", ")
    return if (meta.isEmpty()) "Workspace unsynced" else "Workspace unsynced ($meta)"
}

internal fun formatWorkspaceUnsyncedDetail(state: AgentWorkspaceSyncState.Unsynced): String {
    val detail = state.detail.trim()
    val code = state.errorCode?.trim()?.takeIf(String::isNotBlank)
    val requestId = state.requestId?.trim()?.takeIf(String::isNotBlank)
    val extras = buildList {
        if (code != null && !detail.contains(code, ignoreCase = true)) add(code)
        if (requestId != null && !detail.contains(requestId, ignoreCase = true)) add("request $requestId")
    }
    return if (extras.isEmpty()) detail else "$detail (${extras.joinToString(", ")})"
}

@Composable
internal fun WorkspaceSyncStatusPill(
    summary: String,
    tooltip: String,
    isError: Boolean,
    retryEnabled: Boolean,
    onRetry: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val containerColor = if (isError) colors.errorContainer.copy(alpha = 0.45f) else colors.surfaceContainerHigh
    val contentColor = if (isError) colors.onErrorContainer else colors.onSurfaceVariant
    val borderColor = if (isError) colors.error.copy(alpha = 0.5f) else colors.outlineVariant.copy(alpha = 0.6f)
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.defaultMinSize(minHeight = 32.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 8.dp, end = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!isError) {
                Icon(
                    ToolWindowIcon.Refresh.vector,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = contentColor,
                )
            }
            Box(Modifier.weight(1f, fill = false)) {
                ToolWindowTooltip(tooltip) {
                    MaterialText(
                        text = summary,
                        style = MaterialTheme.typography.labelMedium,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics {
                            contentDescription = "Workspace sync status: $summary"
                            stateDescription = tooltip
                        },
                    )
                }
            }
            CompactTextButton(
                onClick = onRetry,
                enabled = retryEnabled,
                shape = RoundedCornerShape(6.dp),
                colors = ButtonDefaults.textButtonColors(
                    containerColor = Color.Transparent,
                    contentColor = contentColor,
                    disabledContentColor = contentColor.copy(alpha = 0.5f),
                ),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.semantics {
                    contentDescription = "Retry workspace sync"
                },
            ) {
                MaterialText("Retry", maxLines = 1)
            }
        }
    }
}
