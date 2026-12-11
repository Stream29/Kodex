package io.github.stream29.kodex.agentsession.inmemory

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserver
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserverContext
import io.github.stream29.kodex.agentruntime.contract.EventSelection
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTrigger
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.plus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val terminal = EnvironmentTerminalRef.random()
private val secondTerminal = EnvironmentTerminalRef.random()
private val running = AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Running)

val sessionAwaitEventTest by testSuite {
    test("terminal or user input parks without a lease or watchdog, then a terminal edge wakes one fresh runner") {
        val clock = FixtureClock()
        awaitFixture(listOf("terminal" to terminalWait(AwaitEventInput.UserMessage)), clock = clock) { repo, id, storage, requests ->
            val fixtureJob = checkNotNull(currentCoroutineContext()[Job])
            val childrenBeforeDrain = fixtureJob.children.toSet()
            repo.drainControls(id)
            assertEquals(1, requests())
            val pending = assertIs<AgentState.AwaitPending>(storage.projectState())
            assertEquals("terminal", pending.events.single().callId)
            val parked = storage.currentMainTrackFrontier()
            assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))
            assertEquals(childrenBeforeDrain, fixtureJob.children.toSet())
            assertTrue(repo.turnStore.listControlsWithVersion(id).commands.isEmpty())
            assertTrue(storage.awaitResults().isEmpty())
            clock.instant += 30.seconds
            assertTrue(repo.turnStore.claimExpiredWatchdog().isEmpty())
            assertEquals(EventSelection.Pending, repo.eventRouter.observe(groupId(id, storage, "terminal")).first())

            repo.emitTerminalExit(terminal, exitCode = 18)
            repo.emitTerminalExit(terminal, exitCode = 19)
            val resume = assertIs<TurnControl.Resume>(repo.turnStore.listControlsWithVersion(id).commands.single())
            assertEquals(parked.revertClock, resume.targetEpoch)
            assertEquals(1, requests())
            assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))

            repo.drainControls(id)
            assertEquals(2, requests())
            assertEquals(parked.turnClock.value + 1, storage.currentMainTrackFrontier().turnClock.value)
            assertEquals(AgentState.AssistantFinal, storage.projectState())
            assertEquals(
                listOf(AwaitEventTrigger.TerminalExited(terminal, AwaitEventTrigger.TerminalExited.Status.Exited, 18)),
                storage.awaitResults().single().output().triggered,
            )
            assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))
            assertTrue(repo.turnStore.listControlsWithVersion(id).commands.isEmpty())
        }
    }

    test("a historical duplicated opaque ID with another event can still wake on a routed exit") {
        val exit = AwaitEventInput.TerminalExited(terminal)
        val wait = AwaitEventArguments(listOf(exit, exit, AwaitEventInput.UserMessage), "Wait for terminal or input")
        awaitFixture(listOf("duplicate" to wait), levels = emptyMap(), persisted = true) { repo, id, storage, requests ->
            repo.drainControls(id)
            assertEquals(0, requests())
            assertEquals("duplicate", assertIs<AgentState.AwaitPending>(storage.projectState()).events.single().callId)
            assertTrue(storage.awaitResults().isEmpty())

            repo.emitTerminalExit(terminal, exitCode = 3)
            assertIs<TurnControl.Resume>(repo.turnStore.listControlsWithVersion(id).commands.single())
            repo.drainControls(id)

            assertEquals(1, requests())
            assertEquals(
                listOf(AwaitEventTrigger.TerminalExited(terminal, AwaitEventTrigger.TerminalExited.Status.Exited, 3)),
                storage.awaitResults().single().output().triggered,
            )
        }
    }

    test("the first terminal edge wins even when its key was not listed first") {
        val wait = AwaitEventArguments(
            listOf(AwaitEventInput.TerminalExited(terminal), AwaitEventInput.TerminalExited(secondTerminal)),
            "Wait for either terminal",
        )
        awaitFixture(listOf("either" to wait)) { repo, id, storage, requests ->
            repo.drainControls(id)
            assertEquals("either", assertIs<AgentState.AwaitPending>(storage.projectState()).events.single().callId)
            assertEquals(EventSelection.Pending, repo.eventRouter.observe(groupId(id, storage, "either")).first())
            repo.emitTerminalExit(secondTerminal, exitCode = 12)
            repo.emitTerminalExit(terminal, exitCode = 13)
            assertIs<TurnControl.Resume>(repo.turnStore.listControlsWithVersion(id).commands.single())
            repo.drainControls(id)

            assertEquals(2, requests())
            assertEquals(
                listOf(AwaitEventTrigger.TerminalExited(secondTerminal, AwaitEventTrigger.TerminalExited.Status.Exited, 12)),
                storage.awaitResults().single().output().triggered,
            )
        }
    }

    test("already exited and disconnected levels complete immediately without another wakeup") {
        for ((level, expected) in listOf(
            AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Exited, exitCode = 7) to
                AwaitEventTrigger.TerminalExited.Status.Exited,
            AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Disconnected) to
                AwaitEventTrigger.TerminalExited.Status.Disconnected,
        )) {
            awaitFixture(
                listOf("ready" to terminalWait()),
                levels = mapOf(terminal to level),
            ) { repo, id, storage, requests ->
                repo.drainControls(id)
                assertEquals(2, requests())
                val output = storage.awaitResults().single().output()
                assertFalse(output.timedOut)
                assertEquals(listOf(AwaitEventTrigger.TerminalExited(terminal, expected, level.exitCode)), output.triggered)
                assertNull(repo.eventRouter.observe(groupId(id, storage, "ready")).first())
                assertTrue(repo.turnStore.listControlsWithVersion(id).commands.isEmpty())
                assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))
            }
        }
    }

    test("a running or unknown single terminal without a timeout fails without a router registration") {
        for (levels in listOf(mapOf(terminal to running), emptyMap())) {
            awaitFixture(listOf("unsafe" to terminalWait()), levels = levels) { repo, id, storage, requests ->
                repo.drainControls(id)
                assertEquals(2, requests())
                assertEquals(AgentState.AssistantFinal, storage.projectState())
                assertTerminalLint(storage.awaitResults().single())
                assertNull(repo.eventRouter.observe(groupId(id, storage, "unsafe")).first())
            }
        }
    }

    test("a historical duplicated single terminal cannot bypass the no-timeout lint") {
        val duplicate = terminalWait(AwaitEventInput.TerminalExited(terminal))
        awaitFixture(listOf("historic" to duplicate), persisted = true) { repo, id, storage, requests ->
            repo.drainControls(id)
            assertEquals(1, requests())
            val result = storage.awaitResults().single()
            assertEquals(duplicate, result.arguments)
            assertTerminalLint(result)
            assertNull(repo.eventRouter.observe(groupId(id, storage, "historic")).first())
        }
    }

    test("ask and schedule alternatives allow a running terminal wait to park without a timeout") {
        for (other in listOf(AwaitEventInput.AskUserAnswered, AwaitEventInput.ScheduleTriggered)) {
            awaitFixture(listOf("alternative" to terminalWait(other))) { repo, id, storage, requests ->
                repo.drainControls(id)
                assertEquals(1, requests())
                assertEquals("alternative", assertIs<AgentState.AwaitPending>(storage.projectState()).events.single().callId)
                assertEquals(EventSelection.Pending, repo.eventRouter.observe(groupId(id, storage, "alternative")).first())
            }
        }
    }

    test("the lint settles only the unsafe parallel call while the bounded wait parks and then times out") {
        val clock = FixtureClock()
        val safe = AwaitEventArguments(
            listOf(AwaitEventInput.TerminalExited(secondTerminal), AwaitEventInput.Timeout(1_000)),
            "Wait for the second terminal with a timeout",
        )
        awaitFixture(listOf("unsafe" to terminalWait(), "safe" to safe), clock = clock) { repo, id, storage, requests ->
            repo.drainControls(id)
            assertEquals(1, requests())
            val pending = assertIs<AgentState.AwaitPending>(storage.projectState()).events.single()
            assertEquals("safe", pending.callId)
            assertEquals(clock.instant + 1.seconds, pending.timeoutAt)
            assertTerminalLint(storage.awaitResults().single())
            assertNull(repo.eventRouter.observe(groupId(id, storage, "unsafe")).first())
            assertEquals(EventSelection.Pending, repo.eventRouter.observe(groupId(id, storage, "safe")).first())
            assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))

            clock.instant += 1.seconds
            repo.eventRouter.fireDue()
            repo.drainControls(id)
            assertEquals(2, requests())
            val results = storage.awaitResults()
            assertEquals(listOf("unsafe", "safe"), results.map { it.callId })
            assertTrue(results.last().output().timedOut)
            assertEquals(AgentState.AssistantFinal, storage.projectState())
        }
    }

    test("valid leading Steer completes a single running terminal wait before lint or registration") {
        awaitFixture(listOf("steered" to terminalWait()), persisted = true) { repo, id, storage, requests ->
            val followUp = userMessage("Follow up before the await is resolved")
            val epoch = storage.currentHead().revertClock
            repo.enqueue(id, TurnControl.Steer("follow-up", targetEpoch = epoch, events = listOf(followUp)))
            repo.drainControls(id)
            assertEquals(1, requests())
            val output = storage.awaitResults().single().output()
            assertTrue(output.triggered.isEmpty())
            assertFalse(output.timedOut)
            assertNull(repo.eventRouter.observe(groupId(id, storage, "steered")).first())
            assertTrue(storage.getCommitsIn(0..storage.latestIndex(), setOf(AgentCommitType.UserMessage)).any {
                it.commit == followUp
            })
        }
    }

    test("parallel awaits keep independent winners and resume only after the remaining call times out") {
        val clock = FixtureClock()
        val timeout = AwaitEventArguments(
            listOf(AwaitEventInput.TerminalExited(secondTerminal), AwaitEventInput.Timeout(1_000)),
            "Wait with timeout",
        )
        awaitFixture(listOf("event" to terminalWait(AwaitEventInput.UserMessage), "timeout" to timeout), clock = clock) { repo, id, storage, requests ->
            repo.drainControls(id)
            val pending = assertIs<AgentState.AwaitPending>(storage.projectState()).events.associateBy { it.callId }
            assertEquals(setOf("event", "timeout"), pending.keys)
            assertEquals(clock.instant + 1.seconds, pending.getValue("timeout").timeoutAt)
            assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))
            repo.eventRouter.fireDue()
            assertTrue(repo.turnStore.listControlsWithVersion(id).commands.isEmpty())

            repo.emitTerminalExit(terminal, exitCode = 5)
            assertIs<TurnControl.Resume>(repo.turnStore.listControlsWithVersion(id).commands.single())
            repo.drainControls(id)
            assertEquals(1, requests())
            assertEquals(listOf(pending.getValue("timeout")), assertIs<AgentState.AwaitPending>(storage.projectState()).events)
            val event = storage.awaitResults().single()
            assertEquals("event", event.callId)
            assertEquals(
                listOf(AwaitEventTrigger.TerminalExited(terminal, AwaitEventTrigger.TerminalExited.Status.Exited, 5)),
                event.output().triggered,
            )
            assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(id))

            clock.instant += 1.seconds
            repo.eventRouter.fireDue()
            repo.emitTerminalExit(secondTerminal, exitCode = 6)
            assertEquals(EventSelection.Won.Timeout, repo.eventRouter.observe(groupId(id, storage, "timeout")).first())
            assertIs<TurnControl.Resume>(repo.turnStore.listControlsWithVersion(id).commands.single())
            assertEquals(1, requests())
            repo.drainControls(id)

            assertEquals(2, requests())
            val results = storage.awaitResults()
            assertEquals(listOf("event", "timeout"), results.map { it.callId })
            assertEquals(event, results.first())
            val output = results.last().output()
            assertTrue(output.timedOut)
            assertTrue(output.triggered.isEmpty())
            assertEquals(AgentState.AssistantFinal, storage.projectState())
        }
    }

    test("queued user input settles a parked wait and cancels its event registration") {
        val wait = AwaitEventArguments(
            listOf(AwaitEventInput.TerminalExited(terminal), AwaitEventInput.UserMessage),
            "Wait for terminal or user input",
        )
        awaitFixture(listOf("wait" to wait)) { repo, id, storage, requests ->
            repo.drainControls(id)
            val group = groupId(id, storage, "wait")
            val followUp = userMessage("Follow up")
            repo.enqueue(id, TurnControl.Steer("follow-up", events = listOf(followUp)))
            repo.drainControls(id)
            assertEquals(2, requests())
            assertEquals(EventSelection.Cancelled, repo.eventRouter.observe(group).first())
            val output = storage.awaitResults().single().output()
            assertFalse(output.timedOut)
            assertTrue(output.triggered.isEmpty())
            assertTrue(storage.getCommitsIn(0..storage.latestIndex(), setOf(AgentCommitType.UserMessage)).any {
                it.commit == followUp
            })
            repo.eventRouter.emit("terminal:${terminal.value}:exited", JsonNull)
            assertTrue(repo.turnStore.listControlsWithVersion(id).commands.isEmpty())
        }
    }

    test("revert removes a parked call and prevents its old registration from waking the agent") {
        awaitFixture(listOf("reverted" to terminalWait(AwaitEventInput.UserMessage))) { repo, id, storage, requests ->
            repo.drainControls(id)
            val group = groupId(id, storage, "reverted")
            val before = storage.currentHead()
            repo.enqueue(id, TurnControl.Revert("revert-wait", before.revertClock, untilExclusive = 1))
            repo.drainControls(id)
            assertEquals(EventSelection.Cancelled, repo.eventRouter.observe(group).first())
            assertEquals(before.revertClock.value + 1, storage.currentHead().revertClock.value)
            assertEquals(AgentState.Empty, storage.projectState())
            assertTrue(storage.awaitResults().isEmpty())
            repo.eventRouter.emit("terminal:${terminal.value}:exited", JsonNull)
            assertTrue(repo.turnStore.listControlsWithVersion(id).commands.isEmpty())
            assertEquals(1, requests())
        }
    }

    test("agent_stopped uses level plus monotonic turnClock edge across multiple turns on the same revertClock") {
        coroutineScope {
            val turn2Entered = CompletableDeferred<Unit>()
            val releaseTurn2 = CompletableDeferred<Unit>()
            var waiterRequests = 0
            var targetRequests = 0
            var targetId: AgentId? = null
            val client = mockOpenAiClient {
                createResponse { request ->
                    val inputTexts = request.input.orEmpty().filterIsInstance<ResponseItem.Message>()
                        .flatMap { it.content }.filterIsInstance<ContentItem.InputText>().map { it.text }
                    if ("wait-for-target" in inputTexts || request.previousResponseId == "wait-1") {
                        if (++waiterRequests == 1) {
                            val args = AwaitEventArguments(
                                listOf(AwaitEventInput.AgentStopped(checkNotNull(targetId).value)),
                                "Wait for target stop",
                            )
                            flowOf(
                                ResponsesStreamEvent.OutputItemDone(0, ResponseItem.FunctionCall(
                                    name = "await_event", callId = "stop-wait", arguments = Json.encodeToString(args),
                                )),
                                ResponsesStreamEvent.Completed(Response(id = "wait-1", endTurn = false)),
                            )
                        } else {
                            flowOf(
                                ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Message(
                                    role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("observed-stop")),
                                )),
                                ResponsesStreamEvent.Completed(Response(id = "wait-2", endTurn = true)),
                            )
                        }
                    } else {
                        val turnNumber = ++targetRequests
                        flow {
                            if (turnNumber == 2) {
                                turn2Entered.complete(Unit)
                                releaseTurn2.await()
                            }
                            emit(ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Message(
                                role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("target-$turnNumber")),
                            )))
                            emit(ResponsesStreamEvent.Completed(Response(id = "target-$turnNumber", endTurn = true)))
                        }
                    }
                }
            }
            testKodexAgentDependencies(client).use { dependencies ->
                val repo = InMemoryKodexSessionRepository(dependencies)
                val target = repo.createInitialized(fixtureSettings("target")).also { targetId = it }
                val waiterId = repo.createInitialized(fixtureSettings("waiter"))
                val targetStorage = assertNotNull(repo.getAgentStorage(target))
                val waiterStorage = assertNotNull(repo.getAgentStorage(waiterId))

                // Turn 1 completes under revertClock = 1, emitting agent:<target>:turn:1:stopped.
                repo.enqueue(target, TurnControl.Steer("target-1", events = listOf(userMessage("turn 1"))))
                repo.drainControls(target)
                val afterTurn1 = targetStorage.currentMainTrackFrontier()

                // Turn 2 starts under the same revertClock (turnClock = 2).
                repo.enqueue(target, TurnControl.Steer("target-2", events = listOf(userMessage("turn 2"))))
                val turn2 = async { repo.drainControls(target) }
                try {
                    turn2Entered.await()
                    assertEquals(afterTurn1.revertClock, targetStorage.currentMainTrackFrontier().revertClock)
                    assertEquals(afterTurn1.turnClock.value + 1, targetStorage.currentMainTrackFrontier().turnClock.value)

                    // Waiter registers while target is in turn 2; turn 1's stopped edge must not satisfy it.
                    repo.enqueue(waiterId, TurnControl.Steer("waiter-1", events = listOf(userMessage("wait-for-target"))))
                    repo.drainControls(waiterId)
                    assertEquals(1, waiterRequests)
                    assertIs<AgentState.AwaitPending>(waiterStorage.projectState())
                    assertEquals(TurnState.NotActive, repo.turnStore.getTurnState(waiterId))
                    assertTrue(repo.turnStore.listControlsWithVersion(waiterId).commands.isEmpty())

                    // Turn 2 completes and emits turn:2:stopped, waking waiter without latching Won.
                    releaseTurn2.complete(Unit)
                    turn2.await()
                    assertIs<TurnControl.Resume>(repo.turnStore.listControlsWithVersion(waiterId).commands.single())

                    repo.drainControls(waiterId)
                    assertEquals(2, waiterRequests)
                    assertEquals(AgentState.AssistantFinal, waiterStorage.projectState())
                    assertEquals(
                        listOf(AwaitEventTrigger.AgentStopped(target.value, afterTurn1.revertClock.value)),
                        waiterStorage.awaitResults().single().output().triggered,
                    )
                    assertEquals(EventSelection.Cancelled, repo.eventRouter.observe(groupId(waiterId, waiterStorage, "stop-wait")).first())
                } finally {
                    releaseTurn2.complete(Unit)
                    turn2.cancelAndJoin()
                }
            }
        }
    }
}

private fun terminalWait(vararg alternatives: AwaitEventInput) =
    AwaitEventArguments(listOf(AwaitEventInput.TerminalExited(terminal), *alternatives), "Wait for terminal")

private fun assertTerminalLint(await: StableAwait) {
    val failure = assertIs<StableAwaitEventResult.Failure>(await.result)
    assertEquals("Awaiting only terminal ${terminal.value} can wait indefinitely. Add a timeout event.", failure.message)
}

private suspend fun awaitFixture(
    calls: List<Pair<String, AwaitEventArguments>>,
    levels: Map<EnvironmentTerminalRef, AwaitLifecycleObserver.Terminal> = mapOf(terminal to running, secondTerminal to running),
    clock: FixtureClock = FixtureClock(),
    persisted: Boolean = false,
    block: suspend (InMemoryKodexSessionRepository, AgentId, KodexAgentStorage, () -> Int) -> Unit,
) = coroutineScope {
    var requests = 0
    val client = mockOpenAiClient {
        createResponse {
            if (++requests == 1 && !persisted) {
                val output = calls.mapIndexed { index, (callId, args) ->
                    ResponsesStreamEvent.OutputItemDone(index.toLong(), ResponseItem.FunctionCall(
                        name = "await_event", callId = callId, arguments = Json.encodeToString(args),
                    ))
                }
                flowOf(*output.toTypedArray(), ResponsesStreamEvent.Completed(Response(id = "wait", endTurn = false)))
            } else {
                flowOf(
                    ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Message(
                        role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("done")),
                    )),
                    ResponsesStreamEvent.Completed(Response(id = "done", endTurn = true)),
                )
            }
        }
    }
    InMemoryTurnStore(nowMs = { clock.now().toEpochMilliseconds() }).use { turnStore ->
        testKodexAgentDependencies(client, clock = clock, turnStore = turnStore).use { dependencies ->
            val observer = object : AwaitLifecycleObserver {
                override suspend fun terminal(id: EnvironmentTerminalRef) = levels[id]
                override suspend fun agent(id: AgentId): AwaitLifecycleObserver.Agent? = null
                override fun observeTerminal(id: EnvironmentTerminalRef): Nothing =
                    error("The runner must read terminal levels without subscribing.")
                override fun observeAgent(id: AgentId): Nothing =
                    error("The runner must read agent levels without subscribing.")
            }
            val repo = (this + AwaitLifecycleObserverContext(observer)).InMemoryKodexSessionRepository(dependencies)
            val id = repo.createInitialized()
            val storage = assertNotNull(repo.storageOrNull(id))
            if (persisted) {
                // Historical rows enter through storage, not the strict decoder for new model calls.
                val pending = calls.map { (callId, args) ->
                    PendingAwait(callId, arguments = args, timeoutAt = args.timeoutAt(clock.now()))
                }
                storage.append(userMessage(), UnstableSnapshot(pending))
            } else {
                repo.enqueue(id, TurnControl.Steer("initial", events = listOf(userMessage())))
            }
            block(repo, id, storage) { requests }
        }
    }
}

private suspend fun InMemoryKodexSessionRepository.emitTerminalExit(id: EnvironmentTerminalRef, exitCode: Int) =
    eventRouter.emit("terminal:${id.value}:exited", JsonObject(mapOf("exitCode" to JsonPrimitive(exitCode))))

private suspend fun groupId(id: AgentId, storage: KodexAgentStorage, callId: String): String =
    UUID.nameUUIDFromBytes("${id.value}:${storage.currentHead().revertClock.value}:$callId".encodeToByteArray()).toString()

private suspend fun KodexAgentStorage.awaitResults() =
    getCommitsIn(0..latestIndex(), setOf(AgentCommitType.ToolAwaitEvent)).map { assertIs<StableAwait>(it.commit) }

private fun StableAwait.output(): AwaitEventOutput = assertIs<StableAwaitEventResult.Output>(result).value

private class FixtureClock(var instant: Instant = Instant.fromEpochSeconds(1_700_000_000)) : Clock {
    override fun now(): Instant = instant
}
