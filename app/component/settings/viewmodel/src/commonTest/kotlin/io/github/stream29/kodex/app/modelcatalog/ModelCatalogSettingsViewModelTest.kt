@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.modelcatalog

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ModelCatalogAttemptDiagnostic
import io.github.stream29.kodex.openai.ModelCatalogFailureReason
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val modelCatalogSettingsViewModelTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("loadStatus is read-only; refresh dispatches once while in flight and reconciles on disconnect without replay") {
        runTest {
            var statusCalls = 0
            var refreshCalls = 0
            var failuresReported = 0
            val gate = CompletableDeferred<ModelCatalogRefreshResult>()
            val initialStatus = ModelCatalogStatus(
                source = ModelCatalogSource.BuiltIn,
                modelCount = 12,
                lastAttempt = ModelCatalogAttemptDiagnostic(
                    attemptedAt = Instant.parse("2026-12-07T01:00:00Z"),
                    succeeded = false,
                    failureReason = ModelCatalogFailureReason.HttpStatus,
                    httpStatus = 503,
                ),
            )
            var currentStatus = initialStatus
            var statusFailure: Throwable? = null
            val vm = createModelCatalogSettingsViewModel(
                dependencies = object : ModelCatalogSettingsDependencies {
                    override suspend fun getStatus(): ModelCatalogStatus {
                        statusCalls++
                        statusFailure?.let { throw it }
                        return currentStatus
                    }

                    override suspend fun refresh(): ModelCatalogRefreshResult {
                        refreshCalls++
                        return if (refreshCalls == 1) gate.await() else error("Connection lost")
                    }

                    override fun reportFailure(failure: Throwable) {
                        failuresReported++
                    }

                    override fun dismissFailure() = Unit
                },
                ownerScope = backgroundScope,
            )
            try {
                // Opening settings page reads status only
                vm.loadStatus()
                runCurrent()
                assertEquals(1, statusCalls)
                assertEquals(0, refreshCalls)
                assertEquals(initialStatus, vm.state.value.status)

                // Clicking refresh twice while in-flight triggers only ONE refresh
                vm.refresh()
                vm.refresh()
                runCurrent()
                assertEquals(1, refreshCalls)
                assertTrue(vm.state.value.refreshing)
                assertFalse(vm.state.value.refreshEnabled)

                val remoteStatus = ModelCatalogStatus(
                    source = ModelCatalogSource.Remote,
                    modelCount = 12,
                    lastSucceededAt = Instant.parse("2026-12-07T01:05:00Z"),
                    lastAttempt = ModelCatalogAttemptDiagnostic(
                        attemptedAt = Instant.parse("2026-12-07T01:05:00Z"),
                        succeeded = true,
                    ),
                )
                currentStatus = remoteStatus
                gate.complete(ModelCatalogRefreshResult(ModelCatalogRefreshOutcome.Succeeded, remoteStatus))
                runCurrent()
                assertFalse(vm.state.value.refreshing)
                assertTrue(vm.state.value.refreshEnabled)
                assertEquals(remoteStatus, vm.state.value.status)
                assertEquals(ModelCatalogRefreshOutcome.Succeeded, vm.state.value.lastRefreshOutcome)

                // Disconnect on second refresh reconciles read-only status without replaying POST
                vm.refresh()
                runCurrent()
                assertEquals(2, refreshCalls)
                assertEquals(2, statusCalls)
                assertEquals(1, failuresReported)
                assertFalse(vm.state.value.refreshing)

                statusFailure = IllegalStateException("catalog response was interrupted")
                vm.loadStatus()
                runCurrent()
                assertEquals(remoteStatus, vm.state.value.status)
                assertFalse(vm.state.value.statusLoadFailed)
                assertContains(assertNotNull(vm.state.value.statusLoadDiagnostic), "catalog response was interrupted")
                vm.refresh()
                runCurrent()
                assertEquals(3, refreshCalls)
                assertEquals(4, statusCalls)
                assertEquals(2, failuresReported)
                assertContains(assertNotNull(vm.state.value.statusLoadDiagnostic), "catalog response was interrupted")
            } finally {
                vm.close()
            }
        }
    }
}
