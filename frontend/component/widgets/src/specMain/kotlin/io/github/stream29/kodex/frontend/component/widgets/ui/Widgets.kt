@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.frontend.component.widgets.ui

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.cli.settings.SubmitKey

public enum class UiTextRole { Body, Title, Supporting, Error }
public enum class UiActionRole { Normal, Primary, Secondary, Destructive }
public enum class UiBadgeTone { Neutral, Positive, Warning, Error }

/** Installs renderer theme and packaged graphical fallback fonts before mounting its content. */
@Composable
public expect fun UiTheme(content: @Composable () -> Unit): Unit

/** A renderer-owned vertical region; no terminal cells or pixel constraints escape this boundary. */
@Composable
public expect fun UiColumn(content: @Composable () -> Unit): Unit

/** Trailing command region with renderer-appropriate spacing and focus traversal. */
@Composable
public expect fun UiActions(content: @Composable () -> Unit): Unit

/** Split command bar separating secondary/destructive leading actions from primary trailing actions. */
@Composable
public expect fun UiSplitActions(
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
): Unit

@Composable
public expect fun UiText(
    text: String, role: UiTextRole = UiTextRole.Body, maximumLines: Int = Int.MAX_VALUE,
): Unit

/** Complete read-only text, wrapped and selectable using the renderer's own measurement. */
@Composable
public expect fun UiProse(text: String, role: UiTextRole = UiTextRole.Body): Unit

/** Monospace read-only diagnostic or command block, wrapped and selectable without altering raw text. */
@Composable
public expect fun UiCodeBlock(text: String, role: UiTextRole = UiTextRole.Body): Unit

/** Compact progress indicator rendered only when an explicit denominator/fraction exists. */
@Composable
public expect fun UiProgressBar(
    label: String,
    valueText: String,
    fraction: Float,
    tone: UiBadgeTone = UiBadgeTone.Neutral,
): Unit

/** Keyboard and pointer activation share one command; disabled controls cannot admit it. */
@Composable
public expect fun UiAction(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    autoFocus: Boolean = false,
    role: UiActionRole = UiActionRole.Normal,
): Unit

/** A key match, not permission to edit, submit or consume an event. */
public enum class EnterMatch { Submit, NewLine, Unmatched }

/** Classifies ordinary Enter by Ctrl and Shift against this key and its paired newline key. */
public expect fun SubmitKey.matchEnter(ctrl: Boolean, shift: Boolean): EnterMatch

/**
 * Edits externally owned text and its active UTF-16 cursor. Selection, composition, undo,
 * focus and viewport remain in the renderer. Equal external values must not reset IME composition.
 * When [multiline] is false, the renderer folds CR/LF at its editing and publication boundaries.
 * It must not rewrite active IME composition or publish a text change containing CR/LF.
 * Enter used to commit composition must not submit. A changed owner must remount this widget.
 * Read-only permits navigation but neither mutation nor submission; input and submission callbacks
 * must check live [isReadOnly] state rather than relying only on the last recomposed [readOnly].
 * Submit synchronously supplies the current widget buffer, even before its external echo renders.
 * When [revision] is supplied, [onChange] returns the component's accepted revision; older echoes
 * cannot roll back a newer local edit. Revisions are monotonic within one mounted owner.
 */
@Composable
public expect fun UiEditor(
    text: String,
    cursorOffset: Int,
    onChange: (String, Int) -> Long?,
    onSubmit: (text: String, cursorOffset: Int) -> Unit,
    label: String = "",
    enabled: Boolean = true,
    readOnly: Boolean = false,
    autoFocus: Boolean = false,
    multiline: Boolean = true,
    maximumLines: Int = 6,
    submitKey: SubmitKey = SubmitKey.Enter,
    revision: Long? = null,
    isReadOnly: () -> Boolean = { readOnly },
): Unit

/**
 * Single-row value field with renderer-owned cursor and selection.
 * [onChange] synchronously updates the owning draft; async/revisioned editors use [UiEditor].
 * An owner change must remount this field. Optional focus uses [WithUiEditorFocus].
 * As in [UiEditor], [isReadOnly] guards edits before [readOnly] recomposes.
 * The renderer delivers text changes without CR/LF and preserves active IME composition.
 */
@Composable
public expect fun UiTextInput(
    text: String,
    onChange: (String) -> Unit,
    label: String,
    enabled: Boolean = true,
    autoFocus: Boolean = false,
    readOnly: Boolean = false,
    isReadOnly: () -> Boolean = { readOnly },
    onSubmit: () -> Unit = {},
): Unit

/** Removes leading and trailing CR/LF and replaces each internal run of CR/LF with one space. */
public expect fun collapseSingleLineBreaks(text: String): String

/**
 * Also maps the clamped UTF-16 [cursorOffset]. A cursor at the start of or inside a run stays
 * before its replacement space; a cursor after the run stays after it. Trimmed ends map to the edges.
 */
public expect fun collapseSingleLineBreaks(text: String, cursorOffset: Int): Pair<String, Int>

/** Cursor and text-change deduplication state for non-revisioned value fields; external text remains the source of truth. */
public expect class TextInputCursorState(initialText: String) {
    public fun project(text: String, enabled: Boolean = true): Int
    public fun observe(text: String, cursor: Int): Boolean
}
