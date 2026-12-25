package io.github.stream29.kodex.app.tui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.SubcomposeLayout
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.UnderlineStyle
import com.jakewharton.mosaic.ui.unit.constrainHeight
import com.jakewharton.mosaic.ui.unit.constrainWidth

@Composable
public actual fun EllipsizedText(
    value: String,
    modifier: Modifier,
    color: Color,
    background: Color,
    textStyle: TextStyle,
    underlineStyle: UnderlineStyle,
    underlineColor: Color,
) {
    val singleLine = remember(value) { value.replace('\r', ' ').replace('\n', ' ') }
    val contentCache = remember(color, background, textStyle, underlineStyle, underlineColor) {
        EllipsizedTextContentCache { displayValue ->
            {
                Text(
                    value = displayValue,
                    color = color,
                    background = background,
                    textStyle = textStyle,
                    underlineStyle = underlineStyle,
                    underlineColor = underlineColor,
                )
            }
        }
    }
    SubcomposeLayout(modifier = modifier) { constraints ->
        check(constraints.hasBoundedWidth) {
            "EllipsizedText must be measured with a finite maximum width."
        }
        val placeable = subcompose(
            EllipsizedTextSlot,
            content = contentCache.contentFor(singleLine, constraints.maxWidth),
        ).single().measure(
            constraints.copy(
                minWidth = 0,
                minHeight = 0,
            ),
        )
        layout(
            width = constraints.constrainWidth(placeable.width),
            height = constraints.constrainHeight(placeable.height),
        ) {
            placeable.place(0, 0)
        }
    }
}

// SubcomposeLayout compares content by identity. Cache one immutable capture, not snapshot state:
// recreating it on every measure recomposes Text and requests another layout during that layout.
private class EllipsizedTextContentCache(
    private val createContent: (String) -> (@Composable () -> Unit),
) {
    private var singleLine: String? = null
    private var width: Int? = null
    private var displayValue: String? = null
    private var content: (@Composable () -> Unit)? = null

    fun contentFor(singleLine: String, width: Int): @Composable () -> Unit {
        val cached = content
        if (cached != null && this.singleLine == singleLine && this.width == width) return cached
        val nextDisplayValue = singleLine.ellipsizeToTerminalWidth(width)
        val nextContent = if (cached != null && displayValue == nextDisplayValue) {
            cached
        } else {
            createContent(nextDisplayValue)
        }
        this.singleLine = singleLine
        this.width = width
        displayValue = nextDisplayValue
        content = nextContent
        return nextContent
    }
}

private data object EllipsizedTextSlot
