package io.github.stream29.kodex.app.tui.components

import com.jakewharton.mosaic.ui.TextStyle

public actual fun tuiInteractionTextStyle(
    enabled: Boolean,
    hovered: Boolean,
    pressed: Boolean,
    selected: Boolean,
    idleTextStyle: TextStyle,
    interactionStyle: TuiInteractionStyle,
    focused: Boolean,
): TextStyle = when {
    !enabled -> TextStyle.Dim
    interactionStyle == TuiInteractionStyle.PreserveColors &&
        (pressed || selected || hovered || focused) -> idleTextStyle + TextStyle.Bold

    pressed -> TextStyle.Invert + TextStyle.Bold
    (selected || focused) && hovered -> TextStyle.Invert + TextStyle.Bold
    selected && focused -> TextStyle.Invert + TextStyle.Bold
    selected || focused -> TextStyle.Invert
    hovered -> idleTextStyle + TextStyle.Bold
    else -> idleTextStyle
}
