package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.dp

private class SelectionFocusArm {
    var armed = false
    var focused = false
}

@Composable
internal fun KodexSelectionContainer(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(4.dp),
    content: @Composable () -> Unit,
) {
    val arm = remember { SelectionFocusArm() }
    SelectionContainer(
        modifier.pointerInput(arm) {
            try {
                awaitPointerEventScope {
                    while (true) {
                        // Selection requests focus in Main, before a recomposition could run.
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        arm.armed = event.changes.any {
                            it.pressed && (it.type == PointerType.Touch || event.buttons.isPrimaryPressed)
                        }
                    }
                }
            } finally {
                arm.armed = false
            }
        }.focusProperties { canFocus = arm.armed || arm.focused }
            .onFocusChanged { arm.focused = it.isFocused }
            .kodexFocusRing(shape),
        content = content,
    )
}
