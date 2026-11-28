@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.postgres

/**
 * One borrowed PostgreSQL connection handle scoped to a [PostgresDatabase.withConnection] or
 * [PostgresDatabase.transaction] block.
 *
 * Supported parameter types: `null`, [Int], [Long], [Double], [Boolean], [String], [ByteArray],
 * and [kotlin.time.Instant] (bound as `TIMESTAMPTZ`).
 *
 * Result cells decode PostgreSQL `TIMESTAMPTZ` values as [kotlin.time.Instant], integers as [Int]/[Long],
 * booleans as [Boolean], bytea as [ByteArray], and text as [String].
 */
public interface PostgresSqlSession {
    /** Executes a SQL statement returning rows. */
    public fun query(sql: String, parameters: List<Any?> = emptyList()): List<List<Any?>>

    /** Executes a SQL DDL/DML statement and returns the affected row count (or 0 for DDL). */
    public fun execute(sql: String, parameters: List<Any?> = emptyList()): Int
}

/**
 * Dual-pool PostgreSQL database handle backed by HikariCP (`kodex_app` primary pool + optional
 * dedicated read-only `kodex_sql_ro` pool for `kodex agent sql`).
 */
public expect class PostgresDatabase : AutoCloseable {
    public val config: PostgresConfig
    public val hasReadOnlyPool: Boolean

    /** Runs [block] on a borrowed primary-pool connection with auto-commit enabled. */
    public fun <T> withConnection(block: (PostgresSqlSession) -> T): T

    /** Runs [block] inside one ACID PostgreSQL transaction on a borrowed primary-pool connection. */
    public fun <T> transaction(block: (PostgresSqlSession) -> T): T

    override fun close()

    public companion object {
        /**
         * Opens the primary HikariCP pool using [appCredentials] and, when [readOnlyCredentials] is
         * provided, opens a separate read-only HikariCP pool configured with `preferQueryMode=extended`.
         */
        public fun open(
            config: PostgresConfig,
            appCredentials: PostgresCredentials,
            readOnlyCredentials: PostgresCredentials? = null,
        ): PostgresDatabase
    }
}
