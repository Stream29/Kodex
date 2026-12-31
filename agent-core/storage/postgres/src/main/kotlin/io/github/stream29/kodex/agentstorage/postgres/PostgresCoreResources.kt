package io.github.stream29.kodex.agentstorage.postgres

public val CorePrivateTables: Set<String> = setOf(
    "scheduled_jobs", "pending_events", "schedules", "pg_wakeup_outbox",
    "catalog_owner_revision", "agent_frozen_outcomes", "agent_compact_receipts",
)

public val ReadOnlyFunctions: List<String> = listOf(
    "agent_history_position(integer,bigint)", "agent_history_frontier(integer,bigint)",
    "is_public_agent_commit(text,jsonb)",
)

/** Private SECURITY DEFINER catalog trigger functions; never exposed to ReadOnlyFunctions or PUBLIC. */
public val CatalogPrivateFunctions: List<String> = listOf(
    "bump_catalog_owner_revision(text,text)",
    "init_catalog_owner_revision()",
    "record_agent_catalog_change()",
    "record_agent_catalog_delete()",
)

/** Execute after selecting the destination schema in the creation or migration transaction. */
public val PostgresV18TablesSql: String get() = postgresResource("/agent-tables-v18.sql")
public val PostgresV18HistorySql: String get() = postgresResource("/agent-history-v18.sql")
public val PostgresV22OwnershipSql: String get() = postgresResource("/agent-ownership-v22.sql")
public val PostgresV27CatalogSql: String get() = postgresResource("/agent-catalog-v27.sql")

/** Final-state fresh-schema core tables DDL (stage 2: execute after backend identity under trusted search_path). */
public val PostgresFreshCoreTablesSql: String get() = postgresResource("/kodex-fresh-core-tables.sql")

/** Final-state fresh-schema core functions, views, catalog triggers, and core RLS DDL (stage 5: execute under trusted search_path). */
public val PostgresFreshCoreCodeSql: String get() = postgresResource("/kodex-fresh-core-code.sql")

private fun postgresResource(path: String): String =
    checkNotNull(PostgresDatabase::class.java.getResource(path)).readText()
