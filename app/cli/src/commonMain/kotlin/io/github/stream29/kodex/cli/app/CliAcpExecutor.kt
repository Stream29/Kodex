package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpProvider
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AgentSqlResultJson
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@OptIn(ExperimentalSerializationApi::class)
private val AcpCliJson = Json(CliToolJson) {
    encodeDefaults = true
    namingStrategy = JsonNamingStrategy.SnakeCase
}

internal suspend fun executeAcpCommand(
    command: AcpToolCommand,
    services: FrontendBusiness,
    readStdin: () -> String,
    writeStdout: (String) -> Unit,
): Int {
    val business = services.acp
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
                environmentName = command.environmentName,
                provider = command.provider,
                cwd = command.cwd,
                configOverrides = command.configOverrides.toMap(),
                initialParts = command.message?.promptParts(),
                clientConfigId = command.clientConfigId,
            ),
        )
        is AcpStatusCommand -> AcpCliJson.encodeToString(business.getSession(command.sessionId))
        is AcpReadCommand -> AcpCliJson.encodeToString(
            business.readEvents(command.sessionId, command.afterSeq, command.beforeSeq, command.limit, command.view),
        )
        is AcpSubmitCommand -> AcpCliJson.encodeToString(business.submitPrompt(command.sessionId, command.message.promptParts()))
        is AcpStopCommand -> {
            business.stopSession(command.sessionId)
            buildJsonObject {
                put("session_id", command.sessionId.value)
                put("stop_requested", true)
            }.toString()
        }
        is AcpConfigCommand -> {
            val sessionId = command.sessionId
            when {
                sessionId != null -> {
                    val (key, value) = command.settings.single()
                    AcpCliJson.encodeToString(business.setSessionConfig(sessionId, key, value))
                }
                command.settings.isNotEmpty() -> AcpCliJson.encodeToString(
                    business.upsertConfig(command.provider ?: AcpProvider.Agy, command.settings.toMap()),
                )
                else -> AcpCliJson.encodeToString(
                    business.listConfigs().filter { command.provider == null || it.provider == command.provider },
                )
            }
        }
        is AcpRenameCommand -> AcpCliJson.encodeToString(business.renameSession(command.sessionId, command.title))
        is AcpArchiveCommand -> AcpCliJson.encodeToString(business.setArchived(command.sessionId, !command.unarchive))
        is AcpDeleteCommand -> {
            val deleted = business.deleteSession(command.sessionId)
            buildJsonObject {
                put("session_id", command.sessionId.value)
                put("deleted", deleted)
            }.toString()
        }
        is AcpClientListCommand -> AcpCliJson.encodeToString(business.listClientConfigs())
        is AcpClientAddCommand -> {
            val created = business.upsertClientConfig(
                id = command.id,
                name = command.name,
                environmentId = resolveAcpClientEnvironmentId(services.global, command.environment),
                command = command.command,
                args = command.args,
                defaults = command.defaults.toMap(),
            )
            val profile = if (command.probe) business.probeClientConfigOptions(created.id) else created
            AcpCliJson.encodeToString(profile)
        }
        is AcpClientProbeCommand -> AcpCliJson.encodeToString(business.probeClientConfigOptions(command.id, command.cwd))
        is AcpClientDeleteCommand -> {
            val deleted = business.deleteClientConfig(command.id)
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

private suspend fun resolveAcpClientEnvironmentId(global: GlobalBusiness, selector: String): String {
    val environments = global.getEnvironments().filter { it.status != EnvironmentStatus.Revoked }
    environments.firstOrNull { it.environmentId.value == selector }?.let { return it.environmentId.value }
    val matches = environments.filter { it.displayName == selector }
    require(matches.isNotEmpty()) { "Unknown execution environment '$selector'. Run `kodex environment list` to inspect available environments." }
    require(matches.size == 1) { "Environment name '$selector' matches multiple environments; specify an environment ID or use a unique name." }
    return matches.single().environmentId.value
}
