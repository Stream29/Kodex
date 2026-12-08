package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSubmitStatus
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AgentSqlResultJson
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.uuid.Uuid

@OptIn(ExperimentalSerializationApi::class)
private val AcpCliJson = Json(CliToolJson) {
    encodeDefaults = true
    namingStrategy = JsonNamingStrategy.SnakeCase
}

internal const val KodexAcpSessionIdEnvironmentVariable = "KODEX_ACP_SESSION_ID"

internal fun parseAcpSessionEnvironmentId(raw: String): AcpSessionId {
    val id = raw.toIntOrNull()?.takeIf { it > 0 }
        ?: error("Invalid $KodexAcpSessionIdEnvironmentVariable '$raw': expected a positive integer.")
    return AcpSessionId(id)
}

private fun resolveAcpSessionId(explicit: AcpSessionId?, env: (String) -> String?): AcpSessionId =
    explicit ?: env(KodexAcpSessionIdEnvironmentVariable)?.trim()?.takeIf { it.isNotEmpty() }
        ?.let(::parseAcpSessionEnvironmentId)
        ?: error("Missing target ACP session ID: pass --session <id> or set $KodexAcpSessionIdEnvironmentVariable.")

internal suspend fun executeAcpCommand(
    command: AcpToolCommand,
    services: FrontendBusiness,
    env: (String) -> String?,
    readStdin: () -> String,
    writeStdout: (String) -> Unit,
): Int {
    val business = services.acp
    fun AcpSessionTargetCommand.targetId() = resolveAcpSessionId(sessionId, env)
    fun CliPayloadInput<String>.promptParts(): List<AcpPromptPart> {
        val text = readText(readStdin)
        require(text.isNotBlank()) { "Message must not be blank." }
        return listOf(AcpPromptPart.Text(text))
    }

    val body = when (command) {
        is AcpEnvsCommand -> AcpCliJson.encodeToString(business.listEnvironments())
        is AcpListCommand -> AcpCliJson.encodeToString(business.listSessions(command.environmentName, command.includeArchived))
        is AcpSpawnCommand -> AcpCliJson.encodeToString(
            business.spawnSession(
                clientConfigId = command.clientConfigId,
                cwd = command.cwd,
                configOverrides = command.configOverrides.toMap(),
                initialParts = command.message?.promptParts(),
            ),
        )
        is AcpStatusCommand -> {
            val sessionId = command.targetId()
            val commandId = command.commandId
            if (commandId == null) AcpCliJson.encodeToString(business.getSession(sessionId))
            else {
                val receipt = business.getSubmitReceipt(sessionId, commandId)
                writeStdout(AcpCliJson.encodeToString(receipt))
                return if (receipt == null) 1 else 0
            }
        }
        is AcpReadCommand -> AcpCliJson.encodeToString(
            business.readEvents(command.targetId(), command.afterSeq, command.beforeSeq, command.limit, command.view),
        )
        is AcpSubmitCommand -> {
            val sessionId = command.targetId()
            val parts = command.message.promptParts()
            val commandId = command.commandId ?: Uuid.random().toString()
            val receipt = try {
                business.submitPrompt(sessionId, parts, commandId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                throw IllegalStateException(
                    "No ACP submit receipt. Check `kodex acp status --session ${sessionId.value} --command-id $commandId` before resending."
                        .withFailureDiagnostic(failure),
                    failure,
                )
            }
            writeStdout(AcpCliJson.encodeToString(receipt))
            return if (receipt.status in setOf(AcpSubmitStatus.Rejected, AcpSubmitStatus.NotSent, AcpSubmitStatus.DeliveryUnknown)) 1 else 0
        }
        is AcpStopCommand -> {
            val sessionId = command.targetId()
            business.stopSession(sessionId)
            buildJsonObject {
                put("session_id", sessionId.value)
                put("stop_requested", true)
            }.toString()
        }
        is AcpConfigCommand -> {
            val (key, value) = command.settings.single()
            AcpCliJson.encodeToString(business.setSessionConfig(command.targetId(), key, value))
        }
        is AcpRenameCommand -> AcpCliJson.encodeToString(business.renameSession(command.targetId(), command.title))
        is AcpArchiveCommand -> AcpCliJson.encodeToString(business.setArchived(command.targetId(), !command.unarchive))
        is AcpDeleteCommand -> {
            val deleted = business.deleteSession(command.sessionId)
            buildJsonObject {
                put("session_id", command.sessionId.value)
                put("deleted", deleted)
            }.toString()
        }
        is AcpClientListCommand -> AcpCliJson.encodeToString(business.listClientConfigs())
        is AcpClientAddCommand -> {
            val environmentId = resolveAcpClientEnvironmentId(services.global, command.environment)
            val created = reportAcpClientConfigConflict("Create a new ACP client profile to change its environment, command, or arguments.") {
                business.upsertClientConfig(
                    id = command.id,
                    name = command.name,
                    environmentId = environmentId,
                    command = command.command,
                    args = command.args,
                    defaults = command.defaults.toMap(),
                )
            }
            val profile = if (command.probe) business.probeClientConfigOptions(created.id) else created
            AcpCliJson.encodeToString(profile)
        }
        is AcpClientProbeCommand -> AcpCliJson.encodeToString(business.probeClientConfigOptions(command.id, command.cwd))
        is AcpClientDeleteCommand -> {
            val deleted = reportAcpClientConfigConflict("The ACP client profile is still used by one or more sessions, including archived sessions.") {
                business.deleteClientConfig(command.id)
            }
            buildJsonObject {
                put("id", command.id)
                put("deleted", deleted)
            }.toString()
        }
        is AcpSqlCommand -> {
            if (command.schema) {
                AgentSqlResultJson.encodeToString(business.getAcpSqlSchema())
            } else {
                val result = business.queryAcpSql(checkNotNull(command.query))
                writeStdout(AgentSqlResultJson.encodeToString(result))
                return if (result.error == null) 0 else 1
            }
        }
    }
    writeStdout(body)
    return 0
}

private inline fun <T> reportAcpClientConfigConflict(message: String, block: () -> T): T = try {
    block()
} catch (failure: BusinessCallException) {
    val reported = failure.failure as? BusinessCallFailure.Reported
    if (reported?.error?.code == BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT) {
        throw IllegalStateException(message.withFailureDiagnostic(failure), failure)
    }
    throw failure
}

private suspend fun resolveAcpClientEnvironmentId(global: GlobalBusiness, selector: String): String {
    val environments = global.getEnvironments().filter { it.status != EnvironmentStatus.Revoked }
    environments.firstOrNull { it.environmentId.value == selector }?.let { return it.environmentId.value }
    val matches = environments.filter { it.displayName == selector }
    require(matches.isNotEmpty()) { "Unknown execution environment '$selector'. Run `kodex environment list` to inspect available environments." }
    require(matches.size == 1) { "Environment name '$selector' matches multiple environments; specify an environment ID or use a unique name." }
    return matches.single().environmentId.value
}
