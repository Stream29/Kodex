package io.github.stream29.kodex.app.pathpicker

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.env.protocol.*
import kotlin.test.*

val directoryPickerStateProjectionTruthTableTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("currentDirectory, parentDirectory, canNavigateUp, and visibleChildren follow loadState truth table") {
        val loading = DirectoryPickerState(
            filterQuery = "a",
            loadState = DirectoryPickerLoadState.Loading(1L, "/req"),
        )
        assertEquals("/req", loading.currentDirectory)
        assertNull(loading.parentDirectory)
        assertFalse(loading.canNavigateUp)
        assertEquals(emptyList(), loading.visibleChildren)

        val failedNoParent = DirectoryPickerState(
            filterQuery = "a",
            loadState = DirectoryPickerLoadState.Failed(2L, "/bad", DirectoryPickerFailure.NotDirectory("/bad"), null),
        )
        assertEquals("/bad", failedNoParent.currentDirectory)
        assertNull(failedNoParent.parentDirectory)
        assertFalse(failedNoParent.canNavigateUp)
        assertEquals(emptyList(), failedNoParent.visibleChildren)

        val failedWithParent = DirectoryPickerState(
            filterQuery = "a",
            loadState = DirectoryPickerLoadState.Failed(3L, "/bad/sub", DirectoryPickerFailure.NotDirectory("/bad/sub"), "/bad"),
        )
        assertEquals("/bad/sub", failedWithParent.currentDirectory)
        assertEquals("/bad", failedWithParent.parentDirectory)
        assertTrue(failedWithParent.canNavigateUp)
        assertEquals(emptyList(), failedWithParent.visibleChildren)

        val children = listOf("/r/z", "/r/a", "/r/empty-name")
        val ready = DirectoryPickerLoadState.Ready(
            requestId = 4L,
            requestedDirectory = "~",
            directory = "/resolved/root",
            children = children,
            parentDirectory = "/resolved",
            childNames = mapOf(
                "/r/z" to "ZuluDir",
                "/r/a" to "AlphaDir",
                "/r/empty-name" to "",
            ),
        )
        val readyState = DirectoryPickerState(loadState = ready)
        assertEquals("/resolved/root", readyState.currentDirectory)
        assertEquals("/resolved", readyState.parentDirectory)
        assertTrue(readyState.canNavigateUp)
        // Empty filter preserves exact browser order.
        assertEquals(children, readyState.visibleChildren)
        // Case-insensitive match against childNames preserves order.
        assertEquals(listOf("/r/z", "/r/a"), readyState.copy(filterQuery = "DIR").visibleChildren)
        assertEquals(listOf("/r/a"), readyState.copy(filterQuery = "alpha").visibleChildren)
        // Empty childName falls back to matching child path.
        assertEquals(listOf("/r/empty-name"), readyState.copy(filterQuery = "EMPTY-NAME").visibleChildren)
        // Non-empty childName does NOT match raw path token.
        assertEquals(emptyList(), readyState.copy(filterQuery = "/r/z").visibleChildren)
        // Non-matching query yields empty list.
        assertEquals(emptyList(), readyState.copy(filterQuery = "no-such-match").visibleChildren)

        val readyRoot = ready.copy(parentDirectory = null)
        assertNull(DirectoryPickerState(loadState = readyRoot).parentDirectory)
        assertFalse(DirectoryPickerState(loadState = readyRoot).canNavigateUp)
    }
}
