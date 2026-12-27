package io.github.stream29.kodex.app.tui.renderer.ui

import io.github.stream29.kodex.frontend.component.widgets.ui.BindUiEditorFocus
import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiBadgeTone
import io.github.stream29.kodex.frontend.component.widgets.ui.UiCodeBlock
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn
import io.github.stream29.kodex.frontend.component.widgets.ui.UiEditor
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProgressBar
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiRenderer
import io.github.stream29.kodex.frontend.component.widgets.ui.UiSplitActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTheme
import io.github.stream29.kodex.frontend.component.widgets.ui.collapseSingleLineBreaks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import com.jakewharton.mosaic.LocalTerminalState
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.focus.onFocusChanged
import com.jakewharton.mosaic.layout.Placeable
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.clipToBounds
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Layout
import com.jakewharton.mosaic.ui.SubcomposeLayout
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.unit.Constraints
import com.jakewharton.mosaic.ui.unit.constrainHeight
import com.jakewharton.mosaic.ui.unit.constrainWidth
import io.github.stream29.kodex.app.tui.components.ActionTextInput
import io.github.stream29.kodex.app.tui.components.EllipsizedText
import io.github.stream29.kodex.app.tui.components.EllipsizedTextWithTrailingContent
import io.github.stream29.kodex.app.tui.components.LocalTextInputFocusRequester
import io.github.stream29.kodex.app.tui.components.TextInputLayout
import io.github.stream29.kodex.app.tui.components.TextInputState
import io.github.stream29.kodex.app.tui.components.TextInputValue
import io.github.stream29.kodex.app.tui.components.TuiDialogActionRow
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.wrapToTerminalWidth
import io.github.stream29.kodex.cli.settings.SettingsRoleActionButton
import io.github.stream29.kodex.cli.settings.SubmitKey
import io.github.stream29.kodex.app.tui.components.history.WrappedHistoryText
import io.github.stream29.kodex.utils.terminaltext.takeFirstFittingTerminalWidth
import kotlin.math.roundToInt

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
    override fun UiCodeBlock(text: String, role: UiTextRole) {
        val color = if (role == UiTextRole.Error) TuiTheme.colorScheme.error else TuiTheme.colorScheme.onSurface
        Column(Modifier.fillMaxWidth().background(TuiTheme.colorScheme.surfaceContainerHigh)) {
            WrappedHistoryText(
                value = text,
                textStyle = TuiTheme.typography.body,
                color = color,
            )
        }
    }

    @Composable
    override fun UiProgressBar(
        label: String,
        valueText: String,
        fraction: Float,
        tone: UiBadgeTone,
    ) {
        val clamped = fraction.coerceIn(0f, 1f)
        val barColor = when (tone) {
            UiBadgeTone.Error -> TuiTheme.colorScheme.error
            UiBadgeTone.Warning -> TuiTheme.colorScheme.warning
            UiBadgeTone.Positive -> TuiTheme.colorScheme.success
            UiBadgeTone.Neutral -> TuiTheme.colorScheme.primary
        }
        val status = when (tone) {
            UiBadgeTone.Warning -> "Warning "
            UiBadgeTone.Error -> "Error "
            else -> ""
        }
        val terminalColumns = LocalTerminalState.current.size.columns.coerceAtLeast(1)
        Column(Modifier.fillMaxWidth()) {
            EllipsizedTextWithTrailingContent(
                value = label,
                modifier = Modifier.fillMaxWidth(),
                color = TuiTheme.colorScheme.onSurface,
                textStyle = TuiTheme.typography.body,
            ) {
                Text(
                    value = " $valueText",
                    color = barColor,
                    textStyle = if (status.isEmpty()) TuiTheme.typography.supporting else TuiTheme.typography.label,
                )
            }
            SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
                val availableWidth = if (constraints.hasBoundedWidth) {
                    constraints.maxWidth.coerceAtLeast(1)
                } else {
                    terminalColumns
                }
                val prefix = if (availableWidth >= 12) status else status.take(1)
                val barWidth = availableWidth - prefix.length
                val innerWidth = if (barWidth >= 4) (barWidth - 2).coerceAtMost(24) else barWidth
                val filled = (clamped * innerWidth).roundToInt().coerceIn(0, innerWidth)
                val cells = "█".repeat(filled).padEnd(innerWidth, '░')
                val barText = if (barWidth >= 4) "$prefix[$cells]" else "$prefix$cells"
                val placeable = subcompose(ProgressBarSlot) {
                    Text(
                        value = barText,
                        color = barColor,
                        textStyle = TextStyle.Unspecified,
                    )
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
    override fun UiTheme(content: @Composable () -> Unit): Unit = TuiTheme(content = content)

    @Composable
    override fun UiColumn(content: @Composable () -> Unit): Unit = Column { content() }

    @Composable
    override fun UiActions(content: @Composable () -> Unit): Unit =
        TuiDialogActionRow(modifier = Modifier.fillMaxWidth()) { content() }

    @Composable
    override fun UiSplitActions(
        leading: @Composable () -> Unit,
        trailing: @Composable () -> Unit,
    ) {
        SplitActionRow(leading = leading, trailing = trailing)
    }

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
        SettingsRoleActionButton(
            label = label,
            role = role,
            enabled = enabled,
            autoFocus = autoFocus,
            onClick = onClick,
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
        isReadOnly: () -> Boolean,
    ) {
        require(maximumLines > 0)
        require(cursorOffset in 0..text.length)
        val input = remember { TextInputState(TextInputValue(text, cursorOffset)) }
        val sync = remember { UiEditorSyncState(text, cursorOffset, revision) }
        val latestText = rememberUpdatedState(text)
        val latestCursorOffset = rememberUpdatedState(cursorOffset)
        val latestRevision = rememberUpdatedState(revision)
        val latestReadOnly = rememberUpdatedState(readOnly)
        val latestIsReadOnly = rememberUpdatedState(isReadOnly)
        val latestOnChange = rememberUpdatedState(onChange)
        val latestOnSubmit = rememberUpdatedState(onSubmit)
        val liveReadOnly: () -> Boolean = remember(sync) {
            { latestReadOnly.value || latestIsReadOnly.value() }
        }
        fun alignInput(target: TextInputValue) {
            val current = input.value
            when {
                current.text != target.text -> input.reset(target)
                current.cursorOffset != target.cursorOffset -> input.placeCursor(target.cursorOffset)
            }
        }
        SideEffect {
            sync.consumeUnlockedTarget(
                locked = liveReadOnly(),
                text = text,
                cursorOffset = cursorOffset,
                revision = revision,
            )?.let(::alignInput)
        }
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
            input, sync, label, multiline, maximumLines, enabled, readOnly, autoFocus,
            focusRequester, submitKey,
        ) {
            UiEditorContentCache { width, maximumHeight ->
                {
                    val full = TextInputLayout.create(
                        input.value,
                        width,
                        firstLinePrefix = if (label.isEmpty()) "> " else "│ ",
                        continuationLinePrefix = if (label.isEmpty()) "  " else "│ ",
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
                        onSubmit = {
                            if (liveReadOnly()) {
                                sync.markLocked()
                                return@ActionTextInput
                            }
                            sync.consumeUnlockedTarget(
                                locked = false,
                                text = latestText.value,
                                cursorOffset = latestCursorOffset.value,
                                revision = latestRevision.value,
                            )?.let(::alignInput)
                            val submitted = input.value
                            latestOnSubmit.value(submitted.text, submitted.cursorOffset)
                            if (liveReadOnly()) sync.markLocked(submitted)
                        },
                        onValueChanged = { updated ->
                            if (liveReadOnly()) {
                                sync.markLocked()
                                return@ActionTextInput
                            }
                            sync.clearLockedObservation()
                            // A projected value may already contain breaks. Leave it intact on cursor-only moves.
                            if (!multiline && updated.text != latestText.value &&
                                ('\n' in updated.text || '\r' in updated.text)
                            ) {
                                val (sanitized, cursor) = collapseSingleLineBreaks(updated.text, updated.cursorOffset)
                                input.reset(TextInputValue(sanitized, cursor))
                            }
                            val published = input.value
                            val newRevision = latestOnChange.value(published.text, published.cursorOffset)
                            if (newRevision != null || (latestRevision.value == null && !liveReadOnly())) {
                                sync.recordLocalEdit(published, newRevision)
                            } else if (liveReadOnly()) {
                                sync.markLocked()
                            }
                        },
                        isReadOnly = liveReadOnly,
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
        val inputSurfaceModifier = if (label.isNotEmpty()) {
            val fieldBg = if (enabled && !readOnly) {
                TuiTheme.colorScheme.surfaceContainerHighest
            } else {
                TuiTheme.colorScheme.surfaceContainerHigh
            }
            Modifier.fillMaxWidth().background(fieldBg)
        } else {
            Modifier.fillMaxWidth()
        }
        Column {
            if (label.isNotEmpty()) UiText(label, UiTextRole.Supporting)
            SubcomposeLayout(modifier = inputSurfaceModifier.onFocusChanged { state ->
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
    private var committedValue: TextInputValue = TextInputValue(initialText, initialCursor)
    private var observedLocked: Boolean = false
    private val pendingLocalEchoes: ArrayDeque<TextInputValue> = ArrayDeque()

    fun markLocked(committed: TextInputValue? = null) {
        observedLocked = true
        if (committed != null) committedValue = committed
    }

    fun clearLockedObservation() {
        observedLocked = false
    }

    fun consumeUnlockedTarget(
        locked: Boolean,
        text: String,
        cursorOffset: Int,
        revision: Long?,
    ): TextInputValue? {
        if (locked) {
            observedLocked = true
            return null
        }
        if (!observedLocked) return null
        observedLocked = false
        val accepted = acceptedRevision
        return if (revision != null && accepted != null && revision < accepted) {
            committedValue
        } else {
            TextInputValue(text, cursorOffset).also { committedValue = it }
        }
    }

    fun recordLocalEdit(value: TextInputValue, newRevision: Long?) {
        if (newRevision != null) {
            acceptedRevision = newRevision
            committedValue = value
        } else {
            pendingLocalEchoes.addLast(value)
            if (pendingLocalEchoes.size > 64) pendingLocalEchoes.removeFirst()
            committedValue = value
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
            committedValue = TextInputValue(text, cursorOffset)
            pendingLocalEchoes.clear()
            return inputValue.text != text || inputValue.cursorOffset != cursorOffset
        }
        if (!enabled) {
            committedValue = TextInputValue(text, cursorOffset)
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
        committedValue = TextInputValue(text, cursorOffset)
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
private data object ProgressBarSlot

@Composable
private fun SplitActionRow(
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
) {
    Layout(
        content = {
            WrappingActionGroup(alignEnd = false, content = leading)
            WrappingActionGroup(alignEnd = true, content = trailing)
        },
        modifier = Modifier.fillMaxWidth().clipToBounds(),
        debugInfo = { "SplitActionRow" },
    ) { measurables, constraints ->
        val maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth.coerceAtLeast(1) else Constraints.Infinity
        val loose = Constraints(minWidth = 0, maxWidth = maxWidth, minHeight = 0, maxHeight = Constraints.Infinity)
        val left = measurables[0].measure(loose)
        val right = measurables[1].measure(loose)
        if (left.width == 0 && left.height == 0) {
            val width = constraints.constrainWidth(if (constraints.hasBoundedWidth) maxWidth else right.width)
            val height = constraints.constrainHeight(right.height)
            return@Layout layout(width, height) {
                right.place((width - right.width).coerceAtLeast(0), 0)
            }
        }
        val gap = 2
        if (left.height <= 1 && right.height <= 1 &&
            (!constraints.hasBoundedWidth || left.width + gap + right.width <= maxWidth)
        ) {
            val width = constraints.constrainWidth(
                if (constraints.hasBoundedWidth) maxWidth else left.width + gap + right.width,
            )
            val height = constraints.constrainHeight(maxOf(left.height, right.height))
            layout(width, height) {
                left.place(0, 0)
                right.place((width - right.width).coerceAtLeast(left.width + 1), 0)
            }
        } else {
            val width = constraints.constrainWidth(if (constraints.hasBoundedWidth) maxWidth else maxOf(left.width, right.width))
            val height = constraints.constrainHeight(left.height + right.height)
            layout(width, height) {
                left.place(0, 0)
                right.place((width - right.width).coerceAtLeast(0), left.height)
            }
        }
    }
}

@Composable
private fun WrappingActionGroup(
    alignEnd: Boolean,
    content: @Composable () -> Unit,
) {
    Layout(
        content = content,
        modifier = Modifier.clipToBounds(),
        debugInfo = { "WrappingActionGroup" },
    ) { measurables, constraints ->
        val maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth.coerceAtLeast(1) else Constraints.Infinity
        val childConstraints = Constraints(minWidth = 0, maxWidth = maxWidth, minHeight = 0, maxHeight = Constraints.Infinity)
        val placeables = measurables.map { it.measure(childConstraints) }
        if (placeables.isEmpty()) {
            return@Layout layout(constraints.constrainWidth(0), constraints.constrainHeight(0)) {}
        }
        val rows = mutableListOf<MutableList<Placeable>>()
        val rowWidths = mutableListOf<Int>()
        for (placeable in placeables) {
            val currentRow = rows.lastOrNull()
            val currentWidth = rowWidths.lastOrNull() ?: 0
            val candidateWidth = if (currentRow == null) placeable.width else currentWidth + 1 + placeable.width
            if (currentRow != null && constraints.hasBoundedWidth && candidateWidth > maxWidth) {
                rows.add(mutableListOf(placeable))
                rowWidths.add(placeable.width)
            } else if (currentRow == null) {
                rows.add(mutableListOf(placeable))
                rowWidths.add(placeable.width)
            } else {
                currentRow.add(placeable)
                rowWidths[rowWidths.lastIndex] = candidateWidth
            }
        }
        val widest = rowWidths.maxOrNull() ?: 0
        val width = constraints.constrainWidth(widest)
        val rowHeights = rows.map { row -> row.maxOfOrNull(Placeable::height) ?: 0 }
        val totalHeight = constraints.constrainHeight(rowHeights.sum())
        layout(width, totalHeight) {
            var y = 0
            rows.forEachIndexed { index, row ->
                var x = if (alignEnd) (width - rowWidths[index]).coerceAtLeast(0) else 0
                row.forEach { placeable ->
                    placeable.place(x, y)
                    x += placeable.width + 1
                }
                y += rowHeights[index]
            }
        }
    }
}
