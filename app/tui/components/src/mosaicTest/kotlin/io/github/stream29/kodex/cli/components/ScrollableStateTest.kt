package io.github.stream29.kodex.cli.components

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

val scrollableStateTest by testSuite {
    test("scroll state clamps deltas and normalizes changing bounds") {
        val state = ScrollState(initial = 2)
        state.updateBounds(maxValue = 5, viewportSize = 3)

        assertEquals(-2, state.scrollBy(-10))
        assertEquals(0, state.value)
        assertFalse(state.canScrollBackward)
        assertTrue(state.canScrollForward)
        assertEquals(5, state.scrollBy(10))
        assertEquals(5, state.value)
        assertTrue(state.canScrollBackward)
        assertFalse(state.canScrollForward)
        assertEquals(0, state.scrollBy(1))

        state.updateBounds(maxValue = 1, viewportSize = 6)
        assertEquals(1, state.value)
        assertEquals(1, state.maxValue)
        assertEquals(6, state.viewportSize)
    }

    test("callback scroll state validates actual consumption") {
        lateinit var state: ScrollableState
        state = ScrollableState(
            consumeScrollDelta = { delta ->
                assertTrue(state.isScrollInProgress)
                delta / 2
            },
        )

        assertEquals(2, state.scrollBy(5))
        assertFalse(state.isScrollInProgress)

        val invalid = ScrollableState(consumeScrollDelta = { delta -> delta + 1 })
        assertFailsWith<IllegalArgumentException> { invalid.scrollBy(1) }
        assertFalse(invalid.isScrollInProgress)
    }
}
