package io.github.stream29.kodex.app.backend.persistence.schema

import io.github.stream29.kodex.agentstorage.postgres.PostgresFreshCoreCodeSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresFreshCoreTablesSql

/**
 * Same-package loader port for PG33 final-state fresh-schema DDL segments composed by
 * [coreDdlForSchema].
 *
 * Module ownership boundary (C1):
 * - `:backend-persistence` owns and loads `/kodex-fresh-identity.sql`,
 *   `/kodex-fresh-cloud-tables.sql`, and `/kodex-fresh-cloud-code.sql`.
 * - `:agent-core-storage-postgres` owns `/kodex-fresh-core-tables.sql` and
 *   `/kodex-fresh-core-code.sql` and remains their sole loading entry point via
 *   [PostgresFreshCoreTablesSql] and [PostgresFreshCoreCodeSql].
 */
internal interface FreshSchemaDdlLoader {
    fun identitySql(): String
    fun coreTablesSql(): String
    fun cloudTablesSql(): String
    fun coreCodeSql(): String
    fun cloudCodeSql(): String
}

internal object DefaultFreshSchemaDdlLoader : FreshSchemaDdlLoader {
    override fun identitySql(): String = backendFreshResource("kodex-fresh-identity")

    override fun coreTablesSql(): String = PostgresFreshCoreTablesSql

    override fun cloudTablesSql(): String = backendFreshResource("kodex-fresh-cloud-tables")

    override fun coreCodeSql(): String = PostgresFreshCoreCodeSql

    override fun cloudCodeSql(): String = backendFreshResource("kodex-fresh-cloud-code")
}

private fun backendFreshResource(name: String): String =
    checkNotNull(PostgresSchemaCatalog::class.java.getResource("/$name.sql")) {
        "Missing :backend-persistence fresh-schema SQL resource '/$name.sql'."
    }.readText()
