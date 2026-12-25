@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeConfigurationViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeMenuControl
import io.github.stream29.kodex.app.runtimeconfiguration.RuntimeRunnerConfiguration
import io.github.stream29.kodex.cli.app.AgentHistorySeparatorRenderer
import io.github.stream29.kodex.cli.app.AgentStatusMetrics
import io.github.stream29.kodex.cli.app.AgentStatusRenderer
import io.github.stream29.kodex.frontend.component.agent.view.runtimeconfiguration.RuntimeConfigurationMenu
import io.github.stream29.kodex.frontend.component.agent.view.runtimeconfiguration.RuntimeConfigurationMenuContent
import io.github.stream29.kodex.frontend.component.agent.view.runtimeconfiguration.RuntimeMenuEntry
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.formatEnvironmentDirectory
import kotlinx.coroutines.launch
import androidx.compose.material3.Text as MaterialText

internal val LocalFlatStatusControls = staticCompositionLocalOf { false }

@Composable
internal fun rememberComposeAgentStatusRenderer(
    heroComposer: Boolean = false,
    onOperationFailure: (Throwable) -> Unit = { throw it },
    isConfigurationCurrent: () -> Boolean = { true },
): ComposeDraftStatusRenderer {
    val report = rememberUpdatedState(onOperationFailure)
    val configurationCurrent = rememberUpdatedState(isConfigurationCurrent)
    return remember(heroComposer) {
        ComposeDraftStatusRenderer(heroComposer, report, configurationCurrent)
    }
}

/** @param historyState Null for terminal output, which has no conversation gesture to revoke. */
@Composable
internal fun rememberComposeAgentHistorySeparatorRenderer(
    historyState: ComposeHistoryViewState? = null,
): AgentHistorySeparatorRenderer =
    remember(historyState) { ComposeAgentHistorySeparatorRenderer(historyState) }

@Composable
internal fun RuntimeConfigurationFields(
    menu: RuntimeConfigurationMenu,
    enabled: Boolean = true,
    warningDetail: String? = null,
) {
    menu.controls.forEach { control ->
        key(control.id) {
            RuntimeMenuButton(
                field = control.fieldLabel,
                label = control.triggerLabel,
                roots = control.roots,
                enabled = enabled && control.enabled,
                warning = control.warning,
                warningDetail = warningDetail.takeIf { control.id == RuntimeMenuControl.ProviderModelId },
                modifier = Modifier,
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
    warningDetail: String? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    // RuntimeConfigurationMenuContent keys this renderer invocation by its borrowed VM.
    val owner = remember { Any() }
    val triggerFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val available by rememberUpdatedState(enabled)
    val colors = MaterialTheme.colorScheme
    val flat = LocalFlatStatusControls.current
    val isWarning = warning || warningDetail != null
    val trigger: @Composable () -> Unit = {
        CompactTextButton(
            onClick = { expanded = true }, enabled = enabled && roots.isNotEmpty(),
            shape = if (flat) RoundedCornerShape(50) else RoundedCornerShape(8.dp),
            colors = ButtonDefaults.textButtonColors(
                containerColor = when {
                    isWarning -> colors.errorContainer.copy(alpha = 0.45f)
                    flat -> Color.Transparent
                    else -> colors.surfaceContainer
                },
                contentColor = when {
                    isWarning -> colors.onErrorContainer
                    flat -> colors.onSurfaceVariant
                    else -> colors.onSurface
                },
                disabledContainerColor = if (isWarning) colors.errorContainer.copy(alpha = 0.45f) else Color.Transparent,
                disabledContentColor = if (isWarning) colors.onErrorContainer else colors.onSurface.copy(alpha = 0.38f),
            ),
            border = if (flat && !isWarning) null else BorderStroke(
                1.dp, if (isWarning) colors.error.copy(alpha = 0.5f) else colors.outlineVariant.copy(alpha = 0.6f),
            ),
            modifier = (if (fillWidth) Modifier.fillMaxWidth() else Modifier)
                .focusRequester(triggerFocus)
                .semantics {
                    contentDescription = "$field: $label"
                    if (warningDetail != null) stateDescription = warningDetail
                },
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
                tint = if (isWarning) colors.onErrorContainer else colors.onSurfaceVariant,
            )
        }
    }
    Box(modifier) {
        if (warningDetail != null) ToolWindowTooltip(warningDetail, content = trigger) else trigger()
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

internal class ComposeDraftStatusRenderer(
    private val heroComposer: Boolean,
    private val onOperationFailure: State<(Throwable) -> Unit>,
    private val isConfigurationCurrent: State<() -> Boolean>,
) : AgentStatusRenderer {
    @Composable
    override fun Frame(regular: @Composable () -> Unit, settings: @Composable () -> Unit) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            regular()
            settings()
        }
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
    override fun Configuration(viewModel: RuntimeConfigurationViewModel, enabled: Boolean) {
        val state by viewModel.state.collectAsState()
        RuntimeConfigurationMenuContent(
            viewModel,
            onOperationFailure.value,
            isConfigurationCurrent.value,
        ) { menu ->
            RuntimeConfigurationFields(menu, enabled, (state.runner as? RuntimeRunnerConfiguration.Acp)?.probeError)
        }
    }

    @Composable
    fun Directory(directory: String, onBrowse: () -> Unit) =
        Workspace(null, directory, status = null, enabled = true, onBrowse = onBrowse)

    @Composable
    override fun Workspace(
        environmentName: String?, directory: String, status: EnvironmentStatus?, enabled: Boolean, onBrowse: () -> Unit,
    ) {
        val label = formatEnvironmentDirectory(environmentName, directory).ifBlank { "Select directory" }
        val warning = status == EnvironmentStatus.Offline || status == EnvironmentStatus.Revoked
        val colors = MaterialTheme.colorScheme
        val flat = LocalFlatStatusControls.current
        CompactTextButton(
            onClick = onBrowse,
            enabled = enabled && LocalGraphicalHostCapabilities.current.directoryBrowsing,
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
            if (status != null) {
                EnvironmentStatusDot(environmentStatusDotColor(status, colors))
                Spacer(Modifier.width(6.dp))
            }
            MaterialText(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    @Composable
    override fun Settings(onOpen: () -> Unit) {
        if (heroComposer) SettingsEntry(onOpen, label = "Session settings", iconOnly = true)
        else SettingsEntry(onOpen, Modifier.semantics { contentDescription = "Session settings" })
    }
}

/** @property historyState Null keeps the terminal separator's original scroll action. */
private class ComposeAgentHistorySeparatorRenderer(
    private val historyState: ComposeHistoryViewState?,
) : AgentHistorySeparatorRenderer {
    @Composable
    override fun Separator(label: String?, showScrollToLatest: Boolean, onScrollToLatest: () -> Unit) {
        ComposeHistorySeparator(label, showScrollToLatest, "Scroll to latest") {
            historyState?.revokeMountedGesture?.invoke()
            onScrollToLatest()
        }
    }
}

@Composable
internal fun ComposeHistorySeparator(
    label: String?,
    showScrollToLatest: Boolean,
    actionDescription: String,
    onScrollToLatest: () -> Unit,
) {
        BoxWithConstraints(Modifier.fillMaxWidth().defaultMinSize(minHeight = 32.dp)) {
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
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (showScrollToLatest) {
                CompactTextButton(
                    onClick = onScrollToLatest,
                    modifier = Modifier.align(Alignment.Center).width(gap)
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
