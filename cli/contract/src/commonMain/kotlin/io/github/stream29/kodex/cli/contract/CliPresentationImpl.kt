@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package io.github.stream29.kodex.cli.contract

import io.github.stream29.kodex.agentschedule.contract.ScheduleRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.BusinessWireException
import io.github.stream29.kodex.backend.http.CliOperationEnvelope
import io.github.stream29.kodex.backend.http.CliOperationErrorDetail
import io.github.stream29.kodex.backend.http.CliOperationFailure
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.backend.http.CliResultKind
import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.backend.http.boundDiagnostic
import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.cli.usage.contract.CliCommandOutputMode
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.provider.catalog.ProviderRejection
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

public actual val CliJson: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = false
}

public actual val AcpCliJson: Json = Json(CliJson) {
    encodeDefaults = true
    namingStrategy = JsonNamingStrategy.SnakeCase
}

public actual fun CliCommandOutputMode.toCliResultKind(): CliResultKind = when (this) {
    CliCommandOutputMode.Operation -> CliResultKind.Operation
    CliCommandOutputMode.Content,
    CliCommandOutputMode.NativeResult,
    CliCommandOutputMode.Stream,
    -> CliResultKind.Raw
}

public actual fun BusinessEffect?.toCliOperationOutcome(): CliOperationOutcome = when (this) {
    BusinessEffect.NotApplied -> CliOperationOutcome.Rejected
    BusinessEffect.Partial -> CliOperationOutcome.Failed
    BusinessEffect.Accepted, BusinessEffect.Unknown, null -> CliOperationOutcome.Unknown
}

public actual fun BusinessErrorCode.cliOperationErrorCode(): String = when (this) {
    BusinessErrorCode.ASK_ALREADY_ANSWERED -> "already_answered"
    else -> name.lowercase()
}

public actual fun ResourceOwner?.cliOwner(): String = when (this) {
    is ResourceOwner.User -> "user"
    is ResourceOwner.Tenant -> "tenant"
    ResourceOwner.Platform -> "platform"
    null -> error("Missing resource owner.")
}

public actual fun JsonElement.withCliOwner(owner: String): JsonObject =
    JsonObject(jsonObject + ("owner" to JsonPrimitive(owner)))

public actual fun String.withFinalNewline(): String =
    if (endsWith('\n')) this else "$this\n"

public actual fun cliOperationSuccessOutput(
    result: JsonObject,
    statusCode: Int,
): CliRenderedOutput = CliRenderedOutput(
    body = CliOperationEnvelope.encodeLine(CliOperationEnvelope.Success(result)),
    exitCode = 0,
    statusCode = statusCode,
    resultKind = CliResultKind.Operation,
)

public actual fun <T> cliOperationSuccessOutput(
    serializer: SerializationStrategy<T>,
    value: T,
    json: Json,
    statusCode: Int,
): CliRenderedOutput = cliOperationSuccessOutput(
    result = json.encodeToJsonElement(serializer, value).jsonObject,
    statusCode = statusCode,
)

public actual fun cliOperationItemsOutput(
    items: JsonArray,
    statusCode: Int,
): CliRenderedOutput = cliOperationSuccessOutput(
    result = buildJsonObject { put("items", items) },
    statusCode = statusCode,
)

public actual fun <T> cliOperationItemsOutput(
    itemSerializer: KSerializer<T>,
    items: List<T>,
    json: Json,
    statusCode: Int,
): CliRenderedOutput = cliOperationItemsOutput(
    items = json.encodeToJsonElement(ListSerializer(itemSerializer), items) as JsonArray,
    statusCode = statusCode,
)

public actual fun cliOperationFailureOutput(
    code: String,
    message: String,
    phase: String,
    outcome: CliOperationOutcome,
    agentId: AgentId?,
    rootAgentId: AgentId?,
    parentAgentId: AgentId?,
    details: List<CliOperationErrorDetail>?,
    statusCode: Int,
): CliRenderedOutput {
    val safeCode = code.trim().ifEmpty { "internal" }
    val safePhase = phase.trim().ifEmpty { "execute" }
    val safeMessage = message.trim().ifEmpty { safeCode }
    return CliRenderedOutput(
        body = CliOperationEnvelope.encodeLine(
            CliOperationEnvelope.Failure(
                CliOperationFailure(
                    code = safeCode,
                    message = safeMessage,
                    phase = safePhase,
                    outcome = outcome,
                    rootAgentId = rootAgentId?.value,
                    agentId = agentId?.value,
                    parentAgentId = parentAgentId?.value,
                    details = details?.takeIf { it.isNotEmpty() },
                ),
            ),
        ),
        exitCode = 1,
        statusCode = statusCode,
        resultKind = CliResultKind.Operation,
    )
}

public actual fun cliOperationBusinessFailureOutput(
    code: BusinessErrorCode,
    phase: String,
    message: String?,
    outcome: CliOperationOutcome,
): CliRenderedOutput = cliOperationFailureOutput(
    code = code.cliOperationErrorCode(),
    message = message ?: "Operation failed (${code.name}).",
    phase = phase,
    outcome = outcome,
    statusCode = code.status,
)

public actual fun cliOperationBusinessFailureOutput(
    failure: BusinessRejected,
    phase: String,
    fallbackDiagnostic: String?,
    describe: (Throwable) -> String,
    agentId: AgentId?,
    rootAgentId: AgentId?,
    parentAgentId: AgentId?,
    details: List<CliOperationErrorDetail>?,
    outcome: CliOperationOutcome,
): CliRenderedOutput = cliOperationFailureOutput(
    code = failure.code.cliOperationErrorCode(),
    message = formatCliBusinessDiagnostic(failure, fallbackDiagnostic, describe)
        ?: "Operation rejected (${failure.code.name}).",
    phase = phase,
    outcome = outcome,
    agentId = agentId,
    rootAgentId = rootAgentId,
    parentAgentId = parentAgentId,
    details = details,
    statusCode = failure.code.status,
)

public actual fun cliBusinessFailureOutput(code: BusinessErrorCode): CliRenderedOutput = CliRenderedOutput(
    body = "${code.name}\n",
    exitCode = 1,
    statusCode = code.status,
    resultKind = CliResultKind.Raw,
)

public actual fun cliBusinessFailureOutput(
    failure: BusinessRejected,
    fallbackDiagnostic: String?,
    describe: (Throwable) -> String,
): CliRenderedOutput {
    val diagnostic = formatCliBusinessDiagnostic(failure, fallbackDiagnostic, describe)
        ?: return cliBusinessFailureOutput(failure.code)
    return CliRenderedOutput(
        body = "${failure.code.name} (HTTP ${failure.code.status}): $diagnostic\n",
        exitCode = 1,
        statusCode = failure.code.status,
        resultKind = CliResultKind.Raw,
    )
}

public actual fun formatCliBusinessDiagnostic(
    failure: BusinessRejected,
    fallbackDiagnostic: String?,
    describe: (Throwable) -> String,
): String? {
    val parts = mutableListOf<String>()
    fun addPart(raw: String?) {
        val clean = raw?.trim()?.takeIf(String::isNotEmpty)
            ?.protectDiagnosticCredentials()
            ?.singleLineDiagnostic()
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: return
        if (parts.any { existing -> existing == clean || clean in existing }) return
        parts.removeAll { existing -> existing in clean }
        parts += clean
    }

    val wireFailure = failure.cause as? BusinessWireException
    if (wireFailure != null) {
        addPart(failure.details)
        addPart(failure.message)
        addPart(wireFailure.message)
    } else {
        addPart(failure.details)
        addPart(failure.message)
        failure.cause?.let { cause ->
            val unwrapped = unwrapGlobalRejectionCause(cause)
            if (unwrapped != null) {
                val sameMessageOnly = unwrapped.cause == null &&
                    unwrapped.suppressedExceptions.isEmpty() &&
                    unwrapped.message?.trim()?.protectDiagnosticCredentials()?.singleLineDiagnostic() in parts
                if (!sameMessageOnly) {
                    addPart(describe(unwrapped))
                }
            }
        }
    }
    if (parts.isEmpty()) addPart(fallbackDiagnostic)
    return parts.takeIf { it.isNotEmpty() }?.joinToString("; ")?.boundDiagnostic(2048)
}

public actual fun <T> cliJsonOutput(
    serializer: SerializationStrategy<T>,
    value: T,
    statusCode: Int,
    exitCode: Int,
): CliRenderedOutput = CliRenderedOutput(
    body = CliJson.encodeToString(serializer, value) + "\n",
    exitCode = exitCode,
    statusCode = statusCode,
    resultKind = CliResultKind.Raw,
)

public actual fun cliJsonOutput(
    value: JsonElement,
    statusCode: Int,
    exitCode: Int,
): CliRenderedOutput = cliJsonOutput(JsonElement.serializer(), value, statusCode = statusCode, exitCode = exitCode)

private fun unwrapGlobalRejectionCause(cause: Throwable): Throwable? {
    if (cause is IllegalArgumentException) {
        val original = generateSequence(cause) { it.cause as? IllegalArgumentException }.last()
        val marker = original.cause
        if (marker is GlobalOperationRejected ||
            marker is ScheduleRejection ||
            (marker is ProviderRejection && marker.globalMarker)
        ) {
            return marker.cause ?: original.suppressedExceptions.firstOrNull()
        }
    }
    return cause
}
