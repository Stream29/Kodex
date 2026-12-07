package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import io.github.stream29.kodex.app.ui.compose.EditorDropdownMenu as DropdownMenu
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.acp.AcpConfigViewModel
import io.github.stream29.kodex.app.acp.view.AcpConfigContent
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.ui.LocalInlineUiActions
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiChoiceOption
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.ui.UiTextInput
import io.github.stream29.kodex.cli.settings.SettingsNavigationEntry
import io.github.stream29.kodex.cli.settings.SettingsRootRenderer
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

@Composable
internal fun withAcpSettings(renderer: SettingsRootRenderer, acp: AcpConfigViewModel?): SettingsRootRenderer =
    if (acp == null) renderer else remember(renderer, acp) {
        object : SettingsRootRenderer by renderer {
            @Composable
            override fun Frame(
                selectedPage: SettingsPage, navigation: List<SettingsNavigationEntry>,
                onSelect: (SettingsPage) -> Unit, onDismiss: () -> Unit,
                banner: @Composable () -> Unit, content: @Composable () -> Unit,
            ) {
                renderer.Frame(selectedPage, navigation, onSelect, onDismiss, banner) {
                    if (selectedPage == SettingsPage.Acp) AcpClientsPage(acp, fields.preferences) else content()
                }
            }
        }
    }

@Composable
private fun AcpClientsPage(viewModel: AcpConfigViewModel, fields: SettingsRenderer) {
    AcpConfigContent(viewModel) { state, model, save ->
        UiColumn {
            fields.SectionHeader("ACP clients") {
                val defaultEnvironment = state.environments.firstOrNull { it.status == EnvironmentStatus.Online }
                    ?: state.environments.firstOrNull()
                fields.Action("Add", onClick = { model.add(defaultEnvironment?.environmentId?.value.orEmpty()) },
                    enabled = true, autoFocus = false, role = UiActionRole.Secondary)
            }
            when {
                state.loading -> UiText("Loading ACP clients…", UiTextRole.Supporting)
                state.loadError != null -> {
                    UiText(state.loadError.orEmpty(), UiTextRole.Error)
                    UiAction("Refresh", model::refresh)
                }
                state.clients.isEmpty() -> UiText(
                    "No ACP clients configured. Click Add to register an ACP client (e.g. agy) on an execution environment.",
                    UiTextRole.Supporting,
                )
            }
            state.clients.forEach { client ->
                key(client.id) {
                    fields.Entry(
                        label = client.name,
                        supportingText = "${client.command} on ${client.environmentName}",
                        trailingText = if (client.online) "Online" else "Offline",
                        enabled = true,
                    ) {
                        model.details(client.id)
                    }
                }
            }
        }
        AcpSettingsDialog(state.dialog, model, fields, state.environments, save)
    }
}

@Composable
internal fun rememberComposeSettingsRenderer(): SettingsRenderer = remember { ComposeSettingsRenderer() }

private class ComposeSettingsRenderer : SettingsRenderer {
    @Composable
    override fun Section(title: String, content: @Composable () -> Unit) {
        Surface(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.padding(horizontal = 8.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                UiText(title, UiTextRole.Title)
                content()
            }
        }
    }

    @Composable
    override fun SectionHeader(title: String, actions: @Composable () -> Unit) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UiText(title, UiTextRole.Title)
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                actions()
            }
        }
    }

    @Composable
    override fun Entry(label: String, enabled: Boolean, onClick: () -> Unit) {
        CompactTextButton(onClick = onClick, modifier = Modifier.fillMaxWidth(), enabled = enabled) {
            Text(label, Modifier.weight(1f))
        }
    }

    @Composable
    override fun Entry(
        label: String,
        supportingText: String?,
        trailingText: String?,
        enabled: Boolean,
        onClick: () -> Unit,
    ) {
        val admitted by rememberUpdatedState(enabled)
        val invoke by rememberUpdatedState(onClick)
        Surface(
            onClick = { if (admitted) invoke() },
            modifier = Modifier.fillMaxWidth().semantics { role = Role.Button },
            enabled = enabled,
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        ) {
            Column(
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        label,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleSmall,
                        color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    trailingText?.let { status ->
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Text(
                                status,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                supportingText?.let { description ->
                    Text(
                        description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    @Composable
    override fun Item(label: String, supportingText: String?, enabled: Boolean, content: @Composable () -> Unit) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val availableWidth = maxWidth
                if (availableWidth < 480.dp) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(label, style = MaterialTheme.typography.bodyMedium,
                            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            CompositionLocalProvider(LocalInlineUiActions provides true) {
                                content()
                            }
                        }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            Modifier.widthIn(max = availableWidth * 0.6f),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            CompositionLocalProvider(LocalInlineUiActions provides true) {
                                content()
                            }
                        }
                    }
                }
            }
            supportingText?.let { UiText(it, UiTextRole.Supporting) }
        }
    }

    @Composable
    override fun Action(
        label: String, onClick: () -> Unit, enabled: Boolean, autoFocus: Boolean, role: UiActionRole,
    ) {
        UiAction(label, onClick, enabled, autoFocus, role)
    }

    @Composable
    override fun Toggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean, supportingText: String?) {
        val admitted by rememberUpdatedState(enabled)
        val invoke by rememberUpdatedState(onChange)
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 32.dp)
                    .toggleable(checked, enabled = enabled, role = Role.Checkbox,
                        onValueChange = { if (admitted) invoke(it) }),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 32.dp) {
                    Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
                }
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            supportingText?.let { UiText(it, UiTextRole.Supporting) }
        }
    }

    @Composable
    override fun InlineToggle(
        label: String, contentDescription: String, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean,
    ) {
        val admitted by rememberUpdatedState(enabled)
        val invoke by rememberUpdatedState(onChange)
        Row(
            Modifier.heightIn(min = 32.dp)
                .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = { if (admitted) invoke(it) })
                .semantics { this.contentDescription = contentDescription },
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 32.dp) {
                Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
            }
            Text(
                label, style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    @Composable
    override fun TextField(token: Any, label: String, value: String, autoFocus: Boolean, onChange: (String) -> Unit) {
        key(token) {
            UiTextInput(text = value, onChange = onChange, label = label, autoFocus = autoFocus)
        }
    }

    @Composable
    override fun Choice(
        fieldKey: String,
        label: String,
        options: List<UiChoiceOption>,
        selectedKey: String,
        onSelect: (String) -> Unit,
        enabled: Boolean,
        supportingText: String?,
    ) {
        key(fieldKey) {
            var expanded by remember { mutableStateOf(false) }
            var mounted by remember { mutableStateOf(true) }
            val currentOptions by rememberUpdatedState(options)
            DisposableEffect(Unit) { onDispose { mounted = false } }
            val selected = options.firstOrNull { it.key == selectedKey }?.label ?: selectedKey
            LaunchedEffect(enabled, options.isEmpty()) { if (!enabled || options.isEmpty()) expanded = false }
            Item(label, supportingText, enabled) {
                Box {
                    val colors = MaterialTheme.colorScheme
                    CompactTextButton(
                        onClick = { expanded = true }, enabled = enabled && options.isNotEmpty(),
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.textButtonColors(
                            containerColor = colors.surfaceContainerHigh,
                            contentColor = colors.onSurface,
                        ),
                        contentPadding = PaddingValues(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                        modifier = Modifier.semantics { contentDescription = "$label: $selected" },
                    ) {
                        Text(selected, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.width(6.dp))
                        Icon(
                            ToolWindowIcon.ChevronDown.vector,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = colors.onSurfaceVariant,
                        )
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        options.forEach { option ->
                            key(option.key) {
                                CompactChoiceMenuItem(
                                    label = option.label,
                                    selected = option.key == selectedKey,
                                    autoFocus = option.key == (options.firstOrNull { it.key == selectedKey } ?: options.firstOrNull())?.key,
                                    enabled = enabled && expanded,
                                    onClick = {
                                        if (mounted && expanded && enabled && currentOptions.any { it.key == option.key }) {
                                            expanded = false
                                            onSelect(option.key)
                                        }
                                    },
                                    modifier = Modifier.semantics {
                                        contentDescription = "$label: ${option.label}"
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
