@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.server.contract.ParsedStaticArgs
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal fun CliHandlers.registerSessionCommands(backend: CliCoreBackend) {

    command(CliCommandId.SessionList) { args ->
        executeSessionAgentEnvelope(initialPhase = "list") {
            val rows = backend.listSessionSummaries(args.flag("--include-archived")).map { summary ->
                CliSessionCatalogRow(
                    rootAgentId = summary.rootAgentId,
                    name = summary.name,
                    lifecycle = summary.lifecycle,
                    hasError = summary.hasError,
                    running = summary.running,
                    isActive = false,
                    createdAt = summary.createdAt?.toString(),
                    updatedAt = summary.updatedAt?.toString(),
                )
            }
            CliJson.encodeToJsonElement(CliSessionCatalogOutput.serializer(), CliSessionCatalogOutput(rows)).jsonObject
        }
    }

    command(CliCommandId.SessionSpawn) { args ->
        spawnRootSession(backend, args, callerSourceOrNull(args))
    }

    command(CliCommandId.SessionRename) { args ->
        val rootId = args.requiredAgentId()
        val name = args.requireParsed<ParsedStaticArgs.Name>().value
        executeSessionAgentEnvelope(initialRootAgentId = rootId, initialPhase = "rename") {
            if (!backend.isRootAgent(rootId)) throw CliOperationRejected("target_not_found", "The target does not exist.")
            val writtenName = backend.renameSession(rootId, name)
            buildJsonObject {
                put("root_agent_id", rootId.value)
                put("name", writtenName)
            }
        }
    }

    command(CliCommandId.SessionArchive) { args ->
        val rootId = args.requiredAgentId()
        executeSessionAgentEnvelope(initialRootAgentId = rootId, initialPhase = "archive") {
            val receipt = backend.archiveSession(rootId)
            buildJsonObject {
                put("root_agent_id", receipt.rootAgentId.value)
                put("lifecycle", CliJson.encodeToJsonElement(SessionLifecycle.serializer(), receipt.lifecycle))
                put("changed", receipt.changed)
            }
        }
    }

    command(CliCommandId.SessionUnarchive) { args ->
        val rootId = args.requiredAgentId()
        executeSessionAgentEnvelope(initialRootAgentId = rootId, initialPhase = "unarchive") {
            val receipt = backend.unarchiveSession(rootId)
            buildJsonObject {
                put("root_agent_id", receipt.rootAgentId.value)
                put("lifecycle", CliJson.encodeToJsonElement(SessionLifecycle.serializer(), receipt.lifecycle))
                put("changed", receipt.changed)
            }
        }
    }

    command(CliCommandId.SessionDelete) { args ->
        val rootId = args.requiredAgentId()
        executeSessionAgentEnvelope(initialRootAgentId = rootId, initialPhase = "delete") {
            val deleted = backend.deleteSession(rootId)
            buildJsonObject {
                put("root_agent_id", rootId.value)
                put("deleted", deleted)
            }
        }
    }
}

internal suspend fun CliContext.spawnRootSession(backend: CliCoreBackend, args: CliArguments, source: SessionSpawnSource?): CliResult.Text {
    val spawn = parseSpawnArguments(args, args.requireParsed<ParsedStaticArgs.AcpOverrides>().entries)
    val initialMessage = args.textInput("--message")?.also {
        if (it.isEmpty()) cliUsage("Initial message must not be empty.")
    }
    return executeSessionAgentEnvelope(initialPhase = "spawn") {
        val (cwd, provider, conditions) = foldSpawnOptions(backend, spawn, source) { phase = it }
        phase = "spawn"
        val request = SessionSpawnRequest(cwd, provider, source, name = args.option("--name"))
        val reply = when (val result = backend.spawnSession(request, conditions)) {
            is SessionSpawnResult.Created -> result
            is SessionSpawnResult.Rejected -> throw mapSessionSpawnRejection(result.reason)
        }
        rootAgentId = reply.rootAgentId
        if (initialMessage != null) {
            phase = "submit"
            backend.submitAgentMessage(
                agentId = reply.rootAgentId,
                commandId = Uuid.generateV7().toString(),
                content = listOf(ContentItem.InputText(initialMessage)),
                expectedInvocationId = reply.invocationId.takeIf { it.isNotEmpty() },
            )
        }
        buildJsonObject {
            put("agent_id", reply.rootAgentId.value)
            put("root_agent_id", reply.rootAgentId.value)
            put("parent_agent_id", JsonNull)
            put("session_type", AgentSessionType.Active.wireName)
            put("submitted", initialMessage != null)
            put("completion_event_id", DynamicEventId.Completed(reply.rootAgentId).encode())
        }
    }
}
