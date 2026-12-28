package io.github.stream29.kodex.cli.server.streaming

import io.github.stream29.kodex.agentstorage.contract.AgentSqlDiagnostic
import io.github.stream29.kodex.agentstorage.contract.AgentSqlError
import io.github.stream29.kodex.agentstorage.contract.AgentSqlInputBytes
import io.github.stream29.kodex.agentstorage.contract.AgentSqlQueryResult
import io.github.stream29.kodex.agentstorage.contract.AgentSqlResultJson
import io.github.stream29.kodex.agentstorage.contract.AgentSqlSchemaOutcome
import io.github.stream29.kodex.agentstorage.contract.AgentSqlSchemaResult
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.CliOperationErrorDetail
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.server.core.CliHandlers
import io.github.stream29.kodex.cli.server.core.CliResult
import io.github.stream29.kodex.cli.server.core.cliOperationFailure
import io.github.stream29.kodex.cli.server.core.cliOperationSuccess
import io.github.stream29.kodex.cli.server.core.cliUsage
import io.github.stream29.kodex.cli.server.core.withCliRejections
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

public fun CliHandlers.registerCliAgentSqlCommand(
    query: suspend (String) -> AgentSqlQueryResult,
    schema: suspend () -> AgentSqlSchemaOutcome,
): Unit {
    command(CliCommandId.AgentSql) { args ->
        val inlineQuery = args.option("--query")
        val useSchema = args.flag("--schema")
        if (inlineQuery != null && inlineQuery.encodeToByteArray().size > AgentSqlInputBytes) {
            cliUsage("--query exceeds $AgentSqlInputBytes UTF-8 bytes.")
        }
        val sql = if (useSchema) null else inlineQuery ?: checkNotNull(args.readFile(AgentSqlInputBytes))
        val phase = if (useSchema) "schema" else "query"

        try {
            if (useSchema) {
                when (val outcome = withCliRejections { schema() }) {
                    is AgentSqlSchemaOutcome.Success ->
                        cliOperationSuccess(
                            AgentSqlSchemaResult.serializer(),
                            outcome.schema,
                            json = AgentSqlResultJson,
                        )
                    is AgentSqlSchemaOutcome.Failure -> outcome.result.toCliResult(phase = phase)
                }
            } else {
                withCliRejections { query(sql!!) }.toCliResult(phase = phase)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: BusinessRejected) {
            when (rejected.code) {
                BusinessErrorCode.FORBIDDEN ->
                    sqlFailure(AgentSqlError.DENIED, "Agent SQL is not permitted for this caller.", phase, HttpStatusCode.Forbidden)
                else -> sqlFailure(
                    AgentSqlError.UNAVAILABLE, "Agent SQL request failed (${rejected.code.name}).",
                    phase, HttpStatusCode.fromValue(rejected.code.status),
                )
            }
        } catch (_: Exception) {
            sqlFailure(AgentSqlError.UNAVAILABLE, "Agent SQL is unavailable.", phase, HttpStatusCode.ServiceUnavailable)
        }
    }
}

private fun sqlFailure(code: AgentSqlError, message: String, phase: String, status: HttpStatusCode): CliResult.Text =
    AgentSqlQueryResult(elapsedMillis = 0, error = AgentSqlDiagnostic(code, message)).toCliResult(phase, status)

private fun AgentSqlQueryResult.toCliResult(
    phase: String,
    status: HttpStatusCode = if (error?.code == AgentSqlError.UNAVAILABLE) HttpStatusCode.ServiceUnavailable else HttpStatusCode.OK,
): CliResult.Text {
    val encoded = AgentSqlResultJson.encodeToJsonElement(AgentSqlQueryResult.serializer(), this).jsonObject
    val diagnostic = error ?: return cliOperationSuccess(encoded, status = status)
    val outcome = when (diagnostic.code) {
        AgentSqlError.INVALID_INPUT,
        AgentSqlError.DENIED,
        -> CliOperationOutcome.Rejected
        AgentSqlError.TIMEOUT,
        AgentSqlError.VALUE_TOO_LARGE,
        AgentSqlError.UNAVAILABLE,
        AgentSqlError.QUERY_FAILED,
        -> CliOperationOutcome.Failed
    }
    return cliOperationFailure(
        code = diagnostic.code.name,
        message = diagnostic.message.ifBlank { diagnostic.code.name },
        phase = phase,
        outcome = outcome,
        details = listOf(CliOperationErrorDetail("sql", JsonObject(encoded - "error"))),
        status = status,
    )
}
