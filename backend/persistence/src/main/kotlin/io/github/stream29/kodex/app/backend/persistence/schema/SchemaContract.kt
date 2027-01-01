package io.github.stream29.kodex.app.backend.persistence.schema

/**
 * Structured mismatch reported when comparing a [CatalogProjection] against a [SchemaContract].
 */
internal data class SchemaDifference(
    val objectType: String,
    val objectName: String,
    val field: String,
    val expected: String,
    val actual: String,
)

/**
 * Hand-written structural contract types for PostgreSQL managed tables, columns, sequences,
 * constraints, and indexes.
 *
 * Scope notes:
 * - Reuses [CollationKind] and [IndexKeyOrder] from `CatalogProjection.kt`.
 * - Holds no per-table values, comparison logic, ACL/privilege rules, or code-object contracts
 *   (functions, triggers, views, and RLS policies live in `SchemaCodeContract`).
 * - Unnamed PK/UNIQUE backing indexes bind strictly through `pg_constraint.conindid`
 *   ([IndexBinding.ByConstraintOid]), never by `pg_class.relname`.
 */
internal data class SchemaContract(
    val tables: List<TableStructureContract>,
    val sequences: List<SequenceContract>,
    val retiredRelations: Set<String>,
) {
    init {
        require(tables.map(TableStructureContract::name).toSet().size == tables.size) {
            "Duplicate table names in SchemaContract."
        }
        require(sequences.map(SequenceContract::name).toSet().size == sequences.size) {
            "Duplicate sequence names in SchemaContract."
        }
    }
}

/** Expected structural layout of a managed table (columns are compared as an unordered set). */
internal data class TableStructureContract(
    val name: String,
    val kind: String = "r",
    val persistence: String = "p",
    val optional: Boolean = false,
    val forbidInheritance: Boolean = true,
    val columns: Set<ColumnContract>,
    val constraints: List<ConstraintContract>,
    val closedConstraintCounts: ConstraintTypeCounts? = null,
    val indexes: List<IndexContract>,
    val retiredColumns: Set<String> = emptySet(),
    val retiredConstraints: Set<String> = emptySet(),
    val retiredIndexes: Set<String> = emptySet(),
    /** Exact counts for specified contypes without closing the table to all other kinds. */
    val requiredConstraintCounts: Map<String, Int> = emptyMap(),
) {
    init {
        require(name.isNotBlank()) { "Table name must not be blank." }
        require(columns.isNotEmpty()) { "Table '$name' must declare at least one column." }
        val columnNames = columns.map(ColumnContract::name)
        require(columnNames.toSet().size == columns.size) {
            "Duplicate column names in table '$name'."
        }
        require(retiredColumns.none(String::isBlank)) {
            "Retired column names on table '$name' must not be blank."
        }
        val retiredOverlap = retiredColumns.intersect(columnNames.toSet())
        require(retiredOverlap.isEmpty()) {
            "Retired columns overlap active columns on table '$name': ${retiredOverlap.sorted()}."
        }
        require(indexes.all { it.binding is IndexBinding.ByName }) {
            "Standalone indexes on table '$name' must use IndexBinding.ByName; constraint backing indexes belong on the constraint."
        }
        val namedConstraints = constraints.mapNotNull(ConstraintContract::name)
        require(namedConstraints.toSet().size == namedConstraints.size) {
            "Duplicate named constraints on table '$name'."
        }
        val indexNames = indexes.map { (it.binding as IndexBinding.ByName).name }
        require(indexNames.toSet().size == indexNames.size) {
            "Duplicate standalone index names on table '$name'."
        }
    }
}

/** Expected column definition matching [CatalogColumn]. */
internal data class ColumnContract(
    val name: String,
    val typeSchema: String = "pg_catalog",
    val type: String,
    val typeModifier: Int? = null,
    val notNull: Boolean,
    val identity: String = "",
    val generated: String = "",
    val inheritanceCount: Int = 0,
    val default: ColumnDefaultExpectation = ColumnDefaultExpectation.None,
    val collation: CollationKind,
) {
    init {
        require(name.isNotBlank()) { "Column name must not be blank." }
        require(typeSchema.isNotBlank()) { "Column '$name' typeSchema must not be blank." }
        require(type.isNotBlank()) { "Column '$name' type must not be blank." }
        require(inheritanceCount >= 0) { "Column '$name' inheritanceCount must be non-negative." }
    }
}

/**
 * Expected column `DEFAULT` deparsed under `pg_catalog, pg_temp`.
 */
internal sealed interface ColumnDefaultExpectation {
    data object None : ColumnDefaultExpectation

    data class ExactOneOf(val expressions: Set<String>) : ColumnDefaultExpectation {
        init {
            require(expressions.isNotEmpty()) { "ExactOneOf expressions must not be empty." }
        }
    }

    /** Marker for defaults awaiting PG17 deparse observation; never silently weakens matching. */
    data class PendingObservation(val reason: String) : ColumnDefaultExpectation {
        init {
            require(reason.isNotBlank()) { "PendingObservation reason must not be blank." }
        }
    }
}

/**
 * Expected sequence metadata matching [CatalogSequence].
 *
 * Set [ownerMatchesRelation] to assert `seq.ownerOid == relations[ownerMatchesRelation].ownerOid`
 * when ownership parity is required.
 */
internal data class SequenceContract(
    val name: String,
    val typeSchema: String = "pg_catalog",
    val typeName: String = "int8",
    val cycle: Boolean = false,
    val ownerMatchesRelation: String? = null,
) {
    init {
        require(name.isNotBlank()) { "Sequence name must not be blank." }
        require(typeName.isNotBlank()) { "Sequence '$name' typeName must not be blank." }
    }
}

/** Exact `pg_constraint.contype` counts for closed tables (e.g. `email_challenges`, `email_send_limits`). */
internal data class ConstraintTypeCounts(
    val check: Int,
    val primaryKey: Int,
    val unique: Int,
    val foreignKey: Int,
    val exclusion: Int,
    val trigger: Int = 0,
) {
    init {
        require(
            check >= 0 && primaryKey >= 0 && unique >= 0 &&
                foreignKey >= 0 && exclusion >= 0 && trigger >= 0,
        ) { "Constraint type counts must be non-negative." }
    }
}

/**
 * Naming and binding contract for a table constraint matching [CatalogConstraint].
 *
 * When [name] is `null`, the constraint is matched uniquely by structure rather than `conname`
 * (required for unnamed historical constraints and renamed tables such as
 * `user_web_push_subscriptions`). When [name] is non-null, `conname` must match verbatim.
 *
 * When the owning table sets `forbidInheritance = true`, matching also requires `parentOid == 0L`.
 */
internal sealed interface ConstraintContract {
    val name: String?
    val validated: Boolean
    val deferrable: Boolean
    val initiallyDeferred: Boolean
    val noInherit: Boolean
}

internal data class PrimaryKeyConstraint(
    override val name: String?,
    val columns: List<String>,
    val backingIndex: IndexContract,
    override val validated: Boolean = true,
    override val deferrable: Boolean = false,
    override val initiallyDeferred: Boolean = false,
    override val noInherit: Boolean = true,
) : ConstraintContract {
    init {
        require(name == null || name.isNotBlank()) { "Constraint name must be null or non-blank." }
        require(columns.isNotEmpty()) { "Primary key must declare at least one column." }
        require(backingIndex.binding == IndexBinding.ByConstraintOid) {
            "Primary key backing index must bind via pg_constraint.conindid."
        }
        require(backingIndex.primary && backingIndex.unique && !backingIndex.exclusion) {
            "Primary key backing index must have primary=true, unique=true, exclusion=false."
        }
    }
}

internal data class UniqueConstraint(
    override val name: String?,
    val columns: List<String>,
    val backingIndex: IndexContract,
    override val validated: Boolean = true,
    override val deferrable: Boolean = false,
    override val initiallyDeferred: Boolean = false,
    override val noInherit: Boolean = true,
) : ConstraintContract {
    init {
        require(name == null || name.isNotBlank()) { "Constraint name must be null or non-blank." }
        require(columns.isNotEmpty()) { "Unique constraint must declare at least one column." }
        require(backingIndex.binding == IndexBinding.ByConstraintOid) {
            "Unique constraint backing index must bind via pg_constraint.conindid."
        }
        require(!backingIndex.primary && backingIndex.unique && !backingIndex.exclusion) {
            "Unique constraint backing index must have primary=false, unique=true, exclusion=false."
        }
    }
}

/** PostgreSQL `pg_constraint.confdeltype` / `confupdtype` codes. */
internal enum class ForeignKeyAction(val code: String) {
    NoAction("a"),
    Restrict("r"),
    Cascade("c"),
    SetNull("n"),
    SetDefault("d"),
}

/** PostgreSQL `pg_constraint.confmatchtype` codes. */
internal enum class ForeignKeyMatchType(val code: String) {
    Full("f"),
    Partial("p"),
    Simple("s"),
}

internal data class ForeignKeyConstraint(
    override val name: String?,
    val columns: List<String>,
    val referencedTable: String,
    val referencedColumns: List<String>,
    val deleteAction: ForeignKeyAction,
    val updateAction: ForeignKeyAction = ForeignKeyAction.NoAction,
    val matchType: ForeignKeyMatchType = ForeignKeyMatchType.Simple,
    val deleteSetColumns: List<String>? = null,
    val requireSameColumnTypeAndCollation: Boolean = false,
    val allowedInternalTriggerStates: Set<String> = setOf("O", "A"),
    override val validated: Boolean = true,
    override val deferrable: Boolean = false,
    override val initiallyDeferred: Boolean = false,
    override val noInherit: Boolean = true,
) : ConstraintContract {
    init {
        require(name == null || name.isNotBlank()) { "Constraint name must be null or non-blank." }
        require(columns.isNotEmpty()) { "Foreign key must declare at least one local column." }
        require(referencedTable.isNotBlank()) { "Foreign key referencedTable must not be blank." }
        require(columns.size == referencedColumns.size) {
            "Foreign key local and referenced column counts must match."
        }
        require(allowedInternalTriggerStates.isNotEmpty()) {
            "Foreign key allowedInternalTriggerStates must not be empty."
        }
    }
}

/**
 * Selects which deparsed `pg_get_constraintdef(oid, false)` snapshot a CHECK constraint reads from:
 * - [BUILTIN]: `CatalogConstraint.catalogCheckDefinition` (`search_path = pg_catalog, pg_temp`).
 * - [TARGET_SCHEMA]: `CatalogProjection.schemaCheckDefinitions[oid]`
 *   (`search_path = <quoted_target_schema>, pg_catalog, pg_temp`).
 */
internal enum class CheckDeparseScope {
    BUILTIN,
    TARGET_SCHEMA,
}

/** Exact `pg_get_constraintdef(oid, false)` expectations for a CHECK constraint. */
internal sealed interface CheckDefinitionExpectation {
    data class ExactOneOf(val definitions: Set<String>) : CheckDefinitionExpectation {
        init {
            require(definitions.isNotEmpty()) { "ExactOneOf definitions must not be empty." }
        }
    }

    /** Marker for CHECK texts awaiting PG17 deparse observation; never silently weakens matching. */
    data class PendingObservation(val reason: String) : CheckDefinitionExpectation {
        init {
            require(reason.isNotBlank()) { "PendingObservation reason must not be blank." }
        }
    }
}

internal data class CheckConstraint(
    override val name: String?,
    val searchPathScope: CheckDeparseScope,
    val definition: CheckDefinitionExpectation,
    override val validated: Boolean = true,
    override val deferrable: Boolean = false,
    override val initiallyDeferred: Boolean = false,
    override val noInherit: Boolean = false,
) : ConstraintContract {
    init {
        require(name == null || name.isNotBlank()) { "Constraint name must be null or non-blank." }
    }
}

/** How an expected index is bound to a projected [CatalogIndex]. */
internal sealed interface IndexBinding {
    /** Match strictly by explicit `pg_class.relname`. */
    data class ByName(val name: String) : IndexBinding {
        init {
            require(name.isNotBlank()) { "Index name must not be blank." }
        }
    }

    /** Match strictly via `pg_constraint.conindid`, never by `pg_class.relname`. */
    data object ByConstraintOid : IndexBinding
}

/**
 * Expected index definition matching [CatalogIndex].
 *
 * [keySlots] align 1-based ordinals `1..indnkeyatts` against `indoption`, `indcollation`,
 * and `indclass`; [includeColumns] align 1-based ordinals `(indnkeyatts + 1)..indnatts`.
 */
internal data class IndexContract(
    val binding: IndexBinding,
    val method: String = "btree",
    val unique: Boolean = false,
    val primary: Boolean = false,
    val exclusion: Boolean = false,
    val immediate: Boolean = true,
    val nullsNotDistinct: Boolean = false,
    val valid: Boolean = true,
    val ready: Boolean = true,
    val live: Boolean = true,
    val keySlots: List<IndexKeySlotContract>,
    val includeColumns: List<IndexIncludeContract> = emptyList(),
    val predicate: IndexPredicateExpectation = IndexPredicateExpectation.None,
    /** Additional name check after binding by conindid, never a substitute for OID binding. */
    val requiredName: String? = null,
) {
    init {
        require(method.isNotBlank()) { "Index method must not be blank." }
        require(keySlots.isNotEmpty()) { "Index must declare at least one key slot." }
        require(keySlots.map(IndexKeySlotContract::ordinal) == (1..keySlots.size).toList()) {
            "Index keySlots ordinals must be strictly 1..${keySlots.size}."
        }
        val expectedIncludeOrdinals = ((keySlots.size + 1)..(keySlots.size + includeColumns.size)).toList()
        require(includeColumns.map(IndexIncludeContract::ordinal) == expectedIncludeOrdinals) {
            "Index includeColumns ordinals must be strictly $expectedIncludeOrdinals."
        }
    }
}

/** Expected 1-based index key slot (`1..indnkeyatts`) matching [CatalogIndexKey]. */
internal data class IndexKeySlotContract(
    val ordinal: Int,
    val target: IndexKeyTarget,
    val order: IndexKeyOrder = IndexKeyOrder(descending = false, nullsFirst = false),
    val collation: CollationKind,
    val opclass: OpclassExpectation = OpclassExpectation(),
    val requiredOption: Int? = null,
) {
    init {
        require(ordinal >= 1) { "Index key slot ordinal must be >= 1." }
    }
}

/** Whether an index key slot targets a table column (`attnum > 0`) or an expression (`attnum == 0`). */
internal sealed interface IndexKeyTarget {
    data class Column(val name: String) : IndexKeyTarget {
        init {
            require(name.isNotBlank()) { "Index key column name must not be blank." }
        }
    }

    /** Matches `pg_get_indexdef(indexrelid, ord::integer, false)` deparsed under `pg_catalog, pg_temp`. */
    data class Expression(val allowedDefinitions: Set<String>) : IndexKeyTarget {
        init {
            require(allowedDefinitions.isNotEmpty()) { "Expression allowedDefinitions must not be empty." }
        }
    }

    /** Marker for expression keys awaiting PG17 deparse observation; never silently weakens matching. */
    data class PendingExpressionObservation(val reason: String) : IndexKeyTarget {
        init {
            require(reason.isNotBlank()) { "PendingExpressionObservation reason must not be blank." }
        }
    }
}

/**
 * Expected `pg_opclass` invariants for an index key slot matching [CatalogOpclass].
 * Compatible input checking accommodates polymorphic and array column types rather than
 * assuming `opcintype == atttypid`.
 */
internal data class OpclassExpectation(
    val schema: String = "pg_catalog",
    val requireMatchesIndexMethod: Boolean = true,
    val requireDefault: Boolean = true,
    val requireCompatibleInputType: Boolean = true,
    val expectedName: String? = null,
    val requireExactInputType: Boolean = false,
) {
    init {
        require(schema.isNotBlank()) { "Opclass schema must not be blank." }
        require(expectedName == null || expectedName.isNotBlank()) {
            "Opclass expectedName must be null or non-blank."
        }
    }
}

/** Expected 1-based `INCLUDE` column slot (`(indnkeyatts + 1)..indnatts`) matching [CatalogIndexInclude]. */
internal data class IndexIncludeContract(
    val ordinal: Int,
    val column: String,
) {
    init {
        require(ordinal >= 1) { "Index INCLUDE ordinal must be >= 1." }
        require(column.isNotBlank()) { "Index INCLUDE column name must not be blank." }
    }
}

/** Expected partial-index predicate deparsed under `pg_catalog, pg_temp`. */
internal sealed interface IndexPredicateExpectation {
    data object None : IndexPredicateExpectation

    data class ExactOneOf(val predicates: Set<String>) : IndexPredicateExpectation {
        init {
            require(predicates.isNotEmpty()) { "ExactOneOf predicates must not be empty." }
        }
    }

    /** Marker for predicates awaiting PG17 deparse observation; never silently weakens matching. */
    data class PendingObservation(val reason: String) : IndexPredicateExpectation {
        init {
            require(reason.isNotBlank()) { "PendingObservation reason must not be blank." }
        }
    }
}
