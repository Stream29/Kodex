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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.runtimeconfiguration.acpOptionMetadata
import io.github.stream29.kodex.app.runtimeconfiguration.resolveAcpOptionValue
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlFeedback
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlKind
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlOutcome
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.AgentWorkspaceSyncState
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.cli.agent.AgentRuntimeControl
import io.github.stream29.kodex.cli.agent.label
import io.github.stream29.kodex.cli.agent.runtimeControls
import io.github.stream29.kodex.cli.app.AgentPageMeasureInputs
import io.github.stream29.kodex.cli.app.AgentStatusMetrics
import io.github.stream29.kodex.cli.app.agentCoreSyncStatusLabel
import io.github.stream29.kodex.cli.app.agentPageStatusMetrics
import io.github.stream29.kodex.cli.app.formatCompactTokenCount
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeConfigurationMenuContent
import io.github.stream29.kodex.cli.runtimeconfiguration.runtimeConfigurationLabel
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.cli.workingdirectory.workspaceDirectoryButtonLabel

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
    val turnState by agent.turnState.collectAsState()
    val timelineControlFeedback by agent.timelineControlFeedback.collectAsState()
    val runtimeControls = state.runtimeControls(turnState)
    val settings by agent.settings.collectAsState()
    val committedWorkspace by agent.workspace.collectAsState()
    val pendingWorkspace by agent.pendingWorkspace.collectAsState()
    val workspaceSnapshot = pendingWorkspace ?: committedWorkspace
    val workspaceSyncState by agent.workspaceSyncState.collectAsState()
    val tokenCount by agent.tokenCount.collectAsState()
    val llmRequestMeta by agent.llmRequestMeta.collectAsState()
    val executionUnavailable by agent.executionUnavailable.collectAsState()
    val runtimeState by agent.runtimeConfiguration.state.collectAsState()
    val models by agent.models.collectAsState()
    val latestResponseTpsSample by agent.latestResponseTpsSample.collectAsState()
    val rawEnvironmentId by agent.environmentId.collectAsState()
    val environment by agent.environment.collectAsState()

    val environmentId = (workspaceSnapshot?.environmentId ?: rawEnvironmentId).trim()
    val descriptor = environment?.takeIf { it.environmentId.value == environmentId }
    val effectiveCwd = workspaceSnapshot?.path ?: settings.cwd.path
    val metrics = remember(tokenCount, llmRequestMeta, settings.runner, models, latestResponseTpsSample) {
        agentPageStatusMetrics(tokenCount, settings.runner, models, latestResponseTpsSample, llmRequestMeta)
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
                val clientName = (reason as? ExecutionUnavailableReason.AcpClientUnavailable)?.let {
                    runtimeState.acpClientName(it.clientConfigId)
                }
                ExecutionUnavailableBanner(reason, clientName)
            }
            RuntimeConfigurationMenuContent(
                agent.runtimeConfiguration,
                filterRuntimeConfigurationFailure(onOperationFailure),
                isCurrent,
            ) { menu ->
                for (control in menu.controls) {
                    key(control.id) {
                        ConfigField(control.fieldLabel) {
                            RuntimeMenuButton(
                                field = control.fieldLabel,
                                label = control.triggerLabel,
                                roots = control.roots,
                                enabled = control.enabled,
                                modifier = Modifier.fillMaxWidth(),
                                fillWidth = true,
                                warning = control.warning,
                            )
                        }
                    }
                }
            }
            runtimeState.pendingConfigurationLabel?.let { pendingLabel ->
                Text(
                    pendingLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            runtimeState.configurationFeedback?.let { feedback ->
                val isError = feedback != "Configuration applied."
                Text(
                    feedback,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isError) colors.error else colors.onSurfaceVariant,
                )
            }
        }

        ConfigSectionDivider()

        ConfigSection("Context & Usage") {
            ContextUsageSectionContent(metrics)
            if (coreReady && AgentRuntimeControl.Compact in runtimeControls) {
                val button: @Composable () -> Unit = {
                    CompactTextButton(
                        onClick = agent::forceCompact,
                        enabled = true,
                        colors = ButtonDefaults.textButtonColors(
                            containerColor = colors.surfaceContainer,
                            contentColor = colors.primary,
                        ),
                        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.55f)),
                    ) { Text("Compact", maxLines = 1) }
                }
                if (settings.runner is AgentRunnerSettings.Acp) ToolWindowTooltip(AcpCompactHelp, content = button)
                else button()
            }
        }

        ConfigSectionDivider()

        val envName = descriptor?.displayName?.takeIf(String::isNotBlank)
        val status = descriptor?.status
        val isSynced = workspaceSyncState is AgentWorkspaceSyncState.Synced
        val isUnsynced = workspaceSyncState is AgentWorkspaceSyncState.Unsynced
        val isRefreshing = workspaceSyncState is AgentWorkspaceSyncState.Refreshing
        val workspaceLabel = workspaceDirectoryButtonLabel(envName, effectiveCwd).ifBlank { "Select directory" }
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
                val sessionControls = runtimeControls.filter { it != AgentRuntimeControl.Compact }
                if (sessionControls.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (control in sessionControls) {
                            key(control) {
                                CompactTextButton(
                                    onClick = {
                                        when (control) {
                                            AgentRuntimeControl.Stop -> agent.cancel()
                                            AgentRuntimeControl.ClearPending -> agent.clearPending()
                                            AgentRuntimeControl.Resume -> agent.resume()
                                            AgentRuntimeControl.Compact -> agent.forceCompact()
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
                        }
                    }
                }
            }
            timelineControlFeedback?.statusLabel()?.let { feedback ->
                val isError = timelineControlFeedback?.isErrorFeedback() == true
                Text(
                    feedback,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isError) colors.error else colors.onSurfaceVariant,
                )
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
    acpConfigOptions: List<AcpConfigOption> = emptyList(),
    executionUnavailable: ExecutionUnavailableReason? = null,
    runtimeConfiguration: RuntimeConfigurationState? = null,
) {
    val colors = MaterialTheme.colorScheme
    val mono = browserMonospaceFontFamily()
    val envDescriptor = inputs.environment?.takeIf { it.environmentId.value == inputs.environmentId }
    val envName = envDescriptor?.displayName?.takeIf(String::isNotBlank)
    val folder = sidebarDirectoryName(inputs.settings.cwd.path)
    val locationLabel = when {
        envName != null -> "$envName / $folder"
        inputs.settings.cwd.path.isNotBlank() -> folder
        !sessionTitle.isNullOrBlank() -> sessionTitle
        else -> "Session"
    }
    val runner = inputs.settings.runner
    val modelSummary = remember(runner, acpConfigOptions, runtimeConfiguration) {
        sessionHeaderModelSummary(runner, acpConfigOptions, runtimeConfiguration)
    }
    val reconnecting = agentCoreSyncStatusLabel(inputs.coreSync)

    SessionHeaderFrame(
        left = {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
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
                        fontFamily = mono,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (runner is AgentRunnerSettings.Acp) {
                    HeaderStatusTag("ACP", isError = false)
                }
                executionUnavailable?.let { reason ->
                    val clientName = (reason as? ExecutionUnavailableReason.AcpClientUnavailable)?.let {
                        runtimeConfiguration?.acpClientName(it.clientConfigId)
                    }
                    ToolWindowTooltip(executionUnavailableDetail(reason, clientName)) {
                        HeaderStatusTag(executionUnavailablePillLabel(reason), isError = true)
                    }
                }
                when (workspaceSyncState) {
                    AgentWorkspaceSyncState.Synced -> Unit
                    AgentWorkspaceSyncState.Refreshing -> HeaderStatusTag("Refreshing workspace…", isError = false)
                    is AgentWorkspaceSyncState.Unsynced -> HeaderStatusTag("Workspace unsynced", isError = true)
                }
                runtimeConfiguration?.pendingConfigurationLabel?.let { label ->
                    HeaderStatusTag(label, isError = false)
                }
                inputs.timelineControlFeedback?.let { feedback ->
                    val isError = feedback.contains("rejected", ignoreCase = true) ||
                        feedback.contains("unknown", ignoreCase = true)
                    HeaderStatusTag(feedback, isError = isError)
                }
            }
        },
        right = {
            if (reconnecting != null) {
                Text(
                    reconnecting,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = mono,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                )
            } else {
                inputs.statusMetrics?.let { metrics ->
                    ToolWindowTooltip(metrics.tooltipText()) {
                        Text(
                            metrics.fullLabel(),
                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                            fontFamily = mono,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }
            Text(
                modelSummary,
                modifier = Modifier.widthIn(max = 220.dp),
                style = MaterialTheme.typography.labelMedium,
                fontFamily = mono,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}

@Composable
private fun SessionHeaderFrame(
    left: @Composable () -> Unit,
    right: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxWidth()
            .background(colors.surface)
            .semantics { contentDescription = "Session header" },
    ) {
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 38.dp)
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                left()
            }
            right()
        }
        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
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
            fontFamily = browserMonospaceFontFamily(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ContextUsageSectionContent(metrics: AgentStatusMetrics?) {
    val colors = MaterialTheme.colorScheme
    if (metrics == null || (metrics.usedTokens == null && metrics.outputSpeedLabel == null)) {
        Text("No context usage yet.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        return
    }
    val used = metrics.usedTokens
    val window = metrics.effectiveContextWindow
    val percentLabel = metrics.contextUsagePercentLabel
    val tooltip = metrics.tooltipText()
    if (used != null) {
        ToolWindowTooltip(tooltip) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                if (window != null && percentLabel != null) {
                    val progress = (used.toFloat() / window.toFloat()).coerceIn(0f, 1f)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "${formatCompactTokenCount(used)} / ${formatCompactTokenCount(window)}",
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurface,
                        )
                        Text(
                            percentLabel,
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
                            formatCompactTokenCount(used),
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurface,
                        )
                    }
                }
            }
        }
    }
    metrics.outputSpeedLabel?.let { label ->
        ToolWindowTooltip(tooltip) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(metrics.outputSpeedTitle, style = MaterialTheme.typography.labelSmall, color = colors.outline)
                Text(
                    label,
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
private fun ExecutionUnavailableBanner(reason: ExecutionUnavailableReason, acpClientName: String?) {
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
            text = executionUnavailableDetail(reason, acpClientName),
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

private fun executionUnavailableDetail(reason: ExecutionUnavailableReason, acpClientName: String?): String = when (reason) {
    is ExecutionUnavailableReason.ProviderUnavailable ->
        "Bound provider '${reason.providerId}' is unavailable. Select another provider to continue."
    is ExecutionUnavailableReason.AcpClientUnavailable ->
        "Bound ACP client${acpClientName?.let { " '$it'" }.orEmpty()} is unavailable. Select another provider to continue."
}

private fun RuntimeConfigurationState.acpClientName(clientConfigId: String): String? =
    (runner as? RuntimeRunnerConfiguration.Acp)?.takeIf { it.clientConfigId == clientConfigId }
        ?.clientName?.takeIf(String::isNotBlank)
        ?: acpClients.firstOrNull { it.id == clientConfigId }?.name?.takeIf(String::isNotBlank)

internal fun sessionHeaderModelSummary(
    runner: AgentRunnerSettings,
    acpConfigOptions: List<AcpConfigOption>,
    runtimeConfiguration: RuntimeConfigurationState? = null,
): String = when (runner) {
    is AgentRunnerSettings.Responses -> runtimeConfigurationLabel(
        runner.providerConfig.model, runner.reasoning.effort, runner.providerConfig.serviceTier,
    )
    is AgentRunnerSettings.Acp -> {
        val id = runner.providerConfig.clientConfigId
        val client = runtimeConfiguration?.acpClients?.firstOrNull { it.id == id }
        val live = acpConfigOptions.ifEmpty {
            (runtimeConfiguration?.runner as? RuntimeRunnerConfiguration.Acp)
                ?.takeIf { it.clientConfigId == id }?.configOptions.orEmpty()
        }
        val primary = acpOptionMetadata(client?.cachedConfigOptions.orEmpty(), runner.lastKnownConfigOptions, live)
            .firstOrNull { it.category == "model" }
        primary?.let { opt ->
            val effectiveValue = resolveAcpOptionValue(
                opt, runner.providerConfig.configOverrides, client?.defaults.orEmpty(), runner.lastKnownConfigOptions, live,
            )
            opt.options.firstOrNull { it.value == effectiveValue }?.name?.takeIf(String::isNotBlank)
        } ?: runtimeConfiguration?.acpClientName(id) ?: "ACP"
    }
}

private const val AcpCompactHelp =
    "Uses native /compact in the current external session when the ACP client supports it. Otherwise, Kodex summarizes locally and starts a new external session."

private fun AgentTimelineControlFeedback.statusLabel(): String? {
    val action = when (kind) {
        AgentTimelineControlKind.Revert -> "Revert"
        AgentTimelineControlKind.ClearPending -> "Clear pending"
        AgentTimelineControlKind.Compact -> "Compact"
    }
    return when (this) {
        is AgentTimelineControlFeedback.Accepted -> "$action submitted."
        is AgentTimelineControlFeedback.Settled -> when (val result = outcome) {
            is AgentTimelineControlOutcome.Applied -> null
            is AgentTimelineControlOutcome.Rejected -> "$action rejected: ${result.error.message}"
            AgentTimelineControlOutcome.Unknown -> "$action outcome unknown."
        }
    }
}

private fun AgentTimelineControlFeedback.isErrorFeedback(): Boolean = when (this) {
    is AgentTimelineControlFeedback.Accepted -> false
    is AgentTimelineControlFeedback.Settled -> outcome !is AgentTimelineControlOutcome.Applied
}
