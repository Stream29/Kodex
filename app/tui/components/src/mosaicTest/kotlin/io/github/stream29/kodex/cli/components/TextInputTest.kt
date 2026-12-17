package io.github.stream29.kodex.cli.components

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val textInputTest by testSuite {
    test("editing preserves Unicode-scalar cursor boundaries") {
        val value = TextInputValue(text = "a😀b", cursorOffset = 3)

        assertEquals(
            TextInputValue(text = "a😀b", cursorOffset = 1),
            TextInputEdit.MoveCursorLeft.applyTo(value),
        )
        assertEquals(
            TextInputValue(text = "ab", cursorOffset = 1),
            TextInputEdit.DeleteBeforeCursor.applyTo(value),
        )
    }

    test("state owns edits and resets the draft") {
        val state = TextInputState(TextInputValue("a", cursorOffset = 1))

        assertEquals(true, state.edit(TextInputEdit.Insert("😀")))
        assertEquals(TextInputValue("a😀", cursorOffset = 3), state.value)

        state.reset()

        assertEquals(TextInputValue(), state.value)
        assertFalse(state.undo())
        assertFalse(state.redo())
        assertEquals(0, state.scrollOffset)
    }

    test("edits apply only at the active cursor") {
        val value = TextInputValue(text = "abcdef", cursorOffset = 3)
        assertEquals(
            TextInputValue(text = "abcXdef", cursorOffset = 4),
            TextInputEdit.Insert("X").applyTo(value),
        )
        assertEquals(
            TextInputValue(text = "abdef", cursorOffset = 2),
            TextInputEdit.DeleteBeforeCursor.applyTo(value),
        )
        assertEquals(
            TextInputValue(text = "abcef", cursorOffset = 3),
            TextInputEdit.DeleteAtCursor.applyTo(value),
        )
    }

    test("movement updates only the active cursor") {
        val state = TextInputState(TextInputValue("abcdef", cursorOffset = 2))
        var layout = TextInputLayout.create(
            value = state.value,
            width = 3,
            softWrap = true,
        )

        assertTrue(state.moveCursor(TextInputMovement.Down, layout = layout))
        assertEquals(TextInputValue("abcdef", cursorOffset = 5), state.value)

        layout = TextInputLayout.create(value = state.value, width = 3, softWrap = true)
        assertTrue(state.moveCursor(movement = TextInputMovement.Up, layout = layout))
        assertEquals(TextInputValue("abcdef", cursorOffset = 2), state.value)

        assertTrue(state.moveCursor(TextInputMovement.Right))
        assertEquals(TextInputValue("abcdef", cursorOffset = 3), state.value)
    }

    test("vertical movement preserves its terminal column across short, wide, and empty lines") {
        val wideState = TextInputState(TextInputValue("a界b\nx\nabcdef", cursorOffset = 2))
        var layout = TextInputLayout.create(value = wideState.value, width = 10, softWrap = true)

        assertTrue(wideState.moveCursor(TextInputMovement.Down, layout = layout))
        assertEquals(5, wideState.value.cursorOffset)
        layout = TextInputLayout.create(value = wideState.value, width = 10, softWrap = true)
        assertTrue(wideState.moveCursor(TextInputMovement.Down, layout = layout))
        assertEquals(9, wideState.value.cursorOffset)
        layout = TextInputLayout.create(value = wideState.value, width = 10, softWrap = true)
        assertTrue(wideState.moveCursor(TextInputMovement.Up, layout = layout))
        assertEquals(5, wideState.value.cursorOffset)

        val emptyState = TextInputState(TextInputValue("abc\n\nabcdef", cursorOffset = 3))
        layout = TextInputLayout.create(value = emptyState.value, width = 10, softWrap = true)
        assertTrue(emptyState.moveCursor(TextInputMovement.Down, layout = layout))
        assertEquals(4, emptyState.value.cursorOffset)
        layout = TextInputLayout.create(value = emptyState.value, width = 10, softWrap = true)
        assertTrue(emptyState.moveCursor(TextInputMovement.Down, layout = layout))
        assertEquals(8, emptyState.value.cursorOffset)
    }

    test("hard-line and document boundary movements remain distinct") {
        val state = TextInputState(TextInputValue("one\ntwo", cursorOffset = 6))

        assertTrue(state.moveCursor(TextInputMovement.LineStart))
        assertEquals(TextInputValue("one\ntwo", cursorOffset = 4), state.value)
        assertTrue(state.moveCursor(movement = TextInputMovement.LineEnd))
        assertEquals(TextInputValue("one\ntwo", cursorOffset = 7), state.value)
        assertTrue(state.moveCursor(TextInputMovement.DocumentStart))
        assertEquals(TextInputValue("one\ntwo", cursorOffset = 0), state.value)
    }

    test("Ctrl+W word grouping crosses whitespace and punctuation groups") {
        var value = TextInputValue("foo/bar")

        value = TextInputEdit.DeletePreviousWord.applyTo(value)
        assertEquals(TextInputValue("foo/"), value)
        value = TextInputEdit.DeletePreviousWord.applyTo(value)
        assertEquals(TextInputValue("foo"), value)
        value = TextInputEdit.DeletePreviousWord.applyTo(value)
        assertEquals(TextInputValue(), value)

        assertEquals(
            TextInputValue(),
            TextInputEdit.DeletePreviousWord.applyTo(TextInputValue("previous \n ")),
        )
        assertEquals(
            TextInputValue(),
            TextInputEdit.DeletePreviousWord.applyTo(TextInputValue("词组_42")),
        )
    }

    test("undo groups typing and same-direction deletion but preserves atomic inserts") {
        val state = TextInputState()
        state.edit(TextInputEdit.Insert("a", mergeWithPrevious = true))
        state.edit(TextInputEdit.Insert("b", mergeWithPrevious = true))
        state.edit(TextInputEdit.Insert("c", mergeWithPrevious = true))

        assertTrue(state.undo())
        assertEquals(TextInputValue(), state.value)
        assertTrue(state.redo())
        assertEquals(TextInputValue("abc"), state.value)

        state.edit(TextInputEdit.DeleteBeforeCursor)
        state.edit(TextInputEdit.DeleteBeforeCursor)
        assertEquals(TextInputValue("a"), state.value)
        assertTrue(state.undo())
        assertEquals(TextInputValue("abc"), state.value)

        state.reset()
        state.edit(TextInputEdit.Insert("paste"))
        state.edit(TextInputEdit.Insert("\n"))
        assertTrue(state.undo())
        assertEquals(TextInputValue("paste"), state.value)

        state.reset(TextInputValue("abc", cursorOffset = 0))
        state.edit(TextInputEdit.DeleteAtCursor)
        state.edit(TextInputEdit.DeleteAtCursor)
        assertEquals(TextInputValue("c", cursorOffset = 0), state.value)
        assertTrue(state.undo())
        assertEquals(TextInputValue("abc", cursorOffset = 0), state.value)
    }

    test("branch edits clear redo and history remains bounded") {
        val state = TextInputState()
        state.edit(TextInputEdit.Insert("a"))
        state.edit(TextInputEdit.Insert("b"))
        assertTrue(state.undo())

        state.edit(TextInputEdit.Insert("x"))
        assertFalse(state.redo())
        assertEquals(TextInputValue("ax"), state.value)

        state.reset()
        repeat(101) {
            state.edit(TextInputEdit.Insert("x"))
        }
        repeat(100) {
            assertTrue(state.undo())
        }
        assertEquals(TextInputValue("x"), state.value)
        assertFalse(state.undo())
    }

    test("layout accepts caller-owned line prefixes") {
        val layout = TextInputLayout.create(
            value = TextInputValue("first\nsecond"),
            width = 20,
            firstLinePrefix = "> ",
            continuationLinePrefix = "  ",
        )

        assertEquals(listOf("> first", "  second"), layout.lines)
        assertEquals(2, layout.rowCount)
    }

    test("soft wrap preserves source rows, prefixes, and cursor mapping") {
        val layout = TextInputLayout.create(
            value = TextInputValue("abcde"),
            width = 4,
            firstLinePrefix = "> ",
            continuationLinePrefix = "  ",
            softWrap = true,
        )

        assertEquals(listOf("> ab", "  cd", "  e"), layout.lines)
        assertEquals(2, layout.cursorRow)
        assertEquals(3, layout.cursorColumn)
        assertEquals(2, layout.sourceOffsetAt(column = 2, row = 1))
        assertEquals(3, layout.sourceOffsetAt(column = 3, row = 1))

        val viewport = layout.withViewportRows(2)
        assertEquals(2, viewport.visibleRowCount)
        assertEquals("  cd\n  e", viewport.visibleText(firstRow = 1).text)
    }

    test("soft wrap is grapheme-safe and makes progress at narrow widths") {
        assertEquals(
            listOf("a界", "b"),
            TextInputLayout.create(
                value = TextInputValue("a界b"),
                width = 3,
                softWrap = true,
            ).lines,
        )
        assertEquals(
            listOf("e\u0301", "x", ""),
            TextInputLayout.create(
                value = TextInputValue("e\u0301x"),
                width = 1,
                softWrap = true,
            ).lines,
        )
        assertEquals(
            listOf("界", "a", ""),
            TextInputLayout.create(
                value = TextInputValue("界a"),
                width = 1,
                softWrap = true,
            ).lines,
        )
        assertEquals(
            listOf("界", ""),
            TextInputLayout.create(
                value = TextInputValue("界"),
                width = 1,
                softWrap = true,
            ).lines,
        )
    }

    test("soft wrap preserves spaces, empty hard lines, and exact hard-line boundaries") {
        assertEquals(
            listOf("ab  ", "cd", "", "xy"),
            TextInputLayout.create(
                value = TextInputValue("ab  cd\n\nxy"),
                width = 4,
                softWrap = true,
            ).lines,
        )

        val beforeNewline = TextInputLayout.create(
            value = TextInputValue("abcd\nx", cursorOffset = 4),
            width = 4,
            softWrap = true,
        )
        assertEquals(listOf("abcd", "x"), beforeNewline.lines)
        assertEquals(1, beforeNewline.cursorRow)
        assertEquals(0, beforeNewline.cursorColumn)

        assertEquals(
            listOf("abcd", ""),
            TextInputLayout.create(
                value = TextInputValue("abcd"),
                width = 4,
                softWrap = true,
            ).lines,
        )
    }

    test("pointer mapping excludes prefixes and uses wide-cell boundaries") {
        val layout = TextInputLayout.create(
            value = TextInputValue("界a", cursorOffset = 0),
            width = 10,
            firstLinePrefix = "> ",
            softWrap = true,
        )

        assertEquals(0, layout.sourceOffsetAt(column = 0, row = 0))
        assertEquals(0, layout.sourceOffsetAt(column = 2, row = 0))
        assertEquals(1, layout.sourceOffsetAt(column = 3, row = 0))
        assertEquals(1, layout.sourceOffsetAt(column = 4, row = 0))
        assertEquals(2, layout.sourceOffsetAt(column = 5, row = 0))
    }

    test("viewport reflow clamps scrolling and keeps the active cursor visible") {
        val state = TextInputState(TextInputValue("abcdefghijkl"))
        var layout = TextInputLayout.create(
            value = state.value,
            width = 4,
            softWrap = true,
        ).withViewportRows(2)
        var resolved = state.resolvedScrollOffset(layout)
        state.commitViewport(layout, resolved)
        assertTrue(layout.cursorRow in resolved until resolved + layout.visibleRowCount)

        assertTrue(state.scrollBy(-2, layout) < 0)
        layout = TextInputLayout.create(
            value = state.value,
            width = 2,
            softWrap = true,
        ).withViewportRows(3)
        resolved = state.resolvedScrollOffset(layout)
        state.commitViewport(layout, resolved)

        assertTrue(layout.cursorRow in resolved until resolved + layout.visibleRowCount)
        assertTrue(state.scrollOffset <= layout.rowCount - layout.visibleRowCount)
    }

    test("editing, movement, undo, and reset reestablish cursor visibility") {
        val initial = "a\nb\nc\nd\ne"
        val state = TextInputState(TextInputValue(initial))

        fun layout(): TextInputLayout = TextInputLayout.create(
            value = state.value,
            width = 10,
            softWrap = true,
        ).withViewportRows(2)

        fun assertCursorVisible() {
            val current = layout()
            val firstRow = state.resolvedScrollOffset(current)
            assertTrue(current.cursorRow in firstRow until firstRow + current.visibleRowCount)
            state.commitViewport(current, firstRow)
        }

        assertCursorVisible()
        assertTrue(state.scrollBy(-10, layout()) < 0)
        assertTrue(state.edit(TextInputEdit.DeleteBeforeCursor))
        assertCursorVisible()

        assertTrue(state.scrollBy(-10, layout()) < 0)
        assertTrue(state.undo())
        assertCursorVisible()

        assertTrue(state.scrollBy(-10, layout()) < 0)
        assertTrue(state.moveCursor(TextInputMovement.Left))
        assertCursorVisible()

        state.reset(TextInputValue("a\nb"))
        assertCursorVisible()
        assertEquals(0, state.scrollOffset)
    }
}
