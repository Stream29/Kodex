package io.github.stream29.kodex.app.backend.persistence.schema

import io.github.stream29.kodex.agentstorage.postgres.PostgresFreshCoreCodeSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresFreshCoreTablesSql

/**
 * Same-package loader port for DBXYZ/PG53/R5 final-state fresh-schema DDL segments composed by
 * [coreDdlForSchema] after [schemaVersionFreshDdl] creates `schema_version` and writes the single
 * `(D, false)` row for the artifact's required schema version `D` (`KodexPersistenceVersionSpec.current()`).
 *
 * Module ownership boundary (C1 / DBXYZ §3 / R5 U03):
 * - `:backend-persistence` owns and loads `/kodex-fresh-identity.sql`,
 *   `/kodex-fresh-cloud-tables.sql`, `/kodex-fresh-cloud-code.sql`, and
 *   `/kodex-fresh-projection.sql` (bounded projection journal tables `projection_lane` and
 *   `projection_change`, plus `tenants_init_projection_lane` / `users_init_projection_lanes`;
 *   none create or mutate `schema_version`).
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
    fun projectionSql(): String
}

internal object DefaultFreshSchemaDdlLoader : FreshSchemaDdlLoader {
    override fun identitySql(): String = backendFreshResource("kodex-fresh-identity")

    override fun coreTablesSql(): String = PostgresFreshCoreTablesSql

    override fun cloudTablesSql(): String = backendFreshResource("kodex-fresh-cloud-tables")

    override fun coreCodeSql(): String = PostgresFreshCoreCodeSql

    override fun cloudCodeSql(): String = backendFreshResource("kodex-fresh-cloud-code")

    override fun projectionSql(): String = backendFreshResource("kodex-fresh-projection")
}

private fun backendFreshResource(name: String): String =
    checkNotNull(PostgresSchemaCatalog::class.java.getResource("/$name.sql")) {
        "Missing :backend-persistence fresh-schema SQL resource '/$name.sql'."
    }.readText()
