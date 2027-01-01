package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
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
import kotlin.math.roundToInt
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.app.web.renderer.ui.*
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.frontend.component.agent.view.agent.*
import io.github.stream29.kodex.frontend.component.composer.view.agent.*
import io.github.stream29.kodex.frontend.component.composer.viewmodel.agent.*
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.agent.*
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.agent.*

@Composable
internal fun rememberComposeUserInputRenderer(
    ownership: WebAskFocus? = null,
): UserInputRenderer = remember(ownership) { ComposeUserInputRenderer(ownership) }

private class ComposeUserInputRenderer(private val ownership: WebAskFocus?) : UserInputRenderer {
    @Composable
    override fun Frame(
        askId: AskId, askInstanceId: Long, questionCount: Int, initialFocus: UserInputFocusTarget?,
        currentEditableRevision: () -> Long?,
        content: @Composable (UserInputRenderScope) -> Unit,
    ) {
        key(askId, askInstanceId) {
            val scene = LocalSceneFocusScope.current
            val obscured by rememberUpdatedState(isUiEditorObscured())
            val revision by rememberUpdatedState(currentEditableRevision)
            val freeForms = List(questionCount) { rememberUiEditorFocusHandle() }
            val focus = remember(questionCount, scene) {
                ComposeUserInputFocus(freeForms, initialFocus, scene, { revision() }, { obscured })
            }
            val controls = remember(focus, ownership) { ComposeUserInputScope(focus, ownership) }
            Column(
                Modifier.fillMaxWidth().heightIn(max = 600.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { content(controls) }
            if (obscured) SideEffect { focus.pending = null }
            val req = focus.pending
            if (req != null) LaunchedEffect(focus, req) {
                for (frame in 1..3) {
                    withFrameNanos { }
                    if (!focus.retry(req)) break
                }
                if (focus.pending === req) focus.pending = null
            }
        }
    }
}

internal class PendingFocusRequest(
    val target: UserInputFocusTarget, val revision: Long, val generation: Long?, val revocation: Long?,
)

internal class ComposeUserInputFocus(
    val freeForms: List<UiEditorFocusHandle>,
    initial: UserInputFocusTarget?,
    private val scene: SceneFocusScope?,
    private val revision: () -> Long?,
    private val obscured: () -> Boolean,
) {
    val options = List(freeForms.size) { FocusRequester() }
    val submit = FocusRequester()
    var pending by mutableStateOf(initial?.let(::capture))

    private fun capture(target: UserInputFocusTarget): PendingFocusRequest? {
        val current = revision() ?: return null
        if (obscured()) return null
        // The root's Attach effect may commit just after this initial composition.
        val enteringRoot = scene?.root == true && scene.host.top == null
        val offset = if (enteringRoot) 1L else 0L
        return PendingFocusRequest(target, current, scene?.let { it.generation + offset },
            scene?.let { it.host.revocationGeneration + offset })
    }

    private fun active(req: PendingFocusRequest): Boolean =
        !obscured() && (scene == null || scene.isTop && scene.enabled &&
            scene.host.browser?.hostAllowsProjection != false &&
            scene.generation == req.generation && scene.host.revocationGeneration == req.revocation)

    fun retry(req: PendingFocusRequest): Boolean =
        pending === req && revision() == req.revision && active(req) && !tryFocus(req.target)

    fun request(target: UserInputFocusTarget) {
        val req = capture(target)
        pending = req
        if (req != null && active(req) && tryFocus(target) && pending === req) pending = null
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

private class ComposeUserInputScope(
    private val focus: ComposeUserInputFocus, private val ownership: WebAskFocus?,
) : UserInputRenderScope {
    override fun requestFocus(target: UserInputFocusTarget) = focus.request(target)
    override fun question(index: Int, questionId: String): UserInputQuestionRenderer =
        ComposeUserInputQuestion(questionId, focus.options[index], focus.freeForms[index])
    @Composable
    override fun Failure(message: String) { UiText(message, UiTextRole.Error) }
    @Composable
    override fun Submit(label: String, enabled: Boolean, onClick: () -> Unit) {
        CompactSubmitAction(label, enabled, Modifier.focusRequester(focus.submit).revealWhenFocused()) {
            ownership?.submit(onClick) ?: onClick()
        }
    }
}

@Composable
internal fun CompactSubmitAction(label: String, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val admitted by rememberUpdatedState(enabled)
    val invoke by rememberUpdatedState(onClick)
    val shape = RoundedCornerShape(4.dp)
    val (focus, border) = kodexFocusBorder(enabled, FocusRingTone.OnPrimary, primaryShape = shape)
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 32.dp) {
        Button(
            onClick = { if (admitted) invoke() },
            modifier = modifier.then(focus).defaultMinSize(minWidth = 32.dp, minHeight = 32.dp),
            enabled = enabled,
            shape = shape,
            border = border,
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
            Box(Modifier.fillMaxWidth().height(56.dp).revealWhenFocused(group = true).focusGroup()) {
                if (isSecret) {
                    val requester = remember { FocusRequester() }
                    val interactive = enabled && !isUiEditorObscured()
                    val admitted by rememberUpdatedState(interactive)
                    val edit by rememberUpdatedState(onChange)
                    val submit by rememberUpdatedState(onSubmitted)
                    BindUiEditorFocus { admitted && requester.tryRequest() }
                    UserInputPasswordField(
                        value = text,
                        onValueChange = { if (admitted) edit(it) },
                        modifier = Modifier.fillMaxWidth().focusRequester(requester),
                        label = label,
                        enabled = interactive,
                        onDone = { if (admitted) submit() },
                    )
                } else {
                    UiTextInput(text, { onChange(it) }, label = label, enabled = enabled, onSubmit = onSubmitted)
                }
            }
        }
    }
}

@Composable
private fun UserInputPasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier,
    label: String,
    enabled: Boolean,
    onDone: () -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    val masking = remember { PasswordVisualTransformation() }
    val colors = MaterialTheme.colorScheme
    val (focus, border) = kodexFocusBorder(
        enabled,
        idleBorder = BorderStroke(1.dp, if (enabled) colors.outline else colors.onSurface.copy(alpha = 0.12f)),
    )
    CompositionLocalProvider(LocalTextSelectionColors provides OutlinedTextFieldDefaults.colors().textSelectionColors) {
        BasicTextField(
            value = value,
            onValueChange = { next ->
                BrowserWorkspaceInteractionTracker.markEditActivity()
                onValueChange(next)
            },
            modifier = modifier.then(focus)
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown) {
                        BrowserWorkspaceInteractionTracker.markEditActivity()
                    }
                    false
                }
                .semantics(mergeDescendants = true) { contentDescription = label }
                .padding(top = 8.dp)
                .defaultMinSize(minHeight = OutlinedTextFieldDefaults.MinHeight),
            enabled = enabled,
            singleLine = true,
            visualTransformation = masking,
            textStyle = LocalTextStyle.current.copy(
                color = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.38f),
            ),
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = {
                BrowserWorkspaceInteractionTracker.markEditActivity()
                onDone()
            }),
            interactionSource = interactions,
            decorationBox = { field ->
                OutlinedTextFieldDefaults.DecorationBox(
                    value = value, innerTextField = field, enabled = enabled, singleLine = true,
                    visualTransformation = masking, interactionSource = interactions, label = { Text(label) },
                    // Keep Material's label cutout and replace only the visible outline.
                    container = {
                        Box(Modifier.fillMaxSize().border(checkNotNull(border), OutlinedTextFieldDefaults.shape))
                    },
                )
            },
        )
    }
}

@Composable
private fun Modifier.revealWhenFocused(group: Boolean = false, topHeight: Float? = null): Modifier {
    val requester = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf(false) }
    var bounds by remember { mutableStateOf(IntSize.Zero) }
    if (focused) LaunchedEffect(requester, topHeight, bounds) {
        withFrameNanos { }
        if (focused) requester.bringIntoView(topHeight?.let {
            Rect(0f, 0f, bounds.width.toFloat(), minOf(it, bounds.height.toFloat()))
        })
    }
    return bringIntoViewRequester(requester).onSizeChanged { bounds = it }
        .onFocusChanged { focused = if (group) it.hasFocus else it.isFocused }
}

@Composable
internal fun UserInputChoiceRow(
    label: String, description: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit,
    modifier: Modifier = Modifier,
    multiSelect: Boolean,
) {
    val admitted by rememberUpdatedState(enabled)
    val invoke by rememberUpdatedState(onClick)
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(4.dp)
    Surface(
        color = if (selected) colors.secondaryContainer else colors.surfaceContainerLow,
        contentColor = when {
            !enabled -> colors.onSurface.copy(alpha = .38f)
            selected -> colors.onSecondaryContainer
            else -> colors.onSurface
        },
        shape = shape,
    ) {
        val selection = if (multiSelect) {
            Modifier.toggleable(selected, enabled = enabled, role = Role.Checkbox, onValueChange = { if (admitted) invoke() })
        } else {
            Modifier.selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = { if (admitted) invoke() })
        }
        val density = LocalDensity.current
        val fallbackFirstLinePx = with(density) { MaterialTheme.typography.bodyMedium.lineHeight.toPx() }.roundToInt().coerceAtLeast(0)
        var measuredFirstLinePx by remember(label) { mutableIntStateOf(0) }
        var measuredIndicatorPx by remember(multiSelect) { mutableIntStateOf(0) }
        val effectiveFirstLinePx = if (measuredFirstLinePx > 0) measuredFirstLinePx else fallbackFirstLinePx
        val topHeight = with(density) {
            (maxOf(effectiveFirstLinePx, measuredIndicatorPx).toFloat() + 8.dp.toPx()).coerceAtMost(280.dp.toPx())
        }
        val gapPx = with(density) { 8.dp.roundToPx() }
        Layout(
            modifier = modifier.fillMaxWidth().heightIn(min = 32.dp).revealWhenFocused(topHeight = topHeight)
                .kodexFocusRing(shape, enabled).then(selection)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            content = {
                Box(Modifier.onSizeChanged { if (it.height != measuredIndicatorPx) measuredIndicatorPx = it.height }) {
                    if (multiSelect) {
                        Checkbox(checked = selected, onCheckedChange = null, enabled = enabled)
                    } else {
                        RadioButton(selected = selected, onClick = null, enabled = enabled)
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        label,
                        style = MaterialTheme.typography.bodyMedium,
                        onTextLayout = { result ->
                            if (result.lineCount > 0) {
                                val firstLine = (result.getLineBottom(0) - result.getLineTop(0)).roundToInt().coerceAtLeast(0)
                                if (firstLine != measuredFirstLinePx) measuredFirstLinePx = firstLine
                            }
                        },
                    )
                    if (description.isNotEmpty()) Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
        ) { measurables, constraints ->
            val indicator = measurables[0].measure(constraints.copy(minWidth = 0, minHeight = 0))
            val textMaxWidth = if (constraints.hasBoundedWidth) {
                (constraints.maxWidth - indicator.width - gapPx).coerceAtLeast(0)
            } else {
                Constraints.Infinity
            }
            val text = measurables[1].measure(constraints.copy(minWidth = 0, maxWidth = textMaxWidth, minHeight = 0))
            val anchorLine = if (measuredFirstLinePx > 0) measuredFirstLinePx else fallbackFirstLinePx
            val indicatorTop = ((anchorLine - indicator.height) / 2).coerceAtLeast(0)
            val textTop = ((indicator.height - anchorLine) / 2).coerceAtLeast(0)
            val width = if (constraints.hasFixedWidth) {
                constraints.maxWidth
            } else {
                (indicator.width + gapPx + text.width).coerceIn(constraints.minWidth, constraints.maxWidth)
            }
            val height = maxOf(indicator.height + indicatorTop, text.height + textTop)
                .coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(width, height) {
                indicator.placeRelative(0, indicatorTop)
                text.placeRelative(indicator.width + gapPx, textTop)
            }
        }
    }
}
