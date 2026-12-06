package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpAskUserQuestion
import kotlinx.coroutines.flow.StateFlow

public data class AcpAskUserDraftAnswer(
    public val selectedOptions: Set<String> = emptySet(),
    /** Null means Other is not selected. An empty string is an editable but invalid answer. */
    public val otherText: String? = null,
)

public sealed interface AcpAskUserSubmission {
    public data object Editing : AcpAskUserSubmission
    public data object Submitting : AcpAskUserSubmission
    public data class Failed(public val message: String) : AcpAskUserSubmission
}

public sealed interface AcpAskUserState {
    public data object Idle : AcpAskUserState
    public data class Pending(
        public val askId: Int,
        public val questions: List<AcpAskUserQuestion>,
        public val answers: Map<String, AcpAskUserDraftAnswer>,
        public val revision: Long,
        public val submission: AcpAskUserSubmission,
        public val canSubmit: Boolean,
    ) : AcpAskUserState
}

public interface AcpAskUserViewModel {
    public val state: StateFlow<AcpAskUserState>
    /** Single choice replaces an answer; multi choice toggles the supplied option. */
    public fun selectOption(askId: Int, questionId: String, label: String)
    public fun selectOther(askId: Int, questionId: String)
    public fun setOtherText(askId: Int, questionId: String, text: String)
    public fun submit(askId: Int, expectedRevision: Long)
}
