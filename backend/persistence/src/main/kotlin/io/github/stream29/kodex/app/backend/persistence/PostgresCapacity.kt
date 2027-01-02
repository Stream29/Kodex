package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresTransactionIsolation
import java.sql.Connection

public class PostgresCapacity(
    public val databaseBytes: Long,
    public val agentCommitsBytes: Long,
)

/** Physical sizes, including indexes and TOAST. The relation is already part of the database. */
public suspend fun PostgresDatabase.readCapacity(): PostgresCapacity = physicalSuspendTransaction(
    isolation = PostgresTransactionIsolation.ReadOnly,
) {
    val jdbc = connection.connection as Connection
    jdbc.createStatement().use {
        it.execute("SET LOCAL lock_timeout = '1s'")
        it.execute("SET LOCAL statement_timeout = '2s'")
    }
    jdbc.prepareStatement(
        """
        SELECT pg_catalog.pg_database_size(pg_catalog.current_database()),
               pg_catalog.pg_total_relation_size(c.oid)
          FROM pg_catalog.pg_class c
          JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname = ? AND c.relname = ? AND c.relkind = 'r'
        """.trimIndent(),
    ).use { query ->
        query.setString(1, this@readCapacity.schema)
        query.setString(2, "agent_commits")
        query.executeQuery().use { rows ->
            check(rows.next())
            val database = rows.getLong(1)
            check(!rows.wasNull() && database >= 0)
            val commits = rows.getLong(2)
            check(!rows.wasNull() && commits >= 0 && !rows.next())
            PostgresCapacity(database, commits)
        }
    }
}
