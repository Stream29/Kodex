package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModel
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerLifecycle
import io.github.stream29.kodex.frontend.component.widgets.ui.UiEditor
import io.github.stream29.kodex.cli.settings.NewLineKey

@Composable
public actual fun NewSessionDraft(
    viewModel: NewSessionViewModel,
    newLineKey: NewLineKey,
    onSubmit: (expectedRevision: Long) -> Unit,
    maximumEditorLines: Int,
    frame: @Composable (content: @Composable () -> Unit) -> Unit,
) {
    val composerViewModel = viewModel.composer
    val state by composerViewModel.state.collectAsState()
    val submitting by viewModel.submitting.collectAsState()
    frame {
        key(composerViewModel, state.ownerId) {
            UiEditor(
                state.text, state.cursorOffset,
                revision = state.revision,
                onChange = { text, cursor ->
                    if (viewModel.submitting.value) null else composerViewModel.update(text, cursor)
                },
                onSubmit = { text, cursor ->
                    if (!viewModel.submitting.value) {
                        // Edits publish through onChange. The widget may still lag a restored draft.
                        val current = composerViewModel.state.value
                        if (current.lifecycle == ComposerLifecycle.Open &&
                            current.text == text && current.cursorOffset == cursor
                        ) {
                            onSubmit(current.revision)
                        }
                    }
                },
                autoFocus = true,
                readOnly = submitting,
                maximumLines = maximumEditorLines,
                submitKey = newLineKey.submitKey,
                isReadOnly = { viewModel.submitting.value },
            )
        }
    }
}
