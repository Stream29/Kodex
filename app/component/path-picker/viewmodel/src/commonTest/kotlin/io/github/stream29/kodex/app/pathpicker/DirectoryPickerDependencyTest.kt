@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.pathpicker

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.rpc.models.BackendChildDirectory
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

val directoryPickerDependencyTest by testSuite {
    test("names and parent targets come from directory metadata rather than frontend path syntax") {
        runTest {
            val directory = "/opaque"
            val child = "/entry-token"
            val parent = "/parent-token"
            val requests = mutableListOf<String>()
            val dependencies = object : DirectoryPickerDependencies {
                override val browser = object : DirectoryPickerBrowser {
                    override suspend fun load(directory: String): DirectoryListResult {
                        requests += directory
                        return if (directory == parent) {
                            DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentOffline, child)
                        } else {
                            DirectoryListResult.Directories(
                                directory, parent, listOf(BackendChildDirectory(child, "Display name")),
                            )
                        }
                    }
                    override suspend fun validate(directory: String): DirectoryValidationResult =
                        DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory, child)
                }
            }
            val picker = createDirectoryPickerViewModel(directory, dependencies, this)
            try {
                runCurrent()
                picker.updateFilter("DISPLAY")
                assertEquals(listOf(child), picker.state.value.visibleChildren)
                picker.updateFilter("entry-token")
                assertTrue(picker.state.value.visibleChildren.isEmpty())
                picker.navigateUp()
                runCurrent()
                assertEquals(listOf(directory, parent), requests)
                assertEquals(child, picker.state.value.parentDirectory)
                assertEquals(
                    DirectoryPickerFailure.FileSystem("The selected daemon is offline."),
                    assertIs<DirectoryPickerLoadState.Failed>(picker.state.value.loadState).failure,
                )
                picker.confirm()
                runCurrent()
                assertEquals(child, picker.state.value.parentDirectory)
                assertEquals(
                    DirectoryPickerFailure.NotDirectory(parent),
                    assertIs<DirectoryPickerLoadState.Failed>(picker.state.value.loadState).failure,
                )
                picker.navigateUp()
                runCurrent()
                assertEquals(listOf(directory, parent, child), requests)
            } finally { picker.close() }
        }
    }

    test("declared dependency alone supports loading retry filtering and confirmation") {
        runTest {
            val directory = "/picker"
            val child = "/picker/Alpha"
            var loads = 0
            var validations = 0
            val dependencies = object : DirectoryPickerDependencies {
                override val browser = object : DirectoryPickerBrowser {
                    override suspend fun load(directory: String): DirectoryListResult {
                        loads++
                        return if (loads == 1) {
                            DirectoryListResult.Failure(DirectoryQueryFailure.NotDirectory)
                        } else {
                            DirectoryListResult.Directories(directory, null, listOf(BackendChildDirectory(child, "Alpha")))
                        }
                    }

                    override suspend fun validate(directory: String): DirectoryValidationResult {
                        validations++
                        return DirectoryValidationResult.Directory(directory)
                    }
                }
            }
            val picker = createDirectoryPickerViewModel(directory, dependencies, this)
            try {
                assertIs<DirectoryPickerLoadState.Loading>(picker.state.value.loadState)
                runCurrent()
                assertIs<DirectoryPickerLoadState.Failed>(picker.state.value.loadState)
                picker.updateFilter("AL")
                picker.retry()
                runCurrent()
                assertEquals("AL", picker.state.value.filterQuery)
                assertEquals(listOf(child), picker.state.value.visibleChildren)
                picker.retry()
                runCurrent()
                assertEquals(2, loads)
                picker.confirm()
                picker.confirm()
                runCurrent()
                assertEquals(1, validations)
                assertEquals(
                    DirectoryPickerEffect.DirectorySelected(directory),
                    picker.effects.first(),
                )
            } finally {
                picker.close()
            }
        }
    }

    test("close cancels child work and later interactions do not change state") {
        runTest {
            val started = CompletableDeferred<Unit>()
            val pending = CompletableDeferred<DirectoryListResult>()
            var cancelled = false
            val dependencies = object : DirectoryPickerDependencies {
                override val browser = object : DirectoryPickerBrowser {
                    override suspend fun load(directory: String): DirectoryListResult {
                        started.complete(Unit)
                        return try {
                            pending.await()
                        } finally {
                            cancelled = true
                        }
                    }

                    override suspend fun validate(directory: String) =
                        DirectoryValidationResult.Directory(directory)
                }
            }
            val picker = createDirectoryPickerViewModel("/picker", dependencies, this)
            runCurrent()
            started.await()
            val before = picker.state.value
            picker.close()
            picker.close()
            picker.navigateTo("/other")
            picker.navigateUp()
            picker.updateFilter("ignored")
            picker.retry()
            picker.confirm()
            runCurrent()
            assertTrue(cancelled)
            assertEquals(before, picker.state.value)
        }
    }

    test("transport and unrepresentable backend paths become recoverable failures") {
        runTest {
            val cause = IllegalStateException("daemon read failed", IllegalArgumentException("permission denied"))
            val transportFailure = BusinessCallException(BusinessCallFailure.Transient, cause = cause)
            var loads = 0
            val dependencies = object : DirectoryPickerDependencies {
                override val browser = object : DirectoryPickerBrowser {
                    override suspend fun load(directory: String): DirectoryListResult = when (++loads) {
                        1 -> throw transportFailure
                        2 -> DirectoryListResult.Directories(directory, null, listOf(BackendChildDirectory("", "Invalid")))
                        else -> DirectoryListResult.Directories(directory, null, emptyList())
                    }

                    override suspend fun validate(directory: String): DirectoryValidationResult =
                        DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory, "\u0000")
                }
            }
            val picker = createDirectoryPickerViewModel("/picker", dependencies, this, environmentId = "raw-daemon-id")
            try {
                runCurrent()
                assertEquals(
                    DirectoryPickerFailure.FileSystem(
                        "Directory service request failed on raw-daemon-id: $transportFailure\nCaused by: $cause\nCaused by: ${cause.cause}",
                    ),
                    assertIs<DirectoryPickerLoadState.Failed>(picker.state.value.loadState).failure,
                )
                picker.retry()
                runCurrent()
                val unsupported = assertIs<DirectoryPickerLoadState.Failed>(picker.state.value.loadState).failure
                assertEquals(
                    DirectoryPickerFailure.FileSystem("Backend path spelling cannot be represented by this frontend."),
                    unsupported,
                )
                picker.retry()
                runCurrent()
                assertIs<DirectoryPickerLoadState.Ready>(picker.state.value.loadState)
                picker.confirm()
                runCurrent()
                val failed = assertIs<DirectoryPickerLoadState.Failed>(picker.state.value.loadState)
                assertEquals(unsupported, failed.failure)
                assertNull(failed.parentDirectory)
            } finally {
                picker.close()
            }
        }
    }
}
