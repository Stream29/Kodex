package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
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
    writeStdout: (String) -> Unit,
): Int {
    val global = services.global
    val body = when (command) {
        is AcpEnvsCommand -> AcpCliJson.encodeToString(global.listAcpEnvironments())
        is AcpClientListCommand -> AcpCliJson.encodeToString(global.listAcpClientConfigs())
        is AcpClientAddCommand -> {
            val environmentId = resolveAcpClientEnvironmentId(global, command.environment)
            val created = reportAcpClientConfigConflict(
                "Create a new ACP client profile to change its environment, command, or arguments.",
            ) {
                global.upsertAcpClientConfig(
                    id = command.id,
                    name = command.name,
                    environmentId = environmentId,
                    command = command.command,
                    args = command.args,
                    defaults = command.defaults.toMap(),
                )
            }
            val profile = if (command.probe) global.probeAcpClientConfigOptions(created.id) else created
            AcpCliJson.encodeToString(profile)
        }
        is AcpClientProbeCommand -> AcpCliJson.encodeToString(global.probeAcpClientConfigOptions(command.id, command.cwd))
        is AcpClientDeleteCommand -> {
            val deleted = reportAcpClientConfigConflict(
                "The ACP client profile is still used by one or more sessions, including archived sessions.",
            ) {
                global.deleteAcpClientConfig(command.id)
            }
            buildJsonObject {
                put("id", command.id)
                put("deleted", deleted)
            }.toString()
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
