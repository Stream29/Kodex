package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliHandlers
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.cliUsage
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.rpc.models.AgentSqlDiagnostic
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlResultJson
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException

internal fun CliHandlers.registerCliAgentSqlCommand(
    query: suspend (String) -> AgentSqlQueryResult,
    schema: suspend () -> AgentSqlSchemaResult,
) {
    command(CliCommandId.AgentSql) { args ->
        args.operands(0)
        val useStdin = args.flag("--stdin")
        val useSchema = args.flag("--schema")
        if (useStdin && useSchema) cliUsage("--stdin and --schema are mutually exclusive.")
        if (!useStdin && !useSchema) cliUsage("Specify either --stdin or --schema.")

        try {
            if (useSchema) {
                CliResult.Text(AgentSqlResultJson.encodeToString(AgentSqlSchemaResult.serializer(), schema()) + "\n")
            } else {
                query(args.stdin.orEmpty()).toCliResult()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: BusinessRejected) {
            when (rejected.code) {
                BusinessErrorCode.FORBIDDEN, BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER ->
                    sqlFailure(AgentSqlError.DENIED, "Agent SQL is not permitted for this caller.", HttpStatusCode.Forbidden)
                else -> sqlFailure(
                    AgentSqlError.UNAVAILABLE, "Agent SQL request failed (${rejected.code.name}).",
                    HttpStatusCode.fromValue(rejected.code.status),
                )
            }
        } catch (_: Exception) {
            sqlFailure(AgentSqlError.UNAVAILABLE, "Agent SQL is unavailable.", HttpStatusCode.ServiceUnavailable)
        }
    }
}

private fun sqlFailure(code: AgentSqlError, message: String, status: HttpStatusCode): CliResult.Text =
    AgentSqlQueryResult(elapsedMillis = 0, error = AgentSqlDiagnostic(code, message)).toCliResult(status)

private fun AgentSqlQueryResult.toCliResult(
    status: HttpStatusCode = if (error?.code == AgentSqlError.UNAVAILABLE) HttpStatusCode.ServiceUnavailable else HttpStatusCode.OK,
): CliResult.Text = CliResult.Text(
    body = AgentSqlResultJson.encodeToString(AgentSqlQueryResult.serializer(), this) + "\n",
    exitCode = if (error == null) 0 else 1,
    status = status,
)
