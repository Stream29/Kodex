package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.cli.agent.*

@Composable
internal fun rememberComposeUserInputRenderer(): UserInputRenderer = remember { ComposeUserInputRenderer() }

private class ComposeUserInputRenderer : UserInputRenderer {
    @Composable
    override fun Frame(
        askId: AskId, revision: Long, questionCount: Int, content: @Composable (UserInputRenderScope) -> Unit,
    ) {
        key(askId) {
            val freeForms = List(questionCount) { rememberUiEditorFocusHandle() }
            val focus = remember(questionCount) { ComposeUserInputFocus(questionCount, freeForms) }
            val controls = remember(focus) { ComposeUserInputScope(focus) }
            Column(
                Modifier.fillMaxWidth().heightIn(max = 600.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { content(controls) }
            SideEffect { focus.applyPending() }
            LaunchedEffect(focus.pending, revision) {
                if (focus.applyPending()) return@LaunchedEffect
                repeat(3) { withFrameNanos { }; if (focus.applyPending()) return@LaunchedEffect }
            }
        }
    }
}

@Stable
private class ComposeUserInputFocus(count: Int, val freeForms: List<UiEditorFocusHandle>) {
    val options = List(count) { FocusRequester() }
    val submit = FocusRequester()
    var pending by mutableStateOf<UserInputFocusTarget?>(null)
    fun request(target: UserInputFocusTarget) { pending = target; applyPending() }
    fun applyPending(): Boolean {
        val target = pending ?: return true
        val focused = when (target) {
            is UserInputFocusTarget.Option -> options.getOrNull(target.index)?.tryRequest()
            is UserInputFocusTarget.FreeForm -> freeForms.getOrNull(target.index)?.requestFocus()
            UserInputFocusTarget.Submit -> submit.tryRequest()
        } == true
        if (focused) { pending = null; return true }
        return false
    }
}

private fun FocusRequester.tryRequest(): Boolean = try {
    requestFocus(FocusDirection.Enter)
} catch (_: IllegalStateException) {
    false
}

private class ComposeUserInputScope(private val focus: ComposeUserInputFocus) : UserInputRenderScope {
    override fun requestFocus(target: UserInputFocusTarget) = focus.request(target)
    override fun question(index: Int, questionId: String): UserInputQuestionRenderer =
        ComposeUserInputQuestion(questionId, focus.options[index], focus.freeForms[index])
    @Composable
    override fun Failure(message: String) { UiText(message, UiTextRole.Error) }
    @Composable
    override fun Submit(label: String, enabled: Boolean, onClick: () -> Unit) {
        CompactSubmitAction(label, enabled, Modifier.focusRequester(focus.submit), onClick)
    }
}

@Composable
internal fun CompactSubmitAction(label: String, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val admitted by rememberUpdatedState(enabled)
    val invoke by rememberUpdatedState(onClick)
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 32.dp) {
        Button(
            onClick = { if (admitted) invoke() },
            modifier = modifier.defaultMinSize(minWidth = 32.dp, minHeight = 32.dp),
            enabled = enabled,
            shape = RoundedCornerShape(4.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        ) { Text(label) }
    }
}

private class ComposeUserInputQuestion(
    private val questionId: String, private val optionFocus: FocusRequester, private val freeFormFocus: UiEditorFocusHandle,
) : UserInputQuestionRenderer {
    @Composable
    override fun Header(text: String) { UiText(text, UiTextRole.Title) }
    @Composable
    override fun Option(
        label: String, description: String, selected: Boolean, enabled: Boolean,
        autoFocus: Boolean, first: Boolean, onClick: () -> Unit,
    ) {
        UserInputChoiceRow(label, description, selected, enabled, onClick,
            if (first) Modifier.focusRequester(optionFocus) else Modifier)
        LaunchedEffect(autoFocus, enabled) {
            if (autoFocus && enabled) { withFrameNanos { }; optionFocus.tryRequest() }
        }
    }
    @Composable
    override fun Other(selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
        UserInputChoiceRow("Other", "", selected, enabled, onClick)
    }
    @Composable
    override fun FreeForm(
        text: String, enabled: Boolean, autoFocus: Boolean, onChange: (String) -> Boolean, onSubmitted: () -> Unit,
    ) {
        WithUiEditorFocus(freeFormFocus) {
            UiTextInput(text, { onChange(it) }, label = "Answer for $questionId", enabled = enabled,
                autoFocus = autoFocus, onSubmit = onSubmitted)
        }
    }
}

@Composable
internal fun UserInputChoiceRow(
    label: String, description: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit,
    modifier: Modifier = Modifier,
    multiSelect: Boolean = false,
) {
    val admitted by rememberUpdatedState(enabled)
    val invoke by rememberUpdatedState(onClick)
    Surface(
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f),
        shape = RoundedCornerShape(4.dp),
    ) {
        val selection = if (multiSelect) {
            Modifier.toggleable(selected, enabled = enabled, role = Role.Checkbox, onValueChange = { if (admitted) invoke() })
        } else {
            Modifier.selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = { if (admitted) invoke() })
        }
        Row(
            modifier.fillMaxWidth().heightIn(min = 32.dp).then(selection)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val indicator = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)
            Canvas(Modifier.size(16.dp)) {
                val margin = 1.dp.toPx()
                if (multiSelect) {
                    drawRect(indicator, Offset(margin, margin), Size(size.width - 2 * margin, size.height - 2 * margin),
                        style = Stroke(2 * margin))
                    if (selected) {
                        val a = Offset(size.width * .24f, size.height * .51f)
                        val b = Offset(size.width * .43f, size.height * .70f)
                        val c = Offset(size.width * .77f, size.height * .31f)
                        drawLine(indicator, a, b, 2 * margin)
                        drawLine(indicator, b, c, 2 * margin)
                    }
                } else {
                    drawCircle(indicator, radius = (size.minDimension - 2 * margin) / 2, style = Stroke(2 * margin))
                    if (selected) drawCircle(indicator, radius = size.minDimension / 4)
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(label, style = MaterialTheme.typography.bodyMedium)
                if (description.isNotEmpty()) Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
