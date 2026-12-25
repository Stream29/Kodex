package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModel
import io.github.stream29.kodex.cli.settings.NewLineKey

/**
 * Borrows the singleton draft; unmount retains its cursor and accepted owner work.
 * Submit confirms the current widget buffer synchronously, then passes its exact revision
 * to the New Session owner, including blank/raw text. It never calls persisted-Agent submit.
 * Locks the mounted editor while [viewModel]'s application-owned submission is pending.
 * [frame] mounts the editor once and owns only renderer geometry.
 */
@Composable
public expect fun NewSessionDraft(
    viewModel: NewSessionViewModel,
    newLineKey: NewLineKey,
    onSubmit: (expectedRevision: Long) -> Unit,
    maximumEditorLines: Int = 6,
    frame: @Composable (content: @Composable () -> Unit) -> Unit = { it() },
): Unit

/**
 * Each call reads the draft, then checks in order that submission is idle, no block exists,
 * the draft matches [expectedRevision], and its text is not blank. Only then does it call
 * [onSubmit] synchronously once with [expectedRevision]; otherwise it does nothing.
 * Reads across flows are not atomic. This neither deduplicates events nor clears the draft.
 *
 * @throws Throwable Any exception from [onSubmit] propagates unchanged.
 */
public inline fun NewSessionViewModel.forwardDraftSubmitIfEligible(
    expectedRevision: Long,
    onSubmit: (Long) -> Unit,
) {
    val current = composer.state.value
    if (!submitting.value && submissionBlock.value == null &&
        current.revision == expectedRevision && current.text.isNotBlank()
    ) onSubmit(expectedRevision)
}
