@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.AgentWorkspaceSyncState
import io.github.stream29.kodex.app.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.cli.agent.AgentRuntimeControl
import io.github.stream29.kodex.cli.agent.label
import io.github.stream29.kodex.cli.agent.runtimeControl
import io.github.stream29.kodex.cli.app.AgentPageMeasureInputs
import io.github.stream29.kodex.cli.app.AgentStatusMetrics
import io.github.stream29.kodex.cli.app.agentCoreSyncStatusLabel
import io.github.stream29.kodex.cli.app.compactVisible
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationMenuContent
import io.github.stream29.kodex.cli.runtimeconfiguration.runtimeConfigurationLabel
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.formatWorkspaceDirectory
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.effectiveContextWindow
import io.github.stream29.kodex.rpc.models.AgentStateValue
import kotlin.math.roundToLong

@Composable
internal fun ComposeBuiltInSessionConfigBody(
    agent: AgentViewModel,
    onBrowseWorkingDirectory: () -> Unit,
    onOpenSettings: () -> Unit,
    onRetryWorkspaceSync: () -> Unit,
    onOperationFailure: (Throwable) -> Unit,
    isCurrent: () -> Boolean,
) {
    val state by agent.state.collectAsState()
    val coreSync by agent.coreSync.collectAsState()
    val coreReady = coreSync == AgentCoreSyncState.Ready
    val running by agent.running.collectAsState()
    val settings by agent.settings.collectAsState()
    val workspaceSnapshot by agent.workspace.collectAsState()
    val workspaceSyncState by agent.workspaceSyncState.collectAsState()
    val tokenCount by agent.tokenCount.collectAsState()
    val llmRequestMeta by agent.llmRequestMeta.collectAsState()
    val executionUnavailable by agent.executionUnavailable.collectAsState()
    val models by agent.models.collectAsState()
    val latestResponseTpsSample by agent.latestResponseTpsSample.collectAsState()
    val rawEnvironmentId by agent.environmentId.collectAsState()
    val environment by agent.environment.collectAsState()

    val environmentId = (workspaceSnapshot?.environmentId ?: rawEnvironmentId).trim()
    val descriptor = environment?.takeIf { it.environmentId.value == environmentId }
    val effectiveCwd = workspaceSnapshot?.workingDirectory ?: settings.cwd
    val metrics = remember(tokenCount, llmRequestMeta, settings.runner, models, latestResponseTpsSample) {
        sessionConfigStatusMetrics(tokenCount, settings.runner, models, latestResponseTpsSample, llmRequestMeta)
    }

    val colors = MaterialTheme.colorScheme
    val mono = browserMonospaceFontFamily()
    val scroll = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .semantics { contentDescription = "Session config panel" },
    ) {
        ConfigSection("Runtime") {
            executionUnavailable?.let { reason ->
                ExecutionUnavailableBanner(reason)
            }
            RuntimeConfigurationMenuContent(agent.runtimeConfiguration, onOperationFailure, isCurrent) { menu ->
                if (menu.controls.isEmpty() && settings.runner is AgentRunnerSettings.Acp) {
                    Text(
                        "No configurable options reported by this client.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    for (control in menu.controls) {
                        key(control.id) {
                            val fieldTitle = if (control.id == "responses_model") "Model" else control.fieldLabel
                            ConfigField(fieldTitle) {
                                RuntimeMenuButton(
                                    field = control.fieldLabel,
                                    label = control.triggerLabel,
                                    roots = control.roots,
                                    enabled = control.enabled,
                                    modifier = Modifier.fillMaxWidth(),
                                    fillWidth = true,
                                )
                            }
                        }
                    }
                }
            }
        }

        ConfigSectionDivider()

        ConfigSection("Context & Usage") {
            ContextUsageSectionContent(metrics)
            if (coreReady && compactVisible(running)) {
                CompactTextButton(
                    onClick = agent::forceCompact,
                    enabled = sessionCanCompact(state, running),
                    colors = ButtonDefaults.textButtonColors(
                        containerColor = colors.surfaceContainer,
                        contentColor = colors.primary,
                    ),
                    border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.55f)),
                ) {
                    Text("Compact", maxLines = 1)
                }
            }
        }

        ConfigSectionDivider()

        val envName = descriptor?.displayName?.takeIf(String::isNotBlank)
        val status = descriptor?.status
        val isSynced = workspaceSyncState is AgentWorkspaceSyncState.Synced
        val isUnsynced = workspaceSyncState is AgentWorkspaceSyncState.Unsynced
        val isRefreshing = workspaceSyncState is AgentWorkspaceSyncState.Refreshing
        val workspaceLabel = formatWorkspaceDirectory(envName, effectiveCwd).ifBlank { "Select directory" }
        val syncLabel = when (workspaceSyncState) {
            AgentWorkspaceSyncState.Synced -> null
            AgentWorkspaceSyncState.Refreshing -> "Refreshing"
            is AgentWorkspaceSyncState.Unsynced -> "Unsynced"
        }
        val stateDesc = listOfNotNull(status?.statusLabel(), syncLabel).joinToString(", ").ifEmpty { null }
        val canBrowse = LocalGraphicalHostCapabilities.current.directoryBrowsing && isSynced
        val warning = status == EnvironmentStatus.Offline || status == EnvironmentStatus.Revoked || isUnsynced

        ConfigSection(
            title = "Workspace",
            trailing = if (status != null) {
                {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        EnvironmentStatusDot(environmentStatusDotColor(status, colors))
                        Text(
                            status.statusLabel(),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (status == EnvironmentStatus.Online) colors.onSurfaceVariant else colors.error,
                        )
                    }
                }
            } else null,
        ) {
            if (envName != null || environmentId.isNotBlank()) {
                ConfigField("Environment") {
                    Text(
                        envName ?: environmentId,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            ConfigField("Working directory") {
                Text(
                    effectiveCwd.ifBlank { "No directory selected" },
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = mono),
                    color = colors.onSurfaceVariant,
                )
            }
            val browseButton: @Composable () -> Unit = {
                CompactTextButton(
                    onClick = { if (agent.workspaceSyncState.value is AgentWorkspaceSyncState.Synced) onBrowseWorkingDirectory() },
                    enabled = canBrowse,
                    colors = ButtonDefaults.textButtonColors(
                        containerColor = if (warning) colors.errorContainer.copy(alpha = 0.45f) else colors.surfaceContainer,
                        contentColor = if (warning) colors.onErrorContainer else colors.onSurface,
                        disabledContainerColor = if (isUnsynced) colors.errorContainer.copy(alpha = 0.35f) else colors.surfaceContainer,
                        disabledContentColor = if (isUnsynced) colors.onErrorContainer else colors.onSurface.copy(alpha = 0.38f),
                    ),
                    border = BorderStroke(
                        1.dp,
                        if (warning) colors.error.copy(alpha = 0.5f) else colors.outlineVariant.copy(alpha = 0.55f),
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics {
                            contentDescription = "Working directory: $workspaceLabel"
                            if (stateDesc != null) stateDescription = stateDesc
                        },
                ) {
                    if (status != null) {
                        EnvironmentStatusDot(environmentStatusDotColor(status, colors))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        workspaceLabel,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (isUnsynced || isRefreshing) {
                val tip = if (isUnsynced) {
                    "Workspace is unsynced. Retry workspace sync before changing the working directory."
                } else {
                    "Refreshing workspace…"
                }
                ToolWindowTooltip(tip) { browseButton() }
            } else {
                browseButton()
            }
            when (val sync = workspaceSyncState) {
                AgentWorkspaceSyncState.Synced -> Unit
                AgentWorkspaceSyncState.Refreshing -> WorkspaceSyncStatusPill(
                    summary = "Refreshing workspace…",
                    tooltip = "Refreshing workspace…",
                    isError = false,
                    retryEnabled = false,
                    onRetry = {},
                )
                is AgentWorkspaceSyncState.Unsynced -> WorkspaceSyncStatusPill(
                    summary = formatWorkspaceUnsyncedSummary(sync),
                    tooltip = formatWorkspaceUnsyncedDetail(sync),
                    isError = true,
                    retryEnabled = true,
                    onRetry = {
                        if (agent.workspaceSyncState.value is AgentWorkspaceSyncState.Unsynced) {
                            onRetryWorkspaceSync()
                        }
                    },
                )
            }
        }

        ConfigSectionDivider()

        ConfigSection("Session") {
            val reconnecting = agentCoreSyncStatusLabel(coreSync)
            if (reconnecting != null) {
                Text(reconnecting, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            } else {
                val control = state.runtimeControl(running)
                CompactTextButton(
                    onClick = {
                        when (control) {
                            AgentRuntimeControl.Stop -> agent.cancel()
                            AgentRuntimeControl.ClearPending -> agent.clearPending()
                            AgentRuntimeControl.Resume -> agent.resume()
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(
                        containerColor = colors.surfaceContainer,
                        contentColor = colors.primary,
                    ),
                    border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.55f)),
                ) {
                    Text(control.label(), maxLines = 1)
                }
            }
            SettingsEntry(
                onOpen = onOpenSettings,
                modifier = Modifier.semantics { contentDescription = "Session settings" },
                label = "Session settings",
            )
        }
    }
}

@Composable
internal fun ComposeSessionConfigPlaceholder(isNewSession: Boolean) {
    val message = if (isNewSession) {
        "New session configuration is shown directly below the composer. Send your first message to inspect and adjust live session settings here."
    } else {
        "Select an active session to inspect and configure its runtime, context usage, and workspace."
    }
    Box(
        Modifier
            .fillMaxSize()
            .padding(12.dp)
            .semantics { contentDescription = "Session config panel" },
    ) {
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun ComposeBuiltInSessionHeader(
    sessionTitle: String?,
    inputs: AgentPageMeasureInputs,
    workspaceSyncState: AgentWorkspaceSyncState,
    sessionConfigOpen: Boolean,
    onToggleSessionConfig: (() -> Unit)?,
    acpConfigOptions: List<AcpConfigOption> = emptyList(),
    executionUnavailable: ExecutionUnavailableReason? = null,
) {
    val colors = MaterialTheme.colorScheme
    val envDescriptor = inputs.environment?.takeIf { it.environmentId.value == inputs.environmentId }
    val envName = envDescriptor?.displayName?.takeIf(String::isNotBlank)
    val folder = sidebarDirectoryName(inputs.settings.cwd)
    val locationLabel = when {
        envName != null -> "$envName / $folder"
        inputs.settings.cwd.isNotBlank() -> folder
        !sessionTitle.isNullOrBlank() -> sessionTitle
        else -> "Session"
    }
    val runner = inputs.settings.runner
    val modelSummary = remember(runner, acpConfigOptions) {
        sessionHeaderModelSummary(runner, acpConfigOptions)
    }
    val reconnecting = agentCoreSyncStatusLabel(inputs.coreSync)

    SessionHeaderFrame(
        left = {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = colors.surfaceContainer,
                    border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.55f)),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (envDescriptor != null) {
                            EnvironmentStatusDot(environmentStatusDotColor(envDescriptor.status, colors))
                        }
                        Text(
                            locationLabel,
                            modifier = Modifier.avoidSkikoTightTextOverflow(),
                            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp),
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (runner is AgentRunnerSettings.Acp) {
                    HeaderStatusTag("ACP", isError = false)
                }
                executionUnavailable?.let { reason ->
                    ToolWindowTooltip(executionUnavailableDetail(reason)) {
                        HeaderStatusTag(executionUnavailablePillLabel(reason), isError = true)
                    }
                }
                when (workspaceSyncState) {
                    AgentWorkspaceSyncState.Synced -> Unit
                    AgentWorkspaceSyncState.Refreshing -> HeaderStatusTag("Refreshing workspace…", isError = false)
                    is AgentWorkspaceSyncState.Unsynced -> HeaderStatusTag("Workspace unsynced", isError = true)
                }
            }
        },
        right = {
            if (reconnecting != null) {
                Text(
                    reconnecting,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                )
            } else {
                inputs.statusMetrics?.let { metrics ->
                    ToolWindowTooltip(metrics.tooltipText()) {
                        Text(
                            metrics.fullLabel(),
                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }
            SessionConfigToggleChip(
                summary = modelSummary,
                active = sessionConfigOpen,
                onClick = onToggleSessionConfig,
            )
        },
    )
}

@Composable
private fun SessionHeaderFrame(
    left: @Composable () -> Unit,
    right: @Composable RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxWidth()
            .background(colors.surface)
            .semantics { contentDescription = "Session header" },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 38.dp)
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                left()
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = right,
            )
        }
        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
    }
}

@Composable
private fun SessionConfigToggleChip(
    summary: String,
    active: Boolean,
    onClick: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    ToolWindowTooltip("Toggle Session Config") {
        CompactTextButton(
            onClick = { onClick?.invoke() },
            enabled = onClick != null,
            shape = RoundedCornerShape(8.dp),
            colors = ButtonDefaults.textButtonColors(
                containerColor = if (active) colors.secondaryContainer else colors.surfaceContainerLow,
                contentColor = if (active) colors.onSecondaryContainer else colors.onSurface,
                disabledContainerColor = colors.surfaceContainerLow,
                disabledContentColor = colors.onSurfaceVariant,
            ),
            border = if (active) null else BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.65f)),
            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 3.dp),
            modifier = Modifier
                .widthIn(max = 220.dp)
                .semantics {
                    contentDescription = "Toggle Session Config"
                    selected = active
                },
        ) {
            Text(
                summary,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun HeaderStatusTag(
    label: String,
    isError: Boolean,
    awaitingRecovery: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val container = when {
        isError -> colors.errorContainer.copy(alpha = 0.45f)
        awaitingRecovery -> colors.tertiaryContainer
        else -> colors.surfaceContainerHigh
    }
    val content = when {
        isError -> colors.onErrorContainer
        awaitingRecovery -> colors.onTertiaryContainer
        else -> colors.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = container,
        contentColor = content,
    ) {
        Text(
            label,
            Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ContextUsageSectionContent(metrics: AgentStatusMetrics?) {
    val colors = MaterialTheme.colorScheme
    if (metrics == null) {
        Text("No context usage yet.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        return
    }
    val used = metrics.usedTokens
    val window = metrics.effectiveContextWindow
    if (used != null) {
        ToolWindowTooltip(metrics.tooltipText()) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                if (window != null) {
                    val percent = (used * 100.0 / window).roundToLong()
                    val progress = (used.toFloat() / window.toFloat()).coerceIn(0f, 1f)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "${used}t / ${window}t",
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurface,
                        )
                        Text(
                            "$percent%",
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = colors.outline,
                        )
                    }
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(999.dp)),
                        color = colors.primary,
                        trackColor = colors.surfaceContainerHighest,
                    )
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Current context", style = MaterialTheme.typography.labelSmall, color = colors.outline)
                        Text(
                            "${used}t",
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurface,
                        )
                    }
                }
            }
        }
    }
    metrics.latestResponseTpsSample?.let { sample ->
        val tps = (sample.outputTokens * 1_000_000_000.0 / sample.elapsedNanoseconds).roundToLong()
        ToolWindowTooltip(metrics.tooltipText()) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Latest output speed", style = MaterialTheme.typography.labelSmall, color = colors.outline)
                Text(
                    "$tps tps",
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurface,
                )
            }
        }
    }
}

@Composable
private fun ConfigSection(
    title: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            trailing?.invoke()
        }
        content()
    }
}

@Composable
private fun ConfigField(
    label: String,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.outline,
        )
        content()
    }
}

@Composable
private fun ConfigSectionDivider() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
}

@Composable
private fun ExecutionUnavailableBanner(reason: ExecutionUnavailableReason) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = executionUnavailablePillLabel(reason)
        },
        shape = RoundedCornerShape(8.dp),
        color = colors.errorContainer.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, colors.error.copy(alpha = 0.5f)),
    ) {
        Text(
            text = executionUnavailableDetail(reason),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onErrorContainer,
        )
    }
}

private fun executionUnavailablePillLabel(reason: ExecutionUnavailableReason): String = when (reason) {
    is ExecutionUnavailableReason.ProviderUnavailable -> "Provider unavailable"
    is ExecutionUnavailableReason.AcpClientUnavailable -> "ACP client unavailable"
}

private fun executionUnavailableDetail(reason: ExecutionUnavailableReason): String = when (reason) {
    is ExecutionUnavailableReason.ProviderUnavailable ->
        "Bound provider '${reason.providerId}' is unavailable. Switch provider or execution target to continue."
    is ExecutionUnavailableReason.AcpClientUnavailable ->
        "Bound ACP client '${reason.clientConfigId}' is unavailable. Switch ACP client or runner to continue."
}

private fun sessionHeaderModelSummary(
    runner: AgentRunnerSettings,
    acpConfigOptions: List<AcpConfigOption>,
): String = when (runner) {
    is AgentRunnerSettings.Responses -> runtimeConfigurationLabel(
        runner.model, runner.reasoning.effort, runner.serviceTier,
    )
    is AgentRunnerSettings.Acp -> {
        val primary = acpConfigOptions.firstOrNull {
            it.id.contains("model", ignoreCase = true) || it.name.contains("model", ignoreCase = true)
        } ?: acpConfigOptions.firstOrNull()
        primary?.let { opt ->
            val effectiveValue = runner.configOverrides[opt.id] ?: opt.currentValue
            opt.options.firstOrNull { it.value == effectiveValue }?.name?.takeIf(String::isNotBlank)
                ?: effectiveValue.ifBlank { opt.name }
        } ?: runner.clientConfigId.ifBlank { "ACP" }
    }
}

private fun sessionCanCompact(state: AgentStateValue, running: Boolean): Boolean =
    !running && (state == AgentStateValue.UserMessage ||
        state == AgentStateValue.AssistantMessage || state == AgentStateValue.ToolCompleted)

private fun sessionConfigStatusMetrics(
    usedTokens: Long?,
    runner: AgentRunnerSettings,
    models: List<ModelInfo>,
    sample: ResponseTpsSample?,
    llmRequestMeta: LlmRequestMeta?,
): AgentStatusMetrics? {
    val effectiveUsed = usedTokens ?: llmRequestMeta?.totalTokens
    if (effectiveUsed == null && sample == null) return null
    val metaWindow = (llmRequestMeta as? LlmRequestMeta.Usage)?.contextWindowTokens
    val catalogWindow = (runner as? AgentRunnerSettings.Responses)?.let { responses ->
        models.firstOrNull { it.slug == responses.model }?.effectiveContextWindow()
    }
    return AgentStatusMetrics(effectiveUsed, metaWindow ?: catalogWindow, sample)
}
