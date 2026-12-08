package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.acp.contract.AcpSubmitReceipt
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.hours
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

internal class AcpComposerViewModelImpl(
    parent: CoroutineScope,
    private val submitPrompt: suspend (List<AcpPromptPart>, String) -> AcpSubmitReceipt,
) : AcpViewModelOwner(parent), AcpComposerViewModel {
    private val model = MutableStateFlow(AcpComposerState())
    private val queue = MutableStateFlow<List<QueuedAcpPrompt>>(emptyList())
    private var hasSession = false
    private var unresolved: Attempt? = null
    override val state = model.asStateFlow()
    override val pendingInputs = queue.asStateFlow()

    fun updateSession(summary: AcpSessionSummary) {
        hasSession = true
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
        val previousAttempt = unresolved?.takeIf { it.parts == parts }
        if (previousAttempt != null && previousAttempt.created.elapsedNow() >= 24.hours) {
            publish(draft.copy(submission = AcpComposerSubmission.Failed(
                "The command ID's retry window has expired. Check queue and history before sending again.",
            )))
            return
        }
        val attempt = previousAttempt ?: Attempt(Uuid.random().toString(), parts, TimeSource.Monotonic.markNow())
        publish(draft.copy(submission = AcpComposerSubmission.Submitting))
        scope.launch {
            val receipt = try {
                submitPrompt(parts, attempt.commandId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val mayHaveArrived = when (val problem = (failure as? BusinessCallException)?.failure) {
                    BusinessCallFailure.Unconfirmed -> true
                    is BusinessCallFailure.Reported -> problem.error.code in
                        setOf(BusinessErrorCode.DEADLINE_EXCEEDED, BusinessErrorCode.UNAVAILABLE)
                    else -> false
                }
                if (mayHaveArrived) {
                    unresolved = attempt
                    fail("Queue admission is unconfirmed. Retrying this unchanged prompt uses the same command ID.")
                } else {
                    fail(failure.message ?: "ACP request failed")
                }
                return@launch
            }
            ensureActive()
            if (previousAttempt != null) unresolved = null
            if (!receipt.accepted) {
                fail("The prompt was not accepted. Your draft was kept.")
                return@launch
            }
            val current = model.value
            val accepted = if (current.revision == expectedRevision) current.copy(
                text = "", cursorOffset = 0, images = emptyList(), revision = current.revision + 1,
            ) else current
            publish(accepted.copy(submission = AcpComposerSubmission.Editing))
        }
    }

    private fun fail(message: String) {
        publish(model.value.copy(submission = AcpComposerSubmission.Failed(message)))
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
        model.value = next.copy(canSubmit = hasSession && next.submission != AcpComposerSubmission.Submitting &&
            (next.text.isNotBlank() || next.images.isNotEmpty()))
    }

    private data class Attempt(val commandId: String, val parts: List<AcpPromptPart>, val created: TimeSource.Monotonic.ValueTimeMark)
}
