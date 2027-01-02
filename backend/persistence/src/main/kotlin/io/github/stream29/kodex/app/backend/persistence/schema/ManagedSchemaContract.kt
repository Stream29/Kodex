package io.github.stream29.kodex.app.backend.persistence.schema

/**
 * Aggregates the five hand-written table contract groups (34 required tables: 4 core, 9 agent,
 * 5 identity, 14 cloud, and 2 bounded projection journal tables; legacy `catalog_owner_revision`
 * and optional `subagent_directory` are retired under R5 M4), the three required sequences
 * (`matrix.md` §5.1), and caller-supplied single-source retired relations into a [SchemaContract],
 * and provides unified structural + code-object comparison helpers without wiring into startup
 * entrypoints.
 *
 * Single-source retirement rule:
 * - Does not duplicate retired table sets from `PostgresSchema.kt` (`RetiredTables`, including
 *   retired legacy projection tables `catalog_owner_revision` / `subagent_directory` once wired)
 *   or the 5 retired legacy ACP relation names from `PostgresSchemaCatalog.kt:37`
 *   (`rejectLegacySessions`). Callers must pass those single-source sets via `retiredRelations`.
 *
 * Explicit gaps and non-suppression notes:
 * - `scheduler_ticket_seq` and
 *   `terminal_ref_seq` leave `ownerMatchesRelation = null` because no fixed owner role policy is
 *   finalized yet. `cloud_admin_audit_logs_audit_id_seq` asserts owner parity with its identity
 *   owning table `cloud_admin_audit_logs`.
 * - Does not modify, filter, or suppress any `Pending*` markers from `SchemaComparator.compare` or
 *   `compareSchemaCode`; every pending expectation surfaces as an explicit [SchemaDifference].
 * - Does not replace independent data/version gates (`schema_version` singleton version &
 *   maintenance gate, `cloud_backend_metadata` / `cloud_system_policy` singleton rows)
 *   or ACL / privilege verification.
 */
internal val managedTableContracts: List<TableStructureContract> =
    coreTableContracts +
        agentTableContracts +
        identityTableContracts +
        cloudTableContracts +
        projectionTableContracts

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
 *
 * This two-argument overload runs only the required structural and code comparators (without
 * closed-namespace extra-object checks), preserving `SchemaTransitionLValidator`'s `L0`/`L1`
 * contract filtering over `compareManagedSchema(projection, AllRetiredRelations)`.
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

/**
 * Compares structural and code-object projections against [managedSchemaContract] and
 * `SchemaCodeContract` using the unified required-contract matcher first, then evaluates all
 * remaining unmatched catalog objects under [mode] (never filtering error strings).
 */
internal fun compareManagedSchema(
    projection: CatalogProjection,
    retiredRelations: Set<String>,
    mode: SchemaValidationMode,
    aclProjection: SchemaAclProjection? = null,
    customReadOnlyRole: String? = null,
): List<SchemaDifference> = evaluateManagedSchema(
    projection = projection,
    contract = managedSchemaContract(retiredRelations),
    mode = mode,
    aclProjection = aclProjection,
    customReadOnlyRole = customReadOnlyRole,
).allDifferences

/**
 * Compares structural and code-object projections against an explicit [contract] and
 * `SchemaCodeContract` using the unified required-contract matcher first, then evaluates all
 * remaining unmatched catalog objects under [mode].
 */
internal fun compareManagedSchema(
    projection: CatalogProjection,
    contract: SchemaContract,
    mode: SchemaValidationMode,
    aclProjection: SchemaAclProjection? = null,
    customReadOnlyRole: String? = null,
): List<SchemaDifference> = evaluateManagedSchema(
    projection = projection,
    contract = contract,
    mode = mode,
    aclProjection = aclProjection,
    customReadOnlyRole = customReadOnlyRole,
).allDifferences

/**
 * Runs the single required structural + code matcher first and then evaluates all unmatched
 * catalog objects under [mode], returning required differences, extra differences, and the
 * accepted safe incremental objects (empty in [SchemaValidationMode.EXACT]).
 */
internal fun evaluateManagedSchema(
    projection: CatalogProjection,
    retiredRelations: Set<String>,
    mode: SchemaValidationMode,
    aclProjection: SchemaAclProjection? = null,
    customReadOnlyRole: String? = null,
): ManagedSchemaEvaluation = evaluateManagedSchema(
    projection = projection,
    contract = managedSchemaContract(retiredRelations),
    mode = mode,
    aclProjection = aclProjection,
    customReadOnlyRole = customReadOnlyRole,
)

internal fun evaluateManagedSchema(
    projection: CatalogProjection,
    contract: SchemaContract,
    mode: SchemaValidationMode,
    aclProjection: SchemaAclProjection? = null,
    customReadOnlyRole: String? = null,
): ManagedSchemaEvaluation {
    val baseCode = compareSchemaCodeCore(projection)
    val structural = SchemaComparator.match(
        projection = projection,
        contract = contract,
        matchedTriggerConstraintOids = baseCode.matchedTriggerConstraintOids,
    )
    val code = completeSchemaCodeWithForeignKeyTriggers(
        projection = projection,
        base = baseCode,
        matchedConstraintOids = structural.matchedConstraintOids,
    )
    val (extraDifferences, acceptedExtras) = evaluateExtraCatalogObjects(
        projection = projection,
        contract = contract,
        structural = structural,
        code = code,
        mode = mode,
        aclProjection = aclProjection,
        customReadOnlyRole = customReadOnlyRole,
    )
    return ManagedSchemaEvaluation(
        requiredDifferences = structural.requiredDifferences + code.requiredDifferences,
        extraDifferences = extraDifferences,
        acceptedExtras = acceptedExtras,
    )
}
