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
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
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
            val request = SubagentSpawnRequest(SessionSpawnSource(rootId, root.runtime.invocationId), "task", "Worker")
            for ((reason, expected) in listOf(
                DirectoryQueryFailure.UnknownEnvironment to SubagentSpawnRejection.UnknownEnvironment,
                DirectoryQueryFailure.EnvironmentOffline to SubagentSpawnRejection.EnvironmentOffline,
                DirectoryQueryFailure.EnvironmentRevoked to SubagentSpawnRejection.EnvironmentRevoked,
            )) {
                val spawner = BackendSubagentSpawner(
                    repository = repository,
                    models = { _ -> error("Availability must be checked first") },
                    allocate = { _, _ -> error("Must not allocate a child") },
                    discardUninitialized = { error("No child was allocated") },
                    record = { _, _ -> error("No child was allocated") },
                    submit = { _, _ -> error("No child was allocated") },
                    validateEnvironmentDirectory = { id, query ->
                        assertEquals(FixtureDaemonId, id)
                        assertEquals(FixtureDaemonId, query.environmentId)
                        DirectoryValidationResult.Failure(reason)
                    },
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
                validateEnvironmentDirectory = ::validateFixtureDirectory,
            ))
            val root = checkNotNull(repo.openAgent(rootId))
            root.runtime.appendUserMessage(listOf(ContentItem.InputText("root-private")))
            val request = SubagentSpawnRequest(SessionSpawnSource(rootId, root.runtime.invocationId), "first-task", "Review")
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
                SessionSpawnSource(child.agentId, childOwner.runtime.invocationId), "second-task", "Check",
            )))
            assertEquals(rootId, child.parentAgentId)
            assertEquals(child.agentId, grandchild.parentAgentId)
            assertEquals(child.rootAgentId, grandchild.rootAgentId)
            assertNotEquals(root.runtime.invocationId, childOwner.runtime.invocationId)
            rpc.getRunningTurnFlow(grandchild.agentId).first { it }
            val grandchildOwner = checkNotNull(repo.openAgent(grandchild.agentId))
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
        }
    }

    test("spawn retains the known child on either partial failure") {
        runtimeFixture { repository, rootId, _ ->
            val repo = repository as InMemoryKodexSessionRepository
            val bus = AgentEventBus(repo)
            val root = checkNotNull(repo.openAgent(rootId))
            val request = SubagentSpawnRequest(SessionSpawnSource(rootId, root.runtime.invocationId), "task", "Partial")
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
                    validateEnvironmentDirectory = ::validateFixtureDirectory,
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

    test("expectedEnvironmentName verifies exact bound public name, rejects tombstones, and fences concurrent moves") {
        val client = mockOpenAiClient { createResponse { flow { awaitCancellation() } } }
        runtimeFixture(client) { repository, rootId, _ ->
            val repo = repository as InMemoryKodexSessionRepository
            val bus = AgentEventBus(repo)
            var currentEnv = EnvironmentDescriptor(
                environmentId = EnvironmentId(FixtureDaemonId),
                displayName = "ThinkPad",
                osPlatform = OsPlatform.Linux,
                hostname = "thinkpad",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Online,
            )
            val root = checkNotNull(repo.openAgent(rootId))
            var moveDuringValidation = false
            val spawner = BackendSubagentSpawner(
                repo, { _ -> emptyList() },
                allocate = { parentId, expected -> repo.createChild(parentId, expected) },
                discardUninitialized = repo::discardUninitializedChild,
                record = bus::recordSubagentCreation,
                submit = bus::submitUserMessage,
                validateEnvironmentDirectory = { id, query ->
                    if (moveDuringValidation) {
                        // Simulate concurrent workspace move between validation and allocation.
                        currentEnv = currentEnv.copy(displayName = "OtherBox")
                    }
                    validateFixtureDirectory(id, query)
                },
                getEnvironmentDescriptor = { envId -> currentEnv.takeIf { it.environmentId.value == envId } },
            )
            val rpc = BackendAgentRuntimeRpc(repo, bus, subagentSpawner = spawner)
            val source = SessionSpawnSource(rootId, root.runtime.invocationId)

            // 1. Name mismatch is rejected before directory validation or child allocation.
            assertEquals(
                SubagentSpawnResult.Rejected(SubagentSpawnRejection.EnvironmentNameMismatch),
                rpc.spawnSubagent(
                    SubagentSpawnRequest(source, "task", "BadEnv", workingDirectory = "sub", expectedEnvironmentName = "WrongName"),
                ),
            )

            // 2. Concurrent workspace move between validation and allocate is caught atomically before child commit.
            moveDuringValidation = true
            assertEquals(
                SubagentSpawnResult.Rejected(SubagentSpawnRejection.EnvironmentNameMismatch),
                rpc.spawnSubagent(
                    SubagentSpawnRequest(source, "task", "Raced", workingDirectory = "sub", expectedEnvironmentName = "ThinkPad"),
                ),
            )
            moveDuringValidation = false
            currentEnv = currentEnv.copy(displayName = "ThinkPad")

            // 3. Exact matching name succeeds and resolves relative directory against parent cwd.
            val created = assertIs<SubagentSpawnResult.Created>(
                rpc.spawnSubagent(
                    SubagentSpawnRequest(source, "task", "Matched", workingDirectory = "sub", expectedEnvironmentName = "ThinkPad"),
                ),
            )
            val childOwner = checkNotNull(repo.openAgent(created.agentId))
            rpc.cancelRunningTurn(created.agentId)
            rpc.getRunningTurnFlow(created.agentId).first { !it }
            assertEquals("sub", childOwner.storage.getSettingsAt(Int.MAX_VALUE).cwd)

            // 4. Tombstone descriptor (revoked with displayName == environmentId) is rejected.
            currentEnv = currentEnv.copy(displayName = FixtureDaemonId, status = EnvironmentStatus.Revoked)
            assertEquals(
                SubagentSpawnResult.Rejected(SubagentSpawnRejection.EnvironmentNameMismatch),
                rpc.spawnSubagent(
                    SubagentSpawnRequest(source, "task", "Tombstone", workingDirectory = "sub", expectedEnvironmentName = FixtureDaemonId),
                ),
            )
        }
    }
}

private fun validateFixtureDirectory(id: String, query: DirectoryQuery): DirectoryValidationResult {
    assertEquals(FixtureDaemonId, id)
    return DirectoryValidationResult.Directory(if (query.path == ".") "/fixture/work" else query.path)
}
