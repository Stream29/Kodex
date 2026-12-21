package io.github.stream29.kodex.clientagent

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private const val TestDaemonToken = "kdx_test_token_123456789012345678901234567890123"
private const val TestDaemonProtocolVersion = "0.16.1-test"

private class RecordingClientAgentExecutor(
    private val onExecute: suspend (
        callId: ExecutionCallId,
        agentId: AgentId?,
        operation: EnvironmentOperation,
        injectedEnv: Map<String, String>,
    ) -> EnvironmentOperationResult,
) : ClientAgentExecutor {
    private val cancelMutex = Mutex()
    private val cancelledIds = mutableListOf<ExecutionCallId>()

    suspend fun cancelledCalls(): List<ExecutionCallId> = cancelMutex.withLock { cancelledIds.toList() }

    override suspend fun execute(
        callId: ExecutionCallId,
        agentId: AgentId?,
        operation: EnvironmentOperation,
        injectedEnv: Map<String, String>,
    ): EnvironmentOperationResult = onExecute(callId, agentId, operation, injectedEnv)

    override suspend fun cancelCall(callId: ExecutionCallId) {
        cancelMutex.withLock { cancelledIds += callId }
    }

    override suspend fun cleanupDisconnected() = Unit

    override fun close() = Unit
}

private suspend fun withTestDaemon(
    executor: ClientAgentExecutor,
    block: suspend (
        daemon: ClientAgentDaemon,
        callsScope: CoroutineScope,
        registry: ConnectionCallRegistry,
        sentFrames: suspend () -> List<EnvironmentControlFrame>,
        sendFrame: suspend (EnvironmentControlFrame) -> Unit,
    ) -> Unit,
) {
    val daemonParentScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val callsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val config = ClientAgentConfig(
        backendUrl = "https://kodex.example.com",
        token = TestDaemonToken,
        environmentId = EnvironmentId("env-daemon-cancel-test"),
        displayName = "Cancel Test Daemon",
        hostname = "daemon-test-host",
        osPlatform = OsPlatform.Linux,
    )
    val daemon = ClientAgentDaemon(
        parentScope = daemonParentScope,
        config = config,
        suppliedExecutor = executor,
        suppliedHttpClient = null,
        protocolVersion = TestDaemonProtocolVersion,
        createAutoUpdater = { null },
    )
    val registry = ConnectionCallRegistry()
    val sendMutex = Mutex()
    val frames = mutableListOf<EnvironmentControlFrame>()
    try {
        block(
            daemon,
            callsScope,
            registry,
            { sendMutex.withLock { frames.toList() } },
            { frame -> sendMutex.withLock { frames += frame } },
        )
    } finally {
        callsScope.cancel()
        daemon.shutdown("test-complete")
        daemonParentScope.cancel()
    }
}

val clientAgentDaemonCancelTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("backend CancelCall on CancellationException runs cleanup, clears registry, and sends no CallResult") {
        val generation = ConnectionGeneration(3L)
        val callId = ExecutionCallId("call-cancel-ce")
        val started = CompletableDeferred<Unit>()
        var callCount = 0
        val executor = RecordingClientAgentExecutor { id, _, _, _ ->
            callCount++
            if (id == callId && callCount == 1) {
                started.complete(Unit)
                awaitCancellation()
            } else {
                EnvironmentOperationResult.FileDeleted(existed = true)
            }
        }

        withTestDaemon(executor) { daemon, callsScope, registry, sentFrames, sendFrame ->
            val job = assertNotNull(
                daemon.handleDispatchCall(
                    frame = EnvironmentControlFrame.DispatchCall(
                        callId = callId,
                        generation = generation,
                        operation = EnvironmentOperation.DeleteFile("/tmp/demo"),
                    ),
                    activeGeneration = generation,
                    callsScope = callsScope,
                    registry = registry,
                    mcpHost = null,
                    sendFrame = sendFrame,
                ),
            )
            withTimeout(5_000L) { started.await() }
            assertNotNull(registry.findActive(callId))

            daemon.handleCancelCall(
                frame = EnvironmentControlFrame.CancelCall(
                    callId = callId,
                    generation = generation,
                    reason = "caller cancelled",
                ),
                activeGeneration = generation,
                registry = registry,
            )
            withTimeout(5_000L) { job.join() }

            assertTrue(sentFrames().isEmpty(), "Expected no CallResult after backend cancel, got: ${sentFrames()}")
            assertNull(registry.findActive(callId))
            assertTrue(
                executor.cancelledCalls().count { it == callId } >= 2,
                "Expected executor.cancelCall cleanup in both handleCancelCall and CancellationException handler",
            )

            // Registry cleanup allows reusing the same callId on a subsequent dispatch.
            val followUp = assertNotNull(
                daemon.handleDispatchCall(
                    frame = EnvironmentControlFrame.DispatchCall(
                        callId = callId,
                        generation = generation,
                        operation = EnvironmentOperation.DeleteFile("/tmp/demo"),
                    ),
                    activeGeneration = generation,
                    callsScope = callsScope,
                    registry = registry,
                    mcpHost = null,
                    sendFrame = sendFrame,
                ),
            )
            withTimeout(5_000L) { followUp.join() }
            assertEquals(
                listOf(
                    EnvironmentControlFrame.CallResult(
                        callId = callId,
                        generation = generation,
                        outcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.FileDeleted(existed = true)),
                    ),
                ),
                sentFrames(),
            )
        }
    }

    test("backend CancelCall racing with normal return sends neither Cancelled nor Succeeded and clears registry") {
        val generation = ConnectionGeneration(4L)
        val callId = ExecutionCallId("call-cancel-normal-return")
        val started = CompletableDeferred<Unit>()
        val allowReturn = CompletableDeferred<Unit>()
        val executor = RecordingClientAgentExecutor { _, _, _, _ ->
            started.complete(Unit)
            withContext(NonCancellable) {
                allowReturn.await()
            }
            EnvironmentOperationResult.SpawnTerminalStarted
        }

        withTestDaemon(executor) { daemon, callsScope, registry, sentFrames, sendFrame ->
            val job = assertNotNull(
                daemon.handleDispatchCall(
                    frame = EnvironmentControlFrame.DispatchCall(
                        callId = callId,
                        generation = generation,
                        operation = EnvironmentOperation.ProbeShells,
                    ),
                    activeGeneration = generation,
                    callsScope = callsScope,
                    registry = registry,
                    mcpHost = null,
                    sendFrame = sendFrame,
                ),
            )
            withTimeout(5_000L) { started.await() }

            daemon.handleCancelCall(
                frame = EnvironmentControlFrame.CancelCall(
                    callId = callId,
                    generation = generation,
                    reason = "cancelled just before completion",
                ),
                activeGeneration = generation,
                registry = registry,
            )
            allowReturn.complete(Unit)
            withTimeout(5_000L) { job.join() }

            assertTrue(sentFrames().isEmpty(), "Expected no CallResult when cancelledByBackend was observed on normal return, got: ${sentFrames()}")
            assertNull(registry.findActive(callId))
            assertEquals(listOf(callId), executor.cancelledCalls())
        }
    }

    test("non-backend CancellationException propagates upward without sending CallResult or invoking cancelCall") {
        val generation = ConnectionGeneration(5L)
        val internalCancelId = ExecutionCallId("call-non-backend-ce")
        val scopeCancelId = ExecutionCallId("call-session-close-ce")
        val scopeStarted = CompletableDeferred<Unit>()
        val executor = RecordingClientAgentExecutor { id, _, _, _ ->
            when (id) {
                internalCancelId -> throw CancellationException("internal non-backend cancellation")
                scopeCancelId -> {
                    scopeStarted.complete(Unit)
                    awaitCancellation()
                }
                else -> error("Unexpected callId $id")
            }
        }

        withTestDaemon(executor) { daemon, callsScope, registry, sentFrames, sendFrame ->
            // Case 1: execute throws CancellationException while cancelledByBackend == false.
            val internalJob = assertNotNull(
                daemon.handleDispatchCall(
                    frame = EnvironmentControlFrame.DispatchCall(
                        callId = internalCancelId,
                        generation = generation,
                        operation = EnvironmentOperation.ProbeShells,
                    ),
                    activeGeneration = generation,
                    callsScope = callsScope,
                    registry = registry,
                    mcpHost = null,
                    sendFrame = sendFrame,
                ),
            )
            val completionCause = CompletableDeferred<Throwable?>()
            internalJob.invokeOnCompletion { cause -> completionCause.complete(cause) }
            withTimeout(5_000L) { internalJob.join() }

            assertTrue(internalJob.isCancelled, "Non-backend CancellationException must propagate rather than completing normally")
            val cause = assertIs<CancellationException>(withTimeout(5_000L) { completionCause.await() })
            assertEquals("internal non-backend cancellation", cause.message)
            assertNull(registry.findActive(internalCancelId))

            // Case 2: session shutdown cancels callsScope directly (cancelledByBackend == false).
            val scopeJob = assertNotNull(
                daemon.handleDispatchCall(
                    frame = EnvironmentControlFrame.DispatchCall(
                        callId = scopeCancelId,
                        generation = generation,
                        operation = EnvironmentOperation.ProbeShells,
                    ),
                    activeGeneration = generation,
                    callsScope = callsScope,
                    registry = registry,
                    mcpHost = null,
                    sendFrame = sendFrame,
                ),
            )
            withTimeout(5_000L) { scopeStarted.await() }
            callsScope.cancel(CancellationException("session closed"))
            withTimeout(5_000L) { scopeJob.join() }

            assertTrue(scopeJob.isCancelled)
            assertNull(registry.findActive(scopeCancelId))
            assertTrue(sentFrames().isEmpty(), "Non-backend cancellations must not emit CallResult, got: ${sentFrames()}")
            assertTrue(executor.cancelledCalls().isEmpty(), "Non-backend cancellation must not invoke per-call cancelCall cleanup")
        }
    }

    test("uncancelled calls emit exactly one Succeeded or ToolError CallResult and ignore stale-generation CancelCall") {
        val generation = ConnectionGeneration(6L)
        val okId = ExecutionCallId("call-ok")
        val toolErrId = ExecutionCallId("call-tool-err")
        val genericErrId = ExecutionCallId("call-generic-err")
        val okStarted = CompletableDeferred<Unit>()
        val allowOkFinish = CompletableDeferred<Unit>()
        val executor = RecordingClientAgentExecutor { id, _, _, _ ->
            when (id) {
                okId -> {
                    okStarted.complete(Unit)
                    allowOkFinish.await()
                    EnvironmentOperationResult.FileDeleted(existed = false)
                }
                toolErrId -> throw ClientAgentToolException(
                    code = "PATCH_CONFLICT",
                    message = "conflict while using $TestDaemonToken",
                )
                genericErrId -> throw IllegalStateException("unexpected failure")
                else -> error("Unexpected callId $id")
            }
        }

        withTestDaemon(executor) { daemon, callsScope, registry, sentFrames, sendFrame ->
            val okJob = assertNotNull(
                daemon.handleDispatchCall(
                    frame = EnvironmentControlFrame.DispatchCall(
                        callId = okId,
                        generation = generation,
                        operation = EnvironmentOperation.DeleteFile("/tmp/ok"),
                    ),
                    activeGeneration = generation,
                    callsScope = callsScope,
                    registry = registry,
                    mcpHost = null,
                    sendFrame = sendFrame,
                ),
            )
            withTimeout(5_000L) { okStarted.await() }

            // Stale-generation CancelCall must not suppress the active call's Succeeded CallResult.
            daemon.handleCancelCall(
                frame = EnvironmentControlFrame.CancelCall(
                    callId = okId,
                    generation = ConnectionGeneration(5L),
                    reason = "stale generation cancel",
                ),
                activeGeneration = generation,
                registry = registry,
            )
            allowOkFinish.complete(Unit)
            withTimeout(5_000L) { okJob.join() }
            assertNull(registry.findActive(okId))

            val toolErrJob = assertNotNull(
                daemon.handleDispatchCall(
                    frame = EnvironmentControlFrame.DispatchCall(
                        callId = toolErrId,
                        generation = generation,
                        operation = EnvironmentOperation.ProbeShells,
                    ),
                    activeGeneration = generation,
                    callsScope = callsScope,
                    registry = registry,
                    mcpHost = null,
                    sendFrame = sendFrame,
                ),
            )
            withTimeout(5_000L) { toolErrJob.join() }
            assertNull(registry.findActive(toolErrId))

            val genericErrJob = assertNotNull(
                daemon.handleDispatchCall(
                    frame = EnvironmentControlFrame.DispatchCall(
                        callId = genericErrId,
                        generation = generation,
                        operation = EnvironmentOperation.ProbeShells,
                    ),
                    activeGeneration = generation,
                    callsScope = callsScope,
                    registry = registry,
                    mcpHost = null,
                    sendFrame = sendFrame,
                ),
            )
            withTimeout(5_000L) { genericErrJob.join() }
            assertNull(registry.findActive(genericErrId))

            val results = sentFrames().map { assertIs<EnvironmentControlFrame.CallResult>(it) }
            assertEquals(3, results.size)

            assertEquals(
                EnvironmentControlFrame.CallResult(
                    callId = okId,
                    generation = generation,
                    outcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.FileDeleted(existed = false)),
                ),
                results[0],
            )

            assertEquals(toolErrId, results[1].callId)
            assertEquals(generation, results[1].generation)
            val toolErr = assertIs<EnvironmentCallOutcome.ToolError>(results[1].outcome)
            assertEquals("PATCH_CONFLICT", toolErr.code)
            assertFalse(TestDaemonToken in toolErr.message, "ToolError message must redact daemon token")
            assertTrue("<redacted>" in toolErr.message, toolErr.message)

            assertEquals(genericErrId, results[2].callId)
            assertEquals(generation, results[2].generation)
            val genericErr = assertIs<EnvironmentCallOutcome.ToolError>(results[2].outcome)
            assertNull(genericErr.code)
            assertTrue("IllegalStateException: unexpected failure" in genericErr.message, genericErr.message)
        }
    }
}
