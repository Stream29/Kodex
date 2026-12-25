package io.github.stream29.kodex.cli.schedules

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import io.github.stream29.kodex.app.schedules.ScheduleDialogHandle
import io.github.stream29.kodex.app.schedules.ScheduleDialogIntent
import io.github.stream29.kodex.app.schedules.ScheduleDialogState
import io.github.stream29.kodex.app.schedules.ScheduleEditMode
import io.github.stream29.kodex.app.schedules.view.ScheduleMessageInput
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextInput
import io.github.stream29.kodex.app.tui.components.TuiCheckbox
import io.github.stream29.kodex.app.tui.components.TuiDialogActionRow
import io.github.stream29.kodex.app.tui.components.TuiDropdownMenu
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.rememberTuiDropdownState
import io.github.stream29.kodex.app.tui.renderer.components.terminalDiagnosticText
import io.github.stream29.kodex.app.tui.components.history.WrappedHistoryText
import io.github.stream29.kodex.app.tui.renderer.sessioncatalog.visiblePathText
import io.github.stream29.kodex.cli.settings.SettingsActionButton
import io.github.stream29.kodex.cli.settings.SettingsDangerButton
import io.github.stream29.kodex.cli.settings.SettingsDropdownField
import io.github.stream29.kodex.cli.settings.SettingsModalDialogFrame
import io.github.stream29.kodex.cli.settings.SettingsPrimaryButton

@Composable
internal fun BoxScope.ScheduleMutationDialog(
    handle: ScheduleDialogHandle,
    state: ScheduleDialogState,
    sessionTitle: String,
    onDismiss: () -> Unit,
) {
    val deleting = state.intent == ScheduleDialogIntent.Delete
    val draft = state.draft
    val modes = rememberTuiDropdownState()
    val submit = remember(handle) { { handle.submit(); Unit } }
    SettingsModalDialogFrame(
        if (deleting) "Delete schedule" else "Edit schedule",
        if (deleting) 56 else 60,
        onDismiss,
        content = {
            if (deleting) {
                WrappedHistoryText("Delete “${state.baseline.title().visiblePathText()}” from ${sessionTitle.visiblePathText()}?")
            } else {
                UiTextInput(
                    draft.description,
                    { value -> handle.updateDraft { it.copy(description = value) } },
                    "Description",
                    autoFocus = true,
                    enabled = state.canEdit,
                    onSubmit = submit,
                )
                ScheduleMessageInput(draft.message, state.canEdit) { value ->
                    handle.updateDraft { it.copy(message = value) }
                }
                TuiCheckbox(
                    "Enabled",
                    draft.enabled,
                    { checked -> handle.updateDraft { it.copy(enabled = checked) } },
                    enabled = state.canEdit,
                )
                SettingsDropdownField("Trigger type", draft.mode.label(), modes, enabled = state.canEdit)
                key(draft.mode) {
                    when (draft.mode) {
                        ScheduleEditMode.At -> UiTextInput(
                            draft.at,
                            { value -> handle.updateDraft { it.copy(at = value) } },
                            "ISO-8601 instant",
                            enabled = state.canEdit,
                            onSubmit = submit,
                        )
                        ScheduleEditMode.DelaySeconds -> UiTextInput(
                            draft.delaySeconds,
                            { value -> handle.updateDraft { it.copy(delaySeconds = value) } },
                            "Seconds from save",
                            enabled = state.canEdit,
                            onSubmit = submit,
                        )
                        ScheduleEditMode.Cron -> {
                            UiTextInput(
                                draft.cron,
                                { value -> handle.updateDraft { it.copy(cron = value) } },
                                "Cron expression",
                                enabled = state.canEdit,
                                onSubmit = submit,
                            )
                            WrappedHistoryText("CRON_TZ=Asia/Shanghai 0 9 * * 1-5")
                        }
                    }
                }
            }
            state.validationError?.let {
                WrappedHistoryText(it.terminalDiagnosticText(), color = TuiTheme.colorScheme.error)
            }
            state.actionError?.let {
                WrappedHistoryText(it.terminalDiagnosticText(), color = TuiTheme.colorScheme.error)
            }
            TuiDialogActionRow(Modifier.fillMaxWidth()) {
                SettingsActionButton("Cancel", enabled = state.canDismiss, autoFocus = deleting, onClick = onDismiss)
                if (deleting) {
                    SettingsDangerButton(if (state.pending) "Deleting…" else "Delete", enabled = state.canSubmit, onClick = submit)
                } else {
                    SettingsPrimaryButton(if (state.pending) "Saving…" else "Save", enabled = state.canSubmit, onClick = submit)
                }
            }
        },
    )
    if (state.canEdit) TuiDropdownMenu(
        dropdownState = modes,
        options = ScheduleEditMode.entries,
        selected = draft.mode,
        optionLabel = { it.label() },
        onSelect = { mode -> handle.updateDraft { it.copy(mode = mode) } },
        backgroundColor = TuiTheme.colorScheme.surfaceContainer,
    )
}

private fun ScheduleEditMode.label(): String = when (this) {
    ScheduleEditMode.At -> "One-shot at"
    ScheduleEditMode.DelaySeconds -> "Delay seconds"
    ScheduleEditMode.Cron -> "Cron"
}
