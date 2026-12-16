package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentsession.contract.AcpProviderFactory
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.ContinuationObligation
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ResponsesExecutionOptions
import io.github.stream29.kodex.agentstate.contract.ResponsesExplicitFields
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.SwitchReplayFailure
import io.github.stream29.kodex.agentstate.contract.SwitchReplayInput
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySelection
import io.github.stream29.kodex.agentstate.contract.SwitchReplayRejection
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Patch
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val turnRunnerTest by testSuite {
    test("an empty wake binds a durable clock and releases without sampling") {
        coroutineScope {
            fixture(ScriptedProvider { error("Wake is not Resume") }) { f ->
                repeat(2) {
                    f.runtime.drainControls {
                        // The callback acknowledges ownership; the following observation sees the same clock.
                    }
                    assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                }
                assertEquals(TurnClock(2), f.storage.currentMainTrackFrontier().turnClock)
            }
        }
    }

    test("lease loss cancels sampling and rejects an escaped stream frame and history callback") {
        coroutineScope {
            val now = AtomicLong()
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val frames = mutableListOf<AgentStreamEvent>()
            var lateFrame: (suspend () -> Unit)? = null
            var lateWrite: (suspend () -> Unit)? = null
            val provider = ScriptedProvider {
                lateWrite = { append(listOf(StableError("late"))) }
                withStreamingOutput {
                    emit(AgentStreamEvent.TextDelta(delta = "live"))
                    lateFrame = { emit(AgentStreamEvent.TextDelta(delta = "late")) }
                    entered.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
            }
            fixture(provider, nowMs = now::get, publisher = TurnStreamPublisher { _, _, event -> frames += event }) { f ->
                f.store.enqueueControl(testAgent, steer("first"))
                val work = async { f.runtime.drainControls() }
                withTimeout(5_000) { entered.await() }
                assertFailsWith<TurnAlreadyActiveException> { f.runtime.drainControls() }
                now.set(10_000)
                val claimed = f.store.claimExpiredWatchdog().single()
                val replacement = TurnLeaseId("replacement")
                // L1 guard: startTurn rejects while expired state is pending Watchdog handoff.
                assertFailsWith<TurnRecoveryPendingException> { f.store.startTurn(testAgent, replacement) }
                assertTrue(f.store.removeWatchdogIfClaimed(claimed))
                f.store.startTurn(testAgent, replacement)
                withTimeout(5_000) { cancelled.await() }
                assertFailsWith<CancellationException> { work.await() }
                assertFailsWith<CancellationException> { checkNotNull(lateFrame).invoke() }
                assertFailsWith<CancellationException> { checkNotNull(lateWrite).invoke() }
                assertEquals(listOf<AgentStreamEvent>(AgentStreamEvent.TextDelta(delta = "live")), frames)
                assertEquals(replacement, assertIs<TurnState.Active>(f.store.getTurnState(testAgent)).leaseId)
            }
        }
    }

    test("stop preempts sampling without removing the untouched queue") {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            fixture(ScriptedProvider { entered.complete(Unit); awaitCancellation() }) { f ->
                f.store.enqueueControl(testAgent, steer("first"))
                val work = async { f.runtime.drainControls() }
                withTimeout(5_000) { entered.await() }
                val state = assertIs<TurnState.Active>(f.store.getTurnState(testAgent))
                f.store.enqueueControl(testAgent, steer("next"))
                f.store.signalCancel(testAgent, state.leaseId)
                assertFailsWith<CancellationException> { withTimeout(5_000) { work.await() } }
                assertEquals(listOf(steer("next")), f.store.listControlsWithVersion(testAgent).commands)
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
            }
        }
    }

    test("provider output is a single fenced stream across observation writes and rotates across scopes") {
        coroutineScope {
            val frames = mutableListOf<Pair<TurnStream, AgentStreamEvent>>()
            var first: ProviderStreamSink? = null
            val provider = ScriptedProvider {
                withStreamingOutput {
                    first = this
                    emit(AgentStreamEvent.TextDelta(delta = "a"))
                    append(listOf(StableMessageCommit("observation only")))
                    emit(AgentStreamEvent.PartEnded)
                }
                withStreamingOutput {
                    assertFailsWith<CancellationException> { checkNotNull(first).emit(AgentStreamEvent.PartEnded) }
                    emit(AgentStreamEvent.PartEnded)
                }
                RequestFinish.Finish
            }
            fixture(provider, publisher = TurnStreamPublisher { _, stream, event -> frames += stream to event }) { f ->
                f.store.enqueueControl(testAgent, steer("input"))
                f.runtime.drainControls()
                assertEquals(
                    listOf(
                        AgentStreamEvent.TextDelta(delta = "a"),
                        AgentStreamEvent.PartEnded,
                        AgentStreamEvent.PartEnded,
                    ),
                    frames.map { it.second },
                )
                assertEquals(frames[0].first, frames[1].first)
                assertNotEquals(frames[1].first.flowId, frames[2].first.flowId)
            }
        }
    }

    test("a stable provider part retires its display cursor while the same ACP-style prompt can continue") {
        coroutineScope {
            val frames = mutableListOf<Pair<TurnStream, AgentStreamEvent>>()
            val provider = ScriptedProvider {
                withStreamingOutput {
                    emit(AgentStreamEvent.TextDelta(delta = "part one"))
                    append(listOf(
                        StableAssistantMessage(listOf(ContentItem.OutputText("part one")), phase = MessagePhase.Commentary),
                    ))
                    emit(AgentStreamEvent.PartEnded)
                    emit(AgentStreamEvent.TextDelta(delta = "part two"))
                }
                RequestFinish.Finish
            }
            fixture(provider, publisher = TurnStreamPublisher { _, stream, event -> frames += stream to event }) { f ->
                f.store.enqueueControl(testAgent, steer("input"))
                f.runtime.drainControls()
                assertEquals(
                    listOf(
                        AgentStreamEvent.TextDelta(delta = "part one"),
                        AgentStreamEvent.PartEnded,
                        AgentStreamEvent.TextDelta(delta = "part two"),
                    ),
                    frames.map { it.second },
                )
                assertNotEquals(frames[0].first.flowId, frames[1].first.flowId)
                assertEquals(frames[1].first, frames[2].first)
                assertTrue(frames[1].first.mainTrackIndex > frames[0].first.mainTrackIndex)
            }
        }
    }

    test("a durable await parks without a lease, watchdog entry, or resident coroutine; mailbox input wakes it") {
        coroutineScope {
            val now = AtomicLong()
            var requests = 0
            fixture(ScriptedProvider { requests++; RequestFinish.Finish }, nowMs = now::get) { f ->
                val wait = pendingAwait("wait")
                f.storage.append(UnstableSnapshot(listOf(wait)))
                val parent = coroutineContext[kotlinx.coroutines.Job]!!
                val childrenBefore = parent.children.toSet()
                f.runtime.drainControls()
                assertEquals(childrenBefore, parent.children.toSet())
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                val head = f.storage.currentHead()
                assertEquals(listOf(wait), assertIs<AgentState.AwaitPending>(f.storage.getStateAt(head.revertClock, head.headIndex)).events)
                assertEquals(0, requests)
                now.set(30_000)
                assertEquals(emptyList(), f.store.claimExpiredWatchdog())

                f.store.enqueueControl(testAgent, steer("wake"))
                f.runtime.drainControls()
                val stable = f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.ToolAwaitEvent))
                    .single().commit
                val output = assertIs<StableAwaitEventResult.Output>(assertIs<StableAwait>(stable).result).value
                assertFalse(output.timedOut)
                assertEquals(1, requests)
            }
        }
    }

    test("revert truncates history and prunes only the old queue generation") {
        coroutineScope {
            fixture(ScriptedProvider { error("Revert must park") }) { f ->
                f.storage.append(UnstableSnapshot(listOf(pendingAwait("reverted"))))
                f.runtime.drainControls()
                val old = f.storage.currentHead().revertClock
                val new = RevertClock(old.value + 1)
                f.store.enqueueControl(testAgent, TurnControl.Revert("revert", old, 1))
                f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("pruned", old, "reverted"))
                f.store.enqueueControl(testAgent, steer("new").copy(targetEpoch = new))
                f.store.enqueueControl(testAgent, steer("unscoped"))
                f.runtime.drainControls()
                assertEquals(TimelineHead(new, 0), f.storage.currentHead())
                assertEquals(listOf("new", "unscoped"), f.store.listControlsWithVersion(testAgent).commands.map { it.commandId })
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
            }
        }
    }

    test("unmatched, settled, and post-Revert timeouts are silent even when a new wait reuses the call ID") {
        coroutineScope {
            var requests = 0
            fixture(ScriptedProvider { requests++; RequestFinish.Finish }) { f ->
                val wait = pendingAwait("reused")
                f.storage.append(UnstableSnapshot(listOf(wait)))
                val old = f.storage.currentHead().revertClock
                f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("unknown", old, "missing"))
                f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("matching", old, wait.callId))
                f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("settled", old, wait.callId))
                f.runtime.drainControls()
                assertEquals(1, requests)
                f.store.enqueueControl(testAgent, TurnControl.Revert("revert", old, 1))
                f.runtime.drainControls()
                val injectLease = "test-post-revert-await"
                val (_, injectFrontier) = f.storage.beginTurn(injectLease)
                f.storage.commitIfAt(
                    injectFrontier.revertClock,
                    injectFrontier.turnClock,
                    injectFrontier.mainTrackIndex,
                    listOf(UnstableSnapshot(listOf(wait))),
                    expectedLeaseId = injectLease,
                )
                f.storage.stopTurn(injectFrontier.turnClock, injectLease)
                val before = f.storage.currentHead()
                f.store.enqueueControl(testAgent, TurnControl.AwaitTimeout("late", old, wait.callId))
                f.runtime.drainControls()
                assertEquals(before, f.storage.currentHead())
                assertEquals(1, requests)
                assertTrue(f.errors.isEmpty())
                assertTrue(f.store.listControlsWithVersion(testAgent).commands.isEmpty())
            }
        }
    }

    test("provider failure is committed once and published without losing its diagnostic") {
        val message = "provider rejected the turn\n" + "detail ".repeat(500) + "\nlast line"
        fixture(ScriptedProvider { error(message) }) { f ->
            f.store.enqueueControl(testAgent, steer("failed-request"))
            assertFailsWith<IllegalStateException> { f.runtime.drainControls() }
            val head = f.storage.currentHead()
            val record = f.storage.getLastCommitsIn(
                0..head.headIndex, setOf(AgentCommitType.Error), 1, head.revertClock,
            ).single().commit
            assertEquals(StableError(message), record)
            assertEquals(message, f.errors.single().message)
            assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
        }
    }

    val backgroundEvents = mapOf<String, AgentCommit.Steerable>(
        "terminal exit" to StableTerminalExitedEvent(sessionId = 7, name = "Background work", command = "fixture", exitCode = 0),
        "child completion" to StableSubagentCompletedEvent(AgentId(102)),
        "schedule" to StableScheduleEvent(3L, "Check progress"),
    )
    for ((label, event) in backgroundEvents) {
        test("an admitted $label persists without provider precheck, leaves Error, and samples once") {
            var beforeConsumeCalls = 0
            var requests = 0
            val provider = object : ScriptedProvider({ turn ->
                requests++
                val b = requireNotNull(turn.beforeInputsIndex)
                val frontier = currentFrontier()
                val rows = storage.getCommitsIn(
                    (b + 1)..frontier.mainTrackIndex, setOf(event.commitType), frontier.revertClock,
                )
                assertEquals(listOf(event), rows.map { it.commit })
                append(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("Handled")))))
                RequestFinish.Finish
            }) {
                override suspend fun beforeConsumeSteer(host: ProviderHost, settings: KodexAgentSettings) {
                    beforeConsumeCalls++
                }
            }
            fixture(provider) { f ->
                f.storage.append(StableError("previous turn failed"))
                val before = f.storage.currentHead()
                f.store.enqueueControl(testAgent, TurnControl.Steer("event", before.revertClock, listOf(event)))
                f.runtime.drainControls()
                assertEquals(0, beforeConsumeCalls)
                assertEquals(1, requests)
                assertTrue(f.store.listControlsWithVersion(testAgent).commands.isEmpty())
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                assertTrue(f.errors.isEmpty())
                val after = f.storage.currentHead()
                assertEquals(AgentState.AssistantFinal, f.storage.getStateAt(after.revertClock, after.headIndex))
            }
        }
    }

    test("an empty Error wake and execution reconfiguration do not sample") {
        fixture(ScriptedProvider { error("A parked Error must not sample without runnable input") }) { f ->
            f.storage.append(StableError("previous turn failed"))
            val before = f.storage.currentHead()
            assertEquals(AgentState.Error, f.storage.getStateAt(before.revertClock, before.headIndex))
            f.runtime.drainControls()
            assertEquals(before, f.storage.currentHead())
            assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))

            val model = OpenAiModelId("changed-while-parked")
            f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("model", before.revertClock, Patch.Model(model)))
            f.runtime.drainControls()
            val after = f.storage.currentHead()
            val runner = assertIs<AgentRunnerSettings.Responses>(f.storage.getSettingsAt(after.headIndex).runner)
            assertEquals(model, runner.providerConfig.model)
            assertEquals(AgentState.Error, f.storage.getStateAt(after.revertClock, after.headIndex))
            assertTrue(f.store.listControlsWithVersion(testAgent).commands.isEmpty())
            assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
            assertTrue(f.errors.isEmpty())
        }
    }

    test("a rejected control is removed and reports a live error without altering history") {
        coroutineScope {
            fixture(ScriptedProvider()) { f ->
                val before = f.storage.currentHead()
                val error = async(start = CoroutineStart.UNDISPATCHED) {
                    f.store.subscribeTurnErrors().first { it.agentId == testAgent }.error
                }
                val stale = TurnControl.Revert("stale", RevertClock(before.revertClock.value + 1), 0)
                f.store.enqueueControl(testAgent, stale)
                f.runtime.drainControls()
                assertEquals(before, f.storage.currentHead())
                assertTrue(f.store.listControlsWithVersion(testAgent).commands.isEmpty())
                val observed = withTimeout(5_000) { error.await() }
                assertEquals("revert", observed.kind)
                assertEquals("STALE_EPOCH", observed.code)
            }
        }
    }

    test("execution patches apply against the latest committed settings without sampling") {
        coroutineScope {
            fixture(ScriptedProvider { error("Configuration must not sample") }) { f ->
                val epoch = f.storage.currentHead().revertClock
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("model", epoch, Patch.Model(OpenAiModelId("changed"))))
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("tier", epoch, Patch.Tier(ServiceTier.Fast)))
                f.runtime.drainControls()
                val next = assertIs<AgentRunnerSettings.Responses>(f.storage.getSettingsAt(f.storage.latestIndex()).runner)
                assertEquals(OpenAiModelId("changed"), next.providerConfig.model)
                assertEquals(ServiceTier.Fast, next.providerConfig.serviceTier)
            }
        }
    }

    test("a leading reconfiguration preempts RequestLlm and resumes under the committed settings") {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            var requests = 0
            fixture(ScriptedProvider { turn ->
                if (++requests == 1) {
                    entered.complete(Unit)
                    observePreemptingControl().first()
                    assertTrue(hasValidPreemptingControl())
                    RequestFinish.Continue
                } else {
                    assertEquals(ResumeReason.ExecutionReconfigured, turn.resumeReason)
                    assertNull(turn.beforeInputsIndex)
                    assertEquals(ContinuationObligation.InterruptedWork, turn.continuationObligation)
                    assertEquals("/test/new", storage.getSettingsAt(storage.latestIndex()).cwd.path)
                    RequestFinish.Finish
                }
            }) { f ->
                f.store.enqueueControl(testAgent, steer("input"))
                val work = async { f.runtime.drainControls() }
                withTimeout(5_000) { entered.await() }
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg", null, Patch.WorkingDirectory("new")))
                withTimeout(5_000) { work.await() }
                assertEquals(2, requests)
                assertTrue(f.errors.isEmpty())
            }
        }
    }

    test("reconfiguration validates and atomically settles a parked await on success, and preserves it on rejection") {
        coroutineScope {
            // Rejection branch (R2): invalid workspace preserves parked await intact without invoking guard release or sampling.
            var validationCalls = 0
            val rejectingHooks = testHooks { _, _, _, _ ->
                validationCalls++
                ExecutionReconfigureHooks.Validation.Rejected(SwitchLlmRejection.InvalidWorkspace, "Not a directory")
            }
            fixture(ScriptedProvider { error("Rejected parked await must not sample") }, reconfigureHooks = rejectingHooks) { f ->
                val parked = pendingAwait("parked-reject")
                f.storage.append(UnstableSnapshot(listOf(parked)))
                val before = f.storage.currentHead()
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg-reject", before.revertClock, Patch.WorkingDirectory("new")))
                f.runtime.drainControls()
                assertEquals(before, f.storage.currentHead())
                assertEquals(listOf(parked), f.storage.getUnstableAtOrNull(before.headIndex))
                assertEquals(SwitchLlmRejection.InvalidWorkspace.name, f.errors.single().code)
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
                assertEquals(1, validationCalls)
            }

            // Success branch: settles parked await + settings at ONE index and resumes with ExecutionReconfigured & SettledWork.
            var appliedReleases = 0
            val turns = mutableListOf<ProviderTurn>()
            val acceptingHooks = testHooks { _, cwd, config, _ ->
                ExecutionReconfigureHooks.Validation.Accepted(cwd, config) { appliedReleases++ }
            }
            fixture(
                ScriptedProvider { turn ->
                    turns += turn
                    assertEquals("/test/new", storage.getSettingsAt(storage.latestIndex()).cwd.path)
                    append(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("resumed")), phase = MessagePhase.FinalAnswer)))
                    RequestFinish.Finish
                },
                reconfigureHooks = acceptingHooks,
            ) { f ->
                val parked = pendingAwait("parked-apply")
                val parkedIndex = f.storage.append(UnstableSnapshot(listOf(parked)))
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg-apply", f.storage.currentHead().revertClock, Patch.WorkingDirectory("new")))
                f.runtime.drainControls()
                val switchGroup = f.storage.getCommitExact(parkedIndex + 1).map { it.commit }
                assertEquals(UnstableSnapshot(emptyList()), switchGroup[0])
                val settled = assertIs<StableAwait>(switchGroup[1])
                assertEquals(parked.callId, settled.callId)
                assertContains(assertIs<StableAwaitEventResult.Failure>(settled.result).message, "reconfiguration")
                assertEquals("/test/new", assertIs<KodexAgentSettings>(switchGroup[2]).cwd.path)
                assertEquals(1, turns.size)
                assertEquals(ResumeReason.ExecutionReconfigured, turns.single().resumeReason)
                assertNull(turns.single().beforeInputsIndex)
                assertEquals(ContinuationObligation.SettledWork, turns.single().continuationObligation)
                assertEquals(1, appliedReleases)
                assertTrue(f.errors.isEmpty())
                assertEquals(TurnState.NotActive, f.store.getTurnState(testAgent))
            }
        }
    }

    test("the normalized binding is committed with the guard held and the callback runs after release") {
        coroutineScope {
            val calls = mutableListOf<String>()
            val normalized = testSettings.cwd.copy(path = "/normalized")
            val backing = InMemoryKodexAgentStorage(testSettings, testAgent)
            val initial = backing.getSettingsAt(backing.latestIndex())
            val sourceConfig = (initial.runner as AgentRunnerSettings.Responses).providerConfig
            val config = sourceConfig.copy(providerId = "normalized")
            val cursor = ContinuationCursor.Responses(sourceConfig.providerId, sourceConfig.model, initial.cwd, turnState = "test-cursor")
            backing.append(
                StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer),
                StableContinuation(cursor, backing.currentHead().revertClock.value),
            )
            val storage = object : MutableKodexAgentStorage by backing {
                override suspend fun commitIfAt(
                    revertClock: RevertClock,
                    turnClock: TurnClock,
                    mainTrackIndex: MainTrackCommitIndex?,
                    commits: List<AgentCommit>,
                    timestamp: Instant,
                    replayThrough: Int?,
                    expectedLeaseId: String?,
                    pendingDrafts: List<io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft>?,
                    sourceEventIds: Map<Int, String>,
                ): Int {
                    assertEquals(listOf("validate"), calls)
                    return backing.commitIfAt(
                        revertClock, turnClock, mainTrackIndex, commits, timestamp, replayThrough, expectedLeaseId, pendingDrafts, sourceEventIds,
                    ).also { calls += "commit" }
                }
            }
            val hooks = object : ExecutionReconfigureHooks by testHooks({ previous, cwd, _, continuation ->
                assertEquals(initial, previous)
                assertEquals("/test/requested", cwd.path)
                assertEquals(cursor, continuation)
                calls += "validate"
                ExecutionReconfigureHooks.Validation.Accepted(normalized, config) { calls += "release" }
            }) {
                override suspend fun onReconfigured(
                    agentId: AgentId, previous: KodexAgentSettings, applied: KodexAgentSettings, continuationReused: Boolean,
                ) {
                    assertEquals(listOf("validate", "commit", "release"), calls)
                    assertEquals(testAgent, agentId)
                    assertEquals(initial, previous)
                    assertEquals(normalized, applied.cwd)
                    assertEquals(config, applied.runner.providerConfig)
                    assertEquals(applied, backing.getSettingsAt(backing.latestIndex()))
                    assertFalse(continuationReused)
                    calls += "callback"
                }
            }
            fixture(ScriptedProvider { error("Idle configuration must not sample") }, storage = storage, reconfigureHooks = hooks) { f ->
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg", null, Patch.WorkingDirectory("requested")))
                f.runtime.drainControls()
                assertEquals(listOf("validate", "commit", "release", "callback"), calls)
                assertTrue(f.errors.isEmpty())
            }
        }
    }

    test("hook rejection preserves history and a switch rejection still releases the guard") {
        coroutineScope {
            for (accept in listOf(false, true)) {
                var releases = 0
                val hooks = testHooks { _, cwd, _, _ ->
                    if (accept) ExecutionReconfigureHooks.Validation.Accepted(
                        cwd, AgentProviderConfig.Acp("unavailable"),
                    ) { releases++ }
                    else ExecutionReconfigureHooks.Validation.Rejected(SwitchLlmRejection.InvalidWorkspace, "Not a directory")
                }
                fixture(ScriptedProvider { error("Idle configuration must not sample") }, reconfigureHooks = hooks) { f ->
                    val before = f.storage.currentHead()
                    // ACP target has no provider in this fixture.
                    val target = ExecutionConfigurationIntent.Target(testSettings.cwd, ExecutionRunnerTarget.Acp("unavailable"))
                    f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg", null, target))
                    f.runtime.drainControls()
                    assertEquals(before, f.storage.currentHead())
                    assertEquals(if (accept) 1 else 0, releases)
                    val error = f.errors.single()
                    assertEquals(if (accept) "TargetUnavailable" else "InvalidWorkspace", error.code)
                    if (!accept) assertEquals("Not a directory", error.message)
                }
            }
        }
    }

    test("cancellation during the switch attempt releases the admission guard without committing") {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            var releases = 0
            val hooks = testHooks { _, cwd, config, _ ->
                ExecutionReconfigureHooks.Validation.Accepted(cwd, config) { releases++ }
            }
            val delegate = ScriptedProvider { error("Idle configuration must not sample") }
            val provider = object : AgentLlmProvider by delegate {
                override val switchCodec = object : SwitchCodec by delegate.switchCodec {
                    override suspend fun validateReplay(
                        replay: SwitchReplayInput, target: SwitchLlmRequest,
                        targetSettings: KodexAgentSettings, nativeCheckpointProviderId: String?,
                    ): Nothing {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
            }
            fixture(provider, reconfigureHooks = hooks) { f ->
                val before = f.storage.currentHead()
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg", null, Patch.WorkingDirectory("new")))
                val worker = async { f.runtime.drainControls() }
                withTimeout(5_000) { entered.await() }
                worker.cancel()
                assertFailsWith<CancellationException> { worker.await() }
                assertEquals(1, releases)
                assertEquals(before, f.storage.currentHead())
                assertTrue(f.errors.isEmpty())
            }
        }
    }

    test("ACP multi-option and single-option patches use the same guarded switch without sampling") {
        coroutineScope {
            val config = AgentProviderConfig.Acp("profile", mapOf("old" to "remove", "mode" to "slow"))
            val storage = InMemoryKodexAgentStorage(testSettings.copy(runner = AgentRunnerSettings.Acp(config)), testAgent)
            val cursor = ContinuationCursor.Acp(config.clientConfigId, testSettings.cwd, "external")
            storage.append(
                StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer),
                StableContinuation(cursor, storage.currentHead().revertClock.value),
            )
            val delegate = ScriptedProvider { error("Idle ACP configuration must not sample") }
            val provider = object : AgentLlmProvider by delegate {
                override val switchCodec = object : SwitchCodec by delegate.switchCodec {
                    override suspend fun canReuseContinuation(
                        source: KodexAgentSettings, continuation: ContinuationCursor, target: SwitchLlmRequest,
                    ): Boolean = continuation == cursor && target.cwd == source.cwd
                }
            }
            val validated = mutableListOf<AgentProviderConfig>()
            val appliedConfigs = mutableListOf<AgentProviderConfig>()
            val hooks = object : ExecutionReconfigureHooks by testHooks({ _, cwd, target, continuation ->
                assertEquals(cursor, continuation)
                validated += target
                ExecutionReconfigureHooks.Validation.Accepted(cwd, target)
            }) {
                override suspend fun onReconfigured(
                    agentId: AgentId, previous: KodexAgentSettings, applied: KodexAgentSettings, continuationReused: Boolean,
                ) {
                    assertTrue(continuationReused)
                    appliedConfigs += applied.runner.providerConfig
                }
            }
            fixture(storage = storage, reconfigureHooks = hooks, acpFactory = AcpProviderFactory { _, _, _, _ -> provider }) { f ->
                val crossEnvironment = Patch.Workspace(testSettings.cwd.copy(environmentId = "other"))
                val before = f.storage.currentHead()
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("workspace", null, crossEnvironment))
                f.runtime.drainControls()
                assertEquals(before, f.storage.currentHead())
                assertEquals(SwitchLlmRejection.AcpEnvironmentMismatch.name, f.errors.single().code)
                assertTrue(validated.isEmpty())
                val multi = Patch.AcpOptions(mapOf("old" to null, "mode" to "fast", "added" to "yes"))
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("multi", null, multi))
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("single", null, Patch.AcpOption("mode", "safe")))
                f.runtime.drainControls()
                val expected = listOf(
                    config.copy(configOverrides = mapOf("mode" to "fast", "added" to "yes")),
                    config.copy(configOverrides = mapOf("mode" to "safe", "added" to "yes")),
                )
                assertEquals<List<AgentProviderConfig>>(expected, validated)
                assertEquals(validated, appliedConfigs)
                assertEquals(expected.last(), f.storage.getSettingsAt(f.storage.latestIndex()).runner.providerConfig)
                assertEquals(1, f.errors.size)
            }
        }
    }

    test("a recovery Resume whose inference already finished does not sample again") {
        coroutineScope {
            fixture(ScriptedProvider { error("Completed work must not replay") }) { f ->
                val input = f.storage.append(steer("input").events.single())
                f.storage.append(StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer))
                f.store.enqueueControl(testAgent, TurnControl.Resume("recovery", interruptedAtIndex = input))
                f.runtime.drainControls()
                val head = f.storage.currentHead()
                assertEquals(AgentState.AssistantFinal, f.storage.getStateAt(head.revertClock, head.headIndex))
            }
        }
    }

    test("Q1: safepoint drains queued Steers and ReconfigureExecution before sampling once") {
        coroutineScope {
            val sampledRanges = mutableListOf<List<String>>()
            var sampledModel: OpenAiModelId? = null
            val provider = ScriptedProvider { turn ->
                val b = requireNotNull(turn.beforeInputsIndex)
                val frontier = currentFrontier()
                sampledRanges += storage.getCommitsIn(
                    (b + 1)..frontier.mainTrackIndex,
                    AgentCommitType.InboundSteerTypes,
                    frontier.revertClock,
                ).mapNotNull { it.commit as? StableUserMessage }
                    .map { it.content.filterIsInstance<ContentItem.InputText>().single().text }
                sampledModel = (storage.getSettingsAt(frontier.mainTrackIndex).runner as AgentRunnerSettings.Responses).providerConfig.model
                append(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("coalesced")), phase = MessagePhase.FinalAnswer)))
                RequestFinish.Finish
            }
            fixture(provider) { f ->
                val epoch = f.storage.currentHead().revertClock
                f.store.enqueueControl(testAgent, steer("msg-1"))
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("reconf", epoch, Patch.Model(OpenAiModelId("coalesced-model"))))
                f.store.enqueueControl(testAgent, steer("msg-2"))
                f.store.enqueueControl(testAgent, steer("msg-3"))
                f.runtime.drainControls()
                assertEquals(listOf(listOf("msg-1", "msg-2", "msg-3")), sampledRanges)
                assertEquals(OpenAiModelId("coalesced-model"), sampledModel)
                assertTrue(f.errors.isEmpty())
            }
        }
    }

    test("Q2: mixed objective+user Steer bypasses provider precheck and offline user Steer preserves strict FIFO") {
        coroutineScope {
            val objective = StableTerminalExitedEvent(sessionId = 9, name = "build", command = "build", exitCode = 0)
            val userMsg = StableUserMessage(listOf(ContentItem.InputText("follow-up")))

            // Mixed Steer [E, U] persists without calling beforeConsumeSteer.
            run {
                var precheckCalls = 0
                var sampled = 0
                val provider = object : ScriptedProvider({
                    sampled++
                    append(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("ok")), phase = MessagePhase.FinalAnswer)))
                    RequestFinish.Finish
                }) {
                    override suspend fun beforeConsumeSteer(host: ProviderHost, settings: KodexAgentSettings) {
                        precheckCalls++
                        throw RecoverableTurnInterruptionException("offline")
                    }
                }
                fixture(provider) { f ->
                    val epoch = f.storage.currentHead().revertClock
                    f.store.enqueueControl(testAgent, TurnControl.Steer("mixed", epoch, listOf(objective, userMsg)))
                    f.runtime.drainControls()
                    assertEquals(0, precheckCalls)
                    assertEquals(1, sampled)
                    val persisted = f.storage.getCommitsIn(0..f.storage.latestIndex(), AgentCommitType.InboundSteerTypes).map { it.commit }
                    assertEquals(listOf<AgentCommit>(objective, userMsg), persisted)
                }
            }

            // Offline [E1, U, E2]: E1 persists, U fails precheck without dequeueing U or E2, preserving FIFO [U, E2].
            run {
                val e1 = StableTerminalExitedEvent(sessionId = 10, name = "t1", command = "t1", exitCode = 0)
                val e2 = StableTerminalExitedEvent(sessionId = 11, name = "t2", command = "t2", exitCode = 0)
                val provider = object : ScriptedProvider({ error("Must not sample while offline") }) {
                    override suspend fun beforeConsumeSteer(host: ProviderHost, settings: KodexAgentSettings) {
                        throw RecoverableTurnInterruptionException("environment offline")
                    }
                }
                fixture(provider) { f ->
                    val epoch = f.storage.currentHead().revertClock
                    val uCmd = steer("u-offline")
                    val e2Cmd = TurnControl.Steer("e2", epoch, listOf(e2))
                    f.store.enqueueControl(testAgent, TurnControl.Steer("e1", epoch, listOf(e1)))
                    f.store.enqueueControl(testAgent, uCmd)
                    f.store.enqueueControl(testAgent, e2Cmd)
                    assertFailsWith<RecoverableTurnInterruptionException> { f.runtime.drainControls() }
                    assertEquals(
                        listOf<AgentCommit>(e1),
                        f.storage.getCommitsIn(0..f.storage.latestIndex(), AgentCommitType.InboundSteerTypes).map { it.commit },
                    )
                    assertEquals(listOf("u-offline", "e2"), f.store.listControlsWithVersion(testAgent).commands.map { it.commandId })
                }
            }
        }
    }

    test("Q3: valid Revert preempts in-flight sampling and parks; invalid Revert rejects without dropping obligations") {
        coroutineScope {
            // Case 1: Valid Revert preempts sampling cleanly and parks without re-sampling.
            run {
                val entered = CompletableDeferred<Unit>()
                var samples = 0
                fixture(ScriptedProvider {
                    if (++samples == 1) {
                        entered.complete(Unit)
                        observePreemptingControl().first()
                        assertTrue(hasValidPreemptingControl())
                        RequestFinish.Continue
                    } else {
                        error("Revert must park without re-sampling")
                    }
                }) { f ->
                    f.store.enqueueControl(testAgent, steer("work"))
                    val worker = async { f.runtime.drainControls() }
                    withTimeout(5_000) { entered.await() }
                    val epoch = f.storage.currentHead().revertClock
                    f.store.enqueueControl(testAgent, TurnControl.Revert("rev-preempt", epoch, untilExclusive = 1))
                    withTimeout(5_000) { worker.await() }
                    assertEquals(1, samples)
                    assertEquals(RevertClock(epoch.value + 1L), f.storage.currentHead().revertClock)
                    assertEquals(0, f.storage.currentHead().headIndex)
                    assertTrue(f.errors.isEmpty())
                }
            }

            // Case 2: Invalid Revert boundary rejects with INVALID_PAYLOAD while retaining prior Steer obligations.
            run {
                var samples = 0
                fixture(ScriptedProvider { turn ->
                    samples++
                    assertTrue(turn.beforeInputsIndex != null)
                    append(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("ok")), phase = MessagePhase.FinalAnswer)))
                    RequestFinish.Finish
                }) { f ->
                    val epoch = f.storage.currentHead().revertClock
                    f.store.enqueueControl(testAgent, steer("keep-me"))
                    f.store.enqueueControl(testAgent, TurnControl.Revert("bad-rev", epoch, untilExclusive = 999))
                    f.runtime.drainControls()
                    assertEquals(1, samples)
                    assertEquals(listOf("INVALID_PAYLOAD"), f.errors.map { it.code })
                }
            }
        }
    }

    test("Q4: effective preempting head penetrates stale/empty/unmatched no-ops and stops on valid barriers") {
        coroutineScope {
            // Penetrates stale-epoch Steer, stale-epoch FailTurn, empty Steer, and unmatched AwaitTimeout to find trailing valid Steer.
            run {
                val entered = CompletableDeferred<Unit>()
                val checkReady = CompletableDeferred<Unit>()
                var observedPreempt = false
                var samples = 0
                fixture(ScriptedProvider {
                    if (++samples == 1) {
                        entered.complete(Unit)
                        checkReady.await()
                        observedPreempt = hasValidPreemptingControl()
                        RequestFinish.Continue
                    } else {
                        append(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer)))
                        RequestFinish.Finish
                    }
                }) { f ->
                    val epoch = f.storage.currentHead().revertClock
                    val staleEpoch = RevertClock(epoch.value + 5L)
                    f.store.enqueueControl(testAgent, steer("initial"))
                    val worker = async { f.runtime.drainControls() }
                    withTimeout(5_000) { entered.await() }
                    val staleSteer = steer("stale-steer").copy(targetEpoch = staleEpoch)
                    val staleFail = TurnControl.FailTurn("stale-fail", staleEpoch, "old")
                    val emptySteer = TurnControl.Steer("empty-steer", epoch, emptyList())
                    val unmatchedTimeout = TurnControl.AwaitTimeout("unmatched-timeout", epoch, "nonexistent")
                    val trailingSteer = steer("real-trailing-steer")
                    assertEquals(
                        trailingSteer,
                        effectivePreemptingHead(listOf(staleSteer, staleFail, emptySteer, unmatchedTimeout, trailingSteer), epoch),
                    )
                    assertTrue(
                        isPreemptingControl(
                            effectivePreemptingHead(listOf(staleSteer, staleFail, emptySteer, unmatchedTimeout, trailingSteer), epoch),
                        ),
                    )
                    assertFalse(
                        isPreemptingControl(
                            effectivePreemptingHead(listOf(emptySteer, TurnControl.Compact("c", epoch), trailingSteer), epoch),
                        ),
                    )
                    f.store.enqueueControl(testAgent, staleSteer)
                    f.store.enqueueControl(testAgent, staleFail, ControlDeduplicationScope.System)
                    f.store.enqueueControl(testAgent, unmatchedTimeout)
                    f.store.enqueueControl(testAgent, trailingSteer)
                    checkReady.complete(Unit)
                    withTimeout(5_000) { worker.await() }
                    assertTrue(observedPreempt)
                    assertEquals(2, samples)
                }
            }

            // Stops on valid barriers: FailTurn, Compact, ClearPending, Resume.
            for (barrierKind in listOf("fail_turn", "compact", "clear_pending", "resume")) {
                val entered = CompletableDeferred<Unit>()
                val checkReady = CompletableDeferred<Unit>()
                var observedPreempt = true
                fixture(ScriptedProvider {
                    entered.complete(Unit)
                    checkReady.await()
                    observedPreempt = hasValidPreemptingControl()
                    append(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer)))
                    RequestFinish.Finish
                }) { f ->
                    val epoch = f.storage.currentHead().revertClock
                    f.store.enqueueControl(testAgent, steer("initial"))
                    val worker = async { f.runtime.drainControls() }
                    withTimeout(5_000) { entered.await() }
                    when (barrierKind) {
                        "fail_turn" -> f.store.enqueueControl(
                            testAgent, TurnControl.FailTurn("valid-fail", epoch, "fail"), ControlDeduplicationScope.System,
                        )
                        "compact" -> f.store.enqueueControl(testAgent, TurnControl.Compact("valid-compact", epoch))
                        "clear_pending" -> f.store.enqueueControl(testAgent, TurnControl.ClearPending("valid-clear", epoch))
                        "resume" -> f.store.enqueueControl(testAgent, TurnControl.Resume("valid-resume", epoch))
                    }
                    f.store.enqueueControl(testAgent, steer("behind-barrier"))
                    checkReady.complete(Unit)
                    withTimeout(5_000) { worker.await() }
                    assertFalse(observedPreempt, "Valid $barrierKind barrier must block preemption")
                }
            }
        }
    }

    test("Q5: ClearPending clears armed obligations before Resume re-reads phase, and post-commit reconfigure hook failures are not reported as rejections") {
        coroutineScope {
            // ClearPending + Resume re-reads UserMessage phase and samples once with beforeInputsIndex == null.
            run {
                val seenBeforeInputs = mutableListOf<Int?>()
                fixture(ScriptedProvider { turn ->
                    seenBeforeInputs += turn.beforeInputsIndex
                    append(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("ok")), phase = MessagePhase.FinalAnswer)))
                    RequestFinish.Finish
                }) { f ->
                    val epoch = f.storage.currentHead().revertClock
                    f.store.enqueueControl(testAgent, steer("before-clear"))
                    f.store.enqueueControl(testAgent, TurnControl.ClearPending("clear", epoch))
                    f.store.enqueueControl(testAgent, TurnControl.Resume("resume-after-clear", epoch))
                    f.runtime.drainControls()
                    assertEquals(listOf<Int?>(null), seenBeforeInputs)
                    assertTrue(f.errors.isEmpty())
                }
            }

            // ReconfigureExecution onReconfigured hook failure after commit escapes without publishing a rejection error.
            run {
                val hooks = object : ExecutionReconfigureHooks by testHooks({ _, cwd, config, _ ->
                    ExecutionReconfigureHooks.Validation.Accepted(cwd, config)
                }) {
                    override suspend fun onReconfigured(
                        agentId: AgentId, previous: KodexAgentSettings, applied: KodexAgentSettings, continuationReused: Boolean,
                    ) {
                        throw IllegalStateException("post-commit notification failed")
                    }
                }
                fixture(ScriptedProvider { error("Idle reconfigure must not sample") }, reconfigureHooks = hooks) { f ->
                    val epoch = f.storage.currentHead().revertClock
                    f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("reconf", epoch, Patch.Model(OpenAiModelId("applied-model"))))
                    assertFailsWith<IllegalStateException> { f.runtime.drainControls() }
                    val persisted = (f.storage.getSettingsAt(f.storage.latestIndex()).runner as AgentRunnerSettings.Responses).providerConfig.model
                    assertEquals(OpenAiModelId("applied-model"), persisted)
                    assertEquals(listOf("EXECUTION_FAILED"), f.errors.map { it.code })
                    assertContains(f.errors.single().message, "committed")
                    assertContains(f.errors.single().message, "handoff failed")
                }
            }

            // R2 + R9: Direct switchLlm rejection leaves ToolPending intact; live publishTurnError failure on rejected
            // ReconfigureExecution must NOT escalate into failActiveTurn or clear pending waits.
            run {
                val pendingTool = PendingPlanUpdate("plan-keep", arguments = UpdatePlanArgs(plan = listOf(PlanItemArg("Keep", StepStatus.InProgress))))
                val rejectingCodec = object : SwitchCodec {
                    override suspend fun canReuseContinuation(source: KodexAgentSettings, continuation: ContinuationCursor, target: SwitchLlmRequest) = false
                    override suspend fun validateReplay(
                        replay: SwitchReplayInput, target: SwitchLlmRequest, targetSettings: KodexAgentSettings, nativeCheckpointProviderId: String?,
                    ) = SwitchReplayRejection(SwitchReplayFailure.ContextBudgetExceeded, "over budget")
                }
                fixture(ScriptedProvider { error("Direct switch must not sample") }) { f ->
                    val parkedIdx = f.storage.append(UnstableSnapshot(listOf(pendingTool)))
                    val rejected = assertIs<SwitchLlmResult.Rejected>(
                        f.runtime.switchLlm(
                            SwitchLlmRequest(testSettings.cwd, (testSettings.runner as AgentRunnerSettings.Responses).providerConfig.copy(model = OpenAiModelId("other"))),
                            rejectingCodec,
                        ),
                    )
                    assertEquals(SwitchLlmRejection.MigrationFailed, rejected.reason)
                    assertEquals(listOf(pendingTool), f.storage.getUnstableAtOrNull(f.storage.latestIndex()))
                    assertEquals(parkedIdx, f.storage.latestIndex())
                }

                InMemoryTurnStore().use { rawStore ->
                    mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }.use { client ->
                        ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))).use { catalog ->
                            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
                            val awaitRecord = pendingAwait("await-keep-on-error-publish-fail")
                            val parkedIdx = storage.append(UnstableSnapshot(listOf(awaitRecord)))
                            val failingErrorStore = object : TurnStore by rawStore {
                                override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
                                    throw IllegalStateException("live turn error bus down")
                                }
                            }
                            val rejectingHooks = testHooks { _, _, _, _ ->
                                ExecutionReconfigureHooks.Validation.Rejected(SwitchLlmRejection.InvalidWorkspace, "bad dir")
                            }
                            val runtime = runtimeForTest(
                                storage = storage,
                                store = failingErrorStore,
                                catalog = catalog,
                                client = client,
                                provider = ScriptedProvider { error("Rejected switch must not sample") },
                                reconfigureHooks = rejectingHooks,
                            )
                            rawStore.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg-err", storage.currentHead().revertClock, Patch.WorkingDirectory("bad")))
                            runtime.drainControls()
                            assertEquals(parkedIdx, storage.latestIndex())
                            assertEquals(listOf(awaitRecord), storage.getUnstableAtOrNull(parkedIdx))
                            assertTrue(storage.getCommitsIn(0..storage.latestIndex(), setOf(AgentCommitType.Error)).isEmpty())
                        }
                    }
                }
            }

            // R9: reconcileBeforeCommit runs strictly AFTER validateReplay and invokes onCommitFailed compensation when commit fails.
            run {
                val calls = mutableListOf<String>()
                var releases = 0
                val backing = InMemoryKodexAgentStorage(testSettings, testAgent)
                val failingStorage = object : MutableKodexAgentStorage by backing {
                    override suspend fun commitIfAt(
                        revertClock: RevertClock,
                        turnClock: TurnClock,
                        mainTrackIndex: MainTrackCommitIndex?,
                        commits: List<AgentCommit>,
                        timestamp: Instant,
                        replayThrough: Int?,
                        expectedLeaseId: String?,
                        pendingDrafts: List<io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft>?,
                        sourceEventIds: Map<Int, String>,
                    ): Int {
                        calls += "commit-fail"
                        throw io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException(
                            turnClock, mainTrackIndex, backing.currentMainTrackFrontier(), expectedReplayThrough = replayThrough, actualHeadIndex = backing.currentHead().headIndex + 1,
                        )
                    }
                }
                val delegate = ScriptedProvider { error("Rejected switch must not sample") }
                val provider = object : AgentLlmProvider by delegate {
                    override val switchCodec = object : SwitchCodec by delegate.switchCodec {
                        override suspend fun validateReplay(
                            replay: SwitchReplayInput, target: SwitchLlmRequest, targetSettings: KodexAgentSettings, nativeCheckpointProviderId: String?,
                        ): SwitchReplaySelection {
                            calls += "validateReplay"
                            return SwitchReplaySelection(replay.incremental != null)
                        }
                    }
                }
                val hooks = object : ExecutionReconfigureHooks by testHooks({ _, cwd, cfg, _ ->
                    calls += "validateAndNormalize"
                    ExecutionReconfigureHooks.Validation.Accepted(cwd, cfg) { releases++; calls += "releaseGuard" }
                }) {
                    override suspend fun reconcileBeforeCommit(
                        agentId: AgentId, previous: KodexAgentSettings, target: KodexAgentSettings,
                        continuation: ContinuationCursor?, continuationReused: Boolean,
                    ): ExecutionReconfigureHooks.ReconcileResult {
                        calls += "reconcileBeforeCommit"
                        return ExecutionReconfigureHooks.ReconcileResult.Ready(
                            onCommitFailed = { unknown -> calls += "compensate:unknown=$unknown" },
                        )
                    }
                }
                fixture(provider, storage = failingStorage, reconfigureHooks = hooks) { f ->
                    f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg-drift", backing.currentHead().revertClock, Patch.Model(OpenAiModelId("m2"))))
                    f.runtime.drainControls()
                    assertEquals(
                        listOf("validateAndNormalize", "validateReplay", "reconcileBeforeCommit", "commit-fail", "compensate:unknown=false", "releaseGuard"),
                        calls,
                    )
                    assertEquals(1, releases)
                    assertEquals(listOf(SwitchLlmRejection.FrontierChanged.name), f.errors.map { it.code })
                }
            }

            // R10: Idle AssistantFinal, Compacted, Error, and equivalent no-op on AwaitPending never self-activate or break waits.
            run {
                for (idleCommit in listOf<AgentCommit>(
                    StableAssistantMessage(listOf(ContentItem.OutputText("final")), phase = MessagePhase.FinalAnswer),
                    StableSummaryCompaction("compacted summary"),
                    StableError("prior failure"),
                )) {
                    fixture(ScriptedProvider { error("Idle $idleCommit must not self-activate on reconfigure") }) { f ->
                        f.storage.append(idleCommit)
                        f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg-idle", f.storage.currentHead().revertClock, Patch.Model(OpenAiModelId("m-idle"))))
                        f.runtime.drainControls()
                        assertEquals(OpenAiModelId("m-idle"), (f.storage.getSettingsAt(f.storage.latestIndex()).runner as AgentRunnerSettings.Responses).providerConfig.model)
                        assertTrue(f.errors.isEmpty())
                    }
                }

                // Equivalent no-op ReconfigureExecution on parked AwaitPending preserves wait, writes nothing, skips onReconfigured.
                var onReconfiguredCalls = 0
                val hooks = object : ExecutionReconfigureHooks by ExecutionReconfigureHooks.NoOp {
                    override suspend fun onReconfigured(
                        agentId: AgentId, previous: KodexAgentSettings, applied: KodexAgentSettings, continuationReused: Boolean,
                    ) {
                        onReconfiguredCalls++
                    }
                }
                fixture(ScriptedProvider { error("No-op reconfigure must not sample") }, reconfigureHooks = hooks) { f ->
                    val parked = pendingAwait("noop-await")
                    val beforeIdx = f.storage.append(UnstableSnapshot(listOf(parked)))
                    f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("cfg-noop", f.storage.currentHead().revertClock, Patch.Model(OpenAiModelId("test-model"))))
                    f.runtime.drainControls()
                    assertEquals(beforeIdx, f.storage.latestIndex())
                    assertEquals(listOf(parked), f.storage.getUnstableAtOrNull(beforeIdx))
                    assertEquals(0, onReconfiguredCalls)
                    assertTrue(f.errors.isEmpty())
                }
            }
        }
    }
}

private fun testHooks(
    validate: suspend (KodexAgentSettings, AgentCwd, AgentProviderConfig, ContinuationCursor?) -> ExecutionReconfigureHooks.Validation,
) = object : ExecutionReconfigureHooks {
    override suspend fun validateAndNormalize(
        agentId: AgentId, previous: KodexAgentSettings, targetCwd: AgentCwd,
        targetConfig: AgentProviderConfig, continuation: ContinuationCursor?,
        explicit: ResponsesExplicitFields, responsesOptions: ResponsesExecutionOptions?,
    ) = validate(previous, targetCwd, targetConfig, continuation)
}
