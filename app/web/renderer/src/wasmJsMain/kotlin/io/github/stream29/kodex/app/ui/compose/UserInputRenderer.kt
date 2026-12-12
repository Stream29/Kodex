package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.cli.agent.*

@Composable
internal fun rememberComposeUserInputRenderer(): UserInputRenderer = remember { ComposeUserInputRenderer() }

private class ComposeUserInputRenderer : UserInputRenderer {
    @Composable
    override fun Frame(
        askId: AskId, questionCount: Int, initialFocus: UserInputFocusTarget?,
        content: @Composable (UserInputRenderScope) -> Unit,
    ) {
        key(askId) {
            val freeForms = List(questionCount) { rememberUiEditorFocusHandle() }
            val focus = remember(questionCount) { ComposeUserInputFocus(freeForms, initialFocus) }
            val controls = remember(focus) { ComposeUserInputScope(focus) }
            Column(
                Modifier.fillMaxWidth().heightIn(max = 600.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { content(controls) }
            val pending = focus.pending
            if (pending != null) LaunchedEffect(focus, pending) {
                withFrameNanos { }
                if (focus.pending == pending) {
                    focus.pending = null
                    focus.tryFocus(pending)
                }
            }
        }
    }
}

@Stable
private class ComposeUserInputFocus(
    val freeForms: List<UiEditorFocusHandle>,
    initial: UserInputFocusTarget?,
) {
    val options = List(freeForms.size) { FocusRequester() }
    val submit = FocusRequester()
    var pending by mutableStateOf(initial)

    fun request(target: UserInputFocusTarget) {
        pending = if (tryFocus(target) || target is UserInputFocusTarget.Option) null else target
    }

    fun tryFocus(target: UserInputFocusTarget): Boolean = when (target) {
        is UserInputFocusTarget.Option -> options.getOrNull(target.index)?.tryRequest()
        is UserInputFocusTarget.FreeForm -> freeForms.getOrNull(target.index)?.requestFocus()
        UserInputFocusTarget.Submit -> submit.tryRequest()
    } == true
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
        multiSelect: Boolean, first: Boolean, onClick: () -> Unit,
    ) {
        UserInputChoiceRow(
            label, description, selected, enabled, onClick,
            modifier = if (first) Modifier.focusRequester(optionFocus) else Modifier,
            multiSelect = multiSelect,
        )
    }
    @Composable
    override fun FreeForm(
        text: String, enabled: Boolean, isSecret: Boolean, onChange: (String) -> Boolean, onSubmitted: () -> Unit,
    ) {
        val label = "Answer for $questionId"
        WithUiEditorFocus(freeFormFocus) {
            Box(Modifier.fillMaxWidth().height(56.dp)) {
                if (isSecret) {
                    val requester = remember { FocusRequester() }
                    val interactive = enabled && !isUiEditorObscured()
                    val admitted by rememberUpdatedState(interactive)
                    val edit by rememberUpdatedState(onChange)
                    val submit by rememberUpdatedState(onSubmitted)
                    BindUiEditorFocus { admitted && requester.tryRequest() }
                    OutlinedTextField(
                        value = text,
                        onValueChange = { if (admitted) edit(it) },
                        modifier = Modifier.fillMaxWidth().focusRequester(requester)
                            .semantics { contentDescription = label },
                        label = { Text(label) },
                        enabled = interactive,
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { if (admitted) submit() }),
                    )
                } else {
                    UiTextInput(text, { onChange(it) }, label = label, enabled = enabled, onSubmit = onSubmitted)
                }
            }
        }
    }
}

@Composable
internal fun UserInputChoiceRow(
    label: String, description: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit,
    modifier: Modifier = Modifier,
    multiSelect: Boolean,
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
