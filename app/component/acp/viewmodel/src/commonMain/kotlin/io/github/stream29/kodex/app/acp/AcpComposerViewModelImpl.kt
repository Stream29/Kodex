package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.acp.contract.AcpSubmitDisposition
import io.github.stream29.kodex.acp.contract.AcpSubmitReason
import io.github.stream29.kodex.acp.contract.AcpSubmitReceipt
import io.github.stream29.kodex.acp.contract.AcpSubmitStatus
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
    private val getReceipt: suspend (String) -> AcpSubmitReceipt?,
) : AcpViewModelOwner(parent), AcpComposerViewModel {
    private val model = MutableStateFlow(AcpComposerState())
    private val queue = MutableStateFlow<List<QueuedAcpPrompt>>(emptyList())
    private var online = false
    private var eligibleRunning = false
    private var unresolved: Attempt? = null
    private var restore: SavedDraft? = null
    override val state = model.asStateFlow()
    override val pendingInputs = queue.asStateFlow()

    fun updateSession(summary: AcpSessionSummary) {
        online = summary.online
        val running = summary.state as? AcpSessionStateValue.Running
        eligibleRunning = running != null && running.phase != AcpRunningPhase.Cancelling && summary.pendingAsk == null
        queue.value = summary.pendingInputs
        publish(model.value.copy(awaitingAnswer = summary.pendingAsk?.answer == null && summary.pendingAsk != null))
    }

    fun updateHandoff(receipt: AcpSubmitReceipt?) {
        val current = model.value
        val previous = current.handoff
        if (receipt?.commandId == previous?.commandId &&
            previous?.status in terminalHandoffStatuses && receipt?.status !in terminalHandoffStatuses
        ) return
        val saved = restore
        if (saved != null && receipt != null && saved.commandId == receipt.commandId && receipt.status in terminalHandoffStatuses) {
            restore = null
            if (receipt.status == AcpSubmitStatus.NotSent && saved.clearedAtRevision == current.revision) {
                publish(current.copy(
                    text = saved.draft.text, cursorOffset = saved.draft.cursorOffset, images = saved.draft.images,
                    revision = current.revision + 1, handoff = receipt,
                ))
                return
            }
        }
        publish(current.copy(handoff = receipt))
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
                "The receipt window has expired. Check history before sending again.",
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
                    lookupAfterUnconfirmed(attempt.commandId)
                } else {
                    fail(failure.message ?: "ACP request failed")
                    return@launch
                }
            }
            if (receipt == null) {
                fail("Admission is unconfirmed. Retrying this unchanged draft uses the same command ID.")
                return@launch
            }
            unresolved = null
            ensureActive()
            when (receipt.status) {
                AcpSubmitStatus.Rejected -> fail(receipt.reason.rejectionMessage())
                AcpSubmitStatus.NotSent -> {
                    fail(receipt.reason.rejectionMessage())
                    if (receipt.disposition == AcpSubmitDisposition.StopAndSubmit) updateHandoff(receipt)
                }
                else -> {
                    val current = model.value
                    val clear = current.revision == expectedRevision
                    val accepted = if (clear) current.copy(
                        text = "", cursorOffset = 0, images = emptyList(), revision = current.revision + 1,
                    ) else current
                    if (receipt.disposition == AcpSubmitDisposition.StopAndSubmit) {
                        if (clear && receipt.status in pendingHandoffStatuses) {
                            restore = SavedDraft(receipt.commandId, draft, accepted.revision)
                        }
                        publish(accepted.copy(submission = AcpComposerSubmission.Editing))
                        val observed = model.value.handoff
                        updateHandoff(if (observed?.commandId == receipt.commandId &&
                            observed.status in terminalHandoffStatuses) observed else receipt)
                    } else if (receipt.status == AcpSubmitStatus.DeliveryUnknown) {
                        publish(accepted.copy(submission = AcpComposerSubmission.Failed(
                            "Delivery is unknown. Check history before sending again.",
                        )))
                    } else publish(accepted.copy(submission = AcpComposerSubmission.Editing))
                }
            }
        }
    }

    private suspend fun lookupAfterUnconfirmed(commandId: String): AcpSubmitReceipt? {
        repeat(3) { index ->
            if (index != 0) delay(1_000L)
            var receipt: AcpSubmitReceipt? = null
            reportAcpFailure({}) {
                receipt = getReceipt(commandId)
                currentCoroutineContext().ensureActive()
            }
            if (receipt != null) return receipt
        }
        return null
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
        model.value = next.copy(submitStopsCurrentTurn = eligibleRunning && !next.handoffPending, canSubmit = online &&
            !next.handoffPending &&
            next.submission != AcpComposerSubmission.Submitting && (next.text.isNotBlank() || next.images.isNotEmpty()))
    }

    private data class Attempt(val commandId: String, val parts: List<AcpPromptPart>, val created: TimeSource.Monotonic.ValueTimeMark)
    private data class SavedDraft(val commandId: String, val draft: AcpComposerState, val clearedAtRevision: Long)
}

private val terminalHandoffStatuses = setOf(AcpSubmitStatus.Started, AcpSubmitStatus.NotSent, AcpSubmitStatus.DeliveryUnknown)
private val pendingHandoffStatuses = setOf(AcpSubmitStatus.WaitingOld, AcpSubmitStatus.Starting)

private fun AcpSubmitReason?.rejectionMessage(): String = when (this) {
    AcpSubmitReason.Conflict -> "A stop or replacement is already in progress. Your draft was kept."
    AcpSubmitReason.CommandIdReused -> "This command ID belongs to a different prompt. Your draft was kept."
    AcpSubmitReason.AskPending -> "A question needs attention before the replacement can be sent."
    AcpSubmitReason.ExplicitStop -> "The replacement was stopped before it was sent."
    AcpSubmitReason.Offline, AcpSubmitReason.Disconnected -> "The environment disconnected before the prompt was sent."
    AcpSubmitReason.Timeout -> "The prompt was not sent before the deadline."
    else -> "The prompt was not sent. Your draft was kept."
}
