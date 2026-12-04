package io.github.stream29.kodex.app.workingdirectory

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryDependencies
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.formatWorkspaceDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.*

val workingDirectoryViewModelTest by testSuite {
    test("construction transfers the exact browser without applying a cwd") {
        val browser = CountingBrowser()
        var calls = 0
        val vm = createWorkingDirectoryViewModel(browser, WorkingDirectoryDependencies { calls++ })
        assertSame(browser, vm.picker)
        assertTrue(vm.isActive)
        assertEquals(0, calls)
        vm.close()
        vm.close()
        assertEquals(1, browser.closes)
        assertEquals(0, calls)
        assertFailsWith<IllegalStateException> { vm.select("/selected") }
    }
    test("hands off the unchanged selected path then closes the owned browser") {
        val browser = CountingBrowser()
        val path = "/selected"
        var selected: String? = null
        val vm = createWorkingDirectoryViewModel(browser, WorkingDirectoryDependencies {
            assertEquals(0, browser.closes)
            selected = it
        })
        vm.select(path)
        assertSame(path, selected)
        assertFalse(vm.isActive)
        assertEquals(1, browser.closes)
        vm.close()
        assertEquals(1, browser.closes)
    }
    test("operation failure keeps the child open for retry") {
        val browser = CountingBrowser()
        val failure = IllegalArgumentException("failed")
        var fail = true
        val vm = createWorkingDirectoryViewModel(browser, WorkingDirectoryDependencies {
            if (fail) throw failure
        })
        try {
            assertSame(failure, assertFailsWith<IllegalArgumentException> { vm.select("/selected") })
            assertTrue(vm.isActive)
            assertEquals(0, browser.closes)
            fail = false
            vm.select("/retry")
            assertFalse(vm.isActive)
        } finally { vm.close() }
    }
    test("cancellation is propagated without closing an otherwise owned child") {
        val browser = CountingBrowser()
        val cancelled = CancellationException("cancelled")
        val vm = createWorkingDirectoryViewModel(browser, WorkingDirectoryDependencies { throw cancelled })
        try {
            assertSame(cancelled, assertFailsWith<CancellationException> { vm.select("/selected") })
            assertTrue(vm.isActive)
            assertEquals(0, browser.closes)
        } finally { vm.close() }
    }
    test("dependency can consume the child before dispatch without double closure") {
        val browser = CountingBrowser()
        lateinit var vm: WorkingDirectoryViewModel
        vm = createWorkingDirectoryViewModel(browser, WorkingDirectoryDependencies {
            vm.close()
            assertFalse(vm.isActive)
            assertEquals(1, browser.closes)
        })
        vm.select("/selected")
        assertEquals(1, browser.closes)
    }
    test("a consumed dependency failure does not reopen the child") {
        val browser = CountingBrowser()
        lateinit var vm: WorkingDirectoryViewModel
        vm = createWorkingDirectoryViewModel(browser, WorkingDirectoryDependencies {
            vm.close()
            error("failed after consumption")
        })
        assertFailsWith<IllegalStateException> { vm.select("/selected") }
        assertFalse(vm.isActive)
        assertEquals(1, browser.closes)
    }
    test("close during selection does not cancel or roll back the caller operation") {
        runTest {
            val browser = CountingBrowser()
            val started = CompletableDeferred<String>()
            val finish = CompletableDeferred<Unit>()
            var applied = false
            val vm = createWorkingDirectoryViewModel(browser, WorkingDirectoryDependencies {
                started.complete(it)
                finish.await()
                applied = true
            })
            val operation = launch { vm.select("/selected") }
            assertEquals("/selected", started.await())
            vm.close()
            finish.complete(Unit)
            operation.join()
            assertTrue(applied)
            assertFalse(operation.isCancelled)
            assertEquals(1, browser.closes)
        }
    }
    test("workspace switches the browser not the cwd and rejects results from an old browser") {
        val inventory = MutableStateFlow(listOf(environment("a"), environment("b"), environment("offline", EnvironmentStatus.Offline)))
        val opened = mutableListOf<Pair<String, String>>()
        val selected = mutableListOf<Pair<String, String>>()
        val vm = createWorkspaceDirectoryViewModel("a", "/repo", inventory, true, { path, id ->
            opened += id to path
            CountingBrowser()
        }) { id, path -> selected += id to path }
        val previous = vm.picker as CountingBrowser
        vm.chooseEnvironment("offline")
        assertSame(previous, vm.picker)
        vm.chooseEnvironment("b")
        val current = vm.picker as CountingBrowser
        assertEquals(1, previous.closes)
        assertEquals(listOf("a" to "/repo", "b" to "~"), opened)
        assertFalse(vm.select(previous, "/repo"))
        assertTrue(selected.isEmpty())
        assertTrue(vm.select(current, "/repo"))
        assertEquals(listOf("b" to "/repo"), selected)
        assertEquals(1, current.closes)
    }
    test("locked environment cannot change and closing a second draft never writes") {
        val inventory = MutableStateFlow(listOf(environment("a"), environment("b")))
        val selected = mutableListOf<Pair<String, String>>()
        val locked = createWorkspaceDirectoryViewModel("a", "/repo", inventory, false, { _, _ -> CountingBrowser() }) {
            id, path -> selected += id to path
        }
        locked.chooseEnvironment("b")
        assertEquals("a", locked.draft.value.environmentId)
        assertTrue(locked.select(locked.picker, "/other"))
        val draft = createWorkspaceDirectoryViewModel("a", "/repo", inventory, true, { _, _ -> CountingBrowser() }) {
            id, path -> selected += id to path
        }
        draft.chooseEnvironment("b")
        draft.close()
        assertFalse(draft.select(draft.picker, "/repo"))
        assertEquals(listOf("a" to "/other"), selected)
    }
    test("public cwd formatting does not parse drive letters or spaces") {
        assertEquals("Build VM:C:\\Work tree", formatWorkspaceDirectory("Build VM", "C:\\Work tree"))
        assertEquals("/repo", formatWorkspaceDirectory(null, "/repo"))
    }
}

private fun environment(id: String, status: EnvironmentStatus = EnvironmentStatus.Online) =
    EnvironmentDescriptor(EnvironmentId(id), "Public $id", OsPlatform.Linux, "test", EnvironmentCapabilities(), status)

private class CountingBrowser : DirectoryPickerViewModel {
    override val state = MutableStateFlow(DirectoryPickerState(loadState = DirectoryPickerLoadState.Loading(1, "/start")))
    override val effects = emptyFlow<DirectoryPickerEffect>()
    var closes = 0
    override fun navigateTo(directory: String) = Unit
    override fun navigateUp() = Unit
    override fun updateFilter(query: String) = Unit
    override fun clearFilter() = Unit
    override fun retry() = Unit
    override fun confirm() = Unit
    override fun close() { closes++ }
}
