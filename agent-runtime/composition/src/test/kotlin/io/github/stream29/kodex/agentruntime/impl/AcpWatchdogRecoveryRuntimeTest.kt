package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AgentStopEvent
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.KodexAgentState as AgentStateContract
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.StreamingTurnScope
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.commitControlEffect
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.StorageOwnerMismatchException
import io.github.stream29.kodex.agentstate.contract.installControlOwner
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.ControlRejection
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.StopInputPolicy
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.ownedOpenAiModelCatalog
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecClient
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecOutput
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecProcessSession
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellSettings
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertSame

@OptIn(ExperimentalCoroutinesApi::class)
val acpWatchdogRecoveryRuntimeTest by testSuite {
    for (reason in ResumeReason.entries) {
        test("queued $reason reaches both the ACP provider turn and its sampling host") {
            runTest {
                val observed = mutableListOf<Pair<ResumeReason?, ResumeReason?>>()
                withAcpRecoveryRuntime(
                    recoverInterruptedTurns = true,
                    runTurnBlock = { host, turn ->
                        assertTrue(turn.inputs.isEmpty())
                        observed += turn.resumeReason to host.resumeReason
                        RequestFinish.Finish
                    },
                ) {
                    val index = state.modify { it.commit(userInput("Already durable")) }
                    val epoch = storage.currentFrontier().epoch
                    turnStore.submitControl(agentId, TurnControl.Resume(
                        "resume", epoch,
                        interruptedAtIndex = index.takeIf { reason == ResumeReason.RecoveryAfterDisconnect },
                        reason = reason,
                    ))
                    runtime.drainControls()
                    assertIs<ControlResult.Applied>(storage.getControlResult("resume"))
                    assertEquals(listOf<Pair<ResumeReason?, ResumeReason?>>(reason to reason), observed)
                }
            }
        }
    }

    for (ask in listOf(false, true)) {
        test("idle reconfiguration ${if (ask) "inherits an unanswered ask" else "clears a parked await"} without sampling") {
            runTest {
                withAcpRecoveryRuntime(recoverInterruptedTurns = true, settings = testResponsesSettings()) {
                    state.modify { it.commit(userInput("Already durable")) }
                    val unanswered = if (ask) {
                        listOf(state.createAskUser(
                            RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Choice", "Which one?"))),
                            AskUserDeliveryMode.SteerTurn,
                        ))
                    } else {
                        state.modify { it.commit(UnstableSnapshot(listOf(PendingAwait(
                            "parked", arguments = AwaitEventArguments(listOf(AwaitEventInput.UserMessage), name = "Wait"),
                        )))) }
                        emptyList()
                    }
                    val before = storage.currentFrontier()
                    installModelExecutor()
                    turnStore.submitControl(agentId, TurnControl.ReconfigureExecution(
                        "parked-change", before.epoch, ExecutionConfigurationIntent.Patch.Model(OpenAiModelId("new-model")),
                    ))
                    runtime.drainControls()
                    val applied = assertIs<ControlResult.Applied>(storage.getControlResult("parked-change"))
                    assertEquals(before.epoch, storage.currentFrontier().epoch)
                    assertEquals(before.latestIndex + (if (ask) 1 else 2), applied.commitIndex)
                    assertTrue(storage.getUnstableAtOrNull(applied.commitIndex).orEmpty().isEmpty())
                    assertEquals(unanswered, storage.getAskUsersAt(applied.commitIndex))
                }
            }
        }
    }

    test("Steer A, switch B, and Steer C settle in queue order across providers on one lease") {
        runTest {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val attempts = mutableListOf<Pair<AgentProviderConfig, ProviderTurn>>()
            withAcpRecoveryRuntime(
                recoverInterruptedTurns = true,
                useScriptedResponses = true,
                runTurnBlock = { host, turn ->
                    attempts += host.storage.getSettingsAt(host.storage.latestIndex()).runner.providerConfig to turn
                    host.withStreamingTurn {
                        if (attempts.size == 1) {
                            started.complete(Unit)
                            release.await()
                            assertFalse(host.hasValidLeadingSteer(), "Configuration blocks the steer behind it")
                        }
                    }
                    RequestFinish.Finish
                },
            ) {
                val original = storage.getSettingsAt(storage.latestIndex())
                val leaseId = CompletableDeferred<String>()
                installModelExecutor { assertEquals(leaseId.await(), turnStore.getTurnState(agentId)?.turnId) }
                val epoch = storage.currentFrontier().epoch
                val a = TurnControl.Steer("A", epoch, listOf(StableUserMessage(listOf(ContentItem.InputText("a")))))
                val b = TurnControl.ReconfigureExecution("B", epoch, ExecutionConfigurationIntent.Patch.Model(OpenAiModelId("new-model")))
                val c = TurnControl.Steer("C", epoch, listOf(StableUserMessage(listOf(ContentItem.InputText("c")))))
                turnStore.submitControl(agentId, a)
                val job = launch { runtime.drainControls() }
                started.await()
                leaseId.complete(checkNotNull(runtime.acquiredTurnId(job)))
                turnStore.submitControl(agentId, b)
                turnStore.submitControl(agentId, c)
                assertNull(storage.getControlResult("B"), "Switch cannot run until the stream releases its scope")
                assertNull(storage.getControlResult("C"))
                release.complete(Unit)
                job.join()
                assertEquals(listOf(original.runner.providerConfig, AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("new-model"))),
                    attempts.map { it.first })
                assertEquals(listOf(a.events, c.events), attempts.map { it.second.inputs })
                assertEquals(0, attempts.first().second.beforeInputsIndex)
                val receipts = listOf("A", "B", "C").map { assertIs<ControlResult.Applied>(storage.getControlResult(it)) }
                assertTrue(receipts.zipWithNext().all { (previous, next) -> previous.commitIndex < next.commitIndex })
                assertTrue(turnStore.listControls(agentId).isEmpty())
            }
        }
    }

    for (kind in listOf("user", "schedule", "subagent", "terminal", "ask answer")) {
        test("$kind steer preempts a stream and is delivered on the same lease") {
            runTest {
                val first = CompletableDeferred<ProviderHost>()
                val attempts = mutableListOf<ProviderTurn>()
                withAcpRecoveryRuntime(
                    recoverInterruptedTurns = true,
                    runTurnBlock = { host, turn ->
                        attempts += turn
                        if (attempts.size == 1) {
                            host.withStreamingTurn {
                                first.complete(host)
                                host.observeLeadingSteer().first()
                            }
                            RequestFinish.Continue
                        } else {
                            assertSame(first.await(), host)
                            RequestFinish.Finish
                        }
                    },
                ) {
                    state.steer(listOf(userInput("Start")))
                    val job = launch { runtime.drainControls() }
                    val host = first.await()
                    assertFalse(host.hasValidLeadingSteer())
                    val event: AgentCommit.Steerable = when (kind) {
                        "user" -> userInput("Follow up")
                        "schedule" -> StableScheduleEvent(1, "Follow up")
                        "subagent" -> StableSubagentCompletedEvent(AgentId(49))
                        "terminal" -> StableTerminalExitedEvent(1, "Build", "build", 0)
                        else -> {
                            val args = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Choice", "Which one?")))
                            val ask = host.createAskUser(args, AskUserDeliveryMode.SteerTurn)
                            val answer = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("yes"))))
                            runtime.submitAskUserAnswer(ask.askId, answer)
                            StableAskUserEvent(ask.askId, args, answer)
                        }
                    }
                    if (event !is StableAskUserEvent) state.steer(listOf(event))
                    job.join()
                    assertEquals(2, attempts.size)
                    assertEquals(listOf(event), attempts.last().inputs)
                    assertTrue(turnStore.listControls(agentId).isEmpty())
                }
            }
        }
    }

    test("the shared steer observation sees only a valid live head, including on collection") {
        runTest {
            val inFlight = CompletableDeferred<ProviderHost>()
            val checksComplete = CompletableDeferred<Unit>()
            withAcpRecoveryRuntime(
                recoverInterruptedTurns = true,
                runTurnBlock = { host, _ ->
                    inFlight.complete(host)
                    checksComplete.await()
                    RequestFinish.Finish
                },
            ) {
                val epoch = storage.currentFrontier().epoch
                val first = TurnControl.Steer("initial", epoch, listOf(userInput("Start")))
                turnStore.submitControl(agentId, first)
                val job = launch { runtime.drainControls() }
                val host = inFlight.await()
                val later = TurnControl.Steer("later", events = listOf(StableScheduleEvent(1, "Work")))
                turnStore.submitControl(agentId, TurnControl.Steer("stale", epoch + 1, listOf(userInput("Stale"))))
                turnStore.submitControl(agentId, later)
                assertFalse(host.hasValidLeadingSteer())
                val observer = backgroundScope.async { host.observeLeadingSteer().first() }
                runCurrent()
                assertFalse(observer.isCompleted)
                observer.cancelAndJoin()
                turnStore.clearControls(agentId)
                // Simulate the durable receipt having committed before queue acknowledgment.
                val settled = first.copy(commandId = "settled")
                storage.commitIfAt(storage.currentFrontier(), storage.currentOwnerFence(), settled, emptyList())
                turnStore.submitControl(agentId, settled)
                turnStore.submitControl(agentId, later)
                assertFalse(host.hasValidLeadingSteer())
                turnStore.clearControls(agentId)
                turnStore.submitControl(agentId, later)
                host.observeLeadingSteer().first()
                turnStore.clearControls(agentId)
                checksComplete.complete(Unit)
                job.join()
            }
        }
    }

    test("streaming callbacks use the captured owner and reject writes after ownership or scope ends") {
        runTest {
            val activeScope = CompletableDeferred<StreamingTurnScope>()
            val leaveScope = CompletableDeferred<Unit>()
            val scopeEnded = CompletableDeferred<Unit>()
            val finishRequest = CompletableDeferred<Unit>()
            withAcpRecoveryRuntime(
                recoverInterruptedTurns = true,
                runTurnBlock = { host, _ ->
                    host.withStreamingTurn {
                        activeScope.complete(this)
                        leaveScope.await()
                    }
                    scopeEnded.complete(Unit)
                    finishRequest.await()
                    RequestFinish.Finish
                },
            ) {
                state.steer(listOf(userInput("Start")))
                val job = launch { runtime.drainControls() }
                val stream = activeScope.await()
                val before = storage.latestIndex()
                // This caller's coroutine does not carry the runtime's owner context.
                assertEquals(before + 1, stream.commitInFlight(listOf(userInput("Callback"))))
                val owner = storage.currentOwnerFence()
                storage.compareAndSetOwnerFence(owner, TurnLeaseId("replacement"))
                assertFailsWith<StorageOwnerMismatchException> {
                    stream.updateSettingsInFlight { it.copy(instructions = "Stale update") }
                }
                leaveScope.complete(Unit)
                scopeEnded.await()
                assertFailsWith<IllegalStateException> { stream.commitInFlight(listOf(userInput("Late callback"))) }
                finishRequest.complete(Unit)
                job.join()
                assertEquals(before + 1, storage.latestIndex())
            }
        }
    }

    test("live configuration options follow provider lifecycle") {
        runTest {
            val options = MutableStateFlow(listOf(AcpConfigOption("model", "Model", currentValue = "first")))
            var closed = 0
            withAcpRecoveryRuntime(recoverInterruptedTurns = true, liveOptions = options, onClosed = { closed++ }) {
                assertEquals(options.value, runtime.acpConfigOptions.first { it.isNotEmpty() })
                options.value = options.value.map { it.copy(currentValue = "second") }
                assertEquals(options.value, runtime.acpConfigOptions.first { it.singleOrNull()?.currentValue == "second" })
                runtime.closeAcpBridge()
                assertEquals(emptyList(), runtime.acpConfigOptions.first { it.isEmpty() })
                assertEquals(1, closed)
            }
            assertEquals(1, closed)
        }
    }

    test("idle configuration and compact settle without ordinary sampling") {
        runTest {
            withAcpRecoveryRuntime(
                recoverInterruptedTurns = true,
                settings = testResponsesSettings(),
            ) {
                installModelExecutor()
                state.modify { it.commit(StableUserMessage(listOf(ContentItem.InputText("history")))) }
                val epoch = storage.currentFrontier().epoch
                turnStore.submitControl(agentId, TurnControl.ReconfigureExecution("config", epoch,
                    ExecutionConfigurationIntent.Patch.Model(OpenAiModelId("new-model"))))
                turnStore.submitControl(agentId, TurnControl.Compact("compact", epoch))
                runtime.drainControls()
                assertIs<ControlResult.Applied>(storage.getControlResult("config"))
                assertIs<ControlResult.Applied>(storage.getControlResult("compact"))
                assertTrue(turnStore.listControls(agentId).isEmpty())
            }
        }
    }

    test("receipt recovery skips an already applied command and Revert rejects subsequent old epoch work") {
        runTest {
            withAcpRecoveryRuntime(
                recoverInterruptedTurns = true,
                settings = testResponsesSettings(),
            ) {
                val epoch = storage.currentFrontier().epoch
                val command = TurnControl.Compact("committed", epoch)
                turnStore.submitControl(agentId, command)
                val lease = TurnLeaseId("crashed-owner")
                turnStore.startTurn(agentId, lease.value)
                val fence = state.installControlOwner(lease)
                storage.commitIfAt(storage.currentFrontier(), fence, command, emptyList())
                turnStore.releaseAndWake(agentId, lease)
                state.modify { it.commit(StableUserMessage(listOf(ContentItem.InputText("history")))) }
                turnStore.submitControl(agentId, TurnControl.Revert("revert", epoch, 1))
                turnStore.submitControl(agentId, TurnControl.Resume("stale", epoch))
                runtime.drainControls()
                assertIs<ControlResult.Applied>(storage.getControlResult("committed"))
                assertIs<ControlResult.Applied>(storage.getControlResult("revert"))
                assertEquals(ControlRejection.StaleEpoch,
                    assertIs<ControlResult.Rejected>(storage.getControlResult("stale")).reason)
                assertTrue(turnStore.listControls(agentId).isEmpty())
            }
        }
    }

    test("graceful shutdown cancellation releases ACP lease for Watchdog recovery without committing TurnAborted") {
        runTest {
            val driverStarted = CompletableDeferred<Unit>()
            withAcpRecoveryRuntime(
                recoverInterruptedTurns = true,
                runTurnBlock = { _, turn ->
                    assertEquals(1, turn.inputs.size)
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
            val disconnected = CompletableDeferred<Pair<String, Long>>()
            withAcpRecoveryRuntime(
                recoverInterruptedTurns = true,
                onDisconnected = { id, generation -> disconnected.complete(id to generation) },
                runTurnBlock = { _, turn ->
                    assertEquals(1, turn.inputs.size)
                    assertEquals("env-1" to 7L, disconnected.await())
                    throw RecoverableTurnInterruptionException("ACP bridge disconnected mid-turn")
                },
            ) {
                val stopEvents = mutableListOf<AgentStopEvent>()
                val collector = backgroundScope.launch { runtime.stopEvents.collect { stopEvents += it } }
                try {
                    state.steer(listOf(StableUserMessage(listOf(ContentItem.InputText("Disconnect mid-turn")))))
                    val job = launch {
                        assertFailsWith<RecoverableTurnInterruptionException> { runtime.resume() }
                    }
                    runCurrent()
                    runtime.onEnvironmentDisconnected("env-1", 7L)
                    job.join()
                    runCurrent()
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

    for (runner in listOf(testResponsesSettings().runner, defaultAcpSettings.runner)) {
    test("${runner::class.simpleName} explicit Stop records cancellation and preserves queued input") {
        runTest {
            val driverStarted = CompletableDeferred<Unit>()
            withAcpRecoveryRuntime(
                recoverInterruptedTurns = true,
                settings = defaultAcpSettings.copy(runner = runner),
                useScriptedResponses = true,
                runTurnBlock = { _, turn ->
                    assertEquals(1, turn.inputs.size)
                    driverStarted.complete(Unit)
                    awaitCancellation()
                },
            ) {
                if (runner is AgentRunnerSettings.Acp) {
                    val frontier = storage.currentFrontier()
                    state.modify {
                        it.commit(StableContinuation(
                            ContinuationCursor.Acp(runner.providerConfig.clientConfigId, defaultAcpSettings.cwd, "ext-1"),
                            frontier.epoch,
                        ))
                    }
                }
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
                val preserved = TurnControl.Steer("preserved", events = listOf(userInput("Keep queued")))
                turnStore.submitControl(agentId, preserved)
                assertEquals(StopResult.Requested, turnStore.stop(agentId, TurnLeaseId(activeTurnId), StopInputPolicy.Preserve))
                turnJob.join()

                assertNull(turnStore.getTurnState(agentId))
                val expired = turnStore.claimExpiredWatchdog(limit = 8)
                assertTrue(expired.isEmpty(), "Explicit Stop must retire the agent from Watchdog")
                val terminal = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.TurnTerminalTypes).single()
                assertEquals(TurnAbortReason.Cancelled, assertIs<StableTurnAborted>(terminal.commit).reason)
                val frontier = storage.currentFrontier()
                val continuation = storage.latestActiveContinuation(frontier.epoch, terminal.index)
                if (runner is AgentRunnerSettings.Acp) {
                    assertEquals(ContinuationCursor.Acp(runner.providerConfig.clientConfigId, defaultAcpSettings.cwd, "ext-1"), continuation?.cursor)
                    assertEquals(continuation, assertIs<StableContinuation>(
                        storage.getCommitsIn(terminal.index..terminal.index, AgentCommitType.ContinuationTypes).single().commit,
                    ))
                } else {
                    assertNull(continuation)
                }
                assertEquals(listOf(preserved), turnStore.listControls(agentId).map { it.control })
                assertNull(storage.getControlResult(preserved.commandId))
            }
        }
    }
    }

    test("non-recoverable ACP failure retires lease without Watchdog recovery and reports UnhandledError") {
        runTest {
            withAcpRecoveryRuntime(
                recoverInterruptedTurns = true,
                runTurnBlock = { _, turn ->
                    assertEquals(1, turn.inputs.size)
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
) {
    fun installModelExecutor(beforeSwitch: suspend () -> Unit = {}) {
        runtime.configureControlExecutor { command ->
            beforeSwitch()
            val current = storage.getSettingsAt(storage.latestIndex())
            val model = (command.intent as ExecutionConfigurationIntent.Patch.Model).value
            val result = assertIs<SwitchLlmResult.Applied>(
                runtime.switchLlm(SwitchLlmRequest(current.cwd, AgentProviderConfig.Responses(providerId = "test-provider", model = model), command.expectedEpoch)),
            )
            ControlResult.Applied(storage.currentFrontier().epoch, result.commitIndex)
        }
    }
}

private val defaultAcpSettings = KodexAgentSettings(
    cwd = AgentCwd("env-1", "/repo"),
    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("agy-cfg")),
)

private suspend fun CoroutineScope.withAcpRecoveryRuntime(
    recoverInterruptedTurns: Boolean,
    settings: KodexAgentSettings = defaultAcpSettings,
    useScriptedResponses: Boolean = false,
    onDisconnected: suspend (String, Long) -> Unit = { _, _ -> },
    onClosed: () -> Unit = {},
    liveOptions: StateFlow<List<AcpConfigOption>> = MutableStateFlow(emptyList()),
    runTurnBlock: suspend (ProviderHost, ProviderTurn) -> RequestFinish = { _, _ -> error("Unexpected inference") },
    block: suspend AcpRecoveryFixture.() -> Unit,
) {
    val agentId = AgentId(48)
    val storage = InMemoryKodexAgentStorage(settings, agentId = agentId)
    val turnStore = InMemoryTurnStore()
    val client = mockOpenAiClient {
        listModels { OpenAiResult.Success(ModelsResponse()) }
        createResponse { error("Unexpected legacy Responses inference") }
        createRemoteCompactionV2Response {
            RemoteCompactionV2Response(
                compactionOutput = ResponseItem.Compaction(encryptedContent = "test-compaction"),
                completedResponse = null,
            )
        }
    }
    val modelCatalog = ownedOpenAiModelCatalog(client = client)
    val base = KodexAgentState(
        client = client,
        storage = storage,
        contextSettings = TestAgentContextSettings,
        turnStore = turnStore,
    )
    val fallback = LegacyResponsesProvider(base)
    val acpProvider = ScriptedProvider(fallback, runTurnBlock, liveOptions, onDisconnected, onClosed)
    val responsesProvider = if (useScriptedResponses) ScriptedProvider(fallback, runTurnBlock) else fallback
    val state = object : AgentStateContract by base {
        override suspend fun switchLlm(request: SwitchLlmRequest, targetCodec: SwitchCodec): SwitchLlmResult {
            assertSame(responsesProvider.switchCodec, targetCodec)
            val expected = storage.currentFrontier()
            assertEquals(expected.epoch, request.expectedEpoch)
            val current = storage.getSettingsAt(expected.latestIndex)
            val index = modify {
                storage.commitControlEffect(
                    listOf(current.copy(cwd = request.cwd, runner = AgentRunnerSettings.Responses(
                        assertIs<AgentProviderConfig.Responses>(request.providerConfig),
                    ))),
                    kotlin.time.Clock.System.now(),
                    expected,
                )
            }
            return SwitchLlmResult.Applied(index, compacted = false, continuationReused = false)
        }
    }
    val dependencies = KodexAgentDependencies(
        client = client,
        modelCatalog = modelCatalog,
        contextSettings = TestAgentContextSettings,
        shellSettings = MutableStateFlow<ShellSettings>(object : ShellSettings {
            override val shell: Shell = Shell(ShellType.Sh, Path("/bin/sh"))
        }).asStateFlow(),
        turnStore = turnStore,
        toolSetFactory = { _, _, _ -> emptyList<io.github.stream29.kodex.tool.contract.Tool>() to NoopUnifiedExecClient() },
        acpProviderFactory = { _, _, _, _, _ -> acpProvider },
    )
    val runtime = state.buildMasterAgentRuntime(
        dependencies = dependencies,
        turnStore = turnStore,
        recoverInterruptedTurns = recoverInterruptedTurns,
        responsesProvider = responsesProvider,
    )
    try {
        AcpRecoveryFixture(agentId, storage, turnStore, state, runtime).block()
    } finally {
        state.coroutineContext.job.cancelAndJoin()
        dependencies.close()
        turnStore.close()
    }
}

private class ScriptedProvider(
    fallback: AgentLlmProvider,
    private val onRequest: suspend (ProviderHost, ProviderTurn) -> RequestFinish,
    private val liveOptions: StateFlow<List<AcpConfigOption>> = MutableStateFlow(emptyList()),
    private val onDisconnected: suspend (String, Long) -> Unit = { _, _ -> },
    private val onClosed: () -> Unit = {},
) : AgentLlmProvider by fallback {
    override suspend fun requestLlm(
        host: ProviderHost,
        turn: ProviderTurn,
        prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    ): RequestFinish = onRequest(host, turn)
    override fun supportsAutoCompaction(settings: KodexAgentSettings): Boolean = false
    override fun observeConfigOptions(): Flow<List<AcpConfigOption>> = liveOptions
    override suspend fun onEnvironmentDisconnected(environmentId: String, generation: Long) =
        onDisconnected(environmentId, generation)
    override suspend fun close() = onClosed()
}

private fun userInput(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))

internal class NoopUnifiedExecClient : UnifiedExecClient {
    override val activeSessions: StateFlow<Map<Int, UnifiedExecProcessSession>> = MutableStateFlow(emptyMap())
    override suspend fun execCommand(arguments: ExecCommandArguments): UnifiedExecOutput =
        error("Unused in ACP recovery runtime test")
    override fun close() = Unit
}
