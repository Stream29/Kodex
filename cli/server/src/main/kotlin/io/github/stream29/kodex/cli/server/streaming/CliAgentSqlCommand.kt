package io.github.stream29.kodex.cli.server.streaming

import io.github.stream29.kodex.cli.server.core.CliMediaFailure
import io.github.stream29.kodex.cli.server.core.CliUsageException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.cli.server.core.CliHandlers
import io.github.stream29.kodex.cli.server.core.CliResult
import io.github.stream29.kodex.cli.server.core.cliUsage
import io.github.stream29.kodex.rpc.models.*
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException

private const val MaxAgentSqlBytes: Int = 64 * 1024

public fun CliHandlers.registerCliAgentSqlCommand(
    query: suspend (String) -> AgentSqlQueryResult,
    schema: suspend () -> AgentSqlSchemaResult,
): Unit {
    command(CliCommandId.AgentSql) { args ->
        args.operands(0)
        val inlineQuery = args.option("--query")
        val useFile = args.hasFile
        val useSchema = args.flag("--schema")
        val modes = listOf(inlineQuery != null, useFile, useSchema).count { it }
        if (modes == 0) cliUsage("Specify one of --query, --file, or --schema.")
        if (modes > 1) cliUsage("--query, --file, and --schema are mutually exclusive.")
        if (inlineQuery != null && inlineQuery.encodeToByteArray().size > MaxAgentSqlBytes) {
            cliUsage("--query exceeds $MaxAgentSqlBytes UTF-8 bytes.")
        }
        val sql = if (useSchema) null else inlineQuery ?: args.readFile(MaxAgentSqlBytes)!!

        try {
            if (useSchema) {
                CliResult.Text(AgentSqlResultJson.encodeToString(AgentSqlSchemaResult.serializer(), schema()) + "\n")
            } else {
                query(sql!!).toCliResult()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: BusinessRejected) {
            when (rejected.code) {
                BusinessErrorCode.FORBIDDEN ->
                    sqlFailure(AgentSqlError.DENIED, "Agent SQL is not permitted for this caller.", HttpStatusCode.Forbidden)
                else -> sqlFailure(
                    AgentSqlError.UNAVAILABLE, "Agent SQL request failed (${rejected.code.name}).",
                    HttpStatusCode.fromValue(rejected.code.status),
                )
            }
        } catch (file: CliMediaFailure) {
            throw file
        } catch (usage: CliUsageException) {
            throw usage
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
