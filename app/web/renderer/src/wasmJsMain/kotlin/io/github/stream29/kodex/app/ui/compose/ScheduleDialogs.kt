package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.app.schedules.ScheduleEditDraft
import io.github.stream29.kodex.app.schedules.ScheduleEditMode
import io.github.stream29.kodex.app.schedules.changesFrom
import io.github.stream29.kodex.app.schedules.from
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextInput
import io.github.stream29.kodex.app.ui.UiTextRole

@Composable
internal fun EditScheduleDialog(
    record: ScheduleRecord,
    onDismiss: () -> Unit,
    onSave: (Long, ScheduleTriggerSpec?, String?) -> Unit,
) {
    val initial = remember(record) { ScheduleEditDraft.from(record) }
    var draft by remember(initial) { mutableStateOf(initial) }
    val (changes, error) = remember(draft, record) {
        try {
            draft.changesFrom(record) to null
        } catch (invalid: IllegalArgumentException) {
            null to (invalid.message ?: "Invalid schedule trigger.")
        }
    }
    val latestChanges by rememberUpdatedState(changes)
    val submit by rememberUpdatedState(onSave)
    val dismiss by rememberUpdatedState(onDismiss)
    val save: () -> Unit = remember(record.scheduleId) {
        {
            latestChanges?.takeIf { it.changed }?.let { edit ->
                submit(record.scheduleId, edit.trigger, edit.description)
                dismiss()
            }
        }
    }
    ApplicationDialog("Edit schedule", onDismiss) {
        UiTextInput(draft.description, { draft = draft.copy(description = it) }, "Description", autoFocus = true)
        UiText("Trigger")
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ScheduleEditMode.entries.forEach { mode ->
                FilterChip(
                    selected = draft.mode == mode,
                    onClick = { draft = draft.copy(mode = mode) },
                    label = {
                        Text(when (mode) {
                            ScheduleEditMode.At -> "One-shot at"
                            ScheduleEditMode.DelaySeconds -> "Delay seconds"
                            ScheduleEditMode.Cron -> "Cron"
                        })
                    },
                )
            }
        }
        when (draft.mode) {
            ScheduleEditMode.At -> {
                UiTextInput(draft.at, { draft = draft.copy(at = it) }, "Trigger instant", onSubmit = save)
                UiText("ISO 8601 timestamp with an offset (for example, 2030-01-01T09:00:00Z).", UiTextRole.Supporting)
            }
            ScheduleEditMode.DelaySeconds -> {
                UiTextInput(draft.delaySeconds, { draft = draft.copy(delaySeconds = it) }, "Delay in seconds", onSubmit = save)
                UiText("Seconds from when the backend saves the schedule.", UiTextRole.Supporting)
            }
            ScheduleEditMode.Cron -> {
                UiTextInput(draft.cron, { draft = draft.copy(cron = it) }, "Cron expression", onSubmit = save)
                UiText("A five-field cron expression, evaluated in the backend time zone.", UiTextRole.Supporting)
            }
        }
        if (error != null) UiText(error, UiTextRole.Error)
        UiActions {
            UiAction("Cancel", onDismiss)
            UiAction("Save", save, enabled = changes?.changed == true, role = UiActionRole.Primary)
        }
    }
}

@Composable
internal fun DeleteScheduleDialog(
    record: ScheduleRecord,
    sessionTitle: String,
    onDismiss: () -> Unit,
    onDelete: (Long) -> Unit,
) {
    ApplicationDialog("Delete schedule", onDismiss) {
        UiText("Delete “${record.scheduleDisplayTitle()}” from $sessionTitle?")
        UiActions {
            UiAction("Cancel", onDismiss, autoFocus = true)
            UiAction("Delete", {
                onDelete(record.scheduleId)
                onDismiss()
            }, role = UiActionRole.Destructive)
        }
    }
}

internal fun ScheduleRecord.scheduleDisplayTitle(): String = description.ifBlank { "Schedule #$scheduleId" }
