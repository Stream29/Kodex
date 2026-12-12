package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Arrangement
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiChoiceOption
import io.github.stream29.kodex.app.ui.UiTextInput
import io.github.stream29.kodex.cli.components.TuiCheckbox
import io.github.stream29.kodex.cli.components.TuiDropdownMenu
import io.github.stream29.kodex.cli.components.TuiDropdownState
import io.github.stream29.kodex.cli.components.TuiInteractionStyle
import io.github.stream29.kodex.cli.components.TuiPopupMenuItem
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.rememberTuiDropdownState

/** Retains only field presentation and existing Native anchors; menus remain in the caller's BoxScope. */
internal class MosaicSettingsRenderer(
    private val choices: Map<String, TuiDropdownState> = emptyMap(),
) : PasswordSettingsRenderer {
    private val menus = mutableStateMapOf<String, ChoiceBinding>()

    fun dismissAll() {
        choices.values.forEach(TuiDropdownState::dismiss)
        menus.values.forEach { it.dropdown.dismiss() }
    }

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
        Entry(
            label = label,
            supportingText = supportingText,
            trailingText = trailingText,
            enabled = enabled,
            autoFocus = false,
            onClick = onClick,
        )
    }

    @Composable
    override fun Entry(
        label: String,
        supportingText: String?,
        trailingText: String?,
        enabled: Boolean,
        autoFocus: Boolean,
        onClick: () -> Unit,
    ) {
        Column(modifier = Modifier.fillMaxWidth().background(SettingsFieldBackground)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(1),
            ) {
                SettingsContentButton(label = label, enabled = enabled, autoFocus = autoFocus, onClick = onClick)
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
        TextField(token, label, value, autoFocus, enabled = true, onSubmit = {}, onChange = onChange)
    }

    @Composable
    override fun TextField(
        token: Any,
        label: String,
        value: String,
        autoFocus: Boolean,
        enabled: Boolean,
        onSubmit: () -> Unit,
        onChange: (String) -> Unit,
    ) {
        key(token, label) {
            UiTextInput(
                text = value,
                onChange = onChange,
                label = label,
                enabled = enabled,
                autoFocus = autoFocus,
                onSubmit = onSubmit,
            )
        }
    }

    @Composable
    override fun PasswordField(
        token: Any,
        label: String,
        value: String,
        onChange: (String) -> Unit,
    ) {
        PasswordField(token, label, value, autoFocus = false, onChange = onChange)
    }

    @Composable
    override fun PasswordField(
        token: Any,
        label: String,
        value: String,
        autoFocus: Boolean,
        onChange: (String) -> Unit,
    ) {
        key(token, label) { MosaicPasswordField(label, value, autoFocus = autoFocus, readOnly = false, onChange = onChange) }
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
            val dropdown = choices[fieldKey] ?: rememberTuiDropdownState()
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
            SettingsDropdownField(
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
                            enabled = projection.enabled && option.enabled,
                            onClick = {
                                val latest = binding.projection.value
                                if (latest.enabled && latest.options.any { it.key == option.key && it.enabled }) {
                                    latest.onSelect(option.key)
                                }
                            },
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
