@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.postgres

import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

/**
 * Dual-pool PostgreSQL database handle backed by HikariCP (`kodex_app` primary pool + optional
 * dedicated read-only `kodex_sql_ro` pool for `kodex agent sql`) and JetBrains Exposed [Database].
 */
public expect class PostgresDatabase : AutoCloseable {
    public val config: PostgresConfig
    public val hasReadOnlyPool: Boolean
    public val exposedDatabase: Database

    /**
     * Runs [block] inside a top-level ACID PostgreSQL [JdbcTransaction] bound to [exposedDatabase],
     * mapping PostgreSQL/JDBC failures to [PostgresFailure] with secret redaction.
     */
    public fun <T> transaction(block: JdbcTransaction.() -> T): T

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
