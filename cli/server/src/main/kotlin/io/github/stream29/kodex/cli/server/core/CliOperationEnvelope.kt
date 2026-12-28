package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.CliOperationEnvelope
import io.github.stream29.kodex.backend.http.CliOperationErrorDetail
import io.github.stream29.kodex.backend.http.CliOperationFailure
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.backend.http.CliResultKind
import io.github.stream29.kodex.cli.usage.contract.CliCommandOutputMode
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

public fun CliCommandOutputMode.toCliResultKind(): CliResultKind = when (this) {
    CliCommandOutputMode.Operation -> CliResultKind.Operation
    CliCommandOutputMode.Content,
    CliCommandOutputMode.NativeResult,
    CliCommandOutputMode.Stream,
    -> CliResultKind.Raw
}

public fun BusinessEffect?.toCliOperationOutcome(): CliOperationOutcome = when (this) {
    BusinessEffect.NotApplied -> CliOperationOutcome.Rejected
    BusinessEffect.Partial -> CliOperationOutcome.Failed
    BusinessEffect.Accepted, BusinessEffect.Unknown, null -> CliOperationOutcome.Unknown
}

internal fun cliOperationSuccess(
    result: JsonObject = CliOperationEnvelope.EmptyJsonObject,
    status: HttpStatusCode = HttpStatusCode.OK,
): CliResult.Text = CliResult.Text(
    body = CliOperationEnvelope.encodeLine(CliOperationEnvelope.Success(result)),
    exitCode = 0,
    status = status,
    resultKind = CliResultKind.Operation,
)

internal fun <T> cliOperationSuccess(
    serializer: SerializationStrategy<T>,
    value: T,
    json: Json = CliJson,
    status: HttpStatusCode = HttpStatusCode.OK,
): CliResult.Text = cliOperationSuccess(json.encodeToJsonElement(serializer, value).jsonObject, status = status)

internal fun cliOperationItems(
    items: JsonArray,
    status: HttpStatusCode = HttpStatusCode.OK,
): CliResult.Text = cliOperationSuccess(buildJsonObject { put("items", items) }, status = status)

internal fun <T> cliOperationItems(
    itemSerializer: KSerializer<T>,
    items: List<T>,
    json: Json = CliJson,
    status: HttpStatusCode = HttpStatusCode.OK,
): CliResult.Text = cliOperationItems(
    json.encodeToJsonElement(ListSerializer(itemSerializer), items) as JsonArray,
    status = status,
)

public fun cliOperationFailure(
    code: String,
    message: String,
    phase: String,
    outcome: CliOperationOutcome,
    agentId: AgentId? = null,
    rootAgentId: AgentId? = null,
    parentAgentId: AgentId? = null,
    details: List<CliOperationErrorDetail>? = null,
    status: HttpStatusCode = HttpStatusCode.OK,
): CliResult.Text {
    val safeCode = code.trim().ifEmpty { "internal" }
    val safePhase = phase.trim().ifEmpty { "execute" }
    val safeMessage = message.trim().ifEmpty { safeCode }
    return CliResult.Text(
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
        status = status,
        resultKind = CliResultKind.Operation,
    )
}

internal fun BusinessErrorCode.cliOperationErrorCode(): String = when (this) {
    BusinessErrorCode.ASK_ALREADY_ANSWERED -> "already_answered"
    else -> name.lowercase()
}

public fun cliOperationBusinessFailure(
    code: BusinessErrorCode,
    phase: String,
    message: String? = null,
    outcome: CliOperationOutcome = CliOperationOutcome.Unknown,
): CliResult.Text = cliOperationFailure(
    code = code.cliOperationErrorCode(),
    message = message ?: "Operation failed (${code.name}).",
    phase = phase,
    outcome = outcome,
    status = HttpStatusCode.fromValue(code.status),
)

public fun cliOperationBusinessFailure(
    failure: BusinessRejected,
    phase: String,
    fallbackDiagnostic: String? = null,
    describe: (Throwable) -> String,
    agentId: AgentId? = null,
    rootAgentId: AgentId? = null,
    parentAgentId: AgentId? = null,
    details: List<CliOperationErrorDetail>? = null,
    outcome: CliOperationOutcome = failure.effect.toCliOperationOutcome(),
): CliResult.Text = cliOperationFailure(
    code = failure.code.cliOperationErrorCode(),
    message = formatCliBusinessDiagnostic(failure, fallbackDiagnostic, describe)
        ?: "Operation rejected (${failure.code.name}).",
    phase = phase,
    outcome = outcome,
    agentId = agentId,
    rootAgentId = rootAgentId,
    parentAgentId = parentAgentId,
    details = details,
    status = HttpStatusCode.fromValue(failure.code.status),
)
