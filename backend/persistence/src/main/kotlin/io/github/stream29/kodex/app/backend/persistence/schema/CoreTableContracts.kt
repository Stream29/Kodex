package io.github.stream29.kodex.app.backend.persistence.schema

/**
 * Hand-written structural contracts for the four core platform, version, and audit tables
 * (`schema_version`, `cloud_backend_metadata`, `cloud_system_policy`, `cloud_admin_audit_logs`)
 * corresponding to `matrix.md` §5.2.
 *
 * Scope notes:
 * - Reuses `SchemaContract.kt` types and `CollationKind` / `IndexKeyOrder` from `CatalogProjection.kt`.
 * - Declares table-level structure, columns, constraints, constraint backing indexes (`conindid`),
 *   and standalone indexes (including sort order, nulls ordering, and empty `INCLUDE` lists).
 * - Retired tables (`cloud_settings`, `cloud_admin_user`, etc.) belong in
 *   `SchemaContract.retiredRelations`; none of these four tables define table-local retired
 *   constraints or retired indexes.
 * - Excludes independent sequence lists (`SequenceContract`), triggers/functions/views/RLS policies
 *   (`SchemaCodeContract`), ACL rules, and comparator logic.
 * - All six previously pending built-in defaults and CHECK deparses were converged using matching
 *   PG17.12 `pg_catalog, pg_temp` observations from both `public` (`facts_single_public.json`) and
 *   `kodex_custom` (`facts_custom_schema.json`) plus their shared DDL / migration history.
 *
 * Naming notes:
 * - Inline unnamed primary keys on all four tables and the unnamed `CHECK (singleton)` on
 *   `schema_version` use `name = null` and match by structure (`conindid` for PK backing indexes).
 * - `schema_version` follows DBXYZ §3: `singleton` (`DEFAULT TRUE CHECK (singleton)`),
 *   `major`/`minor`/`patch` (`int4 NOT NULL`, no default, with explicit named
 *   `schema_version_<col>_nonnegative` CHECKs), `maintenance` (`bool NOT NULL`, no default),
 *   no legacy `version` column, and closed constraint counts (`c=4, p=1, u=0, f=0, x=0, t=0`).
 * - `cloud_backend_metadata` CHECK constraint uses explicit `name = "chk_cloud_backend_metadata_singleton"`
 *   per `cloud-v11.sql:3` (re-applied by `v10-to-v11.sql`) and kanban L29 ("全部显式命名 CHECK 严格比对
 *   name + 结构"); legacy `PostgresSchema.kt:671` (orig L731) omitted the name, which `matrix.md:133`
 *   flagged as unnamed.
 * - `cloud_system_policy_singleton_check` and `cloud_admin_audit_logs_outcome_check` come from
 *   `cloud-v28-admin.sql` (re-applied by `v27-to-v28.sql:84`) and carry explicit names.
 */
internal val coreTableContracts: List<TableStructureContract> = listOf(
    schemaVersionTableContract(),
    cloudBackendMetadataTableContract(),
    cloudSystemPolicyTableContract(),
    cloudAdminAuditLogsTableContract(),
)

internal fun schemaVersionTableContract(): TableStructureContract = TableStructureContract(
    name = "schema_version",
    columns = setOf(
        ColumnContract(
            name = "singleton",
            type = "bool",
            typeModifier = -1,
            notNull = true,
            default = ColumnDefaultExpectation.ExactOneOf(setOf("true")),
            collation = CollationKind.None,
        ),
        ColumnContract(
            name = "major",
            type = "int4",
            typeModifier = -1,
            notNull = true,
            default = ColumnDefaultExpectation.None,
            collation = CollationKind.None,
        ),
        ColumnContract(
            name = "minor",
            type = "int4",
            typeModifier = -1,
            notNull = true,
            default = ColumnDefaultExpectation.None,
            collation = CollationKind.None,
        ),
        ColumnContract(
            name = "patch",
            type = "int4",
            typeModifier = -1,
            notNull = true,
            default = ColumnDefaultExpectation.None,
            collation = CollationKind.None,
        ),
        ColumnContract(
            name = "maintenance",
            type = "bool",
            typeModifier = -1,
            notNull = true,
            default = ColumnDefaultExpectation.None,
            collation = CollationKind.None,
        ),
    ),
    constraints = listOf(
        singleColumnPrimaryKey(column = "singleton", collation = CollationKind.None),
        CheckConstraint(
            name = null,
            searchPathScope = CheckDeparseScope.BUILTIN,
            definition = CheckDefinitionExpectation.ExactOneOf(setOf("CHECK (singleton)")),
        ),
        CheckConstraint(
            name = "schema_version_major_nonnegative",
            searchPathScope = CheckDeparseScope.BUILTIN,
            definition = CheckDefinitionExpectation.ExactOneOf(setOf("CHECK ((major >= 0))")),
        ),
        CheckConstraint(
            name = "schema_version_minor_nonnegative",
            searchPathScope = CheckDeparseScope.BUILTIN,
            definition = CheckDefinitionExpectation.ExactOneOf(setOf("CHECK ((minor >= 0))")),
        ),
        CheckConstraint(
            name = "schema_version_patch_nonnegative",
            searchPathScope = CheckDeparseScope.BUILTIN,
            definition = CheckDefinitionExpectation.ExactOneOf(setOf("CHECK ((patch >= 0))")),
        ),
    ),
    closedConstraintCounts = ConstraintTypeCounts(
        check = 4,
        primaryKey = 1,
        unique = 0,
        foreignKey = 0,
        exclusion = 0,
        trigger = 0,
    ),
    indexes = emptyList(),
)

private fun cloudBackendMetadataTableContract(): TableStructureContract = TableStructureContract(
    name = "cloud_backend_metadata",
    columns = setOf(
        ColumnContract(
            name = "singleton_key",
            type = "int4",
            typeModifier = -1,
            notNull = true,
            collation = CollationKind.None,
        ),
        ColumnContract(
            name = "backend_instance_id",
            type = "text",
            typeModifier = -1,
            notNull = true,
            collation = CollationKind.Default,
        ),
        ColumnContract(
            name = "created_at",
            type = "timestamptz",
            typeModifier = -1,
            notNull = true,
            collation = CollationKind.None,
        ),
    ),
    constraints = listOf(
        singleColumnPrimaryKey(column = "singleton_key", collation = CollationKind.None),
        CheckConstraint(
            name = "chk_cloud_backend_metadata_singleton",
            searchPathScope = CheckDeparseScope.BUILTIN,
            definition = CheckDefinitionExpectation.ExactOneOf(setOf("CHECK ((singleton_key = 1))")),
        ),
    ),
    indexes = emptyList(),
)

private fun cloudSystemPolicyTableContract(): TableStructureContract = TableStructureContract(
    name = "cloud_system_policy",
    columns = setOf(
        ColumnContract(
            name = "singleton",
            type = "bool",
            typeModifier = -1,
            notNull = true,
            default = ColumnDefaultExpectation.ExactOneOf(setOf("true")),
            collation = CollationKind.None,
        ),
        ColumnContract(
            name = "invitations_enabled",
            type = "bool",
            typeModifier = -1,
            notNull = true,
            default = ColumnDefaultExpectation.ExactOneOf(setOf("true")),
            collation = CollationKind.None,
        ),
        ColumnContract(
            name = "updated_at",
            type = "timestamptz",
            typeModifier = -1,
            notNull = true,
            collation = CollationKind.None,
        ),
    ),
    constraints = listOf(
        singleColumnPrimaryKey(column = "singleton", collation = CollationKind.None),
        CheckConstraint(
            name = "cloud_system_policy_singleton_check",
            searchPathScope = CheckDeparseScope.BUILTIN,
            definition = CheckDefinitionExpectation.ExactOneOf(setOf("CHECK (singleton)")),
        ),
    ),
    indexes = emptyList(),
)

private fun cloudAdminAuditLogsTableContract(): TableStructureContract = TableStructureContract(
    name = "cloud_admin_audit_logs",
    columns = setOf(
        ColumnContract(
            name = "audit_id",
            type = "int8",
            typeModifier = -1,
            notNull = true,
            identity = "a",
            default = ColumnDefaultExpectation.None,
            collation = CollationKind.None,
        ),
        ColumnContract(
            name = "occurred_at",
            type = "timestamptz",
            typeModifier = -1,
            notNull = true,
            collation = CollationKind.None,
        ),
        ColumnContract(
            name = "source_ip",
            type = "text",
            typeModifier = -1,
            notNull = true,
            collation = CollationKind.Default,
        ),
        ColumnContract(
            name = "action",
            type = "text",
            typeModifier = -1,
            notNull = true,
            collation = CollationKind.Default,
        ),
        ColumnContract(
            name = "target_type",
            type = "text",
            typeModifier = -1,
            notNull = true,
            collation = CollationKind.Default,
        ),
        ColumnContract(
            name = "target_id",
            type = "text",
            typeModifier = -1,
            notNull = true,
            collation = CollationKind.Default,
        ),
        ColumnContract(
            name = "outcome",
            type = "text",
            typeModifier = -1,
            notNull = true,
            collation = CollationKind.Default,
        ),
        ColumnContract(
            name = "detail_json",
            type = "jsonb",
            typeModifier = -1,
            notNull = true,
            default = ColumnDefaultExpectation.ExactOneOf(setOf("'{}'::jsonb")),
            collation = CollationKind.None,
        ),
    ),
    constraints = listOf(
        singleColumnPrimaryKey(column = "audit_id", collation = CollationKind.None),
        CheckConstraint(
            name = "cloud_admin_audit_logs_outcome_check",
            searchPathScope = CheckDeparseScope.BUILTIN,
            definition = CheckDefinitionExpectation.ExactOneOf(
                setOf("CHECK ((outcome = ANY (ARRAY['succeeded'::text, 'accepted'::text, 'rejected'::text, 'failed'::text])))"),
            ),
        ),
    ),
    indexes = listOf(
        IndexContract(
            binding = IndexBinding.ByName("cloud_admin_audit_logs_occurred_idx"),
            keySlots = listOf(
                // PostgreSQL defaults DESC indexes to NULLS FIRST (indoption = 3).
                descNullsFirstSlot(ordinal = 1, column = "occurred_at", collation = CollationKind.None),
                descNullsFirstSlot(ordinal = 2, column = "audit_id", collation = CollationKind.None),
            ),
            includeColumns = emptyList(),
        ),
        IndexContract(
            binding = IndexBinding.ByName("cloud_admin_audit_logs_target_idx"),
            keySlots = listOf(
                ascNullsLastSlot(ordinal = 1, column = "target_type", collation = CollationKind.Default),
                ascNullsLastSlot(ordinal = 2, column = "target_id", collation = CollationKind.Default),
                descNullsFirstSlot(ordinal = 3, column = "occurred_at", collation = CollationKind.None),
            ),
            includeColumns = emptyList(),
        ),
    ),
)

private fun singleColumnPrimaryKey(
    column: String,
    collation: CollationKind,
): PrimaryKeyConstraint = PrimaryKeyConstraint(
    name = null,
    columns = listOf(column),
    backingIndex = IndexContract(
        binding = IndexBinding.ByConstraintOid,
        unique = true,
        primary = true,
        keySlots = listOf(
            ascNullsLastSlot(ordinal = 1, column = column, collation = collation),
        ),
        includeColumns = emptyList(),
    ),
)

private fun ascNullsLastSlot(
    ordinal: Int,
    column: String,
    collation: CollationKind,
): IndexKeySlotContract = IndexKeySlotContract(
    ordinal = ordinal,
    target = IndexKeyTarget.Column(column),
    order = IndexKeyOrder(descending = false, nullsFirst = false),
    collation = collation,
)

private fun descNullsFirstSlot(
    ordinal: Int,
    column: String,
    collation: CollationKind,
): IndexKeySlotContract = IndexKeySlotContract(
    ordinal = ordinal,
    target = IndexKeyTarget.Column(column),
    order = IndexKeyOrder(descending = true, nullsFirst = true),
    collation = collation,
)
