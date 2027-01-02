package io.github.stream29.kodex.app.backend.persistence.schema

import io.github.stream29.kodex.auth.ProjectionChangePositionCheckDef

/**
 * Hand-written structural contracts for the two private bounded projection journal tables
 * (`projection_lane`, `projection_change`) introduced by R5 §2.1 / M4 and decoupled from
 * concrete schema version coordinates per DBXYZ §3.
 *
 * Scope and honesty boundaries:
 * - Covers table attributes, columns, keys, closed constraint counts (`c/p/u/f/x/t`), named
 *   PK/FK/CHECK constraints, PK backing indexes (`ByConstraintOid` + exact `requiredName`), and
 *   standalone indexes (`ByName` with exact opclass, collation, and `indoption = 0`).
 * - Excludes initialization trigger functions (`init_tenant_projection_lane`,
 *   `init_user_projection_lanes`), triggers (`tenants_init_projection_lane`,
 *   `users_init_projection_lanes`), RLS/policy metadata (`SchemaCodeContract`), ACL/privilege
 *   rules (`SchemaReaderPrivileges` / `SchemaWriterPrivileges`), and startup wiring.
 * - Authored manually against `kodex-fresh-projection.sql` (`#11591:2887`) and PostgreSQL 17
 *   built-in `pg_catalog, pg_temp` deparse rules without parsing DDL or introducing
 *   `PendingObservation` / exemptions.
 * - Legacy projection tables `catalog_owner_revision` and `subagent_directory` are retired
 *   under R5 M4 and must never appear here or as FK targets; `projection_change` intentionally
 *   closes `foreignKey = 1` (solely `projection_change_lane_fkey` -> `projection_lane`) so no
 *   FK to `agents` or `schedules` can erase removal records on entity delete.
 */
private val ProjectionAscNullsLast: IndexKeyOrder = IndexKeyOrder(descending = false, nullsFirst = false)
private val ProjectionTextOps: OpclassExpectation = OpclassExpectation(
    expectedName = "text_ops",
    requireExactInputType = true,
)
private val ProjectionInt2Ops: OpclassExpectation = OpclassExpectation(
    expectedName = "int2_ops",
    requireExactInputType = true,
)
private val ProjectionInt8Ops: OpclassExpectation = OpclassExpectation(
    expectedName = "int8_ops",
    requireExactInputType = true,
)

internal val projectionTableContracts: List<TableStructureContract> = listOf(
    projectionLaneTableContract(),
    projectionChangeTableContract(),
)

internal fun projectionLaneTableContract(): TableStructureContract = TableStructureContract(
    name = "projection_lane",
    kind = "r",
    persistence = "p",
    optional = false,
    forbidInheritance = true,
    columns = setOf(
        projectionColumn(
            name = "scope",
            type = "text",
            notNull = true,
            collation = CollationKind.C,
        ),
        projectionColumn(
            name = "lane",
            type = "int2",
            notNull = true,
            collation = CollationKind.None,
        ),
        projectionColumn(
            name = "scope_kind",
            type = "text",
            notNull = true,
            collation = CollationKind.Default,
        ),
        projectionColumn(
            name = "tenant_id",
            type = "text",
            notNull = true,
            collation = CollationKind.Default,
        ),
        projectionColumn(
            name = "owner_user_id",
            type = "text",
            notNull = false,
            collation = CollationKind.Default,
        ),
        projectionColumn(
            name = "tail",
            type = "int8",
            notNull = true,
            default = ColumnDefaultExpectation.ExactOneOf(setOf("0")),
            collation = CollationKind.None,
        ),
        projectionColumn(
            name = "retained_from",
            type = "int8",
            notNull = true,
            default = ColumnDefaultExpectation.ExactOneOf(setOf("0")),
            collation = CollationKind.None,
        ),
    ),
    constraints = listOf(
        PrimaryKeyConstraint(
            name = "projection_lane_pkey",
            columns = listOf("scope", "lane"),
            backingIndex = projectionPrimaryBackingIndex(
                requiredName = "projection_lane_pkey",
                keySlots = listOf(
                    projectionKeySlot(
                        ordinal = 1,
                        column = "scope",
                        collation = CollationKind.C,
                        opclass = ProjectionTextOps,
                    ),
                    projectionKeySlot(
                        ordinal = 2,
                        column = "lane",
                        collation = CollationKind.None,
                        opclass = ProjectionInt2Ops,
                    ),
                ),
            ),
        ),
        ForeignKeyConstraint(
            name = "projection_lane_tenant_fkey",
            columns = listOf("tenant_id"),
            referencedTable = "tenants",
            referencedColumns = listOf("tenant_id"),
            deleteAction = ForeignKeyAction.Cascade,
            updateAction = ForeignKeyAction.NoAction,
            matchType = ForeignKeyMatchType.Simple,
            deleteSetColumns = null,
            requireSameColumnTypeAndCollation = true,
        ),
        ForeignKeyConstraint(
            name = "projection_lane_owner_fkey",
            columns = listOf("owner_user_id", "tenant_id"),
            referencedTable = "users",
            referencedColumns = listOf("user_id", "tenant_id"),
            deleteAction = ForeignKeyAction.Cascade,
            updateAction = ForeignKeyAction.NoAction,
            matchType = ForeignKeyMatchType.Simple,
            deleteSetColumns = null,
            requireSameColumnTypeAndCollation = true,
        ),
        projectionBuiltinCheck(
            name = "projection_lane_scope_kind_check",
            definition = "CHECK ((scope_kind = ANY (ARRAY['personal'::text, 'tenant_resource'::text])))",
        ),
        projectionBuiltinCheck(
            name = "projection_lane_scope_shape_check",
            definition = "CHECK ((((scope_kind = 'personal'::text) AND (owner_user_id IS NOT NULL) " +
                "AND (scope = (((('personal:'::text || tenant_id) || ':'::text) || owner_user_id) COLLATE \"C\")) " +
                "AND ((lane >= 0) AND (lane <= 7))) " +
                "OR ((scope_kind = 'tenant_resource'::text) AND (owner_user_id IS NULL) " +
                "AND (scope = (('tenant_resource:'::text || tenant_id) COLLATE \"C\")) " +
                "AND (lane = 0))))",
        ),
        projectionBuiltinCheck(
            name = "projection_lane_bounds_check",
            definition = "CHECK (((retained_from >= 0) AND (tail >= retained_from)))",
        ),
    ),
    closedConstraintCounts = ConstraintTypeCounts(
        check = 3,
        primaryKey = 1,
        unique = 0,
        foreignKey = 2,
        exclusion = 0,
        trigger = 0,
    ),
    indexes = listOf(
        IndexContract(
            binding = IndexBinding.ByName("idx_projection_lane_tenant_owner"),
            method = "btree",
            unique = false,
            primary = false,
            exclusion = false,
            immediate = true,
            nullsNotDistinct = false,
            valid = true,
            ready = true,
            live = true,
            keySlots = listOf(
                projectionKeySlot(
                    ordinal = 1,
                    column = "tenant_id",
                    collation = CollationKind.Default,
                    opclass = ProjectionTextOps,
                ),
                projectionKeySlot(
                    ordinal = 2,
                    column = "owner_user_id",
                    collation = CollationKind.Default,
                    opclass = ProjectionTextOps,
                ),
            ),
            includeColumns = emptyList(),
            predicate = IndexPredicateExpectation.None,
        ),
    ),
    retiredConstraints = emptySet(),
    retiredIndexes = emptySet(),
)

internal fun projectionChangeTableContract(): TableStructureContract = TableStructureContract(
    name = "projection_change",
    kind = "r",
    persistence = "p",
    optional = false,
    forbidInheritance = true,
    columns = setOf(
        projectionColumn(
            name = "scope",
            type = "text",
            notNull = true,
            collation = CollationKind.C,
        ),
        projectionColumn(
            name = "lane",
            type = "int2",
            notNull = true,
            collation = CollationKind.None,
        ),
        projectionColumn(
            name = "position",
            type = "int8",
            notNull = true,
            collation = CollationKind.None,
        ),
        projectionColumn(
            name = "change_set",
            type = "text",
            notNull = true,
            collation = CollationKind.Default,
        ),
        projectionColumn(
            name = "committed_at",
            type = "timestamptz",
            notNull = true,
            default = ColumnDefaultExpectation.ExactOneOf(setOf("now()")),
            collation = CollationKind.None,
        ),
    ),
    constraints = listOf(
        PrimaryKeyConstraint(
            name = "projection_change_pkey",
            columns = listOf("scope", "lane", "position"),
            backingIndex = projectionPrimaryBackingIndex(
                requiredName = "projection_change_pkey",
                keySlots = listOf(
                    projectionKeySlot(
                        ordinal = 1,
                        column = "scope",
                        collation = CollationKind.C,
                        opclass = ProjectionTextOps,
                    ),
                    projectionKeySlot(
                        ordinal = 2,
                        column = "lane",
                        collation = CollationKind.None,
                        opclass = ProjectionInt2Ops,
                    ),
                    projectionKeySlot(
                        ordinal = 3,
                        column = "position",
                        collation = CollationKind.None,
                        opclass = ProjectionInt8Ops,
                    ),
                ),
            ),
        ),
        ForeignKeyConstraint(
            name = "projection_change_lane_fkey",
            columns = listOf("scope", "lane"),
            referencedTable = "projection_lane",
            referencedColumns = listOf("scope", "lane"),
            deleteAction = ForeignKeyAction.Cascade,
            updateAction = ForeignKeyAction.NoAction,
            matchType = ForeignKeyMatchType.Simple,
            deleteSetColumns = null,
            requireSameColumnTypeAndCollation = true,
        ),
        projectionBuiltinCheck(
            name = "projection_change_position_check",
            definition = ProjectionChangePositionCheckDef,
        ),
        projectionBuiltinCheck(
            name = "projection_change_change_set_size_check",
            definition = "CHECK (((octet_length(change_set) >= 1) AND (octet_length(change_set) <= 16384)))",
        ),
    ),
    closedConstraintCounts = ConstraintTypeCounts(
        check = 2,
        primaryKey = 1,
        unique = 0,
        foreignKey = 1,
        exclusion = 0,
        trigger = 0,
    ),
    indexes = emptyList(),
    retiredConstraints = emptySet(),
    retiredIndexes = emptySet(),
)

private fun projectionColumn(
    name: String,
    type: String,
    notNull: Boolean,
    collation: CollationKind,
    default: ColumnDefaultExpectation = ColumnDefaultExpectation.None,
): ColumnContract = ColumnContract(
    name = name,
    type = type,
    typeModifier = -1,
    notNull = notNull,
    default = default,
    collation = collation,
)

private fun projectionKeySlot(
    ordinal: Int,
    column: String,
    collation: CollationKind,
    opclass: OpclassExpectation,
): IndexKeySlotContract = IndexKeySlotContract(
    ordinal = ordinal,
    target = IndexKeyTarget.Column(column),
    order = ProjectionAscNullsLast,
    collation = collation,
    opclass = opclass,
    requiredOption = 0,
)

private fun projectionPrimaryBackingIndex(
    requiredName: String,
    keySlots: List<IndexKeySlotContract>,
): IndexContract = IndexContract(
    binding = IndexBinding.ByConstraintOid,
    method = "btree",
    unique = true,
    primary = true,
    exclusion = false,
    immediate = true,
    nullsNotDistinct = false,
    valid = true,
    ready = true,
    live = true,
    keySlots = keySlots,
    includeColumns = emptyList(),
    predicate = IndexPredicateExpectation.None,
    requiredName = requiredName,
)

private fun projectionBuiltinCheck(
    name: String,
    definition: String,
): CheckConstraint = CheckConstraint(
    name = name,
    searchPathScope = CheckDeparseScope.BUILTIN,
    definition = CheckDefinitionExpectation.ExactOneOf(setOf(definition)),
    validated = true,
    deferrable = false,
    initiallyDeferred = false,
    noInherit = false,
)
