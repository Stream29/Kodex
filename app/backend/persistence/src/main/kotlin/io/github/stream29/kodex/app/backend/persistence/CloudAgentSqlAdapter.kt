package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSqlError
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSqlQueryResult
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSqlSchemaResult
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.rpc.models.AgentSqlColumn
import io.github.stream29.kodex.rpc.models.AgentSqlDiagnostic
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AgentSqlExample
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlRelation
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import kotlinx.coroutines.CoroutineDispatcher

public class PostgresBackendAgentSqlService(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
) {
    private val engine: PostgresAgentSql = PostgresAgentSql(database = database, dispatcher = dispatcher)

    public suspend fun query(sql: String): AgentSqlQueryResult = engine.query(sql).toRpcResult()

    public suspend fun schema(): AgentSqlSchemaResult = engine.schema().toRpcSchema()
}

private fun PostgresAgentSqlQueryResult.toRpcResult(): AgentSqlQueryResult = AgentSqlQueryResult(
    elapsedMillis = elapsedMillis,
    columns = columns,
    rows = rows,
    truncated = truncated,
    error = error?.let { diag ->
        AgentSqlDiagnostic(
            code = diag.code.toRpcError(),
            message = diag.message,
        )
    },
    engine = engine,
    queryModelVersion = queryModelVersion,
)

private fun PostgresAgentSqlError.toRpcError(): AgentSqlError = when (this) {
    PostgresAgentSqlError.INVALID_INPUT -> AgentSqlError.INVALID_INPUT
    PostgresAgentSqlError.DENIED -> AgentSqlError.DENIED
    PostgresAgentSqlError.TIMEOUT -> AgentSqlError.TIMEOUT
    PostgresAgentSqlError.VALUE_TOO_LARGE -> AgentSqlError.VALUE_TOO_LARGE
    PostgresAgentSqlError.UNAVAILABLE -> AgentSqlError.UNAVAILABLE
    PostgresAgentSqlError.QUERY_FAILED -> AgentSqlError.QUERY_FAILED
}

private fun PostgresAgentSqlSchemaResult.toRpcSchema(): AgentSqlSchemaResult = AgentSqlSchemaResult(
    relations = relations.map { rel ->
        AgentSqlRelation(
            name = rel.name,
            derived = rel.derived,
            columns = rel.columns.map { col ->
                AgentSqlColumn(
                    name = col.name,
                    postgresType = col.postgresType,
                    nullable = col.nullable,
                )
            },
            primaryKey = rel.primaryKey,
            indices = rel.indices,
        )
    },
    functions = functions,
    payloadPaths = payloadPaths,
    examples = examples.map { ex -> AgentSqlExample(title = ex.title, sql = ex.sql) },
    engine = engine,
    queryModelVersion = queryModelVersion,
)
