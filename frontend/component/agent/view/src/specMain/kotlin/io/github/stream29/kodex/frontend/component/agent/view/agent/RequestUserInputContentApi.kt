package io.github.stream29.kodex.frontend.component.agent.view.agent

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputDraftAnswer
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputState
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputViewModel
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion

public sealed interface UserInputFocusTarget {
    public data class Option(public val index: Int) : UserInputFocusTarget
    public data class FreeForm(public val index: Int) : UserInputFocusTarget
    public data object Submit : UserInputFocusTarget
}

/** Native/graphical primitives; controlled answer values never become a renderer-owned draft. */
public interface UserInputQuestionRenderer {
    @Composable public fun Header(text: String)
    @Composable public fun Option(
        label: String, description: String, selected: Boolean, enabled: Boolean,
        multiSelect: Boolean, first: Boolean, onClick: () -> Unit,
    )
    @Composable public fun FreeForm(
        text: String, enabled: Boolean, isSecret: Boolean,
        onChange: (String) -> Boolean, onSubmitted: () -> Unit,
    )
}

/** Renderer-only focus/scroll lifetime for one exact ask-user entry. */
public interface UserInputRenderScope {
    /** Request focus once for the current action; never replay it on a later draft update. */
    public fun requestFocus(target: UserInputFocusTarget)
    public fun question(index: Int, questionId: String): UserInputQuestionRenderer
    @Composable public fun Failure(message: String)
    @Composable public fun Submit(label: String, enabled: Boolean, onClick: () -> Unit)
}

public interface UserInputRenderer {
    @Composable public fun Frame(
        askId: AskId, askInstanceId: Long, questionCount: Int, initialFocus: UserInputFocusTarget?,
        currentEditableRevision: () -> Long?,
        content: @Composable (UserInputRenderScope) -> Unit,
    )
}

/** Borrows the Agent's child. Unmount cancels caller waits, never an accepted owner operation. */
@Composable
public expect fun RequestUserInputContent(
    viewModel: RequestUserInputViewModel, state: RequestUserInputState.Pending, renderer: UserInputRenderer,
)

/** Shared question branches; callbacks are already bound to the caller's exact ask/question. */
@Composable
public expect fun RequestUserInputQuestionContent(
    question: RequestUserInputQuestion, draft: RequestUserInputDraftAnswer?,
    renderer: UserInputQuestionRenderer, enabled: Boolean,
    onSelectOption: (String) -> Boolean, onSelectOther: () -> Boolean,
    onSelectSkip: () -> Boolean,
    onFreeFormChanged: (String) -> Boolean, onFreeFormSubmitted: () -> Unit,
)
