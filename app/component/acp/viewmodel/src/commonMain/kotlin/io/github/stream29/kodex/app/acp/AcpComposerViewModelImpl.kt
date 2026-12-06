package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class AcpComposerViewModelImpl(
    parent: CoroutineScope,
    private val submitPrompt: suspend (List<AcpPromptPart>) -> Unit,
) : AcpViewModelOwner(parent), AcpComposerViewModel {
    private val model = MutableStateFlow(AcpComposerState())
    private val queue = MutableStateFlow<List<QueuedAcpPrompt>>(emptyList())
    private var online = false
    override val state = model.asStateFlow()
    override val pendingInputs = queue.asStateFlow()

    fun updateSession(summary: AcpSessionSummary) {
        online = summary.online
        queue.value = summary.pendingInputs
        publish(model.value.copy(awaitingAnswer = summary.pendingAsk?.answer == null && summary.pendingAsk != null))
    }

    override fun update(text: String, cursorOffset: Int) = edit {
        it.copy(text = text, cursorOffset = cursorOffset.coerceIn(0, text.length))
    }

    override fun setImages(images: List<AcpPromptPart.Image>) = edit { it.copy(images = images.toList()) }

    override fun submit(expectedRevision: Long) {
        val draft = model.value
        if (!active || !draft.canSubmit || draft.revision != expectedRevision) return
        val parts = buildList {
            if (draft.text.isNotBlank()) add(AcpPromptPart.Text(draft.text))
            addAll(draft.images)
        }
        publish(draft.copy(submission = AcpComposerSubmission.Submitting))
        scope.launch {
            reportAcpFailure({ message ->
                publish(model.value.copy(submission = AcpComposerSubmission.Failed(message)))
            }) {
                submitPrompt(parts)
                ensureActive()
                val current = model.value
                publish(if (current.revision != expectedRevision) current.copy(submission = AcpComposerSubmission.Editing)
                else current.copy(
                    text = "", cursorOffset = 0, images = emptyList(), revision = current.revision + 1,
                    submission = AcpComposerSubmission.Editing,
                ))
            }
        }
    }

    private inline fun edit(change: (AcpComposerState) -> AcpComposerState) {
        if (!active) return
        val current = model.value
        val next = change(current)
        if (next == current) return
        publish(next.copy(
            revision = current.revision + 1,
            submission = if (current.submission == AcpComposerSubmission.Submitting) current.submission
            else AcpComposerSubmission.Editing,
        ))
    }

    private fun publish(next: AcpComposerState) {
        model.value = next.copy(canSubmit = online &&
            next.submission != AcpComposerSubmission.Submitting && (next.text.isNotBlank() || next.images.isNotEmpty()))
    }
}
