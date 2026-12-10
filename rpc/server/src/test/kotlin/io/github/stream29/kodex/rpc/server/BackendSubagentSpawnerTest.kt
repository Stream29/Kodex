package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult


import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentsession.inmemory.InMemoryKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentCreationMode
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.SubagentSpawnStage
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlin.test.*

val backendSubagentSpawnerTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("unavailable bound daemons reject child creation before allocation") {
        runtimeFixture { repository, rootId, _ ->
            val root = checkNotNull(repository.openAgent(rootId))
            val request = SubagentSpawnRequest(SessionSpawnSource(rootId, root.runtime.invocationId), "Worker", "task")
            for ((reason, expected) in listOf(
                DirectoryQueryFailure.UnknownEnvironment to SubagentSpawnRejection.UnknownEnvironment,
                DirectoryQueryFailure.EnvironmentOffline to SubagentSpawnRejection.EnvironmentOffline,
                DirectoryQueryFailure.EnvironmentRevoked to SubagentSpawnRejection.EnvironmentRevoked,
            )) {
                val spawner = BackendSubagentSpawner(
                    repository = repository,
                    models = { _ -> emptyList() },
                    allocate = { _, _, _, _ -> error("Must not allocate a child") },
                    discardUninitialized = { error("No child was allocated") },
                    record = { _, _ -> error("No child was allocated") },
                    submit = { _, _ -> error("No child was allocated") },
                    creation = AgentCreationResolver(validateDirectory = { id, query ->
                        assertEquals(FixtureDaemonId, id)
                        assertEquals(FixtureDaemonId, query.environmentId)
                        DirectoryValidationResult.Failure(reason)
                    }),
                )
                assertEquals(SubagentSpawnResult.Rejected(expected), spawner.spawn(root, request))
            }
        }
    }

    test("spawn is bound to a live owner and creates new history at each level") {
        val client = mockOpenAiClient { createResponse { flow { awaitCancellation() } } }
        runtimeFixture(client) { repository, rootId, _ ->
            val repo = repository as InMemoryKodexSessionRepository
            val bus = AgentEventBus(repo)
            val rpc = BackendAgentRuntimeRpc(repo, bus, subagentSpawner = BackendSubagentSpawner(
                repo, { _ -> emptyList() }, repo::createChild, repo::discardUninitializedChild,
                bus::recordSubagentCreation, bus::submitUserMessage,
                creation = AgentCreationResolver(validateDirectory = ::validateFixtureDirectory),
            ))
            val root = checkNotNull(repo.openAgent(rootId))
            root.runtime.appendUserMessage(listOf(ContentItem.InputText("root-private")))
            val crossCwd = AgentCwd("worker-host", "/workers")
            val request = SubagentSpawnRequest(
                SessionSpawnSource(rootId, root.runtime.invocationId), "Review", "first-task",
                cwd = crossCwd, requestUserInputMode = RequestUserInputMode.NoQuestion,
            )
            assertEquals(
                SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidSource),
                rpc.spawnSubagent(request.copy(source = request.source.copy(invocationId = "stale"))),
            )
            assertEquals(
                SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidMessage),
                rpc.spawnSubagent(request.copy(message = " ")),
            )
            assertEquals(
                SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidConfiguration),
                rpc.spawnSubagent(request.copy(name = " ")),
            )
            val settings = root.storage.getSettingsAt(Int.MAX_VALUE)
            assertEquals(RequestUserInputMode.AskUser, settings.requestUserInputMode)
            assertTrue(rpc.compareAndSetSettings(rootId, settings, settings.copy(subagentCreationMode = SubagentCreationMode.Reject)))
            assertEquals(SubagentSpawnResult.Rejected(SubagentSpawnRejection.CreationRejected), rpc.spawnSubagent(request))
            assertTrue(rpc.compareAndSetSettings(rootId, settings.copy(subagentCreationMode = SubagentCreationMode.Reject), settings))
            val child = assertIs<SubagentSpawnResult.Created>(rpc.spawnSubagent(request))
            val childOwner = checkNotNull(repo.openAgent(child.agentId))
            val messages = setOf(AgentCommitType.UserMessage)
            rpc.getRunningTurnFlow(child.agentId).first { it }
            childOwner.runtime.latestIndex.first { index -> childOwner.storage.countCommitsIn(0..index, messages) != 0 }
            assertEquals(listOf(ContentItem.InputText("first-task")), assertIs<StableUserMessage>(
                childOwner.storage.getFirstCommitsIn(0..Int.MAX_VALUE, messages, 2).single().commit,
            ).content)
            rpc.cancelRunningTurn(child.agentId)
            rpc.getRunningTurnFlow(child.agentId).first { !it }
            val grandchild = assertIs<SubagentSpawnResult.Created>(rpc.spawnSubagent(SubagentSpawnRequest(
                SessionSpawnSource(child.agentId, childOwner.runtime.invocationId), "Check", "second-task",
            )))
            assertEquals(rootId, child.parentAgentId)
            assertEquals(child.agentId, grandchild.parentAgentId)
            assertEquals(child.rootAgentId, grandchild.rootAgentId)
            assertEquals(crossCwd, repo.getAgentCwd(child.agentId))
            assertEquals(crossCwd, repo.getAgentCwd(grandchild.agentId))
            assertEquals(RequestUserInputMode.NoQuestion, childOwner.storage.getSettingsAt(0).requestUserInputMode)
            assertNotEquals(root.runtime.invocationId, childOwner.runtime.invocationId)
            rpc.getRunningTurnFlow(grandchild.agentId).first { it }
            val grandchildOwner = checkNotNull(repo.openAgent(grandchild.agentId))
            assertEquals(RequestUserInputMode.NoQuestion, grandchildOwner.storage.getSettingsAt(0).requestUserInputMode)
            grandchildOwner.runtime.latestIndex.first { index -> grandchildOwner.storage.countCommitsIn(0..index, messages) != 0 }
            assertEquals(listOf(ContentItem.InputText("second-task")), assertIs<StableUserMessage>(
                grandchildOwner.storage.getFirstCommitsIn(0..Int.MAX_VALUE, messages, 2).single().commit,
            ).content)
            val rootEvent = root.storage.getLastCommitsIn(
                0..Int.MAX_VALUE, setOf(AgentCommitType.EventSubagentCreated), 1,
            ).single().commit
            assertEquals(StableSubagentCreatedEvent(child.agentId, "Review", "first-task"), rootEvent)
            assertEquals("Review", childOwner.storage.getSettingsAt(Int.MAX_VALUE).name)
            val childEvent = childOwner.storage.getLastCommitsIn(
                0..Int.MAX_VALUE, setOf(AgentCommitType.EventSubagentCreated), 1,
            ).single().commit
            assertEquals(StableSubagentCreatedEvent(grandchild.agentId, "Check", "second-task"), childEvent)
            val instructions = checkNotNull(repo.openAgent(grandchild.agentId)).storage.getSettingsAt(Int.MAX_VALUE).instructions
            assertContains(instructions, "$rootId → ${child.agentId} → ${grandchild.agentId}")

            val askingChild = assertIs<SubagentSpawnResult.Created>(rpc.spawnSubagent(SubagentSpawnRequest(
                SessionSpawnSource(child.agentId, childOwner.runtime.invocationId), "Ask", "third-task",
                requestUserInputMode = RequestUserInputMode.AskUser,
            )))
            val askingChildOwner = checkNotNull(repo.openAgent(askingChild.agentId))
            assertEquals(RequestUserInputMode.AskUser, askingChildOwner.storage.getSettingsAt(0).requestUserInputMode)
        }
    }

    test("spawn retains the known child on either partial failure") {
        runtimeFixture { repository, rootId, _ ->
            val repo = repository as InMemoryKodexSessionRepository
            val bus = AgentEventBus(repo)
            val root = checkNotNull(repo.openAgent(rootId))
            val request = SubagentSpawnRequest(SessionSpawnSource(rootId, root.runtime.invocationId), "Partial", "task")
            for (stage in SubagentSpawnStage.entries) {
                var submitCalled = false
                val rpc = BackendAgentRuntimeRpc(repo, bus, subagentSpawner = BackendSubagentSpawner(
                    repo, { _ -> emptyList() }, repo::createChild, repo::discardUninitializedChild,
                    { parent, event ->
                        if (stage == SubagentSpawnStage.Record) error("Fixture record failure")
                        bus.recordSubagentCreation(parent, event)
                    },
                    { _, _ ->
                        submitCalled = true
                        error("Fixture input failure")
                    },
                    creation = AgentCreationResolver(validateDirectory = ::validateFixtureDirectory),
                ))
                val result = assertIs<SubagentSpawnResult.Partial>(rpc.spawnSubagent(request))
                assertEquals(stage, result.stage)
                assertEquals(rootId, result.parentAgentId)
                val stored = assertNotNull(repo.getAgentRecord(result.agentId))
                assertEquals(result.rootAgentId, stored.rootAgentId)
                assertEquals(rootId, stored.parentAgentId)
                assertEquals(stage == SubagentSpawnStage.Submit, submitCalled)
            }
        }
    }

    test("same-environment relative paths rebase and concurrent parent workspace changes fence allocation") {
        val client = mockOpenAiClient { createResponse { flow { awaitCancellation() } } }
        runtimeFixture(client) { repository, rootId, _ ->
            val repo = repository as InMemoryKodexSessionRepository
            val bus = AgentEventBus(repo)
            val root = checkNotNull(repo.openAgent(rootId))
            var moveDuringValidation = false
            val spawner = BackendSubagentSpawner(
                repo, { _ -> emptyList() },
                allocate = repo::createChild,
                discardUninitialized = repo::discardUninitializedChild,
                record = bus::recordSubagentCreation,
                submit = bus::submitUserMessage,
                creation = AgentCreationResolver(validateDirectory = { id, query ->
                    if (moveDuringValidation) {
                        root.runtime.modify { storage ->
                            val settings = storage.getSettingsAt(storage.latestIndex())
                            storage.commit(settings.copy(cwd = settings.cwd.copy(path = "/moved")))
                        }
                    }
                    validateFixtureDirectory(id, query)
                }),
            )
            val rpc = BackendAgentRuntimeRpc(repo, bus, subagentSpawner = spawner)
            val source = SessionSpawnSource(rootId, root.runtime.invocationId)

            val request = SubagentSpawnRequest(source, "Worker", "task", cwd = AgentCwd(FixtureDaemonId, "sub"))
            moveDuringValidation = true
            assertEquals(
                SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidDirectory),
                rpc.spawnSubagent(request),
            )
            moveDuringValidation = false
            val created = assertIs<SubagentSpawnResult.Created>(rpc.spawnSubagent(request))
            assertEquals(AgentCwd(FixtureDaemonId, "/moved/sub"), repo.getAgentCwd(created.agentId))
        }
    }
}

private fun validateFixtureDirectory(id: String, query: DirectoryQuery): DirectoryValidationResult {
    assertEquals(id, query.environmentId)
    return DirectoryValidationResult.Directory(when {
        query.path == "~" -> "/home/$id"
        query.path.startsWith('/') -> query.path
        else -> "${query.launchBaseDirectory}/${query.path}"
    })
}
