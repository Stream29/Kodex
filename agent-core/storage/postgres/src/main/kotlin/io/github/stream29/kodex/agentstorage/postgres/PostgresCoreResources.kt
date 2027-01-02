package io.github.stream29.kodex.agentstorage.postgres

public val CorePrivateTables: Set<String> = setOf(
    "scheduled_jobs", "pending_events", "schedules", "pg_wakeup_outbox",
    "agent_frozen_outcomes", "agent_compact_receipts", "agent_acp_session_cursors",
)

public val ReadOnlyFunctions: List<String> = listOf(
    "agent_history_position(integer,bigint)", "agent_history_frontier(integer,bigint)",
    "is_public_agent_commit(text,jsonb)",
)

/** Execute after selecting the destination schema in the creation or migration transaction. */
public val PostgresV18TablesSql: String get() = postgresResource("/agent-tables-v18.sql")
public val PostgresV18HistorySql: String get() = postgresResource("/agent-history-v18.sql")
public val PostgresV22OwnershipSql: String get() = postgresResource("/agent-ownership-v22.sql")
public val PostgresV27CatalogSql: String get() = postgresResource("/agent-catalog-v27.sql")

/** Final-state fresh-schema core tables DDL (stage 2: execute after backend identity under trusted search_path). */
public val PostgresFreshCoreTablesSql: String get() = postgresResource("/kodex-fresh-core-tables.sql")

/** Final-state fresh-schema core functions, views, core triggers, and core RLS DDL (stage 5: execute under trusted search_path). */
public val PostgresFreshCoreCodeSql: String get() = postgresResource("/kodex-fresh-core-code.sql")

private fun postgresResource(path: String): String =
    checkNotNull(PostgresDatabase::class.java.getResource(path)).readText()
