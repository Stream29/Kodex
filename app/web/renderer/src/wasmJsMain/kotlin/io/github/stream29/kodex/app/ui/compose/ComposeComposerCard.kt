package io.github.stream29.kodex.app.ui.compose

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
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
        cornerRadius = 20.dp,
        contentPadding = PaddingValues(start = 16.dp, end = 14.dp, top = 14.dp, bottom = 10.dp),
        minimumEditorHeight = 56.dp,
        idleElevation = 2.dp,
        focusedElevation = 3.dp,
    ),

    /** Compact docked composer used at the bottom of an active session. */
    Docked(
        cornerRadius = 20.dp,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        minimumEditorHeight = 0.dp,
        idleElevation = 0.dp,
        focusedElevation = 1.dp,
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
    footer: (@Composable () -> Unit)? = null,
) {
    val localFocus = rememberUiEditorFocusHandle()
    val effectiveFocus = focusHandle ?: localFocus
    var editorFocused by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val borderColor by animateColorAsState(
        if (editorFocused) colors.primary else colors.outlineVariant.copy(alpha = 0.5f),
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
                val editorBoxModifier = Modifier.fillMaxWidth()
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
                Box(editorBoxModifier) {
                    WithUiEditorFocus(effectiveFocus) {
                        WithAdaptiveEditor(borderless = true, onFocusChanged = { editorFocused = it }) {
                            editor()
                        }
                    }
                }
            }
            footer?.invoke()
        }
    }
}
