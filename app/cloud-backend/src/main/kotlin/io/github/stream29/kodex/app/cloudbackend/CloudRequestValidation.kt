package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigConflict
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpClientNotFoundException
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.globalRejection
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.MaxMediaPayloadBytes
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.shell.ShellCatalogService
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal suspend fun EnvironmentInventory.renameChecked(
    caller: UserContext,
    expectedOwner: ResourceOwner,
    environmentId: EnvironmentId,
    displayName: String,
): EnvironmentDescriptor {
    val normalized = try {
        requireNotNull(normalizeOptionalEnvironmentDisplayName(displayName))
    } catch (invalid: IllegalArgumentException) {
        throw globalRejection(
            BusinessErrorCode.INVALID_REQUEST,
            invalid.message ?: invalid.toString(),
            cause = invalid,
        )
    }
    return rename(caller, expectedOwner, environmentId, normalized)
        ?: throw globalRejection(
            BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
            "Environment '${environmentId.value}' does not exist or has been revoked.",
        )
}

internal suspend fun ShellCatalogService.upsert(
    expectedOwner: ResourceOwner,
    request: UpsertEnvironmentShellRequest,
): EnvironmentShellCatalog =
    upsert(
        environmentId = request.environmentId,
        expectedOwner = expectedOwner,
        name = request.name,
        mode = request.mode,
        base = request.base,
        script = request.script,
        description = request.description,
    )

internal suspend fun AcpAccountUsageStore.readUsage(caller: UserContext, clientId: String): AcpAccountUsageState =
    withAcpUsage { getUsage(caller, clientId) }

internal suspend fun AcpAccountUsageStore.refreshChecked(
    caller: UserContext, clientId: String, maxAgeSeconds: Long?,
): AcpAccountUsageState =
    withAcpUsage {
        if (maxAgeSeconds != null && maxAgeSeconds < 0) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "maxAgeSeconds must be non-negative.")
        }
        refreshUsage(caller, clientId, maxAgeSeconds?.seconds)
    }

private suspend inline fun <T> withAcpUsage(
    operation: () -> T,
): T = try {
    operation()
} catch (failure: AcpClientNotFoundException) {
    throw globalRejection(BusinessErrorCode.ACP_CLIENT_NOT_FOUND, requireNotNull(failure.message))
}

internal suspend fun AcpClientConfigService.upsertChecked(
    caller: UserContext,
    owner: ResourceOwner,
    id: String? = null,
    name: String,
    environmentId: String,
    command: String,
    args: List<String> = emptyList(),
    defaults: Map<String, String> = emptyMap(),
): AcpClientConfig = try {
        upsertClientConfig(caller, owner, id, name, environmentId, command, args, defaults)
    } catch (failure: AcpClientConfigConflict) {
        throw globalRejection(
            BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT,
            failure.message?.takeIf(String::isNotBlank) ?: "ACP client configuration conflict.",
            BusinessEffect.NotApplied,
            cause = failure,
        )
    } catch (failure: IllegalArgumentException) {
        throw globalRejection(
            BusinessErrorCode.INVALID_REQUEST,
            failure.message?.takeIf(String::isNotBlank) ?: "Invalid ACP client profile.",
            BusinessEffect.NotApplied,
            cause = failure,
        )
    }

internal suspend fun AcpClientConfigService.probeChecked(caller: UserContext, id: String, cwd: String? = null): AcpClientConfig = try {
        probeClientConfigOptions(caller, id, cwd)
    } catch (failure: IllegalArgumentException) {
        throw globalRejection(BusinessErrorCode.INVALID_REQUEST, failure.message ?: "Invalid ACP probe request.")
    } catch (failure: IllegalStateException) {
        throw globalRejection(BusinessErrorCode.UNAVAILABLE, failure.message ?: "ACP client probe failed.")
    }

/** Enforces the encoded per-image payload budget before exposing MCP tool results. */
internal fun CallToolResult.validateImagePayloadBudget() {
    for (block in content) {
        val obj = block as? JsonObject ?: continue
        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull
        if (type != "image") continue
        val rawData = (obj["data"] as? JsonPrimitive)?.contentOrNull ?: continue
        if (rawData.length > MaxMediaPayloadBytes) throw globalRejection(
            BusinessErrorCode.RESPONSE_LIMIT,
            "MCP tool image encoded payload (${rawData.length} bytes) exceeds 10 MiB limit ($MaxMediaPayloadBytes bytes).",
            BusinessEffect.Accepted,
        )
    }
}
