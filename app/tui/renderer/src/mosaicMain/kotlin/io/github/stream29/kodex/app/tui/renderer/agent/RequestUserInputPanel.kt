package io.github.stream29.kodex.app.tui.renderer.agent

import io.github.stream29.kodex.frontend.component.agent.view.agent.RequestUserInputContent
import io.github.stream29.kodex.frontend.component.agent.view.agent.UserInputFocusTarget
import io.github.stream29.kodex.frontend.component.agent.view.agent.UserInputQuestionRenderer
import io.github.stream29.kodex.frontend.component.agent.view.agent.UserInputRenderScope
import io.github.stream29.kodex.frontend.component.agent.view.agent.UserInputRenderer
import io.github.stream29.kodex.frontend.component.agent.view.agent.label

import androidx.compose.runtime.*
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.focus.onFocusChanged
import io.github.stream29.kodex.cli.app.MosaicAskFocus
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.TextStyle
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputState
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputViewModel
import io.github.stream29.kodex.app.tui.components.*
import io.github.stream29.kodex.app.tui.renderer.components.*
import io.github.stream29.kodex.frontend.component.widgets.components.*

@Composable
internal fun RequestUserInputPanel(
    viewModel: RequestUserInputViewModel, state: RequestUserInputState.Pending, columns: Int, rows: Int,
    ownership: MosaicAskFocus? = null,
) {
    if (rows <= 0) return
    RequestUserInputContent(viewModel, state, remember(columns, rows, ownership) {
        MosaicUserInputRenderer(columns, rows, ownership)
    })
}

private class MosaicUserInputRenderer(
    private val columns: Int, private val rows: Int, private val ownership: MosaicAskFocus?,
) : UserInputRenderer {
    @Composable
    override fun Frame(
        askId: AskId, askInstanceId: Long, questionCount: Int, initialFocus: UserInputFocusTarget?,
        currentEditableRevision: () -> Long?,
        content: @Composable (UserInputRenderScope) -> Unit,
    ) {
        val host = currentTuiPopupHostInteractionState()
        val revision by rememberUpdatedState(currentEditableRevision)
        val scroll = remember(askId, askInstanceId) { ScrollState() }
        val focus = remember(askId, askInstanceId, questionCount, host) {
            MosaicUserInputFocus(questionCount, initialFocus, host) { revision() }
        }
        val controls = remember(askId, columns, focus, ownership) {
            MosaicUserInputScope(askId.toString(), columns, focus, ownership)
        }
        Column(Modifier.width(columns.coerceAtLeast(1)).height(rows).verticalScroll(scroll)
            .onFocusChanged { ownership?.focusChanged(it.hasFocus) }) { content(controls) }
        val pending = focus.pending
        if (pending != null) LaunchedEffect(focus, pending) {
            // The destination may attach or become enabled on the next layout (Other or Submit).
            for (frame in 1..3) {
                withFrameNanos { }
                if (!focus.retry(pending)) break
            }
            if (focus.pending === pending) focus.pending = null
        }
    }
}

internal class MosaicPendingFocus(val target: UserInputFocusTarget, val revision: Long, val generation: Long?)

internal class MosaicUserInputFocus(
    count: Int, initial: UserInputFocusTarget?, private val host: TuiPopupHostInteractionState?,
    private val revision: () -> Long?,
) {
    val options = List(count) { FocusRequester() }
    val freeForms = List(count) { FocusRequester() }
    val submit = FocusRequester()
    var pending by mutableStateOf(initial?.let(::capture))

    private fun capture(target: UserInputFocusTarget): MosaicPendingFocus? {
        val current = revision() ?: return null
        if (host != null && host.activeInteractiveOverlays > 0) return null
        return MosaicPendingFocus(target, current, host?.interactionGeneration)
    }

    fun retry(req: MosaicPendingFocus): Boolean = pending === req && revision() == req.revision &&
        host?.interactionGeneration == req.generation && (host == null || host.activeInteractiveOverlays == 0) &&
        !tryFocus(req.target)

    fun request(target: UserInputFocusTarget) {
        val req = capture(target)
        pending = req
        if (req != null && tryFocus(target) && pending === req) pending = null
    }

    fun tryFocus(target: UserInputFocusTarget): Boolean = try {
        requester(target)?.requestFocus() == true
    } catch (_: IllegalStateException) {
        false
    }

    private fun requester(target: UserInputFocusTarget): FocusRequester? = when (target) {
        is UserInputFocusTarget.Option -> options.getOrNull(target.index)
        is UserInputFocusTarget.FreeForm -> freeForms.getOrNull(target.index)
        UserInputFocusTarget.Submit -> submit
    }
}

private class MosaicUserInputScope(
    private val callId: String, private val columns: Int, private val focus: MosaicUserInputFocus,
    private val ownership: MosaicAskFocus?,
) : UserInputRenderScope {
    override fun requestFocus(target: UserInputFocusTarget) = focus.request(target)
    override fun question(index: Int, questionId: String): UserInputQuestionRenderer = MosaicUserInputQuestionRenderer(
        callId, questionId, columns, focus.options[index], focus.freeForms[index],
    )
    @Composable
    override fun Failure(message: String) {
        InteractionText(message, columns, textStyle = TuiTheme.typography.body, color = TuiTheme.colorScheme.error)
    }
    @Composable
    override fun Submit(label: String, enabled: Boolean, onClick: () -> Unit) {
        TuiButton(label, enabled = enabled, focusRequester = focus.submit, onClick = {
            ownership?.submit(onClick) ?: onClick()
        })
    }
}

internal class MosaicUserInputQuestionRenderer(
    private val callId: String,
    private val questionId: String,
    private val columns: Int,
    private val optionFocus: FocusRequester,
    private val freeFormFocus: FocusRequester,
) : UserInputQuestionRenderer {
    @Composable
    override fun Header(text: String) { InteractionText(text, columns, textStyle = TextStyle.Bold) }
    @Composable
    override fun Option(
        label: String, description: String, selected: Boolean, enabled: Boolean,
        multiSelect: Boolean, first: Boolean, onClick: () -> Unit,
    ) {
        InteractionOption(
            label, description, columns, selected = selected, enabled = enabled, multiSelect = multiSelect,
            focusRequester = optionFocus.takeIf { first }, onClick = onClick,
        )
    }
    @Composable
    override fun FreeForm(
        text: String, enabled: Boolean, isSecret: Boolean, onChange: (String) -> Boolean, onSubmitted: () -> Unit,
    ) {
        InteractionFreeForm(
            callId, questionId, text, columns, freeFormFocus, enabled = enabled, isSecret = isSecret,
            onValueChanged = { onChange(it) }, onSubmitted = onSubmitted,
        )
    }
}
