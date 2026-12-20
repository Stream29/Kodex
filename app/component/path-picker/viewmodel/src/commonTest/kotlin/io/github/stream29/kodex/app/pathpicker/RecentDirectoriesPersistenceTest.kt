package io.github.stream29.kodex.app.pathpicker

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.app.workingdirectory.createWorkspaceDirectoryViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import io.github.stream29.kodex.rpc.models.EnvironmentEntriesResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val recentDirectoriesPersistenceTest by testSuite {
    test("DirectoryPicker records only validated confirmed canonical dirs per environment, bounded to 10 newest-first") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val registry = createRecentDirectoriesRegistry()
            val validCanonical = (1..12).associate { idx -> "/raw/$idx" to "/canonical/dir-$idx" } +
                mapOf("~" to "/home/dev")
            val browser = FakeDirectoryBrowser(validCanonical)
            val picker = createDirectoryPickerViewModel(
                initialDirectory = "~",
                dependencies = object : DirectoryPickerDependencies {
                    override val browser: DirectoryPickerBrowser = browser
                },
                ownerScope = scope,
                environmentId = "env-1",
                recentDirectories = registry,
            )

            // Navigating, filtering, and failing validation must NEVER record anything.
            picker.navigateTo("/unvalidated/draft")
            picker.updateFilter("partial")
            delay(30)
            assertTrue(registry.recentFor("env-1").isEmpty())
            assertNull(registry.localPersistenceState.value)

            picker.navigateTo("/does/not/exist")
            picker.confirm()
            picker.state.first { it.loadState is DirectoryPickerLoadState.Failed }
            assertTrue(registry.recentFor("env-1").isEmpty())
            assertNull(registry.localPersistenceState.value)

            // Confirming ~ records canonical /home/dev, NOT literal ~.
            picker.navigateTo("~")
            picker.confirm()
            val selectedHome = picker.effects.first() as DirectoryPickerEffect.DirectorySelected
            assertEquals("/home/dev", selectedHome.directory)
            assertEquals(listOf("/home/dev"), registry.recentFor("env-1"))

            // Confirm 12 distinct directories -> bounded to 10 newest-first, dropping oldest.
            for (idx in 1..12) {
                picker.navigateTo("/raw/$idx")
                picker.confirm()
                val selected = picker.effects.first() as DirectoryPickerEffect.DirectorySelected
                assertEquals("/canonical/dir-$idx", selected.directory)
            }
            val expectedTen = (12 downTo 3).map { "/canonical/dir-$it" }
            assertEquals(expectedTen, registry.recentFor("env-1"))
            assertEquals(expectedTen, picker.state.value.recentDirectories)

            // Re-confirming an existing recent directory moves it to front without duplicates.
            picker.navigateTo("/raw/5")
            picker.confirm()
            picker.effects.first()
            val reordered = listOf("/canonical/dir-5") + expectedTen.filterNot { it == "/canonical/dir-5" }
            assertEquals(10, registry.recentFor("env-1").size)
            assertEquals(reordered, registry.recentFor("env-1"))
            assertEquals(mapOf("env-1" to reordered), registry.localPersistenceState.value)

            picker.close()
        } finally {
            scope.cancel()
            job.join()
        }
    }

    test("WorkspaceDirectoryViewModel surfaces restored recent dirs per environment, ignores failed commits, and guards late restore") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val registry = createRecentDirectoriesRegistry(
                initialByEnvironment = mapOf(
                    "env-1" to listOf("/repo/one", "/repo/two"),
                    "env-2" to listOf("/remote/alpha"),
                ),
            )
            assertNull(registry.localPersistenceState.value)

            val environments = MutableStateFlow(
                listOf(
                    EnvironmentDescriptor(EnvironmentId("env-1"), "Local", OsPlatform.Linux, "local", EnvironmentStatus.Online),
                    EnvironmentDescriptor(EnvironmentId("env-2"), "Remote", OsPlatform.Linux, "remote", EnvironmentStatus.Online),
                ),
            )
            var rejectCommit = true
            val browser = FakeDirectoryBrowser(
                mapOf(
                    "~" to "/home/user",
                    "/repo/one" to "/repo/one",
                    "/remote/beta" to "/remote/beta",
                ),
            )
            val workspace = createWorkspaceDirectoryViewModel(
                initialEnvironmentId = "env-1",
                initialDirectory = "/repo/one",
                environments = environments,
                canChangeEnvironment = true,
                createPicker = { path, envId ->
                    createDirectoryPickerViewModel(
                        initialDirectory = path,
                        dependencies = object : DirectoryPickerDependencies {
                            override val browser: DirectoryPickerBrowser = browser
                        },
                        ownerScope = scope,
                        environmentId = envId,
                        recentDirectories = registry,
                    )
                },
                recentDirectories = registry,
            ) { _, _ ->
                if (rejectCommit) error("Commit rejected")
            }

            assertEquals(listOf("/repo/one", "/repo/two"), workspace.draft.value.recentDirectories)
            assertEquals(listOf("/repo/one", "/repo/two"), workspace.picker.state.value.recentDirectories)

            // Switching environment surfaces that environment's restored recent dirs.
            workspace.chooseEnvironment("env-2")
            assertEquals("env-2", workspace.draft.value.environmentId)
            assertEquals(listOf("/remote/alpha"), workspace.draft.value.recentDirectories)
            assertEquals(listOf("/remote/alpha"), workspace.picker.state.value.recentDirectories)

            // Rejected commit must NOT record the directory.
            assertFalse(workspace.select(workspace.picker, "/remote/beta"))
            assertEquals(listOf("/remote/alpha"), registry.recentFor("env-2"))
            assertNull(registry.localPersistenceState.value)

            // Successful commit records /remote/beta at front for env-2 only.
            rejectCommit = false
            assertTrue(workspace.select(workspace.picker, "/remote/beta"))
            assertEquals(listOf("/remote/beta", "/remote/alpha"), registry.recentFor("env-2"))
            val persisted = assertNotNull(registry.localPersistenceState.value)
            assertEquals(setOf("env-2"), persisted.keys)

            // Late restore with onlyIfUntouched = true preserves user-confirmed env-2 while restoring untouched env-3.
            registry.restoreAll(
                mapOf(
                    "env-2" to listOf("/stale/dir"),
                    "env-3" to listOf("/fresh/env3"),
                ),
                onlyIfUntouched = true,
            )
            assertEquals(listOf("/remote/beta", "/remote/alpha"), registry.recentFor("env-2"))
            assertEquals(listOf("/fresh/env3"), registry.recentFor("env-3"))

            workspace.close()
        } finally {
            scope.cancel()
            job.join()
        }
    }

    test("isValidRecentDirectoryPath rejects blank, tilde, relative dots, NUL, and control chars") {
        assertFalse(isValidRecentDirectoryPath(""))
        assertFalse(isValidRecentDirectoryPath("   "))
        assertFalse(isValidRecentDirectoryPath("~"))
        assertFalse(isValidRecentDirectoryPath("."))
        assertFalse(isValidRecentDirectoryPath(".."))
        assertFalse(isValidRecentDirectoryPath("/bad\u0000path"))
        assertFalse(isValidRecentDirectoryPath("/bad\npath"))
        assertTrue(isValidRecentDirectoryPath("/valid/path"))
        assertTrue(isValidRecentDirectoryPath("C:\\Work\\Project"))
    }
}

private class FakeDirectoryBrowser(
    private val validCanonicalByRequest: Map<String, String>,
) : DirectoryPickerBrowser {
    override suspend fun validate(directory: String): DirectoryValidationResult {
        val canonical = validCanonicalByRequest[directory]
            ?: return DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory)
        return DirectoryValidationResult.Directory(canonical)
    }

    override suspend fun load(directory: String): EnvironmentEntriesResult {
        val canonical = validCanonicalByRequest[directory]
            ?: return DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory)
        return EnvironmentDirectoryPage(
            directory = canonical,
            parentPath = null,
            entries = emptyList(),
            truncated = false,
            totalCount = 0,
        )
    }
}
