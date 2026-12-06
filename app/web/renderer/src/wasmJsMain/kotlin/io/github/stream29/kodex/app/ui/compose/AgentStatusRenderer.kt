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
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.cli.app.AgentEnvironmentStatus
import io.github.stream29.kodex.cli.app.AgentHistorySeparatorRenderer
import io.github.stream29.kodex.cli.app.AgentStatusRenderer
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationMenu
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationMenuContent
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeMenuEntry
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.formatWorkspaceDirectory
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import androidx.compose.material3.Text as MaterialText

internal val LocalFlatStatusControls = staticCompositionLocalOf { false }

@Composable
internal fun rememberComposeAgentStatusRenderer(): AgentStatusRenderer =
    remember { ComposeAgentStatusRenderer() }

@Composable
internal fun rememberComposeAgentHistorySeparatorRenderer(): AgentHistorySeparatorRenderer =
    remember { ComposeAgentHistorySeparatorRenderer() }

@Composable
internal fun RuntimeConfigurationFields(menu: RuntimeConfigurationMenu, enabled: Boolean = true) {
    RuntimeMenuButton("Runtime model", menu.modelLabel, menu.models, enabled, Modifier.layoutId(StatusBarRuntimePairStart))
    RuntimeMenuButton("Questions", menu.modeLabel, menu.modes, enabled, Modifier)
}

@Composable
internal fun RuntimeMenuButton(
    field: String, label: String, roots: List<RuntimeMenuEntry>, enabled: Boolean, modifier: Modifier,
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
                containerColor = if (flat) Color.Transparent else colors.surfaceContainerLow,
                contentColor = if (flat) colors.onSurfaceVariant else colors.onSurface,
            ),
            border = if (flat) null else BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.6f)),
            modifier = Modifier
                .focusRequester(triggerFocus)
                .semantics { contentDescription = "$field: $label" },
        ) {
            MaterialText(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.width(4.dp))
            Icon(
                ToolWindowIcon.ChevronDown.vector,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = colors.onSurfaceVariant,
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

private class ComposeAgentStatusRenderer : AgentStatusRenderer {
    @Composable
    override fun Frame(regular: @Composable () -> Unit, settings: @Composable () -> Unit) {
        StatusBarLayout(regular, settings)
    }

    @Composable
    override fun Text(value: String) {
        val colors = MaterialTheme.colorScheme
        val tokenTip = value.removeSuffix("t").toLongOrNull()?.let { "Context window: $it tokens" }
        val badge: @Composable () -> Unit = {
            Box(Modifier.defaultMinSize(minHeight = 32.dp), contentAlignment = Alignment.CenterStart) {
                MaterialText(
                    value,
                    style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                )
            }
        }
        if (tokenTip != null) {
            ToolWindowTooltip(tokenTip) { badge() }
        } else {
            badge()
        }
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
        RuntimeConfigurationMenuContent(viewModel) { menu ->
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
            isOffline || isRevoked -> "env: ${environment.displayName} · $statusText"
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
                    text = if (resolvedId.isEmpty()) displayName else "$displayName · $statusText",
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
                        }.joinToString(" · ")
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
        val label = formatWorkspaceDirectory(environmentName, directory).ifBlank { "Select directory" }
        val warning = status == EnvironmentStatus.Offline || status == EnvironmentStatus.Revoked
        val colors = MaterialTheme.colorScheme
        val flat = LocalFlatStatusControls.current
        CompactTextButton(
            onClick = onBrowse, enabled = LocalGraphicalHostCapabilities.current.directoryBrowsing,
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
            ),
            border = if (flat && !warning) null else BorderStroke(
                1.dp,
                if (warning) colors.error.copy(alpha = 0.5f) else colors.outlineVariant.copy(alpha = 0.6f),
            ),
            modifier = Modifier.semantics {
                contentDescription = "Working directory: $label"
                if (status != null) stateDescription = status.statusLabel()
            },
        ) {
            MaterialText(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    @Composable
    override fun Settings(onOpen: () -> Unit) {
        SettingsEntry(onOpen, Modifier.semantics { contentDescription = "Session settings" })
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
