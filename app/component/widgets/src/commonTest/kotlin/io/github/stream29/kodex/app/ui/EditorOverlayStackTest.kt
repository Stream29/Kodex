package io.github.stream29.kodex.app.ui

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.*

val editorOverlayStackTest by testSuite {
    test("later sibling hides earlier editors and order survives out-of-order dismissal") {
        val stack = EditorOverlayStack()
        assertFalse(stack.obscures(0))
        val settings = stack.enter()
        assertTrue(stack.obscures(0))
        assertFalse(stack.obscures(settings.order))
        val access = stack.enter()
        val rename = stack.enter()
        assertTrue(stack.obscures(settings.order))
        assertTrue(stack.obscures(access.order))
        assertFalse(stack.obscures(rename.order))
        access.close()
        access.close()
        assertTrue(stack.obscures(settings.order))
        rename.close()
        assertFalse(stack.obscures(settings.order))
        val reopened = stack.enter()
        assertTrue(reopened.order > rename.order)
        reopened.close()
        settings.close()
        assertFalse(stack.obscures(0))
    }

    test("host disposal order and other hosts remain independent") {
        val first = EditorOverlayStack()
        val second = EditorOverlayStack()
        val parent = first.enter()
        val child = first.enter()
        parent.close()
        assertTrue(first.obscures(0))
        assertFalse(second.obscures(0))
        child.close()
        assertFalse(first.obscures(0))
    }
}
