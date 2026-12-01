package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

/** Target PostgreSQL schema version for the Cloud JVM Backend store. */
public const val PostgresSchemaVersion: Int = 1

/** Default environment identifier bound to sessions before multi-environment routing is attached. */
public const val DefaultSessionEnvironmentId: String = "local"

/**
 * Creates the full PostgreSQL 14+ Kodex schema (`agents`, `agent_commits` with `TEXT COMPRESSION lz4`,
 * `session_catalog_view`, `session_groups`, `schedules`, and all indexes) in one transaction.
 *
 * @throws IllegalStateException if the target schema already contains Kodex tables.
 * @throws PostgresFailure on PostgreSQL execution failure.
 */
public expect fun initializeKodexPostgresSchema(database: PostgresDatabase)

/**
 * Ensures the Kodex PostgreSQL schema is initialized on fresh schemas, idempotently upgrades
 * legacy single-key `session_groups` tables to composite `(environment_id, cwd_key)` keys, and
 * validates the resulting schema via [requireKodexPostgresSchema].
 */
public expect fun ensureKodexPostgresSchema(database: PostgresDatabase)

/**
 * Verifies that all required Kodex tables, key column types, `payload_json` LZ4 compression,
 * and indexes exist in [database]'s configured schema without issuing writes.
 *
 * @throws IllegalStateException if the schema is incomplete or incompatible.
 */
public expect fun requireKodexPostgresSchema(database: PostgresDatabase)

/**
 * Verifies [requireKodexPostgresSchema] and asserts that all Kodex tables are completely empty.
 *
 * @throws IllegalStateException if any table contains rows or the schema is incompatible.
 */
public expect fun requireEmptyKodexPostgresSchema(database: PostgresDatabase)

/**
 * Grants the minimal `kodex agent sql` read-only privileges to [roleName] inside [database]'s schema:
 * revokes `CREATE` on the schema and all privileges on private tables (`schedules`, `session_groups`),
 * grants `USAGE` on the schema and `SELECT` only on `agents`, `agent_commits`, and `session_catalog_view`.
 *
 * When [enforceReadOnlyRole] is `true`, also executes `ALTER ROLE <roleName> SET default_transaction_read_only = on`
 * (requires role ownership or superuser).
 */
public expect fun grantReadOnlySqlRole(
    database: PostgresDatabase,
    roleName: String,
    enforceReadOnlyRole: Boolean = true,
)

/** Rebuilds one existing root's `session_catalog_view` projection inside an active Exposed transaction. */
public expect fun JdbcTransaction.recomputeSessionCatalog(rootAgentId: AgentId)

/** Aligns the `agents.agent_id` identity sequence watermark after explicit ID inserts or imports. */
public expect fun JdbcTransaction.alignAgentIdSequence(minWatermark: Long? = null)

/** Aligns the `schedules.schedule_id` identity sequence watermark after explicit ID inserts or imports. */
public expect fun JdbcTransaction.alignScheduleIdSequence(minWatermark: Long? = null)
