package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentruntime.contract.AcpTurnDriver
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AgentStopEvent
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.KodexAgentState as AgentStateContract
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnControlEnvelope
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.ownedOpenAiModelCatalog
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecClient
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecOutput
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecProcessSession
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellSettings
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

val acpWatchdogRecoveryRuntimeTest by testSuite {
    test("graceful shutdown cancellation releases ACP lease for Watchdog recovery without committing TurnAborted") {
        runTest {
            val driverStarted = CompletableDeferred<Unit>()
            withAcpRecoveryRuntime(
                recoverInterruptedTurns = true,
                runTurnBlock = { state, _, _ ->
                    state.consumeSteer()
                    driverStarted.complete(Unit)
                    awaitCancellation()
                },
            ) {
                state.steer(listOf(StableUserMessage(listOf(ContentItem.InputText("Keep going")))))
                val turnJob = launch { runtime.resume() }
                driverStarted.await()

                // Graceful shutdown cancels the coroutine WITHOUT signaling TurnStore cancel.
                turnJob.cancelAndJoin()

                assertNull(turnStore.getTurnState(agentId))
                val expired = turnStore.claimExpiredWatchdog(limit = 8)
                assertEquals(listOf(agentId), expired.map { it.agentId })
                val commits = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All).map { it.commit }
                assertTrue(commits.none { it is StableTurnAborted })
            }
        }
    }

    test("recoverable ACP disconnect hands lease back to Watchdog via releaseTurnForRecovery without UnhandledError") {
        runTest {
            withAcpRecoveryRuntime(
                recoverInterruptedTurns = true,
                runTurnBlock = { state, _, _ ->
                    state.consumeSteer()
                    throw RecoverableTurnInterruptionException("ACP bridge disconnected mid-turn")
                },
            ) {
                val stopEvents = mutableListOf<AgentStopEvent>()
                val collector = launch { runtime.stopEvents.collect { stopEvents += it } }
                try {
                    state.steer(listOf(StableUserMessage(listOf(ContentItem.InputText("Disconnect mid-turn")))))
                    assertFailsWith<RecoverableTurnInterruptionException> {
                        runtime.resume()
                    }
                    assertNull(turnStore.getTurnState(agentId))
                    val expired = turnStore.claimExpiredWatchdog(limit = 8)
                    assertEquals(listOf(agentId), expired.map { it.agentId })
                    val commits = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All).map { it.commit }
                    assertTrue(commits.none { it is StableTurnAborted })
                    assertTrue(stopEvents.none { it is AgentStopEvent.UnhandledError })
                } finally {
                    collector.cancel()
                }
            }
        }
    }

    test("explicit user Stop commits TurnAborted(Cancelled) and retires ACP agent from Watchdog") {
        runTest {
            val driverStarted = CompletableDeferred<Unit>()
            withAcpRecoveryRuntime(
                recoverInterruptedTurns = true,
                runTurnBlock = { state, _, _ ->
                    state.consumeSteer()
                    driverStarted.complete(Unit)
                    awaitCancellation()
                },
            ) {
                state.steer(listOf(StableUserMessage(listOf(ContentItem.InputText("Cancel me")))))
                val turnJob = launch {
                    try {
                        runtime.resume()
                    } catch (_: CancellationException) {
                        // Expected on explicit Stop.
                    }
                }
                driverStarted.await()

                val activeTurnId = checkNotNull(runtime.acquiredTurnId(turnJob))
                assertTrue(turnStore.signalCancel(agentId, expectedTurnId = activeTurnId))
                turnJob.cancelAndJoin()

                assertNull(turnStore.getTurnState(agentId))
                val expired = turnStore.claimExpiredWatchdog(limit = 8)
                assertTrue(expired.isEmpty(), "Explicit Stop must retire the agent from Watchdog")
                val aborted = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.All)
                    .map { it.commit }
                    .filterIsInstance<StableTurnAborted>()
                    .single()
                assertEquals(TurnAbortReason.Cancelled, aborted.reason)
            }
        }
    }

    test("non-recoverable ACP failure retires lease without Watchdog recovery and reports UnhandledError") {
        runTest {
            withAcpRecoveryRuntime(
                recoverInterruptedTurns = true,
                runTurnBlock = { state, _, _ ->
                    state.consumeSteer()
                    throw IllegalStateException("Permanent ACP protocol error")
                },
            ) {
                var failureReported = false
                state.steer(listOf(StableUserMessage(listOf(ContentItem.InputText("Fail permanently")))))
                assertFailsWith<IllegalStateException> {
                    runtime.resumeWithFailureObservation(
                        onAccepted = null,
                        onFailureReported = { failureReported = true },
                    )
                }
                assertTrue(failureReported)
                assertNull(turnStore.getTurnState(agentId))
                val expired = turnStore.claimExpiredWatchdog(limit = 8)
                assertTrue(expired.isEmpty(), "Non-recoverable failure must not schedule Watchdog recovery")
            }
        }
    }
}

private class AcpRecoveryFixture(
    val agentId: AgentId,
    val storage: InMemoryKodexAgentStorage,
    val turnStore: InMemoryTurnStore,
    val state: AgentStateContract,
    val runtime: AgentRuntime,
)

private suspend fun CoroutineScope.withAcpRecoveryRuntime(
    recoverInterruptedTurns: Boolean,
    runTurnBlock: suspend (AgentStateContract, StateFlow<List<TurnControlEnvelope>>, Boolean) -> Unit,
    block: suspend AcpRecoveryFixture.() -> Unit,
) {
    val agentId = AgentId(48)
    val initialSettings = KodexAgentSettings(
        environmentId = "env-1",
        cwd = "/repo",
        runner = AgentRunnerSettings.Acp(clientConfigId = "agy-cfg", externalSessionId = "ext-1"),
    )
    val storage = InMemoryKodexAgentStorage(initialSettings, agentId = agentId)
    val turnStore = InMemoryTurnStore()
    val client = mockOpenAiClient {
        listModels { OpenAiResult.Success(ModelsResponse()) }
    }
    val modelCatalog = ownedOpenAiModelCatalog(client = client)
    val state = KodexAgentState(
        client = client,
        storage = storage,
        contextSettings = TestAgentContextSettings,
        turnStore = turnStore,
    )
    val dependencies = KodexAgentDependencies(
        client = client,
        modelCatalog = modelCatalog,
        contextSettings = TestAgentContextSettings,
        shellSettings = MutableStateFlow<ShellSettings>(object : ShellSettings {
            override val shell: Shell = Shell(ShellType.Sh, Path("/bin/sh"))
        }).asStateFlow(),
        turnStore = turnStore,
        toolSetFactory = { _, _, _, _ -> emptyList<io.github.stream29.kodex.tool.contract.Tool>() to NoopUnifiedExecClient() },
        acpDriverFactory = { _, _ -> ScriptedAcpTurnDriver(runTurnBlock) },
    )
    val runtime = state.buildMasterAgentRuntime(
        dependencies = dependencies,
        turnStore = turnStore,
        environmentId = "env-1",
        recoverInterruptedTurns = recoverInterruptedTurns,
    )
    try {
        AcpRecoveryFixture(agentId, storage, turnStore, state, runtime).block()
    } finally {
        state.coroutineContext.job.cancelAndJoin()
        dependencies.close()
        turnStore.close()
    }
}

private class ScriptedAcpTurnDriver(
    private val onRunTurn: suspend (AgentStateContract, StateFlow<List<TurnControlEnvelope>>, Boolean) -> Unit,
) : AcpTurnDriver {
    override val liveConfigOptions: StateFlow<List<AcpConfigOption>> = MutableStateFlow(emptyList())

    override suspend fun runTurn(
        state: AgentStateContract,
        leaseControls: StateFlow<List<TurnControlEnvelope>>,
        hadResumeControl: Boolean,
    ) = onRunTurn(state, leaseControls, hadResumeControl)

    override suspend fun compact(
        state: AgentStateContract,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int = state.latestIndex.value

    override suspend fun setConfigOption(
        state: AgentStateContract,
        configId: String,
        value: String,
    ): List<AcpConfigOption> = emptyList()

    override suspend fun produceHandoffSummary(state: AgentStateContract, snapshotIndex: Int): String = ""
    override suspend fun closeBridge() = Unit
    override suspend fun onEnvironmentDisconnected(environmentId: String, generation: Long) = Unit
    override fun close() = Unit
}

private class NoopUnifiedExecClient : UnifiedExecClient {
    override val activeSessions: StateFlow<Map<Int, UnifiedExecProcessSession>> = MutableStateFlow(emptyMap())
    override suspend fun execCommand(arguments: ExecCommandArguments): UnifiedExecOutput =
        error("Unused in ACP recovery runtime test")
    override fun close() = Unit
}
