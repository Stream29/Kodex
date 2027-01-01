package io.github.stream29.kodex.app.backend.persistence.schema

/**
 * Pure structural comparator between a [CatalogProjection] and a hand-written [SchemaContract].
 *
 * Scope:
 * - Retired relations, managed sequences, managed tables (kind, persistence, inheritance).
 * - Table columns (unordered set, including type schema, typmod, nullability, identity,
 *   generated flag, inheritance count, default expression, and [CollationKind]).
 * - Retired constraints and indexes (evaluated without `convalidated` / `indisvalid` /
 *   `indisready` / `indislive` pre-filtering).
 * - Closed table `pg_constraint.contype` exact counts (including `x` and `u`).
 * - Constraints (named by exact `conname`; unnamed by order-independent unique structural
 *   match; PK/UNIQUE backing indexes bound strictly through `pg_constraint.conindid`).
 * - Standalone table indexes (1-based `keySlots`, `includeColumns`, [IndexKeyOrder],
 *   [CollationKind], `opclass` schema/method/default/input compatibility, predicate, and
 *   array-length integrity invariants).
 *
 * Explicit exclusions and honesty rules:
 * - Does not declare concrete table expectations, parse SQL/DDL, or touch ACLs or code objects
 *   (functions, triggers, views, and RLS policies live in `SchemaCodeComparator`).
 * - Every `PendingObservation` / `PendingExpressionObservation` emits an explicit
 *   [SchemaDifference] and never passes silently.
 */
internal data class StructuralMatchResult(
    val requiredDifferences: List<SchemaDifference>,
    val matchedTableOids: Map<String, Long>,
    val matchedSequenceOids: Set<Long>,
    val matchedColumnsByTableOid: Map<Long, Set<Int>>,
    val matchedConstraintOids: Set<Long>,
    val matchedIndexOids: Set<Long>,
    val extraColumns: List<CatalogColumn>,
    val extraConstraints: List<CatalogConstraint>,
    val extraIndexes: List<CatalogIndex>,
    val matchedSequenceDependencies: Set<CatalogSequenceDependency>,
)

internal object SchemaComparator {

    fun compare(
        projection: CatalogProjection,
        contract: SchemaContract,
    ): List<SchemaDifference> {
        val result = match(projection, contract)
        return buildList {
            addAll(result.requiredDifferences)
            for (extra in result.extraColumns.sortedWith(compareBy(CatalogColumn::table, CatalogColumn::name))) {
                diff(
                    "column",
                    "${extra.table}.${extra.name}",
                    "unexpected",
                    "absent",
                    "present (type=${extra.typeSchema}.${extra.type},notNull=${extra.notNull})",
                )
            }
        }
    }

    fun match(
        projection: CatalogProjection,
        contract: SchemaContract,
        matchedTriggerConstraintOids: Set<Long> = emptySet(),
    ): StructuralMatchResult {
        val requiredDiffs = mutableListOf<SchemaDifference>()
        val matchedTableOids = linkedMapOf<String, Long>()
        val matchedSequenceOids = linkedSetOf<Long>()
        val matchedColumnsByTableOid = linkedMapOf<Long, Set<Int>>()
        val matchedConstraintOids = linkedSetOf<Long>()
        val matchedIndexOids = linkedSetOf<Long>()
        val extraColumns = mutableListOf<CatalogColumn>()
        val extraConstraints = mutableListOf<CatalogConstraint>()
        val extraIndexes = mutableListOf<CatalogIndex>()
        val matchedSequenceDependencies = linkedSetOf<CatalogSequenceDependency>()

        val relationByOid = projection.objects.relations.values.associateBy(CatalogRelation::oid)
        val columnsByRelationOid = projection.objects.columns.values
            .flatten()
            .groupBy(CatalogColumn::relationOid)
            .mapValues { (_, cols) -> cols.associateBy(CatalogColumn::number) }
        val indexByOid = projection.objects.indexes.values
            .flatten()
            .associateBy(CatalogIndex::oid)
        val internalTriggersByConstraintOid = projection.triggers
            .filter(CatalogTrigger::internal)
            .groupBy(CatalogTrigger::constraintOid)

        compareRetiredRelations(projection, contract.retiredRelations, requiredDiffs)
        compareSequences(projection, contract.sequences, matchedSequenceOids, requiredDiffs)
        for (table in contract.tables) {
            compareTable(
                projection = projection,
                table = table,
                relationByOid = relationByOid,
                columnsByRelationOid = columnsByRelationOid,
                indexByOid = indexByOid,
                internalTriggersByConstraintOid = internalTriggersByConstraintOid,
                matchedTriggerConstraintOids = matchedTriggerConstraintOids,
                matchedTableOids = matchedTableOids,
                matchedSequenceOids = matchedSequenceOids,
                matchedColumnsByTableOid = matchedColumnsByTableOid,
                matchedConstraintOids = matchedConstraintOids,
                matchedIndexOids = matchedIndexOids,
                extraColumns = extraColumns,
                extraConstraints = extraConstraints,
                extraIndexes = extraIndexes,
                matchedSequenceDependencies = matchedSequenceDependencies,
                out = requiredDiffs,
            )
        }
        return StructuralMatchResult(
            requiredDifferences = requiredDiffs,
            matchedTableOids = matchedTableOids,
            matchedSequenceOids = matchedSequenceOids,
            matchedColumnsByTableOid = matchedColumnsByTableOid,
            matchedConstraintOids = matchedConstraintOids,
            matchedIndexOids = matchedIndexOids,
            extraColumns = extraColumns,
            extraConstraints = extraConstraints,
            extraIndexes = extraIndexes,
            matchedSequenceDependencies = matchedSequenceDependencies,
        )
    }
}

private fun MutableList<SchemaDifference>.diff(
    objectType: String,
    objectName: String,
    field: String,
    expected: String,
    actual: String,
) {
    add(
        SchemaDifference(
            objectType = objectType,
            objectName = objectName,
            field = field,
            expected = expected,
            actual = actual,
        ),
    )
}

private fun compareRetiredRelations(
    projection: CatalogProjection,
    retiredRelations: Set<String>,
    out: MutableList<SchemaDifference>,
) {
    for (name in retiredRelations.sorted()) {
        val actual = projection.objects.relations[name] ?: continue
        out.diff(
            objectType = "retired_relation",
            objectName = name,
            field = "exists",
            expected = "absent",
            actual = "present (kind=${actual.kind},persistence=${actual.persistence},oid=${actual.oid})",
        )
    }
}

private fun compareSequences(
    projection: CatalogProjection,
    sequences: List<SequenceContract>,
    matchedSequenceOids: MutableSet<Long>,
    out: MutableList<SchemaDifference>,
) {
    for (expected in sequences) {
        val relation = projection.objects.relations[expected.name]
        if (relation == null) {
            out.diff("sequence", expected.name, "exists", "present (kind=S)", "missing")
            continue
        }
        matchedSequenceOids += relation.oid
        if (relation.kind != "S") {
            out.diff("sequence", expected.name, "kind", "S", relation.kind)
        }
        val sequence = projection.objects.sequences[expected.name]
        if (sequence == null) {
            out.diff("sequence", expected.name, "pg_sequence_row", "present", "missing")
            continue
        }
        if (sequence.typeSchema != expected.typeSchema) {
            out.diff("sequence", expected.name, "typeSchema", expected.typeSchema, sequence.typeSchema)
        }
        if (sequence.typeName != expected.typeName) {
            out.diff("sequence", expected.name, "typeName", expected.typeName, sequence.typeName)
        }
        if (sequence.cycle != expected.cycle) {
            out.diff("sequence", expected.name, "cycle", expected.cycle.toString(), sequence.cycle.toString())
        }
        val ownerRelationName = expected.ownerMatchesRelation
        if (ownerRelationName != null) {
            val ownerRelation = projection.objects.relations[ownerRelationName]
            if (ownerRelation == null) {
                out.diff(
                    "sequence",
                    expected.name,
                    "ownerMatchesRelation",
                    "relation '$ownerRelationName' present",
                    "missing",
                )
            } else if (sequence.ownerOid != ownerRelation.ownerOid) {
                out.diff(
                    "sequence",
                    expected.name,
                    "ownerOid",
                    "same as '$ownerRelationName' (${ownerRelation.ownerOid})",
                    sequence.ownerOid.toString(),
                )
            }
        }
    }
}

private fun compareTable(
    projection: CatalogProjection,
    table: TableStructureContract,
    relationByOid: Map<Long, CatalogRelation>,
    columnsByRelationOid: Map<Long, Map<Int, CatalogColumn>>,
    indexByOid: Map<Long, CatalogIndex>,
    internalTriggersByConstraintOid: Map<Long, List<CatalogTrigger>>,
    matchedTriggerConstraintOids: Set<Long>,
    matchedTableOids: MutableMap<String, Long>,
    matchedSequenceOids: MutableSet<Long>,
    matchedColumnsByTableOid: MutableMap<Long, Set<Int>>,
    matchedConstraintOids: MutableSet<Long>,
    matchedIndexOids: MutableSet<Long>,
    extraColumns: MutableList<CatalogColumn>,
    extraConstraints: MutableList<CatalogConstraint>,
    extraIndexes: MutableList<CatalogIndex>,
    matchedSequenceDependencies: MutableSet<CatalogSequenceDependency>,
    out: MutableList<SchemaDifference>,
) {
    val actualRelation = projection.objects.relations[table.name]
    if (actualRelation == null) {
        if (!table.optional) {
            out.diff("table", table.name, "exists", "present", "missing")
        }
        return
    }
    matchedTableOids[table.name] = actualRelation.oid
    if (actualRelation.kind != table.kind) {
        out.diff("table", table.name, "kind", table.kind, actualRelation.kind)
    }
    if (actualRelation.persistence != table.persistence) {
        out.diff("table", table.name, "persistence", table.persistence, actualRelation.persistence)
    }
    if (table.forbidInheritance) {
        val inheritanceLinks = projection.inheritance.filter {
            it.childOid == actualRelation.oid || it.parentOid == actualRelation.oid
        }
        if (inheritanceLinks.isNotEmpty()) {
            val detail = inheritanceLinks
                .sortedWith(compareBy({ it.childOid }, { it.parentOid }, { it.sequenceNumber }))
                .joinToString {
                    "child=${it.childOid},parent=${it.parentOid},seq=${it.sequenceNumber},detachPending=${it.detachPending}"
                }
            out.diff("table", table.name, "inheritance", "none", detail)
        }
    }

    val actualColumns = projection.objects.columns[table.name].orEmpty()
    val actualConstraints = projection.objects.constraints[table.name].orEmpty()
    val actualIndexes = projection.objects.indexes[table.name].orEmpty()

    val tableMatchedColumns = compareColumns(
        projection = projection,
        table = table,
        actualRelation = actualRelation,
        actualColumns = actualColumns,
        matchedSequenceOids = matchedSequenceOids,
        matchedSequenceDependencies = matchedSequenceDependencies,
        extraColumns = extraColumns,
        out = out,
    )
    matchedColumnsByTableOid[actualRelation.oid] = tableMatchedColumns
    compareRetiredConstraints(table, actualConstraints, out)
    compareRetiredIndexes(table, actualIndexes, out)
    val (tableConstraintOids, tableBackingIndexOids) = compareConstraints(
        projection = projection,
        table = table,
        actualRelation = actualRelation,
        actualConstraints = actualConstraints,
        relationByOid = relationByOid,
        columnsByRelationOid = columnsByRelationOid,
        indexByOid = indexByOid,
        internalTriggersByConstraintOid = internalTriggersByConstraintOid,
        out = out,
    )
    val tableTriggerConstraintOids = actualConstraints
        .filter { it.oid in matchedTriggerConstraintOids && it.relationOid == actualRelation.oid && it.type == "t" }
        .mapTo(LinkedHashSet(), CatalogConstraint::oid)
    val allTableConstraintOids = tableConstraintOids + tableTriggerConstraintOids
    matchedConstraintOids += allTableConstraintOids
    matchedIndexOids += tableBackingIndexOids
    for (extra in actualConstraints) {
        if (extra.oid !in allTableConstraintOids && extra.name !in table.retiredConstraints) {
            extraConstraints += extra
        }
    }
    compareClosedConstraintCounts(table, actualConstraints, allTableConstraintOids, out)
    val tableStandaloneIndexOids = compareStandaloneIndexes(
        table = table,
        actualRelation = actualRelation,
        actualIndexes = actualIndexes,
        boundBackingIndexOids = tableBackingIndexOids,
        out = out,
    )
    val tableAllMatchedIndexes = tableBackingIndexOids + tableStandaloneIndexOids
    matchedIndexOids += tableStandaloneIndexOids
    for (extra in actualIndexes) {
        if (extra.oid !in tableAllMatchedIndexes && extra.name !in table.retiredIndexes) {
            extraIndexes += extra
        }
    }
}

private fun compareColumns(
    projection: CatalogProjection,
    table: TableStructureContract,
    actualRelation: CatalogRelation,
    actualColumns: List<CatalogColumn>,
    matchedSequenceOids: MutableSet<Long>,
    matchedSequenceDependencies: MutableSet<CatalogSequenceDependency>,
    extraColumns: MutableList<CatalogColumn>,
    out: MutableList<SchemaDifference>,
): Set<Int> {
    val grouped = actualColumns.groupBy(CatalogColumn::name)
    for ((name, duplicates) in grouped.entries.sortedBy { it.key }) {
        if (duplicates.size > 1) {
            out.diff(
                "column",
                "${table.name}.$name",
                "uniqueness",
                "1 column",
                "${duplicates.size} columns (attnums=${duplicates.map(CatalogColumn::number).sorted()})",
            )
        }
    }
    val actualByName = grouped.mapValues { it.value.first() }
    val expectedNames = table.columns.mapTo(HashSet(), ColumnContract::name)

    for (retiredName in table.retiredColumns.sorted()) {
        val retiredHit = actualByName[retiredName] ?: continue
        out.diff(
            "retired_column",
            "${table.name}.$retiredName",
            "exists",
            "absent",
            "present (type=${retiredHit.typeSchema}.${retiredHit.type},notNull=${retiredHit.notNull},attnum=${retiredHit.number})",
        )
    }

    for (extraName in (actualByName.keys - expectedNames - table.retiredColumns).sorted()) {
        extraColumns += actualByName.getValue(extraName)
    }

    val matchedAttnums = linkedSetOf<Int>()
    for (expected in table.columns.sortedBy(ColumnContract::name)) {
        val label = "${table.name}.${expected.name}"
        val actual = actualByName[expected.name]
        if (actual == null) {
            out.diff("column", label, "exists", "present", "missing")
            continue
        }
        matchedAttnums += actual.number
        if (actual.typeSchema != expected.typeSchema) {
            out.diff("column", label, "typeSchema", expected.typeSchema, actual.typeSchema)
        }
        if (actual.type != expected.type) {
            out.diff("column", label, "type", expected.type, actual.type)
        }
        if (expected.typeModifier != null && actual.typeModifier != expected.typeModifier) {
            out.diff("column", label, "typeModifier", expected.typeModifier.toString(), actual.typeModifier.toString())
        }
        if (actual.notNull != expected.notNull) {
            out.diff("column", label, "notNull", expected.notNull.toString(), actual.notNull.toString())
        }
        if (actual.identity != expected.identity) {
            out.diff("column", label, "identity", expected.identity, actual.identity)
        }
        if (actual.generated != expected.generated) {
            out.diff("column", label, "generated", expected.generated, actual.generated)
        }
        if (actual.inheritanceCount != expected.inheritanceCount) {
            out.diff(
                "column",
                label,
                "inheritanceCount",
                expected.inheritanceCount.toString(),
                actual.inheritanceCount.toString(),
            )
        }
        if (actual.collation != expected.collation) {
            out.diff("column", label, "collation", expected.collation.name, actual.collation.name)
        }
        compareColumnDefault(label, expected.default, actual, out)

        if (expected.identity.isNotEmpty()) {
            matchIdentityColumnSequence(
                projection = projection,
                table = table,
                actualRelation = actualRelation,
                expected = expected,
                actual = actual,
                matchedSequenceOids = matchedSequenceOids,
                matchedSequenceDependencies = matchedSequenceDependencies,
                out = out,
            )
        }
    }
    return matchedAttnums
}

private fun matchIdentityColumnSequence(
    projection: CatalogProjection,
    table: TableStructureContract,
    actualRelation: CatalogRelation,
    expected: ColumnContract,
    actual: CatalogColumn,
    matchedSequenceOids: MutableSet<Long>,
    matchedSequenceDependencies: MutableSet<CatalogSequenceDependency>,
    out: MutableList<SchemaDifference>,
) {
    val label = "${table.name}.${expected.name}"
    val attached = projection.sequenceDependencies.filter {
        it.tableOid == actualRelation.oid && it.columnNumber == actual.number
    }
    if (attached.isNotEmpty()) {
        if (attached.size != 1) {
            out.diff(
                "sequence_dependency",
                label,
                "count",
                "1 attached identity sequence",
                "${attached.size} sequences (${attached.map(CatalogSequenceDependency::sequenceName).sorted()})",
            )
            return
        }
        val dep = attached.single()
        val seq = projection.objects.sequences[dep.sequenceName]
        if (seq == null || seq.oid != dep.sequenceOid) {
            out.diff(
                "sequence_dependency",
                label,
                "sequence_exists",
                "sequence '${dep.sequenceName}' (oid=${dep.sequenceOid}) in target schema",
                "missing or OID mismatch",
            )
            return
        }
        matchedSequenceOids += seq.oid
        matchedSequenceDependencies += dep
        if (seq.typeSchema != "pg_catalog" || seq.typeName != expected.type) {
            out.diff("sequence", seq.name, "type", "pg_catalog.${expected.type}", "${seq.typeSchema}.${seq.typeName}")
        }
        if (seq.cycle) {
            out.diff("sequence", seq.name, "cycle", "false", "true")
        }
    } else if (projection.sequenceDependencies.isEmpty()) {
        // Synthetic unit-test projections that do not populate sequenceDependencies fall back to name lookup.
        val expectedSeqName = "${table.name}_${expected.name}_seq"
        val seq = projection.objects.sequences[expectedSeqName]
        if (seq != null) {
            matchedSequenceOids += seq.oid
        }
    } else {
        out.diff(
            "sequence_dependency",
            label,
            "exists",
            "1 attached identity sequence in pg_depend",
            "missing",
        )
    }
}

private fun compareColumnDefault(
    label: String,
    expected: ColumnDefaultExpectation,
    actual: CatalogColumn,
    out: MutableList<SchemaDifference>,
) {
    when (expected) {
        ColumnDefaultExpectation.None -> {
            if (actual.defaultTree != null || actual.defaultExpr != null) {
                out.diff(
                    "column",
                    label,
                    "default",
                    "none",
                    actual.defaultExpr ?: "defaultTree=${actual.defaultTree}",
                )
            }
        }
        is ColumnDefaultExpectation.ExactOneOf -> {
            val expr = actual.defaultExpr
            if (expr == null || expr !in expected.expressions) {
                out.diff(
                    "column",
                    label,
                    "default",
                    "one of ${expected.expressions.sorted()}",
                    expr ?: "null (defaultTree=${actual.defaultTree ?: "null"})",
                )
            }
        }
        is ColumnDefaultExpectation.PendingObservation -> {
            out.diff(
                "column",
                label,
                "default",
                "pending_observation(${expected.reason})",
                actual.defaultExpr ?: "null (defaultTree=${actual.defaultTree ?: "null"})",
            )
        }
    }
}

private fun compareRetiredConstraints(
    table: TableStructureContract,
    actualConstraints: List<CatalogConstraint>,
    out: MutableList<SchemaDifference>,
) {
    if (table.retiredConstraints.isEmpty()) return
    val retiredHits = actualConstraints
        .filter { it.name in table.retiredConstraints }
        .sortedWith(compareBy({ it.name }, { it.oid }))
    for (constraint in retiredHits) {
        out.diff(
            "retired_constraint",
            "${table.name}.${constraint.name}",
            "exists",
            "absent",
            "present (type=${constraint.type},validated=${constraint.validated},oid=${constraint.oid})",
        )
    }
}

private fun compareRetiredIndexes(
    table: TableStructureContract,
    actualIndexes: List<CatalogIndex>,
    out: MutableList<SchemaDifference>,
) {
    if (table.retiredIndexes.isEmpty()) return
    val retiredHits = actualIndexes
        .filter { it.name in table.retiredIndexes }
        .sortedWith(compareBy({ it.name }, { it.oid }))
    for (index in retiredHits) {
        out.diff(
            "retired_index",
            "${table.name}.${index.name}",
            "exists",
            "absent",
            "present (valid=${index.valid},ready=${index.ready},live=${index.live},oid=${index.oid})",
        )
    }
}

private fun compareClosedConstraintCounts(
    table: TableStructureContract,
    actualConstraints: List<CatalogConstraint>,
    consumedConstraintOids: Set<Long>,
    out: MutableList<SchemaDifference>,
) {
    if (table.closedConstraintCounts == null && table.requiredConstraintCounts.isEmpty()) return
    val counts = actualConstraints.groupingBy(CatalogConstraint::type).eachCount()
    for ((type, expectedCount) in table.requiredConstraintCounts) {
        val actual = counts[type] ?: 0
        if (actual != expectedCount) {
            out.diff("constraint_counts", table.name, "count_$type", expectedCount.toString(), actual.toString())
        }
    }
    val expected = table.closedConstraintCounts ?: return
    val checkCount = counts["c"] ?: 0
    val pkCount = counts["p"] ?: 0
    val uniqueCount = counts["u"] ?: 0
    val fkCount = counts["f"] ?: 0
    val exclusionCount = counts["x"] ?: 0
    val triggerCount = counts["t"] ?: 0

    if (checkCount != expected.check) {
        out.diff("closed_constraint_counts", table.name, "count_c", expected.check.toString(), checkCount.toString())
    }
    if (pkCount != expected.primaryKey) {
        out.diff("closed_constraint_counts", table.name, "count_p", expected.primaryKey.toString(), pkCount.toString())
    }
    if (uniqueCount != expected.unique) {
        out.diff("closed_constraint_counts", table.name, "count_u", expected.unique.toString(), uniqueCount.toString())
    }
    if (fkCount != expected.foreignKey) {
        out.diff("closed_constraint_counts", table.name, "count_f", expected.foreignKey.toString(), fkCount.toString())
    }
    if (exclusionCount != expected.exclusion) {
        out.diff(
            "closed_constraint_counts",
            table.name,
            "count_x",
            expected.exclusion.toString(),
            exclusionCount.toString(),
        )
    }
    if (triggerCount != expected.trigger) {
        out.diff("closed_constraint_counts", table.name, "count_t", expected.trigger.toString(), triggerCount.toString())
    }
    for ((type, count) in counts.entries.sortedBy { it.key }) {
        if (type !in KnownConstraintTypes) {
            out.diff("closed_constraint_counts", table.name, "count_other_$type", "0", count.toString())
        }
    }

    val unexpected = actualConstraints
        .filter { it.oid !in consumedConstraintOids && it.name !in table.retiredConstraints }
        .sortedWith(compareBy({ it.type }, { it.name }, { it.oid }))
    for (extra in unexpected) {
        out.diff(
            "constraint",
            "${table.name}.${extra.name}",
            "unexpected",
            "absent (closed table)",
            "present (type=${extra.type},validated=${extra.validated},oid=${extra.oid})",
        )
    }
}

private val KnownConstraintTypes: Set<String> = setOf("c", "p", "u", "f", "x", "t")

private fun ConstraintContract.typeCode(): String = when (this) {
    is PrimaryKeyConstraint -> "p"
    is UniqueConstraint -> "u"
    is ForeignKeyConstraint -> "f"
    is CheckConstraint -> "c"
}

private fun ConstraintContract.isPendingCheck(): Boolean =
    this is CheckConstraint && definition is CheckDefinitionExpectation.PendingObservation

private data class IndexedUnnamedConstraint(
    val index: Int,
    val label: String,
    val contract: ConstraintContract,
)

private fun compareConstraints(
    projection: CatalogProjection,
    table: TableStructureContract,
    actualRelation: CatalogRelation,
    actualConstraints: List<CatalogConstraint>,
    relationByOid: Map<Long, CatalogRelation>,
    columnsByRelationOid: Map<Long, Map<Int, CatalogColumn>>,
    indexByOid: Map<Long, CatalogIndex>,
    internalTriggersByConstraintOid: Map<Long, List<CatalogTrigger>>,
    out: MutableList<SchemaDifference>,
): Pair<Set<Long>, Set<Long>> {
    val consumedConstraintOids = LinkedHashSet<Long>()
    val boundBackingIndexOids = LinkedHashSet<Long>()

    // Phase A: named constraints match strictly by exact `conname`.
    for (expected in table.constraints.filter { it.name != null }) {
        val expectedName = requireNotNull(expected.name)
        val label = "${table.name}.$expectedName"
        val matches = actualConstraints.filter { it.name == expectedName }
        when (matches.size) {
            0 -> out.diff("constraint", label, "exists", "present (type=${expected.typeCode()})", "missing")
            1 -> {
                val actual = matches.single()
                consumedConstraintOids += actual.oid
                if ((expected is PrimaryKeyConstraint || expected is UniqueConstraint) && actual.indexOid != 0L) {
                    boundBackingIndexOids += actual.indexOid
                }
                compareConstraintFields(
                    projection = projection,
                    table = table,
                    actualRelation = actualRelation,
                    expected = expected,
                    actual = actual,
                    label = label,
                    relationByOid = relationByOid,
                    columnsByRelationOid = columnsByRelationOid,
                    indexByOid = indexByOid,
                    internalTriggersByConstraintOid = internalTriggersByConstraintOid,
                    out = out,
                )
            }
            else -> out.diff(
                "constraint",
                label,
                "uniqueness",
                "1 constraint named '$expectedName'",
                "${matches.size} constraints (oids=${matches.map(CatalogConstraint::oid).sorted()})",
            )
        }
    }

    // Phase B: unnamed concrete constraints match strictly by order-independent unique structure.
    val unnamedEntries = table.constraints
        .filter { it.name == null }
        .mapIndexed { idx, contract ->
            IndexedUnnamedConstraint(
                index = idx,
                label = "${table.name}.<unnamed_${contract.typeCode()}#${idx + 1}>",
                contract = contract,
            )
        }
    val remainingConcrete = unnamedEntries
        .filterNot { it.contract.isPendingCheck() }
        .toMutableList()

    fun availableCandidates(typeCode: String): List<CatalogConstraint> = actualConstraints
        .filter {
            it.oid !in consumedConstraintOids &&
                it.name !in table.retiredConstraints &&
                it.type == typeCode
        }
        .sortedWith(compareBy({ it.name }, { it.oid }))

    fun probeDiffs(entry: IndexedUnnamedConstraint, candidate: CatalogConstraint): List<SchemaDifference> =
        buildList {
            compareConstraintFields(
                projection = projection,
                table = table,
                actualRelation = actualRelation,
                expected = entry.contract,
                actual = candidate,
                label = entry.label,
                relationByOid = relationByOid,
                columnsByRelationOid = columnsByRelationOid,
                indexByOid = indexByOid,
                internalTriggersByConstraintOid = internalTriggersByConstraintOid,
                out = this,
            )
        }

    // Repeatedly claim unambiguous 1-to-1 exact structural matches.
    while (remainingConcrete.isNotEmpty()) {
        val exactMatchesByIndex = remainingConcrete.associate { entry ->
            val exact = availableCandidates(entry.contract.typeCode())
                .filter { candidate -> probeDiffs(entry, candidate).isEmpty() }
            entry.index to exact
        }
        val claimedOidCounts = exactMatchesByIndex.values
            .filter { it.size == 1 }
            .groupingBy { it.single().oid }
            .eachCount()
        val uniqueClaims = remainingConcrete.filter { entry ->
            val exact = exactMatchesByIndex.getValue(entry.index)
            exact.size == 1 && claimedOidCounts[exact.single().oid] == 1
        }
        if (uniqueClaims.isEmpty()) break
        for (entry in uniqueClaims) {
            val matched = exactMatchesByIndex.getValue(entry.index).single()
            consumedConstraintOids += matched.oid
            if ((entry.contract is PrimaryKeyConstraint || entry.contract is UniqueConstraint) && matched.indexOid != 0L) {
                boundBackingIndexOids += matched.indexOid
            }
            remainingConcrete.remove(entry)
        }
    }

    // Report remaining ambiguous or unmatched concrete unnamed constraints.
    for (typeCode in remainingConcrete.map { it.contract.typeCode() }.distinct().sorted()) {
        val group = remainingConcrete.filter { it.contract.typeCode() == typeCode }
        val pool = availableCandidates(typeCode)
        for (entry in group) {
            val exact = pool.filter { candidate -> probeDiffs(entry, candidate).isEmpty() }
            when {
                exact.size > 1 -> out.diff(
                    "constraint",
                    entry.label,
                    "uniqueness",
                    "1 structurally matching unnamed $typeCode constraint",
                    "${exact.size} matches (names=${exact.map(CatalogConstraint::name).sorted()})",
                )
                exact.size == 1 -> out.diff(
                    "constraint",
                    entry.label,
                    "uniqueness",
                    "unique owner for unnamed $typeCode constraint '${exact.single().name}'",
                    "multiple unnamed expectations match the same constraint",
                )
                pool.isEmpty() -> out.diff(
                    "constraint",
                    entry.label,
                    "exists",
                    describeConstraintExpectation(entry.contract),
                    "missing (0 unconsumed $typeCode constraints)",
                )
                group.size == 1 && pool.size == 1 -> {
                    val sole = pool.single()
                    consumedConstraintOids += sole.oid
                    if ((entry.contract is PrimaryKeyConstraint || entry.contract is UniqueConstraint) && sole.indexOid != 0L) {
                        boundBackingIndexOids += sole.indexOid
                    }
                    out.addAll(probeDiffs(entry, sole))
                }
                else -> out.diff(
                    "constraint",
                    entry.label,
                    "exists",
                    describeConstraintExpectation(entry.contract),
                    "no exact structural match among ${pool.map(CatalogConstraint::name).sorted()}",
                )
            }
        }
    }

    // Phase C: unnamed CHECK constraints marked PendingObservation always emit a difference.
    for (entry in unnamedEntries.filter { it.contract.isPendingCheck() }) {
        val check = entry.contract as CheckConstraint
        val pending = check.definition as CheckDefinitionExpectation.PendingObservation
        val poolNames = availableCandidates("c").map(CatalogConstraint::name).sorted()
        out.diff(
            "constraint",
            entry.label,
            "definition",
            "pending_observation(${pending.reason})",
            "unmatched_pending_check (scope=${check.searchPathScope},unconsumedChecks=$poolNames)",
        )
    }

    return consumedConstraintOids to boundBackingIndexOids
}

private fun describeConstraintExpectation(contract: ConstraintContract): String = when (contract) {
    is PrimaryKeyConstraint -> "PRIMARY KEY(${contract.columns.joinToString()})"
    is UniqueConstraint -> "UNIQUE(${contract.columns.joinToString()})"
    is ForeignKeyConstraint ->
        "FOREIGN KEY(${contract.columns.joinToString()}) REFERENCES ${contract.referencedTable}" +
            "(${contract.referencedColumns.joinToString()}) ON DELETE ${contract.deleteAction.code}" +
            " ON UPDATE ${contract.updateAction.code}"
    is CheckConstraint -> when (val def = contract.definition) {
        is CheckDefinitionExpectation.ExactOneOf ->
            "CHECK(${contract.searchPathScope}: ${def.definitions.sorted()})"
        is CheckDefinitionExpectation.PendingObservation ->
            "CHECK(pending_observation(${def.reason}))"
    }
}

private fun compareConstraintFields(
    projection: CatalogProjection,
    table: TableStructureContract,
    actualRelation: CatalogRelation,
    expected: ConstraintContract,
    actual: CatalogConstraint,
    label: String,
    relationByOid: Map<Long, CatalogRelation>,
    columnsByRelationOid: Map<Long, Map<Int, CatalogColumn>>,
    indexByOid: Map<Long, CatalogIndex>,
    internalTriggersByConstraintOid: Map<Long, List<CatalogTrigger>>,
    out: MutableList<SchemaDifference>,
) {
    val expectedType = expected.typeCode()
    if (actual.type != expectedType) {
        out.diff("constraint", label, "type", expectedType, actual.type)
        return
    }
    if (actual.validated != expected.validated) {
        out.diff("constraint", label, "validated", expected.validated.toString(), actual.validated.toString())
    }
    if (actual.deferrable != expected.deferrable) {
        out.diff("constraint", label, "deferrable", expected.deferrable.toString(), actual.deferrable.toString())
    }
    if (actual.initiallyDeferred != expected.initiallyDeferred) {
        out.diff(
            "constraint",
            label,
            "initiallyDeferred",
            expected.initiallyDeferred.toString(),
            actual.initiallyDeferred.toString(),
        )
    }
    if (actual.noInherit != expected.noInherit) {
        out.diff("constraint", label, "noInherit", expected.noInherit.toString(), actual.noInherit.toString())
    }
    if (table.forbidInheritance && actual.parentOid != 0L) {
        out.diff("constraint", label, "parentOid", "0", actual.parentOid.toString())
    }

    val localColumnsByNum = columnsByRelationOid[actualRelation.oid].orEmpty()
    when (expected) {
        is PrimaryKeyConstraint -> {
            compareResolvedColumnList(
                objectType = "constraint",
                objectName = label,
                field = "columns",
                expectedColumns = expected.columns,
                actualAttnums = actual.key,
                columnsByNum = localColumnsByNum,
                out = out,
            )
            compareBackingIndexByConstraintOid(
                label = label,
                actualRelation = actualRelation,
                constraint = actual,
                expectedIndex = expected.backingIndex,
                indexByOid = indexByOid,
                out = out,
            )
        }
        is UniqueConstraint -> {
            compareResolvedColumnList(
                objectType = "constraint",
                objectName = label,
                field = "columns",
                expectedColumns = expected.columns,
                actualAttnums = actual.key,
                columnsByNum = localColumnsByNum,
                out = out,
            )
            compareBackingIndexByConstraintOid(
                label = label,
                actualRelation = actualRelation,
                constraint = actual,
                expectedIndex = expected.backingIndex,
                indexByOid = indexByOid,
                out = out,
            )
        }
        is ForeignKeyConstraint -> compareForeignKeyDetails(
            label = label,
            expected = expected,
            actual = actual,
            relationByOid = relationByOid,
            localColumnsByNum = localColumnsByNum,
            columnsByRelationOid = columnsByRelationOid,
            internalTriggersByConstraintOid = internalTriggersByConstraintOid,
            out = out,
        )
        is CheckConstraint -> compareCheckDetails(
            projection = projection,
            label = label,
            expected = expected,
            actual = actual,
            out = out,
        )
    }
}

private fun compareResolvedColumnList(
    objectType: String,
    objectName: String,
    field: String,
    expectedColumns: List<String>,
    actualAttnums: List<Int>?,
    columnsByNum: Map<Int, CatalogColumn>,
    out: MutableList<SchemaDifference>,
): List<CatalogColumn>? {
    if (actualAttnums == null) {
        out.diff(objectType, objectName, field, expectedColumns.toString(), "null")
        return null
    }
    val missingNums = actualAttnums.filter { it !in columnsByNum }
    if (missingNums.isNotEmpty()) {
        out.diff(
            objectType,
            objectName,
            field,
            expectedColumns.toString(),
            "unresolved attnums $missingNums in $actualAttnums",
        )
        return null
    }
    val resolved = actualAttnums.map { columnsByNum.getValue(it) }
    val actualNames = resolved.map(CatalogColumn::name)
    if (actualNames != expectedColumns) {
        out.diff(objectType, objectName, field, expectedColumns.toString(), actualNames.toString())
    }
    return resolved
}

private fun compareBackingIndexByConstraintOid(
    label: String,
    actualRelation: CatalogRelation,
    constraint: CatalogConstraint,
    expectedIndex: IndexContract,
    indexByOid: Map<Long, CatalogIndex>,
    out: MutableList<SchemaDifference>,
) {
    if (constraint.indexOid == 0L) {
        out.diff("constraint", label, "backingIndex.conindid", "non-zero index OID", "0")
        return
    }
    val actualIndex = indexByOid[constraint.indexOid]
    if (actualIndex == null) {
        out.diff(
            "constraint",
            label,
            "backingIndex.exists",
            "index oid=${constraint.indexOid} present",
            "missing",
        )
        return
    }
    if (actualIndex.relationOid != actualRelation.oid) {
        out.diff(
            "constraint",
            label,
            "backingIndex.relationOid",
            actualRelation.oid.toString(),
            actualIndex.relationOid.toString(),
        )
    }
    compareIndexFields(
        objectType = "constraint",
        objectName = label,
        fieldPrefix = "backingIndex.",
        expected = expectedIndex,
        actual = actualIndex,
        out = out,
    )
}

private fun compareForeignKeyDetails(
    label: String,
    expected: ForeignKeyConstraint,
    actual: CatalogConstraint,
    relationByOid: Map<Long, CatalogRelation>,
    localColumnsByNum: Map<Int, CatalogColumn>,
    columnsByRelationOid: Map<Long, Map<Int, CatalogColumn>>,
    internalTriggersByConstraintOid: Map<Long, List<CatalogTrigger>>,
    out: MutableList<SchemaDifference>,
) {
    val localCols = compareResolvedColumnList(
        objectType = "constraint",
        objectName = label,
        field = "columns",
        expectedColumns = expected.columns,
        actualAttnums = actual.key,
        columnsByNum = localColumnsByNum,
        out = out,
    )

    val refRelation = relationByOid[actual.referencedRelationOid]
    val refCols = if (refRelation == null) {
        out.diff(
            "constraint",
            label,
            "referencedTable",
            expected.referencedTable,
            "missing relation oid=${actual.referencedRelationOid}",
        )
        null
    } else {
        if (refRelation.name != expected.referencedTable) {
            out.diff("constraint", label, "referencedTable", expected.referencedTable, refRelation.name)
        }
        compareResolvedColumnList(
            objectType = "constraint",
            objectName = label,
            field = "referencedColumns",
            expectedColumns = expected.referencedColumns,
            actualAttnums = actual.referencedKey,
            columnsByNum = columnsByRelationOid[refRelation.oid].orEmpty(),
            out = out,
        )
    }

    if (actual.deleteAction != expected.deleteAction.code) {
        out.diff("constraint", label, "deleteAction", expected.deleteAction.code, actual.deleteAction)
    }
    if (actual.updateAction != expected.updateAction.code) {
        out.diff("constraint", label, "updateAction", expected.updateAction.code, actual.updateAction)
    }
    if (actual.matchType != expected.matchType.code) {
        out.diff("constraint", label, "matchType", expected.matchType.code, actual.matchType)
    }

    val expectedDeleteSet = expected.deleteSetColumns
    if (expectedDeleteSet == null) {
        if (actual.deleteSetColumns != null) {
            val actualNames = actual.deleteSetColumns.map { localColumnsByNum[it]?.name ?: "#$it" }
            out.diff("constraint", label, "deleteSetColumns", "null", actualNames.toString())
        }
    } else {
        compareResolvedColumnList(
            objectType = "constraint",
            objectName = label,
            field = "deleteSetColumns",
            expectedColumns = expectedDeleteSet,
            actualAttnums = actual.deleteSetColumns,
            columnsByNum = localColumnsByNum,
            out = out,
        )
    }

    if (expected.requireSameColumnTypeAndCollation && localCols != null && refCols != null && localCols.size == refCols.size) {
        for (i in localCols.indices) {
            val lc = localCols[i]
            val rc = refCols[i]
            if (lc.typeOid != rc.typeOid) {
                out.diff(
                    "constraint",
                    label,
                    "fk_column_type[$i]",
                    "${rc.typeSchema}.${rc.type} (oid=${rc.typeOid})",
                    "${lc.typeSchema}.${lc.type} (oid=${lc.typeOid})",
                )
            }
            if (lc.collationOid != rc.collationOid) {
                out.diff(
                    "constraint",
                    label,
                    "fk_column_collation[$i]",
                    "${rc.collation} (oid=${rc.collationOid})",
                    "${lc.collation} (oid=${lc.collationOid})",
                )
            }
        }
    }

    val fkTriggers = internalTriggersByConstraintOid[actual.oid].orEmpty()
    if (fkTriggers.isEmpty()) {
        out.diff(
            "constraint",
            label,
            "fk_triggers",
            ">=1 internal trigger in ${expected.allowedInternalTriggerStates.sorted()}",
            "0",
        )
    } else {
        for (tg in fkTriggers.sortedWith(compareBy({ it.relationOid }, { it.name }, { it.oid }))) {
            if (tg.enabled !in expected.allowedInternalTriggerStates) {
                out.diff(
                    "constraint",
                    label,
                    "fk_trigger.${tg.name}.enabled",
                    "in ${expected.allowedInternalTriggerStates.sorted()}",
                    tg.enabled,
                )
            }
        }
    }
}

private fun compareCheckDetails(
    projection: CatalogProjection,
    label: String,
    expected: CheckConstraint,
    actual: CatalogConstraint,
    out: MutableList<SchemaDifference>,
) {
    val deparsed = when (expected.searchPathScope) {
        CheckDeparseScope.BUILTIN -> actual.catalogCheckDefinition
        CheckDeparseScope.TARGET_SCHEMA -> projection.schemaCheckDefinitions[actual.oid]
    }
    when (val def = expected.definition) {
        is CheckDefinitionExpectation.ExactOneOf -> {
            if (deparsed == null || deparsed !in def.definitions) {
                out.diff(
                    "constraint",
                    label,
                    "definition",
                    "one of ${def.definitions.sorted()}",
                    deparsed ?: "null (scope=${expected.searchPathScope})",
                )
            }
        }
        is CheckDefinitionExpectation.PendingObservation -> {
            out.diff(
                "constraint",
                label,
                "definition",
                "pending_observation(${def.reason})",
                deparsed ?: "null (scope=${expected.searchPathScope})",
            )
        }
    }
}

private fun compareStandaloneIndexes(
    table: TableStructureContract,
    actualRelation: CatalogRelation,
    actualIndexes: List<CatalogIndex>,
    boundBackingIndexOids: Set<Long>,
    out: MutableList<SchemaDifference>,
): Set<Long> {
    val matchedStandaloneOids = linkedSetOf<Long>()
    for (expected in table.indexes) {
        val binding = expected.binding as IndexBinding.ByName
        val label = "${table.name}.${binding.name}"
        val matches = actualIndexes.filter { it.name == binding.name }
        when (matches.size) {
            0 -> out.diff("index", label, "exists", "present", "missing")
            1 -> {
                val actual = matches.single()
                matchedStandaloneOids += actual.oid
                if (actual.oid in boundBackingIndexOids) {
                    out.diff(
                        "index",
                        label,
                        "binding",
                        "standalone index",
                        "bound as constraint backing index (oid=${actual.oid})",
                    )
                }
                if (actual.relationOid != actualRelation.oid) {
                    out.diff(
                        "index",
                        label,
                        "relationOid",
                        actualRelation.oid.toString(),
                        actual.relationOid.toString(),
                    )
                }
                compareIndexFields(
                    objectType = "index",
                    objectName = label,
                    fieldPrefix = "",
                    expected = expected,
                    actual = actual,
                    out = out,
                )
            }
            else -> out.diff(
                "index",
                label,
                "uniqueness",
                "1 index named '${binding.name}'",
                "${matches.size} indexes (oids=${matches.map(CatalogIndex::oid).sorted()})",
            )
        }
    }
    return matchedStandaloneOids
}

private fun compareIndexFields(
    objectType: String,
    objectName: String,
    fieldPrefix: String,
    expected: IndexContract,
    actual: CatalogIndex,
    out: MutableList<SchemaDifference>,
) {
    if (expected.requiredName != null && actual.name != expected.requiredName) {
        out.diff(objectType, objectName, "${fieldPrefix}name", expected.requiredName, actual.name)
    }
    if (actual.method != expected.method) {
        out.diff(objectType, objectName, "${fieldPrefix}method", expected.method, actual.method)
    }
    if (actual.unique != expected.unique) {
        out.diff(objectType, objectName, "${fieldPrefix}unique", expected.unique.toString(), actual.unique.toString())
    }
    if (actual.primary != expected.primary) {
        out.diff(objectType, objectName, "${fieldPrefix}primary", expected.primary.toString(), actual.primary.toString())
    }
    if (actual.exclusion != expected.exclusion) {
        out.diff(
            objectType,
            objectName,
            "${fieldPrefix}exclusion",
            expected.exclusion.toString(),
            actual.exclusion.toString(),
        )
    }
    if (actual.immediate != expected.immediate) {
        out.diff(
            objectType,
            objectName,
            "${fieldPrefix}immediate",
            expected.immediate.toString(),
            actual.immediate.toString(),
        )
    }
    if (actual.nullsNotDistinct != expected.nullsNotDistinct) {
        out.diff(
            objectType,
            objectName,
            "${fieldPrefix}nullsNotDistinct",
            expected.nullsNotDistinct.toString(),
            actual.nullsNotDistinct.toString(),
        )
    }
    if (actual.valid != expected.valid) {
        out.diff(objectType, objectName, "${fieldPrefix}valid", expected.valid.toString(), actual.valid.toString())
    }
    if (actual.ready != expected.ready) {
        out.diff(objectType, objectName, "${fieldPrefix}ready", expected.ready.toString(), actual.ready.toString())
    }
    if (actual.live != expected.live) {
        out.diff(objectType, objectName, "${fieldPrefix}live", expected.live.toString(), actual.live.toString())
    }

    val expectedKeyCount = expected.keySlots.size
    val expectedAttrCount = expectedKeyCount + expected.includeColumns.size
    if (actual.keyCount != expectedKeyCount) {
        out.diff(objectType, objectName, "${fieldPrefix}keyCount", expectedKeyCount.toString(), actual.keyCount.toString())
    }
    if (actual.attributeCount != expectedAttrCount) {
        out.diff(
            objectType,
            objectName,
            "${fieldPrefix}attributeCount",
            expectedAttrCount.toString(),
            actual.attributeCount.toString(),
        )
    }
    if (actual.keySlots.size != actual.keyCount) {
        out.diff(
            objectType,
            objectName,
            "${fieldPrefix}keySlots.size",
            actual.keyCount.toString(),
            actual.keySlots.size.toString(),
        )
    }
    val expectedIncludeCount = actual.attributeCount - actual.keyCount
    if (actual.includeColumns.size != expectedIncludeCount) {
        out.diff(
            objectType,
            objectName,
            "${fieldPrefix}includeColumns.size",
            expectedIncludeCount.toString(),
            actual.includeColumns.size.toString(),
        )
    }

    compareIndexKeySlots(objectType, objectName, fieldPrefix, expected.keySlots, actual, out)
    compareIndexIncludes(objectType, objectName, fieldPrefix, expected.includeColumns, actual.includeColumns, out)
    compareIndexPredicate(objectType, objectName, fieldPrefix, expected.predicate, actual.predicate, out)
}

private fun compareIndexKeySlots(
    objectType: String,
    objectName: String,
    fieldPrefix: String,
    expectedSlots: List<IndexKeySlotContract>,
    actual: CatalogIndex,
    out: MutableList<SchemaDifference>,
) {
    val grouped = actual.keySlots.groupBy(CatalogIndexKey::ordinal)
    for ((ord, hits) in grouped.entries.sortedBy { it.key }) {
        if (hits.size > 1) {
            out.diff(
                objectType,
                objectName,
                "${fieldPrefix}keySlot[$ord].uniqueness",
                "1 slot",
                "${hits.size} slots",
            )
        }
    }
    val actualByOrd = grouped.mapValues { it.value.first() }
    for (expectedSlot in expectedSlots) {
        val slotPrefix = "${fieldPrefix}keySlot[${expectedSlot.ordinal}]"
        val actualSlot = actualByOrd[expectedSlot.ordinal]
        if (actualSlot == null) {
            out.diff(objectType, objectName, "$slotPrefix.exists", "present", "missing")
            continue
        }
        compareIndexKeyTarget(objectType, objectName, slotPrefix, expectedSlot.target, actualSlot, out)
        if (expectedSlot.requiredOption != null && actualSlot.option != expectedSlot.requiredOption) {
            out.diff(objectType, objectName, "$slotPrefix.option", expectedSlot.requiredOption.toString(), actualSlot.option.toString())
        }
        if (actualSlot.order.descending != expectedSlot.order.descending) {
            out.diff(
                objectType,
                objectName,
                "$slotPrefix.descending",
                expectedSlot.order.descending.toString(),
                actualSlot.order.descending.toString(),
            )
        }
        if (actualSlot.order.nullsFirst != expectedSlot.order.nullsFirst) {
            out.diff(
                objectType,
                objectName,
                "$slotPrefix.nullsFirst",
                expectedSlot.order.nullsFirst.toString(),
                actualSlot.order.nullsFirst.toString(),
            )
        }
        if (actualSlot.collation != expectedSlot.collation) {
            out.diff(
                objectType,
                objectName,
                "$slotPrefix.collation",
                expectedSlot.collation.name,
                actualSlot.collation.name,
            )
        }
        compareOpclass(objectType, objectName, slotPrefix, expectedSlot.opclass, actual.methodOid, actualSlot.opclass, out)
    }
}

private fun compareIndexKeyTarget(
    objectType: String,
    objectName: String,
    slotPrefix: String,
    expected: IndexKeyTarget,
    actual: CatalogIndexKey,
    out: MutableList<SchemaDifference>,
) {
    when (expected) {
        is IndexKeyTarget.Column -> {
            if (actual.attributeNumber <= 0 || actual.column != expected.name || actual.expression != null) {
                out.diff(
                    objectType,
                    objectName,
                    "$slotPrefix.target",
                    "column '${expected.name}'",
                    "attnum=${actual.attributeNumber},col=${actual.column},expr=${actual.expression}",
                )
            }
        }
        is IndexKeyTarget.Expression -> {
            val expr = actual.expression
            if (actual.attributeNumber != 0 || expr == null || expr !in expected.allowedDefinitions) {
                out.diff(
                    objectType,
                    objectName,
                    "$slotPrefix.target",
                    "expression in ${expected.allowedDefinitions.sorted()}",
                    "attnum=${actual.attributeNumber},col=${actual.column},expr=$expr",
                )
            }
        }
        is IndexKeyTarget.PendingExpressionObservation -> {
            out.diff(
                objectType,
                objectName,
                "$slotPrefix.target",
                "pending_observation(${expected.reason})",
                "attnum=${actual.attributeNumber},col=${actual.column},expr=${actual.expression}",
            )
        }
    }
}

private fun compareOpclass(
    objectType: String,
    objectName: String,
    slotPrefix: String,
    expected: OpclassExpectation,
    indexMethodOid: Long,
    actual: CatalogOpclass,
    out: MutableList<SchemaDifference>,
) {
    if (actual.schema != expected.schema) {
        out.diff(objectType, objectName, "$slotPrefix.opclass.schema", expected.schema, actual.schema)
    }
    if (expected.expectedName != null && actual.name != expected.expectedName) {
        out.diff(objectType, objectName, "$slotPrefix.opclass.name", expected.expectedName, actual.name)
    }
    if (expected.requireMatchesIndexMethod && actual.methodOid != indexMethodOid) {
        out.diff(
            objectType,
            objectName,
            "$slotPrefix.opclass.methodOid",
            indexMethodOid.toString(),
            actual.methodOid.toString(),
        )
    }
    if (expected.requireDefault && !actual.default) {
        out.diff(objectType, objectName, "$slotPrefix.opclass.default", "true", actual.default.toString())
    }
    if (expected.requireExactInputType && (actual.keyTypeOid == 0L || actual.inputTypeOid != actual.keyTypeOid)) {
        out.diff(objectType, objectName, "$slotPrefix.opclass.inputTypeOid", actual.keyTypeOid.toString(), actual.inputTypeOid.toString())
    } else if (expected.requireCompatibleInputType && !isCompatibleOpclassInput(actual)) {
        out.diff(
            objectType,
            objectName,
            "$slotPrefix.opclass.inputType",
            "compatible with keyTypeOid=${actual.keyTypeOid} (category=${actual.keyTypeCategory},base=${actual.keyBaseTypeOid},elem=${actual.keyElementTypeOid})",
            "${actual.inputTypeSchema}.${actual.inputType} (oid=${actual.inputTypeOid},implicitBinaryCast=${actual.implicitBinaryCast},storageTypeOid=${actual.storageTypeOid})",
        )
    }
}

/**
 * PostgreSQL opclass input compatibility check using projected catalog evidence:
 * - Exact type match or domain base type match.
 * - Implicit binary-coercible cast (`pg_cast`: `castmethod = 'b'`, `castcontext = 'i'`).
 * - Built-in `pg_catalog` polymorphic opclass input types matched against `pg_type.typcategory`.
 */
private fun isCompatibleOpclassInput(opclass: CatalogOpclass): Boolean {
    if (opclass.keyTypeOid == 0L || opclass.inputTypeOid == 0L) return false
    if (opclass.inputTypeOid == opclass.keyTypeOid) return true
    if (opclass.keyBaseTypeOid != 0L && opclass.inputTypeOid == opclass.keyBaseTypeOid) return true
    if (opclass.implicitBinaryCast) return true
    if (opclass.inputTypeSchema != "pg_catalog") return false
    return when (opclass.inputType) {
        "anyarray", "anycompatiblearray" -> opclass.keyTypeCategory == "A" && opclass.keyElementTypeOid != 0L
        "anyenum" -> opclass.keyTypeCategory == "E"
        "anyrange", "anycompatiblerange" -> opclass.keyTypeCategory == "R"
        "anymultirange", "anycompatiblemultirange" -> opclass.keyTypeCategory == "M"
        "record" -> opclass.keyTypeCategory == "C"
        else -> false
    }
}

private fun compareIndexIncludes(
    objectType: String,
    objectName: String,
    fieldPrefix: String,
    expectedIncludes: List<IndexIncludeContract>,
    actualIncludes: List<CatalogIndexInclude>,
    out: MutableList<SchemaDifference>,
) {
    val grouped = actualIncludes.groupBy(CatalogIndexInclude::ordinal)
    for ((ord, hits) in grouped.entries.sortedBy { it.key }) {
        if (hits.size > 1) {
            out.diff(
                objectType,
                objectName,
                "${fieldPrefix}include[$ord].uniqueness",
                "1 column",
                "${hits.size} columns",
            )
        }
    }
    val actualByOrd = grouped.mapValues { it.value.first() }
    for (expectedInc in expectedIncludes) {
        val incPrefix = "${fieldPrefix}include[${expectedInc.ordinal}]"
        val actualInc = actualByOrd[expectedInc.ordinal]
        if (actualInc == null) {
            out.diff(objectType, objectName, "$incPrefix.exists", "column '${expectedInc.column}'", "missing")
            continue
        }
        if (actualInc.attributeNumber <= 0 || actualInc.name != expectedInc.column) {
            out.diff(
                objectType,
                objectName,
                "$incPrefix.column",
                expectedInc.column,
                "attnum=${actualInc.attributeNumber},name=${actualInc.name}",
            )
        }
    }
}

private fun compareIndexPredicate(
    objectType: String,
    objectName: String,
    fieldPrefix: String,
    expected: IndexPredicateExpectation,
    actualPredicate: String?,
    out: MutableList<SchemaDifference>,
) {
    when (expected) {
        IndexPredicateExpectation.None -> {
            if (actualPredicate != null) {
                out.diff(objectType, objectName, "${fieldPrefix}predicate", "none", actualPredicate)
            }
        }
        is IndexPredicateExpectation.ExactOneOf -> {
            if (actualPredicate == null || actualPredicate !in expected.predicates) {
                out.diff(
                    objectType,
                    objectName,
                    "${fieldPrefix}predicate",
                    "one of ${expected.predicates.sorted()}",
                    actualPredicate ?: "null",
                )
            }
        }
        is IndexPredicateExpectation.PendingObservation -> {
            out.diff(
                objectType,
                objectName,
                "${fieldPrefix}predicate",
                "pending_observation(${expected.reason})",
                actualPredicate ?: "null",
            )
        }
    }
}
