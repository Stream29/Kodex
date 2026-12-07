package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpSubmitReceipt
import io.github.stream29.kodex.acp.contract.AcpSubmitStatus
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt
import kotlinx.coroutines.flow.StateFlow

public sealed interface AcpComposerSubmission {
    public data object Editing : AcpComposerSubmission
    public data object Submitting : AcpComposerSubmission
    public data class Failed(public val message: String) : AcpComposerSubmission
}

public data class AcpComposerState(
    public val text: String = "",
    public val images: List<AcpPromptPart.Image> = emptyList(),
    public val cursorOffset: Int = 0,
    public val revision: Long = 0,
    public val submission: AcpComposerSubmission = AcpComposerSubmission.Editing,
    public val awaitingAnswer: Boolean = false,
    public val canSubmit: Boolean = false,
    public val submitStopsCurrentTurn: Boolean = false,
    public val handoff: AcpSubmitReceipt? = null,
)

public val AcpComposerState.handoffPending: Boolean
    get() = handoff?.status == AcpSubmitStatus.WaitingOld || handoff?.status == AcpSubmitStatus.Starting

public val AcpComposerState.handoffNotice: String?
    get() = when (handoff?.status) {
        AcpSubmitStatus.WaitingOld -> "Stopping current turn…"
        AcpSubmitStatus.Starting -> "Starting next turn…"
        AcpSubmitStatus.Started -> "Next turn started."
        AcpSubmitStatus.NotSent -> "Replacement was not sent."
        AcpSubmitStatus.DeliveryUnknown -> "Replacement delivery is unknown. Check history before sending again."
        else -> null
    }

public interface AcpComposerViewModel {
    public val state: StateFlow<AcpComposerState>
    public val pendingInputs: StateFlow<List<QueuedAcpPrompt>>
    public fun update(text: String, cursorOffset: Int = text.length)
    public fun setImages(images: List<AcpPromptPart.Image>)
    public fun submit(expectedRevision: Long)
}
