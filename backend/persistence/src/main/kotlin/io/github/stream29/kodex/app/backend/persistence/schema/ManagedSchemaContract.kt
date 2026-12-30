package io.github.stream29.kodex.app.backend.persistence.schema

/**
 * Aggregates the four hand-written table contract groups (32 required tables), the three required
 * sequences (`matrix.md` §5.1), and caller-supplied single-source retired relations into a
 * [SchemaContract], and provides unified structural + code-object comparison helpers without wiring
 * into startup entrypoints.
 *
 * Single-source retirement rule:
 * - Does not duplicate the 9 retired table names from `PostgresSchema.kt:127` (`RetiredTables`) or
 *   the 5 retired legacy ACP relation names from `PostgresSchemaCatalog.kt:37`
 *   (`rejectLegacySessions`). Callers must pass those single-source sets via `retiredRelations`.
 *
 * Explicit gaps and non-suppression notes:
 * - Optional `subagent_directory` (`matrix.md` §5.6) is not yet declared in any of the four table
 *   contract files; only its optional functions, triggers, and security rules exist in
 *   `SchemaCodeContract`.
 * - `CatalogSequence` does not currently project `typeSchema`; `scheduler_ticket_seq` and
 *   `terminal_ref_seq` leave `ownerMatchesRelation = null` because no fixed owner role policy is
 *   finalized yet. `cloud_admin_audit_logs_audit_id_seq` asserts owner parity with its identity
 *   owning table `cloud_admin_audit_logs`.
 * - Does not modify, filter, or suppress any `Pending*` markers from `SchemaComparator.compare` or
 *   `compareSchemaCode`; every pending expectation surfaces as an explicit [SchemaDifference].
 * - Does not replace independent data/version gates (`schema_version` singleton version,
 *   `cloud_backend_metadata` / `cloud_system_policy` singleton rows, `verifyCatalogBackfillParity`)
 *   or ACL / privilege verification.
 */
internal val managedTableContracts: List<TableStructureContract> =
    coreTableContracts +
        agentTableContracts +
        identityTableContracts +
        cloudTableContracts

/** Required sequences matching `matrix.md` §5.1 and `PostgresSchema.kt:510-511, 1981`. */
internal val managedSequenceContracts: List<SequenceContract> = listOf(
    SequenceContract(
        name = "scheduler_ticket_seq",
        typeName = "int8",
        cycle = false,
        ownerMatchesRelation = null,
    ),
    SequenceContract(
        name = "terminal_ref_seq",
        typeName = "int8",
        cycle = false,
        ownerMatchesRelation = null,
    ),
    SequenceContract(
        name = "cloud_admin_audit_logs_audit_id_seq",
        typeName = "int8",
        cycle = false,
        ownerMatchesRelation = "cloud_admin_audit_logs",
    ),
)

/**
 * Builds the combined [SchemaContract] using caller-supplied single-source [retiredRelations]
 * (expected to combine `PostgresSchema.kt` `RetiredTables` and `PostgresSchemaCatalog` legacy ACP
 * relations once authorized for wiring).
 */
internal fun managedSchemaContract(
    retiredRelations: Set<String>,
): SchemaContract {
    require(retiredRelations.none(String::isBlank)) {
        "Retired relation names must not be blank."
    }
    val activeNames = managedTableContracts.mapTo(HashSet(), TableStructureContract::name) +
        managedSequenceContracts.map(SequenceContract::name)
    val overlap = retiredRelations.intersect(activeNames)
    require(overlap.isEmpty()) {
        "Retired relations overlap managed tables or sequences: ${overlap.sorted()}."
    }
    return SchemaContract(
        tables = managedTableContracts,
        sequences = managedSequenceContracts,
        retiredRelations = retiredRelations,
    )
}

/**
 * Compares structural and code-object projections against [managedSchemaContract] and
 * `SchemaCodeContract`, returning all differences verbatim (including `Pending*` markers).
 * Note: both comparators run independently without deduplicating overlapping table existence,
 * kind/persistence, or inheritance reports.
 */
internal fun compareManagedSchema(
    projection: CatalogProjection,
    retiredRelations: Set<String>,
): List<SchemaDifference> = compareManagedSchema(
    projection = projection,
    contract = managedSchemaContract(retiredRelations),
)

/**
 * Compares structural and code-object projections against an explicit [contract] and
 * `SchemaCodeContract`, returning all differences verbatim (including `Pending*` markers).
 */
internal fun compareManagedSchema(
    projection: CatalogProjection,
    contract: SchemaContract,
): List<SchemaDifference> =
    SchemaComparator.compare(projection, contract) + compareSchemaCode(projection)
