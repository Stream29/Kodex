package io.github.stream29.kodex.app.backend.persistence.schema

/**
 * Selects post-match handling of catalog objects outside the required managed schema contract:
 * - [EXACT]: used by `migrate`, `migrate --verify-only`, and `verifyKodexPostgresSchema`; rejects
 *   every unmatched object, including `INVALID` / concurrently-building indexes.
 * - [RUNTIME_SUBSET]: used by `requireKodexPostgresSchemaPhase`, `requireKodexPostgresSchema`, and
 *   `verifyReadOnlySqlRole` on finalized `F` schemas; runs the exact same required contract first,
 *   then admits only the four RMF38 §1 safe incremental classes (and rejects everything else).
 */
internal enum class SchemaValidationMode {
    EXACT,
    RUNTIME_SUBSET,
}

internal data class AcceptedRuntimeSubsetExtras(
    val extraColumns: List<CatalogColumn> = emptyList(),
    val extraIndexes: List<CatalogIndex> = emptyList(),
    val extraPrivateTables: List<CatalogRelation> = emptyList(),
    val extraExpandTriggers: List<CatalogTrigger> = emptyList(),
    val extraExpandFunctions: List<CatalogFunction> = emptyList(),
)

internal data class ManagedSchemaEvaluation(
    val requiredDifferences: List<SchemaDifference>,
    val extraDifferences: List<SchemaDifference>,
    val acceptedExtras: AcceptedRuntimeSubsetExtras,
) {
    val allDifferences: List<SchemaDifference>
        get() = requiredDifferences + extraDifferences
}

private const val SchemaVersionTableName: String = "schema_version"
private const val ExpandPrefix: String = "kodex_expand_"
private const val FixedExpandFunctionSearchPath: String = "search_path=pg_catalog, pg_temp"

private const val TriggerBitRow: Int = 1
private const val TriggerBitBefore: Int = 2
private const val TriggerBitInsert: Int = 4
private const val TriggerBitDelete: Int = 8
private const val TriggerBitUpdate: Int = 16
private const val AllowedExpandTriggerMask: Int =
    TriggerBitRow or TriggerBitBefore or TriggerBitInsert or TriggerBitDelete or TriggerBitUpdate
private const val ExpandTriggerDmlMask: Int =
    TriggerBitInsert or TriggerBitDelete or TriggerBitUpdate

private val AllowedExtraScalarColumnTypes: Set<String> = setOf(
    "bool",
    "int2",
    "int4",
    "int8",
    "float4",
    "float8",
    "numeric",
    "text",
    "varchar",
    "bpchar",
    "bytea",
    "uuid",
    "json",
    "jsonb",
    "date",
    "time",
    "timetz",
    "timestamp",
    "timestamptz",
    "interval",
)

private val AllowedFixedLengthIndexKeyTypes: Set<String> = setOf(
    "bool",
    "int2",
    "int4",
    "int8",
    "float4",
    "float8",
    "date",
    "time",
    "timetz",
    "timestamp",
    "timestamptz",
    "interval",
    "uuid",
)

private val AllowedExtraColumnCollations: Set<CollationKind> = setOf(
    CollationKind.None,
    CollationKind.Default,
    CollationKind.C,
)

private val DecimalIntegerRegex: Regex = Regex("^-?[0-9]+$")
private val NegativeIntegerRegex: Regex = Regex("^-[0-9]+$")

/**
 * Evaluates all catalog objects not matched by the required structural and code contracts.
 *
 * Never filters error strings: required contract matching runs first on structured OIDs, and
 * only remaining unmatched objects reach this function.
 */
internal fun evaluateExtraCatalogObjects(
    projection: CatalogProjection,
    contract: SchemaContract,
    structural: StructuralMatchResult,
    code: CodeMatchResult,
    mode: SchemaValidationMode,
    aclProjection: SchemaAclProjection? = null,
    customReadOnlyRole: String? = null,
): Pair<List<SchemaDifference>, AcceptedRuntimeSubsetExtras> {
    val diffs = mutableListOf<SchemaDifference>()
    val namespaceOid = projection.objects.namespaceOid
    val relationByOid = projection.objects.relations.values.associateBy(CatalogRelation::oid)
    val tableContractByName = contract.tables.associateBy(TableStructureContract::name)
    val matchedTableOidSet = structural.matchedTableOids.values.toSet()
    val matchedBusinessTableOids = structural.matchedTableOids
        .filterKeys { it != SchemaVersionTableName }
        .values
        .toSet()
    val retiredRelationNames = contract.retiredRelations

    val acceptedExtraColumns = mutableListOf<CatalogColumn>()
    val acceptedExtraIndexes = mutableListOf<CatalogIndex>()
    val acceptedExtraPrivateTables = mutableListOf<CatalogRelation>()
    val acceptedExtraTableInternalConstraintOids = linkedSetOf<Long>()
    val acceptedExpandTriggers = mutableListOf<CatalogTrigger>()
    val acceptedExpandFunctions = mutableListOf<CatalogFunction>()

    // 1. Extra columns on matched managed tables.
    val acceptedColumnsByTableOid = mutableMapOf<Long, MutableList<CatalogColumn>>()
    for (col in structural.extraColumns.sortedWith(compareBy(CatalogColumn::table, CatalogColumn::name))) {
        val label = "${col.table}.${col.name}"
        if (mode == SchemaValidationMode.EXACT) {
            diffs.diff(
                "extra_column",
                label,
                "exists",
                "absent (Exact mode)",
                "present (type=${col.typeSchema}.${col.type},notNull=${col.notNull},default=${col.defaultExpr})",
            )
            continue
        }
        val violation = validateSafeExtraBusinessColumn(col)
        if (violation == null) {
            acceptedExtraColumns += col
            acceptedColumnsByTableOid.getOrPut(col.relationOid) { mutableListOf() } += col
        } else {
            diffs.diff(
                "extra_column",
                label,
                "runtime_subset_rule_1",
                "safe built-in non-domain scalar column on business table",
                violation,
            )
        }
    }

    // 2. Extra constraints on matched managed tables (forbidden in BOTH Exact and RuntimeSubset).
    for (extra in structural.extraConstraints.sortedWith(compareBy(CatalogConstraint::table, CatalogConstraint::name, CatalogConstraint::oid))) {
        if (extra.oid in code.matchedTriggerConstraintOids) continue
        // Closed tables already report unexpected constraints inside compareClosedConstraintCounts.
        if (tableContractByName[extra.table]?.closedConstraintCounts != null) continue
        diffs.diff(
            "extra_constraint",
            "${extra.table}.${extra.name}",
            "exists",
            "absent",
            "present (type=${extra.type},validated=${extra.validated},oid=${extra.oid})",
        )
    }

    // 3. Extra standalone indexes on matched managed tables.
    val allTableConstraintBackingIndexOids = projection.objects.constraints.values
        .flatten()
        .mapNotNull { it.indexOid.takeIf { oid -> oid != 0L } }
        .toSet()
    for (index in structural.extraIndexes.sortedWith(compareBy(CatalogIndex::table, CatalogIndex::name, CatalogIndex::oid))) {
        val label = "${index.table}.${index.name}"
        if (mode == SchemaValidationMode.EXACT) {
            diffs.diff(
                "extra_index",
                label,
                "exists",
                "absent (Exact mode)",
                "present (method=${index.method},unique=${index.unique},valid=${index.valid},ready=${index.ready},live=${index.live},oid=${index.oid})",
            )
            continue
        }
        val matchedAttnums = structural.matchedColumnsByTableOid[index.relationOid].orEmpty()
        val allowedColumnsByAttnum = buildMap<Int, CatalogColumn> {
            for (c in projection.objects.columns[index.table].orEmpty()) {
                if (c.number in matchedAttnums) put(c.number, c)
            }
            for (c in acceptedColumnsByTableOid[index.relationOid].orEmpty()) {
                put(c.number, c)
            }
        }
        val violation = validateSafeExtraIndex(
            index = index,
            allConstraintBackingIndexOids = allTableConstraintBackingIndexOids,
            allowedColumnsByAttnum = allowedColumnsByAttnum,
        )
        if (violation == null) {
            acceptedExtraIndexes += index
        } else {
            diffs.diff(
                "extra_index",
                label,
                "runtime_subset_rule_2",
                "non-unique non-constraint btree with fixed-length built-in simple keys and allowed predicate",
                violation,
            )
        }
    }

    // 4. Extra sequences in target namespace (forbidden in BOTH Exact and RuntimeSubset).
    for (seq in projection.objects.sequences.values.sortedWith(compareBy(CatalogSequence::name, CatalogSequence::oid))) {
        if (seq.oid in structural.matchedSequenceOids) continue
        if (seq.name in retiredRelationNames) continue
        diffs.diff(
            "extra_sequence",
            seq.name,
            "exists",
            "absent (only the 7 managed sequences are allowed)",
            "present (type=${seq.typeSchema}.${seq.typeName},oid=${seq.oid})",
        )
    }

    // 5. Extra sequence ownership/attachment dependencies (forbidden in BOTH modes).
    for (dep in projection.sequenceDependencies.sortedWith(compareBy(CatalogSequenceDependency::sequenceName, CatalogSequenceDependency::tableName))) {
        if (dep in structural.matchedSequenceDependencies) continue
        diffs.diff(
            "extra_sequence_dependency",
            "${dep.sequenceName}->${dep.tableSchema}.${dep.tableName}.${dep.columnName ?: "#${dep.columnNumber}"}",
            "exists",
            "absent",
            "present (deptype=${dep.dependencyType},seqOid=${dep.sequenceOid})",
        )
    }

    // 6. Extra relations (tables, views, matviews, partitioned/foreign/unlogged tables, stray types/indexes).
    val objectDepsByRelOid = projection.objectDependencies.groupBy(CatalogObjectDependency::relationOid)
    val incomingFksByTargetOid = projection.incomingForeignKeys.groupBy(CatalogIncomingForeignKey::referencedRelationOid)
    val rulesByRelOid = projection.rules.groupBy(CatalogRule::relationOid)
    val policiesByRelOid = projection.policies.groupBy(CatalogPolicy::relationOid)
    val triggersByRelOid = projection.triggers.groupBy(CatalogTrigger::relationOid)
    val seqDepsByTableOid = projection.sequenceDependencies.groupBy(CatalogSequenceDependency::tableOid)
    val inheritanceLinksByRelOid = buildMap<Long, MutableList<CatalogInheritance>> {
        for (link in projection.inheritance) {
            getOrPut(link.childOid) { mutableListOf() } += link
            getOrPut(link.parentOid) { mutableListOf() } += link
        }
    }

    val accountedIndexOids = linkedSetOf<Long>().apply {
        addAll(structural.matchedIndexOids)
        addAll(acceptedExtraIndexes.map(CatalogIndex::oid))
    }
    val rejectedManagedExtraIndexOids = structural.extraIndexes
        .filter { it.oid !in accountedIndexOids }
        .mapTo(HashSet(), CatalogIndex::oid)
    val retiredManagedIndexOids = contract.tables.flatMap { t ->
        projection.objects.indexes[t.name].orEmpty().filter { it.name in t.retiredIndexes }.map(CatalogIndex::oid)
    }.toSet()

    for (rel in projection.objects.relations.values.sortedWith(compareBy(CatalogRelation::name, CatalogRelation::oid))) {
        if (rel.oid in matchedTableOidSet) continue
        if (rel.oid in code.matchedViewOids) continue
        if (rel.oid in structural.matchedSequenceOids) continue
        if (rel.name in retiredRelationNames) continue
        if (rel.kind == "S") continue // already handled in step 4
        if (rel.kind == "i") continue // verified after extra private tables collect their internal indexes

        if (mode == SchemaValidationMode.EXACT) {
            diffs.diff(
                "extra_relation",
                rel.name,
                "exists",
                "absent (Exact mode)",
                "present (kind=${rel.kind},persistence=${rel.persistence},oid=${rel.oid})",
            )
            continue
        }

        if (rel.kind != "r") {
            diffs.diff(
                "extra_relation",
                rel.name,
                "runtime_subset_rule_3",
                "isolated permanent private table (kind=r,persistence=p) only; views/matviews/foreign/partitioned relations forbidden",
                "present (kind=${rel.kind},persistence=${rel.persistence},oid=${rel.oid})",
            )
            continue
        }

        val tableIndexes = projection.objects.indexes[rel.name].orEmpty()
        val tableConstraints = projection.objects.constraints[rel.name].orEmpty()
        val violation = validateSafeExtraPrivateTable(
            relation = rel,
            columns = projection.objects.columns[rel.name].orEmpty(),
            constraints = tableConstraints,
            indexes = tableIndexes,
            incomingFks = incomingFksByTargetOid[rel.oid].orEmpty(),
            rules = rulesByRelOid[rel.oid].orEmpty(),
            policies = policiesByRelOid[rel.oid].orEmpty(),
            triggers = triggersByRelOid[rel.oid].orEmpty(),
            inheritanceLinks = inheritanceLinksByRelOid[rel.oid].orEmpty(),
            seqDeps = seqDepsByTableOid[rel.oid].orEmpty(),
            objectDeps = objectDepsByRelOid[rel.oid].orEmpty(),
            aclProjection = aclProjection,
            customReadOnlyRole = customReadOnlyRole,
        )
        if (violation == null) {
            acceptedExtraPrivateTables += rel
            acceptedExtraTableInternalConstraintOids += tableConstraints.map(CatalogConstraint::oid)
            accountedIndexOids += tableIndexes.map(CatalogIndex::oid)
        } else {
            diffs.diff(
                "extra_relation",
                rel.name,
                "runtime_subset_rule_3",
                "trusted-owner isolated permanent private table without inheritance/RLS/rules/sequences/out-of-bounds dependencies",
                violation,
            )
        }
    }

    // Any stray relkind='i' index in the namespace not belonging to a matched or accepted table (and not already reported).
    for (rel in projection.objects.relations.values.sortedWith(compareBy(CatalogRelation::name, CatalogRelation::oid))) {
        if (rel.kind != "i") continue
        if (rel.oid in accountedIndexOids) continue
        if (rel.oid in rejectedManagedExtraIndexOids) continue
        if (rel.oid in retiredManagedIndexOids) continue
        if (rel.name in retiredRelationNames) continue
        diffs.diff(
            "extra_index",
            rel.name,
            "exists",
            "absent",
            "stray index relation (oid=${rel.oid})",
        )
    }

    // 7. Extra incoming/external foreign keys referencing any relation in target namespace.
    for (fk in projection.incomingForeignKeys.sortedWith(compareBy(CatalogIncomingForeignKey::sourceSchema, CatalogIncomingForeignKey::sourceTable, CatalogIncomingForeignKey::name, CatalogIncomingForeignKey::oid))) {
        if (fk.oid in structural.matchedConstraintOids) continue
        if (fk.oid in acceptedExtraTableInternalConstraintOids && fk.sourceRelationOid == fk.referencedRelationOid) continue
        // Avoid duplicating an already-reported extra FK on a matched managed table when source is in target namespace.
        val alreadyReportedOnManagedSource =
            fk.sourceRelationOid in matchedTableOidSet &&
                structural.extraConstraints.any { it.oid == fk.oid }
        if (alreadyReportedOnManagedSource && fk.referencedRelationOid !in matchedTableOidSet) continue
        diffs.diff(
            "extra_foreign_key",
            "${fk.sourceSchema}.${fk.sourceTable}.${fk.name}->${fk.referencedSchema}.${fk.referencedTable}",
            "exists",
            "absent",
            "present (validated=${fk.validated},oid=${fk.oid})",
        )
    }

    // 8. Extra rewrite rules (only the 2 matched view _RETURN rules are accounted for).
    for (rule in projection.rules.sortedWith(compareBy(CatalogRule::relationName, CatalogRule::name, CatalogRule::oid))) {
        if (rule.oid in code.matchedRuleOids) continue
        diffs.diff(
            "extra_rule",
            "${rule.relationName}.${rule.name}",
            "exists",
            "absent",
            "present (eventType=${rule.eventType},instead=${rule.instead},enabled=${rule.enabled},oid=${rule.oid})",
        )
    }

    // 9. Extra RLS policies (only the 9 matched policies on the 4 RLS tables are accounted for).
    for (policy in projection.policies.sortedWith(compareBy(CatalogPolicy::relationOid, CatalogPolicy::name, CatalogPolicy::oid))) {
        if (policy.oid in code.matchedPolicyOids) continue
        val relName = relationByOid[policy.relationOid]?.name ?: "oid=${policy.relationOid}"
        // Policies on the 4 RLS tables were already reported by compareRlsPolicies; avoid double-reporting them.
        if (relName in SchemaCodeContract.RLS_ENABLED_TABLES) continue
        diffs.diff(
            "extra_rls_policy",
            "$relName.${policy.name}",
            "exists",
            "absent",
            "present (cmd=${policy.command},permissive=${policy.permissive},oid=${policy.oid})",
        )
    }

    // 10. Extra inheritance links (forbidden in BOTH modes).
    for (link in projection.inheritance.sortedWith(compareBy(CatalogInheritance::childOid, CatalogInheritance::parentOid, CatalogInheritance::sequenceNumber))) {
        val involvesMatched = link.childOid in matchedTableOidSet || link.parentOid in matchedTableOidSet ||
            link.childOid in code.matchedViewOids || link.parentOid in code.matchedViewOids
        if (involvesMatched) continue // already reported by compareTable / compareViews
        val childName = relationByOid[link.childOid]?.name ?: "oid=${link.childOid}"
        val parentName = relationByOid[link.parentOid]?.name ?: "oid=${link.parentOid}"
        diffs.diff(
            "extra_inheritance",
            "$childName->$parentName",
            "exists",
            "absent",
            "present (seq=${link.sequenceNumber},detachPending=${link.detachPending})",
        )
    }

    // 11. Extra triggers and extra functions (Rule #4 in RUNTIME_SUBSET; all forbidden in EXACT).
    val localFunctions = projection.functions.values
        .filter { it.namespaceOid == namespaceOid }
        .sortedWith(compareBy(CatalogFunction::name, CatalogFunction::identityArguments, CatalogFunction::oid))
    val localFunctionCountByName = localFunctions.groupingBy(CatalogFunction::name).eachCount()

    val extraTriggers = projection.triggers
        .filter { tg ->
            if (tg.oid in code.matchedTriggerOids) return@filter false
            // Internal FK triggers of accepted Rule #3 extra private table self-FKs are absorbed with the table.
            if (tg.internal && tg.constraintOid != 0L && tg.constraintOid in acceptedExtraTableInternalConstraintOids) {
                return@filter false
            }
            true
        }
        .sortedWith(compareBy(CatalogTrigger::relationOid, CatalogTrigger::name, CatalogTrigger::oid))

    val allTriggersByFunctionOid = projection.triggers.groupBy(CatalogTrigger::functionOid)
    val candidateExpandTriggerPairs = mutableListOf<Pair<CatalogTrigger, CatalogFunction>>()

    for (tg in extraTriggers) {
        val rel = relationByOid[tg.relationOid]
        val relName = rel?.name
            ?: listOfNotNull(tg.relationSchema, tg.relationName).takeIf { it.size == 2 }?.joinToString(".")
            ?: "oid=${tg.relationOid}"
        val label = "$relName.${tg.name}"
        if (mode == SchemaValidationMode.EXACT) {
            diffs.diff(
                "extra_trigger",
                label,
                "exists",
                "absent (Exact mode)",
                "present (internal=${tg.internal},constraintOid=${tg.constraintOid},enabled=${tg.enabled},oid=${tg.oid})",
            )
            continue
        }
        val (fn, violation) = validateSafeExpandTrigger(
            trigger = tg,
            targetRelation = rel,
            matchedBusinessTableOids = matchedBusinessTableOids,
            projection = projection,
            matchedFunctionOids = code.matchedFunctionOids,
            localFunctionCountByName = localFunctionCountByName,
        )
        if (violation == null && fn != null) {
            candidateExpandTriggerPairs += tg to fn
        } else {
            diffs.diff(
                "extra_trigger",
                label,
                "runtime_subset_rule_4",
                "kodex_expand_ ordinary BEFORE ROW DML trigger enabled O bound to independent same-owner 0-arg plpgsql invoker function",
                violation ?: "missing bound function",
            )
        }
    }

    val acceptedExpandFunctionOids = linkedSetOf<Long>()
    for ((tg, fn) in candidateExpandTriggerPairs) {
        // Count ALL triggers bound to this function across the entire catalog (including other schemas).
        val allBoundTriggers = allTriggersByFunctionOid[fn.oid].orEmpty()
        if (allBoundTriggers.size != 1 || allBoundTriggers.single().oid != tg.oid) {
            val boundSummary = allBoundTriggers
                .sortedBy(CatalogTrigger::oid)
                .joinToString(",") { bound ->
                    val targetName = relationByOid[bound.relationOid]?.name
                        ?: listOfNotNull(bound.relationSchema, bound.relationName).takeIf { it.size == 2 }?.joinToString(".")
                        ?: "oid=${bound.relationOid}"
                    "$targetName.${bound.name}"
                }
            diffs.diff(
                "extra_trigger_function",
                "${fn.name}(${fn.identityArguments})",
                "runtime_subset_rule_4.independence",
                "1 trigger binding across all schemas per independent kodex_expand_ function",
                "${allBoundTriggers.size} triggers bound ($boundSummary)",
            )
        } else {
            acceptedExpandTriggers += tg
            acceptedExpandFunctions += fn
            acceptedExpandFunctionOids += fn.oid
        }
    }

    for (fn in localFunctions) {
        if (fn.oid in code.matchedFunctionOids) continue
        if (fn.oid in acceptedExpandFunctionOids) continue
        val label = "${fn.name}(${fn.identityArguments})"
        val expected = if (mode == SchemaValidationMode.EXACT) {
            "absent (Exact mode)"
        } else {
            "absent or bound 1-to-1 to an accepted kodex_expand_ trigger (orphan/helper functions forbidden)"
        }
        diffs.diff(
            "extra_function",
            label,
            "exists",
            expected,
            "present (lang=${fn.language},returns=${fn.returnTypeSchema}.${fn.returnTypeName},secdef=${fn.securityDefiner},oid=${fn.oid})",
        )
    }

    // 12. Standalone pg_type objects in target namespace (enums, domains, ranges, multiranges,
    //     standalone composites, base/pseudo types, and non-accounted array types) — forbidden in BOTH modes.
    val accountedNonCompositeRelOids = linkedSetOf<Long>().apply {
        addAll(matchedTableOidSet)
        addAll(code.matchedViewOids)
        addAll(structural.matchedSequenceOids)
        addAll(acceptedExtraPrivateTables.map(CatalogRelation::oid))
    }
    val allNonCompositeRelOids = projection.objects.relations.values
        .filter { it.kind != "c" }
        .mapTo(HashSet(), CatalogRelation::oid)
    for (t in projection.types.sortedWith(compareBy(CatalogType::name, CatalogType::oid))) {
        val isAccountedRowCompanion = t.type == "c" && t.relationOid != 0L && t.relationKind != "c" &&
            t.relationOid in accountedNonCompositeRelOids
        val isAccountedArrayCompanion = t.isArrayCompanion && t.elementRelationOid != 0L &&
            t.elementRelationKind != "c" && t.elementRelationOid in accountedNonCompositeRelOids
        if (isAccountedRowCompanion || isAccountedArrayCompanion) continue
        // Avoid duplicating noise for auto-generated row/array companions of non-composite relations
        // already reported by extra_relation or retired_relation.
        val isReportedRelCompanion =
            (t.type == "c" && t.relationOid != 0L && t.relationKind != "c" && t.relationOid in allNonCompositeRelOids) ||
                (t.isArrayCompanion && t.elementRelationOid != 0L && t.elementRelationKind != "c" && t.elementRelationOid in allNonCompositeRelOids)
        if (isReportedRelCompanion) continue
        diffs.diff(
            "extra_type",
            t.name,
            "exists",
            "absent (only auto-generated companion types of managed/accepted relations are allowed)",
            "present (typtype=${t.type},relOid=${t.relationOid},relKind=${t.relationKind},arrayCompanion=${t.isArrayCompanion},oid=${t.oid})",
        )
    }

    // 13. Other standalone namespace objects (operators, collations, opclasses/opfamilies, conversions,
    //     extended statistics, text-search objects) — forbidden in BOTH modes.
    for (obj in projection.standaloneSchemaObjects.sortedWith(compareBy(CatalogStandaloneObject::objectClass, CatalogStandaloneObject::name, CatalogStandaloneObject::oid))) {
        diffs.diff(
            "extra_schema_object",
            "${obj.objectClass}:${obj.name}",
            "exists",
            "absent",
            "present (oid=${obj.oid})",
        )
    }

    return diffs to AcceptedRuntimeSubsetExtras(
        extraColumns = acceptedExtraColumns,
        extraIndexes = acceptedExtraIndexes,
        extraPrivateTables = acceptedExtraPrivateTables,
        extraExpandTriggers = acceptedExpandTriggers,
        extraExpandFunctions = acceptedExpandFunctions,
    )
}

private fun validateSafeExtraBusinessColumn(col: CatalogColumn): String? {
    if (col.table == SchemaVersionTableName) {
        return "schema_version must retain its exact original shape (extra column '${col.name}' forbidden)"
    }
    if (col.identity.isNotEmpty()) {
        return "identity column forbidden (identity='${col.identity}')"
    }
    if (col.generated.isNotEmpty()) {
        return "generated column forbidden (generated='${col.generated}')"
    }
    if (col.inheritanceCount != 0) {
        return "inherited column forbidden (inheritanceCount=${col.inheritanceCount})"
    }
    if (col.typeSchema != "pg_catalog" || col.typeType != "b" || col.typeBaseOid != 0L ||
        col.typeElementOid != 0L || col.typeCategory == "A" || col.type !in AllowedExtraScalarColumnTypes
    ) {
        return "must be ordinary built-in non-domain scalar type (actual=${col.typeSchema}.${col.type},typtype=${col.typeType},base=${col.typeBaseOid},cat=${col.typeCategory})"
    }
    if (col.collation !in AllowedExtraColumnCollations) {
        return "unsupported column collation '${col.collation}'"
    }
    val hasNoDefault = col.defaultTree == null && col.defaultExpr == null
    if (!col.notNull && hasNoDefault) return null
    if (hasNoDefault) {
        return "NOT NULL column without direct boolean/integer constant default is forbidden"
    }
    if (!isAllowedDirectScalarConstantDefault(col.type, col.defaultExpr)) {
        return "default '${col.defaultExpr}' is not a direct boolean or in-range int2/int4/int8 constant for type '${col.type}'"
    }
    return null
}

internal fun isAllowedDirectScalarConstantDefault(type: String, defaultExpr: String?): Boolean {
    val expr = defaultExpr ?: return false
    return when (type) {
        "bool" -> expr == "true" || expr == "false" || expr == "'true'::boolean" || expr == "'false'::boolean"
        "int2" -> parseDirectIntegerConstant(expr, "::smallint") { it.toShortOrNull() != null }
        "int4" -> parseDirectIntegerConstant(expr, "::integer") { it.toIntOrNull() != null }
        "int8" -> parseDirectIntegerConstant(expr, "::bigint") { it.toLongOrNull() != null }
        else -> false
    }
}

private fun parseDirectIntegerConstant(
    expr: String,
    selfTypeCastSuffix: String,
    inRange: (String) -> Boolean,
): Boolean {
    val hasCast = expr.endsWith(selfTypeCastSuffix)
    val core = if (hasCast) expr.removeSuffix(selfTypeCastSuffix) else expr
    if (core.isEmpty()) return false
    val digits = when {
        hasCast && core.length >= 3 && core.first() == '\'' && core.last() == '\'' -> {
            val inner = core.substring(1, core.length - 1)
            if (!DecimalIntegerRegex.matches(inner)) return false
            inner
        }
        core.length >= 4 && core.first() == '(' && core.last() == ')' -> {
            val inner = core.substring(1, core.length - 1)
            if (!NegativeIntegerRegex.matches(inner)) return false
            inner
        }
        DecimalIntegerRegex.matches(core) -> core
        else -> return false
    }
    return inRange(digits)
}

private fun validateSafeExtraIndex(
    index: CatalogIndex,
    allConstraintBackingIndexOids: Set<Long>,
    allowedColumnsByAttnum: Map<Int, CatalogColumn>,
): String? {
    if (index.table == SchemaVersionTableName) {
        return "extra indexes on schema_version are forbidden"
    }
    if (index.method != "btree") {
        return "only btree indexes are allowed (actual='${index.method}')"
    }
    if (index.unique || index.primary || index.exclusion || index.oid in allConstraintBackingIndexOids) {
        return "unique, primary, exclusion, or constraint-backed indexes are forbidden (unique=${index.unique},primary=${index.primary},exclusion=${index.exclusion})"
    }
    if (index.includeColumns.isNotEmpty() || index.attributeCount != index.keyCount) {
        return "INCLUDE columns are forbidden (keyCount=${index.keyCount},attributeCount=${index.attributeCount})"
    }
    if (index.keyCount <= 0 || index.keySlots.size != index.keyCount) {
        return "invalid key slot count (keyCount=${index.keyCount},slots=${index.keySlots.size})"
    }
    for (slot in index.keySlots) {
        if (slot.attributeNumber <= 0 || slot.column == null || slot.expression != null) {
            return "expression index keys are forbidden at slot ${slot.ordinal} (expr=${slot.expression})"
        }
        val col = allowedColumnsByAttnum[slot.attributeNumber]
            ?: return "key slot ${slot.ordinal} references non-allowed column attnum=${slot.attributeNumber}"
        if (col.typeSchema != "pg_catalog" || col.typeType != "b" || col.typeBaseOid != 0L ||
            col.typeElementOid != 0L || col.typeCategory == "A" || col.typeLength <= 0 ||
            col.type !in AllowedFixedLengthIndexKeyTypes
        ) {
            return "key slot ${slot.ordinal} column '${col.name}' must be a built-in fixed-length scalar type (actual=${col.typeSchema}.${col.type},typlen=${col.typeLength},typtype=${col.typeType})"
        }
        if (slot.collation != CollationKind.None) {
            return "key slot ${slot.ordinal} must not specify collation (actual=${slot.collation})"
        }
        val op = slot.opclass
        if (op.schema != "pg_catalog" || op.methodOid != index.methodOid || !op.default ||
            op.keyTypeOid == 0L || op.inputTypeOid != op.keyTypeOid
        ) {
            return "key slot ${slot.ordinal} must use default pg_catalog btree opclass for exact key type (actual=${op.schema}.${op.name},default=${op.default},inputOid=${op.inputTypeOid},keyOid=${op.keyTypeOid})"
        }
    }
    val predicate = index.predicate
    if (predicate != null) {
        val colsBySqlName = allowedColumnsByAttnum.values.associateBy(CatalogColumn::sqlName)
        if (!isAllowedPartialIndexPredicate(predicate, colsBySqlName)) {
            return "partial index predicate '$predicate' is outside the allowed Rule #2 forms"
        }
    }
    return null
}

/**
 * Matches only the three complete `pg_catalog, pg_temp`-deparsed partial index predicate forms:
 * 1. Bare built-in `bool` column: `col` or `(col)`
 * 2. Single column null test: `col IS NULL` / `col IS NOT NULL` (optionally wrapped in outer parens)
 * 3. Default/C collation `text` column with built-in `=` or `<>` against a plain single-quoted
 *    text literal (`'...'::text` or `'...'::pg_catalog.text`, optionally wrapped in outer parens).
 */
internal fun isAllowedPartialIndexPredicate(
    predicate: String,
    columnsBySqlName: Map<String, CatalogColumn>,
): Boolean {
    val expr = unwrapSingleOuterParens(predicate.trim())
    if (expr.isEmpty()) return false

    // Form 1: bare boolean column.
    columnsBySqlName[expr]?.let { col ->
        return col.typeSchema == "pg_catalog" && col.type == "bool" && col.typeType == "b" && col.typeBaseOid == 0L
    }

    // Form 2: <col> IS NULL / <col> IS NOT NULL.
    if (expr.endsWith(" IS NULL")) {
        val colIdent = expr.removeSuffix(" IS NULL")
        return colIdent in columnsBySqlName
    }
    if (expr.endsWith(" IS NOT NULL")) {
        val colIdent = expr.removeSuffix(" IS NOT NULL")
        return colIdent in columnsBySqlName
    }

    // Form 3: <text_col> = <plain_text_literal> or <text_col> <> <plain_text_literal> (or symmetric).
    for (op in listOf(" = ", " <> ")) {
        val idx = findTopLevelOperator(expr, op) ?: continue
        val left = expr.substring(0, idx)
        val right = expr.substring(idx + op.length)
        if (isDefaultOrCTextColumn(columnsBySqlName[left]) && isPlainTextLiteral(right)) return true
        if (isPlainTextLiteral(left) && isDefaultOrCTextColumn(columnsBySqlName[right])) return true
    }
    return false
}

private fun unwrapSingleOuterParens(value: String): String {
    if (value.length < 2 || value.first() != '(' || value.last() != ')') return value
    var depth = 0
    var inSingleQuote = false
    var inDoubleQuote = false
    var i = 0
    while (i < value.length) {
        val ch = value[i]
        when {
            inSingleQuote -> {
                if (ch == '\'') {
                    if (i + 1 < value.length && value[i + 1] == '\'') i++ else inSingleQuote = false
                }
            }
            inDoubleQuote -> {
                if (ch == '"') {
                    if (i + 1 < value.length && value[i + 1] == '"') i++ else inDoubleQuote = false
                }
            }
            ch == '\'' -> inSingleQuote = true
            ch == '"' -> inDoubleQuote = true
            ch == '(' -> depth++
            ch == ')' -> {
                depth--
                if (depth == 0 && i < value.length - 1) return value
            }
        }
        i++
    }
    return if (depth == 0 && !inSingleQuote && !inDoubleQuote) {
        value.substring(1, value.length - 1)
    } else {
        value
    }
}

private fun findTopLevelOperator(expr: String, operator: String): Int? {
    var depth = 0
    var inSingleQuote = false
    var inDoubleQuote = false
    var found: Int? = null
    var i = 0
    while (i < expr.length) {
        val ch = expr[i]
        when {
            inSingleQuote -> {
                if (ch == '\'') {
                    if (i + 1 < expr.length && expr[i + 1] == '\'') i++ else inSingleQuote = false
                }
            }
            inDoubleQuote -> {
                if (ch == '"') {
                    if (i + 1 < expr.length && expr[i + 1] == '"') i++ else inDoubleQuote = false
                }
            }
            ch == '\'' -> inSingleQuote = true
            ch == '"' -> inDoubleQuote = true
            ch == '(' -> depth++
            ch == ')' -> depth--
            depth == 0 && expr.startsWith(operator, i) -> {
                if (found != null) return null // reject compound expressions with multiple operators
                found = i
                i += operator.length - 1
            }
        }
        i++
    }
    return if (depth == 0 && !inSingleQuote && !inDoubleQuote) found else null
}

private fun isDefaultOrCTextColumn(col: CatalogColumn?): Boolean =
    col != null &&
        col.typeSchema == "pg_catalog" &&
        col.type == "text" &&
        col.typeType == "b" &&
        col.typeBaseOid == 0L &&
        (col.collation == CollationKind.Default || col.collation == CollationKind.C)

private fun isPlainTextLiteral(token: String): Boolean {
    if (token.length < 2 || token.first() != '\'') return false
    var i = 1
    while (i < token.length) {
        if (token[i] == '\'') {
            if (i + 1 < token.length && token[i + 1] == '\'') {
                i += 2
                continue
            }
            val suffix = token.substring(i + 1)
            return suffix.isEmpty() || suffix == "::text" || suffix == "::pg_catalog.text"
        }
        i++
    }
    return false
}

private fun validateSafeExtraPrivateTable(
    relation: CatalogRelation,
    columns: List<CatalogColumn>,
    constraints: List<CatalogConstraint>,
    indexes: List<CatalogIndex>,
    incomingFks: List<CatalogIncomingForeignKey>,
    rules: List<CatalogRule>,
    policies: List<CatalogPolicy>,
    triggers: List<CatalogTrigger>,
    inheritanceLinks: List<CatalogInheritance>,
    seqDeps: List<CatalogSequenceDependency>,
    objectDeps: List<CatalogObjectDependency>,
    aclProjection: SchemaAclProjection?,
    customReadOnlyRole: String?,
): String? {
    if (relation.persistence != "p") {
        return "extra private table must be permanent (persistence='${relation.persistence}')"
    }
    if (aclProjection == null) {
        return "ACL projection is required to verify trusted owner and privileges for extra private table '${relation.name}'"
    }
    val ownerRole = aclProjection.rolesByOid[relation.ownerOid]
        ?: return "owner role oid=${relation.ownerOid} missing from ACL projection"
    val isReaderOwner = ownerRole.name == DefaultReadOnlyRoleName ||
        (customReadOnlyRole != null && ownerRole.name == customReadOnlyRole)
    if (isReaderOwner || (!ownerRole.isSuperuser && !aclProjection.isSchemaOwner(ownerRole.oid))) {
        return "untrusted table owner '${ownerRole.name}' (oid=${ownerRole.oid})"
    }
    if (inheritanceLinks.isNotEmpty()) {
        return "inheritance is forbidden on extra private table"
    }
    if (relation.rowSecurity || relation.forceRowSecurity || policies.isNotEmpty()) {
        return "RLS and policies are forbidden on extra private table"
    }
    if (rules.isNotEmpty()) {
        return "rules are forbidden on extra private table (${rules.map(CatalogRule::name).sorted()})"
    }
    if (seqDeps.isNotEmpty()) {
        return "extra sequences are forbidden on extra private table (${seqDeps.map(CatalogSequenceDependency::sequenceName).sorted()})"
    }
    for (col in columns) {
        if (col.identity.isNotEmpty()) {
            return "identity column '${col.name}' creates an extra sequence"
        }
        if (col.inheritanceCount != 0) {
            return "inherited column '${col.name}' is forbidden"
        }
        if (col.typeSchema != "pg_catalog" || col.typeType != "b" || col.typeBaseOid != 0L) {
            return "column '${col.name}' must use built-in non-domain pg_catalog type (actual=${col.typeSchema}.${col.type},typtype=${col.typeType})"
        }
        if (col.collation !in AllowedExtraColumnCollations) {
            return "column '${col.name}' uses unsupported collation '${col.collation}'"
        }
    }
    val internalConstraintOids = linkedSetOf<Long>()
    for (k in constraints) {
        if (k.parentOid != 0L) {
            return "inherited constraint '${k.name}' is forbidden"
        }
        when (k.type) {
            "p", "u", "c" -> internalConstraintOids += k.oid
            "f" -> {
                if (k.referencedRelationOid != relation.oid) {
                    return "cross-table foreign key '${k.name}' (refOid=${k.referencedRelationOid}) is forbidden"
                }
                internalConstraintOids += k.oid
            }
            else -> return "unsupported constraint '${k.name}' (type=${k.type})"
        }
    }
    val externalIncoming = incomingFks.filter { it.sourceRelationOid != relation.oid }
    if (externalIncoming.isNotEmpty()) {
        return "external incoming FKs are forbidden (${externalIncoming.map { "${it.sourceSchema}.${it.sourceTable}.${it.name}" }.sorted()})"
    }
    val nonInternalTriggers = triggers.filterNot { it.internal && it.constraintOid in internalConstraintOids }
    if (nonInternalTriggers.isNotEmpty()) {
        return "user triggers are forbidden on extra private table (${nonInternalTriggers.map(CatalogTrigger::name).sorted()})"
    }
    val ownIndexOids = indexes.mapTo(HashSet(), CatalogIndex::oid)
    for (idx in indexes) {
        for (slot in idx.keySlots) {
            if (slot.opclass.schema != "pg_catalog" || slot.collation !in AllowedExtraColumnCollations) {
                return "index '${idx.name}' slot ${slot.ordinal} uses non-builtin opclass or collation (${slot.opclass.schema}.${slot.opclass.name}, ${slot.collation})"
            }
        }
    }
    for (dep in objectDeps) {
        val internalToTable = when (dep.refClass) {
            "pg_class" -> dep.refOid == relation.oid || dep.refOid in ownIndexOids
            "pg_type" -> dep.refTypeRelId == relation.oid || dep.refTypeElementRelId == relation.oid
            "pg_constraint" -> dep.refConstraintRelId == relation.oid
            else -> false
        }
        if (!internalToTable) {
            return "out-of-bounds dependency from ${dep.objectClass}(oid=${dep.objectOid}) to ${dep.refClass} ${dep.refNamespace ?: "<global>"}.${dep.refName ?: dep.refOid}(oid=${dep.refOid},deptype=${dep.dependencyType})"
        }
    }
    return null
}

private fun validateSafeExpandTrigger(
    trigger: CatalogTrigger,
    targetRelation: CatalogRelation?,
    matchedBusinessTableOids: Set<Long>,
    projection: CatalogProjection,
    matchedFunctionOids: Set<Long>,
    localFunctionCountByName: Map<String, Int>,
): Pair<CatalogFunction?, String?> {
    if (targetRelation == null || targetRelation.oid !in matchedBusinessTableOids || targetRelation.kind != "r") {
        return null to "must attach to a matched managed business table (not schema_version, view, or extra table)"
    }
    if (!trigger.name.startsWith(ExpandPrefix) || trigger.name.length == ExpandPrefix.length) {
        return null to "trigger name '${trigger.name}' must start with '$ExpandPrefix'"
    }
    if (trigger.internal || trigger.constraintOid != 0L || trigger.deferrable || trigger.initiallyDeferred) {
        return null to "must be an ordinary non-internal non-constraint non-deferrable trigger"
    }
    if (trigger.enabled != "O") {
        return null to "trigger must be enabled='O' (actual='${trigger.enabled}')"
    }
    val isBeforeRowDml = (trigger.type and TriggerBitRow) != 0 &&
        (trigger.type and TriggerBitBefore) != 0 &&
        (trigger.type and ExpandTriggerDmlMask) != 0 &&
        (trigger.type and AllowedExpandTriggerMask.inv()) == 0
    if (!isBeforeRowDml) {
        return null to "trigger must be BEFORE ROW DML (INSERT/UPDATE/DELETE) only (actual tgtype=${trigger.type})"
    }
    if (trigger.argumentsHex.isNotEmpty()) {
        return null to "trigger must take zero arguments (argumentsHex=${trigger.argumentsHex})"
    }
    if (trigger.attributes.isNotEmpty()) {
        return null to "trigger must not use column filter (attributes=${trigger.attributes})"
    }
    if (trigger.conditionTree != null || trigger.definitionWithCondition != null) {
        return null to "trigger must not declare a WHEN clause"
    }
    if (trigger.oldTable != null || trigger.newTable != null) {
        return null to "trigger must not declare transition tables (old=${trigger.oldTable},new=${trigger.newTable})"
    }

    val fn = projection.functions[trigger.functionOid]
        ?: return null to "bound trigger function oid=${trigger.functionOid} missing from projection"
    if (fn.namespaceOid != projection.objects.namespaceOid) {
        return null to "bound function '${fn.schema}.${fn.name}' must reside in target schema '${projection.objects.schema}'"
    }
    if (fn.oid in matchedFunctionOids) {
        return null to "trigger must bind an independent kodex_expand_ function, not managed function '${fn.name}'"
    }
    if (!fn.name.startsWith(ExpandPrefix) || fn.name.length == ExpandPrefix.length) {
        return null to "bound function name '${fn.name}' must start with '$ExpandPrefix'"
    }
    if ((localFunctionCountByName[fn.name] ?: 0) != 1) {
        return null to "overloaded kodex_expand_ function '${fn.name}' is forbidden"
    }
    if (fn.shadowsPgCatalog) {
        return null to "function '${fn.name}' shadows a pg_catalog function"
    }
    if (fn.ownerOid != targetRelation.ownerOid) {
        return null to "bound function owner (${fn.ownerOid}) must match table '${targetRelation.name}' owner (${targetRelation.ownerOid})"
    }
    if (fn.argumentTypeOids.isNotEmpty() || fn.identityArguments.isNotEmpty()) {
        return null to "bound function must take zero arguments (actual='${fn.identityArguments}')"
    }
    if (fn.language != "plpgsql" || fn.kind != "f") {
        return null to "bound function must be plpgsql ordinary function (lang=${fn.language},kind=${fn.kind})"
    }
    if (fn.returnsSet || fn.returnTypeSchema != "pg_catalog" || fn.returnTypeName != "trigger") {
        return null to "bound function must return pg_catalog.trigger (actual=${fn.returnTypeSchema}.${fn.returnTypeName},set=${fn.returnsSet})"
    }
    if (fn.securityDefiner) {
        return null to "bound function must be SECURITY INVOKER"
    }
    if (fn.sqlBody != null) {
        return null to "bound plpgsql function must have null prosqlbody"
    }
    if (fn.config != listOf(FixedExpandFunctionSearchPath)) {
        return null to "bound function must pin proconfig=[$FixedExpandFunctionSearchPath] (actual=${fn.config})"
    }
    return fn to null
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
