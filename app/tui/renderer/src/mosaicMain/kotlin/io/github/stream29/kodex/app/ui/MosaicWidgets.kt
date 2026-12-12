package io.github.stream29.kodex.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import com.jakewharton.mosaic.LocalTerminalState
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.focus.onFocusChanged
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.SubcomposeLayout
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.unit.constrainHeight
import com.jakewharton.mosaic.ui.unit.constrainWidth
import io.github.stream29.kodex.cli.components.ActionTextInput
import io.github.stream29.kodex.cli.components.EllipsizedText
import io.github.stream29.kodex.cli.components.LocalTextInputFocusRequester
import io.github.stream29.kodex.cli.components.TextInputLayout
import io.github.stream29.kodex.cli.components.TextInputState
import io.github.stream29.kodex.cli.components.TextInputValue
import io.github.stream29.kodex.cli.components.TuiButton
import io.github.stream29.kodex.cli.components.TuiDialogActionRow
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.wrapToTerminalWidth
import io.github.stream29.kodex.cli.settings.SubmitKey
import io.github.stream29.kodex.cli.history.WrappedHistoryText
import io.github.stream29.kodex.utils.terminaltext.takeFirstFittingTerminalWidth

internal object MosaicUiRenderer : UiRenderer {
    @Composable
    override fun UiProse(text: String, role: UiTextRole) {
        WrappedHistoryText(
            text,
            textStyle = when (role) {
                UiTextRole.Title -> TuiTheme.typography.title
                UiTextRole.Supporting -> TuiTheme.typography.supporting
                else -> TuiTheme.typography.body
            },
            color = if (role == UiTextRole.Error) TuiTheme.colorScheme.error else TuiTheme.colorScheme.onSurface,
        )
    }

    @Composable
    override fun UiTheme(content: @Composable () -> Unit): Unit = TuiTheme(content = content)

    @Composable
    override fun UiColumn(content: @Composable () -> Unit): Unit = Column { content() }

    @Composable
    override fun UiActions(content: @Composable () -> Unit): Unit =
        TuiDialogActionRow(modifier = Modifier.fillMaxWidth()) { content() }

    @Composable
    override fun UiText(text: String, role: UiTextRole, maximumLines: Int) {
        require(maximumLines > 0)
        val color = if (role == UiTextRole.Error) TuiTheme.colorScheme.error else TuiTheme.colorScheme.onSurface
        val style = when (role) {
            UiTextRole.Title -> TuiTheme.typography.title
            UiTextRole.Supporting -> TuiTheme.typography.supporting
            else -> TuiTheme.typography.body
        }
        if (maximumLines == 1) {
            EllipsizedText(text.lineSequence().first(), color = color, textStyle = style)
        } else {
            val cache = remember(text, maximumLines) { WrappedUiTextCache(text, maximumLines) }
            val terminalColumns = LocalTerminalState.current.size.columns.coerceAtLeast(1)
            SubcomposeLayout { constraints ->
                val width = if (constraints.hasBoundedWidth) {
                    constraints.maxWidth.coerceAtLeast(1)
                } else {
                    terminalColumns
                }
                val lines = cache.linesFor(width)
                val placeable = subcompose(WrappedUiTextSlot) {
                    Column {
                        lines.forEach { line -> Text(value = line, color = color, textStyle = style) }
                    }
                }.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
                layout(
                    width = constraints.constrainWidth(placeable.width),
                    height = constraints.constrainHeight(placeable.height),
                ) {
                    placeable.place(0, 0)
                }
            }
        }
    }

    @Composable
    override fun UiAction(
        label: String, onClick: () -> Unit, enabled: Boolean, autoFocus: Boolean, role: UiActionRole,
    ) {
        TuiButton(
            label, onClick = onClick, enabled = enabled, autoFocus = autoFocus,
            color = if (role == UiActionRole.Destructive) TuiTheme.colorScheme.error else TuiTheme.colorScheme.onSurface,
        )
    }

    @Composable
    override fun UiEditor(
        text: String,
        cursorOffset: Int,
        onChange: (String, Int) -> Long?,
        onSubmit: (text: String, cursorOffset: Int) -> Unit,
        label: String,
        enabled: Boolean,
        readOnly: Boolean,
        autoFocus: Boolean,
        multiline: Boolean,
        maximumLines: Int,
        submitKey: SubmitKey,
        revision: Long?,
    ) {
        require(maximumLines > 0)
        require(cursorOffset in 0..text.length)
        val input = remember { TextInputState(TextInputValue(text, cursorOffset)) }
        val sync = remember { UiEditorSyncState(text, cursorOffset, revision) }
        LaunchedEffect(text, cursorOffset, revision, enabled) {
            if (sync.shouldReset(input.value, text, cursorOffset, revision, enabled)) {
                input.reset(TextInputValue(text, cursorOffset))
            }
        }
        val terminalColumns = LocalTerminalState.current.size.columns.coerceAtLeast(1)
        val ownFocusRequester = remember { FocusRequester() }
        val focusRequester = LocalTextInputFocusRequester.current ?: ownFocusRequester
        val focusHistory = remember(focusRequester) { UiEditorFocusHistory() }
        val initialFocusRevision = remember(autoFocus, enabled, focusRequester) { focusHistory.lossRevision }
        val canFocus by rememberUpdatedState(enabled)
        BindUiEditorFocus {
            if (!canFocus) false else try { focusRequester.requestFocus() } catch (_: IllegalStateException) { false }
        }
        val contentCache = remember(
            input, label, multiline, maximumLines, enabled, readOnly, autoFocus,
            focusRequester, submitKey, onSubmit, onChange,
        ) {
            UiEditorContentCache { width, maximumHeight ->
                {
                    val full = TextInputLayout.create(
                        input.value,
                        width,
                        firstLinePrefix = if (label.isEmpty()) "> " else "",
                        continuationLinePrefix = if (label.isEmpty()) "  " else "",
                        softWrap = multiline,
                    )
                    ActionTextInput(
                        state = input,
                        layout = full.withViewportRows(minOf(
                            full.rowCount, if (multiline) maximumLines else 1, maximumHeight.coerceAtLeast(1),
                        )),
                        enabled = enabled,
                        readOnly = readOnly,
                        autoFocus = autoFocus,
                        focusRequester = focusRequester,
                        multiline = multiline,
                        submitKey = submitKey,
                        onSubmit = { onSubmit(input.value.text, input.value.cursorOffset) },
                        onValueChanged = { updated ->
                            val newRevision = onChange(updated.text, updated.cursorOffset)
                            sync.recordLocalEdit(updated, newRevision)
                        },
                    )
                    LaunchedEffect(autoFocus, enabled, focusRequester) {
                        if (autoFocus && enabled) {
                            // Let the departing tab release focus after this subcomposed editor attaches.
                            withFrameNanos { }
                            if (focusHistory.lossRevision == initialFocusRevision) focusRequester.requestFocus()
                        }
                    }
                }
            }
        }
        Column {
            if (label.isNotEmpty()) UiText(label, UiTextRole.Supporting)
            SubcomposeLayout(modifier = Modifier.fillMaxWidth().onFocusChanged { state ->
                if (focusHistory.hasFocus && !state.hasFocus) focusHistory.lossRevision++
                focusHistory.hasFocus = state.hasFocus
            }) { constraints ->
                val width = minOf(constraints.maxWidth, terminalColumns).coerceAtLeast(1)
                val nodes = subcompose(
                    Unit,
                    content = contentCache.contentFor(width, constraints.maxHeight),
                ).map { it.measure(constraints) }
                layout(nodes.maxOfOrNull { it.width } ?: 0, nodes.maxOfOrNull { it.height } ?: 0) {
                    nodes.forEach { it.place(0, 0) }
                }
            }
        }
    }
}

// Mount-time autofocus must not override a focus handoff which has already happened.
private class UiEditorFocusHistory {
    var hasFocus = false
    var lossRevision = 0L
}

private class UiEditorSyncState(
    initialText: String,
    initialCursor: Int,
    initialRevision: Long?,
) {
    private var externalText: String = initialText
    private var externalCursor: Int = initialCursor
    private var externalRevision: Long? = initialRevision
    private var acceptedRevision: Long? = initialRevision
    private val pendingLocalEchoes: ArrayDeque<TextInputValue> = ArrayDeque()

    fun recordLocalEdit(value: TextInputValue, newRevision: Long?) {
        if (newRevision != null) {
            acceptedRevision = newRevision
        } else {
            pendingLocalEchoes.addLast(value)
            if (pendingLocalEchoes.size > 64) pendingLocalEchoes.removeFirst()
        }
    }

    fun shouldReset(
        inputValue: TextInputValue,
        text: String,
        cursorOffset: Int,
        revision: Long?,
        enabled: Boolean,
    ): Boolean {
        val previousText = externalText
        val previousCursor = externalCursor
        val previousRevision = externalRevision
        externalText = text
        externalCursor = cursorOffset
        externalRevision = revision
        if (revision != null) {
            val accepted = acceptedRevision
            if (accepted != null && revision < accepted) return false
            acceptedRevision = revision
            pendingLocalEchoes.clear()
            return inputValue.text != text || inputValue.cursorOffset != cursorOffset
        }
        if (!enabled) {
            pendingLocalEchoes.clear()
            return inputValue.text != text || inputValue.cursorOffset != cursorOffset
        }
        val echoIndex = pendingLocalEchoes.indexOfFirst { it.text == text }
        if (echoIndex >= 0) {
            repeat(echoIndex + 1) { pendingLocalEchoes.removeFirst() }
            return false
        }
        if (text == previousText && pendingLocalEchoes.isNotEmpty()) {
            return false
        }
        if (text == previousText && cursorOffset == previousCursor && revision == previousRevision) {
            return false
        }
        pendingLocalEchoes.clear()
        return inputValue.text != text || inputValue.cursorOffset != cursorOffset
    }
}

// Keep one immutable constraint capture: a fresh measure-time lambda recomposes the input,
// replaces its measure policy and requests the next root layout while this one is running.
private class UiEditorContentCache(
    private val createContent: (Int, Int) -> (@Composable () -> Unit),
) {
    private var width = -1
    private var maximumHeight = -1
    private var content: (@Composable () -> Unit)? = null

    fun contentFor(width: Int, maximumHeight: Int): @Composable () -> Unit {
        val cached = content
        if (cached != null && this.width == width && this.maximumHeight == maximumHeight) return cached
        return createContent(width, maximumHeight).also {
            this.width = width
            this.maximumHeight = maximumHeight
            content = it
        }
    }
}

private class WrappedUiTextCache(
    private val text: String,
    private val maximumLines: Int,
) {
    private var cachedWidth: Int? = null
    private var cachedLines: List<String> = emptyList()

    fun linesFor(width: Int): List<String> {
        if (cachedWidth != width) {
            cachedWidth = width
            cachedLines = wrapUiTextLines(text, width, maximumLines)
        }
        return cachedLines
    }
}

private fun wrapUiTextLines(text: String, width: Int, maximumLines: Int): List<String> {
    val lines = text.wrapToTerminalWidth(width)
    if (lines.size <= maximumLines) return lines
    val visible = lines.take(maximumLines).toMutableList()
    val last = visible.last()
    visible[visible.lastIndex] = if (width <= 1) {
        last.takeFirstFittingTerminalWidth(width)
    } else {
        last.takeFirstFittingTerminalWidth(width - 1) + "…"
    }
    return visible
}

private data object WrappedUiTextSlot
