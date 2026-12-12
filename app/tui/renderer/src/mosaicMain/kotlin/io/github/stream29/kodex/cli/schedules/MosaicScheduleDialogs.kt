package io.github.stream29.kodex.cli.schedules

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import io.github.stream29.kodex.app.schedules.ScheduleItem
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.app.schedules.ScheduleEditDraft
import io.github.stream29.kodex.app.schedules.ScheduleEditMode
import io.github.stream29.kodex.app.schedules.ScheduleSessionGroup
import io.github.stream29.kodex.app.schedules.changesFrom
import io.github.stream29.kodex.app.schedules.from
import io.github.stream29.kodex.app.ui.UiTextInput
import io.github.stream29.kodex.cli.components.TuiDialogActionRow
import io.github.stream29.kodex.cli.components.TuiDropdownMenu
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.rememberTuiDropdownState
import io.github.stream29.kodex.cli.history.WrappedHistoryText
import io.github.stream29.kodex.cli.sessioncatalog.visiblePathText
import io.github.stream29.kodex.cli.settings.SettingsActionButton
import io.github.stream29.kodex.cli.settings.SettingsDangerButton
import io.github.stream29.kodex.cli.settings.SettingsDropdownField
import io.github.stream29.kodex.cli.settings.SettingsModalDialogFrame
import io.github.stream29.kodex.cli.settings.SettingsPrimaryButton

@Composable
internal fun BoxScope.EditScheduleDialog(
    record: ScheduleItem,
    onDismiss: () -> Unit,
    onSave: (ScheduleTriggerSpec?, String?) -> Unit,
) {
    var draft by remember(record) { mutableStateOf(ScheduleEditDraft.from(record)) }
    val modes = rememberTuiDropdownState()
    val result = remember(record, draft) { runCatching { draft.changesFrom(record) } }
    val changes = result.getOrNull()
    val latestChanges by rememberUpdatedState(changes)
    val latestOnSave by rememberUpdatedState(onSave)
    val submit: () -> Unit = {
        latestChanges?.takeIf { it.changed }?.let { edit -> latestOnSave(edit.trigger, edit.description) }
    }
    SettingsModalDialogFrame("Edit schedule", 60, onDismiss, scrollContent = true, content = {
        key(record) {
            UiTextInput(
                draft.description,
                { draft = draft.copy(description = it) },
                "Description",
                autoFocus = true,
                onSubmit = submit,
            )
            SettingsDropdownField("Trigger type", draft.mode.label(), modes)
            key(draft.mode) {
                when (draft.mode) {
                    ScheduleEditMode.At -> UiTextInput(
                        draft.at, { draft = draft.copy(at = it) }, "ISO-8601 instant", onSubmit = submit,
                    )
                    ScheduleEditMode.DelaySeconds -> UiTextInput(
                        draft.delaySeconds, { draft = draft.copy(delaySeconds = it) }, "Seconds from save",
                        onSubmit = submit,
                    )
                    ScheduleEditMode.Cron -> {
                        UiTextInput(
                            draft.cron, { draft = draft.copy(cron = it) }, "Cron expression", onSubmit = submit,
                        )
                        WrappedHistoryText("5 fields, evaluated in the backend time zone.")
                    }
                }
            }
        }
        result.exceptionOrNull()?.let {
            WrappedHistoryText(it.message ?: "Invalid schedule trigger.", color = TuiTheme.colorScheme.error)
        }
        TuiDialogActionRow(Modifier.fillMaxWidth()) {
            SettingsActionButton("Cancel", onClick = onDismiss)
            SettingsPrimaryButton("Save", enabled = changes?.changed == true) {
                if (changes?.changed == true) onSave(changes.trigger, changes.description)
            }
        }
    })
    TuiDropdownMenu(
        dropdownState = modes,
        options = ScheduleEditMode.entries,
        selected = draft.mode,
        optionLabel = { it.label() },
        onSelect = { draft = draft.copy(mode = it) },
        backgroundColor = TuiTheme.colorScheme.surfaceContainer,
    )
}

@Composable
internal fun BoxScope.DeleteScheduleDialog(
    group: ScheduleSessionGroup,
    entry: ScheduleItem,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
) {
    SettingsModalDialogFrame("Delete schedule", 56, onDismiss, scrollContent = true, content = {
        WrappedHistoryText("Delete “${entry.title().visiblePathText()}” from ${group.title.visiblePathText()}?")
        TuiDialogActionRow(Modifier.fillMaxWidth()) {
            SettingsActionButton("Cancel", autoFocus = true, onClick = onDismiss)
            SettingsDangerButton("Delete", onClick = onDelete)
        }
    })
}

private fun ScheduleEditMode.label(): String = when (this) {
    ScheduleEditMode.At -> "One-shot at"
    ScheduleEditMode.DelaySeconds -> "Delay seconds"
    ScheduleEditMode.Cron -> "Cron"
}
