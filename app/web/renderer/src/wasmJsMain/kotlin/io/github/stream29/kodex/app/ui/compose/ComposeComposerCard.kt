package io.github.stream29.kodex.app.ui.compose

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.web.renderer.ui.LocalBrowserEditorSendHint
import io.github.stream29.kodex.frontend.component.widgets.ui.UiEditorFocusHandle
import io.github.stream29.kodex.app.web.renderer.ui.WithAdaptiveEditor
import io.github.stream29.kodex.frontend.component.widgets.ui.WithUiEditorFocus
import io.github.stream29.kodex.frontend.component.widgets.ui.rememberUiEditorFocusHandle

internal enum class ComposerCardVariant(
    val cornerRadius: Dp,
    val contentPadding: PaddingValues,
    val minimumEditorHeight: Dp,
    val idleElevation: Dp,
    val focusedElevation: Dp,
) {
    /** Centered hero composer used on the New Session screen. */
    Hero(
        cornerRadius = 18.dp,
        contentPadding = PaddingValues(start = 16.dp, end = 14.dp, top = 14.dp, bottom = 12.dp),
        minimumEditorHeight = 64.dp,
        idleElevation = 2.dp,
        focusedElevation = 3.dp,
    ),

    /** Purified docked composer used at the bottom of an active session. */
    Docked(
        cornerRadius = 16.dp,
        contentPadding = PaddingValues(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        minimumEditorHeight = 0.dp,
        idleElevation = 1.dp,
        focusedElevation = 2.dp,
    ),
}

/**
 * Unified Material 3 composer surface wrapping the native browser `<textarea>` editor.
 * Preserves full browser input capabilities (IME, clipboard, undo/redo, selection) while
 * keeping border, shape, and focus animation consistent across all screens.
 */
@Composable
internal fun ComposeComposerCard(
    variant: ComposerCardVariant,
    modifier: Modifier = Modifier,
    focusHandle: UiEditorFocusHandle? = null,
    showEditor: Boolean = true,
    editor: @Composable () -> Unit,
    trailingAction: (@Composable () -> Unit)? = null,
) {
    val localFocus = rememberUiEditorFocusHandle()
    val effectiveFocus = focusHandle ?: localFocus
    var editorFocused by remember { mutableStateOf(false) }
    val showFocus = editorFocused && allowsFocusProjection()
    val colors = MaterialTheme.colorScheme
    val borderColor by animateColorAsState(
        if (showFocus) colors.primary else colors.outlineVariant.copy(alpha = 0.65f),
    )
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(variant.cornerRadius),
        color = colors.surfaceContainerLow,
        border = BorderStroke(if (showFocus) 1.5.dp else 1.dp, borderColor),
        shadowElevation = if (showFocus) variant.focusedElevation else variant.idleElevation,
    ) {
        Column(
            Modifier.padding(variant.contentPadding),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = if (showEditor) Arrangement.spacedBy(10.dp) else Arrangement.End,
                verticalAlignment = Alignment.Bottom,
            ) {
                if (showEditor) {
                    Box(Modifier.weight(1f).heightIn(min = variant.minimumEditorHeight)) {
                        WithUiEditorFocus(effectiveFocus) {
                            WithAdaptiveEditor(borderless = true, onFocusChanged = { editorFocused = it }) {
                                CompositionLocalProvider(LocalBrowserEditorSendHint provides true, content = editor)
                            }
                        }
                    }
                }
                trailingAction?.invoke()
            }
        }
    }
}

@Composable
internal fun ComposerPrimaryActionButton(
    label: String,
    enabled: Boolean,
    stopStyle: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(10.dp)
    CompactTextButton(
        onClick = onClick,
        enabled = enabled,
        shape = shape,
        colors = if (stopStyle) {
            ButtonDefaults.textButtonColors(
                containerColor = colors.errorContainer,
                contentColor = colors.onErrorContainer,
                disabledContainerColor = colors.surfaceContainerHigh,
                disabledContentColor = colors.onSurfaceVariant.copy(alpha = 0.5f),
            )
        } else {
            ButtonDefaults.textButtonColors(
                containerColor = colors.primary,
                contentColor = colors.onPrimary,
                disabledContainerColor = colors.surfaceContainerHighest,
                disabledContentColor = colors.onSurfaceVariant.copy(alpha = 0.5f),
            )
        },
        border = if (stopStyle) BorderStroke(1.dp, colors.error.copy(alpha = 0.35f)) else null,
        focusTone = if (stopStyle) FocusRingTone.Error else FocusRingTone.OnPrimary,
        contentPadding = PaddingValues(horizontal = 13.dp, vertical = 6.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}
