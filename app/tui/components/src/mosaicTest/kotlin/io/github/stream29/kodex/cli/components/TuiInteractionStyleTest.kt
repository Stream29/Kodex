package io.github.stream29.kodex.cli.components

import com.jakewharton.mosaic.ui.TextStyle
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

val tuiInteractionStyleTest by testSuite {
    test("shared interaction states preserve terminal focus semantics") {
        assertEquals(TextStyle.Unspecified, tuiInteractionTextStyle())
        assertEquals(TextStyle.Bold, tuiInteractionTextStyle(hovered = true))
        assertEquals(
            TextStyle.Invert + TextStyle.Bold,
            tuiInteractionTextStyle(pressed = true),
        )
        assertEquals(TextStyle.Invert, tuiInteractionTextStyle(selected = true))
        assertEquals(
            TextStyle.Invert + TextStyle.Bold,
            tuiInteractionTextStyle(selected = true, hovered = true),
        )
        assertEquals(
            TextStyle.Invert + TextStyle.Bold,
            tuiInteractionTextStyle(selected = true, pressed = true, hovered = true),
        )
        assertEquals(TextStyle.Dim, tuiInteractionTextStyle(enabled = false))
    }

    test("idle style is retained only outside stronger interaction states") {
        assertEquals(
            TextStyle.Dim,
            tuiInteractionTextStyle(idleTextStyle = TextStyle.Dim),
        )
        assertEquals(
            TextStyle.Dim + TextStyle.Bold,
            tuiInteractionTextStyle(hovered = true, idleTextStyle = TextStyle.Dim),
        )
        assertEquals(
            TextStyle.Invert,
            tuiInteractionTextStyle(selected = true, idleTextStyle = TextStyle.Dim),
        )
    }

    test("preserve-colors interaction never applies inverse video") {
        val style = TuiInteractionStyle.PreserveColors
        assertEquals(
            TextStyle.Bold,
            tuiInteractionTextStyle(hovered = true, interactionStyle = style),
        )
        assertEquals(
            TextStyle.Bold,
            tuiInteractionTextStyle(pressed = true, interactionStyle = style),
        )
        assertEquals(
            TextStyle.Bold,
            tuiInteractionTextStyle(selected = true, interactionStyle = style),
        )
        assertEquals(
            TextStyle.Italic + TextStyle.Bold,
            tuiInteractionTextStyle(
                selected = true,
                pressed = true,
                hovered = true,
                idleTextStyle = TextStyle.Italic,
                interactionStyle = style,
            ),
        )
        assertEquals(
            TextStyle.Dim,
            tuiInteractionTextStyle(enabled = false, interactionStyle = style),
        )
        assertEquals(
            TextStyle.Bold,
            tuiInteractionTextStyle(focused = true, interactionStyle = style),
        )
        assertEquals(
            TextStyle.Italic + TextStyle.Bold,
            tuiInteractionTextStyle(focused = true, idleTextStyle = TextStyle.Italic, interactionStyle = style),
        )
    }

    test("keyboard focus highlights controls and distinguishes selected from focused-selected") {
        assertEquals(TextStyle.Invert, tuiInteractionTextStyle(focused = true))
        assertEquals(TextStyle.Invert, tuiInteractionTextStyle(focused = true, idleTextStyle = TextStyle.Dim))
        assertEquals(
            TextStyle.Invert + TextStyle.Bold,
            tuiInteractionTextStyle(focused = true, hovered = true),
        )
        assertEquals(
            TextStyle.Invert + TextStyle.Bold,
            tuiInteractionTextStyle(selected = true, focused = true),
        )
        assertEquals(
            TextStyle.Dim,
            tuiInteractionTextStyle(enabled = false, focused = true),
        )
    }
}
