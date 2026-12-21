@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentsession.contract.normalizeSingleLineAgentName
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun CliHandlers.registerSessionCommands(backend: CliCoreBackend) {

    command(CliCommandId.SessionList) { args ->
        args.operands(0)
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
            CliJson.encodeToJsonElement(CliSessionCatalogOutput.serializer(), CliSessionCatalogOutput(rows))
        }
    }

    command(CliCommandId.SessionSpawn) { args ->
        spawnRootSession(backend, args, callerSourceOrNull())
    }

    command(CliCommandId.SessionRename) { args ->
        args.operands(0)
        val rootId = args.requiredAgentId()
        val rawName = args.option("--name") ?: cliUsage("Missing required --name.")
        val name = normalizeSingleLineAgentName(rawName) ?: cliUsage("Name must be non-blank single-line text.")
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
        args.operands(0)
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
        args.operands(0)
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
        args.operands(0)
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
    args.operands(0)
    val spawn = parseSpawnArguments(args)
    val initialMessage = args.textInput("--message", required = false)?.also {
        if (it.isEmpty()) cliUsage("Initial message must not be empty.")
    }
    return executeSessionAgentEnvelope(initialPhase = "spawn") {
        val (cwd, provider) = foldSpawnOptions(backend, spawn, source) { phase = it }
        phase = "spawn"
        val request = SessionSpawnRequest(cwd, provider, source, name = args.option("--name")?.trim())
        val reply = when (val result = backend.spawnSession(request)) {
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
