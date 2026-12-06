package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpPromptPart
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
)

public interface AcpComposerViewModel {
    public val state: StateFlow<AcpComposerState>
    public val pendingInputs: StateFlow<List<QueuedAcpPrompt>>
    public fun update(text: String, cursorOffset: Int = text.length)
    public fun setImages(images: List<AcpPromptPart.Image>)
    public fun submit(expectedRevision: Long)
}
