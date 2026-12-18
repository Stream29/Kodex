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
import io.github.stream29.kodex.app.schedules.ScheduleMutation
import io.github.stream29.kodex.app.schedules.ScheduleEditDraft
import io.github.stream29.kodex.app.schedules.ScheduleEditMode
import io.github.stream29.kodex.app.schedules.changesFrom
import io.github.stream29.kodex.app.schedules.from
import io.github.stream29.kodex.app.schedules.view.ScheduleMessageInput
import io.github.stream29.kodex.app.ui.UiTextInput
import io.github.stream29.kodex.cli.components.TuiCheckbox
import io.github.stream29.kodex.cli.components.TuiDialogActionRow
import io.github.stream29.kodex.cli.components.TuiDropdownMenu
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.rememberTuiDropdownState
import io.github.stream29.kodex.cli.components.terminalDiagnosticText
import io.github.stream29.kodex.cli.history.WrappedHistoryText
import io.github.stream29.kodex.cli.sessioncatalog.visiblePathText
import io.github.stream29.kodex.cli.settings.SettingsActionButton
import io.github.stream29.kodex.cli.settings.SettingsDangerButton
import io.github.stream29.kodex.cli.settings.SettingsDropdownField
import io.github.stream29.kodex.cli.settings.SettingsModalDialogFrame
import io.github.stream29.kodex.cli.settings.SettingsPrimaryButton

@Composable
internal fun BoxScope.ScheduleMutationDialog(
    record: ScheduleItem,
    sessionTitle: String,
    deleting: Boolean,
    pending: Boolean,
    actionError: String?,
    live: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (ScheduleMutation) -> Unit,
) {
    var draft by remember(record) { mutableStateOf(ScheduleEditDraft.from(record)) }
    val modes = rememberTuiDropdownState()
    val result = remember(record, draft, deleting) { if (deleting) null else runCatching { draft.changesFrom(record) } }
    val changes = result?.getOrNull()
    val canSubmit = live && !pending && (deleting || changes?.changed == true)
    val submit by rememberUpdatedState<() -> Unit>({
        if (canSubmit) onSubmit(if (deleting) ScheduleMutation.Delete else checkNotNull(changes))
    })
    SettingsModalDialogFrame(if (deleting) "Delete schedule" else "Edit schedule", if (deleting) 56 else 60,
        onDismiss, scrollContent = true, content = {
        if (deleting) {
            WrappedHistoryText("Delete “${record.title().visiblePathText()}” from ${sessionTitle.visiblePathText()}?")
        } else {
            UiTextInput(
                draft.description,
                { draft = draft.copy(description = it) },
                "Description",
                autoFocus = true,
                enabled = !pending,
                onSubmit = submit,
            )
            ScheduleMessageInput(draft.message, !pending) { draft = draft.copy(message = it) }
            TuiCheckbox("Enabled", draft.enabled, { draft = draft.copy(enabled = it) }, enabled = !pending)
            SettingsDropdownField("Trigger type", draft.mode.label(), modes, enabled = !pending)
            key(draft.mode) {
                when (draft.mode) {
                    ScheduleEditMode.At -> UiTextInput(
                        draft.at, { draft = draft.copy(at = it) }, "ISO-8601 instant", enabled = !pending, onSubmit = submit,
                    )
                    ScheduleEditMode.DelaySeconds -> UiTextInput(
                        draft.delaySeconds, { draft = draft.copy(delaySeconds = it) }, "Seconds from save",
                        enabled = !pending, onSubmit = submit,
                    )
                    ScheduleEditMode.Cron -> {
                        UiTextInput(
                            draft.cron, { draft = draft.copy(cron = it) }, "Cron expression", enabled = !pending, onSubmit = submit,
                        )
                        WrappedHistoryText("CRON_TZ=Asia/Shanghai 0 9 * * 1-5")
                    }
                }
            }
        }
        result?.exceptionOrNull()?.let {
            WrappedHistoryText((it.message ?: it.toString()).terminalDiagnosticText(), color = TuiTheme.colorScheme.error)
        }
        actionError?.let { WrappedHistoryText(it.terminalDiagnosticText(), color = TuiTheme.colorScheme.error) }
        TuiDialogActionRow(Modifier.fillMaxWidth()) {
            SettingsActionButton("Cancel", enabled = !pending, autoFocus = deleting, onClick = onDismiss)
            if (deleting) {
                SettingsDangerButton(if (pending) "Deleting…" else "Delete", enabled = canSubmit, onClick = submit)
            } else {
                SettingsPrimaryButton(if (pending) "Saving…" else "Save", enabled = canSubmit, onClick = submit)
            }
        }
    })
    if (!deleting && !pending) TuiDropdownMenu(
        dropdownState = modes,
        options = ScheduleEditMode.entries,
        selected = draft.mode,
        optionLabel = { it.label() },
        onSelect = { draft = draft.copy(mode = it) },
        backgroundColor = TuiTheme.colorScheme.surfaceContainer,
    )
}

private fun ScheduleEditMode.label(): String = when (this) {
    ScheduleEditMode.At -> "One-shot at"
    ScheduleEditMode.DelaySeconds -> "Delay seconds"
    ScheduleEditMode.Cron -> "Cron"
}
