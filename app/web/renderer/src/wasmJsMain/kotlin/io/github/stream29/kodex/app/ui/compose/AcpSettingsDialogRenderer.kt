package io.github.stream29.kodex.app.ui.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import io.github.stream29.kodex.app.acp.AcpClientDialog
import io.github.stream29.kodex.app.acp.AcpConfigViewModel
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.UiChoiceOption
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextInput
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

@Composable
internal fun AcpSettingsDialog(
    dialog: AcpClientDialog,
    model: AcpConfigViewModel,
    fields: SettingsRenderer,
    environments: List<EnvironmentDescriptor>,
    onSave: () -> Unit,
) {
    when (dialog) {
        AcpClientDialog.Hidden -> Unit
        is AcpClientDialog.Details -> key(dialog.token) {
            val dismiss = { model.dismiss(dialog.token) }
            val client = dialog.client
            ApplicationDialog("ACP client details", dismiss) {
                AcpDetail("Name", client.name)
                AcpDetail("Environment", client.environmentName)
                AcpDetail("Status", if (client.online) "Online" else "Offline")
                AcpDetail("Command", client.command)
                AcpDetail("Arguments", client.args.joinToString(" ").ifEmpty { "None" })
                AcpDetail("Defaults", client.defaults.entries.joinToString(", ") { (id, value) -> "$id: $value" }
                    .ifEmpty { "None" })
                AcpDetail("Cached options", client.cachedConfigOptions.size.toString())
                dialog.probeError?.let { UiText(it, UiTextRole.Error) }
                UiActions {
                    UiAction("Edit", { model.edit(dialog.token) })
                    UiAction("Delete", { model.requestDelete(dialog.token) }, role = UiActionRole.Destructive)
                    UiAction(
                        if (dialog.probing) "Probing options…" else "Probe options",
                        { model.probeOptions(dialog.token) },
                        enabled = client.online && !dialog.probing,
                    )
                    UiAction("Close", dismiss)
                }
            }
        }
        is AcpClientDialog.Editing -> key(dialog.token) {
            AcpClientEditor(dialog, model, fields, environments, onSave)
        }
        is AcpClientDialog.Deleting -> key(dialog.token) {
            val dismiss = { model.dismiss(dialog.token) }
            ApplicationDialog("Delete ACP client", dismiss) {
                UiText("Delete '${dialog.client.name}'?")
                dialog.error?.let { UiText(it, UiTextRole.Error) }
                UiActions {
                    UiAction("Cancel", dismiss, enabled = !dialog.deleting, autoFocus = true)
                    UiAction(
                        if (dialog.deleting) "Deleting…" else "Delete", { model.confirmDelete(dialog.token) },
                        enabled = !dialog.deleting, role = UiActionRole.Destructive,
                    )
                }
            }
        }
    }
}

@Composable
private fun AcpDetail(label: String, value: String) {
    UiText("$label: $value", UiTextRole.Supporting)
}

@Composable
private fun AcpClientEditor(
    dialog: AcpClientDialog.Editing,
    model: AcpConfigViewModel,
    fields: SettingsRenderer,
    environments: List<EnvironmentDescriptor>,
    onSave: () -> Unit,
) {
    val dismiss = { model.dismiss(dialog.token) }
    val editable = !dialog.saving && !dialog.probing
    val launchEditable = editable && dialog.isNew
    fun change(transform: AcpClientDialog.Editing.() -> AcpClientDialog.Editing) {
        val current = model.state.value.dialog as? AcpClientDialog.Editing ?: return
        if (current.token != dialog.token) return
        val draft = current.transform()
        model.updateDraft(draft.token, draft.name, draft.environmentId, draft.command, draft.argsText, draft.defaults)
    }
    fun setDefault(id: String, value: String?) = change {
        copy(defaults = if (value == null) defaults - id else defaults + (id to value))
    }
    ApplicationDialog(if (dialog.isNew) "Add ACP client" else "Edit ACP client", dismiss) {
        UiTextInput(dialog.name, { name -> change { copy(name = name) } }, "Name", enabled = editable, autoFocus = true)
        fields.Choice(
            fieldKey = "acp-environment", label = "Environment",
            options = environments.map { environment ->
                val id = environment.environmentId.value
                val name = environment.displayName
                val label = if (name.isBlank() || name == id) id else "$name ($id)"
                UiChoiceOption(id, if (environment.status == EnvironmentStatus.Offline) "$label · Offline" else label)
            },
            selectedKey = dialog.environmentId.ifBlank { "Select an environment" },
            onSelect = { id -> change { copy(environmentId = id) } },
            enabled = launchEditable,
            supportingText = when {
                !dialog.isNew -> "Add a new ACP client to use a different environment, command, or arguments."
                environments.isEmpty() -> "Register an execution environment in Settings first."
                else -> null
            },
        )
        UiTextInput(dialog.command, { command -> change { copy(command = command) } }, "Command", enabled = launchEditable)
        UiTextInput(dialog.argsText, { args -> change { copy(argsText = args) } }, "Arguments", enabled = launchEditable)
        UiText("Default options (optional)", UiTextRole.Title)
        val cachedIds = dialog.cachedConfigOptions.map { it.id }.toSet()
        for (option in dialog.cachedConfigOptions) {
            val savedValue = dialog.defaults[option.id]
            val choices = option.options.map { UiChoiceOption("value:${it.value}", it.name) }
            val unlisted = savedValue?.takeUnless { value -> option.options.any { it.value == value } }
            fields.Choice(
                fieldKey = "acp-default-${option.id}", label = option.name,
                options = listOf(UiChoiceOption("", "Use client default")) + choices +
                    listOfNotNull(unlisted?.let { UiChoiceOption("value:$it", it) }),
                selectedKey = savedValue?.let { "value:$it" }.orEmpty(),
                onSelect = { setDefault(option.id, it.takeIf(String::isNotEmpty)?.removePrefix("value:")) },
                enabled = editable, supportingText = null,
            )
        }
        val manualIds = if (cachedIds.isEmpty()) setOf("model", "thought_level", "mode") else emptySet()
        for (id in (manualIds + dialog.defaults.keys) - cachedIds) {
            key(id) {
                UiTextInput(dialog.defaults[id].orEmpty(), { setDefault(id, it.ifEmpty { null }) }, id, enabled = editable)
            }
        }
        (dialog.error ?: dialog.probeError)?.let { UiText(it, UiTextRole.Error) }
        UiActions {
            UiAction("Cancel", dismiss, enabled = !dialog.saving)
            UiAction(
                if (dialog.saving) "Saving…" else "Save", onSave,
                enabled = editable, role = UiActionRole.Primary,
            )
        }
    }
}
