package io.github.stream29.kodex.app.ui.compose

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import io.github.stream29.kodex.app.ui.UiEditorFocusHandle
import io.github.stream29.kodex.app.ui.WithAdaptiveEditor
import io.github.stream29.kodex.app.ui.WithUiEditorFocus
import io.github.stream29.kodex.app.ui.rememberUiEditorFocusHandle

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
 * keeping border, shape, focus animation, and click-to-focus consistent across all screens.
 */
@Composable
internal fun ComposeComposerCard(
    variant: ComposerCardVariant,
    modifier: Modifier = Modifier,
    focusHandle: UiEditorFocusHandle? = null,
    showEditor: Boolean = true,
    editor: @Composable () -> Unit,
    trailingAction: (@Composable () -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
) {
    val localFocus = rememberUiEditorFocusHandle()
    val effectiveFocus = focusHandle ?: localFocus
    var editorFocused by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val borderColor by animateColorAsState(
        if (editorFocused) colors.primary else colors.outlineVariant.copy(alpha = 0.65f),
    )
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(variant.cornerRadius),
        color = colors.surfaceContainerLow,
        border = BorderStroke(if (editorFocused) 1.5.dp else 1.dp, borderColor),
        shadowElevation = if (editorFocused) variant.focusedElevation else variant.idleElevation,
    ) {
        Column(
            Modifier.padding(variant.contentPadding),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (showEditor) {
                val editorBoxModifier = Modifier
                    .then(
                        if (variant.minimumEditorHeight > 0.dp) {
                            Modifier.heightIn(min = variant.minimumEditorHeight)
                        } else {
                            Modifier
                        },
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { effectiveFocus.requestFocus() }
                if (trailingAction != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Box(editorBoxModifier.weight(1f)) {
                            WithUiEditorFocus(effectiveFocus) {
                                WithAdaptiveEditor(borderless = true, onFocusChanged = { editorFocused = it }) {
                                    editor()
                                }
                            }
                        }
                        trailingAction()
                    }
                } else {
                    Box(editorBoxModifier.fillMaxWidth()) {
                        WithUiEditorFocus(effectiveFocus) {
                            WithAdaptiveEditor(borderless = true, onFocusChanged = { editorFocused = it }) {
                                editor()
                            }
                        }
                    }
                }
            } else if (trailingAction != null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    trailingAction()
                }
            }
            footer?.invoke()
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
                containerColor = colors.secondaryContainer,
                contentColor = colors.onSecondaryContainer,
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
        border = if (stopStyle) BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.65f)) else null,
        contentPadding = PaddingValues(horizontal = 13.dp, vertical = 6.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}
