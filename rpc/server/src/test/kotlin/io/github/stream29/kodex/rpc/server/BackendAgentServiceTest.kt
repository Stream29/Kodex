@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentsession.contract.AgentCompletionResult
import io.github.stream29.kodex.agentsession.contract.AgentReopenResult
import io.github.stream29.kodex.agentsession.contract.InteractiveControlAdmissionResult
import io.github.stream29.kodex.agentsession.contract.SessionArchiveResult
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agenteventbus.AskUserAnswerTransaction
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentsession.contract.AgentForkCopy
import io.github.stream29.kodex.agentsession.contract.AgentForkRejected
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentCreationMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.contract.AskUserDisabledException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.rpc.contract.http.AgentStatePosition
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.AgentCompletionReceipt
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentReopenReceipt
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

val backendAgentServiceTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("all six Turn mutations preserve caller identity, deduplicate, and detect payload conflicts") { runTest {
        withAgentServices { f ->
            val id = f.root
            val epoch = f.agent.getHead(id).revertClock
            val submit = TurnControlRequests.Submit("submit", listOf(ContentItem.InputText("hello")), epoch)
            val workspace = ExecutionConfigurationIntent.Patch.Workspace(AgentCwd("other-env", "/work"))
            val operations = listOf<Pair<String, suspend () -> TurnControlAccepted>>(
                "submit" to { f.agent.submit(id, submit) },
                "resume" to { f.agent.resume(id, TurnControlRequests.AtEpoch("resume", epoch)) },
                "compact" to { f.agent.compact(id, TurnControlRequests.AtEpoch("compact", epoch)) },
                "switch" to { f.agent.switchLlm(id, TurnControlRequests.SwitchLlm("switch", epoch, workspace)) },
                "revert" to { f.agent.revertTo(id, TurnControlRequests.RevertTo("revert", epoch, 1)) },
                "clear" to { f.agent.clearPending(id, TurnControlRequests.AtEpoch("clear", epoch)) },
            )
            for ((commandId, send) in operations) repeat(2) { assertEquals(TurnControlAccepted(commandId), send()) }
            assertTrue(StatelessAgentRoutes.controls.all { it.status == 202 })
            val queue = f.agent.observeControlsSnapshot(id).first()
            assertEquals(operations.map { it.first }, queue.commands.map { it.commandId })
            assertTrue(queue.commands.all { it.targetEpoch == epoch })
            assertEquals(TurnControl.ReconfigureExecution("switch", epoch, workspace), queue.commands[3])
            assertEquals(BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT, assertFailsWith<AgentOperationRejected> {
                f.agent.submit(id, submit.copy(content = listOf(ContentItem.InputText("different"))))
            }.code)
            val lease = TurnLeaseId("lease")
            f.store.startTurn(id, lease)
            val claimed = checkNotNull(f.store.claimHead(id, lease))
            assertTrue(f.store.dequeueHead(id, lease, claimed))
            assertEquals(TurnControlAccepted("submit"), f.agent.submit(id, submit))
            val remainder = f.store.listControlsWithVersion(id)
            assertEquals(queue.commands.drop(1), remainder.commands)
            assertEquals(StopResult.LeaseChanged, f.agent.stop(id, AgentControlStopRequest(TurnLeaseId("stale"))))
            assertEquals(StopResult.Requested, f.agent.stop(id, AgentControlStopRequest(lease)))
            assertEquals(remainder, f.store.listControlsWithVersion(id))
        }
    } }

    test("A52 exposes ClearPending public fields verbatim and getStateAt derives Error capabilities at requested position") { runTest {
        withAgentServices { f ->
            val epoch = f.agent.getHead(f.root).revertClock
            val compact = TurnControl.Compact("compact", epoch)
            val publicClear = TurnControl.ClearPending(
                "clear-pending", epoch, traceparent = "trace", enqueuedAtEpochMs = 123, includeAwaits = false,
            )
            f.store.enqueueControl(f.root, compact)
            f.store.enqueueControl(f.root, publicClear)
            val internalSnapshot = f.store.listControlsWithVersion(f.root)
            assertEquals(listOf(compact, publicClear), internalSnapshot.commands)

            val public = f.agent.observeControlsSnapshot(f.root).first()
            val expected = ControlsSnapshot(internalSnapshot.version, listOf(compact, publicClear))
            assertEquals(expected, public)
            val wire = BusinessJson.encode(ControlsSnapshot.serializer(), public)
            assertEquals(BusinessJson.encode(ControlsSnapshot.serializer(), expected), wire)

            val storage = f.repository.storage(f.root)
            suspend fun append(vararg commits: io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit): Int {
                val frontier = storage.currentMainTrackFrontier()
                return storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits.toList())
            }
            val emptyErr = append(StableError("empty err"))
            assertEquals(
                AgentStateSnapshot.Error(canResume = false, canCompact = false),
                f.agent.getStateAt(AgentStatePosition(f.root, epoch, emptyErr)),
            )
            val finalErr = append(
                StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = null),
                StableError("final err"),
            )
            val userErr = append(
                StableUserMessage(listOf(ContentItem.InputText("next"))),
                StableError("user err"),
            )
            val compactedErr = append(
                StableSummaryCompaction("summary"),
                StableError("compacted err"),
            )
            // Historical query at finalErr stays (false, true) even after later resumable commits exist.
            assertEquals(
                AgentStateSnapshot.Error(canResume = false, canCompact = true),
                f.agent.getStateAt(AgentStatePosition(f.root, epoch, finalErr)),
            )
            assertEquals(
                AgentStateSnapshot.Error(canResume = true, canCompact = true),
                f.agent.getStateAt(AgentStatePosition(f.root, epoch, userErr)),
            )
            assertEquals(
                AgentStateSnapshot.Error(canResume = true, canCompact = true),
                f.agent.getStateAt(AgentStatePosition(f.root, epoch, compactedErr)),
            )
        }
    } }

    test("submit validates invocation claims and stamps only a verified caller") { runTest {
        withAgentServices { f ->
            val submit = TurnControlRequests.Submit("id", listOf(ContentItem.InputText("hello")))
            assertFailsWith<AgentNotActive> { f.agent.submit(f.root, submit.copy(expectedInvocationId = "stale")) }
            withAuthenticatedAgentCaller(f.root, "stale") {
                assertFailsWith<AgentNotActive> { f.agent.submit(f.root, submit) }
            }
            withAuthenticatedAgentCaller(f.root, "live") { f.agent.submit(f.root, submit) }
            f.agent.renameSession(f.root, "Renamed")
            withAuthenticatedAgentCaller(f.root, "live") {
                assertEquals(TurnControlAccepted("id"), f.agent.submit(f.root, submit))
            }
            val queued = f.store.listControlsWithVersion(f.root).commands.single()
            val message = assertIs<StableUserMessage>(assertIs<TurnControl.Steer>(queued).events.single())
            assertEquals(f.root, message.authorAgentId)
            assertNull(message.authorName)
        }
    } }

    test("session spawn and forks return initialized independent roots without admitting Turn work") { runTest {
        withAgentServices { f ->
            val inherited = SessionSpawnRequest(source = SessionSpawnSource(f.root, "live"))
            assertEquals(SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidSource),
                f.sessions.spawnSession(inherited.copy(source = SessionSpawnSource(f.root, "stale"))))
            val created = assertIs<SessionSpawnResult.Created>(f.sessions.spawnSession(inherited))
            assertTrue(created.invocationId.isEmpty())
            val settings = f.repository.storage(created.rootAgentId).getSettingsAt(0)
            assertEquals("", settings.name)
            assertNull(f.agent.getSessionName(created.rootAgentId))
            assertEquals(f.repository.initial.cwd, settings.cwd)
            assertTrue(settings.threadId.isNotBlank())
            val epoch = f.agent.getHead(f.root).revertClock
            val fork = f.sessions.forkAgentHistory(f.root, BusinessRequests.HistoryBoundary(1, epoch.value))
            val forked = f.repository.storage(fork).getSettingsAt(Int.MAX_VALUE)
            assertEquals("", forked.name)
            assertEquals("[fork] Root", f.agent.getSessionName(fork))
            assertNotEquals(f.repository.initial.threadId, forked.threadId)
            assertNotEquals(fork, f.sessions.forkAgent(f.root))
            assertEquals(BusinessErrorCode.CACHE_NONCE_MISMATCH, assertFailsWith<AgentOperationRejected> {
                f.sessions.forkAgentHistory(f.root, BusinessRequests.HistoryBoundary(1, epoch.value + 1))
            }.code)
            assertEquals(BusinessErrorCode.INVALID_HISTORY_BOUNDARY, assertFailsWith<AgentOperationRejected> {
                f.sessions.forkAgentHistory(f.root, BusinessRequests.HistoryBoundary(2, epoch.value))
            }.code)
            assertTrue(f.store.listControlsWithVersion(f.root).commands.isEmpty())
        }
    } }

    test("root title changes during an active Turn without writing history and survives revert") { runTest {
        withAgentServices { f ->
            f.agent.appendMessageCommit(f.root, "History to revert")
            val storage = f.repository.storage(f.root)
            val before = storage.currentHead()
            val published = f.publishedHeads.toList()
            f.store.startTurn(f.root, TurnLeaseId("active"))

            f.agent.renameSession(f.root, "  Session 42  ")
            assertEquals("Session 42", f.agent.getSessionName(f.root))
            assertEquals("Session 42", f.repository.getEntry(f.root).name)
            assertFalse(f.repository.compareAndSetDefaultSessionName(f.root, "Generated title"))
            assertEquals(before, storage.currentHead())
            assertEquals(published, f.publishedHeads)

            val settings = storage.getSettingsAt(Int.MAX_VALUE)
            assertEquals("", settings.name)
            val rejected = assertFailsWith<IllegalArgumentException> {
                f.agent.compareAndSetSettings(f.root, settings, settings.copy(name = "Wrong authority"))
            }
            assertEquals("Use renameSession to rename a Session.", rejected.message)
            assertEquals(before, storage.currentHead())

            val frontier = storage.currentMainTrackFrontier()
            val reverted = storage.revertTo(frontier.revertClock, frontier.turnClock, 0)
            assertEquals(0, reverted.headIndex)
            assertEquals("Session 42", f.agent.getSessionName(f.root))
        }
    } }

    test("session title operations address root Sessions only") { runTest {
        withAgentServices { f ->
            val child = f.repository.spawnSubagent(
                f.root, f.repository.initial.copy(name = "worker"), StableUserMessage(emptyList()),
            ).agentId
            assertFailsWith<SessionNotFound> { f.agent.getSessionName(child) }
            assertFailsWith<SessionNotFound> { f.agent.renameSession(child, "new worker") }
            assertFailsWith<AgentNotFound> { f.agent.getSessionName(AgentId(Int.MAX_VALUE)) }
            assertEquals(BusinessErrorCode.INVALID_REQUEST, assertFailsWith<AgentOperationRejected> {
                f.agent.renameSession(f.root, " \t ")
            }.code)
            assertEquals("worker", f.repository.storage(child).getSettingsAt(0).name)
        }
    } }

    test("child creation and completion produce synchronous receipts through the lifecycle transaction") { runTest {
        withAgentServices { f ->
            val request = SubagentSpawnRequest(SessionSpawnSource(f.root, "live"), " worker ", "do work")
            assertEquals(SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidSource),
                f.agent.spawnSubagent(request.copy(source = request.source.copy(invocationId = "stale"))))
            val receipt = assertIs<SubagentSpawnResult.Created>(f.agent.spawnSubagent(request))
            assertEquals(f.root, receipt.parentAgentId)
            assertEquals(f.root, receipt.rootAgentId)
            val child = receipt.agentId
            val e0 = DynamicEventId.Completed(child, 0L).encode()
            val e1 = DynamicEventId.Completed(child, 1L).encode()
            val e2 = DynamicEventId.Completed(child, 2L).encode()
            val e3 = DynamicEventId.Completed(child, 3L).encode()
            assertEquals(e0, receipt.completionEventId)
            assertEquals("worker", f.repository.storage(child).getSettingsAt(0).name)
            assertEquals(listOf(ContentItem.InputText("do work")), f.repository.childInputs.getValue(child).content)
            assertEquals(
                AgentCompletionReceipt(child, AgentCompletionOutcome.Success, e0),
                f.agent.completeAgent(child, BusinessRequests.CompleteAgent()),
            )
            assertEquals(
                AgentCompletionReceipt(child, AgentCompletionOutcome.Success, e0),
                f.agent.completeAgent(child, BusinessRequests.CompleteAgent()),
            )
            assertTrue(f.repository.records.getValue(child).completed)
            assertEquals(listOf(child), f.repository.completedChildren)
            val epoch = f.agent.getHead(child).revertClock
            assertEquals(TurnControlAccepted("submit-finished"),
                f.agent.submit(child, TurnControlRequests.Submit("submit-finished", listOf(ContentItem.InputText("continue")), epoch)))
            assertFalse(f.repository.records.getValue(child).completed)
            assertEquals(
                AgentCompletionReceipt(child, AgentCompletionOutcome.Success, e1),
                f.agent.completeAgent(child, BusinessRequests.CompleteAgent()),
            )
            assertEquals(TurnControlAccepted("resume-finished"),
                f.agent.resume(child, TurnControlRequests.AtEpoch("resume-finished", epoch)))
            assertFalse(f.repository.records.getValue(child).completed)
            assertEquals(
                AgentCompletionReceipt(child, AgentCompletionOutcome.Success, e2),
                f.agent.completeAgent(child, BusinessRequests.CompleteAgent()),
            )
            assertEquals(AgentReopenReceipt(child, true, e3), f.agent.reopenAgent(child))
            assertEquals(AgentReopenReceipt(child, false, e3), f.agent.reopenAgent(child))
            val notices = f.store.listControlsWithVersion(f.root).commands.map { assertIs<TurnControl.Steer>(it) }
            assertEquals(listOf("event:$e0", "event:$e1", "event:$e2"), notices.map { it.commandId })
            assertEquals(
                listOf(e0, e1, e2).map { listOf(StableSubagentCompletedEvent(child, completionEventId = it)) },
                notices.map { it.events },
            )
        }
    } }

    test("a new child does not inherit a parent's explicit top-level instructions") { runTest {
        val parentInstructions = "An explicit override for the parent only."
        withAgentServices(instructions = parentInstructions) { f ->
            val child = assertIs<SubagentSpawnResult.Created>(f.agent.spawnSubagent(
                SubagentSpawnRequest(SessionSpawnSource(f.root, "live"), "worker", "do work"),
            ))
            assertEquals("", f.repository.storage(child.agentId).getSettingsAt(0).instructions)
            assertEquals(parentInstructions, f.repository.storage(f.root).getSettingsAt(0).instructions)
        }
    } }

    test("completed children accept each maintenance control without reopening") { runTest {
        withAgentServices { f ->
            val child = f.repository.spawnSubagent(f.root, f.repository.initial, StableUserMessage(emptyList())).agentId
            f.agent.completeAgent(child, BusinessRequests.CompleteAgent())
            val epoch = f.agent.getHead(child).revertClock
            val workspace = ExecutionConfigurationIntent.Patch.Workspace(AgentCwd("other-env", "/work"))
            val operations = listOf<suspend () -> TurnControlAccepted>(
                { f.agent.clearPending(child, TurnControlRequests.AtEpoch("clear", epoch)) },
                { f.agent.compact(child, TurnControlRequests.AtEpoch("compact", epoch)) },
                { f.agent.revertTo(child, TurnControlRequests.RevertTo("revert", epoch, 1)) },
                { f.agent.switchLlm(child, TurnControlRequests.SwitchLlm("switch", epoch, workspace)) },
            )
            for (operation in operations) {
                operation()
                assertTrue(f.repository.records.getValue(child).completed)
            }
            assertEquals(listOf("clear", "compact", "revert", "switch"),
                f.store.listControlsWithVersion(child).commands.map { it.commandId })
        }
    } }

    test("parked child completion performs zero runtime or AskUser cleanup and notifies parent once") { runTest {
        withAgentServices { f ->
            val child = f.repository.spawnSubagent(f.root, f.repository.initial, StableUserMessage(emptyList())).agentId
            val storage = f.repository.storage(child)
            val initial = storage.currentMainTrackFrontier()
            storage.commitIfAt(initial.revertClock, initial.turnClock, initial.mainTrackIndex,
                listOf(UnstableSnapshot(listOf(PendingAwait("parked", arguments = AwaitEventArguments("deadline", 1),
                    timeoutAt = f.now)))))
            val args = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Header", "Question?")))
            val (ask, askEpoch) = f.agent.createAskUserWithRevertClock(child, BusinessRequests.CreateAsk(args))
            val waiter = async { f.agent.awaitAskUserAnswer(child, ask.askId, askEpoch) }
            runCurrent()
            assertFalse(waiter.isCompleted)
            repeat(2) { f.agent.completeAgent(child, BusinessRequests.CompleteAgent()) }
            runCurrent()
            assertFalse(waiter.isCompleted)
            assertTrue(storage.getAskUsersAt(storage.currentHead().headIndex).single().isPending)
            assertTrue(f.publishedHeads.isEmpty())
            assertTrue(f.store.listControlsWithVersion(child).commands.isEmpty())
            assertEquals(
                listOf(StableSubagentCompletedEvent(child, completionEventId = DynamicEventId.Completed(child, 0L).encode())),
                assertIs<TurnControl.Steer>(f.store.listControlsWithVersion(f.root).commands.single()).events,
            )
            assertTrue(f.acp.retired.isEmpty())
            val response = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("answer"))))
            f.agent.asks.answer(child, ask.askId, response)
            runCurrent()
            assertTrue(waiter.isCompleted)
            assertEquals(response, waiter.await())
        }
    } }

    test("an already completed subagent allows createAskUser, spawnSubagent, and spawnSession without re-notifying parent") { runTest {
        withAgentServices { f ->
            val child = f.repository.spawnSubagent(f.root, f.repository.initial, StableUserMessage(emptyList())).agentId
            val receipt = f.agent.completeAgent(child, BusinessRequests.CompleteAgent())
            val args = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Header", "Question?")))
            val ask = f.agent.createAskUser(child, BusinessRequests.CreateAsk(args))
            assertTrue(ask.isPending)
            val grandchild = assertIs<SubagentSpawnResult.Created>(f.agent.spawnSubagent(
                SubagentSpawnRequest(SessionSpawnSource(child, "live"), "grandchild", "do work"),
            ))
            assertEquals(child, grandchild.parentAgentId)
            val spawnedSession = assertIs<SessionSpawnResult.Created>(f.sessions.spawnSession(
                SessionSpawnRequest(source = SessionSpawnSource(child, "live")),
            ))
            assertTrue(spawnedSession.rootAgentId != f.root)

            // Re-completing is idempotent, preserves the open ask, and does not duplicate the parent notice.
            assertEquals(receipt, f.agent.completeAgent(child, BusinessRequests.CompleteAgent()))
            val storage = f.repository.storage(child)
            assertTrue(storage.getAskUsersAt(storage.currentHead().headIndex).single().isPending)
            assertEquals(1, f.store.listControlsWithVersion(f.root).commands.size)
            assertTrue(f.store.listControlsWithVersion(child).commands.isEmpty())

            // Completing the grandchild still notifies its already-completed direct parent.
            f.agent.completeAgent(grandchild.agentId, BusinessRequests.CompleteAgent())
            assertEquals(
                listOf(
                    StableSubagentCompletedEvent(
                        grandchild.agentId,
                        completionEventId = DynamicEventId.Completed(grandchild.agentId, 0L).encode(),
                    ),
                ),
                assertIs<TurnControl.Steer>(f.store.listControlsWithVersion(child).commands.single()).events,
            )
        }
    } }

    test("active child self-completion keeps its lease and ACP bridge and notifies its parent once") { runTest {
        val runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("profile"))
        withAgentServices(runner = runner) { f ->
            val child = f.repository.spawnSubagent(f.root, f.repository.initial, StableUserMessage(emptyList())).agentId
            val lease = TurnLeaseId("self-complete")
            f.store.startTurn(child, lease)
            val active = assertIs<TurnState.Active>(f.store.getTurnState(child))
            val storage = f.repository.storage(child)
            val frontier = storage.currentMainTrackFrontier()
            val pending = PendingInvalidToolCall(
                "active-tool", invocation = PendingInvalidToolInvocation.Function("tool", arguments = "{"), message = "Invalid JSON",
            )
            storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
                listOf(UnstableSnapshot(listOf(pending))))
            assertFailsWith<AgentNotActive> {
                f.agent.completeAgent(child, BusinessRequests.CompleteAgent("stale"))
            }
            f.agent.completeAgent(child, BusinessRequests.CompleteAgent("live"))
            val business: StatelessAgentBusiness = f.agent
            business.completeAgent(child, BusinessRequests.CompleteAgent("live"))
            assertEquals(active, f.store.getTurnState(child))
            assertTrue(f.store.listControlsWithVersion(child).commands.isEmpty())
            assertTrue(f.acp.retired.isEmpty())
            assertEquals(
                listOf(StableSubagentCompletedEvent(child, completionEventId = DynamicEventId.Completed(child, 0L).encode())),
                assertIs<TurnControl.Steer>(f.store.listControlsWithVersion(f.root).commands.single()).events,
            )
            assertEquals("old", f.agent.getAcpConfigOptions(child).single().currentValue)
            assertTrue(f.repository.records.getValue(child).completed)
            assertTrue(f.store.finishTurnIfIdle(child, lease))
        }
    } }

    test("AskUser cancel wakes a waiter and rejects late answers without writing or steering") { runTest {
        withAgentServices { f ->
            val child = f.repository.spawnSubagent(f.root, f.repository.initial, StableUserMessage(emptyList())).agentId
            val args = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Header", "Question?")))
            val (ask, askEpoch) = f.agent.createAskUserWithRevertClock(child, BusinessRequests.CreateAsk(args, AskUserDeliveryMode.SteerTurn))
            assertTrue(ask.isPending)
            val waiter = async { assertFailsWith<AskAnswerRejected> { f.agent.awaitAskUserAnswer(child, ask.askId, askEpoch) } }
            runCurrent()
            assertFalse(waiter.isCompleted)
            val reason = AskUserCancellationReason.WaiterDisconnected
            val cancelled = f.agent.cancelAskUser(child, ask.askId, reason, askEpoch)
            assertEquals(reason, cancelled?.cancelled?.reason)
            runCurrent()
            assertTrue(waiter.isCompleted)
            val waiterFailure = waiter.await()
            assertFalse(waiterFailure.alreadyAnswered)
            assertTrue(waiterFailure.alreadyCancelled)
            val secondWaitFailure = assertFailsWith<AskAnswerRejected> { f.agent.awaitAskUserAnswer(child, ask.askId, askEpoch) }
            assertFalse(secondWaitFailure.alreadyAnswered)
            assertTrue(secondWaitFailure.alreadyCancelled)
            val head = f.agent.getHead(child)
            assertNull(f.agent.cancelAskUser(child, ask.askId, reason, askEpoch))
            val response = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("answer"))))
            val lateFailure = assertFailsWith<AskAnswerRejected> {
                f.agent.submitAskUserAnswer(child, ask.askId, BusinessRequests.SubmitAnswer(askEpoch, response))
            }
            assertFalse(lateFailure.alreadyAnswered)
            assertTrue(lateFailure.alreadyCancelled)
            assertIs<AskUserAlreadyCancelled>(lateFailure.cause)
            assertEquals(head, f.agent.getHead(child))
            assertEquals(listOf(cancelled), f.repository.storage(child).getAskUsersAt(head.headIndex))
            assertEquals(listOf(child to head), f.publishedHeads)
            assertEquals(0, f.continuations)
            assertTrue(f.store.listControlsWithVersion(child).commands.isEmpty())
        }
    } }

    test("message commit appends to an idle Agent and publishes the durable head before returning") { runTest {
        withAgentServices { f ->
            val storage = f.repository.storage(f.root)
            val before = storage.currentHead()
            val message = "é".repeat(32_767) + "\nx"
            val observer = async { f.agent.observeHead(f.root).first { it != before } }
            runCurrent()

            val commit = f.agent.appendMessageCommit(f.root, message)
            assertEquals(before.headIndex + 1, commit.index)
            assertEquals(0, commit.ordinal)
            assertEquals(f.now, commit.createdAt)
            assertEquals(StableMessageCommit(message), commit.commit)
            assertEquals(commit, storage.getCommitExact(commit.index, AgentCommitType.MessageCommitTypes).single())
            val head = storage.currentHead()
            assertEquals(listOf(f.root to head), f.publishedHeads)
            runCurrent()
            assertTrue(observer.isCompleted)
            assertEquals(head, observer.await())
            assertEquals(TurnState.NotActive, f.store.getTurnState(f.root))
            assertTrue(f.store.listControlsWithVersion(f.root).commands.isEmpty())
        }
    } }

    test("message commit rejects a missing Agent and allows a completed subagent") { runTest {
        withAgentServices { f ->
            assertFailsWith<AgentNotFound> { f.agent.appendMessageCommit(AgentId(99), "missing") }
            val child = f.repository.spawnSubagent(f.root, f.repository.initial, StableUserMessage(emptyList()))
            f.repository.completeAgent(child.agentId)
            val head = f.agent.getHead(child.agentId)
            val commit = f.agent.appendMessageCommit(child.agentId, "completed")
            assertEquals(head.headIndex + 1, commit.index)
            assertEquals(StableMessageCommit("completed"), commit.commit)
            assertEquals(listOf(child.agentId to f.agent.getHead(child.agentId)), f.publishedHeads)
        }
    } }

    test("message commit rejects blank, NUL, and oversized UTF-8 without writing") { runTest {
        withAgentServices { f ->
            val head = f.agent.getHead(f.root)
            for (message in listOf("", " \n\t\u2003", "before\u0000after", "é".repeat(32_768) + "!")) {
                val rejected = assertFailsWith<AgentOperationRejected> { f.agent.appendMessageCommit(f.root, message) }
                assertEquals(BusinessErrorCode.INVALID_REQUEST, rejected.code)
            }
            assertEquals(head, f.agent.getHead(f.root))
            assertTrue(f.publishedHeads.isEmpty())
        }
    } }

    test("message commit leaves a concurrent ToolPending Turn's main-track fence intact") { runTest {
        withAgentServices { f ->
            val lease = TurnLeaseId("active-tool-turn")
            f.store.startTurn(f.root, lease)
            val storage = f.repository.storage(f.root)
            val initial = storage.currentMainTrackFrontier()
            val pending = PendingInvalidToolCall(
                callId = "pending", invocation = PendingInvalidToolInvocation.Function("tool", arguments = "{"),
                message = "Invalid JSON",
            )
            storage.commitIfAt(initial.revertClock, initial.turnClock, initial.mainTrackIndex, listOf(UnstableSnapshot(listOf(pending))))
            val captured = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val turnWrite = async {
                val frontier = storage.currentMainTrackFrontier()
                captured.complete(Unit)
                resume.await()
                storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(UnstableSnapshot(emptyList())))
            }
            captured.await()
            val before = storage.currentMainTrackFrontier()
            val note = f.agent.appendMessageCommit(f.root, "While the tool is pending")
            assertEquals(before, storage.currentMainTrackFrontier())
            assertEquals(AgentStateSnapshot.ToolPending(listOf(pending)),
                f.agent.getStateAt(AgentStatePosition(f.root, before.revertClock, note.index)))
            assertIs<TurnState.Active>(f.store.getTurnState(f.root))
            resume.complete(Unit)
            assertEquals(note.index + 1, turnWrite.await())
            assertTrue(f.store.finishTurnIfIdle(f.root, lease))
        }
    } }

    test("AskUser writes the parallel track; only SteerTurn asks carry a continuation obligation") { runTest {
        withAgentServices { f ->
            val arguments = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Header", "Question?")))
            val response = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("answer"))))
            val before = f.repository.storage(f.root).currentMainTrackFrontier()
            for (mode in AskUserDeliveryMode.entries) {
                val (entry, askEpoch) = f.agent.createAskUserWithRevertClock(f.root, BusinessRequests.CreateAsk(arguments, mode))
                assertEquals(Notification.AskUserCreated(f.root, entry, f.root), f.notifications.last())
                val waiter = async { f.agent.awaitAskUserAnswer(f.root, entry.askId, askEpoch) }
                runCurrent()
                assertFalse(waiter.isCompleted)
                f.beforePublish = { id, head ->
                    val storage = f.repository.storage(id)
                    assertEquals(storage.currentHead(), head)
                    assertEquals(response, storage.getAskUsersAt(head.headIndex).single { it.askId == entry.askId }.answer?.response)
                }
                val answer = BusinessRequests.SubmitAnswer(askEpoch, response)
                val answered = f.agent.submitAskUserAnswer(f.root, entry.askId, answer)
                assertEquals(entry.askId, answered.askId)
                assertEquals(response, answered.answer?.response)
                assertEquals(askEpoch, answered.answer?.resolvedEpoch)
                assertEquals(f.root to f.agent.getHead(f.root), f.publishedHeads.last())
                runCurrent()
                assertTrue(waiter.isCompleted)
                assertEquals(response, waiter.await())
                val duplicate = assertFailsWith<AskAnswerRejected> {
                    f.agent.submitAskUserAnswer(f.root, entry.askId, answer)
                }
                assertTrue(duplicate.alreadyAnswered)
                assertFalse(duplicate.alreadyCancelled)
                assertEquals(before, f.repository.storage(f.root).currentMainTrackFrontier())
            }
            assertEquals(listOf(AskUserDeliveryMode.SynchronousCli, AskUserDeliveryMode.SteerTurn).toSet(), f.answers.toSet())
            assertEquals(1, f.continuations)
            assertEquals(2, f.publishedHeads.size)
            assertTrue(f.store.listControlsWithVersion(f.root).commands.isEmpty())
        }
    } }

    test("AskUser wait rechecks durable state when an answer races attachment to the head stream") { runTest {
        withAgentServices { f ->
            val args = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Header", "Question?")))
            val response = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("answer"))))
            val (ask, askEpoch) = f.agent.createAskUserWithRevertClock(f.root, BusinessRequests.CreateAsk(args, AskUserDeliveryMode.SynchronousCli))
            val attach = CompletableDeferred<Unit>()
            f.beforeSubscribe = { attach.await() }
            val waiter = async { f.agent.awaitAskUserAnswer(f.root, ask.askId, askEpoch) }
            runCurrent()
            assertFalse(waiter.isCompleted)
            f.agent.asks.answer(f.root, ask.askId, response)
            attach.complete(Unit)
            runCurrent()
            assertTrue(waiter.isCompleted)
            assertEquals(response, waiter.await())
        }
    } }

    test("an AskUser publication failure does not undo the answer; a new wait reads it without Redis") { runTest {
        withAgentServices { f ->
            val args = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Header", "Question?")))
            val response = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("answer"))))
            val (ask, askEpoch) = f.agent.createAskUserWithRevertClock(f.root, BusinessRequests.CreateAsk(args, AskUserDeliveryMode.SynchronousCli))
            f.beforePublish = { _, _ -> error("Head publication unavailable") }
            f.beforeSubscribe = { error("An answered ask should not need a subscription") }
            assertEquals(response, f.agent.asks.answer(f.root, ask.askId, response).answer?.response)
            assertTrue(f.publishedHeads.isEmpty())
            assertEquals(response, f.agent.awaitAskUserAnswer(f.root, ask.askId, askEpoch))
        }
    } }

    test("durable Head and history reconcile independently from the live streaming reader") { runTest {
        withAgentServices { f ->
            val id = f.root
            val initial = f.agent.getHead(id)
            val cursor = StreamingCursor(initial.revertClock, TurnClock(3), "flow", 0uL)
            assertEquals(StreamingContentFrame.Snapshot(cursor, 0uL), f.agent.observeStreamingContent(id, cursor).first())
            assertEquals(TurnState.NotActive, f.agent.observeTurnState(id).first())
            assertEquals(AgentStateSnapshot.Empty, f.agent.getStateAt(AgentStatePosition(id, initial.revertClock, 0)))
            val observed = async { f.agent.observeHead(id).first { it != initial } }
            val error = async { f.agent.observeTurnErrors(id).first() }
            runCurrent()
            val frontier = f.repository.storage(id).currentMainTrackFrontier()
            val newIndex = f.repository.storage(id).commitIfAt(
                frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(StableUserMessage(emptyList())),
            )
            val rejection = TurnError("control", "resume", "TURN_BUSY", "Busy")
            f.store.publishTurnError(id, rejection)
            assertEquals(rejection, error.await())
            assertEquals(newIndex, observed.await().headIndex)
            assertEquals(AgentStateSnapshot.UserMessage, f.agent.getStateAt(AgentStatePosition(id, initial.revertClock, newIndex)))
            val history = BusinessRequests.HistoryPage(initial.revertClock.value, 0, newIndex, limit = 1)
            assertEquals(0, f.agent.getFirstCommitsIn(id, history).first().index)
            assertEquals(newIndex, f.agent.getLastCommitsIn(id, history).single().index)
            assertEquals(BusinessErrorCode.CACHE_NONCE_MISMATCH, assertFailsWith<AgentOperationRejected> {
                f.agent.getFirstCommitsIn(id, history.copy(cacheNonce = history.cacheNonce + 1))
            }.code)
        }
    } }

    test("ACP observation uses the persisted binding key, root rejects complete/reopen, and child completion leaves bridge intact") { runTest {
        val runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("profile"))
        withAgentServices(runner = runner) { f ->
            val key = AcpBridgeKey(f.root, f.repository.initial.cwd, "profile")
            assertEquals(listOf(AcpConfigOption("mode", "Mode", currentValue = "old")),
                f.agent.observeAcpConfigOptions(f.root).first())
            assertEquals(listOf(key), f.acp.observed)
            assertTrue(f.store.listControlsWithVersion(f.root).commands.isEmpty())
            assertEquals(
                BusinessErrorCode.INVALID_REQUEST,
                assertFailsWith<AgentOperationRejected> {
                    f.agent.completeAgent(f.root, BusinessRequests.CompleteAgent("live"))
                }.code,
            )
            assertEquals(
                BusinessErrorCode.INVALID_REQUEST,
                assertFailsWith<AgentOperationRejected> {
                    f.agent.reopenAgent(f.root)
                }.code,
            )
            assertEquals(SessionLifecycle.Active, f.repository.getEntry(f.root).lifecycle)
            assertTrue(f.sessions.archiveSession(f.root).lifecycle.isArchived)
            assertTrue(f.repository.getEntry(f.root).lifecycle.isArchived)
            assertEquals(SessionLifecycle.Active, f.sessions.unarchiveSession(f.root).lifecycle)
            assertTrue(f.acp.retired.isEmpty())
            val child = assertIs<SubagentSpawnResult.Created>(f.agent.spawnSubagent(SubagentSpawnRequest(
                SessionSpawnSource(f.root, "live"), "worker", "task", providerConfig = TestResponses.providerConfig.let {
                    (it as AgentProviderConfig.Responses).toSelection()
                },
            )))
            f.agent.completeAgent(child.agentId, BusinessRequests.CompleteAgent())
            assertTrue(f.acp.retired.isEmpty())
        }
    } }

    test("NoQuestion and subagent rejection do not write history or allocate an entity") { runTest {
        withAgentServices(mode = RequestUserInputMode.NoQuestion, childMode = SubagentCreationMode.Reject) { f ->
            val head = f.agent.getHead(f.root)
            val failure = assertFailsWith<AgentAskDisabled> {
                f.agent.createAskUser(f.root, BusinessRequests.CreateAsk(
                    RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Header", "Question?"))),
                ))
            }
            assertTrue(failure.cause is AskUserDisabledException)
            assertEquals(SubagentSpawnResult.Rejected(SubagentSpawnRejection.CreationRejected), f.agent.spawnSubagent(
                SubagentSpawnRequest(SessionSpawnSource(f.root, "live"), "worker", "do work"),
            ))
            assertEquals(head, f.agent.getHead(f.root))
            assertEquals(1, f.repository.records.size)
            assertEquals(emptyList(), f.repository.storage(f.root).getAskUsersAt(Int.MAX_VALUE))
        }
    } }

    test("createAskUser maps atomic storage AskUserDisabledException after dynamic NoQuestion switch to AgentAskDisabled") { runTest {
        withAgentServices(mode = RequestUserInputMode.AskUser) { f ->
            val args = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Header", "Question?")))
            val first = f.agent.createAskUser(f.root, BusinessRequests.CreateAsk(args))
            assertEquals(1, first.askId.value)

            val storage = f.repository.storage(f.root)
            val frontier = storage.currentMainTrackFrontier()
            val updatedSettings = storage.getSettingsAt(storage.currentHead().headIndex)
                .copy(requestUserInputMode = RequestUserInputMode.NoQuestion)
            storage.commitIfAt(frontier.revertClock, frontier.turnClock, null, listOf(updatedSettings))

            val headBefore = f.agent.getHead(f.root)
            val failure = assertFailsWith<AgentAskDisabled> {
                f.agent.createAskUser(f.root, BusinessRequests.CreateAsk(args))
            }
            assertTrue(failure.cause is AskUserDisabledException)
            assertEquals(headBefore, f.agent.getHead(f.root))
            assertEquals(listOf(first.askId), storage.getAskUsersAt(headBefore.headIndex).map { it.askId })
        }
    } }

    test("duplicate and conflicting interactive controls do not reopen, unarchive, or mutate state") { runTest {
        withAgentServices { f ->
            val rootEpoch = f.agent.getHead(f.root).revertClock
            val rootSubmit = TurnControlRequests.Submit("cmd-dedup-root", listOf(ContentItem.InputText("hello")), rootEpoch)
            assertEquals(TurnControlAccepted("cmd-dedup-root"), f.agent.submit(f.root, rootSubmit))

            assertTrue(f.sessions.archiveSession(f.root).lifecycle.isArchived)

            // Same commandId + same payload -> AlreadyAccepted (202), no unarchive
            assertEquals(TurnControlAccepted("cmd-dedup-root"), f.agent.submit(f.root, rootSubmit))
            assertTrue(f.repository.getEntry(f.root).lifecycle.isArchived)

            // Same commandId + different payload -> 409 conflict, no unarchive
            assertEquals(BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT, assertFailsWith<AgentOperationRejected> {
                f.agent.submit(f.root, rootSubmit.copy(content = listOf(ContentItem.InputText("mutated"))))
            }.code)
            assertTrue(f.repository.getEntry(f.root).lifecycle.isArchived)

            // Fresh commandId -> Accepted (202), atomically unarchives root
            assertEquals(TurnControlAccepted("cmd-fresh-root"), f.agent.submit(f.root, rootSubmit.copy(commandId = "cmd-fresh-root")))
            assertEquals(SessionLifecycle.Active, f.repository.getEntry(f.root).lifecycle)

            // Symmetric entity-scoped soft reopen for subagents without mutating root archive state
            val child = f.repository.spawnSubagent(f.root, f.repository.initial, StableUserMessage(emptyList())).agentId
            val childEpoch = f.agent.getHead(child).revertClock
            val childSubmit = TurnControlRequests.Submit("cmd-dedup-child", listOf(ContentItem.InputText("work")), childEpoch)
            assertEquals(TurnControlAccepted("cmd-dedup-child"), f.agent.submit(child, childSubmit))
            f.agent.completeAgent(child, BusinessRequests.CompleteAgent())
            assertTrue(f.sessions.archiveSession(f.root).lifecycle.isArchived)

            assertEquals(TurnControlAccepted("cmd-dedup-child"), f.agent.submit(child, childSubmit))
            assertTrue(f.repository.records.getValue(child).completed)
            assertEquals(BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT, assertFailsWith<AgentOperationRejected> {
                f.agent.submit(child, childSubmit.copy(content = listOf(ContentItem.InputText("mutated"))))
            }.code)
            assertTrue(f.repository.records.getValue(child).completed)

            assertEquals(TurnControlAccepted("cmd-fresh-child"), f.agent.submit(child, childSubmit.copy(commandId = "cmd-fresh-child")))
            assertFalse(f.repository.records.getValue(child).completed)
            assertTrue(f.repository.getEntry(f.root).lifecycle.isArchived)
        }
    } }

    test("C3-Ask cross-generation fencing rejects stale await, read, and cancel after revert and AskId reuse") { runTest {
        withAgentServices { f ->
            val args = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Header", "Question?")))
            val (oldAsk, oldEpoch) = f.agent.createAskUserWithRevertClock(
                f.root,
                BusinessRequests.CreateAsk(args, AskUserDeliveryMode.SynchronousCli),
            )
            assertEquals(oldAsk to oldEpoch, f.agent.readAskUserAtCurrentEpoch(f.root, oldAsk.askId))
            assertEquals(oldAsk, f.agent.readAskUserAtEpoch(f.root, oldAsk.askId, oldEpoch))

            val oldWaiter = async {
                assertFailsWith<AskAnswerRejected> {
                    f.agent.awaitAskUserAnswer(f.root, oldAsk.askId, oldEpoch)
                }
            }
            runCurrent()
            assertFalse(oldWaiter.isCompleted)

            // Revert past oldAsk to index 0, advancing revertClock to oldEpoch + 1.
            val storage = f.repository.storage(f.root)
            val frontier = storage.currentMainTrackFrontier()
            val reverted = storage.revertTo(frontier.revertClock, frontier.turnClock, 0)
            f.store.publishHead(f.root, reverted)
            runCurrent()

            // The old waiter fails immediately on epoch mismatch.
            assertTrue(oldWaiter.isCompleted)
            assertFalse(oldWaiter.await().alreadyAnswered)

            // Create a new ask in the new epoch; AskId(1) is reused!
            val (newAsk, newEpoch) = f.agent.createAskUserWithRevertClock(
                f.root,
                BusinessRequests.CreateAsk(args, AskUserDeliveryMode.SynchronousCli),
            )
            assertEquals(oldAsk.askId, newAsk.askId)
            assertNotEquals(oldEpoch, newEpoch)
            assertEquals(newAsk to newEpoch, f.agent.readAskUserAtCurrentEpoch(f.root, newAsk.askId))

            // Stale read, cancel, and answer at oldEpoch must fail with REVERT_CLOCK_MISMATCH and leave newAsk pending.
            assertEquals(
                BusinessErrorCode.REVERT_CLOCK_MISMATCH,
                assertFailsWith<AgentOperationRejected> {
                    f.agent.readAskUserAtEpoch(f.root, oldAsk.askId, oldEpoch)
                }.code,
            )
            assertEquals(
                BusinessErrorCode.REVERT_CLOCK_MISMATCH,
                assertFailsWith<AgentOperationRejected> {
                    f.agent.cancelAskUser(f.root, oldAsk.askId, AskUserCancellationReason.WaiterDisconnected, oldEpoch)
                }.code,
            )
            val newResponse = RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("new-gen-answer"))))
            assertEquals(
                BusinessErrorCode.REVERT_CLOCK_MISMATCH,
                assertFailsWith<AgentOperationRejected> {
                    f.agent.submitAskUserAnswer(f.root, oldAsk.askId, BusinessRequests.SubmitAnswer(oldEpoch, newResponse))
                }.code,
            )
            assertTrue(f.agent.readAskUserAtEpoch(f.root, newAsk.askId, newEpoch)?.isPending == true)

            // Answering the new-generation reused AskId still rejects any late await bound to oldEpoch.
            val answeredNew = f.agent.submitAskUserAnswer(f.root, newAsk.askId, BusinessRequests.SubmitAnswer(newEpoch, newResponse))
            assertEquals(newEpoch, answeredNew.answer?.resolvedEpoch)
            assertFailsWith<AskAnswerRejected> {
                f.agent.awaitAskUserAnswer(f.root, oldAsk.askId, oldEpoch)
            }
            assertEquals(newResponse, f.agent.awaitAskUserAnswer(f.root, newAsk.askId, newEpoch))
        }
    } }

    test("getAgentStatusSnapshot projects exact durable turn barrier and completion event IDs for root and subagent") { runTest {
        withAgentServices { f ->
            assertFailsWith<AgentNotFound> { f.agent.getAgentStatusSnapshot(AgentId(9999)) }
            val initialRoot = f.agent.getAgentStatusSnapshot(f.root)
            assertEquals(
                AgentStatusSnapshot(
                    agentId = f.root,
                    rootAgentId = f.root,
                    parentAgentId = null,
                    active = false,
                    turnClock = TurnClock(0L),
                    currentStopEventId = null,
                    lastStopEventId = null,
                    nextStopEventId = DynamicEventId.Stopped(f.root, TurnClock(1L)).encode(),
                    completionEpoch = 0L,
                    completionEventId = null,
                ),
                initialRoot,
            )

            val rootStorage = f.repository.storage(f.root)
            rootStorage.beginTurn(leaseId = "lease-1", expectedTurnClock = TurnClock(0L))
            val activeRoot = f.agent.getAgentStatusSnapshot(f.root)
            assertEquals(
                AgentStatusSnapshot(
                    agentId = f.root,
                    rootAgentId = f.root,
                    parentAgentId = null,
                    active = true,
                    turnClock = TurnClock(1L),
                    currentStopEventId = DynamicEventId.Stopped(f.root, TurnClock(1L)).encode(),
                    lastStopEventId = null,
                    nextStopEventId = DynamicEventId.Stopped(f.root, TurnClock(2L)).encode(),
                    completionEpoch = 0L,
                    completionEventId = null,
                ),
                activeRoot,
            )

            assertTrue(rootStorage.stopTurn(TurnClock(1L), "lease-1").transitioned)
            val stoppedRoot = f.agent.getAgentStatusSnapshot(f.root)
            assertEquals(
                AgentStatusSnapshot(
                    agentId = f.root,
                    rootAgentId = f.root,
                    parentAgentId = null,
                    active = false,
                    turnClock = TurnClock(1L),
                    currentStopEventId = null,
                    lastStopEventId = DynamicEventId.Stopped(f.root, TurnClock(1L)).encode(),
                    nextStopEventId = DynamicEventId.Stopped(f.root, TurnClock(2L)).encode(),
                    completionEpoch = 0L,
                    completionEventId = null,
                ),
                stoppedRoot,
            )

            val child = assertIs<SubagentSpawnResult.Created>(
                f.agent.spawnSubagent(SubagentSpawnRequest(SessionSpawnSource(f.root, "live"), "worker", "go")),
            ).agentId
            val childBefore = f.agent.getAgentStatusSnapshot(child)
            assertEquals(
                AgentStatusSnapshot(
                    agentId = child,
                    rootAgentId = f.root,
                    parentAgentId = f.root,
                    active = false,
                    turnClock = TurnClock(0L),
                    currentStopEventId = null,
                    lastStopEventId = null,
                    nextStopEventId = DynamicEventId.Stopped(child, TurnClock(1L)).encode(),
                    completionEpoch = 0L,
                    completionEventId = DynamicEventId.Completed(child, 0L).encode(),
                ),
                childBefore,
            )
            f.agent.completeAgent(child, BusinessRequests.CompleteAgent())
            val reopen = f.agent.reopenAgent(child)
            assertEquals(DynamicEventId.Completed(child, 1L).encode(), reopen.completionEventId)
            val childAfter = f.agent.getAgentStatusSnapshot(child)
            assertEquals(1L, childAfter.completionEpoch)
            assertEquals(DynamicEventId.Completed(child, 1L).encode(), childAfter.completionEventId)
        }
    } }
}

private val TestResponses = AgentRunnerSettings.fresh(AgentProviderConfig.Responses("provider", OpenAiModelId("model")))

private suspend fun withAgentServices(
    runner: AgentRunnerSettings = TestResponses,
    mode: RequestUserInputMode = RequestUserInputMode.AskUser,
    childMode: SubagentCreationMode = SubagentCreationMode.AutoApprove,
    instructions: String = "",
    test: suspend (AgentServicesFixture) -> Unit,
) {
    val fixture = AgentServicesFixture(runner, mode, childMode, instructions)
    fixture.use { test(fixture) }
}

private class AgentServicesFixture(
    runner: AgentRunnerSettings, mode: RequestUserInputMode, childMode: SubagentCreationMode, instructions: String,
) : AutoCloseable {
    val root = AgentId(1)
    private val inMemoryStore = InMemoryTurnStore()
    val repository = LifecycleFixture(root, inMemoryStore, KodexAgentSettings(
        AgentCwd("env", "/root"), name = "", runner = runner,
        instructions = instructions,
        threadId = "source-thread", requestUserInputMode = mode, subagentCreationMode = childMode,
    ))
    val now = Instant.parse("2026-12-11T12:00:00Z")
    val publishedHeads = mutableListOf<Pair<AgentId, TimelineHead>>()
    var beforePublish: suspend (AgentId, TimelineHead) -> Unit = { _, _ -> }
    var beforeSubscribe: suspend () -> Unit = {}
    val store: TurnStore = object : TurnStore by inMemoryStore {
        override suspend fun publishHead(agentId: AgentId, head: TimelineHead) {
            beforePublish(agentId, head)
            inMemoryStore.publishHead(agentId, head)
            publishedHeads += agentId to head
        }

        override fun subscribeHead(agentId: AgentId) = flow {
            beforeSubscribe()
            emitAll(inMemoryStore.subscribeHead(agentId))
        }
    }

    override fun close() = inMemoryStore.close()
    val acp = RecordingAcp()
    val notifications = mutableListOf<Notification>()
    val answers = mutableListOf<AskUserDeliveryMode>()
    var continuations = 0
    private val transaction = AskUserAnswerTransaction { storage, askId, response, expectedRevertClock ->
        (storage as MutableKodexAgentStorage).answerAskUser(
            askId,
            response,
            expectedRevertClock = expectedRevertClock,
        ).also {
            answers += it.deliveryMode
            if (it.deliveryMode == AskUserDeliveryMode.SteerTurn) continuations++
        }
    }
    private val bus = AgentEventBus(repository, store, transaction)
    private val invocations = AgentInvocationVerifier { id, value -> value == "live" && id in repository.records }
    private val creation = AgentCreationResolver()
    val sessions = BackendSessionManagement(repository, invocations, creation, { emptyList() }, flowOf(0L), {})
    val agent = BackendAgentService(
        repository, store, bus.controlSubmission, transaction,
        StreamingContentReader { _, cursor -> flowOf(StreamingContentFrame.Snapshot(cursor, cursor.offset)) },
        invocations, acp, BackendSubagentSpawner(repository, invocations, creation, { emptyList() }, {}),
        {}, { notifications += it }, clock = object : Clock {
            override fun now(): Instant = now
        },
    )
}

private class LifecycleFixture(root: AgentId, private val store: TurnStore, val initial: KodexAgentSettings) : SessionApplicationService {
    private val storages = mutableMapOf(root to InMemoryKodexAgentStorage(initial, root))
    val records = mutableMapOf(root to StoredAgent(root, root, null, false))
    private val sessionNames = mutableMapOf(root to "Root")
    private val archivedAt = mutableMapOf<AgentId, Instant>()
    val childInputs = mutableMapOf<AgentId, StableUserMessage>()
    val completedChildren = mutableListOf<AgentId>()
    private var next = root.value + 1

    fun storage(agentId: AgentId) = storages.getValue(agentId)
    override suspend fun getAgentRecord(agentId: AgentId) = records[agentId]
    override suspend fun getAgentCwd(agentId: AgentId) = storages[agentId]?.getSettingsAt(Int.MAX_VALUE)?.cwd
    override suspend fun getAgentStorage(agentId: AgentId) = storages[agentId]
    override suspend fun getSessionName(rootAgentId: AgentId) = sessionNames[rootAgentId]
    override suspend fun renameSession(rootAgentId: AgentId, name: String) {
        if (records[rootAgentId]?.let { it.parentAgentId == null } != true) throw SessionNotFound()
        sessionNames[rootAgentId] = name
    }
    override suspend fun compareAndSetDefaultSessionName(rootAgentId: AgentId, name: String): Boolean {
        if (records[rootAgentId]?.let { it.parentAgentId == null } != true || rootAgentId in sessionNames) return false
        sessionNames[rootAgentId] = name
        return true
    }
    override suspend fun create(cwd: AgentCwd, providerConfig: AgentProviderConfig): AgentId {
        val id = AgentId(next++)
        storages[id] = InMemoryKodexAgentStorage.empty(id, cwd, providerConfig)
        records[id] = StoredAgent(id, id, null, false)
        return id
    }
    override suspend fun delete(rootAgentId: AgentId) {
        records.remove(rootAgentId)
        storages.remove(rootAgentId)
        sessionNames.remove(rootAgentId)
        archivedAt.remove(rootAgentId)
    }
    override suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveResult? {
        val record = records[rootAgentId] ?: return null
        if (record.parentAgentId != null) return null
        val existing = archivedAt[rootAgentId]
        if (existing != null) return SessionArchiveResult(SessionLifecycle.Archived(existing), changed = false)
        val at = Clock.System.now()
        archivedAt[rootAgentId] = at
        return SessionArchiveResult(SessionLifecycle.Archived(at), changed = true)
    }
    override suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveResult? {
        val record = records[rootAgentId] ?: return null
        if (record.parentAgentId != null) return null
        val changed = archivedAt.remove(rootAgentId) != null
        return SessionArchiveResult(SessionLifecycle.Active, changed = changed)
    }
    override suspend fun admitInteractiveControl(
        agentId: AgentId,
        admitTimeout: Duration,
        admit: suspend () -> ControlAdmission,
    ): InteractiveControlAdmissionResult? {
        val record = records[agentId] ?: return null
        val admission = withTimeout(admitTimeout) { admit() }
        if (admission != ControlAdmission.Accepted) {
            return InteractiveControlAdmissionResult(admission)
        }
        val (reopened, reopenedEventId) = if (record.parentAgentId != null && record.completed) {
            val updated = record.copy(completionStatus = null, completionEpoch = record.completionEpoch + 1L)
            records[agentId] = updated
            true to updated.completionEventId
        } else {
            false to null
        }
        val unarchived = record.parentAgentId == null && archivedAt.remove(agentId) != null
        return InteractiveControlAdmissionResult(
            admission,
            reopenedAgent = reopened,
            unarchivedSession = unarchived,
            reopenedCompletionEventId = reopenedEventId,
        )
    }
    override suspend fun spawnSubagent(parentAgentId: AgentId, settings: KodexAgentSettings, initialMessage: StableUserMessage): StoredAgent {
        val id = AgentId(next++)
        storages[id] = InMemoryKodexAgentStorage(settings, id)
        childInputs[id] = initialMessage
        return StoredAgent(id, records.getValue(parentAgentId).rootAgentId, parentAgentId, false).also { records[id] = it }
    }
    override suspend fun completeAgent(
        agentId: AgentId,
        outcome: AgentCompletionOutcome,
        reason: String?,
    ): AgentCompletionResult {
        val record = records.getValue(agentId)
        val parentId = requireNotNull(record.parentAgentId) { "Root Session $agentId cannot be completed." }
        val transitioned = !record.completed
        val completionEpoch = record.completionEpoch
        val completionEventId = DynamicEventId.Completed(agentId, completionEpoch).encode()
        if (transitioned) {
            completedChildren += agentId
            records[agentId] = record.copy(completionStatus = outcome)
            store.enqueueControl(
                parentId,
                TurnControl.Steer(
                    commandId = "event:$completionEventId",
                    targetEpoch = storage(parentId).currentHead().revertClock,
                    events = listOf(StableSubagentCompletedEvent(agentId, outcome, reason, completionEventId)),
                    sourceEventId = completionEventId,
                    ownerAgentId = parentId,
                ),
                ControlDeduplicationScope.System,
            )
        }
        return AgentCompletionResult(
            outcome = record.completionStatus ?: outcome,
            transitioned = transitioned,
            completionEpoch = completionEpoch,
            completionEventId = completionEventId,
        )
    }
    override suspend fun reopenAgent(agentId: AgentId): Boolean = reopenAgentWithResult(agentId).transitioned
    override suspend fun reopenAgentWithResult(agentId: AgentId): AgentReopenResult {
        val record = records[agentId] ?: return AgentReopenResult(false)
        require(record.parentAgentId != null) { "Root Session $agentId cannot be reopened." }
        if (!record.completed) {
            return AgentReopenResult(false, record.completionEpoch, record.completionEventId)
        }
        val updated = record.copy(completionStatus = null, completionEpoch = record.completionEpoch + 1L)
        records[agentId] = updated
        return AgentReopenResult(true, updated.completionEpoch, updated.completionEventId)
    }
    override suspend fun createAgentFork(sourceAgentId: AgentId, untilExclusive: Int?, expectedRevertClock: RevertClock?): AgentForkCopy? {
        val source = storages[sourceAgentId] ?: return null
        val head = source.currentHead()
        if (expectedRevertClock != null && expectedRevertClock != head.revertClock) {
            throw RevertClockMismatchException(expectedRevertClock, head.revertClock)
        }
        if (untilExclusive != null && (untilExclusive < 1 || untilExclusive - 1 > head.headIndex)) throw AgentForkRejected.Boundary()
        val settings = source.getSettingsAt(untilExclusive?.minus(1) ?: head.headIndex)
        val id = create(settings.cwd, settings.runner.providerConfig)
        val sourceTitle = if (records.getValue(sourceAgentId).parentAgentId == null) {
            sessionNames[sourceAgentId] ?: "Session $sourceAgentId"
        } else {
            settings.name.trim().ifEmpty { "Agent #$sourceAgentId" }
        }
        sessionNames[id] = "[fork] $sourceTitle"
        storage(id).initialize(settings)
        return AgentForkCopy(id, settings)
    }
    override suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> =
        records.values.filter { it.parentAgentId == null && (includeArchived || it.agentId !in archivedAt) }.map { getEntry(it.agentId) }

    override suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry {
        val settings = storage(rootAgentId).getSettingsAt(Int.MAX_VALUE)
        val title = sessionNames[rootAgentId]
        val entryLifecycle = SessionLifecycle.fromFacts(archivedAt[rootAgentId], hasSchedule = false)
        val entryHasError = storage(rootAgentId).currentFrontierKind().isError
        return object : KodexSessionEntry {
            override val rootAgentId = rootAgentId
            override val name = title
            override val createdAt = null
            override val lastActivityAt = null
            override val lifecycle = entryLifecycle
            override val hasError = entryHasError
            override val running = false
            override val cwd = settings.cwd
            override val providerConfig = settings.runner.providerConfig
            override suspend fun archive() { archiveSession(rootAgentId) ?: throw SessionNotFound() }
            override suspend fun unarchive() { unarchiveSession(rootAgentId) ?: throw SessionNotFound() }
        }
    }
}

private class RecordingAcp : AcpBridgeRegistry {
    val observed = mutableListOf<AcpBridgeKey>()
    val retired = mutableListOf<AgentId>()
    override suspend fun hasLiveBridge(agentId: AgentId, invocationId: String, envId: String, generation: Long) = false
    override fun observeConfigOptions(key: AcpBridgeKey) =
        flowOf(listOf(AcpConfigOption("mode", "Mode", currentValue = "old"))).also { observed += key }
    override suspend fun onEnvironmentDisconnected(envId: String, generation: Long) = Unit
    override suspend fun closeAgent(agentId: AgentId) { retired += agentId }
    override suspend fun close() = Unit
}
