package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import com.jakewharton.mosaic.LocalTerminalState
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Arrangement
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.SubcomposeLayout
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.acp.AcpClientDialog
import io.github.stream29.kodex.app.acp.AcpConfigState
import io.github.stream29.kodex.app.acp.AcpConfigViewModel
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiChoiceOption
import io.github.stream29.kodex.app.ui.UiTextInput
import io.github.stream29.kodex.cli.components.TextInput
import io.github.stream29.kodex.cli.components.TextInputLayout
import io.github.stream29.kodex.cli.components.TextInputState
import io.github.stream29.kodex.cli.components.TextInputValue
import io.github.stream29.kodex.cli.components.TuiCheckbox
import io.github.stream29.kodex.cli.components.TuiDialogActionRow
import io.github.stream29.kodex.cli.components.TuiDropdownMenu
import io.github.stream29.kodex.cli.components.TuiDropdownState
import io.github.stream29.kodex.cli.components.TuiDropdownTrigger
import io.github.stream29.kodex.cli.components.TuiInteractionStyle
import io.github.stream29.kodex.cli.components.TuiPopupMenuItem
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.rememberTuiDropdownState
import io.github.stream29.kodex.cli.history.WrappedHistoryText
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

@Composable
internal fun MosaicAcpSettings(state: AcpConfigState, model: AcpConfigViewModel, fields: SettingsRenderer) {
    fields.SectionHeader("ACP clients") {
        SettingsActionButton("Add") {
            val environments = model.state.value.environments
            val suggested = environments.firstOrNull { it.status == EnvironmentStatus.Online }
                ?: environments.singleOrNull()
            model.add(suggested?.environmentId?.value.orEmpty())
        }
    }
    for (client in state.clients) {
        key(client.id) {
            fields.Entry(client.name, client.launchLabel(), client.statusLabel(), enabled = true) { model.details(client.id) }
        }
    }
    if (state.loading) WrappedHistoryText("Loading ACP clients…")
    else if (state.clients.isEmpty() && state.loadError == null) WrappedHistoryText("No ACP clients configured.")
    state.loadError?.let { WrappedHistoryText(it, color = TuiTheme.colorScheme.error) }
    SettingsActionButton("Refresh", enabled = !state.loading, onClick = model::refresh)
}

@Composable
internal fun BoxScope.MosaicAcpClientDialog(state: AcpConfigState, model: AcpConfigViewModel) {
    when (val dialog = state.dialog) {
        AcpClientDialog.Hidden -> Unit
        is AcpClientDialog.Details -> key(dialog.token) {
            val dismiss = { model.dismiss(dialog.token) }
            val client = dialog.client
            SettingsModalDialogFrame("ACP client details", 72, dismiss, scrollContent = true, content = {
                WrappedHistoryText(client.name, textStyle = TuiTheme.typography.title)
                WrappedHistoryText(client.launchLabel())
                WrappedHistoryText(client.statusLabel())
                if (client.args.isNotEmpty()) WrappedHistoryText("Args: ${client.args.joinToString(" ")}")
                if (client.cachedConfigOptions.isNotEmpty()) {
                    WrappedHistoryText("Options: ${client.cachedConfigOptions.joinToString(", ") { it.name }}")
                }
                dialog.probeError?.let { WrappedHistoryText(it, color = TuiTheme.colorScheme.error) }
                TuiDialogActionRow(Modifier.fillMaxWidth()) {
                    SettingsActionButton(
                        if (dialog.probing) "Probing…" else "Probe options", enabled = client.online && !dialog.probing,
                    ) { model.probeOptions(dialog.token) }
                    SettingsActionButton("Edit", enabled = !dialog.probing) { model.edit(dialog.token) }
                    SettingsDangerButton("Delete", enabled = !dialog.probing) { model.requestDelete(dialog.token) }
                    SettingsActionButton("Close", autoFocus = true, onClick = dismiss)
                }
            })
        }
        is AcpClientDialog.Editing -> key(dialog.token) { AcpClientEditor(dialog, state.environments, model) }
        is AcpClientDialog.Deleting -> key(dialog.token) {
            val dismiss = { model.dismiss(dialog.token) }
            SettingsModalDialogFrame("Delete ACP client", 56, dismiss, scrollContent = true, content = {
                WrappedHistoryText("Delete ${dialog.client.name}?")
                dialog.error?.let { WrappedHistoryText(it, color = TuiTheme.colorScheme.error) }
                TuiDialogActionRow(Modifier.fillMaxWidth()) {
                    SettingsActionButton("Cancel", enabled = !dialog.deleting, autoFocus = true, onClick = dismiss)
                    SettingsDangerButton(if (dialog.deleting) "Deleting…" else "Delete", enabled = !dialog.deleting) {
                        model.confirmDelete(dialog.token)
                    }
                }
            })
        }
    }
}

@Composable
private fun BoxScope.AcpClientEditor(
    dialog: AcpClientDialog.Editing, environments: List<EnvironmentDescriptor>, model: AcpConfigViewModel,
) {
    val environment = rememberTuiDropdownState()
    val selectable = dialog.cachedConfigOptions.filter { it.type == "select" && it.options.isNotEmpty() }
    val dropdowns = selectable.associate { option ->
        option.id to key(option.id) { rememberTuiDropdownState() }
    }
    val fields = remember(environment, dropdowns) {
        MosaicSettingsRenderer(dropdowns.mapKeys { (id, _) -> "default:$id" } + ("environment" to environment))
    }
    val options = environments.map {
        UiChoiceOption(it.environmentId.value, "${it.displayName} (${it.status})")
    }
    val enabled = !dialog.saving && !dialog.probing
    val launchEditable = enabled && dialog.isNew
    val dismiss = { model.dismiss(dialog.token) }
    fun update(change: AcpClientDialog.Editing.() -> AcpClientDialog.Editing) {
        val current = model.state.value.dialog as? AcpClientDialog.Editing ?: return
        if (current.token != dialog.token) return
        val next = current.change()
        model.updateDraft(next.token, next.name, next.environmentId, next.command, next.argsText, next.defaults)
    }
    SettingsModalDialogFrame(
        if (dialog.isNew) "Add ACP client" else "Edit ACP client", 72, dismiss, scrollContent = true, content = {
            UiTextInput(dialog.name, { update { copy(name = it) } }, "Name", enabled = enabled, autoFocus = true)
            fields.Choice(
                "environment", "Environment", options, dialog.environmentId.ifBlank { "Select environment" },
                { id -> update { copy(environmentId = id) } },
                enabled = launchEditable,
                supportingText = when {
                    !dialog.isNew -> "Add a new ACP client to use a different environment, command, or arguments."
                    options.isEmpty() -> "No environments registered."
                    else -> null
                },
            )
            UiTextInput(dialog.command, { update { copy(command = it) } }, "Command", enabled = launchEditable)
            UiTextInput(dialog.argsText, { update { copy(argsText = it) } }, "Args", enabled = launchEditable)
            fields.Section("Defaults") {
                val configOptions = dialog.cachedConfigOptions.associateBy { it.id }
                val ids = configOptions.keys + dialog.defaults.keys
                if (ids.isEmpty()) WrappedHistoryText("Save the launch settings, then probe options to configure defaults.")
                for (id in ids) {
                    key(id) {
                        val option = configOptions[id]
                        val value = dialog.defaults[id].orEmpty()
                        val setDefault: (String) -> Unit = { next ->
                            update { copy(defaults = if (next.isEmpty()) defaults - id else defaults + (id to next)) }
                        }
                        if (id in dropdowns && option != null) {
                            fields.Choice(
                                "default:$id", option.name,
                                listOf(UiChoiceOption("", "Agent default")) + option.options.map { UiChoiceOption(it.value, it.name) },
                                value, setDefault, enabled = enabled, supportingText = null,
                            )
                        } else {
                            UiTextInput(value, setDefault, option?.name ?: id, enabled = enabled)
                        }
                    }
                }
            }
            (dialog.error ?: dialog.probeError)?.let { WrappedHistoryText(it, color = TuiTheme.colorScheme.error) }
            TuiDialogActionRow(Modifier.fillMaxWidth()) {
                SettingsPrimaryButton(if (dialog.saving) "Saving…" else "Save", enabled = enabled) { model.save(dialog.token) }
                SettingsActionButton("Cancel", enabled = !dialog.saving, onClick = dismiss)
            }
        },
    )
    with(fields) { Menus() }
}

private fun AcpClientConfig.launchLabel(): String =
    "$command on ${environmentName.ifBlank { environmentId }}"

private fun AcpClientConfig.statusLabel(): String = if (online) "Online" else "Offline"

/** Retains only field presentation and existing Native anchors; menus remain in the caller's BoxScope. */
internal class MosaicSettingsRenderer(
    private val choices: Map<String, TuiDropdownState> = emptyMap(),
    private val inlineTriggerKeys: Set<String> = emptySet(),
) : SettingsRenderer {
    private val menus = mutableStateMapOf<String, ChoiceBinding>()

    @Composable
    override fun Section(title: String, content: @Composable () -> Unit) {
        SettingsSection(title = title, content = content)
    }

    @Composable
    override fun SectionHeader(title: String, actions: @Composable () -> Unit) {
        Row(
            modifier = Modifier.fillMaxWidth().background(SettingsSectionHeaderBackground),
            horizontalArrangement = Arrangement.spacedBy(1),
        ) {
            Text(title, color = SettingsForeground, textStyle = TuiTheme.typography.title)
            actions()
        }
    }

    @Composable
    override fun Item(label: String, supportingText: String?, enabled: Boolean, content: @Composable () -> Unit) {
        SettingsItem(label = label, supportingText = supportingText, enabled = enabled) { content() }
    }

    @Composable
    override fun Entry(label: String, enabled: Boolean, onClick: () -> Unit) {
        SettingsContentButton(label = label, modifier = Modifier.fillMaxWidth(), enabled = enabled, onClick = onClick)
    }

    @Composable
    override fun Entry(
        label: String,
        supportingText: String?,
        trailingText: String?,
        enabled: Boolean,
        onClick: () -> Unit,
    ) {
        Column(modifier = Modifier.fillMaxWidth().background(SettingsFieldBackground)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(1),
            ) {
                SettingsContentButton(label = label, enabled = enabled, onClick = onClick)
                trailingText?.let { status ->
                    Text(
                        value = status,
                        color = SettingsSupportingForeground,
                        textStyle = TuiTheme.typography.supporting,
                    )
                }
            }
            supportingText?.let { text ->
                Text(
                    value = text,
                    modifier = Modifier.fillMaxWidth(),
                    color = SettingsSupportingForeground,
                    textStyle = TuiTheme.typography.supporting,
                )
            }
        }
    }

    @Composable
    override fun Action(
        label: String,
        onClick: () -> Unit,
        enabled: Boolean,
        autoFocus: Boolean,
        role: UiActionRole,
    ) {
        when (role) {
            UiActionRole.Primary -> SettingsPrimaryButton(
                label, enabled = enabled, autoFocus = autoFocus, onClick = onClick,
            )
            UiActionRole.Destructive -> SettingsDangerButton(
                label, enabled = enabled, autoFocus = autoFocus, onClick = onClick,
            )
            UiActionRole.Normal, UiActionRole.Secondary -> SettingsActionButton(
                label, enabled = enabled, autoFocus = autoFocus, onClick = onClick,
            )
        }
    }

    @Composable
    override fun Toggle(
        label: String,
        checked: Boolean,
        onChange: (Boolean) -> Unit,
        enabled: Boolean,
        supportingText: String?,
    ) {
        SettingsCheckboxItem(
            label, checked, onChange, enabled = enabled, supportingText = supportingText,
        )
    }

    @Composable
    override fun InlineToggle(
        label: String,
        contentDescription: String,
        checked: Boolean,
        onChange: (Boolean) -> Unit,
        enabled: Boolean,
    ) {
        TuiCheckbox(
            label = label,
            checked = checked,
            onCheckedChange = onChange,
            color = SettingsForeground,
            idleTextStyle = TuiTheme.typography.body,
            interactionStyle = TuiInteractionStyle.PreserveColors,
            enabled = enabled,
        )
    }

    @Composable
    override fun TextField(
        token: Any,
        label: String,
        value: String,
        autoFocus: Boolean,
        onChange: (String) -> Unit,
    ) {
        key(token, label) {
            val input = remember { TextInputState(TextInputValue(value)) }
            val focus = remember { FocusRequester() }
            val columns = LocalTerminalState.current.size.columns.coerceAtLeast(1)
            LaunchedEffect(value) {
                if (input.value.text != value) {
                    input.reset(TextInputValue(value, input.value.cursorOffset.coerceAtMost(value.length)))
                }
            }
            Text(label, color = SettingsForeground)
            SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
                val width = minOf(constraints.maxWidth, columns).coerceAtLeast(1)
                val nodes = subcompose(label) {
                    TextInput(
                        input,
                        TextInputLayout.create(input.value, width),
                        Modifier.fillMaxWidth(),
                        focusRequester = focus,
                        autoFocus = autoFocus,
                        onValueChanged = { onChange(it.text) },
                    )
                    LaunchedEffect(autoFocus, focus) {
                        if (autoFocus) {
                            withFrameNanos { }
                            focus.requestFocus()
                        }
                    }
                }.map { it.measure(constraints) }
                layout(nodes.maxOfOrNull { it.width } ?: 0, nodes.maxOfOrNull { it.height } ?: 0) {
                    nodes.forEach { it.place(0, 0) }
                }
            }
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
            val dropdown = requireNotNull(choices[fieldKey]) { "Missing Native choice anchor: $fieldKey" }
            val projection = rememberUpdatedState(ChoiceProjection(options, selectedKey, onSelect, enabled))
            val binding = remember(dropdown) { ChoiceBinding(dropdown, projection) }
            DisposableEffect(fieldKey, binding) {
                menus[fieldKey] = binding
                onDispose {
                    dropdown.dismiss()
                    if (menus[fieldKey] === binding) menus.remove(fieldKey)
                }
            }
            LaunchedEffect(enabled, options.isEmpty()) { if (!enabled || options.isEmpty()) dropdown.dismiss() }
            val selectedLabel = options.firstOrNull { it.key == selectedKey }?.label ?: selectedKey
            if (fieldKey in inlineTriggerKeys) Row {
                Text("$label: ")
                TuiDropdownTrigger(dropdown, selectedLabel, enabled = enabled && options.isNotEmpty(), autoFocus = true)
            } else SettingsDropdownField(
                label = label,
                selectedLabel = selectedLabel,
                dropdownState = dropdown,
                enabled = enabled && options.isNotEmpty(),
                supportingText = supportingText,
            )
        }
    }

    @Composable
    fun BoxScope.Menus() {
        menus.values.forEach { binding ->
            key(binding) {
                val projection by binding.projection
                TuiDropdownMenu(
                    dropdownState = binding.dropdown,
                    backgroundColor = PopupMenuBackground,
                ) {
                    projection.options.forEach { option ->
                        TuiPopupMenuItem(
                            key = option.key, selected = option.key == projection.selectedKey,
                            enabled = projection.enabled,
                            onClick = { if (projection.enabled) projection.onSelect(option.key) },
                        ) { Text(option.label) }
                    }
                }
            }
        }
    }
}

private class ChoiceBinding(val dropdown: TuiDropdownState, val projection: State<ChoiceProjection>)
private data class ChoiceProjection(
    val options: List<UiChoiceOption>, val selectedKey: String, val onSelect: (String) -> Unit, val enabled: Boolean,
)
