@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.AgentForkCopy
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.inmemory.InMemoryKodexSessionRepository
import io.github.stream29.kodex.agentsession.test.testKodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.forcedCompact
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ext.appendCompaction
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.rpcexception.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.test.*
import kotlin.time.Instant

val backendSessionManagementTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("spawn inherits only configuration from a matching live owner; rejects stale and forged sources") {
        runtimeFixture { repository, _, runtime ->
            val management = testSessionManagement(repository)
            val directory = SystemCoroutineFileSystem.resolve(SystemTemporaryDirectory)
            val source = assertIs<SessionSpawnResult.Created>(management.spawnSession(SessionSpawnRequest(
                cwd = AgentCwd(FixtureDaemonId, directory.toString()),
                providerConfig = AgentProviderSelection.Responses(
                    providerId = "test-provider",
                    model = OpenAiModelId("caller"), reasoningEffort = ReasoningEffort.High, serviceTier = ServiceTier.Flex,
                ),
                requestUserInputMode = RequestUserInputMode.NoQuestion,
            )) { _ -> emptyList() })
            val caller = repository.openSessions.value.getValue(source.rootAgentId)
            val previous = caller.storage.getSettingsAt(0)
            val previousRunner = assertIs<AgentRunnerSettings.Responses>(previous.runner)
            caller.runtime.appendUserMessage(listOf(ContentItem.InputText("caller-only history")))
            val copied = assertIs<SessionSpawnResult.Created>(management.spawnSession(SessionSpawnRequest(
                source = SessionSpawnSource(source.rootAgentId, source.invocationId),
                providerConfig = previousRunner.providerConfig.toSelection().copy(serviceTier = ServiceTier.Default),
            )) { _ -> emptyList() })
            val fresh = repository.openSessions.value.getValue(copied.rootAgentId).storage.getSettingsAt(0)
            val freshRunner = assertIs<AgentRunnerSettings.Responses>(fresh.runner)
            assertEquals(previousRunner.providerConfig.model, freshRunner.providerConfig.model)
            assertEquals(previousRunner.reasoning.effort, freshRunner.reasoning.effort)
            assertEquals(previous.requestUserInputMode, fresh.requestUserInputMode)
            assertEquals(AgentCwd(FixtureDaemonId, directory.toString()), fresh.cwd)
            assertEquals(ServiceTier.Default, freshRunner.providerConfig.serviceTier)
            assertEquals("Session ${copied.rootAgentId}", fresh.name)
            assertNotEquals(previous.windowId, fresh.windowId)
            assertNotEquals(previous.turnId, fresh.turnId)
            assertEquals(0, runtime.getLatestIndex(copied.rootAgentId))
            assertFailsWith<AgentNotActive> {
                runtime.submit(copied.rootAgentId, listOf(ContentItem.InputText("wrong owner")), source.invocationId)
            }
            assertEquals(0, runtime.getLatestIndex(copied.rootAgentId))
            val unchanged = repository.listEntries().map { it.rootAgentId }
            val request = SessionSpawnRequest(AgentCwd(FixtureDaemonId, directory.toString()), source = SessionSpawnSource(source.rootAgentId, "other-backend"))
            assertEquals(SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidSource), management.spawnSession(request) { _ -> emptyList() })
            repository.closeSession(source.rootAgentId)
            repository.open(source.rootAgentId)
            assertEquals(SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidSource),
                management.spawnSession(request.copy(source = SessionSpawnSource(source.rootAgentId, source.invocationId))) { _ -> emptyList() })
            assertEquals(unchanged, repository.listEntries().map { it.rootAgentId })
            assertEquals(SessionSpawnResult.Rejected(SessionSpawnRejection.EnvironmentRequired),
                management.spawnSession(SessionSpawnRequest()) { _ -> emptyList() })
            assertEquals(SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration),
                management.spawnSession(SessionSpawnRequest(AgentCwd(FixtureDaemonId, "/ignored"), FixtureProvider.toSelection().copy(model = OpenAiModelId("unavailable")))) { _ ->
                    listOf(ModelInfo(slug = OpenAiModelId("available"), displayName = "Fixture"))
                })
        }
    }

    test("catalog preserves missing dates and does not activate entries") {
        runtimeFixture { repository, initial, runtime ->
            val management = testSessionManagement(repository)
            assertTrue(management.deleteSession(initial))
            assertEquals(emptyList(), management.getSessionCatalog(false))
            val index = repository.seedTestAgent()
            val row = management.getSessionCatalog(false).single()
            assertEquals(index, row.rootAgentId)
            assertNull(row.name)
            assertNull(row.createdAt)
            assertNull(row.updatedAt)
            assertFalse(row.isActive)
            assertFalse(row.running)
            assertFailsWith<AgentNotActive> { runtime.getLatestIndex(row.rootAgentId) }
        }
    }

    test("creation captures current backend defaults once and preserves prior settings title and identity semantics") {
        runtimeFixture { repository, _, runtime ->
            var defaults = testNewSessionDefaults()
            var captures = 0
            val management = testSessionManagement(repository, { captures++; defaults })
            val cwd = "/daemon/workspace/项目 with spaces"
            val first = management.spawnTestSession(cwd)
            val original = repository.openSessions.value.getValue(first).storage.getSettingsAt(0)
            defaults = KodexNewSessionSettings(
                providerConfig = FixtureProvider.toSelection().copy(
                    model = OpenAiModelId("new-backend-model"),
                    reasoningEffort = ReasoningEffort.High,
                    serviceTier = ServiceTier.Ultrafast,
                ),
                requestUserInputMode = RequestUserInputMode.NoQuestion,
            )
            val second = management.spawnTestSession(cwd)
            val a = repository.openSessions.value.getValue(first).storage.getSettingsAt(0)
            val b = repository.openSessions.value.getValue(second).storage.getSettingsAt(0)
            val aRunner = assertIs<AgentRunnerSettings.Responses>(a.runner)
            val bRunner = assertIs<AgentRunnerSettings.Responses>(b.runner)
            assertEquals(2, captures)
            assertEquals(original, a)
            assertEquals(testNewSessionDefaults().providerConfig, aRunner.providerConfig.toSelection())
            assertEquals(defaults.providerConfig, bRunner.providerConfig.toSelection())
            assertEquals(defaults.requestUserInputMode, b.requestUserInputMode)
            assertEquals(AgentCwd(FixtureDaemonId, cwd), a.cwd)
            assertEquals(AgentCwd(FixtureDaemonId, cwd), b.cwd)
            assertEquals("Session $first", a.name)
            assertEquals("Session $second", b.name)
            assertNotEquals(a.turnId, b.turnId)
            assertNotEquals(a.windowId, b.windowId)
            assertEquals(0, runtime.getLatestIndex(first))
            assertNull(
                repository.openSessions.value.getValue(first).storage
                    .getCommitAtOrBefore(Int.MAX_VALUE, AgentCommitType.IndexTypes),
            )
            val row = management.getSessionCatalog(false).single { it.rootAgentId == first }
            assertNotNull(row.createdAt)
            assertEquals(row.createdAt, row.updatedAt)
            assertTrue(row.isActive)
            assertFalse(row.running)
        }
    }

    test("catalog ordering and timestamp zero stay distinct from later timestamps") {
        runtimeFixture { repository, _, _ ->
            val management = testSessionManagement(repository)
            val a = repository.seedTestAgent()
            val b = repository.seedTestAgent()
            val timestamp = Instant.parse("2099-01-01T00:00:00Z")
            for (index in listOf(a, b)) {
                val temporary = repository.open(index)
                try {
                    temporary.runtime.modify {
                        it.commit(
                            FixtureAgentSettings.copy(name = "init-without-timestamp"),
                        )
                        it.commit(
                            FixtureAgentSettings.copy(name = "late"),
                            timestamp,
                        )
                    }
                } finally {
                    repository.closeSession(index)
                }
            }
            val entries = management.getSessionCatalog(false)
            assertEquals(listOf(b, a), entries.take(2).map { it.rootAgentId })
            entries.take(2).forEach {
                assertNotNull(it.createdAt)
                assertNotEquals(timestamp, it.createdAt)
                assertEquals(timestamp, it.updatedAt)
                assertFalse(it.isActive)
            }
        }
    }

    test("archive is idempotent and changes neither owner nor execution") {
        runtimeFixture { repository, index, _ ->
            val management = testSessionManagement(repository)
            val owner = repository.openSessions.value.getValue(index)
            management.archiveSession(index)
            management.archiveSession(index)
            assertEquals(emptyList(), management.getSessionCatalog(false))
            val archived = management.getSessionCatalog(true).single()
            assertTrue(archived.archived)
            assertTrue(archived.isActive)
            assertSame(owner, repository.openSessions.value.getValue(index))
            management.unarchiveSession(index)
            management.unarchiveSession(index)
            assertFalse(management.getSessionCatalog(false).single().archived)
            assertFailsWith<SessionNotFound> { management.archiveSession(AgentId(index.value + 999)) }
            assertFailsWith<SessionNotFound> { management.unarchiveSession(AgentId(index.value + 999)) }
        }
    }

    test("session management operations reject child AgentId without mutating root or child") {
        runtimeFixture { repository, rootId, _ ->
            val sqlite = repository as InMemoryKodexSessionRepository
            val management = testSessionManagement(repository)
            val child = sqlite.seedTestChild(rootId)
            assertFailsWith<SessionNotFound> { management.archiveSession(child.agentId) }
            assertFailsWith<SessionNotFound> { management.unarchiveSession(child.agentId) }
            assertFailsWith<SessionNotFound> { management.deleteSession(child.agentId) }
            assertFalse(management.getSessionCatalog(false).single().archived)
            assertEquals(child, sqlite.getAgentRecord(child.agentId))
        }
    }

    test("history fork preserves source and inherited identity but appends a fresh current turn") {
        runtimeFixture { repository, agentId, runtime ->
            val management = testSessionManagement(repository, { error("Fork must not read global defaults") })
            val session = repository.openSessions.value.getValue(agentId)
            val source = session.storage as ObservableKodexAgentStorage
            val nonce = source.cacheNonce.value
            val settings = source.getSettingsAt(0)
            val runner = assertIs<AgentRunnerSettings.Responses>(settings.runner)
            val cursor = StableContinuation(
                ContinuationCursor.Responses(runner.providerConfig.providerId, runner.providerConfig.model, settings.cwd, turnState = "private"),
                nonce,
            )
            session.runtime.modify {
                it.commit(listOf(StableUserMessage(listOf(ContentItem.InputText("keep"))), cursor))
            }
            val boundarySettings = session.storage.getSettingsAt(1)
            session.runtime.appendUserMessage(listOf(ContentItem.InputText("remove")))
            val fork = management.forkAgentHistory(agentId, 2, nonce)
            assertFalse(management.getSessionCatalog(false).single { it.rootAgentId == fork }.isActive)
            val target = repository.open(fork).storage
            assertEquals(
                source.getCommitExact(1, AgentCommitType.IndexTypes)?.commit,
                target.getCommitExact(1, AgentCommitType.IndexTypes)?.commit,
            )
            assertNull(target.getCommitExact(2, AgentCommitType.IndexTypes))
            assertEquals(boundarySettings, target.getSettingsAt(1))
            val current = target.getSettingsAt(target.latestIndex())
            assertNotEquals(boundarySettings.threadId, current.threadId)
            assertNotEquals(boundarySettings.turnId, current.turnId)
            assertEquals(boundarySettings.runner, current.runner)
            val forkFrontier = target.currentFrontier()
            assertEquals(StableContinuationInvalid("fork"), target.getCommitExact(forkFrontier.latestIndex, AgentCommitType.ContinuationTypes)?.commit)
            assertNull(target.latestActiveContinuation(forkFrontier.epoch, forkFrontier.latestIndex))
            assertEquals(cursor, source.latestActiveContinuation(nonce, source.latestIndex()))
            assertEquals(boundarySettings.windowId, current.windowId)
            assertEquals("[fork] ${boundarySettings.name}", current.name)
            assertEquals(2, runtime.getLatestIndex(agentId))
            assertEquals(nonce, source.cacheNonce.value)
        }
    }

    test("both Agent fork paths drop child creation rows including a source tail") {
        runtimeFixture { repository, agentId, _ ->
            val sqlite = repository as InMemoryKodexSessionRepository
            val management = testSessionManagement(repository)
            val session = sqlite.open(agentId)
            val child = sqlite.seedTestChild(agentId)
            val notice = StableSubagentCreatedEvent(child.agentId)
            session.runtime.appendUserMessage(listOf(ContentItem.InputText("before")))
            val inside = session.runtime.modify { it.commit(notice) }
            session.runtime.appendUserMessage(listOf(ContentItem.InputText("after")))
            val tail = session.runtime.modify { it.commit(notice) }
            val nonce = session.storage.cacheNonce.value
            for (fork in listOf(management.forkAgent(agentId), management.forkAgentHistory(agentId, tail + 1, nonce))) {
                val target = sqlite.open(fork).storage
                assertNull(target.getCommitExact(inside, AgentCommitType.IndexTypes))
                assertNull(target.getCommitExact(tail, AgentCommitType.IndexTypes))
                for (retained in listOf(inside - 1, tail - 1)) {
                    val message = session.storage.getCommitExact(retained, AgentCommitType.IndexTypes)
                    assertNotNull(message)
                    assertEquals(message.commit, target.getCommitExact(retained, AgentCommitType.IndexTypes)?.commit)
                }
                assertTrue(target.getSettingsAt(target.latestIndex()).name.startsWith("[fork]"))
            }
            assertEquals(notice, session.storage.getCommitExact(inside, AgentCommitType.IndexTypes)?.commit)
            assertEquals(notice, session.storage.getCommitExact(tail, AgentCommitType.IndexTypes)?.commit)
            assertEquals(child, sqlite.getAgentRecord(child.agentId))
            assertEquals(nonce, session.storage.cacheNonce.value)
        }
    }

    test("compacted fork keeps only the selected window and can manually resume after reopening") {
        val requests = mutableListOf<ResponsesApiRequest>()
        val client = mockOpenAiClient {
            createResponse { request ->
                requests += request
                flowOf(
                    ResponsesStreamEvent.OutputItemDone(
                        0, ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("continued"))),
                    ),
                    ResponsesStreamEvent.Completed(Response(id = "fork-finish", endTurn = true)),
                )
            }
            createRemoteCompactionV2Response {
                RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "recompacted"), null)
            }
        }
        runtimeFixture(client) { repository, agentId, _ ->
            val management = testSessionManagement(repository)
            val source = repository.open(agentId)
            val dropped = source.runtime.appendUserMessage(listOf(ContentItem.InputText("old raw message")))
            val ask = source.runtime.createAskUser(
                RequestUserInputArgs(listOf(RequestUserInputQuestion(id = "question", header = "H", question = "Continue?"))),
            )
            val first = StableContextCompaction(encryptedContent = "first-window")
            val second = StableContextCompaction(encryptedContent = "future-window")
            val (one, two) = source.runtime.modify {
                val one = it.appendCompaction(first, Instant.DISTANT_PAST, "window-1", it.getSettingsAt(it.latestIndex()))
                val two = it.appendCompaction(second, Instant.DISTANT_PAST, "window-2", it.getSettingsAt(one))
                one to two
            }
            val nonce = source.storage.cacheNonce.value
            val before = source.storage.getCommitsIn(0..two)

            val originalPrefix = repository.open(management.forkAgentHistory(agentId, one, nonce))
            assertNotNull(originalPrefix.storage.getCommitExact(dropped, AgentCommitType.IndexTypes))
            assertNull(originalPrefix.storage.getCommitExact(one, AgentCommitType.IndexTypes))
            val latest = repository.open(management.forkAgent(agentId))
            assertNull(latest.storage.getCommitExact(one, AgentCommitType.IndexTypes))
            assertEquals(second, latest.storage.getCommitExact(two, AgentCommitType.IndexTypes)?.commit)
            assertEquals(listOf(ask), latest.storage.getAskUsersAt(two))
            assertEquals(KodexAgentStateValue.Empty, latest.runtime.state.value)

            val fork = management.forkAgentHistory(agentId, two, nonce)
            assertTrue(requests.isEmpty())
            val target = repository.open(fork)
            assertNull(target.storage.getCommitExact(dropped))
            assertEquals(first, target.storage.getCommitExact(one, AgentCommitType.IndexTypes)?.commit)
            assertNull(target.storage.getCommitExact(two, AgentCommitType.IndexTypes))
            assertEquals("window-1", target.storage.getSettingsAt(target.storage.latestIndex()).windowId)
            assertEquals(KodexAgentStateValue.Empty, target.runtime.state.value)
            assertEquals(listOf(ask), target.storage.getAskUsersAt(one))
            val refork = repository.open(management.forkAgent(fork))
            assertEquals(KodexAgentStateValue.Empty, refork.runtime.state.value)
            assertEquals(listOf(ask), refork.storage.getAskUsersAt(one))

            target.runtime.appendUserMessage(listOf(ContentItem.InputText("new branch message")))
            target.runtime.resume()
            assertEquals(KodexAgentStateValue.AssistantMessage, target.runtime.state.value)
            val compactedAgain = target.runtime.forcedCompact()
            val recompactedFork = repository.open(management.forkAgent(fork))
            assertEquals(KodexAgentStateValue.Empty, recompactedFork.runtime.state.value)
            assertNull(recompactedFork.storage.getCommitExact(one, AgentCommitType.IndexTypes))
            assertEquals("recompacted", (recompactedFork.storage.getCommitExact(compactedAgain, AgentCommitType.IndexTypes)?.commit as StableContextCompaction).encryptedContent)
            repository.closeSession(fork)
            val reopened = repository.open(fork)
            reopened.runtime.modify { it.revert(one + 1) }
            assertEquals(KodexAgentStateValue.Empty, reopened.runtime.state.value)
            reopened.runtime.appendUserMessage(listOf(ContentItem.InputText("follow-up after reopen")))
            reopened.runtime.resume()
            for (request in requests) {
                assertTrue(request.input.any { it is ResponseItem.Compaction && it.encryptedContent == "first-window" })
                assertFalse(request.input.filterIsInstance<ResponseItem.Message>().any {
                    ContentItem.InputText("old raw message") in it.content
                })
            }
            assertEquals(2, requests.size)
            assertEquals(before, source.storage.getCommitsIn(0..two))
            assertEquals(nonce, source.storage.cacheNonce.value)
        }
    }

    test("history admission rejects stale or invalid boundaries without creating targets") {
        runtimeFixture { repository, agentId, runtime ->
            val management = testSessionManagement(repository)
            val nonce = runtime.getCacheNonce(agentId)
            assertFailsWith<CacheNonceMismatch> { management.forkAgentHistory(agentId, 1, nonce xor 1) }
            assertFailsWith<IllegalArgumentException> { management.forkAgentHistory(agentId, 0, nonce) }
            assertFailsWith<IllegalArgumentException> { management.forkAgentHistory(agentId, 2, nonce) }
            assertEquals(listOf(agentId), repository.listEntries().map { it.rootAgentId })
            repository.closeSession(agentId)
            assertFailsWith<AgentNotActive> { management.forkAgentHistory(agentId, 1, nonce) }
            assertFailsWith<AgentNotFound> { management.forkAgent(AgentId(agentId.value + 999)) }
            assertFailsWith<AgentNotFound> { management.forkAgentHistory(AgentId(agentId.value + 999), 1, nonce) }
            assertEquals(nonce, repository.open(agentId).storage.cacheNonce())
            assertEquals(listOf(agentId), repository.listEntries().map { it.rootAgentId })
        }
    }

    test("exact child fork allocates a distinct root Session and does not clone any descendants") {
        runtimeFixture { repository, root, _ ->
            val sqlite = repository as InMemoryKodexSessionRepository
            val management = testSessionManagement(repository)
            val childCwd = AgentCwd("worker-host", "/child")
            val childProvider = FixtureProvider.copy(model = OpenAiModelId("child-model"))
            val child = sqlite.createChild(root, childCwd, childProvider)
            val unrelatedSession = management.spawnTestSession("~")
            assertNotEquals(child.agentId, unrelatedSession)
            val grandchild = sqlite.seedTestChild(child.agentId, childCwd)
            val source = checkNotNull(sqlite.openAgent(child.agentId))
            val initial = KodexAgentSettings(
                cwd = childCwd,
                name = "Child title",
                runner = AgentRunnerSettings.Responses(childProvider),
            )
            source.runtime.modify { it.initialize(initial) }
            val childMessage = source.runtime.appendUserMessage(listOf(ContentItem.InputText("child history")))
            val childSpawn = source.runtime.modify { it.commit(StableSubagentCreatedEvent(grandchild.agentId)) }
            val before = source.storage.getCommitsIn(0..childSpawn)
            val nonce = source.storage.cacheNonce.value

            for (fork in listOf(management.forkAgent(child.agentId), management.forkAgentHistory(child.agentId, childSpawn, nonce))) {
                val target = repository.open(fork).storage
                val record = assertNotNull(repository.getAgentRecord(fork))
                assertEquals(fork, record.rootAgentId)
                assertNull(record.parentAgentId)
                assertFalse(record.completed)
                assertEquals(
                    initial.runner.providerConfig,
                    target.getSettingsAt(0).runner.providerConfig,
                )
                assertEquals(initial.cwd, target.getSettingsAt(target.latestIndex()).cwd)
                assertEquals(childCwd, repository.getAgentCwd(fork))
                assertEquals("[fork] Child title", target.getSettingsAt(target.latestIndex()).name)
                assertEquals(source.storage.getCommitExact(childMessage, AgentCommitType.IndexTypes)?.commit,
                    target.getCommitExact(childMessage, AgentCommitType.IndexTypes)?.commit)
                assertNull(target.getCommitExact(childSpawn, AgentCommitType.IndexTypes))
            }
            assertEquals(grandchild, repository.getAgentRecord(grandchild.agentId))
            assertEquals(before, source.storage.getCommitsIn(0..childSpawn))
            assertEquals(nonce, source.storage.cacheNonce.value)
        }
    }

    test("fork rejects an uninitialized exact child before allocating a Session") {
        runtimeFixture { repository, root, _ ->
            val management = testSessionManagement(repository)
            val child = (repository as InMemoryKodexSessionRepository).seedTestChild(root)
            assertFailsWith<IllegalArgumentException> { management.forkAgent(child.agentId) }
            val active = checkNotNull(repository.openAgent(child.agentId))
            assertFailsWith<IllegalArgumentException> {
                management.forkAgentHistory(child.agentId, 1, active.storage.cacheNonce.value)
            }
            assertEquals(listOf(root), repository.listEntries().map { it.rootAgentId })
            assertEquals(-1, active.storage.latestIndex())
        }
    }

    test("fork cleans its target when opening it to update the title fails") {
        runtimeFixture { original, agentId, _ ->
            val source = original.openSessions.value.getValue(agentId)
            val before = source.storage.getCommitsIn(0..source.storage.latestIndex())
            val failingRepository = object : KodexSessionRepository by original {
                override suspend fun open(rootAgentId: AgentId): KodexAgentSession = error("Injected fork target open failure.")
            }
            val failure = assertFailsWith<IllegalStateException> { testSessionManagement(failingRepository).forkAgent(agentId) }
            assertEquals("Injected fork target open failure.", failure.message)
            assertEquals(listOf(agentId), original.listEntries().map { it.rootAgentId })
            assertSame(source, original.openSessions.value[agentId])
            assertEquals(before, source.storage.getCommitsIn(0..source.storage.latestIndex()))
        }
    }

    test("cancelling the fork waiter does not revoke accepted work") {
        runtimeFixture { original, agentId, _ ->
            val copied = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val delayingRepository = object : KodexSessionRepository by original {
                override suspend fun createAgentFork(
                    sourceAgentId: AgentId,
                    expectedOwner: KodexAgentSession?,
                    untilExclusive: Int?,
                    expectedCacheNonce: Long?,
                ): AgentForkCopy? {
                    val result = original.createAgentFork(sourceAgentId, expectedOwner, untilExclusive, expectedCacheNonce)
                    copied.complete(Unit)
                    release.await()
                    return result
                }
            }
            val management = testSessionManagement(delayingRepository)
            val caller = async { management.forkAgent(agentId) }
            try {
                copied.await()
                caller.cancelAndJoin()
                release.complete(Unit)
                val target = management.getSessionCatalog(false).single { it.rootAgentId != agentId }
                assertEquals("[fork] Session $agentId", target.name)
                assertFalse(target.isActive)
            } finally {
                release.complete(Unit)
            }
        }
    }

    test("current fork leaves an inactive archived source and its new Session closed") {
        runtimeFixture { repository, agentId, _ ->
            val management = testSessionManagement(repository, { error("Fork must not read global defaults") })
            repository.openSessions.value.getValue(agentId).runtime.appendUserMessage(listOf(ContentItem.InputText("history")))
            management.archiveSession(agentId)
            repository.closeSession(agentId)
            val fork = management.forkAgent(agentId)
            val entries = management.getSessionCatalog(true)
            assertEquals(2, entries.size)
            assertTrue(entries.none { it.isActive })
            assertTrue(entries.single { it.rootAgentId == agentId }.archived)
            assertFalse(entries.single { it.rootAgentId == fork }.archived)
            assertNotNull(repository.open(fork).storage.getCommitExact(1, AgentCommitType.IndexTypes))
        }
    }

    test("running source cannot fork and catalog running is independent of frontends") {
        val entered = CompletableDeferred<Unit>()
        runtimeFixture(
            mockOpenAiClient {
                createResponse {
                    flow {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
            },
        ) { repository, agentId, runtime ->
            val management = testSessionManagement(repository)
            repository.openSessions.value.getValue(agentId).runtime.appendUserMessage(listOf(ContentItem.InputText("run")))
            val waiter = async { runtime.resume(agentId) }
            entered.await()
            waiter.cancelAndJoin()
            assertTrue(management.getSessionCatalog(false).single().running)
            assertFailsWith<IllegalArgumentException> { management.forkAgent(agentId) }
            assertFailsWith<IllegalArgumentException> { management.forkAgentHistory(agentId, 1, runtime.getCacheNonce(agentId)) }
            assertTrue(management.deleteSession(agentId))
            assertEquals(emptyList(), management.getSessionCatalog(false))
            assertFalse(management.deleteSession(agentId))
            assertNotEquals(agentId, management.spawnTestSession("~"))
        }
    }

    test("created session remains when later submission fails") {
        runtimeFixture { repository, _, _ ->
            val management = testSessionManagement(repository)
            val created = management.spawnTestSession("~")
            assertFailsWith<IllegalStateException> {
                error("separate submission failed")
            }
            assertTrue(management.getSessionCatalog(false).any { it.rootAgentId == created })
            assertEquals(1, repository.openSessions.value.getValue(created).runtime.appendUserMessage(listOf(ContentItem.InputText("retry draft"))))
        }
    }

    test("creation failure cleans its reserved entry without inventing a result") {
        coroutineScope {
            val original = InMemoryKodexSessionRepository(testKodexAgentDependencies())
            try {
                val failingRepository = object : KodexSessionRepository by original {
                    override suspend fun open(rootAgentId: AgentId): KodexAgentSession = error("load failed")
                }
                val management = testSessionManagement(failingRepository)
                val failure = assertFailsWith<IllegalStateException> {
                    management.spawnTestSession("~")
                }
                assertEquals("load failed", failure.message)
                assertTrue(original.listEntries().isEmpty())
            } finally {
                original.cancelAndJoin()
            }
        }
    }

    test("cancelling the creation waiter does not revoke accepted initialization") {
        coroutineScope {
            val opened = CompletableDeferred<KodexAgentSession>()
            val release = CompletableDeferred<Unit>()
            val original = InMemoryKodexSessionRepository(testKodexAgentDependencies())
            try {
                val delayedRepository = object : KodexSessionRepository by original {
                    override suspend fun open(rootAgentId: AgentId): KodexAgentSession {
                        val session = original.open(rootAgentId)
                        opened.complete(session)
                        release.await()
                        return session
                    }
                }
                var defaults = testNewSessionDefaults()
                val captured = defaults
                var captures = 0
                val management = testSessionManagement(delayedRepository, { captures++; defaults })
                val waiter = async { management.spawnTestSession("~") }
                val session = opened.await()
                defaults = defaults.copy(
                    providerConfig = FixtureProvider.toSelection().copy(
                        model = OpenAiModelId("changed-during-initialization"),
                        reasoningEffort = ReasoningEffort.High,
                        serviceTier = ServiceTier.Ultrafast,
                    ),
                    requestUserInputMode = RequestUserInputMode.NoQuestion,
                )
                waiter.cancelAndJoin()
                release.complete(Unit)
                session.runtime.latestIndex.first { it >= 0 }
                val initialized = session.storage.getSettingsAt(0)
                val initializedRunner = assertIs<AgentRunnerSettings.Responses>(initialized.runner)
                assertEquals("Session 0", initialized.name)
                assertEquals(1, captures)
                assertEquals(captured.providerConfig, initializedRunner.providerConfig.toSelection())
                assertEquals(captured.requestUserInputMode, initialized.requestUserInputMode)
                assertEquals(1, original.listEntries().size)
            } finally {
                release.complete(Unit)
                original.cancelAndJoin()
            }
        }
    }
}

private fun testSessionManagement(
    repository: KodexSessionRepository,
    newSessionDefaults: () -> KodexNewSessionSettings = ::testNewSessionDefaults,
    titleSettings: () -> SessionTitleSettings = { SessionTitleSettings(enabled = false) },
    titleGenerator: SessionTitleGenerator = SessionTitleGenerator { _, _, _ -> error("unused") },
): BackendSessionManagement =
    BackendSessionManagement(
        repository = repository,
        titleSettings = titleSettings,
        titleGenerator = titleGenerator,
        creation = AgentCreationResolver(defaults = newSessionDefaults, validateDirectory = { id, query ->
            assertEquals(FixtureDaemonId, id)
            DirectoryValidationResult.Directory(if (query.path in listOf(".", "~")) "/home/fixture" else query.path)
        }),
    )

private fun testNewSessionDefaults(): KodexNewSessionSettings =
    KodexNewSessionSettings(providerConfig = FixtureProvider.toSelection())

private suspend fun BackendSessionManagement.spawnTestSession(cwd: String): AgentId =
    assertIs<SessionSpawnResult.Created>(spawnSession(SessionSpawnRequest(AgentCwd(FixtureDaemonId, cwd))) {
        emptyList()
    }).rootAgentId
