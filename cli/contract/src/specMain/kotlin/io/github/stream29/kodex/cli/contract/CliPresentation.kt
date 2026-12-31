package io.github.stream29.kodex.cli.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.CliOperationEnvelope
import io.github.stream29.kodex.backend.http.CliOperationErrorDetail
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.backend.http.CliResultKind
import io.github.stream29.kodex.cli.usage.contract.CliCommandOutputMode
import io.github.stream29.kodex.identity.ResourceOwner
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Transport-neutral rendered CLI text/envelope output shared by local native CLI executors
 * and the JVM `cli-server` adapter.
 */
public data class CliRenderedOutput(
    public val body: String,
    public val exitCode: Int = 0,
    public val statusCode: Int = 200,
    public val resultKind: CliResultKind = CliResultKind.Raw,
)

/** Domain-level CLI operation rejection preserving machine-readable code and diagnostic message. */
public class CliOperationRejected(
    public val code: String,
    public val diagnostic: String,
) : Exception(diagnostic)

/** Standard CLI JSON codec (`encodeDefaults = true`, `ignoreUnknownKeys = false`). */
public expect val CliJson: Json

/** Snake-case CLI JSON codec used by ACP environment and client profile projections. */
public expect val AcpCliJson: Json

public expect fun CliCommandOutputMode.toCliResultKind(): CliResultKind

public expect fun BusinessEffect?.toCliOperationOutcome(): CliOperationOutcome

public expect fun BusinessErrorCode.cliOperationErrorCode(): String

public expect fun ResourceOwner?.cliOwner(): String

public expect fun JsonElement.withCliOwner(owner: String): JsonObject

public expect fun String.withFinalNewline(): String

public expect fun cliOperationSuccessOutput(
    result: JsonObject = CliOperationEnvelope.EmptyJsonObject,
    statusCode: Int = 200,
): CliRenderedOutput

public expect fun <T> cliOperationSuccessOutput(
    serializer: SerializationStrategy<T>,
    value: T,
    json: Json = CliJson,
    statusCode: Int = 200,
): CliRenderedOutput

public expect fun cliOperationItemsOutput(
    items: JsonArray,
    statusCode: Int = 200,
): CliRenderedOutput

public expect fun <T> cliOperationItemsOutput(
    itemSerializer: KSerializer<T>,
    items: List<T>,
    json: Json = CliJson,
    statusCode: Int = 200,
): CliRenderedOutput

public expect fun cliOperationFailureOutput(
    code: String,
    message: String,
    phase: String,
    outcome: CliOperationOutcome,
    agentId: AgentId? = null,
    rootAgentId: AgentId? = null,
    parentAgentId: AgentId? = null,
    details: List<CliOperationErrorDetail>? = null,
    statusCode: Int = 200,
): CliRenderedOutput

public expect fun cliOperationBusinessFailureOutput(
    code: BusinessErrorCode,
    phase: String,
    message: String? = null,
    outcome: CliOperationOutcome = CliOperationOutcome.Unknown,
): CliRenderedOutput

public expect fun cliOperationBusinessFailureOutput(
    failure: BusinessRejected,
    phase: String,
    fallbackDiagnostic: String? = null,
    describe: (Throwable) -> String,
    agentId: AgentId? = null,
    rootAgentId: AgentId? = null,
    parentAgentId: AgentId? = null,
    details: List<CliOperationErrorDetail>? = null,
    outcome: CliOperationOutcome = failure.effect.toCliOperationOutcome(),
): CliRenderedOutput

public expect fun cliBusinessFailureOutput(code: BusinessErrorCode): CliRenderedOutput

public expect fun cliBusinessFailureOutput(
    failure: BusinessRejected,
    fallbackDiagnostic: String? = null,
    describe: (Throwable) -> String,
): CliRenderedOutput

public expect fun formatCliBusinessDiagnostic(
    failure: BusinessRejected,
    fallbackDiagnostic: String? = null,
    describe: (Throwable) -> String,
): String?

public expect fun <T> cliJsonOutput(
    serializer: SerializationStrategy<T>,
    value: T,
    statusCode: Int = 200,
    exitCode: Int = 0,
): CliRenderedOutput

public expect fun cliJsonOutput(
    value: JsonElement,
    statusCode: Int = 200,
    exitCode: Int = 0,
): CliRenderedOutput
