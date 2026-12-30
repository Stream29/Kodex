package io.github.stream29.kodex.app.backend.persistence.schema

import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier

/**
 * Pure comparator between [CatalogProjection] and the hand-written expectations in
 * [SchemaCodeContract].
 *
 * Scope:
 * - Functions, normalized `prosrc` SHA-256 allowlists, `proconfig` `search_path` rules, and overloads.
 * - Triggers (required, optional `subagent_directory` when present, and internal FK trigger states).
 * - Read-only views (ordered columns, non-updatability, `security_invoker`/`security_barrier`, definitions).
 * - Table-level `relkind`, `relpersistence`, RLS/FORCE RLS, inheritance prohibition, and policy presence.
 * - Closed 9-policy set on the 4 RLS-enabled tables.
 *
 * Explicit honesty & non-guessing rules:
 * - Pending contract items (`PendingOwnerPolicy`, `PendingPg17Observation`,
 *   `RequiredPendingExactDeparse`, `ExistingFragmentsPendingExactObservation`, and
 *   `pendingPg17Confirmation = true`) always emit explicit [SchemaDifference] records rather than
 *   passing silently.
 * - Missing projection fields are surfaced explicitly rather than inferred or relaxed:
 *   1. `CatalogRelations` lacks `sqlSchema` (`pg_catalog.quote_ident(nspname)`), so schema-dependent
 *      `search_path` rules on simple lowercase schemas other than `public` emit
 *      `schema_quote_ident_missing` (cannot prove keyword status without PostgreSQL `quote_ident`).
 *   2. `CatalogFunction` lacks `returnTypeSchema`/`returnTypeName`; when `resultSignature == null`,
 *      return type is checked via `pg_get_function_result` deparsed under `pg_catalog, pg_temp`.
 *   3. `CatalogTrigger` projects raw `conditionTree` (`tgqual::text`) instead of a deparsed `WHEN`
 *      expression.
 *   4. `CatalogRelation` projects only `securityInvoker`/`securityBarrier`, not the full raw
 *      `pg_class.reloptions` array (extra unexpected view options cannot currently be detected).
 * - Does not define `SchemaDifference` (provided by sibling `SchemaContract.kt`).
 * - Does not touch ACLs, role grants, `aclexplode`, or unresolved privilege boundaries.
 */
internal fun compareSchemaCode(projection: CatalogProjection): List<SchemaDifference> = buildList {
    val hasSubagentDirectory = SubagentDirectoryRelation in projection.objects.relations
    val functionsToCheck = if (hasSubagentDirectory) {
        SchemaCodeContract.REQUIRED_FUNCTIONS + SchemaCodeContract.OPTIONAL_SUBAGENT_DIRECTORY_FUNCTIONS
    } else {
        SchemaCodeContract.REQUIRED_FUNCTIONS
    }
    val triggersToCheck = if (hasSubagentDirectory) {
        SchemaCodeContract.REQUIRED_TRIGGERS + SchemaCodeContract.OPTIONAL_SUBAGENT_DIRECTORY_TRIGGERS
    } else {
        SchemaCodeContract.REQUIRED_TRIGGERS
    }

    compareFunctions(projection, functionsToCheck, this)
    compareTriggers(projection, triggersToCheck, this)
    compareForeignKeyInternalTriggers(projection, this)
    compareViews(projection, SchemaCodeContract.REQUIRED_VIEWS, this)
    compareTableSecurity(projection, SchemaCodeContract.TABLE_SECURITY_CONTRACTS, this)
    compareRlsPolicies(projection, SchemaCodeContract.REQUIRED_RLS_POLICIES, this)
}

private const val SubagentDirectoryRelation = "subagent_directory"
private const val PublicSchemaName = "public"
private val SimplePgIdentifierRegex = Regex("^[a-z_][a-z0-9_$]*$")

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

private fun resolvePgFormattedSchema(schema: String): Pair<String, Boolean> = when {
    !SimplePgIdentifierRegex.matches(schema) -> quotePostgresIdentifier(schema) to true
    schema == PublicSchemaName -> PublicSchemaName to true
    // Without `pg_catalog.quote_ident(nspname)` on `CatalogRelations`, we cannot prove whether
    // an arbitrary simple lowercase identifier is a PostgreSQL reserved keyword.
    else -> schema to false
}

private fun compareFunctions(
    projection: CatalogProjection,
    contracts: List<SchemaCodeContract.FunctionContract>,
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
        compareSingleFunction(projection, contract, matches.single(), label, out)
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
        is SchemaCodeContract.FunctionOwnerExpectation.PendingOwnerPolicy -> {
            out.diff(
                "function",
                label,
                "owner_policy_pending",
                "resolved owner policy",
                "pending (ownerOid=${actual.ownerOid}): ${ownerExpectation.reason}",
            )
        }
    }

    compareFunctionProconfig(projection.objects.schema, contract.proconfigExpectation, actual.config, label, out)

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
    rawSchema: String,
    expectation: SchemaCodeContract.ProconfigExpectation,
    actualConfig: List<String>?,
    label: String,
    out: MutableList<SchemaDifference>,
) {
    when (expectation) {
        is SchemaCodeContract.ProconfigExpectation.ExactSingleSearchPathOneOf -> {
            val (formattedSchema, exactQuotingKnown) = resolvePgFormattedSchema(rawSchema)
            val usesSchemaIdentifier = expectation.allowed.any {
                when (it) {
                    SchemaCodeContract.SearchPathConfigSpec.PgCatalogOnly,
                    SchemaCodeContract.SearchPathConfigSpec.PgCatalogThenTemp,
                    -> false
                    SchemaCodeContract.SearchPathConfigSpec.TargetSchemaThenPgCatalogThenTemp,
                    SchemaCodeContract.SearchPathConfigSpec.TargetSchemaThenTemp,
                    SchemaCodeContract.SearchPathConfigSpec.PgCatalogThenTargetSchemaThenTemp,
                    -> true
                }
            }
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
            if (usesSchemaIdentifier && !exactQuotingKnown) {
                out.diff(
                    "function",
                    label,
                    "schema_quote_ident_missing",
                    "CatalogRelations.sqlSchema from pg_catalog.quote_ident(nspname)",
                    "absent for schema '$rawSchema' (keyword quoting unverified; actual proconfig=$actualConfig)",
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
        compareSingleTrigger(projection, contract, actual, label, out)
    }
}

private fun compareSingleTrigger(
    projection: CatalogProjection,
    contract: SchemaCodeContract.TriggerContract,
    actual: CatalogTrigger,
    label: String,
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
            if (actual.conditionTree != null) {
                out.diff("trigger", label, "when_clause", "null", "present (conditionTree=${actual.conditionTree})")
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
                "PG17-verified deparsed WHEN expression (requires deparsed field on CatalogTrigger)",
                "pending (raw conditionTree=${if (actual.conditionTree == null) "null" else "present"}): ${whenClause.note}",
            )
        }
    }

    if (actual.oldTable != contract.oldTable) {
        out.diff("trigger", label, "old_table", contract.oldTable ?: "null", actual.oldTable ?: "null")
    }
    if (actual.newTable != contract.newTable) {
        out.diff("trigger", label, "new_table", contract.newTable ?: "null", actual.newTable ?: "null")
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

private fun compareForeignKeyInternalTriggers(
    projection: CatalogProjection,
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
    out: MutableList<SchemaDifference>,
) {
    for (contract in contracts) {
        val relation = projection.objects.relations[contract.name]
        if (relation == null) {
            out.diff("view", contract.name, "exists", "present", "missing")
            continue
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
                else -> out.diff(
                    "view",
                    contract.name,
                    "reloptions_projection_missing",
                    option,
                    "CatalogRelation only projects security_invoker and security_barrier",
                )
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
        if (viewDef == null) {
            out.diff("view", contract.name, "definition", "non-null pg_get_viewdef", "null")
            continue
        }
        when (val defExpectation = contract.definitionExpectation) {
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
