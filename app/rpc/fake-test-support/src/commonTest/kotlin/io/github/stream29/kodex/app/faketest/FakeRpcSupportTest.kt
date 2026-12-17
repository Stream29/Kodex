package io.github.stream29.kodex.app.faketest

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.rpc.models.streamingCursor
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class FakeRpcSupportTest {
    @Test
    fun taskCatalogStopsAwaitingReplyWhenAllAsksAreCancelled() = runTest {
        withFakeBackendServices(Path(".")) { backend ->
            val id = backend.seedHistory(Path("."), "Work", emptyMap())
            val storage = backend.kernel.requireAgent(id).storage
            val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("scope", "Scope", "Which scope?")))
            val first = storage.createAskUser(questions)
            storage.createAskUser(questions)
            assertEquals(TaskSessionStatus.AwaitingReply, backend.global.listTaskSessions().entries.single().taskStatus)

            storage.cancelAskUser(first.askId, AskUserCancellationReason.WaiterDisconnected)
            assertEquals(TaskSessionStatus.AwaitingReply, backend.global.listTaskSessions().entries.single().taskStatus)

            assertEquals(1, storage.cancelPendingAskUsers(AskUserCancellationReason.AgentCompleted).size)
            val entry = backend.global.listTaskSessions().entries.single()
            assertFalse(entry.hasPendingAsk)
            assertEquals(TaskSessionStatus.Idle, entry.taskStatus)
        }
    }

    @Test
    fun taskCatalogRecognizesSpawnTerminalWaits() = runTest {
        withFakeBackendServices(Path(".")) { backend ->
            val id = backend.seedHistory(Path("."), "Waiting", emptyMap())
            val storage = backend.kernel.requireAgent(id).storage
            val (_, frontier) = storage.beginTurn()
            val startedAt = Instant.fromEpochMilliseconds(1_000)
            val arguments = SpawnTerminalArguments("echo ready", "Run fixture", timeout = 5)
            val spawn = PendingSpawnTerminal("spawn", arguments = arguments)
            storage.commitIfAt(
                frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(UnstableSnapshot(listOf(spawn))),
            )
            assertFalse(backend.global.listTaskSessions().entries.single().awaitingEvent)

            val wait = PendingSpawnTerminalAwait(
                callId = spawn.callId,
                arguments = arguments,
                terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
                startedAt = startedAt,
                timeoutAt = startedAt + 5.seconds,
            )
            storage.replacePendingIfAt(frontier.revertClock, frontier.turnClock, spawn, wait, startedAt)
            assertTrue(backend.global.listTaskSessions().entries.single().awaitingEvent)
        }
    }

    @Test
    fun taskCatalogAndArchiveRoutesTrackLifecycleAndErrorIndependently() = runTest {
        withFakeBackendServices(Path(".")) { backend ->
            val id = backend.seedHistory(Path("."), "Lifecycle", emptyMap())
            val storage = backend.kernel.requireAgent(id).storage
            val (_, frontier) = storage.beginTurn()
            storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(StableError("boom")))
            val errored = backend.global.listTaskSessions().entries.single()
            assertTrue(errored.hasError)
            assertEquals(TaskSessionStatus.Error, errored.taskStatus)
            assertEquals(SessionLifecycle.Active, errored.lifecycle)
            val head = assertIs<CatalogReadResult.GroupsOnly>(backend.global.readCatalog(CatalogReadQuery.GroupsOnly)).groups.single()
            assertTrue(head.partitions.getValue(SessionLifecycleKind.Active).hasError)

            val archived = backend.session.archiveSession(id)
            assertTrue(archived.changed)
            assertTrue(archived.lifecycle.isArchived)
            assertTrue(backend.global.listTaskSessions().entries.isEmpty())
            val archivedEntry = backend.global.listTaskSessions(
                io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery(includeArchived = true),
            ).entries.single()
            assertTrue(archivedEntry.lifecycle.isArchived)
            assertEquals(TaskSessionStatus.Error, archivedEntry.taskStatus)

            val unarchived = backend.session.unarchiveSession(id)
            assertTrue(unarchived.changed)
            assertEquals(SessionLifecycle.Active, unarchived.lifecycle)
        }
    }

    @Test
    fun fakeBackendComputesErrorCapabilitiesAtHistoricalPositionAndEnforcesEntityDomains() = runTest {
        withFakeBackendServices(Path(".")) { backend ->
            val root = backend.seedHistory(Path("."), "Root", emptyMap())
            val storage = backend.kernel.requireAgent(root).storage
            val epoch = storage.currentHead().revertClock
            suspend fun append(vararg commits: io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit): Int {
                val frontier = storage.currentMainTrackFrontier()
                return storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits.toList())
            }
            val emptyErr = append(StableError("empty err"))
            storage.beginTurn()
            val finalErr = append(
                StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = null),
                StableError("final err"),
            )
            storage.beginTurn()
            val compactedErr = append(
                StableSummaryCompaction("summary"),
                StableError("compacted err"),
            )
            append(StableUserMessage(listOf(ContentItem.InputText("later"))))

            assertEquals(
                AgentStateSnapshot(AgentStateValue.Completed.Failure("empty err", false), canResume = false, canCompact = false),
                backend.agent.snapshot(root, AgentSnapshotQuery.Core(TimelineHead(epoch, emptyErr))).core.state,
            )
            assertEquals(
                AgentStateSnapshot(AgentStateValue.Completed.Failure("final err", false), canResume = false, canCompact = true),
                backend.agent.snapshot(root, AgentSnapshotQuery.Core(TimelineHead(epoch, finalErr))).core.state,
            )
            assertEquals(
                AgentStateSnapshot(AgentStateValue.Completed.Failure("compacted err", false), canResume = true, canCompact = true),
                backend.agent.snapshot(root, AgentSnapshotQuery.Core(TimelineHead(epoch, compactedErr))).core.state,
            )
            assertEquals(
                BusinessErrorCode.INVALID_REQUEST,
                assertFailsWith<BusinessCallException> {
                    backend.agent.completeAgent(root, BusinessRequests.CompleteAgent())
                }.reportedError?.code,
            )
            assertEquals(
                BusinessErrorCode.INVALID_REQUEST,
                assertFailsWith<BusinessCallException> {
                    backend.agent.reopenAgent(root)
                }.reportedError?.code,
            )
            assertEquals(SessionLifecycle.Active, backend.global.listSubagents(root).selectedSessionLifecycle)
            val child = assertIs<io.github.stream29.kodex.rpc.models.SubagentSpawnResult.Created>(
                backend.kernel.spawnSubagent(
                    io.github.stream29.kodex.rpc.models.SubagentSpawnRequest(
                        io.github.stream29.kodex.rpc.models.SessionSpawnSource(root, backend.kernel.requireAgent(root).invocationId),
                        "worker",
                        "work",
                    ),
                ),
            ).agentId
            runCurrent()
            backend.agent.observeTurnState(child).first { it == TurnState.NotActive }
            assertNull(backend.global.listSubagents(child).selectedSessionLifecycle)
            backend.agent.completeAgent(child, BusinessRequests.CompleteAgent())
            val childStorage = backend.kernel.requireAgent(child).storage
            val childFrontier = childStorage.currentMainTrackFrontier()
            childStorage.commitIfAt(
                childFrontier.revertClock, childFrontier.turnClock, childFrontier.mainTrackIndex, listOf(StableError("child err")),
            )
            // Exact Idle tail truncation: completed child with Error is NOT truncated even when idleLimit = 0.
            val page = backend.global.listSubagents(
                root,
                io.github.stream29.kodex.rpc.models.SubagentsQuery(includeCompleted = true, idleLimit = 0),
            )
            assertEquals(listOf(child), page.children.map { it.agentId })
            assertTrue(page.children.single().hasError)
            assertEquals(0, page.hiddenIdleCount)
        }
    }

    @Test
    fun messageCommitAdvancesTheObservedHeadAndIsCountedSeparatelyOverHttp() = runTest {
        withFakeBackendServices(Path(".")) { backend ->
            val id = backend.seedHistory(Path("."), "Work", emptyMap())
            val storage = backend.kernel.requireAgent(id).storage
            val frontier = storage.currentMainTrackFrontier()
            val headUpdates = async { backend.agent.observeHead(id).first { it.headIndex > frontier.mainTrackIndex } }
            runCurrent()
            val note = storage.appendMessageCommit("One step", expectedRevertClock = frontier.revertClock)
            val head = headUpdates.await()
            assertEquals(note.index, head.headIndex)
            assertEquals(frontier, storage.currentMainTrackFrontier())

            val group = assertIs<AgentHistoryResult.Group>(
                backend.agent.history(id, AgentHistoryQuery.Group(head, Span(note.index, note.index))),
            )
            assertEquals(head, group.head)
            assertTrue(group.leadingWork.isEmpty())
            val message = group.messages.single()
            assertEquals(note.index, message.key.commitIndex)
            assertEquals(0, message.workItemCount)
            assertEquals("One step", message.message)
        }
    }

    @Test
    fun commandAdmissionDeduplicatesAndExecutionFailureUsesTurnErrors() = runTest {
        withFakeBackendServices(Path(".")) { backend ->
            val id = backend.seedHistory(Path("."), "Test", emptyMap())
            val agent = backend.agent
            val head = agent.observeHead(id).first()
            assertEquals(TurnState.NotActive, agent.observeTurnState(id).first())
            assertTrue(agent.observeControlsSnapshot(id).first().commands.isEmpty())

            val liveErrors = async { backend.global.turnErrors().first() }
            runCurrent()
            val request = TurnControlRequests.AtEpoch(Uuid.random().toString(), RevertClock(head.revertClock.value + 1))
            val receipt = agent.resume(id, request)
            assertEquals(request.commandId, receipt.commandId)
            val rejection = liveErrors.await()
            assertEquals(id, rejection.agentId)
            assertEquals(request.commandId, rejection.error.commandId)
            assertEquals(receipt, agent.resume(id, request))
            val conflict = assertFailsWith<BusinessCallException> { agent.compact(id, request) }
            assertEquals(BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT, conflict.reportedError?.code)
            assertEquals(head, agent.observeHead(id).first())
        }
    }

    @Test
    fun globalErrorFeedDoesNotReplayMissedFailures() = runTest {
        withFakeBackendServices(Path(".")) { backend ->
            val id = backend.seedHistory(Path("."), "Test", emptyMap())
            val missed = TurnError("missed", "resume", "failed", "not replayed")
            val live = missed.copy(commandId = "live")
            backend.emitTurnError(id, missed)
            val errors = async { backend.global.turnErrors().first() }
            runCurrent()
            backend.emitTurnError(id, live)
            assertEquals(AgentTurnError(id, live), errors.await())
        }
    }

    @Test
    fun oneTypedContentStreamReplaysFromTheRequestedOffset() = runTest {
        val firstDelta = CompletableDeferred<Unit>()
        val finishResponse = CompletableDeferred<Unit>()
        withFakeBackendServices(
            Path("."),
            response = {
                val item = ResponseItem.Message(ResponseItemId("answer"), MessageRole.Assistant, emptyList())
                emit(ResponsesStreamEvent.OutputItemAdded(0, item))
                emit(ResponsesStreamEvent.OutputTextDelta("answer", 0, 0, "héllo"))
                firstDelta.complete(Unit)
                finishResponse.await()
                fakeTestAnswer()
            },
        ) { backend ->
            val spawned = assertIs<SessionSpawnResult.Created>(
                backend.global.spawnSession(SessionSpawnRequest(cwd = AgentCwd(FakeDaemonId, Path(".").toString()))),
            )
            val id = spawned.rootAgentId
            val agent = backend.agent
            val start = backend.kernel.requireAgent(id).storage.currentHead()
            assertEquals(start.revertClock, spawned.initialRevertClock)
            val request = TurnControlRequests.Submit(
                Uuid.random().toString(), listOf(ContentItem.InputText("hello")), targetEpoch = spawned.initialRevertClock,
            )
            assertEquals(request.commandId, agent.submit(id, request).commandId)
            val active = agent.observeTurnState(id).filterIsInstance<TurnState.Active>().first {
                (it.phase as? TurnPhase.RequestLlm)?.stream != null
            }
            val stream = checkNotNull(assertIs<TurnPhase.RequestLlm>(active.phase).stream)
            firstDelta.await()
            val frames = agent.observeStreamingContent(id, stream.streamingCursor()).take(2).toList()
            assertEquals(stream.streamingCursor(), assertIs<StreamingContentFrame.Snapshot>(frames[0]).cursor)
            val batch = assertIs<StreamingContentFrame.Deltas>(frames[1])
            assertEquals(stream.streamingCursor(), batch.cursor)
            assertIs<StreamingDelta.PartStarted>(batch.deltas.first())
            val text = assertIs<StreamingDelta.MessageDelta>(batch.deltas[1])
            assertEquals("héllo", text.text)
            val cursor = stream.streamingCursor(1uL)
            val resumed = agent.observeStreamingContent(id, cursor).take(2).toList()
            assertEquals(cursor, assertIs<StreamingContentFrame.Snapshot>(resumed[0]).cursor)
            assertEquals(StreamingContentFrame.Deltas(cursor, listOf(text)), resumed[1])
            finishResponse.complete(Unit)
            agent.observeTurnState(id).first { it == TurnState.NotActive }
            assertTrue(agent.observeHead(id).first().headIndex > start.headIndex)
        }
    }

    @Test
    fun frontendFixtureUsesDecoratedClientAndClosesItsOwner() = runTest {
        withContext(Dispatchers.Default) {
            withTimeout(15.seconds) {
                val headRead = CompletableDeferred<AgentId>()
                val fixture = startFakeRpcFrontendFixture(this, decorate = { client ->
                    object : BusinessHttpClient by client {
                        override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B) =
                            client.snapshots(route, parameters, body).onEach {
                                if (route == StatelessAgentRoutes.headChanges) {
                                    headRead.complete((parameters as BusinessParameters.Agent).agentId)
                                }
                            }
                    }
                })
                try {
                    assertTrue(fixtureDirectories.isDirectory(fixture.root))
                    val session = fixture.create("Renamed fixture")
                    assertEquals("Renamed fixture", session.name.value)
                    assertEquals("", session.settings.value.name)
                    assertEquals(session.agentId, headRead.await())
                    val index = fixture.backend.agent.observeHead(session.agentId).first().headIndex
                    assertEquals(index, fixture.agentBusiness.observeHead(session.agentId).first().headIndex)
                    val spawned = fixture.sessionBusiness.spawnSession(
                        SessionSpawnRequest(cwd = AgentCwd(FakeDaemonId, fixture.root.toString())),
                    )
                    assertIs<SessionSpawnResult.Created>(spawned)
                } finally {
                    fixture.closeAndJoin()
                }
                assertFalse(fixtureDirectories.exists(fixture.root))
            }
        }
    }

    @Test
    fun fakeGlobalBackendEnforcesAcpClientConflictsCacheLifecycleAndUsageEof() = runTest {
        withFakeBackendServices(Path(".")) { backend ->
            val created = backend.global.upsertAcpClientConfig(
                id = "acp-fake-1",
                name = "AGY",
                environmentId = FakeDaemonId,
                command = "agy",
                args = listOf("acp"),
                defaults = mapOf("model" to "m1"),
            )
            val seededOptions = listOf(
                AcpConfigOption("model", "Model", currentValue = "m1", options = listOf(AcpConfigChoice("m1", "M1"))),
            )
            backend.globals.acpClientsFlow.update { list ->
                list.map { if (it.id == created.id) it.copy(cachedConfigOptions = seededOptions) else it }
            }

            // Rename-only edit with same launch key preserves cached options.
            val renamed = backend.global.upsertAcpClientConfig(
                id = created.id,
                name = "AGY Renamed",
                environmentId = FakeDaemonId,
                command = "agy",
                args = listOf("acp"),
                defaults = mapOf("model" to "m2"),
            )
            assertEquals(seededOptions, renamed.cachedConfigOptions)

            // Cross-environment edit (including unknown target env) rejects with 409 conflict and leaves stored profile intact.
            val crossEnv = assertFailsWith<BusinessCallException> {
                backend.global.upsertAcpClientConfig(
                    id = created.id,
                    name = "Moved",
                    environmentId = "other-env",
                    command = "agy",
                    args = listOf("acp"),
                    defaults = emptyMap(),
                )
            }
            assertEquals(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT, crossEnv.reportedError?.code)
            assertEquals(BusinessEffect.NotApplied, crossEnv.reportedError?.effect)
            assertEquals(renamed, backend.global.listAcpClientConfigs().single())

            // G116 usage stream closes on launch-key change (EOF) so watch recovery reconnects and observes recomputed eligibility.
            val firstUsageSeen = CompletableDeferred<Unit>()
            val usageStates = async {
                backend.global.getAcpClientAccountUsageFlow(created.id)
                    .onEach { firstUsageSeen.complete(Unit) }
                    .take(2)
                    .toList()
            }
            firstUsageSeen.await()
            val updated = backend.global.upsertAcpClientConfig(
                id = created.id,
                name = "Codex v2",
                environmentId = FakeDaemonId,
                command = "codex-acp",
                args = listOf("--beta"),
                defaults = mapOf("model" to "m2"),
            )
            assertTrue(updated.cachedConfigOptions.isEmpty())
            assertEquals(
                listOf(
                    AcpAccountUsageState.Idle,
                    AcpAccountUsageState.Unavailable(AcpAccountUsageUnavailableReason.UnsupportedClient),
                ),
                usageStates.await(),
            )

            // Active session referencing the client blocks deletion with 409 conflict until the session is deleted.
            val spawned = assertIs<SessionSpawnResult.Created>(
                backend.global.spawnSession(
                    SessionSpawnRequest(
                        cwd = AgentCwd(FakeDaemonId, Path(".").toString()),
                        providerConfig = AgentProviderConfig.Acp(created.id),
                    ),
                ),
            )
            val deleteConflict = assertFailsWith<BusinessCallException> {
                backend.global.deleteAcpClientConfig(created.id)
            }
            assertEquals(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT, deleteConflict.reportedError?.code)
            assertEquals(BusinessEffect.NotApplied, deleteConflict.reportedError?.effect)
            assertEquals(1, backend.global.listAcpClientConfigs().size)

            assertTrue(backend.global.deleteSession(spawned.rootAgentId))
            assertTrue(backend.global.deleteAcpClientConfig(created.id))
            assertTrue(backend.global.listAcpClientConfigs().isEmpty())
        }
    }
}
