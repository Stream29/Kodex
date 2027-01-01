@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationState
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.app.runtimeconfiguration.projectRuntimeMenuControls
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.agent.contract.ResponseTpsSample
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputState
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState
import io.github.stream29.kodex.app.settings.contract.SessionSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.hasConfigurableSettings
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.frontend.component.agent.view.agent.AgentCompactControl
import io.github.stream29.kodex.frontend.component.agent.view.agent.AgentIdleControl
import io.github.stream29.kodex.frontend.component.agent.view.agent.canStopParkedAwait
import io.github.stream29.kodex.frontend.component.agent.view.agent.compactControls
import io.github.stream29.kodex.frontend.component.agent.view.agent.idleControls
import io.github.stream29.kodex.frontend.component.agent.view.agent.isCancelling
import io.github.stream29.kodex.frontend.component.agent.view.agent.label
import io.github.stream29.kodex.frontend.component.agent.view.agent.resumeIntent
import io.github.stream29.kodex.cli.app.AgentPageMeasureInputs
import io.github.stream29.kodex.cli.app.AgentStatusMetrics
import io.github.stream29.kodex.cli.app.AwaitingParentReplyLabel
import io.github.stream29.kodex.cli.app.CompactionThresholdPolicy
import io.github.stream29.kodex.cli.app.agentPageStatusMetrics
import io.github.stream29.kodex.cli.app.formatCompactTokenCount
import io.github.stream29.kodex.cli.sessionsettings.SessionSettingsChildren
import io.github.stream29.kodex.cli.sessionsettings.SessionSettingsContent
import io.github.stream29.kodex.frontend.component.agent.view.runtimeconfiguration.RuntimeConfigurationMenuContent
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.env.protocol.formatEnvironmentDirectory
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@Composable
internal fun ComposeBuiltInSessionConfigBody(
    awaitingParentReply: Boolean,
    agent: AgentViewModel,
    environments: StateFlow<List<EnvironmentDescriptor>>?,
    onBrowseWorkingDirectory: () -> Unit,
    sessionSettings: SessionSettingsViewModel,
    onOperationFailure: (Throwable) -> Unit,
    isCurrent: () -> Boolean,
) {
    val coreSync by agent.coreSync.collectAsState()
    val coreReady = coreSync == AgentCoreSyncState.Ready
    val turnState by agent.turnState.collectAsState()
    val agentState by agent.state.collectAsState()
    val pendingSnapshotIndex by agent.pendingSnapshotIndex.collectAsState()
    val timelineCommandInProgress by agent.timelineCommandInProgress.collectAsState()
    val askState by agent.requestUserInput.state.collectAsState()
    val settings by agent.settings.collectAsState()
    val pendingWorkspace by agent.pendingWorkspace.collectAsState()
    val workspace = pendingWorkspace ?: settings.cwd
    val tokenCount by agent.tokenCount.collectAsState()
    val llmRequestMeta by agent.llmRequestMeta.collectAsState()
    val providerCatalog by agent.providerCatalog.collectAsState()
    val latestResponseTpsSample by agent.latestResponseTpsSample.collectAsState()
    val environment by agent.environment.collectAsState()

    val descriptor = environment?.takeIf { it.environmentId.value == workspace.environmentId }
    val stagedWorkspace = pendingWorkspace
    val revertLabel = if (stagedWorkspace != null) {
        val committedEnvironment = environments?.collectAsState()?.value
            ?.firstOrNull { it.environmentId.value == settings.cwd.environmentId }
        "Revert to ${formatEnvironmentDirectory(committedEnvironment.workspaceDisplayName(), settings.cwd.path)}"
    } else null
    val metrics = rememberAgentStatusMetrics(
        tokenCount = tokenCount,
        runner = settings.runner,
        latestResponseTpsSample = latestResponseTpsSample,
        llmRequestMeta = llmRequestMeta,
        providerCatalog = providerCatalog,
    )

    val colors = MaterialTheme.colorScheme
    val scroll = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .semantics { contentDescription = "Session config panel" },
    ) {
        ConfigSection("Execution") {
            val awaitingReply = askState is RequestUserInputState.Pending
            val canStopParked = canStopParkedAwait(
                turnState = turnState,
                state = agentState.value,
                pendingSnapshotIndex = pendingSnapshotIndex,
                hasPendingAsk = awaitingReply,
            )
            SessionExecutionRuntimeField(
                turnState = turnState,
                agentState = agentState,
                awaitingReply = awaitingReply,
                awaitingParentReply = awaitingParentReply,
                canStopParked = canStopParked,
                runner = settings.runner,
                coreReady = coreReady,
                timelineCommandInProgress = timelineCommandInProgress,
                onStop = {
                    val liveTurn = agent.turnState.value
                    val liveCanStopLive = liveTurn is TurnState.Active && !liveTurn.isCancelling()
                    val liveCanStopParked = canStopParkedAwait(
                        turnState = liveTurn,
                        state = agent.state.value.value,
                        pendingSnapshotIndex = agent.pendingSnapshotIndex.value,
                        hasPendingAsk = agent.requestUserInput.state.value is RequestUserInputState.Pending,
                    )
                    if (isCurrent() && agent.coreSync.value == AgentCoreSyncState.Ready &&
                        (liveCanStopLive || liveCanStopParked)
                    ) agent.cancel()
                },
                onIdleControl = { control ->
                    if (isCurrent() && agent.coreSync.value == AgentCoreSyncState.Ready &&
                        agent.turnState.value == TurnState.NotActive &&
                        !agent.timelineCommandInProgress.value &&
                        control in agent.state.value.idleControls()
                    ) {
                        when (control) {
                            AgentIdleControl.Resume -> agent.resume()
                            AgentIdleControl.Compact -> agent.forceCompact(resume = false)
                            AgentIdleControl.CompactAndResume -> agent.forceCompact(resume = true)
                        }
                    }
                },
                onCompact = { resume ->
                    if (isCurrent() && agent.coreSync.value == AgentCoreSyncState.Ready &&
                        !agent.timelineCommandInProgress.value
                    ) {
                        agent.forceCompact(resume)
                    }
                },
            )
            val stagingShape = RoundedCornerShape(8.dp)
            val stagingModifier = if (revertLabel != null) {
                Modifier
                    .background(colors.primaryContainer.copy(alpha = 0.26f), stagingShape)
                    .border(1.dp, colors.primary.copy(alpha = 0.42f), stagingShape)
                    .padding(8.dp)
            } else Modifier
            Column(Modifier.fillMaxWidth().then(stagingModifier), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SessionWorkspaceField(
                    environmentName = descriptor.workspaceDisplayName(),
                    path = workspace.path,
                    status = descriptor?.status,
                    enabled = LocalGraphicalHostCapabilities.current.directoryBrowsing && coreReady,
                    canCancel = coreReady,
                    onBrowse = {
                        if (isCurrent() && agent.coreSync.value == AgentCoreSyncState.Ready) onBrowseWorkingDirectory()
                    },
                    revertLabel = revertLabel,
                    onCancel = {
                        if (isCurrent() && agent.coreSync.value == AgentCoreSyncState.Ready &&
                            stagedWorkspace != null && agent.pendingWorkspace.value == stagedWorkspace
                        ) {
                            agent.cancelPendingWorkspace()
                        }
                    },
                )
                RuntimeConfigurationMenuContent(
                    agent.runtimeConfiguration,
                    onOperationFailure,
                    { isCurrent() && agent.coreSync.value == AgentCoreSyncState.Ready },
                ) { menu ->
                    for (control in menu.controls) {
                        key(control.id) {
                            ConfigField(control.fieldLabel) {
                                RuntimeMenuButton(
                                    field = control.fieldLabel,
                                    label = control.triggerLabel,
                                    roots = control.roots,
                                    enabled = coreReady && control.enabled,
                                    modifier = Modifier.fillMaxWidth(),
                                    fillWidth = true,
                                    warning = control.warning,
                                    warningDetail = control.warningDetail,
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
        }

        key(sessionSettings) {
            val state = sessionSettings.state.collectAsState().value
            if (state == SessionSettingsDataState.Loading ||
                state is SessionSettingsDataState.Available && state.snapshot.hasConfigurableSettings()
            ) {
                ConfigSectionDivider()
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                    SessionSettingsContent(sessionSettings, rememberComposeSettingsRenderer())
                }
                SessionSettingsChildren(
                    sessionSettings,
                    rename = { handle, dismiss -> ComposeSessionRenamePopup(handle.viewModel, dismiss, onOperationFailure) },
                    directory = { _, _ -> },
                )
            }
        }
    }
}

@Composable
private fun SessionExecutionRuntimeField(
    turnState: TurnState,
    agentState: AgentStateSnapshot,
    awaitingReply: Boolean,
    awaitingParentReply: Boolean,
    canStopParked: Boolean,
    runner: AgentRunnerSettings,
    coreReady: Boolean,
    timelineCommandInProgress: Boolean,
    onStop: () -> Unit,
    onIdleControl: (AgentIdleControl) -> Unit,
    onCompact: (Boolean?) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val cancelling = turnState.isCancelling()
    val active = turnState is TurnState.Active
    val displayRunning = active || agentState.value.awaitingEvent
    val canStop = active || canStopParked
    val idleControls = if (canStop) emptyList() else agentState.idleControls()
    val activeCompactControls = if (canStop) agentState.compactControls(turnState, canStopParked) else emptyList()
    ConfigField(label = "Status") {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                when {
                    cancelling -> SessionStatusBadge("Cancelling", colors.surfaceContainerHighest, colors.onSurfaceVariant)
                    displayRunning -> SessionStatusBadge("Running", colors.primaryContainer, colors.onPrimaryContainer, spinning = true)
                    else -> SessionStatusBadge("Idle", colors.surfaceContainerHighest, colors.onSurfaceVariant)
                }
                if (awaitingReply) {
                    SessionStatusBadge("Awaiting reply", colors.primaryContainer, colors.onPrimaryContainer)
                }
                if (awaitingParentReply) {
                    SessionStatusBadge(AwaitingParentReplyLabel, colors.primaryContainer, colors.onPrimaryContainer)
                }
                when (sessionExecutionPositionBadge(agentState.value, active)) {
                    "Error" ->
                        SessionStatusBadge("Error", colors.errorContainer, colors.onErrorContainer)
                    "Awaiting event" ->
                        SessionStatusBadge("Awaiting event", colors.primaryContainer, colors.onPrimaryContainer)
                    "Pending tools" ->
                        SessionStatusBadge("Pending tools", colors.secondaryContainer, colors.onSecondaryContainer)
                    else -> Unit
                }
            }
            if (canStop || idleControls.isNotEmpty()) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (canStop) {
                        CompactTextButton(
                            onClick = onStop,
                            enabled = coreReady && !cancelling,
                            modifier = Modifier.semantics { testTag = "session-config-stop" },
                            colors = ButtonDefaults.textButtonColors(
                                contentColor = colors.error,
                                containerColor = colors.errorContainer.copy(alpha = 0.45f),
                            ),
                        ) { Text("Stop", maxLines = 1) }
                        for (control in activeCompactControls) {
                            key(control) {
                                val button: @Composable () -> Unit = {
                                    CompactTextButton(
                                        onClick = { onCompact(control.resumeIntent()) },
                                        enabled = coreReady && !timelineCommandInProgress,
                                        modifier = Modifier.semantics { testTag = "session-config-compact-${control.name}" },
                                        colors = ButtonDefaults.textButtonColors(
                                            contentColor = colors.primary,
                                            containerColor = colors.surfaceContainer,
                                        ),
                                    ) { Text(control.label(), maxLines = 1) }
                                }
                                if (runner is AgentRunnerSettings.Acp) {
                                    ToolWindowTooltip(AcpCompactHelp, content = button)
                                } else button()
                            }
                        }
                    } else {
                        for (control in idleControls) {
                            key(control) {
                                val button: @Composable () -> Unit = {
                                    CompactTextButton(
                                        onClick = { onIdleControl(control) },
                                        enabled = coreReady && !timelineCommandInProgress,
                                        modifier = Modifier.semantics { testTag = "session-config-idle-${control.name}" },
                                        colors = ButtonDefaults.textButtonColors(
                                            contentColor = colors.primary,
                                            containerColor = colors.surfaceContainer,
                                        ),
                                    ) { Text(control.label(), maxLines = 1) }
                                }
                                if ((control == AgentIdleControl.Compact || control == AgentIdleControl.CompactAndResume) &&
                                    runner is AgentRunnerSettings.Acp
                                ) {
                                    ToolWindowTooltip(AcpCompactHelp, content = button)
                                } else button()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionStatusBadge(
    label: String,
    containerColor: Color,
    contentColor: Color,
    spinning: Boolean = false,
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Row(
            Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (spinning) RunningSpinner()
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun EnvironmentDescriptor?.workspaceDisplayName(): String =
    this?.displayName?.takeIf(String::isNotBlank)
        ?: this?.hostname?.takeIf(String::isNotBlank)
        ?: UnknownEnvironmentLabel

@Composable
private fun SessionWorkspaceField(
    environmentName: String,
    path: String,
    status: EnvironmentStatus?,
    enabled: Boolean,
    canCancel: Boolean,
    onBrowse: () -> Unit,
    revertLabel: String?,
    onCancel: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val statusLabel = when (status) {
        EnvironmentStatus.Online -> null
        EnvironmentStatus.Offline, EnvironmentStatus.Revoked -> status.statusLabel()
        null -> "Unavailable"
    }
    val buttonColor = if (statusLabel != null) colors.errorContainer.copy(alpha = 0.45f) else colors.surfaceContainer
    val label = formatEnvironmentDirectory(environmentName, path)
    val displayLabel = remember(environmentName, path) {
        val wrapPath = path.replace("/", "/\u200B").replace("\\", "\\\u200B")
        buildAnnotatedString {
            append(formatEnvironmentDirectory(environmentName, wrapPath))
            addStyle(SpanStyle(fontWeight = FontWeight.SemiBold), 0, environmentName.length)
        }
    }
    ConfigField(
        label = "Workspace",
        trailing = if (statusLabel == null && revertLabel == null) null else {
            {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (statusLabel != null) WorkspaceStatusTag(statusLabel)
                    if (revertLabel != null) {
                        ToolWindowTooltip(revertLabel) {
                            CompactTextButton(
                                onClick = onCancel,
                                enabled = canCancel,
                                contentPadding = PaddingValues(horizontal = 4.dp),
                                modifier = Modifier.semantics { stateDescription = revertLabel },
                            ) { Text("Cancel", style = MaterialTheme.typography.labelSmall) }
                        }
                    }
                }
            }
        },
    ) {
        CompactTextButton(
            onClick = onBrowse,
            enabled = enabled,
            colors = ButtonDefaults.textButtonColors(
                containerColor = buttonColor,
                contentColor = if (statusLabel != null) colors.onErrorContainer else colors.onSurface,
                disabledContainerColor = buttonColor,
            ),
            border = BorderStroke(
                1.dp, if (statusLabel != null) colors.error.copy(alpha = 0.5f) else colors.outlineVariant.copy(alpha = 0.55f),
            ),
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = "Working directory: $label"
                stateDescription = statusLabel ?: "Online"
            },
        ) {
            EnvironmentStatusDot(environmentStatusDotColor(status, colors))
            Spacer(Modifier.width(6.dp))
            Text(
                displayLabel,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = browserMonospaceFontFamily()),
            )
            Spacer(Modifier.width(6.dp))
            Icon(
                ToolWindowIcon.Folder.vector,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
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

internal fun sessionExecutionPositionBadge(state: AgentStateValue, active: Boolean): String? =
    when (state.durablePosition) {
        is AgentStateValue.Completed.Failure -> if (!active) "Error" else null
        is AgentStateValue.AwaitPending -> "Awaiting event"
        is AgentStateValue.ToolPending -> if (!active) "Pending tools" else null
        else -> null
    }

@Composable
internal fun ComposeBuiltInSessionHeader(
    sessionTitle: String?,
    inputs: AgentPageMeasureInputs,
    runtimeConfiguration: RuntimeConfigurationState? = null,
    agent: AgentViewModel? = null,
    sessionConfigExpanded: Boolean = false,
    modelSummaryModifier: Modifier = Modifier,
) {
    if (sessionConfigExpanded) return
    val colors = MaterialTheme.colorScheme
    val mono = browserMonospaceFontFamily()
    val runtime = if (agent != null) agent.runtimeConfiguration.state.collectAsState().value else runtimeConfiguration
    val controls = if (agent != null) {
        agent.runtimeConfiguration.controls.collectAsState().value
    } else {
        remember(runtime) { runtime?.let(::projectRuntimeMenuControls).orEmpty() }
    }
    val cwd = inputs.settings.cwd
    val envDescriptor = inputs.environment?.takeIf { it.environmentId.value == cwd.environmentId }
    val locationLabel = if (cwd.path.isNotBlank()) {
        formatEnvironmentDirectory(envDescriptor.workspaceDisplayName(), sidebarDirectoryName(cwd.path))
    } else sessionTitle?.takeIf(String::isNotBlank) ?: "Session"
    val runtimeClosed = runtime?.closed == true
    val selectionRequired = !runtimeClosed &&
        (inputs.providerSelectionRequired || runtime?.runner is RuntimeRunnerConfiguration.Unselected)
    val runtimeControl = controls.firstOrNull { it.id == RuntimeMenuControl.ProviderModelId } as? RuntimeMenuControl.Cascade
    val warningDetail = if (runtimeClosed || selectionRequired) null else runtimeControl?.warningDetail?.takeIf(String::isNotBlank)
    val runtimeIssueDetail = warningDetail?.let { "$SessionConfigRuntimeLabel\n$it" }
    val offlineDetail = if (runtimeClosed || selectionRequired || runtimeIssueDetail != null) {
        null
    } else {
        runtimeControl?.takeIf { it.offline }?.let { control ->
            "$SessionConfigRuntimeLabel\n${control.triggerLabel}"
        }
    }
    val modelSummary = if (runtimeClosed || selectionRequired) {
        null
    } else {
        runtimeControl?.modelSummary?.takeIf(String::isNotBlank)
    }

    SessionHeaderFrame(
        left = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (selectionRequired) {
                    Text(
                        "Select provider",
                        modifier = Modifier.width(IntrinsicSize.Max),
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = mono,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (runtimeIssueDetail != null) {
                    val tooltip = rememberTooltipState(isPersistent = true)
                    val scope = rememberCoroutineScope()
                    TooltipBox(
                        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                        tooltip = { PlainTooltip { Text(runtimeIssueDetail) } },
                        state = tooltip,
                        focusable = false,
                    ) {
                        CompactTextButton(
                            onClick = {
                                if (tooltip.isVisible) tooltip.dismiss() else scope.launch { tooltip.show() }
                            },
                            modifier = Modifier.semantics {
                                stateDescription = runtimeIssueDetail
                            },
                            colors = ButtonDefaults.textButtonColors(
                                containerColor = Color.Transparent,
                                contentColor = colors.error,
                            ),
                        ) {
                            Text(
                                "Runtime issue",
                                modifier = Modifier.width(IntrinsicSize.Max),
                                style = MaterialTheme.typography.labelLarge,
                                fontFamily = mono,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                } else if (offlineDetail != null) {
                    ToolWindowTooltip(offlineDetail) {
                        Text(
                            "Client offline",
                            modifier = Modifier.width(IntrinsicSize.Max),
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = mono,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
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
        },
        right = {
            if (inputs.coreSync == AgentCoreSyncState.Ready) {
                inputs.statusMetrics?.takeIf { it.tooltipText().isNotEmpty() }?.let { metrics ->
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
            if (modelSummary != null) {
                ToolWindowTooltip(modelSummary) {
                    Text(
                        modelSummary,
                        modifier = modelSummaryModifier.semantics { testTag = "session-header-model-summary" },
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = mono,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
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
private fun WorkspaceStatusTag(label: String) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = colors.errorContainer.copy(alpha = 0.45f),
        contentColor = colors.onErrorContainer,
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

/**
 * Collects the exact five Open-Agent status-metrics inputs from [agent] (`tokenCount`,
 * `settings.runner`, `latestResponseTpsSample`, `llmRequestMeta`, `providerCatalog`) and derives
 * [AgentStatusMetrics] via [agentPageStatusMetrics] for Web right-sidebar panels (§4).
 */
@Composable
internal fun rememberAgentStatusMetrics(agent: AgentViewModel): AgentStatusMetrics? {
    val settings by agent.settings.collectAsState()
    val tokenCount by agent.tokenCount.collectAsState()
    val llmRequestMeta by agent.llmRequestMeta.collectAsState()
    val providerCatalog by agent.providerCatalog.collectAsState()
    val latestResponseTpsSample by agent.latestResponseTpsSample.collectAsState()
    return rememberAgentStatusMetrics(
        tokenCount = tokenCount,
        runner = settings.runner,
        latestResponseTpsSample = latestResponseTpsSample,
        llmRequestMeta = llmRequestMeta,
        providerCatalog = providerCatalog,
    )
}

/** Remembered five-input [agentPageStatusMetrics] projection shared by Session Config and Context Inspection (§4). */
@Composable
internal fun rememberAgentStatusMetrics(
    tokenCount: Long?,
    runner: AgentRunnerSettings,
    latestResponseTpsSample: ResponseTpsSample?,
    llmRequestMeta: LlmRequestMeta?,
    providerCatalog: List<ProviderCatalogEntry>,
): AgentStatusMetrics? = remember(tokenCount, runner, latestResponseTpsSample, llmRequestMeta, providerCatalog) {
    agentPageStatusMetrics(tokenCount, runner, latestResponseTpsSample, llmRequestMeta, providerCatalog)
}

/**
 * Returns whether [ComposeContextUsageBar] emits visible usage content for [this] snapshot.
 *
 * Returns `true` for known usage (including known zero) and for the true missing state (neither
 * usage nor speed present), and `false` when only output speed has a value so neither Session
 * Config nor Context Inspection renders usage or reserves an empty row (§4).
 */
internal fun AgentStatusMetrics?.showsContextUsageBar(): Boolean =
    this == null || rawUsedTokens != null || outputSpeedLabel == null

/**
 * Shared pure Web context-usage bar reused by Session Config and the top of Context Inspection (§4).
 *
 * Follows `checklist/agent-tps.md` denominator rules (applicable positive auto-compaction
 * threshold, else positive effective context window, else usage-only), preserves known zero
 * (`rawUsedTokens == 0L`), handles missing usage, and uses [AgentStatusMetrics.usageTooltipText].
 * Emits nothing (zero height, without applying [modifier]) when only output speed is available.
 * Section heading and output-speed row remain exclusive to Session Config.
 */
@Composable
internal fun ComposeContextUsageBar(
    metrics: AgentStatusMetrics?,
    modifier: Modifier = Modifier,
) {
    if (!metrics.showsContextUsageBar()) return
    val colors = MaterialTheme.colorScheme
    val used = metrics?.rawUsedTokens
    if (used == null) {
        Text(
            "No context usage yet.",
            modifier = modifier,
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
        return
    }
    val threshold = metrics.activeCompactionThreshold
    val window = metrics.effectiveContextWindow
    val denominator = metrics.usageDenominator
    val percentLabel = metrics.usagePercentLabel
    val tooltip = metrics.usageTooltipText()
    val statusDetail = contextUsageStatusDetail(threshold, window, metrics.compactionThresholdPolicy)
    ToolWindowTooltip(tooltip) {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            if (denominator != null && percentLabel != null) {
                val progress = (used.toDouble() / denominator.toDouble()).toFloat().coerceIn(0f, 1f)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${formatCompactTokenCount(used)} / ${formatCompactTokenCount(denominator)}",
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface,
                    )
                    Text(
                        percentLabel,
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = colors.onSurfaceVariant,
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
                    Text("Current context", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    Text(
                        formatCompactTokenCount(used),
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface,
                    )
                }
            }
            Text(
                statusDetail,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ContextUsageSectionContent(metrics: AgentStatusMetrics?) {
    val colors = MaterialTheme.colorScheme
    ComposeContextUsageBar(metrics)
    val speedLabel = metrics?.outputSpeedLabel ?: return
    ToolWindowTooltip(metrics.usageTooltipText()) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(metrics.outputSpeedTitle, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            Text(
                speedLabel,
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
            )
        }
    }
}

private fun contextUsageStatusDetail(
    activeThreshold: Long?,
    window: Long?,
    policy: CompactionThresholdPolicy,
): String {
    if (activeThreshold != null) {
        val windowLabel = window?.let { "window ${formatCompactTokenCount(it)}" } ?: "window unknown"
        return "Auto-compaction threshold ($windowLabel)"
    }
    val reason = when (policy) {
        CompactionThresholdPolicy.Applicable -> "threshold unavailable"
        CompactionThresholdPolicy.Disabled -> "auto-compaction disabled"
        CompactionThresholdPolicy.Unknown -> "threshold unknown"
        CompactionThresholdPolicy.NotApplicable -> "auto-compaction not applicable"
    }
    return if (window != null) "Context window ($reason)" else "Window unknown ($reason)"
}

@Composable
private fun ConfigSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            title,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        content()
    }
}

@Composable
private fun ConfigField(
    label: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            trailing?.invoke()
        }
        content()
    }
}

@Composable
private fun ConfigSectionDivider() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
}

private const val SessionConfigRuntimeLabel = "Session Config: Runtime"

private const val AcpCompactHelp =
    "Uses native /compact in the current external session when the ACP client supports it. Otherwise, Kodex summarizes locally and starts a new external session."
