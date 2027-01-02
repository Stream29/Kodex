package io.github.stream29.kodex.app.backend.persistence.schema

/**
 * Pure comparator between [CatalogProjection] and the hand-written expectations in
 * [SchemaCodeContract].
 *
 * Scope:
 * - Functions, normalized `prosrc` SHA-256 allowlists, `proconfig` `search_path` rules, and overloads.
 * - Triggers (required user triggers, retired legacy catalog/subagent triggers, `schema_version`
 *   trigger prohibition, and internal FK trigger states).
 * - Read-only views (ordered columns, non-updatability, `security_invoker`/`security_barrier`, definitions).
 * - Table-level `relkind`, `relpersistence`, RLS/FORCE RLS, inheritance prohibition, retired projection
 *   relations, and policy presence.
 * - Closed 9-policy set on the 4 RLS-enabled tables.
 *
 * Explicit honesty & non-guessing rules:
 * - Trigger `WHEN` clauses pinned by `ExactTriggerDef` compare the full verbatim
 *   `pg_get_triggerdef(oid, false)` definition (never existence-only or substring fragments).
 * - Function ownership (`#3788:37013`): ONLY the 4 v29 functions assert `proowner == users.relowner`
 *   ([SchemaCodeContract.FunctionOwnerExpectation.MatchesRelationOwner]); the other 9 required
 *   functions use per-object `pg_has_role(roleOid, proowner, 'USAGE')` in the ACL matrix without
 *   adding new startup owner equalities, with co-created reference provenance exposed separately via
 *   [diagnoseFunctionOwnerProvenance].
 * - Legacy projection objects (`catalog_owner_revision`, `subagent_directory`, their 7 functions,
 *   and their 11 triggers) are hard-cut under R5 M4 and unconditionally rejected by
 *   [compareRetiredCodeObjects].
 * - View definitions (`PG54-SIX-27`, `#3788:37014:1`): always require a non-empty `pg_get_viewdef`
 *   projection under the controlled target `search_path`; `PostgresLikePredicates` enforces exact
 *   PostgreSQL `LIKE` / `NOT LIKE` semantics (where `_` matches any single code point, never
 *   weakened to literal substring containment); `NonNullProjectionUnpinnedText` preserves baseline
 *   metadata checks without adding full-text constraints.
 * - Any pending contract items (`PendingPg17Observation`, `RequiredPendingExactDeparse`,
 *   `ExistingFragmentsPendingExactObservation`, and `pendingPg17Confirmation = true`) always emit
 *   explicit [SchemaDifference] records rather than passing silently.
 * - Use PostgreSQL's identifier spelling and type namespace, not search-path-dependent guesses.
 * - Does not define `SchemaDifference` (provided by sibling `SchemaContract.kt`).
 * - Does not touch ACLs, role grants, `aclexplode`, or privilege execution.
 */
internal data class FunctionOwnerProvenanceDiagnostic(
    val functionName: String,
    val identityArguments: String,
    val functionOid: Long,
    val functionOwnerOid: Long,
    val policyKind: String,
    val coCreatedReferenceRelation: String?,
    val referenceRelationOwnerOid: Long?,
    val matchesReferenceOwner: Boolean?,
    val note: String,
)

internal data class CodeMatchResult(
    val requiredDifferences: List<SchemaDifference>,
    val matchedFunctionOids: Set<Long>,
    val matchedTriggerOids: Set<Long>,
    val matchedTriggerConstraintOids: Set<Long> = emptySet(),
    val matchedViewOids: Set<Long>,
    val matchedPolicyOids: Set<Long>,
    val matchedRuleOids: Set<Long>,
)

internal fun compareSchemaCode(projection: CatalogProjection): List<SchemaDifference> =
    compareSchemaCodeWithMatches(projection).requiredDifferences

internal fun compareSchemaCodeCore(projection: CatalogProjection): CodeMatchResult {
    val diffs = mutableListOf<SchemaDifference>()
    val matchedFunctionOids = linkedSetOf<Long>()
    val matchedTriggerOids = linkedSetOf<Long>()
    val matchedTriggerConstraintOids = linkedSetOf<Long>()
    val matchedViewOids = linkedSetOf<Long>()
    val matchedPolicyOids = linkedSetOf<Long>()
    val matchedRuleOids = linkedSetOf<Long>()

    compareFunctions(projection, SchemaCodeContract.REQUIRED_FUNCTIONS, matchedFunctionOids, diffs)
    compareTriggers(projection, SchemaCodeContract.REQUIRED_TRIGGERS, matchedTriggerOids, matchedTriggerConstraintOids, diffs)
    compareRetiredCodeObjects(projection, diffs)
    compareViews(projection, SchemaCodeContract.REQUIRED_VIEWS, matchedViewOids, matchedRuleOids, diffs)
    compareTableSecurity(projection, SchemaCodeContract.TABLE_SECURITY_CONTRACTS, diffs)
    compareRlsPolicies(projection, SchemaCodeContract.REQUIRED_RLS_POLICIES, matchedPolicyOids, diffs)

    return CodeMatchResult(
        requiredDifferences = diffs,
        matchedFunctionOids = matchedFunctionOids,
        matchedTriggerOids = matchedTriggerOids,
        matchedTriggerConstraintOids = matchedTriggerConstraintOids,
        matchedViewOids = matchedViewOids,
        matchedPolicyOids = matchedPolicyOids,
        matchedRuleOids = matchedRuleOids,
    )
}

internal fun completeSchemaCodeWithForeignKeyTriggers(
    projection: CatalogProjection,
    base: CodeMatchResult,
    matchedConstraintOids: Set<Long>,
): CodeMatchResult {
    val diffs = base.requiredDifferences.toMutableList()
    val matchedTriggerOids = base.matchedTriggerOids.toMutableSet()
    compareForeignKeyInternalTriggers(projection, matchedConstraintOids, matchedTriggerOids, diffs)
    return base.copy(
        requiredDifferences = diffs,
        matchedTriggerOids = matchedTriggerOids,
    )
}

internal fun compareSchemaCodeWithMatches(
    projection: CatalogProjection,
    matchedConstraintOids: Set<Long> = emptySet(),
): CodeMatchResult = completeSchemaCodeWithForeignKeyTriggers(
    projection = projection,
    base = compareSchemaCodeCore(projection),
    matchedConstraintOids = matchedConstraintOids,
)

/**
 * Pure read-only provenance diagnostic for managed function `proowner` OIDs (`#3788:37013`).
 *
 * Separates co-created relation provenance from effective runtime ownership/privileges (which are
 * verified per object via `pg_has_role(roleOid, proowner, 'USAGE')` in `SchemaAclProjection` /
 * `SchemaWriterPrivileges`). Never triggers startup rejection or auto-exemption on drift.
 */
internal fun diagnoseFunctionOwnerProvenance(
    projection: CatalogProjection,
): List<FunctionOwnerProvenanceDiagnostic> = buildList {
    val namespaceOid = projection.objects.namespaceOid
    val localFunctions = projection.functions.values.filter { it.namespaceOid == namespaceOid }
    val allContracts = SchemaCodeContract.REQUIRED_FUNCTIONS

    for (contract in allContracts) {
        val matches = localFunctions
            .filter { it.name == contract.name && it.identityArguments == contract.identityArguments }
            .sortedBy { it.oid }
        for (fn in matches) {
            when (val ownerExpectation = contract.ownerExpectation) {
                is SchemaCodeContract.FunctionOwnerExpectation.MatchesRelationOwner -> {
                    val refRel = projection.objects.relations[ownerExpectation.relationName]
                    add(
                        FunctionOwnerProvenanceDiagnostic(
                            functionName = fn.name,
                            identityArguments = fn.identityArguments,
                            functionOid = fn.oid,
                            functionOwnerOid = fn.ownerOid,
                            policyKind = "hard_relation_owner_equality",
                            coCreatedReferenceRelation = ownerExpectation.relationName,
                            referenceRelationOwnerOid = refRel?.ownerOid,
                            matchesReferenceOwner = refRel?.let { fn.ownerOid == it.ownerOid },
                            note = "Hard startup equality against '${ownerExpectation.relationName}.relowner' (v29).",
                        ),
                    )
                }
                is SchemaCodeContract.FunctionOwnerExpectation.PerObjectAclOwner -> {
                    val refName = ownerExpectation.coCreatedReferenceRelation
                    val refRel = refName?.let(projection.objects.relations::get)
                    add(
                        FunctionOwnerProvenanceDiagnostic(
                            functionName = fn.name,
                            identityArguments = fn.identityArguments,
                            functionOid = fn.oid,
                            functionOwnerOid = fn.ownerOid,
                            policyKind = "per_object_acl_usage",
                            coCreatedReferenceRelation = refName,
                            referenceRelationOwnerOid = refRel?.ownerOid,
                            matchesReferenceOwner = refRel?.let { fn.ownerOid == it.ownerOid },
                            note = ownerExpectation.provenanceNote,
                        ),
                    )
                }
            }
        }
    }
}

private const val SchemaVersionRelation = "schema_version"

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

private fun functionDisplayName(name: String, identityArguments: String): String =
    "$name($identityArguments)"

private fun compareFunctions(
    projection: CatalogProjection,
    contracts: List<SchemaCodeContract.FunctionContract>,
    matchedFunctionOids: MutableSet<Long>,
    out: MutableList<SchemaDifference>,
) {
    val namespaceOid = projection.objects.namespaceOid
    val localFunctions = projection.functions.values.filter { it.namespaceOid == namespaceOid }
    val expectedKeysByName = contracts.groupBy(
        keySelector = { it.name },
        valueTransform = { it.identityArguments },
    ).mapValues { (_, argsList) -> argsList.toSet() }

    for (contract in contracts) {
        val label = functionDisplayName(contract.name, contract.identityArguments)
        val matches = localFunctions.filter {
            it.name == contract.name && it.identityArguments == contract.identityArguments
        }
        when (matches.size) {
            0 -> {
                out.diff("function", label, "exists", "present", "missing")
                continue
            }
            1 -> Unit
            else -> {
                out.diff(
                    "function",
                    label,
                    "uniqueness",
                    "1 matching function",
                    "${matches.size} matching functions (oids=${matches.map { it.oid }.sorted()})",
                )
                continue
            }
        }
        val single = matches.single()
        matchedFunctionOids += single.oid
        compareSingleFunction(projection, contract, single, label, out)
    }

    // Match the closed proname count behavior of cloud-v29-isolation.sql:74-76 and
    // cloud-v29-verify.sql:58-59: reject unexpected overloads for managed function names.
    for (fn in localFunctions.sortedWith(compareBy({ it.name }, { it.identityArguments }, { it.oid }))) {
        val allowedArgSets = expectedKeysByName[fn.name] ?: continue
        if (fn.identityArguments !in allowedArgSets) {
            out.diff(
                "function",
                functionDisplayName(fn.name, fn.identityArguments),
                "unexpected_overload",
                "only identity arguments in ${allowedArgSets.sorted()}",
                "present (oid=${fn.oid})",
            )
        }
    }
}

private fun compareSingleFunction(
    projection: CatalogProjection,
    contract: SchemaCodeContract.FunctionContract,
    actual: CatalogFunction,
    label: String,
    out: MutableList<SchemaDifference>,
) {
    if (actual.arguments != contract.fullArguments) {
        out.diff("function", label, "arguments", contract.fullArguments, actual.arguments)
    }

    val typeName = if (contract.returnType == "boolean") "bool" else contract.returnType
    if (actual.returnTypeSchema != "pg_catalog" || actual.returnTypeName != typeName) {
        out.diff("function", label, "prorettype", "pg_catalog.$typeName", "${actual.returnTypeSchema}.${actual.returnTypeName}")
    }
    val expectedResult = contract.resultSignature ?: if (contract.returnsSet) {
        "SETOF ${contract.returnType}"
    } else {
        contract.returnType
    }
    if (actual.result != expectedResult) {
        out.diff("function", label, "result", expectedResult, actual.result ?: "null")
    }
    if (actual.returnsSet != contract.returnsSet) {
        out.diff("function", label, "returns_set", contract.returnsSet.toString(), actual.returnsSet.toString())
    }
    if (actual.language != contract.language) {
        out.diff("function", label, "language", contract.language, actual.language)
    }
    if (actual.kind != contract.kind.toString()) {
        out.diff("function", label, "kind", contract.kind.toString(), actual.kind)
    }
    if (actual.volatility != contract.volatility.toString()) {
        out.diff("function", label, "volatility", contract.volatility.toString(), actual.volatility)
    }
    if (actual.parallel != contract.parallel.toString()) {
        out.diff("function", label, "parallel", contract.parallel.toString(), actual.parallel)
    }
    if (actual.securityDefiner != contract.securityDefiner) {
        out.diff("function", label, "security_definer", contract.securityDefiner.toString(), actual.securityDefiner.toString())
    }
    if (actual.leakProof != contract.leakproof) {
        out.diff("function", label, "leakproof", contract.leakproof.toString(), actual.leakProof.toString())
    }
    if (actual.strict != contract.strict) {
        out.diff("function", label, "strict", contract.strict.toString(), actual.strict.toString())
    }
    if (contract.requireNullSqlBody && actual.sqlBody != null) {
        out.diff("function", label, "sql_body", "null", actual.sqlBody)
    }

    when (val ownerExpectation = contract.ownerExpectation) {
        is SchemaCodeContract.FunctionOwnerExpectation.MatchesRelationOwner -> {
            val relation = projection.objects.relations[ownerExpectation.relationName]
            if (relation == null) {
                out.diff(
                    "function",
                    label,
                    "owner",
                    "owner of '${ownerExpectation.relationName}'",
                    "relation '${ownerExpectation.relationName}' missing (function ownerOid=${actual.ownerOid})",
                )
            } else if (actual.ownerOid != relation.ownerOid) {
                out.diff(
                    "function",
                    label,
                    "owner",
                    "ownerOid=${relation.ownerOid} (same as '${ownerExpectation.relationName}')",
                    "ownerOid=${actual.ownerOid}",
                )
            }
        }
        is SchemaCodeContract.FunctionOwnerExpectation.PerObjectAclOwner -> {
            // #3788:37013: no startup equality against co-created relation owner; effective ownership
            // is evaluated per object via pg_has_role(roleOid, proowner, 'USAGE') in the ACL matrix.
            if (actual.ownerOid <= 0L) {
                out.diff(
                    "function",
                    label,
                    "owner",
                    "valid positive pg_proc.proowner OID",
                    "ownerOid=${actual.ownerOid}",
                )
            }
        }
    }

    compareFunctionProconfig(projection.objects.sqlSchema, contract.proconfigExpectation, actual.config, label, out)

    when (val bodyPolicy = contract.bodyHashPolicy) {
        is SchemaCodeContract.FunctionBodyHashPolicy.ExactOneOf -> {
            if (actual.sourceSha256 !in bodyPolicy.allowedHexDigests) {
                out.diff(
                    "function",
                    label,
                    "source_sha256",
                    bodyPolicy.allowedHexDigests.sorted().joinToString(" | "),
                    actual.sourceSha256,
                )
            }
        }
        is SchemaCodeContract.FunctionBodyHashPolicy.UnpinnedByContract -> Unit
        is SchemaCodeContract.FunctionBodyHashPolicy.PendingPg17Observation -> {
            out.diff(
                "function",
                label,
                "body_hash_policy_pending",
                "PG17-verified SHA-256 policy",
                "pending (observed sha256=${actual.sourceSha256}): ${bodyPolicy.reason}",
            )
        }
    }
}

private fun compareFunctionProconfig(
    formattedSchema: String,
    expectation: SchemaCodeContract.ProconfigExpectation,
    actualConfig: List<String>?,
    label: String,
    out: MutableList<SchemaDifference>,
) {
    when (expectation) {
        is SchemaCodeContract.ProconfigExpectation.ExactSingleSearchPathOneOf -> {
            val expectedEntries = expectation.allowed.map { listOf(it.render(formattedSchema)) }
            if (actualConfig == null || expectedEntries.none { it == actualConfig }) {
                out.diff(
                    "function",
                    label,
                    "proconfig",
                    expectedEntries.joinToString(" | ") { it.toString() },
                    actualConfig?.toString() ?: "null",
                )
            }
            if (expectation.pendingPg17Confirmation) {
                val detail = expectation.note?.let { ": $it" }.orEmpty()
                out.diff(
                    "function",
                    label,
                    "proconfig_confirmation_pending",
                    "PG17-confirmed search_path policy",
                    "pending (actual proconfig=$actualConfig)$detail",
                )
            }
        }
        is SchemaCodeContract.ProconfigExpectation.ContainsSearchPathEntry -> {
            val hasSearchPath = actualConfig?.any { it.startsWith("search_path=") } == true
            if (!hasSearchPath) {
                out.diff(
                    "function",
                    label,
                    "proconfig",
                    "contains entry starting with 'search_path=' (${expectation.note})",
                    actualConfig?.toString() ?: "null",
                )
            }
        }
    }
}

private fun compareTriggers(
    projection: CatalogProjection,
    contracts: List<SchemaCodeContract.TriggerContract>,
    matchedTriggerOids: MutableSet<Long>,
    matchedTriggerConstraintOids: MutableSet<Long>,
    out: MutableList<SchemaDifference>,
) {
    for (contract in contracts) {
        val label = "${contract.table}.${contract.name}"
        val relation = projection.objects.relations[contract.table]
        if (relation == null) {
            out.diff("trigger", label, "exists", "present on '${contract.table}'", "table '${contract.table}' missing")
            continue
        }
        val matches = projection.triggers.filter { it.relationOid == relation.oid && it.name == contract.name }
        val actual = when (matches.size) {
            0 -> {
                out.diff("trigger", label, "exists", "present", "missing")
                continue
            }
            1 -> matches.single()
            else -> {
                out.diff(
                    "trigger",
                    label,
                    "uniqueness",
                    "1 matching trigger",
                    "${matches.size} matching triggers (oids=${matches.map { it.oid }.sorted()})",
                )
                continue
            }
        }
        matchedTriggerOids += actual.oid
        compareSingleTrigger(projection, contract, relation, actual, label, matchedTriggerConstraintOids, out)
    }
}

private fun compareSingleTrigger(
    projection: CatalogProjection,
    contract: SchemaCodeContract.TriggerContract,
    relation: CatalogRelation,
    actual: CatalogTrigger,
    label: String,
    matchedTriggerConstraintOids: MutableSet<Long>,
    out: MutableList<SchemaDifference>,
) {
    if (actual.internal != contract.isInternal) {
        out.diff("trigger", label, "internal", contract.isInternal.toString(), actual.internal.toString())
    }
    val actualIsConstraint = actual.constraintOid != 0L
    if (actualIsConstraint != contract.isConstraintTrigger) {
        out.diff(
            "trigger",
            label,
            "is_constraint_trigger",
            contract.isConstraintTrigger.toString(),
            "$actualIsConstraint (constraintOid=${actual.constraintOid})",
        )
    } else if (contract.isConstraintTrigger && actual.constraintOid != 0L) {
        val backing = projection.objects.constraints[contract.table]
            .orEmpty()
            .singleOrNull { it.oid == actual.constraintOid }
        if (backing == null) {
            out.diff(
                "trigger",
                label,
                "backing_constraint",
                "contype='t' constraint oid=${actual.constraintOid} on '${contract.table}'",
                "missing",
            )
        } else {
            var backingValid = true
            if (backing.relationOid != relation.oid) {
                backingValid = false
                out.diff("trigger", label, "backing_constraint.relation_oid", relation.oid.toString(), backing.relationOid.toString())
            }
            if (backing.name != contract.name) {
                backingValid = false
                out.diff("trigger", label, "backing_constraint.name", contract.name, backing.name)
            }
            if (backing.type != "t") {
                backingValid = false
                out.diff("trigger", label, "backing_constraint.type", "t", backing.type)
            }
            if (!backing.validated) {
                backingValid = false
                out.diff("trigger", label, "backing_constraint.validated", "true", "false")
            }
            if (backing.deferrable != contract.deferrable) {
                backingValid = false
                out.diff("trigger", label, "backing_constraint.deferrable", contract.deferrable.toString(), backing.deferrable.toString())
            }
            if (backing.initiallyDeferred != contract.initDeferred) {
                backingValid = false
                out.diff(
                    "trigger",
                    label,
                    "backing_constraint.initially_deferred",
                    contract.initDeferred.toString(),
                    backing.initiallyDeferred.toString(),
                )
            }
            if (backing.indexOid != 0L || backing.referencedRelationOid != 0L || backing.parentOid != 0L || !backing.key.isNullOrEmpty()) {
                backingValid = false
                out.diff(
                    "trigger",
                    label,
                    "backing_constraint.shape",
                    "indexOid=0,referencedRelationOid=0,parentOid=0,key=empty",
                    "indexOid=${backing.indexOid},referencedRelationOid=${backing.referencedRelationOid},parentOid=${backing.parentOid},key=${backing.key}",
                )
            }
            if (backingValid) {
                matchedTriggerConstraintOids += backing.oid
            }
        }
    }
    if (actual.deferrable != contract.deferrable) {
        out.diff("trigger", label, "deferrable", contract.deferrable.toString(), actual.deferrable.toString())
    }
    if (actual.initiallyDeferred != contract.initDeferred) {
        out.diff("trigger", label, "initially_deferred", contract.initDeferred.toString(), actual.initiallyDeferred.toString())
    }
    val enabledChar = actual.enabled.singleOrNull()
    if (enabledChar == null || enabledChar !in contract.enabledModes) {
        out.diff(
            "trigger",
            label,
            "enabled",
            "in ${contract.enabledModes.sorted()}",
            actual.enabled,
        )
    }
    if (actual.type != contract.expectedTgtype) {
        out.diff("trigger", label, "tgtype", contract.expectedTgtype.toString(), actual.type.toString())
    }

    val columnsByNumber = projection.objects.columns[contract.table].orEmpty().associateBy { it.number }
    val unresolvedAttnums = actual.attributes.filter { it !in columnsByNumber }
    if (unresolvedAttnums.isNotEmpty()) {
        out.diff(
            "trigger",
            label,
            "columns",
            contract.columnsSortedC.toString(),
            "unresolved attnums=$unresolvedAttnums",
        )
    } else {
        // Kotlin String.compareTo compares UTF-16 code units, matching PostgreSQL COLLATE "C" for ASCII column names.
        val resolvedSortedC = actual.attributes.map { columnsByNumber.getValue(it).name }.sorted()
        if (resolvedSortedC != contract.columnsSortedC) {
            out.diff("trigger", label, "columns", contract.columnsSortedC.toString(), resolvedSortedC.toString())
        }
    }

    when (val whenClause = contract.whenClause) {
        SchemaCodeContract.TriggerWhenClauseExpectation.None -> {
            if (actual.conditionTree != null || actual.definitionWithCondition != null) {
                out.diff(
                    "trigger",
                    label,
                    "when_clause",
                    "null",
                    "present (conditionTree=${actual.conditionTree}, definition=${actual.definitionWithCondition})",
                )
            }
        }
        is SchemaCodeContract.TriggerWhenClauseExpectation.ExactTriggerDef -> {
            if (whenClause.deparseScope != SchemaCodeContract.DeparseSearchPathScope.PG_CATALOG_THEN_TEMP) {
                out.diff(
                    "trigger",
                    label,
                    "when_clause_deparse_scope",
                    whenClause.deparseScope.name,
                    SchemaCodeContract.DeparseSearchPathScope.PG_CATALOG_THEN_TEMP.name,
                )
            }
            if (actual.conditionTree == null) {
                out.diff("trigger", label, "when_clause", "non-null WHEN predicate", "null")
            }
            val expectedTriggerDef = whenClause.renderExpectedTriggerDef(
                contract = contract,
                sqlSchema = projection.objects.sqlSchema,
                sqlTable = relation.sqlName,
            )
            if (actual.definitionWithCondition != expectedTriggerDef) {
                out.diff(
                    "trigger",
                    label,
                    "when_clause",
                    expectedTriggerDef,
                    actual.definitionWithCondition ?: "null",
                )
            }
        }
        is SchemaCodeContract.TriggerWhenClauseExpectation.RequiredPendingExactDeparse -> {
            if (actual.conditionTree == null) {
                out.diff("trigger", label, "when_clause", "non-null WHEN predicate", "null")
            }
            out.diff(
                "trigger",
                label,
                "when_clause_exact_pending",
                "PG17-verified deparsed WHEN expression",
                "pending (definition=${actual.definitionWithCondition}): ${whenClause.note}",
            )
        }
    }

    if (actual.oldTable != contract.oldTable) {
        out.diff("trigger", label, "old_table", contract.oldTable ?: "null", actual.oldTable ?: "null")
    }
    if (actual.newTable != contract.newTable) {
        out.diff("trigger", label, "new_table", contract.newTable ?: "null", actual.newTable ?: "null")
    }
    if (actual.argumentsHex.isNotEmpty()) {
        out.diff("trigger", label, "arguments_hex", "", actual.argumentsHex)
    }

    val boundFunction = projection.functions[actual.functionOid]
    val expectedFnLabel = "${projection.objects.schema}.${functionDisplayName(contract.functionName, contract.functionIdentityArguments)}"
    if (boundFunction == null) {
        out.diff(
            "trigger",
            label,
            "function_binding",
            expectedFnLabel,
            "missing function for oid=${actual.functionOid}",
        )
    } else if (
        boundFunction.namespaceOid != projection.objects.namespaceOid ||
        boundFunction.name != contract.functionName ||
        boundFunction.identityArguments != contract.functionIdentityArguments
    ) {
        out.diff(
            "trigger",
            label,
            "function_binding",
            expectedFnLabel,
            "${boundFunction.schema}.${functionDisplayName(boundFunction.name, boundFunction.identityArguments)} (oid=${boundFunction.oid})",
        )
    }
}

private fun compareRetiredCodeObjects(
    projection: CatalogProjection,
    out: MutableList<SchemaDifference>,
) {
    val namespaceOid = projection.objects.namespaceOid

    for (relName in SchemaCodeContract.RETIRED_PROJECTION_RELATIONS.sorted()) {
        val rel = projection.objects.relations[relName] ?: continue
        out.diff(
            "table",
            relName,
            "retired_object",
            "absent",
            "present (kind=${rel.kind}, oid=${rel.oid})",
        )
    }

    val retiredFunctions = projection.functions.values
        .filter { it.namespaceOid == namespaceOid && it.name in SchemaCodeContract.RETIRED_FUNCTION_NAMES }
        .sortedWith(compareBy({ it.name }, { it.identityArguments }, { it.oid }))
    for (fn in retiredFunctions) {
        out.diff(
            "function",
            functionDisplayName(fn.name, fn.identityArguments),
            "retired_object",
            "absent",
            "present (oid=${fn.oid}, ownerOid=${fn.ownerOid})",
        )
    }

    val reportedTriggerOids = HashSet<Long>()
    for (ref in SchemaCodeContract.RETIRED_TRIGGERS) {
        val relation = projection.objects.relations[ref.table] ?: continue
        val matches = projection.triggers
            .filter { it.relationOid == relation.oid && it.name == ref.name }
            .sortedBy { it.oid }
        for (tg in matches) {
            reportedTriggerOids += tg.oid
            out.diff(
                "trigger",
                "${ref.table}.${ref.name}",
                "retired_object",
                "absent",
                "present (oid=${tg.oid})",
            )
        }
    }

    val relationNameByOid = projection.objects.relations.values.associate { it.oid to it.name }
    for (tg in projection.triggers.sortedWith(compareBy({ relationNameByOid[it.relationOid] ?: it.relationOid.toString() }, { it.name }, { it.oid }))) {
        if (tg.internal || tg.oid in reportedTriggerOids) continue
        val boundFn = projection.functions[tg.functionOid]
        if (boundFn != null && boundFn.namespaceOid == namespaceOid && boundFn.name in SchemaCodeContract.RETIRED_FUNCTION_NAMES) {
            val tableName = relationNameByOid[tg.relationOid] ?: "oid=${tg.relationOid}"
            reportedTriggerOids += tg.oid
            out.diff(
                "trigger",
                "$tableName.${tg.name}",
                "retired_object",
                "absent",
                "bound to retired function '${boundFn.name}' (oid=${tg.oid})",
            )
        }
    }

    // DBXYZ §3: schema_version must have no unexpected non-internal user triggers.
    val schemaVersionRel = projection.objects.relations[SchemaVersionRelation]
    if (schemaVersionRel != null) {
        val unexpectedTriggers = projection.triggers
            .filter { it.relationOid == schemaVersionRel.oid && !it.internal && it.oid !in reportedTriggerOids }
            .sortedWith(compareBy({ it.name }, { it.oid }))
        for (tg in unexpectedTriggers) {
            out.diff(
                "trigger",
                "$SchemaVersionRelation.${tg.name}",
                "unexpected_trigger",
                "absent",
                "present (oid=${tg.oid}, functionOid=${tg.functionOid})",
            )
        }
    }
}

private fun compareForeignKeyInternalTriggers(
    projection: CatalogProjection,
    matchedConstraintOids: Set<Long>,
    matchedTriggerOids: MutableSet<Long>,
    out: MutableList<SchemaDifference>,
) {
    val allowedModes = SchemaCodeContract.FOREIGN_KEY_INTERNAL_TRIGGER_ENABLED_MODES
    val triggersByConstraint = projection.triggers.filter { it.internal }.groupBy { it.constraintOid }
    val foreignKeys = projection.objects.constraints.values
        .flatten()
        .filter { it.type == "f" }
        .sortedWith(compareBy({ it.table }, { it.name }, { it.oid }))

    for (fk in foreignKeys) {
        val fkLabel = "${fk.table}.${fk.name}"
        val fkTriggers = triggersByConstraint[fk.oid].orEmpty()
        if (fkTriggers.isEmpty()) {
            out.diff(
                "fk_trigger",
                fkLabel,
                "triggers_present",
                ">=1 internal FK trigger",
                "0",
            )
            continue
        }
        for (tg in fkTriggers.sortedWith(compareBy({ it.relationOid }, { it.name }, { it.oid }))) {
            if (fk.oid in matchedConstraintOids) {
                matchedTriggerOids += tg.oid
            }
            val enabledChar = tg.enabled.singleOrNull()
            if (enabledChar == null || enabledChar !in allowedModes) {
                out.diff(
                    "fk_trigger",
                    "$fkLabel.${tg.name}",
                    "enabled",
                    "in ${allowedModes.sorted()}",
                    tg.enabled,
                )
            }
        }
    }
}

private fun compareViews(
    projection: CatalogProjection,
    contracts: List<SchemaCodeContract.ViewContract>,
    matchedViewOids: MutableSet<Long>,
    matchedRuleOids: MutableSet<Long>,
    out: MutableList<SchemaDifference>,
) {
    for (contract in contracts) {
        val relation = projection.objects.relations[contract.name]
        if (relation == null) {
            out.diff("view", contract.name, "exists", "present", "missing")
            continue
        }
        matchedViewOids += relation.oid
        val returnRules = projection.rules.filter {
            it.relationOid == relation.oid &&
                it.name == "_RETURN" &&
                it.eventType == "1" &&
                it.instead &&
                it.enabled == "O"
        }
        if (returnRules.size == 1) {
            matchedRuleOids += returnRules.single().oid
        } else if (projection.rules.isNotEmpty()) {
            out.diff(
                "view_rule",
                "${contract.name}._RETURN",
                "exists",
                "1 enabled INSTEAD ON SELECT _RETURN rule",
                "${returnRules.size} matching _RETURN rules",
            )
        }
        if (relation.kind != contract.relKind.toString()) {
            out.diff("view", contract.name, "relkind", contract.relKind.toString(), relation.kind)
        }
        if (relation.persistence != contract.relPersistence.toString()) {
            out.diff("view", contract.name, "relpersistence", contract.relPersistence.toString(), relation.persistence)
        }
        if (relation.updatable != contract.updatable) {
            out.diff("view", contract.name, "updatable", contract.updatable.toString(), relation.updatable.toString())
        }
        if (contract.forbidInheritance) {
            checkNoInheritance("view", contract.name, relation.oid, projection.inheritance, out)
        }

        val actualCols = projection.objects.columns[contract.name].orEmpty().sortedBy { it.number }
        val expectedColShapes = contract.columns.map { "${it.name}:pg_catalog.${it.typeName}" }
        val actualColShapes = actualCols.map { "${it.name}:${it.typeSchema}.${it.type}" }
        if (actualColShapes != expectedColShapes) {
            out.diff("view", contract.name, "columns", expectedColShapes.toString(), actualColShapes.toString())
        }

        for (option in contract.requiredReloptions.sorted()) {
            when (option) {
                "security_invoker=true" -> if (relation.securityInvoker != true) {
                    out.diff("view", contract.name, "reloptions.security_invoker", "true", relation.securityInvoker?.toString() ?: "null")
                }
                "security_barrier=true" -> if (relation.securityBarrier != true) {
                    out.diff("view", contract.name, "reloptions.security_barrier", "true", relation.securityBarrier?.toString() ?: "null")
                }
                else -> if (option !in relation.reloptions.orEmpty()) {
                    out.diff("view", contract.name, "reloptions", option, relation.reloptions.toString())
                }
            }
        }

        if (contract.deparseScope != SchemaCodeContract.DeparseSearchPathScope.TARGET_SCHEMA_THEN_PG_CATALOG_THEN_TEMP) {
            out.diff(
                "view",
                contract.name,
                "deparse_scope",
                contract.deparseScope.name,
                SchemaCodeContract.DeparseSearchPathScope.TARGET_SCHEMA_THEN_PG_CATALOG_THEN_TEMP.name,
            )
        }

        val viewDef = projection.viewDefinitions[relation.oid]
        if (viewDef == null || viewDef.isBlank()) {
            out.diff("view", contract.name, "definition", "non-empty pg_get_viewdef", viewDef ?: "null")
            continue
        }
        when (val defExpectation = contract.definitionExpectation) {
            is SchemaCodeContract.ViewDefinitionExpectation.PostgresLikePredicates -> {
                for (pattern in defExpectation.requiredLikePatterns) {
                    if (!SchemaCodeContract.matchesPostgresLike(viewDef, pattern)) {
                        out.diff("view", contract.name, "definition.required_like", "LIKE '$pattern'", "not matched")
                    }
                }
                for (pattern in defExpectation.forbiddenLikePatterns) {
                    if (SchemaCodeContract.matchesPostgresLike(viewDef, pattern)) {
                        out.diff("view", contract.name, "definition.forbidden_like", "NOT LIKE '$pattern'", "matched")
                    }
                }
            }
            is SchemaCodeContract.ViewDefinitionExpectation.NonNullProjectionUnpinnedText -> Unit
            is SchemaCodeContract.ViewDefinitionExpectation.ExistingFragmentsPendingExactObservation -> {
                for (fragment in defExpectation.requiredFragments) {
                    if (fragment !in viewDef) {
                        out.diff("view", contract.name, "definition.required_fragment", "contains '$fragment'", "missing")
                    }
                }
                for (fragment in defExpectation.forbiddenFragments) {
                    if (fragment in viewDef) {
                        out.diff("view", contract.name, "definition.forbidden_fragment", "does not contain '$fragment'", "present")
                    }
                }
                out.diff(
                    "view",
                    contract.name,
                    "definition_exact_pending",
                    "PG17-verified exact pg_get_viewdef",
                    "pending: ${defExpectation.note}",
                )
            }
            is SchemaCodeContract.ViewDefinitionExpectation.PendingPg17Observation -> {
                out.diff(
                    "view",
                    contract.name,
                    "definition_exact_pending",
                    "PG17-verified exact pg_get_viewdef",
                    "pending: ${defExpectation.note}",
                )
            }
        }
    }
}

private fun compareTableSecurity(
    projection: CatalogProjection,
    contracts: List<SchemaCodeContract.TableSecurityContract>,
    out: MutableList<SchemaDifference>,
) {
    val policiesByRelationOid = projection.policies.groupBy { it.relationOid }

    for (contract in contracts) {
        val relation = projection.objects.relations[contract.table]
        if (relation == null) {
            if (!contract.optional) {
                out.diff("table", contract.table, "exists", "present", "missing")
            }
            continue
        }
        if (relation.kind != contract.relKind.toString()) {
            out.diff("table", contract.table, "relkind", contract.relKind.toString(), relation.kind)
        }
        if (relation.persistence != contract.relPersistence.toString()) {
            out.diff("table", contract.table, "relpersistence", contract.relPersistence.toString(), relation.persistence)
        }
        if (relation.rowSecurity != contract.rowSecurityEnabled) {
            out.diff("table", contract.table, "relrowsecurity", contract.rowSecurityEnabled.toString(), relation.rowSecurity.toString())
        }
        if (relation.forceRowSecurity != contract.forceRowSecurity) {
            out.diff(
                "table",
                contract.table,
                "relforcerowsecurity",
                contract.forceRowSecurity.toString(),
                relation.forceRowSecurity.toString(),
            )
        }
        if (contract.forbidInheritance) {
            checkNoInheritance("table", contract.table, relation.oid, projection.inheritance, out)
        }
        if (!contract.allowPolicies) {
            val unexpectedPolicies = policiesByRelationOid[relation.oid].orEmpty()
            if (unexpectedPolicies.isNotEmpty()) {
                out.diff(
                    "table",
                    contract.table,
                    "policies",
                    "none",
                    unexpectedPolicies.map { it.name }.sorted().toString(),
                )
            }
        }
    }
}

private fun compareRlsPolicies(
    projection: CatalogProjection,
    contracts: List<SchemaCodeContract.RlsPolicyContract>,
    matchedPolicyOids: MutableSet<Long>,
    out: MutableList<SchemaDifference>,
) {
    val tableNameByOid = SchemaCodeContract.RLS_ENABLED_TABLES.mapNotNull { table ->
        projection.objects.relations[table]?.oid?.let { oid -> oid to table }
    }.toMap()
    val scopedPolicies = projection.policies.filter { it.relationOid in tableNameByOid }

    if (scopedPolicies.size != SchemaCodeContract.EXPECTED_RLS_POLICY_COUNT) {
        out.diff(
            "rls_policy_set",
            projection.objects.schema,
            "count",
            SchemaCodeContract.EXPECTED_RLS_POLICY_COUNT.toString(),
            scopedPolicies.size.toString(),
        )
    }

    val expectedKeys = HashSet<Pair<String, String>>(contracts.size)
    for (contract in contracts) {
        expectedKeys += contract.table to contract.name
        val label = "${contract.table}.${contract.name}"
        val relation = projection.objects.relations[contract.table]
        if (relation == null) {
            out.diff("rls_policy", label, "exists", "present on '${contract.table}'", "table '${contract.table}' missing")
            continue
        }
        val matches = scopedPolicies.filter { it.relationOid == relation.oid && it.name == contract.name }
        val actual = when (matches.size) {
            0 -> {
                out.diff("rls_policy", label, "exists", "present", "missing")
                continue
            }
            1 -> matches.single()
            else -> {
                out.diff(
                    "rls_policy",
                    label,
                    "uniqueness",
                    "1 matching policy",
                    "${matches.size} matching policies (oids=${matches.map { it.oid }.sorted()})",
                )
                continue
            }
        }
        matchedPolicyOids += actual.oid
        if (actual.command != contract.command.toString()) {
            out.diff("rls_policy", label, "polcmd", contract.command.toString(), actual.command)
        }
        if (actual.permissive != contract.permissive) {
            out.diff("rls_policy", label, "polpermissive", contract.permissive.toString(), actual.permissive.toString())
        }
        if (actual.roleOids != contract.roleOids) {
            out.diff("rls_policy", label, "polroles", contract.roleOids.toString(), actual.roleOids.toString())
        }
        val actualUsing = actual.usingExpression?.let(SchemaCodeContract::normalizePolicyPredicate)
        if (actualUsing != contract.normalizedUsingPredicate) {
            out.diff("rls_policy", label, "polqual", contract.normalizedUsingPredicate, actualUsing ?: "null")
        }
        val actualWithCheck = actual.checkExpression?.let(SchemaCodeContract::normalizePolicyPredicate)
        if (actualWithCheck != contract.normalizedWithCheckPredicate) {
            out.diff(
                "rls_policy",
                label,
                "polwithcheck",
                contract.normalizedWithCheckPredicate ?: "null",
                actualWithCheck ?: "null",
            )
        }
    }

    for (policy in scopedPolicies.sortedWith(compareBy({ tableNameByOid.getValue(it.relationOid) }, { it.name }, { it.oid }))) {
        val table = tableNameByOid.getValue(policy.relationOid)
        if ((table to policy.name) !in expectedKeys) {
            out.diff(
                "rls_policy",
                "$table.${policy.name}",
                "unexpected_policy",
                "absent",
                "polcmd=${policy.command}, polpermissive=${policy.permissive}",
            )
        }
    }
}

private fun checkNoInheritance(
    objectType: String,
    objectName: String,
    relationOid: Long,
    inheritance: List<CatalogInheritance>,
    out: MutableList<SchemaDifference>,
) {
    val links = inheritance.filter { it.childOid == relationOid || it.parentOid == relationOid }
    if (links.isNotEmpty()) {
        val detail = links
            .sortedWith(compareBy({ it.childOid }, { it.parentOid }, { it.sequenceNumber }))
            .joinToString { "child=${it.childOid},parent=${it.parentOid},seq=${it.sequenceNumber},detachPending=${it.detachPending}" }
        out.diff(objectType, objectName, "inheritance", "none", detail)
    }
}
