package io.github.stream29.kodex.app.runtimeconfiguration

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
val runtimeConfigurationViewModelDispatchTest by testSuite {
    test("dispatches all four configuration selections once with lossless arguments and resume flag across select and submit") {
        val deps = RecordingDependencies(canApplyAndResume = true)
        val failures = mutableListOf<Throwable>()
        val vm = createRuntimeConfigurationViewModel(deps, testScope.backgroundScope) { failures += it }
        try {
            assertTrue(vm.canApplyAndResume)

            val cases = listOf(
                RuntimeMenuSelection.ResponsesModel(
                    providerId = "resp-primary",
                    model = OpenAiModelId("gpt-5.4"),
                    effort = ReasoningEffort.High,
                    tier = ServiceTier.Fast,
                ) to { resume: Boolean ->
                    RecordedCall.UpdateModel(
                        providerId = "resp-primary",
                        model = OpenAiModelId("gpt-5.4"),
                        effort = ReasoningEffort.High,
                        tier = ServiceTier.Fast,
                        resume = resume,
                    )
                },
                RuntimeMenuSelection.ResponsesModel(
                    providerId = null,
                    model = OpenAiModelId("gpt-5.4-mini"),
                    effort = ReasoningEffort.Low,
                    tier = ServiceTier.Default,
                ) to { resume: Boolean ->
                    RecordedCall.UpdateModel(
                        providerId = null,
                        model = OpenAiModelId("gpt-5.4-mini"),
                        effort = ReasoningEffort.Low,
                        tier = ServiceTier.Default,
                        resume = resume,
                    )
                },
                RuntimeMenuSelection.GeminiModel(
                    providerId = "gemini-main",
                    model = OpenAiModelId("gemini-2.5-pro"),
                ) to { resume: Boolean ->
                    RecordedCall.SelectGemini(
                        providerId = "gemini-main",
                        model = OpenAiModelId("gemini-2.5-pro"),
                        resume = resume,
                    )
                },
                RuntimeMenuSelection.AcpConfiguration(
                    clientConfigId = "acp-claude",
                    configOverrides = mapOf("mode" to "plan", "model" to "sonnet"),
                ) to { resume: Boolean ->
                    RecordedCall.SelectAcp(
                        clientConfigId = "acp-claude",
                        configOverrides = mapOf("mode" to "plan", "model" to "sonnet"),
                        resume = resume,
                    )
                },
                RuntimeMenuSelection.AcpOption(
                    configId = "mode",
                    value = "code",
                ) to { resume: Boolean ->
                    RecordedCall.ApplyAcpOption(
                        configId = "mode",
                        value = "code",
                        resume = resume,
                    )
                },
            )

            for ((selection, expectedCall) in cases) {
                deps.calls.clear()
                assertEquals(RuntimeConfigurationResult.Applied, vm.select(selection))
                assertEquals(listOf(expectedCall(false)), deps.calls)

                deps.calls.clear()
                vm.submit(selection, resume = false)
                testScope.runCurrent()
                assertEquals(listOf(expectedCall(false)), deps.calls)

                deps.calls.clear()
                vm.submit(selection, resume = true)
                testScope.runCurrent()
                assertEquals(listOf(expectedCall(true)), deps.calls)
            }

            deps.calls.clear()
            assertEquals(
                RuntimeConfigurationResult.Applied,
                vm.updateModelConfiguration("resp-direct", OpenAiModelId("gpt-5.4"), ReasoningEffort.Medium, ServiceTier.Flex),
            )
            assertEquals(
                listOf<RecordedCall>(
                    RecordedCall.UpdateModel(
                        providerId = "resp-direct",
                        model = OpenAiModelId("gpt-5.4"),
                        effort = ReasoningEffort.Medium,
                        tier = ServiceTier.Flex,
                        resume = false,
                    ),
                ),
                deps.calls,
            )

            deps.calls.clear()
            val unitResult: Unit = vm.updateAcpConfigOption("thinking", "enabled")
            assertEquals(Unit, unitResult)
            assertEquals(
                listOf<RecordedCall>(RecordedCall.ApplyAcpOption("thinking", "enabled", resume = false)),
                deps.calls,
            )
            assertTrue(failures.isEmpty())
        } finally {
            vm.close()
            testScope.runCurrent()
        }
    }

    test("rejects resume when canApplyAndResume is false across all selections including RetryAcpProbe without touching ports") {
        val deps = RecordingDependencies(canApplyAndResume = false)
        val failures = mutableListOf<Throwable>()
        val vm = createRuntimeConfigurationViewModel(deps, testScope.backgroundScope) { failures += it }
        try {
            assertFalse(vm.canApplyAndResume)

            val allSelections = listOf(
                RuntimeMenuSelection.ResponsesModel("resp-1", OpenAiModelId("gpt-5.4"), ReasoningEffort.Medium, ServiceTier.Default),
                RuntimeMenuSelection.GeminiModel("gemini-1", OpenAiModelId("gemini-2.5-pro")),
                RuntimeMenuSelection.AcpConfiguration("acp-1", mapOf("mode" to "auto")),
                RuntimeMenuSelection.AcpOption("mode", "plan"),
                RuntimeMenuSelection.RetryAcpProbe,
            )

            for (selection in allSelections) {
                failures.clear()
                deps.calls.clear()
                vm.submit(selection, resume = true)
                testScope.runCurrent()

                assertTrue(deps.calls.isEmpty(), "Expected no port or probe call for $selection")
                assertEquals(1, failures.size, "Expected single failure report for $selection")
                val failure = assertIs<UnsupportedOperationException>(failures.single())
                assertEquals("Continuing is not available for this configuration owner.", failure.message)
            }
        } finally {
            vm.close()
            testScope.runCurrent()
        }
    }

    test("enforces RetryAcpProbe resume prohibition and default unsupported behavior when canApplyAndResume is true") {
        val defaultDeps = MinimalBoundDependencies()
        val defaultFailures = mutableListOf<Throwable>()
        val defaultVm = createRuntimeConfigurationViewModel(defaultDeps, testScope.backgroundScope) { defaultFailures += it }
        try {
            defaultVm.submit(RuntimeMenuSelection.RetryAcpProbe, resume = true)
            testScope.runCurrent()
            assertEquals(1, defaultFailures.size)
            val resumeFailure = assertIs<IllegalStateException>(defaultFailures.single())
            assertEquals("Retrying a draft probe cannot resume an Agent.", resumeFailure.message)

            defaultFailures.clear()
            defaultVm.submit(RuntimeMenuSelection.RetryAcpProbe, resume = false)
            testScope.runCurrent()
            assertEquals(1, defaultFailures.size)
            val probeFailure = assertIs<UnsupportedOperationException>(defaultFailures.single())
            assertEquals("ACP probing is not bound to this owner.", probeFailure.message)

            defaultFailures.clear()
            val directProbeFailure = assertFailsWith<UnsupportedOperationException> {
                defaultVm.select(RuntimeMenuSelection.RetryAcpProbe)
            }
            assertEquals("ACP probing is not bound to this owner.", directProbeFailure.message)
            assertTrue(defaultFailures.isEmpty())

            assertFailsWith<UnsupportedOperationException> {
                defaultVm.select(RuntimeMenuSelection.AcpConfiguration("acp-1", emptyMap()))
            }
            assertFailsWith<UnsupportedOperationException> {
                defaultVm.select(RuntimeMenuSelection.GeminiModel("gem-1", OpenAiModelId("gemini-2.5-pro")))
            }
            assertTrue(defaultFailures.isEmpty())
        } finally {
            defaultVm.close()
            testScope.runCurrent()
        }

        // Even when retryAcpProbe is overridden, resume = true must fail before invoking it.
        val countingDeps = RecordingDependencies(canApplyAndResume = true)
        val countingFailures = mutableListOf<Throwable>()
        val countingVm = createRuntimeConfigurationViewModel(countingDeps, testScope.backgroundScope) { countingFailures += it }
        try {
            countingVm.submit(RuntimeMenuSelection.RetryAcpProbe, resume = true)
            testScope.runCurrent()

            assertTrue(countingDeps.calls.isEmpty())
            assertEquals(1, countingFailures.size)
            val failure = assertIs<IllegalStateException>(countingFailures.single())
            assertEquals("Retrying a draft probe cannot resume an Agent.", failure.message)
        } finally {
            countingVm.close()
            testScope.runCurrent()
        }
    }

    test("allows RetryAcpProbe on draft owners for select and non-resume submit") {
        val deps = RecordingDependencies(canApplyAndResume = false)
        val failures = mutableListOf<Throwable>()
        val vm = createRuntimeConfigurationViewModel(deps, testScope.backgroundScope) { failures += it }
        try {
            assertEquals(RuntimeConfigurationResult.Applied, vm.select(RuntimeMenuSelection.RetryAcpProbe))
            assertEquals(listOf<RecordedCall>(RecordedCall.RetryAcpProbe), deps.calls)

            deps.calls.clear()
            vm.submit(RuntimeMenuSelection.RetryAcpProbe, resume = false)
            testScope.runCurrent()
            assertEquals(listOf<RecordedCall>(RecordedCall.RetryAcpProbe), deps.calls)
            assertTrue(failures.isEmpty())
        } finally {
            vm.close()
            testScope.runCurrent()
        }
    }

    test("returns Rejected as data on direct APIs and reports Rejected or port failures via submit only while active") {
        val rejected = RuntimeConfigurationResult.Rejected(
            rejection = ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.AgentBusy),
            message = "The current turn is still running. Try again after it finishes.",
        )
        val deps = RecordingDependencies(canApplyAndResume = true, defaultResult = rejected)
        val failures = mutableListOf<Throwable>()
        val vm = createRuntimeConfigurationViewModel(deps, testScope.backgroundScope) { failures += it }
        try {
            val writeSelections = listOf(
                RuntimeMenuSelection.ResponsesModel("resp-1", OpenAiModelId("gpt-5.4"), ReasoningEffort.Medium, ServiceTier.Default),
                RuntimeMenuSelection.GeminiModel("gemini-1", OpenAiModelId("gemini-2.5-pro")),
                RuntimeMenuSelection.AcpConfiguration("acp-1", mapOf("mode" to "fast")),
                RuntimeMenuSelection.AcpOption("mode", "deep"),
            )

            for (selection in writeSelections) {
                assertEquals(rejected, vm.select(selection))
            }
            assertEquals(
                rejected,
                vm.updateModelConfiguration("resp-1", OpenAiModelId("gpt-5.4"), ReasoningEffort.Medium, ServiceTier.Default),
            )
            assertEquals(Unit, vm.updateAcpConfigOption("mode", "deep"))
            assertTrue(failures.isEmpty())

            for (resume in listOf(false, true)) {
                for (selection in writeSelections) {
                    failures.clear()
                    vm.submit(selection, resume = resume)
                    testScope.runCurrent()
                    assertEquals(1, failures.size)
                    val reported = assertIs<IllegalStateException>(failures.single())
                    assertEquals(rejected.message, reported.message)
                }
            }

            // Port throwing a non-cancellation exception propagates directly on select and reports on submit.
            deps.onSelectGemini = { _, _, _ -> throw IllegalStateException("stale owner") }
            failures.clear()
            val directError = assertFailsWith<IllegalStateException> {
                vm.select(RuntimeMenuSelection.GeminiModel("gemini-1", OpenAiModelId("gemini-2.5-pro")))
            }
            assertEquals("stale owner", directError.message)
            assertTrue(failures.isEmpty())

            vm.submit(RuntimeMenuSelection.GeminiModel("gemini-1", OpenAiModelId("gemini-2.5-pro")), resume = true)
            testScope.runCurrent()
            assertEquals(1, failures.size)
            val reportedError = assertIs<IllegalStateException>(failures.single())
            assertEquals("stale owner", reportedError.message)

            // Even if a port ignores cancellation and returns Rejected after close(), reportFailure is suppressed.
            failures.clear()
            val started = CompletableDeferred<Unit>()
            deps.onApplyAcpOption = { _, _, _ ->
                started.complete(Unit)
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    rejected
                }
            }
            vm.submit(RuntimeMenuSelection.AcpOption("mode", "deep"), resume = false)
            testScope.runCurrent()
            assertTrue(started.isCompleted)
            vm.close()
            testScope.runCurrent()
            assertTrue(failures.isEmpty())
        } finally {
            vm.close()
            testScope.runCurrent()
        }
    }

    test("isolates close from port calls and caller scope while preserving external CancellationException propagation") {
        // 1. After close(): select and updateModelConfiguration return Closed; updateAcpConfigOption and submit are no-ops.
        run {
            val deps = RecordingDependencies(canApplyAndResume = true)
            val failures = mutableListOf<Throwable>()
            val vm = createRuntimeConfigurationViewModel(deps, testScope.backgroundScope) { failures += it }
            vm.close()
            testScope.runCurrent()

            assertTrue(vm.state.value.closed)
            assertEquals(emptyList(), vm.controls.value)

            val allSelections = listOf(
                RuntimeMenuSelection.ResponsesModel("resp-1", OpenAiModelId("gpt-5.4"), ReasoningEffort.Medium, ServiceTier.Default),
                RuntimeMenuSelection.GeminiModel("gemini-1", OpenAiModelId("gemini-2.5-pro")),
                RuntimeMenuSelection.AcpConfiguration("acp-1", mapOf("mode" to "auto")),
                RuntimeMenuSelection.AcpOption("mode", "plan"),
                RuntimeMenuSelection.RetryAcpProbe,
            )
            for (selection in allSelections) {
                assertEquals(RuntimeConfigurationResult.Closed, vm.select(selection))
                vm.submit(selection, resume = false)
                vm.submit(selection, resume = true)
            }
            assertEquals(
                RuntimeConfigurationResult.Closed,
                vm.updateModelConfiguration("resp-1", OpenAiModelId("gpt-5.4"), ReasoningEffort.Medium, ServiceTier.Default),
            )
            assertEquals(Unit, vm.updateAcpConfigOption("mode", "plan"))
            testScope.runCurrent()

            assertTrue(deps.calls.isEmpty())
            assertTrue(failures.isEmpty())
        }

        // 2. In-flight select and submit cancelled by close() only cancel local waits and never reportFailure.
        run {
            val deps = RecordingDependencies(canApplyAndResume = true)
            val failures = mutableListOf<Throwable>()
            val vm = createRuntimeConfigurationViewModel(deps, testScope.backgroundScope) { failures += it }
            val selectStarted = CompletableDeferred<Unit>()
            val submitStarted = CompletableDeferred<Unit>()
            val submitCancelled = CompletableDeferred<Unit>()
            deps.onUpdateModel = { _, _, _, _, _ ->
                selectStarted.complete(Unit)
                awaitCancellation()
            }
            deps.onApplyAcpOption = { _, _, _ ->
                submitStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    submitCancelled.complete(Unit)
                }
            }

            var caughtByCaller: CancellationException? = null
            var callerActiveAfterCatch = false
            val caller = testScope.launch {
                try {
                    vm.select(
                        RuntimeMenuSelection.ResponsesModel(
                            "resp-1",
                            OpenAiModelId("gpt-5.4"),
                            ReasoningEffort.Medium,
                            ServiceTier.Default,
                        ),
                    )
                    error("Expected local wait cancellation on close()")
                } catch (cancelled: CancellationException) {
                    caughtByCaller = cancelled
                    callerActiveAfterCatch = currentCoroutineContext().isActive
                }
            }
            vm.submit(RuntimeMenuSelection.AcpOption("mode", "plan"), resume = true)
            testScope.runCurrent()
            assertTrue(selectStarted.isCompleted)
            assertTrue(submitStarted.isCompleted)
            assertFalse(caller.isCompleted)

            vm.close()
            testScope.runCurrent()

            assertTrue(caller.isCompleted)
            assertNotNull(caughtByCaller)
            assertTrue(callerActiveAfterCatch)
            assertTrue(submitCancelled.isCompleted)
            assertTrue(failures.isEmpty())
        }

        // 3. External cancellation propagates without reporting failure or closing the ViewModel.
        run {
            val deps = RecordingDependencies(canApplyAndResume = true)
            val failures = mutableListOf<Throwable>()
            val vm = createRuntimeConfigurationViewModel(deps, testScope.backgroundScope) { failures += it }
            try {
                val started = CompletableDeferred<Unit>()
                val portCancelled = CompletableDeferred<Unit>()
                deps.onSelectAcp = { _, _, _ ->
                    started.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        portCancelled.complete(Unit)
                    }
                }

                val caller = testScope.launch {
                    vm.select(RuntimeMenuSelection.AcpConfiguration("acp-1", mapOf("mode" to "fast")))
                }
                testScope.runCurrent()
                assertTrue(started.isCompleted)

                caller.cancel()
                testScope.runCurrent()
                assertTrue(portCancelled.isCompleted)
                assertTrue(caller.isCancelled)
                assertFalse(vm.state.value.closed)
                assertTrue(failures.isEmpty())

                // Direct CancellationException from a port propagates on select and is not reported on submit.
                deps.onSelectGemini = { _, _, _ -> throw CancellationException("caller aborted") }
                assertFailsWith<CancellationException> {
                    vm.select(RuntimeMenuSelection.GeminiModel("gemini-1", OpenAiModelId("gemini-2.5-pro")))
                }
                vm.submit(RuntimeMenuSelection.GeminiModel("gemini-1", OpenAiModelId("gemini-2.5-pro")), resume = true)
                testScope.runCurrent()
                assertFalse(vm.state.value.closed)
                assertTrue(failures.isEmpty())

                // ViewModel remains usable after external cancellations.
                deps.calls.clear()
                vm.submit(RuntimeMenuSelection.AcpOption("mode", "code"), resume = true)
                testScope.runCurrent()
                assertEquals(
                    listOf<RecordedCall>(RecordedCall.ApplyAcpOption("mode", "code", resume = true)),
                    deps.calls,
                )
                assertTrue(failures.isEmpty())
            } finally {
                vm.close()
                testScope.runCurrent()
            }
        }
    }
}

private sealed interface RecordedCall {
    data class UpdateModel(
        val providerId: String?,
        val model: OpenAiModelId,
        val effort: ReasoningEffort,
        val tier: ServiceTier,
        val resume: Boolean,
    ) : RecordedCall

    data class SelectAcp(
        val clientConfigId: String,
        val configOverrides: Map<String, String>,
        val resume: Boolean,
    ) : RecordedCall

    data class SelectGemini(
        val providerId: String,
        val model: OpenAiModelId,
        val resume: Boolean,
    ) : RecordedCall

    data class ApplyAcpOption(
        val configId: String,
        val value: String,
        val resume: Boolean,
    ) : RecordedCall

    data object RetryAcpProbe : RecordedCall
}

private class RecordingDependencies(
    override val canApplyAndResume: Boolean,
    private val defaultResult: RuntimeConfigurationResult = RuntimeConfigurationResult.Applied,
) : RuntimeConfigurationDependencies {
    override val runner: StateFlow<RuntimeRunnerConfiguration> = MutableStateFlow(
        RuntimeRunnerConfiguration.Responses(
            providerId = "resp-1",
            model = OpenAiModelId("gpt-5.4"),
            reasoning = ReasoningEffort.Medium,
            tier = ServiceTier.Default,
        ),
    )
    override val providerCatalog: StateFlow<List<ProviderCatalogEntry>> = MutableStateFlow(emptyList())

    val calls = mutableListOf<RecordedCall>()

    var onUpdateModel: (suspend (String?, OpenAiModelId, ReasoningEffort, ServiceTier, Boolean) -> RuntimeConfigurationResult)? = null
    var onSelectAcp: (suspend (String, Map<String, String>, Boolean) -> RuntimeConfigurationResult)? = null
    var onSelectGemini: (suspend (String, OpenAiModelId, Boolean) -> RuntimeConfigurationResult)? = null
    var onApplyAcpOption: (suspend (String, String, Boolean) -> RuntimeConfigurationResult)? = null

    override suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        effort: ReasoningEffort,
        tier: ServiceTier,
        resume: Boolean,
    ): RuntimeConfigurationResult {
        calls += RecordedCall.UpdateModel(providerId, model, effort, tier, resume)
        return onUpdateModel?.invoke(providerId, model, effort, tier, resume) ?: defaultResult
    }

    override suspend fun selectAcpConfiguration(
        clientConfigId: String,
        configOverrides: Map<String, String>,
        resume: Boolean,
    ): RuntimeConfigurationResult {
        calls += RecordedCall.SelectAcp(clientConfigId, configOverrides, resume)
        return onSelectAcp?.invoke(clientConfigId, configOverrides, resume) ?: defaultResult
    }

    override suspend fun selectGeminiConfiguration(
        providerId: String,
        model: OpenAiModelId,
        resume: Boolean,
    ): RuntimeConfigurationResult {
        calls += RecordedCall.SelectGemini(providerId, model, resume)
        return onSelectGemini?.invoke(providerId, model, resume) ?: defaultResult
    }

    override suspend fun applyAcpConfigOption(
        configId: String,
        value: String,
        resume: Boolean,
    ): RuntimeConfigurationResult {
        calls += RecordedCall.ApplyAcpOption(configId, value, resume)
        return onApplyAcpOption?.invoke(configId, value, resume) ?: defaultResult
    }

    override fun retryAcpProbe() {
        calls += RecordedCall.RetryAcpProbe
    }
}

private class MinimalBoundDependencies : RuntimeConfigurationDependencies {
    override val runner: StateFlow<RuntimeRunnerConfiguration> =
        MutableStateFlow(RuntimeRunnerConfiguration.Unselected("env-1"))
    override val providerCatalog: StateFlow<List<ProviderCatalogEntry>> = MutableStateFlow(emptyList())
    override val canApplyAndResume: Boolean = true

    override suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        effort: ReasoningEffort,
        tier: ServiceTier,
        resume: Boolean,
    ): RuntimeConfigurationResult = RuntimeConfigurationResult.Applied

    override suspend fun applyAcpConfigOption(
        configId: String,
        value: String,
        resume: Boolean,
    ): RuntimeConfigurationResult = RuntimeConfigurationResult.Applied
}
