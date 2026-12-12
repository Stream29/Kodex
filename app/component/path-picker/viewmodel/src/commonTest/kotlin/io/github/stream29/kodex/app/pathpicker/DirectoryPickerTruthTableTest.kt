@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.pathpicker

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.app.workingdirectory.createWorkspaceDirectoryViewModel
import io.github.stream29.kodex.env.protocol.*
import io.github.stream29.kodex.rpc.models.BackendChildDirectory
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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

val directoryPickerTruthTableTest by testSuite {

    val expectedFailures = listOf(
        DirectoryQueryFailure.HomeDirectoryUnavailable to DirectoryPickerFailure.HomeDirectoryUnavailable,
        DirectoryQueryFailure.NotDirectory to DirectoryPickerFailure.NotDirectory("/target"),
        DirectoryQueryFailure.InvalidPath to DirectoryPickerFailure.FileSystem("Invalid directory path."),
        DirectoryQueryFailure.InvalidLaunchBase to DirectoryPickerFailure.FileSystem("Invalid launch directory."),
        DirectoryQueryFailure.FileSystem to DirectoryPickerFailure.FileSystem("Daemon filesystem query failed."),
        DirectoryQueryFailure.LimitExceeded to DirectoryPickerFailure.FileSystem("Directory query limit exceeded."),
        DirectoryQueryFailure.EnvironmentRequired to DirectoryPickerFailure.FileSystem("Select an online kodex daemon first."),
        DirectoryQueryFailure.UnknownEnvironment to DirectoryPickerFailure.FileSystem("The selected daemon is not registered."),
        DirectoryQueryFailure.EnvironmentOffline to DirectoryPickerFailure.FileSystem("The selected daemon is offline."),
        DirectoryQueryFailure.EnvironmentRevoked to DirectoryPickerFailure.FileSystem("The selected daemon has been revoked."),
    )

    test("all DirectoryQueryFailure values map deterministically on load and confirm") {
        assertEquals(DirectoryQueryFailure.entries.toSet(), expectedFailures.map { it.first }.toSet())
        for ((reason, expected) in expectedFailures) {
            runTest {
                var loadResponse: DirectoryListResult = DirectoryListResult.Failure(reason, "/parent")
                var validateResponse: DirectoryValidationResult = DirectoryValidationResult.Failure(reason, "/val-parent")
                val picker = createDirectoryPickerViewModel(
                    "/target",
                    pickerDeps(
                        onLoad = { loadResponse },
                        onValidate = { validateResponse },
                    ),
                    this,
                )
                try {
                    runCurrent()
                    val loadFailed = assertIs<DirectoryPickerLoadState.Failed>(picker.state.value.loadState)
                    assertEquals(expected, loadFailed.failure, "load reason=$reason")
                    assertEquals("/parent", loadFailed.parentDirectory, "load parent reason=$reason")

                    loadResponse = DirectoryListResult.Directories("/target", "/parent", emptyList())
                    picker.retry()
                    runCurrent()
                    assertIs<DirectoryPickerLoadState.Ready>(picker.state.value.loadState)

                    picker.confirm()
                    runCurrent()
                    val confirmFailed = assertIs<DirectoryPickerLoadState.Failed>(picker.state.value.loadState)
                    assertEquals(expected, confirmFailed.failure, "confirm reason=$reason")
                    assertEquals("/val-parent", confirmFailed.parentDirectory, "confirm parent reason=$reason")
                } finally {
                    picker.close()
                }
            }
        }
    }

    test("unrepresentable paths in directory, parent, child, or failure parent become FileSystem failure") {
        val badPathMsg = DirectoryPickerFailure.FileSystem("Backend path spelling cannot be represented by this frontend.")
        val badLoadResponses = listOf(
            DirectoryListResult.Directories("", null, emptyList()),
            DirectoryListResult.Directories("/bad\u0000dir", null, emptyList()),
            DirectoryListResult.Directories("/ok", "", emptyList()),
            DirectoryListResult.Directories("/ok", "/bad\u0000parent", emptyList()),
            DirectoryListResult.Directories("/ok", null, listOf(BackendChildDirectory("", "blank"))),
            DirectoryListResult.Directories("/ok", null, listOf(BackendChildDirectory("/ok/a\u0000b", "nul"))),
            DirectoryListResult.Failure(DirectoryQueryFailure.NotDirectory, ""),
            DirectoryListResult.Failure(DirectoryQueryFailure.NotDirectory, "/bad\u0000p"),
        )
        for ((index, response) in badLoadResponses.withIndex()) {
            runTest {
                val picker = createDirectoryPickerViewModel(
                    "/ok",
                    pickerDeps(onLoad = { response }),
                    this,
                )
                try {
                    runCurrent()
                    val failed = assertIs<DirectoryPickerLoadState.Failed>(picker.state.value.loadState)
                    assertEquals(badPathMsg, failed.failure, "case $index")
                    assertNull(failed.parentDirectory, "case $index")
                } finally {
                    picker.close()
                }
            }
        }

        val badValidateResponses = listOf(
            DirectoryValidationResult.Directory(""),
            DirectoryValidationResult.Directory("/bad\u0000validated"),
            DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory, ""),
            DirectoryValidationResult.Failure(DirectoryQueryFailure.FileSystem, "/bad\u0000p"),
        )
        for ((index, response) in badValidateResponses.withIndex()) {
            runTest {
                val picker = createDirectoryPickerViewModel(
                    "/ok",
                    pickerDeps(
                        onLoad = { DirectoryListResult.Directories("/ok", "/p", emptyList()) },
                        onValidate = { response },
                    ),
                    this,
                )
                try {
                    runCurrent()
                    picker.confirm()
                    runCurrent()
                    val failed = assertIs<DirectoryPickerLoadState.Failed>(picker.state.value.loadState)
                    assertEquals(badPathMsg, failed.failure, "validate case $index")
                    assertNull(failed.parentDirectory, "validate case $index")
                } finally {
                    picker.close()
                }
            }
        }
    }

    test("typeahead, filter clearing, navigation, retry, and stale-load discarding obey requestId order") {
        runTest {
            val gates = mutableMapOf<String, CompletableDeferred<DirectoryListResult>>()
            val loads = mutableListOf<String>()
            val picker = createDirectoryPickerViewModel(
                "/root",
                pickerDeps(
                    onLoad = { dir ->
                        loads += dir
                        gates.getOrPut(dir) { CompletableDeferred() }.await()
                    },
                ),
                this,
            )
            try {
                // While Loading: navigateUp and retry are no-ops; consecutive filter updates keep latest query.
                assertIs<DirectoryPickerLoadState.Loading>(picker.state.value.loadState)
                assertEquals(1L, picker.state.value.loadState.requestId)
                picker.navigateUp()
                picker.retry()
                picker.updateFilter("c")
                picker.updateFilter("ch")
                picker.updateFilter("chz")
                picker.updateFilter("ch")
                assertEquals("ch", picker.state.value.filterQuery)
                assertEquals(1L, picker.state.value.loadState.requestId)

                // Complete /root load.
                runCurrent()
                gates.getValue("/root").complete(
                    DirectoryListResult.Directories(
                        directory = "/root",
                        parentDirectory = "/",
                        children = listOf(
                            BackendChildDirectory("/root/app", "app"),
                            BackendChildDirectory("/root/checklist", "checklist"),
                        ),
                    ),
                )
                runCurrent()
                assertEquals(listOf("/root/checklist"), picker.state.value.visibleChildren)

                // Clear filter restores full list.
                picker.clearFilter()
                assertEquals("", picker.state.value.filterQuery)
                assertEquals(listOf("/root/app", "/root/checklist"), picker.state.value.visibleChildren)

                // Rapid navigateTo A then B: A's late response is dropped, filter is cleared.
                picker.updateFilter("app")
                picker.navigateTo("/root/app")
                assertEquals("", picker.state.value.filterQuery)
                assertEquals(2L, picker.state.value.loadState.requestId)
                picker.navigateTo("/root/checklist")
                assertEquals(3L, picker.state.value.loadState.requestId)
                runCurrent()

                gates.getValue("/root/checklist").complete(
                    DirectoryListResult.Directories(
                        directory = "/root/checklist",
                        parentDirectory = "/root",
                        children = listOf(BackendChildDirectory("/root/checklist/arch", "arch")),
                    ),
                )
                runCurrent()
                val readyChecklist = assertIs<DirectoryPickerLoadState.Ready>(picker.state.value.loadState)
                assertEquals("/root/checklist", readyChecklist.directory)

                // Now complete stale /root/app load -> must NOT overwrite /root/checklist.
                gates.getValue("/root/app").complete(
                    DirectoryListResult.Directories("/root/app", "/root", emptyList()),
                )
                runCurrent()
                assertEquals("/root/checklist", picker.state.value.currentDirectory)
                assertEquals(3L, picker.state.value.loadState.requestId)

                // Retry in Ready is a no-op.
                val loadsBeforeRetry = loads.size
                picker.retry()
                runCurrent()
                assertEquals(loadsBeforeRetry, loads.size)

                // navigateUp clears filter and targets exact parent from metadata.
                picker.updateFilter("ar")
                gates["/root"] = CompletableDeferred()
                picker.navigateUp()
                assertEquals("", picker.state.value.filterQuery)
                assertEquals(4L, picker.state.value.loadState.requestId)
                runCurrent()
                gates.getValue("/root").complete(DirectoryListResult.Failure(DirectoryQueryFailure.FileSystem, "/"))
                runCurrent()
                assertIs<DirectoryPickerLoadState.Failed>(picker.state.value.loadState)

                // Retry in Failed preserves filterQuery.
                picker.updateFilter("keep-me")
                gates["/root"] = CompletableDeferred()
                picker.retry()
                assertEquals("keep-me", picker.state.value.filterQuery)
                assertEquals(5L, picker.state.value.loadState.requestId)
                runCurrent()
                gates.getValue("/root").complete(DirectoryListResult.Directories("/root", null, emptyList()))
                runCurrent()
                assertEquals("keep-me", picker.state.value.filterQuery)
                // Parent is null -> navigateUp is a no-op.
                val reqBeforeUp = picker.state.value.loadState.requestId
                picker.navigateUp()
                assertEquals(reqBeforeUp, picker.state.value.loadState.requestId)
            } finally {
                picker.close()
            }
        }
    }

    test("confirm works in Loading/Ready/Failed, deduplicates same stamp, and drops stale confirm after navigation") {
        runTest {
            val loadGate = CompletableDeferred<DirectoryListResult>()
            val validateGate1 = CompletableDeferred<DirectoryValidationResult>()
            val validateGate2 = CompletableDeferred<DirectoryValidationResult>()
            var validateCalls = 0
            val effects = mutableListOf<DirectoryPickerEffect>()
            val picker = createDirectoryPickerViewModel(
                "/initial",
                pickerDeps(
                    onLoad = { dir ->
                        if (dir == "/initial") loadGate.await()
                        else DirectoryListResult.Directories(dir, "/", emptyList())
                    },
                    onValidate = { dir ->
                        when (++validateCalls) {
                            1 -> validateGate1.await()
                            2 -> validateGate2.await()
                            else -> DirectoryValidationResult.Directory(dir)
                        }
                    },
                ),
                this,
            )
            val collector = backgroundScope.launch { picker.effects.collect { effects += it } }
            try {
                // Confirm while Loading: duplicate call deduplicated.
                picker.confirm()
                picker.confirm()
                runCurrent()
                assertEquals(1, validateCalls)

                // Navigate away before first confirm completes -> first confirm's result is discarded.
                picker.navigateTo("/other")
                runCurrent()
                validateGate1.complete(DirectoryValidationResult.Directory("/initial"))
                runCurrent()
                assertTrue(effects.isEmpty(), "Stale confirm after navigation must not emit DirectorySelected")

                // Confirm in Ready fails -> allows explicit retry confirm afterwards.
                picker.confirm()
                runCurrent()
                assertEquals(2, validateCalls)
                validateGate2.complete(DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory, "/"))
                runCurrent()
                assertIs<DirectoryPickerLoadState.Failed>(picker.state.value.loadState)
                assertTrue(effects.isEmpty())

                // Confirm again in Failed -> succeeds and emits DirectorySelected.
                picker.confirm()
                runCurrent()
                assertEquals(3, validateCalls)
                assertEquals<List<DirectoryPickerEffect>>(listOf(DirectoryPickerEffect.DirectorySelected("/other")), effects)
            } finally {
                collector.cancel()
                picker.close()
            }
        }
    }

    test("WorkspaceDirectoryViewModel chooseEnvironment and select enforce online, owner, error, and cancellation matrix") {
        runTest {
            val inventory = MutableStateFlow(
                listOf(
                    env("online-a", EnvironmentStatus.Online),
                    env("online-b", EnvironmentStatus.Online),
                    env("offline", EnvironmentStatus.Offline),
                    env("revoked", EnvironmentStatus.Revoked),
                ),
            )
            var failCreatePicker = false
            val createdPickers = mutableListOf<Pair<String, StubPicker>>()
            var selectAction: suspend (String, String) -> Unit = { _, _ -> }
            val vm = createWorkspaceDirectoryViewModel(
                initialEnvironmentId = "online-a",
                initialDirectory = "/repo",
                environments = inventory,
                canChangeEnvironment = true,
                createPicker = { path, envId ->
                    if (failCreatePicker) throw IllegalStateException("cannot browse", IllegalArgumentException("no remote home"))
                    StubPicker().also { createdPickers += "$envId:$path" to it }
                },
                onSelect = { envId, dir -> selectAction(envId, dir) },
            )
            try {
                val firstPicker = createdPickers.single().second
                // No-op environment transitions: same, offline, revoked, unknown.
                for (ignored in listOf("online-a", "offline", "revoked", "unknown")) {
                    vm.chooseEnvironment(ignored)
                    assertSame(firstPicker, vm.picker, "ignored=$ignored")
                    assertEquals(0, firstPicker.closes)
                }

                // createPicker throws -> retains previous picker and records error.
                failCreatePicker = true
                vm.chooseEnvironment("online-b")
                assertSame(firstPicker, vm.picker)
                assertTrue(vm.draft.value.error.orEmpty().startsWith("Could not browse environment online-b:"))
                assertTrue("Caused by:" in vm.draft.value.error.orEmpty() && "no remote home" in vm.draft.value.error.orEmpty())
                assertEquals(0, firstPicker.closes)

                // Valid switch clears error, requests "~" on target, closes previous picker.
                failCreatePicker = false
                vm.chooseEnvironment("online-b")
                val secondPicker = createdPickers.last().second
                assertEquals("online-b:~", createdPickers.last().first)
                assertEquals(1, firstPicker.closes)
                assertNull(vm.draft.value.error)

                // A callback from the retired picker must not dispatch a selection.
                selectAction = { _, _ -> error("Retired picker must not reach the select port") }
                assertFalse(vm.select(firstPicker, "/stale"))
                assertNull(vm.draft.value.error)

                // Target environment goes offline before select -> rejected with error, stays active.
                inventory.value = inventory.value.map {
                    if (it.environmentId.value == "online-b") it.copy(status = EnvironmentStatus.Offline) else it
                }
                assertFalse(vm.select(secondPicker, "/home/b"))
                assertEquals("Environment online-b is not online.", vm.draft.value.error)
                assertTrue(vm.isActive)

                // Bring back online; preserve the operation context even when the exception message is blank.
                inventory.value = inventory.value.map {
                    if (it.environmentId.value == "online-b") it.copy(status = EnvironmentStatus.Online) else it
                }
                selectAction = { _, _ -> throw IllegalStateException("   ") }
                assertFalse(vm.select(secondPicker, "/home/b"))
                assertTrue(vm.draft.value.error.orEmpty().startsWith("Could not change the working directory on online-b to /home/b:"))
                assertFalse(vm.draft.value.submitting)

                selectAction = { _, _ -> throw IllegalStateException("write failed", IllegalArgumentException("  permission denied  ")) }
                assertFalse(vm.select(secondPicker, "/home/b"))
                assertTrue("write failed" in vm.draft.value.error.orEmpty())
                assertTrue("  permission denied  " in vm.draft.value.error.orEmpty())

                // Cancellation propagates and resets submitting without closing.
                val cancelled = CancellationException("cancelled")
                selectAction = { _, _ -> throw cancelled }
                assertSame(cancelled, assertFailsWith<CancellationException> { vm.select(secondPicker, "/home/b") })
                assertTrue(vm.isActive)
                assertFalse(vm.draft.value.submitting)
                assertNull(vm.draft.value.error)

                // While submitting, chooseEnvironment and concurrent select are ignored.
                val gate = CompletableDeferred<Unit>()
                val selections = mutableListOf<Pair<String, String>>()
                selectAction = { e, d ->
                    selections += e to d
                    gate.await()
                }
                var firstResult: Boolean? = null
                val job = launch { firstResult = vm.select(secondPicker, "/final") }
                runCurrent()
                assertTrue(vm.draft.value.submitting)
                vm.chooseEnvironment("online-a")
                assertSame(secondPicker, vm.picker)
                assertFalse(vm.select(secondPicker, "/duplicate"))
                gate.complete(Unit)
                job.join()
                assertEquals(true, firstResult)
                assertEquals(listOf("online-b" to "/final"), selections)
                assertFalse(vm.isActive)
                assertEquals(1, secondPicker.closes)
            } finally {
                vm.close()
            }
        }
    }

    test("WorkspaceDirectoryViewModel allows empty non-cloud inventory when initialEnvironmentId is empty") {
        runTest {
            val selected = mutableListOf<Pair<String, String>>()
            val vm = createWorkspaceDirectoryViewModel(
                initialEnvironmentId = "",
                initialDirectory = "/local",
                environments = MutableStateFlow(emptyList()),
                canChangeEnvironment = true,
                createPicker = { _, _ -> StubPicker() },
                onSelect = { e, d -> selected += e to d },
            )
            try {
                assertTrue(vm.select(vm.picker, "/local/sub"))
                assertEquals(listOf("" to "/local/sub"), selected)
                assertFalse(vm.isActive)
            } finally {
                vm.close()
            }
        }
    }
}

private fun pickerDeps(
    onLoad: suspend (String) -> DirectoryListResult,
    onValidate: suspend (String) -> DirectoryValidationResult = { DirectoryValidationResult.Directory(it) },
): DirectoryPickerDependencies = object : DirectoryPickerDependencies {
    override val browser = object : DirectoryPickerBrowser {
        override suspend fun load(directory: String): DirectoryListResult = onLoad(directory)
        override suspend fun validate(directory: String): DirectoryValidationResult = onValidate(directory)
    }
}

private fun env(id: String, status: EnvironmentStatus) = EnvironmentDescriptor(
    environmentId = EnvironmentId(id),
    displayName = id,
    osPlatform = OsPlatform.Linux,
    hostname = id,
    capabilities = EnvironmentCapabilities(),
    status = status,
)

private class StubPicker : DirectoryPickerViewModel {
    override val state = MutableStateFlow(
        DirectoryPickerState(loadState = DirectoryPickerLoadState.Loading(1L, "/start")),
    )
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
