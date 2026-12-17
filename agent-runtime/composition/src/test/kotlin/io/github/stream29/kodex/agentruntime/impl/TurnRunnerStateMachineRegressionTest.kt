package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.AcpProviderFactory
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.activeAcpContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

val turnRunnerStateMachineRegressionTest by testSuite {
    test("single-transaction failActiveTurn omits empty UnstableSnapshot when pending is empty") {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            fixture(ScriptedProvider { entered.complete(Unit); awaitCancellation() }) { f ->
                f.store.enqueueControl(testAgent, steer("input"))
                val worker = async { f.runtime.drainControls() }
                withTimeout(5_000) { entered.await() }
                val active = assertIs<TurnState.Active>(f.store.getTurnState(testAgent))
                assertEquals(StopResult.Requested, f.store.signalCancel(testAgent, active.leaseId))
                assertFailsWith<CancellationException> { withTimeout(5_000) { worker.await() } }

                val lastIndex = f.storage.latestIndex()
                val batch = f.storage.getCommitExact(lastIndex).map { it.commit }
                assertEquals(listOf<AgentCommit>(StableError("Turn cancelled.")), batch)
                assertIs<AgentState.Completed.Failure>(f.storage.getStateAt(f.storage.currentHead().revertClock, lastIndex))
            }
        }
    }

    test("single-transaction failActiveTurn clears ACP pending tools, preserves watermarked continuation, and disables non-notify terminals") {
        coroutineScope {
            val backing = acpStorage()
            val acpConfig = (backing.getSettingsAt(0).runner as AgentRunnerSettings.Acp).providerConfig
            val cursor = ContinuationCursor.Acp(
                clientConfigId = acpConfig.clientConfigId,
                cwd = backing.getSettingsAt(0).cwd,
                externalSessionId = "ext-live-99",
                lastDispatchedCommitIndex = 2,
            )
            val pendingAcp = PendingAcpToolCall(
                toolCallId = "acp-tc-1",
                title = "Edit file",
                status = "in_progress",
            )
            val terminalId = EnvironmentTerminalRef.random()
            val pendingTerm = PendingSpawnTerminalAwait(
                callId = "term-1",
                arguments = SpawnTerminalArguments("sleep 10", "bg", timeout = 5L, notifyOnExit = false),
                terminalId = terminalId,
                startedAt = testNow,
                timeoutAt = testNow + 5.seconds,
            )
            val disabled = mutableListOf<EnvironmentTerminalRef>()
            val execClient = object : SpawnTerminalClient by NoopSpawnTerminalClient {
                override suspend fun disableExitNotification(terminalId: EnvironmentTerminalRef) {
                    disabled += terminalId
                }
            }
            val entered = CompletableDeferred<Unit>()
            val provider = ScriptedProvider {
                entered.complete(Unit)
                awaitCancellation()
            }
            fixture(
                storage = backing,
                acpFactory = AcpProviderFactory { _, _, _, _ -> provider },
                execClient = execClient,
            ) { f ->
                backing.append(steer("work").events.single())
                backing.append(StableContinuation(cursor, backing.currentHead().revertClock.value))
                backing.append(UnstableSnapshot(listOf(pendingAcp, pendingTerm)))
                val beforeFail = backing.latestIndex()
                f.store.enqueueControl(testAgent, TurnControl.FailTurn("fail-acp", backing.currentHead().revertClock, "Turn cancelled."))

                f.runtime.drainControls()

                assertEquals(beforeFail + 1, backing.latestIndex(), "Cleanup + continuation + StableError must commit in a single batch")
                val batch = backing.getCommitExact(backing.latestIndex()).map { it.commit }
                assertEquals(UnstableSnapshot(emptyList()), batch.first())
                assertTrue(batch.any { it is StableAcpToolCall && it.toolCallId == "acp-tc-1" && it.status == "failed" })
                assertTrue(batch.any { it is StableContinuation && it.cursor == cursor })
                assertEquals(StableError("Turn cancelled.", stopCommandId = "fail-acp"), batch.last())

                val frontier = backing.currentMainTrackFrontier()
                val preserved = backing.activeAcpContinuationWithIndex(backing.getSettingsAt(frontier.mainTrackIndex), frontier)
                assertEquals(cursor, preserved?.cursor)
                assertEquals(listOf(terminalId), disabled)
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
            }
        }
    }

    test("withTurn finally retains Cancelling lease when Stop arrives before durable turnClock binds (no null == null misjudgment)") {
        coroutineScope {
            InMemoryTurnStore().use { store ->
                mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }.use { client ->
                    ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))).use { catalog ->
                        val backing = InMemoryKodexAgentStorage(testSettings, testAgent)
                        val beginEntered = CompletableDeferred<Unit>()
                        val finishBegin = CompletableDeferred<Unit>()
                        val storage = object : MutableKodexAgentStorage by backing {
                            override suspend fun beginTurn(
                                leaseId: String?,
                                expectedTurnClock: TurnClock?,
                                confirmedClosedLeaseId: String?,
                            ) = backing.beginTurn(leaseId, expectedTurnClock, confirmedClosedLeaseId).also {
                                beginEntered.complete(Unit)
                                finishBegin.await()
                            }
                        }
                        val runtime = runtimeForTest(storage, store, catalog, client, provider = ScriptedProvider())
                        val worker = async { runtime.drainControls() }
                        withTimeout(5_000) { beginEntered.await() }
                        val active = assertIs<TurnState.Active>(store.getTurnState(testAgent))
                        assertNull(active.turnClock)
                        assertEquals(StopResult.Requested, store.signalCancel(testAgent, active.leaseId))
                        finishBegin.complete(Unit)
                        assertFailsWith<CancellationException> { withTimeout(5_000) { worker.await() } }

                        // Lease must stay Cancelling and unreleased so Watchdog emits FailTurn.
                        val retained = assertIs<TurnState.Active>(store.getTurnState(testAgent))
                        assertEquals(active.leaseId, retained.leaseId)
                        assertEquals(TurnPhase.Cancelling, retained.phase)
                        assertNull(retained.turnClock)
                        assertTrue(backing.getCommitsIn(0..backing.latestIndex(), setOf(AgentCommitType.Error)).isEmpty())
                    }
                }
            }
        }
    }

    test("withTurn finally does not duplicate StableError when stopSettled (lastErrorTurnClock == live.turnClock) and still wakes queued work") {
        coroutineScope {
            val wakeups = mutableListOf<AgentId>()
            val backing = InMemoryKodexAgentStorage(testSettings, testAgent)
            lateinit var storeRef: InMemoryTurnStore
            val hookProvider = ScriptedProvider {
                val leaseObserved = assertIs<TurnState.Active>(storeRef.getTurnState(testAgent)).leaseId
                // Simulate this turn's StableError already being committed before Stop triggers finally.
                commit(currentFrontier(), listOf(StableError("Already settled stop")))
                storeRef.enqueueControl(testAgent, steer("after-settled-stop"))
                assertEquals(StopResult.Requested, storeRef.signalCancel(testAgent, leaseObserved))
                awaitCancellation()
            }
            fixture(hookProvider, storage = backing, onWakeup = { wakeups += it }) { f ->
                storeRef = f.store
                f.store.enqueueControl(testAgent, steer("first"))
                wakeups.clear()
                assertFailsWith<CancellationException> { f.runtime.drainControls() }
                assertEquals(1, backing.getCommitsIn(0..backing.latestIndex(), setOf(AgentCommitType.Error)).size)
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                assertEquals(listOf(steer("after-settled-stop")), f.store.listControlsWithVersion(testAgent).commands)
                assertEquals(listOf(testAgent), wakeups)
            }
        }
    }

    test("corrupt head ACK retries from the new version after a concurrent enqueue") {
        InMemoryTurnStore().use { raw ->
            mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }.use { client ->
                ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))).use { catalog ->
                    val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
                    val attempts = mutableListOf<Boolean>()
                    val store = object : TurnStore by raw {
                        override suspend fun ackControl(
                            agentId: AgentId, leaseId: TurnLeaseId, rawToken: String, expectedVersion: Long?, expectedIndex: Int?,
                        ): Boolean {
                            if (rawToken != "{broken") return raw.ackControl(agentId, leaseId, rawToken, expectedVersion, expectedIndex)
                            if (attempts.isEmpty()) raw.enqueueControl(agentId, steer("concurrent"))
                            return raw.ackControl(agentId, leaseId, rawToken, expectedVersion, expectedIndex).also { attempts += it }
                        }
                    }
                    raw.injectCorruptedControlForTest(testAgent, "{broken")
                    var samples = 0
                    val provider = ScriptedProvider { samples++; RequestFinish.Finish }
                    runtimeForTest(storage, store, catalog, client, provider).drainControls()
                    assertEquals(listOf(false, true), attempts)
                    assertEquals(1, samples)
                    assertTrue(raw.listControlsWithVersion(testAgent).commands.isEmpty())
                }
            }
        }
    }

    test("late Stop keeps the cancelling lease for Watchdog when storage has advanced") {
        InMemoryTurnStore().use { raw ->
            mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }.use { client ->
                ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))).use { catalog ->
                    val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
                    val proofs = mutableListOf<Boolean>()
                    val store = object : TurnStore by raw {
                        override suspend fun releaseAndWake(
                            agentId: AgentId, leaseId: TurnLeaseId, stopSettled: Boolean,
                        ): TurnReleasePhase {
                            proofs += stopSettled
                            if (proofs.size == 1) {
                                assertEquals(StopResult.Requested, raw.signalCancel(agentId, leaseId))
                                storage.beginTurn()
                            }
                            return raw.releaseAndWake(agentId, leaseId, stopSettled)
                        }
                    }
                    val provider = ScriptedProvider { throw CancellationException("worker interrupted") }
                    raw.enqueueControl(testAgent, steer("start"))
                    val runtime = runtimeForTest(storage, store, catalog, client, provider)
                    assertFailsWith<CancellationException> { runtime.drainControls() }
                    assertEquals(listOf(false), proofs)
                    val retained = assertIs<TurnState.Active>(raw.getTurnState(testAgent))
                    assertEquals(TurnPhase.Cancelling, retained.phase)
                    assertTrue(retained.turnClock != null)
                    assertNull(storage.lastErrorTurnClock())
                }
            }
        }
    }

    test("publishHead failure after durable PG commit logs warning without failing the committed write") {
        coroutineScope {
            InMemoryTurnStore().use { rawStore ->
                mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }.use { client ->
                    ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))).use { catalog ->
                        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
                        var publishAttempts = 0
                        val flakyHeadStore = object : TurnStore by rawStore {
                            override suspend fun publishHead(agentId: AgentId, head: TimelineHead) {
                                publishAttempts++
                                throw IllegalStateException("Redis publishHead transient blip")
                            }
                        }
                        val provider = ScriptedProvider {
                            append(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("ok")), phase = MessagePhase.FinalAnswer)))
                            RequestFinish.Finish
                        }
                        val runtime = runtimeForTest(storage, flakyHeadStore, catalog, client, provider = provider)
                        rawStore.enqueueControl(testAgent, steer("hello"))
                        runtime.drainControls()
                        assertTrue(publishAttempts >= 2)
                        val head = storage.currentHead()
                        assertEquals(AgentState.Completed.Success, storage.getStateAt(head.revertClock, head.headIndex))
                        assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent))
                    }
                }
            }
        }
    }

    test("stale-epoch FailTurn uses ordinary dequeueHead, reports STALE_EPOCH, and does not cancel healthy turn") {
        coroutineScope {
            var sampled = 0
            val provider = ScriptedProvider {
                sampled++
                append(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("healthy")), phase = MessagePhase.FinalAnswer)))
                RequestFinish.Finish
            }
            fixture(provider) { f ->
                val currentEpoch = f.storage.currentHead().revertClock
                val staleFail = TurnControl.FailTurn("stale-fail", RevertClock(currentEpoch.value + 99), "old cancel")
                f.store.enqueueControl(testAgent, staleFail, ControlDeduplicationScope.System)
                f.store.enqueueControl(testAgent, steer("healthy-work"))
                f.runtime.drainControls()

                assertEquals(1, sampled)
                assertEquals(listOf("STALE_EPOCH"), f.errors.map { it.code })
                assertEquals(listOf("stale-fail"), f.errors.map { it.commandId })
                assertTrue(f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.Error)).isEmpty())
                val head = f.storage.currentHead()
                assertEquals(AgentState.Completed.Success, f.storage.getStateAt(head.revertClock, head.headIndex))
            }
        }
    }

    test("valid FailTurn verifies non-destructively, commits StableError once with stopCommandId, ACKs only itself, and is idempotent on replay") {
        coroutineScope {
            val wakeups = mutableListOf<AgentId>()
            fixture(ScriptedProvider { error("FailTurn must not sample") }, onWakeup = { wakeups += it }) { f ->
                val epoch = f.storage.currentHead().revertClock
                f.store.enqueueControl(testAgent, steer("follow-up"))
                f.store.enqueueControl(testAgent, TurnControl.FailTurn("fail-1", epoch, "Turn cancelled."), ControlDeduplicationScope.System)
                f.store.enqueueControl(testAgent, TurnControl.FailTurn("fail-2", epoch, "Turn cancelled."), ControlDeduplicationScope.System)
                wakeups.clear()

                // First drain consumes ONLY head fail-2 (never pops distinct fail-1!) and wakes follow-up.
                f.runtime.drainControls()

                val errorsAfterFirst = f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.Error)).map { it.commit }
                assertEquals(listOf<AgentCommit>(StableError("Turn cancelled.", stopCommandId = "fail-2")), errorsAfterFirst)
                assertEquals(
                    listOf(
                        TurnControl.FailTurn("fail-1", epoch, "Turn cancelled."),
                        steer("follow-up"),
                    ),
                    f.store.listControlsWithVersion(testAgent).commands,
                )
                assertEquals(listOf(testAgent), wakeups)
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))

                // Simulate crash after PG commit before ACK: re-enqueuing the same fail-2 commandId commits ZERO duplicate StableError.
                f.store.enqueueControl(testAgent, TurnControl.FailTurn("fail-2", epoch, "Turn cancelled."), ControlDeduplicationScope.Client)
                f.runtime.drainControls()
                val errorsAfterReplay = f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.Error)).map { it.commit }
                assertEquals(errorsAfterFirst, errorsAfterReplay)
            }
        }
    }

    test("Resume(Error) and Compact(Error) enforce split predecessor checks across Empty, AssistantFinal, and UserMessage") {
        coroutineScope {
            var samples = 0
            var compactions = 0
            val provider = object : ScriptedProvider({
                samples++
                append(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("ok")), phase = MessagePhase.FinalAnswer)))
                RequestFinish.Finish
            }) {
                override suspend fun compact(
                    host: ProviderHost, prefix: AgentContextPrefixSource, trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase,
                ): Int {
                    compactions++
                    return host.append(listOf(StableSummaryCompaction("summary")))
                }
            }

            // 1) Empty + Error -> rejects BOTH Resume and Compact.
            fixture(provider) { f ->
                f.storage.append(StableError("failed-empty"))
                f.store.enqueueControl(testAgent, TurnControl.Resume("r-empty"))
                f.store.enqueueControl(testAgent, TurnControl.Compact("c-empty", null))
                f.runtime.drainControls()
                assertEquals(listOf("PRECONDITION_FAILED", "PRECONDITION_FAILED"), f.errors.map { it.code })
                assertEquals(0, samples)
                assertEquals(0, compactions)
            }

            // 2) AssistantFinal + Error + Error -> rejects Resume, ALLOWS Compact.
            fixture(provider) { f ->
                f.storage.append(steer("q").events.single())
                f.storage.append(StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer))
                f.storage.append(StableError("err-1"))
                f.storage.append(StableError("err-2"))
                f.store.enqueueControl(testAgent, TurnControl.Resume("r-final"))
                f.store.enqueueControl(testAgent, TurnControl.Compact("c-final", null))
                f.runtime.drainControls()
                assertEquals(listOf("r-final" to "PRECONDITION_FAILED"), f.errors.map { it.commandId to it.code })
                assertEquals(0, samples)
                assertEquals(1, compactions)
                assertEquals(AgentState.Completed.Success, f.storage.getStateAt(f.storage.currentHead().revertClock, f.storage.latestIndex()))
            }

            // 3) UserMessage + Error -> ALLOWS Resume.
            fixture(provider) { f ->
                f.storage.append(steer("q").events.single())
                f.storage.append(StableError("mid-turn"))
                f.store.enqueueControl(testAgent, TurnControl.Resume("r-user"))
                f.runtime.drainControls()
                assertTrue(f.errors.isEmpty())
                assertEquals(1, samples)
                assertEquals(AgentState.Completed.Success, f.storage.getStateAt(f.storage.currentHead().revertClock, f.storage.latestIndex()))
            }
        }
    }

    test("defensively clears stale dirty pending under Error exposed by v8 prefix before Steer/Resume/Compact") {
        coroutineScope {
            var samples = 0
            val provider = ScriptedProvider {
                samples++
                assertEquals(emptyList(), storage.getUnstableAtOrNull(storage.latestIndex()))
                append(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("clean")), phase = MessagePhase.FinalAnswer)))
                RequestFinish.Finish
            }
            fixture(provider) { f ->
                // Simulate a v8 dirty prefix (P non-empty at pIdx < sIdx under Error) exposed via Revert.
                f.storage.append(steer("initial").events.single())
                f.storage.append(UnstableSnapshot(listOf(pendingPlan("ghost"))))
                f.storage.append(StableError("v8-dirty-error"))
                assertIs<AgentState.Completed.Failure>(f.storage.getStateAt(f.storage.currentHead().revertClock, f.storage.latestIndex()))
                assertEquals(listOf(pendingPlan("ghost")), f.storage.getUnstableAtOrNull(f.storage.latestIndex()))

                f.store.enqueueControl(testAgent, steer("new-message"))
                f.runtime.drainControls()
                assertEquals(1, samples)
                assertEquals(emptyList(), f.storage.getUnstableAtOrNull(f.storage.latestIndex()))
                assertEquals(AgentState.Completed.Success, f.storage.getStateAt(f.storage.currentHead().revertClock, f.storage.latestIndex()))
                assertTrue(f.errors.isEmpty())
            }
        }
    }

    test("objective events persist durably even when no provider is configured for the binding") {
        val objectiveEvents = listOf<AgentCommit.Steerable>(
            StableTerminalExitedEvent(sessionId = 7, name = "term", command = "echo ok", exitCode = 0),
            StableSubagentCompletedEvent(AgentId(202)),
            StableScheduleEvent(9L, "tick"),
            StableAskUserEvent(
                askId = AskId(1),
                arguments = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "H", "Question?"))),
                response = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes")))),
            ),
        )
        for (event in objectiveEvents) coroutineScope {
            // ACP binding with acpFactory = null so resolveProvider throws TARGET_UNAVAILABLE.
            val storage = acpStorage()
            fixture(storage = storage, acpFactory = null) { f ->
                f.store.enqueueControl(testAgent, TurnControl.Steer("obj", f.storage.currentHead().revertClock, listOf(event)))
                assertFailsWith<RejectedControl> { f.runtime.drainControls() }
                val persisted = storage.getCommitsIn(0..storage.latestIndex(), setOf(event.commitType)).map { it.commit }
                assertEquals(listOf(event), persisted, "Objective event $event must be persisted before provider resolution")
                assertEquals(1, storage.getCommitsIn(0..storage.latestIndex(), setOf(AgentCommitType.Error)).size)
            }
        }
    }

    test("noProgress check ignores ContinuationTypes so repeated continuation-only continues fail after 8 iterations") {
        coroutineScope {
            var attempts = 0
            val provider = ScriptedProvider {
                attempts++
                val frontier = currentFrontier()
                val cursor = ContinuationCursor.Responses(
                    providerId = "test-provider",
                    model = testSettings.runner.providerConfig.let { (it as AgentProviderConfig.Responses).model },
                    cwd = testSettings.cwd,
                    turnState = "loop-$attempts",
                )
                append(listOf(StableContinuation(cursor, frontier.revertClock.value)))
                RequestFinish.Continue
            }
            fixture(provider) { f ->
                f.store.enqueueControl(testAgent, steer("loop"))
                val failure = assertFailsWith<IllegalStateException> { f.runtime.drainControls() }
                assertTrue(failure.message.orEmpty().contains("no progress"))
                assertEquals(8, attempts)
            }
        }
    }

    test("ControlsMirror removes only the exact selected index when Client and System scopes share a commandId") {
        coroutineScope {
            InMemoryTurnStore().use { store ->
                val lease = store.startTurn(testAgent, TurnLeaseId("mirror-lease")).leaseId
                val mirror = ControlsMirror(store, testAgent, lease)
                val steer = steer("shared-id")
                val resume = TurnControl.Resume("shared-id")
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(testAgent, steer, ControlDeduplicationScope.Client))
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(testAgent, resume, ControlDeduplicationScope.System))

                val snap = mirror.refresh()
                assertEquals(listOf(steer, resume), snap.commands)
                assertTrue(mirror.dequeue(snap, resume, ControlSelection.ResumeBehindSteers))
                assertEquals(listOf(steer), mirror.current().commands)
                assertEquals(listOf(steer), store.listControlsWithVersion(testAgent).commands)

                val otherAgent = AgentId(102)
                val lease2 = store.startTurn(otherAgent, TurnLeaseId("mirror-lease-2")).leaseId
                val mirror2 = ControlsMirror(store, otherAgent, lease2)
                val steer2 = steer("shared-fail-id")
                val fail = TurnControl.FailTurn("shared-fail-id", RevertClock(1), "Turn cancelled.")
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(otherAgent, steer2, ControlDeduplicationScope.Client))
                assertEquals(ControlAdmission.Accepted, store.enqueueControl(otherAgent, fail, ControlDeduplicationScope.System))
                val snap2 = mirror2.refresh()
                assertEquals(listOf(fail, steer2), snap2.commands)
                val peeked2 = checkNotNull(mirror2.peekHead())
                val valid2 = assertIs<QueuedControlEntry.Valid>(peeked2.entry)
                assertEquals(fail, valid2.control)
                // Non-destructive verification leaves fail at head until explicit ackControl.
                assertTrue(mirror2.dequeueFailTurn(snap2, fail))
                assertEquals(listOf(fail, steer2), store.listControlsWithVersion(otherAgent).commands)
                assertTrue(mirror2.ackControl(valid2.rawToken))
                assertEquals(listOf(steer2), mirror2.current().commands)
                assertEquals(listOf(steer2), store.listControlsWithVersion(otherAgent).commands)
            }
        }
    }

    test("RuntimeProviderHost.rollbackAcpContinuationIfPresent uses durable frontier under Cancelling cleanup mode") {
        coroutineScope {
            InMemoryTurnStore().use { store ->
                val storage = acpStorage()
                val lease = store.startTurn(testAgent, TurnLeaseId("rollback-lease")).leaseId
                val (_, frontier) = storage.beginTurn(leaseId = lease.value)
                assertTrue(
                    store.transitionTurnState(
                        testAgent,
                        TurnState.Active(lease),
                        TurnState.Active(lease, frontier.turnClock, TurnPhase.Running),
                    ),
                )
                val mirror = ControlsMirror(store, testAgent, lease).also { it.refresh() }
                val job = Job()
                val host = RuntimeProviderHost(
                    storage, store, testAgent, lease, frontier, job, mirror, Clock.System, streamPublisher = null,
                )
                val settings = storage.getSettingsAt(0)
                val config = (settings.runner as AgentRunnerSettings.Acp).providerConfig

                // Not committed yet -> returns false (no-op).
                assertFalse(host.rollbackAcpContinuationIfPresent("ext-1", created = true, expectedNextWatermark = 1, previousWatermark = null))

                // Created session committed -> rollback under Cancelling writes StableContinuationInvalid("prompt_not_attempted").
                val createdCursor = ContinuationCursor.Acp(config.clientConfigId, settings.cwd, "ext-1", lastDispatchedCommitIndex = 1)
                host.append(listOf(StableContinuation(createdCursor, frontier.revertClock.value)))
                assertEquals(StopResult.Requested, store.signalCancel(testAgent, lease))
                job.cancel()
                assertTrue(host.rollbackAcpContinuationIfPresent("ext-1", created = true, expectedNextWatermark = 1, previousWatermark = null))
                val afterCreatedRollback = storage.currentMainTrackFrontier()
                assertNull(storage.activeAcpContinuationWithIndex(settings, afterCreatedRollback))
                val invalid = storage.getCommitExact(afterCreatedRollback.mainTrackIndex).single().commit
                assertEquals(StableContinuationInvalid("prompt_not_attempted"), invalid)

                // Reused session watermark advanced 2 -> 5 -> rollback restores 2 (and mismatched watermark is no-op).
                val lease2 = TurnLeaseId("rollback-lease-2")
                store.releaseAndWake(testAgent, lease, stopSettled = true)
                storage.stopTurn(frontier.turnClock, lease.value)
                store.startTurn(testAgent, lease2)
                val (_, frontier2) = storage.beginTurn(leaseId = lease2.value)
                assertTrue(
                    store.transitionTurnState(
                        testAgent,
                        TurnState.Active(lease2),
                        TurnState.Active(lease2, frontier2.turnClock, TurnPhase.Running),
                    ),
                )
                val host2 = RuntimeProviderHost(
                    storage, store, testAgent, lease2, frontier2, Job(), ControlsMirror(store, testAgent, lease2).also { it.refresh() },
                    Clock.System, streamPublisher = null,
                )
                val reusedCursor = ContinuationCursor.Acp(config.clientConfigId, settings.cwd, "ext-2", lastDispatchedCommitIndex = 5)
                host2.append(listOf(StableContinuation(reusedCursor, frontier2.revertClock.value)))
                assertFalse(host2.rollbackAcpContinuationIfPresent("ext-2", created = false, expectedNextWatermark = 9, previousWatermark = 2))
                assertTrue(host2.rollbackAcpContinuationIfPresent("ext-2", created = false, expectedNextWatermark = 5, previousWatermark = 2))
                val restored = storage.activeAcpContinuationWithIndex(settings, storage.currentMainTrackFrontier())
                assertEquals(2, restored?.cursor?.lastDispatchedCommitIndex)
            }
        }
    }

    test("RuntimeProviderHost.pendingCleanupHost().commit commits under Cancelling via ownedFrontier(cleanup = true) and fences mismatches") {
        coroutineScope {
            InMemoryTurnStore().use { store ->
                val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
                val lease = store.startTurn(testAgent, TurnLeaseId("cleanup-commit-lease")).leaseId
                val (_, frontier) = storage.beginTurn(leaseId = lease.value)
                assertTrue(
                    store.transitionTurnState(
                        testAgent,
                        TurnState.Active(lease),
                        TurnState.Active(lease, frontier.turnClock, TurnPhase.Running),
                    ),
                )
                val mirror = ControlsMirror(store, testAgent, lease).also { it.refresh() }
                val job = Job()
                val host = RuntimeProviderHost(
                    storage, store, testAgent, lease, frontier, job, mirror, Clock.System, streamPublisher = null,
                )

                assertEquals(StopResult.Requested, store.signalCancel(testAgent, lease))
                job.cancel()

                // Normal host.commit is rejected under Cancelling / cancelled job.
                assertFailsWith<CancellationException> {
                    host.commit(frontier, listOf(StableError("normal must fail")))
                }

                // pendingCleanupHost().commit still enforces exact frontier CAS.
                val cleanupHost = host.pendingCleanupHost()
                assertFailsWith<RevertClockMismatchException> {
                    cleanupHost.commit(frontier.copy(revertClock = RevertClock(frontier.revertClock.value + 1)), listOf(StableError("bad clock")))
                }
                assertFailsWith<MainTrackFrontierMismatchException> {
                    cleanupHost.commit(frontier.copy(mainTrackIndex = frontier.mainTrackIndex + 1), listOf(StableError("bad index")))
                }

                // Exact frontier succeeds under Cancelling + cancelled job and updates lastErrorTurnClock.
                val committed = cleanupHost.commit(frontier, listOf(StableError("cleanup commit succeeded")))
                assertEquals(frontier.mainTrackIndex + 1, committed)
                assertEquals(frontier.turnClock, storage.lastErrorTurnClock())
                assertIs<AgentState.Completed.Failure>(storage.getStateAt(frontier.revertClock, committed))
            }
        }
    }

    test("failActiveTurn isolates non-cancellation publishTurnError failure without losing durable StableError or lease release") {
        for (viaFailTurn in listOf(false, true)) coroutineScope {
            val wakeups = mutableListOf<AgentId>()
            InMemoryTurnStore(onWakeup = { wakeups += it }).use { rawStore ->
                mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }.use { client ->
                    ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))).use { catalog ->
                        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
                        var publishAttempts = 0
                        val flakyErrorStore = object : TurnStore by rawStore {
                            override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
                                publishAttempts++
                                throw IllegalStateException("Redis pubsub error channel down")
                            }
                        }
                        val entered = CompletableDeferred<Unit>()
                        val provider = ScriptedProvider {
                            entered.complete(Unit)
                            awaitCancellation()
                        }
                        val runtime = runtimeForTest(storage, flakyErrorStore, catalog, client, provider = provider)
                        val followUp = steer("follow-up-after-pubsub-failure")
                        if (viaFailTurn) {
                            val epoch = storage.currentHead().revertClock
                            rawStore.enqueueControl(testAgent, followUp)
                            rawStore.enqueueControl(testAgent, TurnControl.FailTurn("fail-pubsub", epoch, "Turn cancelled."), ControlDeduplicationScope.System)
                            wakeups.clear()
                            runtime.drainControls()
                        } else {
                            rawStore.enqueueControl(testAgent, steer("running"))
                            val worker = async { runtime.drainControls() }
                            withTimeout(5_000) { entered.await() }
                            rawStore.enqueueControl(testAgent, followUp)
                            wakeups.clear()
                            val active = assertIs<TurnState.Active>(rawStore.getTurnState(testAgent))
                            assertEquals(StopResult.Requested, rawStore.signalCancel(testAgent, active.leaseId))
                            assertFailsWith<CancellationException> { withTimeout(5_000) { worker.await() } }
                        }

                        assertEquals(1, publishAttempts)
                        assertEquals(1, storage.getCommitsIn(0..storage.latestIndex(), setOf(AgentCommitType.Error)).size)
                        assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent))
                        assertEquals(listOf(followUp), rawStore.listControlsWithVersion(testAgent).commands)
                        assertEquals(listOf(testAgent), wakeups)
                    }
                }
            }
        }
    }

    test("withTurn finally non-Cancelling terminalFailure skips duplicate StableError when lastErrorTurnClock matches live turnClock") {
        coroutineScope {
            val wakeups = mutableListOf<AgentId>()
            val backing = InMemoryKodexAgentStorage(testSettings, testAgent)
            lateinit var storeRef: InMemoryTurnStore
            val provider = ScriptedProvider {
                // Commit StableError under this turn's turnClock, then escape with a non-cancellation exception.
                commit(currentFrontier(), listOf(StableError("already committed this turn")))
                storeRef.enqueueControl(testAgent, steer("follow-up-after-error"))
                error("unhandled failure after durable StableError")
            }
            fixture(provider, storage = backing, onWakeup = { wakeups += it }) { f ->
                storeRef = f.store
                f.store.enqueueControl(testAgent, steer("trigger"))
                wakeups.clear()
                val failure = assertFailsWith<IllegalStateException> { f.runtime.drainControls() }
                assertTrue(failure.message.orEmpty().contains("unhandled failure after durable StableError"))
                assertEquals(1, backing.getCommitsIn(0..backing.latestIndex(), setOf(AgentCommitType.Error)).size)
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                assertEquals(listOf(steer("follow-up-after-error")), f.store.listControlsWithVersion(testAgent).commands)
                assertEquals(listOf(testAgent), wakeups)
            }
        }
    }

    test("RuntimeProviderHost.invalidateAcpContinuationIfCurrent enforces cancel_unfenced, lease ownership, and exact active externalSessionId") {
        coroutineScope {
            InMemoryTurnStore().use { store ->
                val storage = acpStorage()
                val lease = store.startTurn(testAgent, TurnLeaseId("invalidate-lease")).leaseId
                val (_, frontier) = storage.beginTurn(leaseId = lease.value)
                assertTrue(
                    store.transitionTurnState(
                        testAgent,
                        TurnState.Active(lease),
                        TurnState.Active(lease, frontier.turnClock, TurnPhase.Running),
                    ),
                )
                val mirror = ControlsMirror(store, testAgent, lease).also { it.refresh() }
                val job = Job()
                val host = RuntimeProviderHost(
                    storage, store, testAgent, lease, frontier, job, mirror, Clock.System, streamPublisher = null,
                )
                val settings = storage.getSettingsAt(0)
                val config = (settings.runner as AgentRunnerSettings.Acp).providerConfig
                assertTrue(host.stillOwnsLease())

                // Non-cancel_unfenced reason is rejected.
                assertFailsWith<IllegalArgumentException> {
                    host.invalidateAcpContinuationIfCurrent("ext-1", "wrong_reason")
                }

                // No active continuation -> returns false without writing.
                val beforeNoOp = storage.currentHead()
                assertFalse(host.invalidateAcpContinuationIfCurrent("ext-1", "cancel_unfenced"))
                assertEquals(beforeNoOp, storage.currentHead())

                // Mismatched externalSessionId -> returns false without disturbing the active cursor.
                val cursor = ContinuationCursor.Acp(config.clientConfigId, settings.cwd, "ext-live", lastDispatchedCommitIndex = 0)
                host.append(listOf(StableContinuation(cursor, frontier.revertClock.value)))
                assertFalse(host.invalidateAcpContinuationIfCurrent("ext-other", "cancel_unfenced"))
                assertEquals(
                    "ext-live",
                    storage.activeAcpContinuationWithIndex(settings, storage.currentMainTrackFrontier())?.cursor?.externalSessionId,
                )

                // Matching externalSessionId succeeds even under Cancelling cleanup mode.
                assertEquals(StopResult.Requested, store.signalCancel(testAgent, lease))
                job.cancel()
                assertTrue(host.stillOwnsLease())
                assertTrue(host.invalidateAcpContinuationIfCurrent("ext-live", "cancel_unfenced"))
                val afterInv = storage.currentMainTrackFrontier()
                assertNull(storage.activeAcpContinuationWithIndex(settings, afterInv))
                assertEquals(StableContinuationInvalid("cancel_unfenced"), storage.getCommitExact(afterInv.mainTrackIndex).single().commit)

                // After lease release, stillOwnsLease is false and invalidation throws.
                store.releaseAndWake(testAgent, lease, stopSettled = true)
                assertFalse(host.stillOwnsLease())
                assertFailsWith<CancellationException> {
                    host.invalidateAcpContinuationIfCurrent("ext-live", "cancel_unfenced")
                }
            }
        }
    }
}
