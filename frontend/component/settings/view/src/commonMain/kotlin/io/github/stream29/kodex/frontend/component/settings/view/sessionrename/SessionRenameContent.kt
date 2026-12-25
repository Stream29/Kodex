package io.github.stream29.kodex.frontend.component.settings.view.sessionrename

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
import io.github.stream29.kodex.frontend.component.widgets.ui.TextInputCursorState
import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn
import io.github.stream29.kodex.frontend.component.widgets.ui.UiEditor
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.frontend.component.settings.view.sessionrename.SessionRenamePresentation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
public actual fun SessionRenameContent(
    viewModel: SessionRenameViewModel,
    onSubmitted: () -> Unit,
    presentation: SessionRenamePresentation,
    onFailure: (Throwable) -> Unit,
    onDismissRequest: () -> Unit,
    frame: @Composable (content: @Composable () -> Unit) -> Unit,
) {
    val draft by viewModel.draftName.collectAsState()
    val scope = rememberCoroutineScope()
    val currentOnSubmitted by rememberUpdatedState(onSubmitted)
    val reportFailure by rememberUpdatedState(onFailure)
    DisposableEffect(viewModel) { onDispose(viewModel::close) }
    frame {
        UiColumn {
            UiText("Rename session", UiTextRole.Title)
            key(viewModel) {
                val cursorState = remember { TextInputCursorState(draft) }
                var error by remember { mutableStateOf<String?>(null) }
                var submitting by remember { mutableStateOf(false) }
                val submit: () -> Unit = {
                    if (viewModel.isActive && !submitting && viewModel.draftName.value.isNotBlank()) {
                        submitting = true
                        error = null
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                viewModel.rename()
                                ensureActive()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Throwable) {
                                ensureActive()
                                if (viewModel.isActive) {
                                    val diagnostic = failure.settingsDiagnostic("Rename session")
                                    SessionRenameLogger.error(failure) { diagnostic }
                                    error = diagnostic
                                    reportFailure(failure)
                                }
                                return@launch
                            } finally {
                                submitting = false
                            }
                            if (viewModel.isActive) currentOnSubmitted()
                        }
                    }
                }
                UiEditor(
                    text = draft,
                    cursorOffset = cursorState.project(draft),
                    label = if (presentation == SessionRenamePresentation.Labeled) "Session name" else "",
                    autoFocus = true,
                    multiline = false,
                    maximumLines = 1,
                    readOnly = submitting,
                    isReadOnly = { submitting },
                    onChange = { text, offset ->
                        if (viewModel.isActive && !submitting) {
                            if (cursorState.observe(text, offset)) {
                                error = null
                                viewModel.updateDraftName(text)
                            }
                        }
                        null
                    },
                    onSubmit = { text, _ ->
                        if (viewModel.isActive && !submitting) {
                            if (viewModel.draftName.value != text) viewModel.updateDraftName(text)
                            submit()
                        }
                    },
                )
                error?.let { UiProse(it, UiTextRole.Error) }
                UiActions {
                    UiAction("Cancel", onClick = onDismissRequest, enabled = !submitting)
                    UiAction(if (submitting) "Saving…" else "Save", onClick = submit,
                        enabled = draft.isNotBlank() && !submitting, role = UiActionRole.Primary)
                }
            }
        }
    }
}

private val SessionRenameLogger = KotlinLogging.logger {}
